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
        if (output->premultiplied != 0 && output->premultiplied != 1) return KDC_INVALID_ARGUMENT;
        if (output->frame < 0 || output->frame >= decoder->engine->frame_count()) return KDC_INVALID_ARGUMENT;
        // Scaling arrives in phase 2.
        if (output->max_width != 0 || output->max_height != 0) return KDC_UNSUPPORTED;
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
        *width = decoder->engine->metadata().width;
        *height = decoder->engine->metadata().height;
        return KDC_INFO_READY;
    } catch (const std::bad_alloc&) {
        return KDC_OUT_OF_MEMORY;
    } catch (...) {
        return KDC_INTERNAL;
    }
}

/* One-pass read: temporary buffer of width × 4 × height, whole decode,
 * then copy of all rows. Failure: the buffer is copied as-is (partial rows,
 * Adam7 pixels) and *rows reflects decoded_rows. */
kdc_status kdc_decoder_read(kdc_decoder* decoder, uint8_t* dst, size_t size, size_t stride,
                            int32_t max_rows, int32_t* rows) {
    if (!decoder || !dst || !rows || max_rows < 1 || size < stride) return KDC_INVALID_ARGUMENT;
    if (!decoder->eof) return KDC_NEED_INPUT;
    try {
        const kdc_status status = ensure_open(decoder);
        if (!decoder->engine) return status;
        if (!decoder->configured) return KDC_INVALID_ARGUMENT;
        const auto& metadata = decoder->engine->metadata();
        const uint64_t row = static_cast<uint64_t>(metadata.width) * 4u;
        if (stride < row) return KDC_INVALID_ARGUMENT;
        if (static_cast<uint64_t>(max_rows) < static_cast<uint64_t>(metadata.height)) return KDC_INVALID_ARGUMENT;
        const bool webp = metadata.format == 2;
        // Aligned 8888 rowBytes: facade rule outside the engine, nothing is written.
        if (webp && stride % 4 != 0) return KDC_INVALID_ARGUMENT;
        // Overflow-safe shape of the engine (codec_backend.cpp, valid_rgba):
        // the explicit product cannot wrap.
        const uint64_t height = static_cast<uint64_t>(metadata.height);
        const uint64_t limit = std::numeric_limits<uint64_t>::max();
        if (height - 1 > (limit - row) / stride ||
            (height - 1) * stride + row > size) return KDC_INVALID_ARGUMENT;
        if (decoder->read_done) {
            *rows = 0;
            return decoder->read_status;
        }
        const size_t tight = static_cast<size_t>(row);
        std::vector<uint8_t> temp(tight * static_cast<size_t>(metadata.height), 0);
        const kodec::Status engine_status =
            webp && decoder->output.premultiplied == 1
                ? decoder->engine->decode_premul(temp.data(), temp.size(), tight)
                : decoder->output.frame == 0
                    ? decoder->engine->decode_rgba(temp.data(), temp.size(), tight)
                    : decoder->engine->decode_frame_rgba(temp.data(), temp.size(), tight, decoder->output.frame);
        int32_t delivered = decoder->engine->decoded_rows();
        if (delivered < 0) delivered = 0;
        if (delivered > metadata.height) delivered = metadata.height;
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
            : complete_buffer ? metadata.height : delivered;
        for (int32_t y = 0; y < rows_to_copy; ++y)
            std::memcpy(dst + static_cast<size_t>(y) * stride,
                        temp.data() + static_cast<size_t>(y) * tight, tight);
        const kdc_status result = map_decode(engine_status);
        decoder->read_done = true;
        decoder->read_status = result;
        *rows = engine_status == kodec::Status::Success ? metadata.height : delivered;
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
