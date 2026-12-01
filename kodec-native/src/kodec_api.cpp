#include "kodec.h"

#include "codec_backend.h"
#include "jpeg_stream.h"
#include "png_stream.h"
#include "ring_buffer.h"

#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include <vector>

namespace {

/* Engine codes -> kdc statuses. Open: INFO_READY on success; decode:
 * FRAME_DONE on success, otherwise the same correspondences as map_open.
 * InvalidConversion and Unimplemented are unmanaged features
 * (spec §6.5: CMYK is the UNSUPPORTED_FEATURE example), not invalid
 * arguments: they become KDC_UNSUPPORTED in both tables. */
kdc_status map_open(kodec::Status status) {
    switch (status) {
        case kodec::Status::Success: return KDC_INFO_READY;
        case kodec::Status::IncompleteInput: return KDC_TRUNCATED;
        case kodec::Status::InvalidInput:
        case kodec::Status::ErrorInInput: return KDC_CORRUPT;
        case kodec::Status::Unimplemented:
        case kodec::Status::InvalidConversion: return KDC_UNSUPPORTED;
        case kodec::Status::InvalidParameters: return KDC_INVALID_ARGUMENT;
        case kodec::Status::OutOfMemory: return KDC_OUT_OF_MEMORY;
        default: return KDC_INTERNAL;
    }
}

kdc_status map_decode(kodec::Status status) {
    switch (status) {
        case kodec::Status::Success: return KDC_FRAME_DONE;
        case kodec::Status::IncompleteInput: return KDC_TRUNCATED;
        case kodec::Status::InvalidInput:
        case kodec::Status::ErrorInInput: return KDC_CORRUPT;
        case kodec::Status::Unimplemented:
        case kodec::Status::InvalidConversion: return KDC_UNSUPPORTED;
        case kodec::Status::InvalidParameters: return KDC_INVALID_ARGUMENT;
        case kodec::Status::OutOfMemory: return KDC_OUT_OF_MEMORY;
        default: return KDC_INTERNAL;
    }
}

/* Chroma subsampling divisors (0=444 … 5=410, kdc_chroma order). */
int chroma_width_divisor(int chroma) {
    switch (chroma) {
        case KDC_CHROMA_411:
        case KDC_CHROMA_410: return 4;
        case KDC_CHROMA_422:
        case KDC_CHROMA_420: return 2;
        default: return 1;
    }
}

/* Native-scale resolution per engine (task 4 fix round). JPEG decodes at
 * the N/8 fractions of libjpeg (scale_num n, scale_denom 8, n 1..8, output
 * ceil(dim*n/8) — the library's own jdiv_round_up formula, so the facade's
 * numbers ARE the engine's). Finer denominators do not exist in practice:
 * libjpeg-turbo CLAMPS every request with num*8 <= den up to 1/8
 * (jdmaster.c), so a "1/16" would silently decode at 1/8 while the caller
 * sized the buffer for 1/16 — the heap overflow this revision removes; the
 * engine verifies its real output geometry against the request (jpeg_
 * backend). WebP use_scaling accepts any target: the exact proportional
 * fit. Neither engine upscales. The LARGEST scale whose output fits
 * max_width/max_height (0: unconstrained) is picked; when even the finest
 * native scale (JPEG 1/8) exceeds the request, that finest scale is still
 * delivered — never a refusal — and the caller downsamples further. */
void choose_scale(int format, int64_t width, int64_t height, int64_t max_width, int64_t max_height,
                  int32_t* num, int32_t* den, int32_t* out_width, int32_t* out_height) {
    if (format == 1) {  /* JPEG: the N/8 fractions, largest first. */
        for (int32_t n = 8; n >= 1; --n) {
            const int64_t w = (width * n + 7) / 8;
            const int64_t h = (height * n + 7) / 8;
            if ((max_width <= 0 || w <= max_width) && (max_height <= 0 || h <= max_height)) {
                if (n == 8) { *num = 1; *den = 1; }  // identity: the unscaled path
                else { *num = n; *den = 8; }
                *out_width = static_cast<int32_t>(w);
                *out_height = static_cast<int32_t>(h);
                return;
            }
        }
        /* Nothing fits even at 1/8: the finest native scale is the best
         * available — delivered as-is (the session's caller downsamples
         * further); refusing would over-constrain the request. */
        *num = 1; *den = 8;
        *out_width = static_cast<int32_t>((width + 7) / 8);
        *out_height = static_cast<int32_t>((height + 7) / 8);
        return;
    }
    /* WebP static: exact fit. The binding constraint is the smaller ratio,
     * compared cross-multiplied in int64; the partner dimension follows
     * proportionally, rounded to nearest and clamped (rounding can never
     * exceed a bound: round(x) <= ceil(x) <= the integer bound). den 0 is
     * the engine's exact-target marker (WebP has no fraction: any den
     * other than 1 enables use_scaling with scaled_width/height). */
    const bool by_w = max_width > 0 && max_width < width;
    const bool by_h = max_height > 0 && max_height < height;
    if (!by_w && !by_h) {
        *num = 1; *den = 1;
        *out_width = static_cast<int32_t>(width);
        *out_height = static_cast<int32_t>(height);
        return;
    }
    int64_t w, h;
    if (by_w && (!by_h || max_width * height <= max_height * width)) {
        w = max_width;
        h = (height * max_width + width / 2) / width;
    } else {
        h = max_height;
        w = (width * max_height + height / 2) / height;
    }
    if (w < 1) w = 1;
    if (h < 1) h = 1;
    if (max_width > 0 && w > max_width) w = max_width;
    if (max_height > 0 && h > max_height) h = max_height;
    *num = 1; *den = 0;
    *out_width = static_cast<int32_t>(w);
    *out_height = static_cast<int32_t>(h);
}

int chroma_height_divisor(int chroma) {
    switch (chroma) {
        case KDC_CHROMA_420:
        case KDC_CHROMA_440:
        case KDC_CHROMA_410: return 2;
        default: return 1;
    }
}

/* Metadata -> kdc_info, shared by the streaming and engine paths: engine
 * format 0/1/2 (PNG/JPEG/WEBP) -> kdc_format 1/2/3; color_kind 0/1/2
 * (untagged/sRGB/ICC) == kdc_profile_kind numbering. */
void fill_info(const kodec::Metadata& metadata, int frame_count, int repetition, kdc_info* out) {
    *out = kdc_info{static_cast<int32_t>(metadata.format) + 1,
                    metadata.width, metadata.height,
                    metadata.opaque ? 0 : 1,
                    metadata.origin,
                    metadata.color_kind,
                    static_cast<int32_t>(metadata.icc.size()),
                    frame_count,
                    repetition};
}

}  // namespace

/* Session core: the input accumulates in a ring buffer, kodec::open runs
 * once at end of stream, and everything else is served from the engine.
 * Two formats advance before EOF, each through its own streaming adapter
 * over the ring:
 *   - JPEG: JpegHeaderStream parses the headers through SOS with libjpeg's
 *     suspension protocol, then re-runs the engine's open_jpeg over the
 *     bytes so far for the verdict; kdc_info is available at SOS.
 *   - PNG: PngStream feeds libpng's progressive reader from the ring; the
 *     verdict is the engine's read_header contract (true at the first
 *     IDAT header), the rows are combined into the stream's staging
 *     canvas, and the stream itself becomes the decoder at end of stream
 *     (kdc_info at the first IDAT header [D6], a late eXIf ignored).
 * The engines copy what they need at open, so the ring is released then
 * (for JPEG at the end-of-stream open; for PNG when the stream settles).
 * Lazy open: kodec.h declares info/profile/frame/planes on a const
 * decoder, hence the mutable members. A failed open is sticky: its
 * status is returned by every subsequent function. */
struct kdc_decoder {
    mutable RingBuffer input;
    mutable std::unique_ptr<JpegHeaderStream> jpeg;  // JPEG sniffed: FF D8 FF
    mutable std::unique_ptr<kodec::PngStream> png;   // PNG sniffed: signature
    bool eof = false;
    mutable bool opened = false;
    mutable kdc_status open_status = KDC_NEED_INPUT;
    mutable std::unique_ptr<kodec::Decoder> engine;
    kdc_output output{};
    bool configured = false;
    bool read_done = false;              // one-pass read already served
    kdc_status read_status = KDC_NEED_INPUT;  // terminal status to repeat
    // Output geometry resolved at configure: the native scale (the engine's
    // real output, den 1 = none) and the region mapped onto it. The crop is
    // applied session-side, over the staging buffer before the copy to dst —
    // for every engine (spec §6.2: the result equals an engine crop).
    int32_t scale_num = 1;               // native scale numerator (1: none or WebP marker)
    int32_t scale_den = 1;               // native scale denominator (1: none, 8: JPEG n/8, 0: WebP exact target)
    int32_t out_width = 0, out_height = 0;
    bool region = false;                 // crop_* fields configured as a rect
    int32_t region_x = 0, region_y = 0, region_width = 0, region_height = 0;
    // KDC_LIMIT wiring point: the Kotlin layer (plan 4) sends limits as
    // decode options; the C ABI has no surface for them, so these stay at
    // the default guards' level and the check below is inert until then
    // (KDC_LIMIT remains reserved on the C surface).
    int32_t limits_max_width = std::numeric_limits<int32_t>::max();
    int32_t limits_max_height = std::numeric_limits<int32_t>::max();
};

namespace {

/* Single open at end of stream; makes the status sticky. `opened` is only
 * set after kodec::open returns: if the call throws, the session stays
 * "not yet open" and the next function retries the open. The engines copy
 * the bytes they need at open (their stable copy), so the accumulated
 * input is released here — retained memory drops to the engine's. */
kdc_status ensure_open(const kdc_decoder* decoder) {
    if (decoder->opened) return decoder->open_status;
    if (decoder->png) {
        /* PNG: the stream IS the decoder. progress() drains the tail and
         * settles the verdict — the engine's read_header contract (true
         * at the first IDAT header, whatever the pixels did after). An
         * allocation failure is transient: the session stays "not yet
         * open" and the next call replays the parse from byte 0. On the
         * final verdict the stream moves into the engine seat; the ring
         * is released (the canvas and metadata own what read needs, and
         * a settled stream is never driven again). */
        decoder->png->progress();
        const kodec::Status verdict = decoder->png->status();
        if (verdict == kodec::Status::OutOfMemory) return KDC_OUT_OF_MEMORY;
        if (verdict == kodec::Status::Success) {
            decoder->engine.reset(decoder->png.release());
            decoder->open_status = KDC_INFO_READY;
        } else {
            decoder->png.reset();
            decoder->open_status = map_open(verdict);
        }
        decoder->opened = true;
        decoder->input.consume(decoder->input.readable());
        decoder->input.release(decoder->input.consumed());
        return decoder->open_status;
    }
    const uint8_t* data = nullptr;
    size_t size = 0;
    decoder->input.whole(&data, &size);
    auto result = kodec::open(data, size);
    if (result.decoder) {
        decoder->engine = std::move(result.decoder);
        decoder->open_status = KDC_INFO_READY;
    } else if (result.status == kodec::Status::Success) {
        decoder->open_status = KDC_INTERNAL;  // "success" without an engine: internal inconsistency
    } else {
        decoder->open_status = map_open(result.status);
    }
    decoder->opened = true;
    decoder->input.consume(decoder->input.readable());
    decoder->input.release(decoder->input.consumed());
    return decoder->open_status;
}

}  // namespace

kdc_decoder* kdc_decoder_new(void) {
    try {
        return new kdc_decoder;
    } catch (...) {
        return nullptr;
    }
}

void kdc_decoder_free(kdc_decoder* decoder) {
    delete decoder;
}

kdc_status kdc_decoder_push(kdc_decoder* decoder, const uint8_t* data, size_t size) {
    if (!decoder || (!data && size > 0) || decoder->eof) return KDC_INVALID_ARGUMENT;
    try {
        decoder->input.append(data, size);
        /* Streaming phases, decided once the sniff windows are filled:
         * kodec::open's own dispatches (FF D8 FF for JPEG, the 8-byte
         * signature for PNG). Every other format keeps the whole-input
         * path (WebP becomes progressive in a later phase). */
        if (!decoder->jpeg && !decoder->png) {
            const uint8_t* bytes = nullptr;
            size_t total = 0;
            decoder->input.whole(&bytes, &total);
            if (total >= 3 && bytes[0] == 0xff && bytes[1] == 0xd8 && bytes[2] == 0xff) {
                decoder->jpeg.reset(new JpegHeaderStream(decoder->input));
            } else if (total >= 8 && std::memcmp(bytes, "\x89PNG\r\n\x1a\n", 8) == 0) {
                decoder->png.reset(new kodec::PngStream(decoder->input));
            }
        }
    } catch (...) {
        return KDC_OUT_OF_MEMORY;
    }
    return KDC_NEED_INPUT;
}

void kdc_decoder_eof(kdc_decoder* decoder) {
    if (!decoder || decoder->eof) return;
    decoder->eof = true;
}

kdc_status kdc_decoder_info(const kdc_decoder* decoder, kdc_info* out) {
    if (!decoder || !out) return KDC_INVALID_ARGUMENT;
    try {
        if (!decoder->eof) {
            if (decoder->opened) return decoder->open_status;  // sticky header verdict
            /* Streaming PNG: the info is ready as soon as the IDAT
             * header arrives — the engine's read_header contract [D6]. */
            if (decoder->png) {
                if (decoder->png->progress()) {
                    // Counts as the verdict's decoder reports them (a PNG
                    // is static: 1 frame, 0 extra loops — same at EOF).
                    fill_info(decoder->png->metadata(),
                              decoder->png->frame_count(),
                              decoder->png->repetition_count(), out);
                    return KDC_INFO_READY;
                }
                const kodec::Status verdict = decoder->png->status();
                if (verdict == kodec::Status::IncompleteInput) return KDC_NEED_INPUT;
                /* Transient allocation failure: reported once, retried on
                 * the next call (the stream's OOM is never sticky — the
                 * parse replays from byte 0); at EOF ensure_open
                 * re-attempts authoritatively. */
                if (verdict == kodec::Status::OutOfMemory) return KDC_OUT_OF_MEMORY;
                /* Definitive header verdict (APNG scan, dimension
                 * envelope): the same bytes decide the end-of-stream
                 * open (chunk scanning is prefix-stable). */
                decoder->opened = true;
                decoder->open_status = map_open(verdict);
                return decoder->open_status;
            }
            /* Streaming JPEG: the headers may be complete before EOF. */
            if (decoder->jpeg) {
                if (decoder->jpeg->progress()) {
                    // Counts as the verdict's decoder reported them (a JPEG
                    // is static: 1 frame, 0 extra loops — same at EOF).
                    fill_info(decoder->jpeg->metadata(),
                              decoder->jpeg->frame_count(),
                              decoder->jpeg->repetition_count(), out);
                    return KDC_INFO_READY;
                }
                const kodec::Status verdict = decoder->jpeg->status();
                if (verdict == kodec::Status::IncompleteInput) return KDC_NEED_INPUT;
                /* Transient allocation failure: reported once, retried on
                 * the next call (the stream's OOM is never sticky); at EOF
                 * ensure_open re-attempts authoritatively. */
                if (verdict == kodec::Status::OutOfMemory) return KDC_OUT_OF_MEMORY;
                /* Definitive header verdict: the same bytes decide the
                 * end-of-stream open (marker parsing is prefix-stable). */
                decoder->opened = true;
                decoder->open_status = map_open(verdict);
                return decoder->open_status;
            }
            return KDC_NEED_INPUT;
        }
        const kdc_status status = ensure_open(decoder);
        if (!decoder->engine) return status;
        fill_info(decoder->engine->metadata(), decoder->engine->frame_count(),
                  decoder->engine->repetition_count(), out);
        return KDC_INFO_READY;
    } catch (const std::bad_alloc&) {
        return KDC_OUT_OF_MEMORY;
    } catch (...) {
        return KDC_INTERNAL;
    }
}

kdc_status kdc_decoder_profile(const kdc_decoder* decoder, uint8_t* dst, size_t capacity, size_t* written) {
    if (!decoder || !dst || !written) return KDC_INVALID_ARGUMENT;
    if (!decoder->eof) return KDC_NEED_INPUT;
    try {
        *written = 0;
        const kdc_status status = ensure_open(decoder);
        if (!decoder->engine) return status;
        const auto& icc = decoder->engine->metadata().icc;
        *written = icc.size();
        if (capacity < icc.size()) return KDC_INVALID_ARGUMENT;
        if (!icc.empty()) std::memcpy(dst, icc.data(), icc.size());
        return KDC_INFO_READY;
    } catch (const std::bad_alloc&) {
        return KDC_OUT_OF_MEMORY;
    } catch (...) {
        return KDC_INTERNAL;
    }
}

kdc_status kdc_decoder_frame(const kdc_decoder* decoder, int32_t index, kdc_frame* out) {
    if (!decoder || !out) return KDC_INVALID_ARGUMENT;
    if (!decoder->eof) return KDC_NEED_INPUT;
    try {
        const kdc_status status = ensure_open(decoder);
        if (!decoder->engine) return status;
        const auto& engine = *decoder->engine;
        if (index < 0 || index >= engine.frame_count()) return KDC_INVALID_ARGUMENT;
        kodec::FrameMeta meta{};
        // Static image (or an engine that does not describe its frames): a
        // single synthesized frame over the encoded size.
        if (engine.frame_count() == 1 || !engine.frame_info(index, &meta)) {
            *out = kdc_frame{0, 0, engine.metadata().width, engine.metadata().height,
                             0, KDC_DISPOSE_NONE, KDC_BLEND_SOURCE, -1};
        } else {
            // disposal 1/2/3 -> NONE/BACKGROUND/PREVIOUS ; blend 0/1 -> OVER/SOURCE.
            *out = kdc_frame{meta.x, meta.y, meta.w, meta.h, meta.duration_ms,
                             static_cast<int32_t>(meta.disposal) - 1,
                             meta.blend == 1 ? static_cast<int32_t>(KDC_BLEND_SOURCE)
                                             : static_cast<int32_t>(KDC_BLEND_OVER),
                             meta.required_frame};
        }
        return KDC_INFO_READY;
    } catch (const std::bad_alloc&) {
        return KDC_OUT_OF_MEMORY;
    } catch (...) {
        return KDC_INTERNAL;
    }
}

kdc_status kdc_decoder_planes(const kdc_decoder* decoder, kdc_planes* out) {
    if (!decoder || !out) return KDC_INVALID_ARGUMENT;
    if (!decoder->eof) return KDC_NEED_INPUT;
    try {
        const kdc_status status = ensure_open(decoder);
        if (!decoder->engine) return status;
        int stride_y = 0, stride_u = 0, stride_v = 0;
        const int chroma = decoder->engine->query_yuva(&stride_y, &stride_u, &stride_v);
        if (chroma < 0) return KDC_UNSUPPORTED;
        const int32_t width = decoder->engine->metadata().width;
        const int32_t height = decoder->engine->metadata().height;
        const int32_t x_divisor = chroma_width_divisor(chroma);
        const int32_t y_divisor = chroma_height_divisor(chroma);
        *out = kdc_planes{chroma,
                          (width + x_divisor - 1) / x_divisor,
                          (height + y_divisor - 1) / y_divisor,
                          stride_y, stride_u, stride_v};
        return KDC_INFO_READY;
    } catch (const std::bad_alloc&) {
        return KDC_OUT_OF_MEMORY;
    } catch (...) {
        return KDC_INTERNAL;
    }
}

kdc_status kdc_decoder_configure(kdc_decoder* decoder, const kdc_output* output) {
    if (!decoder || !output) return KDC_INVALID_ARGUMENT;
    if (!decoder->eof) return KDC_NEED_INPUT;
    try {
        const kdc_status status = ensure_open(decoder);
        if (!decoder->engine) return status;
        const auto& metadata = decoder->engine->metadata();
        if (output->premultiplied != 0 && output->premultiplied != 1) return KDC_INVALID_ARGUMENT;
        if (output->frame < 0 || output->frame >= decoder->engine->frame_count()) return KDC_INVALID_ARGUMENT;
        // Inert until the Kotlin layer wires DecodeLimits (plan 4): the
        // fields below hold INT32_MAX by default so the encoded dimensions
        // always pass. The comparison stays written against the members
        // (not constants) on purpose: with the future Kotlin limits the
        // branch fires, and the ints may hold any value then — no
        // tautological-comparison situation exists in the shipped code.
        if (metadata.width > decoder->limits_max_width ||
            metadata.height > decoder->limits_max_height) return KDC_LIMIT;
        if (output->max_width < 0 || output->max_height < 0) return KDC_INVALID_ARGUMENT;
        // Scaling is engine-native where it exists (JPEG n/8 scale_num/
        // scale_denom, WebP use_scaling — static images only) and refused
        // where it does not (PNG, animated WebP), unchanged from the
        // previous contract. choose_scale ALWAYS resolves a geometry: even
        // when the request is smaller than the finest native scale, the
        // finest scale is delivered (never KDC_INVALID_ARGUMENT).
        const bool scaling = output->max_width != 0 || output->max_height != 0;
        int32_t num = 1, den = 1, out_w = metadata.width, out_h = metadata.height;
        if (scaling) {
            if (!decoder->engine->supports_scale()) return KDC_UNSUPPORTED;
            choose_scale(metadata.format, metadata.width, metadata.height,
                         output->max_width, output->max_height, &num, &den, &out_w, &out_h);
        }
        // Region: all four fields 0 = the whole image (an origin without a
        // rect is refused); otherwise a positive rect INSIDE the encoded
        // image — int64 arithmetic, so crop_x + crop_width cannot wrap.
        int32_t rx = 0, ry = 0, rw = out_w, rh = out_h;
        const bool region = output->crop_width != 0 || output->crop_height != 0;
        if (region) {
            if (output->crop_x < 0 || output->crop_y < 0 ||
                output->crop_width <= 0 || output->crop_height <= 0 ||
                static_cast<int64_t>(output->crop_x) + output->crop_width > metadata.width ||
                static_cast<int64_t>(output->crop_y) + output->crop_height > metadata.height)
                return KDC_INVALID_ARGUMENT;
            // Mapped onto the (possibly scaled) output: floor-proportional,
            // at least one pixel, clamped — identity without scaling.
            rx = static_cast<int32_t>(static_cast<int64_t>(output->crop_x) * out_w / metadata.width);
            ry = static_cast<int32_t>(static_cast<int64_t>(output->crop_y) * out_h / metadata.height);
            rw = static_cast<int32_t>(static_cast<int64_t>(output->crop_width) * out_w / metadata.width);
            rh = static_cast<int32_t>(static_cast<int64_t>(output->crop_height) * out_h / metadata.height);
            if (rw < 1) rw = 1;
            if (rh < 1) rh = 1;
            if (rx + rw > out_w) rw = out_w - rx;
            if (ry + rh > out_h) rh = out_h - ry;
        } else if (output->crop_x != 0 || output->crop_y != 0) {
            return KDC_INVALID_ARGUMENT;
        }
        decoder->scale_num = num;
        decoder->scale_den = den;
        decoder->out_width = out_w;
        decoder->out_height = out_h;
        decoder->region = region;
        decoder->region_x = rx;
        decoder->region_y = ry;
        decoder->region_width = rw;
        decoder->region_height = rh;
        decoder->output = *output;
        decoder->configured = true;
        // Any frame may be requested at any time: a successful configure
        // re-arms reading — the terminal-status repetition only holds
        // between a configure and its completion; the next read decodes the
        // newly configured frame.
        decoder->read_done = false;
        decoder->read_status = KDC_NEED_INPUT;
        return KDC_INFO_READY;
    } catch (const std::bad_alloc&) {
        return KDC_OUT_OF_MEMORY;
    } catch (...) {
        return KDC_INTERNAL;
    }
}

kdc_status kdc_decoder_output_size(const kdc_decoder* decoder, int32_t* width, int32_t* height) {
    if (!decoder || !width || !height) return KDC_INVALID_ARGUMENT;
    if (!decoder->eof) return KDC_NEED_INPUT;
    try {
        const kdc_status status = ensure_open(decoder);
        if (!decoder->engine) return status;
        if (decoder->configured) {
            // The delivered geometry: the region when one is configured,
            // the engine output (native scale) otherwise.
            *width = decoder->region ? decoder->region_width : decoder->out_width;
            *height = decoder->region ? decoder->region_height : decoder->out_height;
        } else {
            *width = decoder->engine->metadata().width;
            *height = decoder->engine->metadata().height;
        }
        return KDC_INFO_READY;
    } catch (const std::bad_alloc&) {
        return KDC_OUT_OF_MEMORY;
    } catch (...) {
        return KDC_INTERNAL;
    }
}

/* One-pass read: temporary buffer of the engine output (out_width × 4 ×
 * out_height — the native scale when configured), whole decode, then copy
 * of the REGION rows that overlap the delivered rows (the whole image
 * without a region). Failure: the region of the buffer is copied as-is
 * (partial rows, Adam7 pixels), *rows counts region rows. Once decoding is
 * ATTEMPTED, *rows is defined on every outcome — zeroed before the staging
 * allocation, so a thrown denial, a sticky status or an engine failure
 * that decoded nothing all report *rows = 0 (the caller checks it,
 * kodec.h); the argument rejections before that point leave *rows
 * untouched — nothing is written. */
kdc_status kdc_decoder_read(kdc_decoder* decoder, uint8_t* dst, size_t size, size_t stride,
                            int32_t max_rows, int32_t* rows) {
    if (!decoder || !dst || !rows || max_rows < 1 || size < stride) return KDC_INVALID_ARGUMENT;
    if (!decoder->eof) return KDC_NEED_INPUT;
    try {
        const kdc_status status = ensure_open(decoder);
        if (!decoder->engine) return status;
        if (!decoder->configured) return KDC_INVALID_ARGUMENT;
        const auto& metadata = decoder->engine->metadata();
        // The caller's buffer always matches the DELIVERED geometry: the
        // region when one is configured, the whole (possibly scaled) output
        // otherwise — identical numbers to the previous contract when no
        // scale and no region are set (the corpus path).
        const int32_t out_w = decoder->out_width, out_h = decoder->out_height;
        const bool region = decoder->region;
        const int32_t region_x = decoder->region_x, region_y = decoder->region_y;
        const int32_t region_w = region ? decoder->region_width : out_w;
        const int32_t region_h = region ? decoder->region_height : out_h;
        const uint64_t row = static_cast<uint64_t>(region_w) * 4u;
        if (stride < row) return KDC_INVALID_ARGUMENT;
        if (static_cast<uint64_t>(max_rows) < static_cast<uint64_t>(region_h)) return KDC_INVALID_ARGUMENT;
        const bool webp = metadata.format == 2;
        // Aligned 8888 rowBytes: facade rule outside the engine, nothing is written.
        if (webp && stride % 4 != 0) return KDC_INVALID_ARGUMENT;
        // Overflow-safe shape of the engine (codec_backend.cpp, valid_rgba):
        // the explicit product cannot wrap.
        const uint64_t height = static_cast<uint64_t>(region_h);
        const uint64_t limit = std::numeric_limits<uint64_t>::max();
        if (height - 1 > (limit - row) / stride ||
            (height - 1) * stride + row > size) return KDC_INVALID_ARGUMENT;
        if (decoder->read_done) {
            *rows = 0;
            return decoder->read_status;
        }
        // Once decoding is attempted, *rows is defined on every outcome:
        // zeroed here, so the staging denial below (and any engine failure
        // that decoded nothing) reports *rows = 0 — the caller checks it.
        *rows = 0;
        // Staging: the full engine output. A scaled frame index cannot
        // occur — a scaled configure is refused wherever the engine has no
        // native scale (animated WebP composites per fragment at encoded
        // size). The zero-init is load-bearing for WebP: the engine exports
        // complete rows only, and the facade delivers these zeros beyond
        // them — a suspended WebP read's undelivered rows are exactly this
        // zero fill (see the whole-buffer note below).
        const size_t tight = static_cast<size_t>(out_w) * 4u;
        std::vector<uint8_t> temp(tight * static_cast<size_t>(out_h), 0);
        const bool scaled = decoder->scale_den != 1;
        const kodec::Status engine_status =
            webp && decoder->output.premultiplied == 1
                ? scaled ? decoder->engine->decode_scaled_premul(temp.data(), temp.size(), tight,
                                                                 decoder->scale_num, decoder->scale_den,
                                                                 out_w, out_h)
                         : decoder->engine->decode_premul(temp.data(), temp.size(), tight)
                : decoder->output.frame == 0
                    ? scaled ? decoder->engine->decode_scaled_rgba(temp.data(), temp.size(), tight,
                                                                   decoder->scale_num, decoder->scale_den,
                                                                   out_w, out_h)
                             : decoder->engine->decode_rgba(temp.data(), temp.size(), tight)
                    : decoder->engine->decode_frame_rgba(temp.data(), temp.size(), tight, decoder->output.frame);
        int32_t delivered = decoder->engine->decoded_rows();
        if (delivered < 0) delivered = 0;
        if (delivered > out_h) delivered = out_h;
        // Whole-buffer delivery: Success and IncompleteInput — for WebP
        // the zero-init of temp is load-bearing, the engine exporting
        // complete rows only and no longer zero-filling beyond them
        // (suspended rows stay at the facade's zeros) — and for PNG/JPEG
        // also ErrorInInput/InvalidInput (partial rows and Adam7 pixels
        // included, zeros beyond — behavior pinned by the corpus).
        // WebP bitstream error: facade rule outside the engine — only the
        // completed rows are written; the buffer's padding (0x5a)
        // remains beyond. Conversion refusals (InvalidConversion,
        // Unimplemented — CMYK, animated WebP premultiplied: spec §6.5)
        // decode nothing: no row can be written.
        const bool refusal = engine_status == kodec::Status::InvalidConversion ||
                             engine_status == kodec::Status::Unimplemented;
        const bool complete_buffer = engine_status == kodec::Status::Success ||
                                     engine_status == kodec::Status::IncompleteInput ||
                                     (!webp && (engine_status == kodec::Status::ErrorInInput ||
                                                engine_status == kodec::Status::InvalidInput));
        const int32_t rows_to_copy = refusal ? 0
            : complete_buffer ? out_h : delivered;
        // Region delivery: only the region rows overlapping the delivered
        // rows cross (the zero-filled staging stands in for rows the engine
        // never wrote); *rows counts REGION rows, engine progress mapped.
        const int32_t available = rows_to_copy > region_y ? rows_to_copy - region_y : 0;
        const int32_t copy_rows = available < region_h ? available : region_h;
        const size_t cell = static_cast<size_t>(region_w) * 4u;
        for (int32_t y = 0; y < copy_rows; ++y)
            std::memcpy(dst + static_cast<size_t>(y) * stride,
                        temp.data() + static_cast<size_t>(region_y + y) * tight +
                            static_cast<size_t>(region_x) * 4u,
                        cell);
        const kdc_status result = map_decode(engine_status);
        decoder->read_done = true;
        decoder->read_status = result;
        const int32_t region_delivered = delivered > region_y
            ? (delivered - region_y < region_h ? delivered - region_y : region_h) : 0;
        *rows = engine_status == kodec::Status::Success ? region_h : region_delivered;
        return result;
    } catch (const std::bad_alloc&) {
        return KDC_OUT_OF_MEMORY;
    } catch (...) {
        return KDC_INTERNAL;
    }
}

/* Raw YUV planes of a JPEG, instead of RGBA rows. Sizes: those of kdc_planes. */
kdc_status kdc_decoder_read_planes(kdc_decoder* decoder, uint8_t* y, size_t size_y,
                                   uint8_t* u, size_t size_u, uint8_t* v, size_t size_v) {
    if (!decoder || !y || !u || !v) return KDC_INVALID_ARGUMENT;
    if (!decoder->eof) return KDC_NEED_INPUT;
    try {
        const kdc_status status = ensure_open(decoder);
        if (!decoder->engine) return status;
        int stride_y = 0, stride_u = 0, stride_v = 0;
        const int chroma = decoder->engine->query_yuva(&stride_y, &stride_u, &stride_v);
        if (chroma < 0) return KDC_UNSUPPORTED;
        const auto& metadata = decoder->engine->metadata();
        const uint64_t chroma_width = (static_cast<uint64_t>(metadata.width) + chroma_width_divisor(chroma) - 1) /
                                      chroma_width_divisor(chroma);
        const uint64_t chroma_height = (static_cast<uint64_t>(metadata.height) + chroma_height_divisor(chroma) - 1) /
                                       chroma_height_divisor(chroma);
        const uint64_t need_y = (static_cast<uint64_t>(metadata.height) - 1) * stride_y + metadata.width;
        const uint64_t need_u = (chroma_height - 1) * stride_u + chroma_width;
        const uint64_t need_v = (chroma_height - 1) * stride_v + chroma_width;
        if (size_y < need_y || size_u < need_u || size_v < need_v) return KDC_INVALID_ARGUMENT;
        const kodec::Status engine_status = decoder->engine->decode_yuva(
            y, size_y, stride_y, u, size_u, stride_u, v, size_v, stride_v);
        return map_decode(engine_status);
    } catch (const std::bad_alloc&) {
        return KDC_OUT_OF_MEMORY;
    } catch (...) {
        return KDC_INTERNAL;
    }
}
