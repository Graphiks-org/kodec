#include "kodec.h"

#include "codec_backend.h"
#include "jpeg_stream.h"
#include "png_stream.h"
#include "ring_buffer.h"
#include "sampled_grid.h"

#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include <vector>

namespace {

/* Engine codes -> kdc statuses. Open: INFO_READY on success; decode:
 * FRAME_DONE on success, otherwise the same correspondences as map_open.
 * InvalidConversion and Unimplemented are unmanaged features
 * (spec §6.5's UNSUPPORTED_FEATURE examples — since the K1 round: colour
 * conversion, APNG; four-component JPEG decodes), not invalid
 * arguments: they become KDC_UNSUPPORTED in both tables. LimitExceeded
 * (the engines' open-time dimension guards: libjpeg JPEG_MAX_DIMENSION,
 * WebP WEBP_MAX_DIMENSION canvas, the PNG envelope) is KDC_LIMIT in both. */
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
        case kodec::Status::LimitExceeded: return KDC_LIMIT;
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
        case kodec::Status::LimitExceeded: return KDC_LIMIT;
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
 * backend). Lossless JPEG (SOF3/SOF11) has no native scale at all: the
 * configure refuses with KDC_UNSUPPORTED (supports_scale, like animated
 * WebP). WebP use_scaling accepts any target: the exact proportional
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

/* Session core: the input accumulates in an input buffer, and the two
 * streaming formats advance BEFORE end of stream, each through its own
 * adapter over the buffer:
 *   - JPEG: JpegHeaderStream parses the headers through SOS with libjpeg's
 *     suspension protocol, re-runs the engine's open_jpeg over the bytes
 *     so far for the verdict (kdc_info at SOS [D6]), and CONTINUES into
 *     the decode phase: the same libjpeg state delivers scanlines into
 *     the session's staging canvas across pushes, before end of stream.
 *   - PNG: PngStream feeds libpng's progressive reader from the buffer;
 *     the verdict is the engine's read_header contract (true at the first
 *     IDAT header), rows are combined into the stream's staging canvas
 *     (armed at the first read or at end of stream — the deferred
 *     w×4×h allocation), and the stream itself becomes the decoder at end
 *     of stream (kdc_info at the first IDAT header [D6], a late eXIf
 *     ignored).
 *   - WebP keeps the whole-input path (D6: read entire at open; its
 *     read serves only after end of stream, unchanged).
 * Lazy open: kodec.h declares info/profile/frame/planes on a const
 * decoder, hence the mutable members. A definitive failed open is sticky:
 * its status is returned by every subsequent function; a transient
 * allocation failure is not (the adapters restart, the call is retried).
 *
 * Reads run in two regimes (one contract, kodec.h):
 *   - the streaming regime, entered by the first read BEFORE end of
 *     stream on a JPEG/PNG session: rows are delivered from the live
 *     decode as they stand, at most max_rows per call, resuming after the
 *     previous call, through end of stream;
 *   - the whole-frame regime otherwise (any format read only after end of
 *     stream): one read delivers the whole configured frame (max_rows
 *     must cover it), exactly the pre-streaming contract.
 * A configure re-arms either regime. */
struct kdc_decoder {
    mutable InputBuffer input;
    mutable std::unique_ptr<JpegHeaderStream> jpeg;  // JPEG sniffed: FF D8 FF
    mutable std::unique_ptr<kodec::PngStream> png;   // PNG sniffed: signature
    // The session's PNG stream, from sniff to free. Non-owning: the object
    // moves into the engine seat at the end-of-stream open (png releases)
    // and stays valid until the decoder is freed; the streaming regime
    // drives it through that handover.
    // The session's PNG stream, from sniff to free. Non-owning: the object
    // moves into the engine seat at the end-of-stream open (png releases)
    // and stays valid until the decoder is freed; the streaming regime
    // drives it through that handover, and a failed open nulls it (the
    // stream dies with its failed open — never a dangling seat). Mutable
    // like the engine seat itself: the lazy open runs on a const decoder.
    mutable kodec::PngStream* png_live = nullptr;
    bool eof = false;
    mutable bool opened = false;
    mutable kdc_status open_status = KDC_NEED_INPUT;
    mutable std::unique_ptr<kodec::Decoder> engine;
    kdc_output output{};
    bool configured = false;
    bool read_done = false;              // the frame's terminal status repeats
    kdc_status read_status = KDC_NEED_INPUT;  // terminal status to repeat
    // Output geometry resolved at configure: the native scale (the engine's
    // real output, den 1 = none) and the region — a rect in the OUTPUT
    // space (what output_size reports after configure) — applied
    // session-side over the staging before the copy to dst, for every
    // engine (spec §6.2: the result equals an engine crop).
    int32_t scale_num = 1;               // native scale numerator (1: none or WebP marker)
    int32_t scale_den = 1;               // native scale denominator (1: none, 8: JPEG n/8, 0: WebP exact target)
    int32_t out_width = 0, out_height = 0;
    bool region = false;                 // crop_* fields configured as a rect
    int32_t region_x = 0, region_y = 0, region_width = 0, region_height = 0;
    // Streaming regime (JPEG/PNG, entered by the first pre-EOF read and
    // kept through end of stream). staging is the JPEG decode target (the
    // PNG serves the stream's own canvas); delivered counts the region
    // rows already handed to the caller since the last configure; the
    // armed_* fields remember the decode geometry so a re-configure with a
    // different scale can restart the decode.
    bool streaming = false;
    bool decode_armed = false;
    int32_t armed_num = 1, armed_den = 1, armed_w = 0, armed_h = 0;
    std::vector<uint8_t> staging;
    int32_t delivered = 0;
};

namespace {

/* Single open at end of stream; makes the status sticky. `opened` is only
 * set after the open verdict: if it throws, the session stays "not yet
 * open" and the next function retries. The engines copy the bytes they
 * need at open (their stable copy), so the accumulated input is released
 * here — retained memory drops to the engine's (a JPEG streaming decode
 * has already settled its own stable copy: settle_eof ran before any
 * release). */
kdc_status ensure_open(const kdc_decoder* decoder) {
    if (decoder->opened) return decoder->open_status;
    if (decoder->png) {
        /* PNG: the stream IS the decoder. The canvas is armed as soon as
         * the IDAT header is reached — the streaming contract defers the
         * w×4×h allocation until the caller asks for rows or end of
         * stream — and the tail is fed with it in place. progress() then
         * settles the verdict — the engine's read_header contract (true
         * at the first IDAT header, whatever the pixels did after). An
         * allocation failure is transient: the session stays "not yet
         * open" and the next call replays the parse from byte 0. On the
         * final verdict the stream moves into the engine seat; the ring
         * is released (the canvas and metadata own what read needs, and
         * a settled stream is never driven again). */
        decoder->png->progress();
        if (!decoder->png->staging_ready() && decoder->png->header_seen()) {
            // Arm the deferred canvas from the walked IDAT header —
            // whether or not the animation's readiness has settled: the
            // resumed walk feeds the remaining chunks (the fcTL that
            // settles an undetermined frame-0 identity included) and the
            // settled verdict lands here, at end of stream.
            decoder->png->arm_canvas();
            decoder->png->progress();
        }
        const kodec::Status verdict = decoder->png->status();
        if (verdict == kodec::Status::OutOfMemory) return KDC_OUT_OF_MEMORY;
        if (verdict == kodec::Status::Success) {
            decoder->engine.reset(decoder->png.release());
            decoder->open_status = KDC_INFO_READY;
        } else {
            decoder->png.reset();
            decoder->png_live = nullptr;  // the stream died with its failed open: no dangling seat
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
    /* A JPEG streaming decode keeps reading from the RETAINED input after
     * end of stream (the regime continues through EOF): its stable copy
     * must be taken BEFORE the release below — an info/profile/configure/
     * output_size/frame/planes call at end of stream can precede the first
     * read, and releasing here would drop the ring's unconsumed bytes, so
     * the later settle would see an empty window and render a valid frame
     * TRUNCATED. A bad_alloc propagates (transient: opened stays false,
     * the whole open retries). Idempotent: the read path settles again. */
    if (decoder->streaming && decoder->jpeg != nullptr) decoder->jpeg->settle_eof();
    decoder->opened = true;
    decoder->input.consume(decoder->input.readable());
    decoder->input.release(decoder->input.consumed());
    return decoder->open_status;
}

/* Drives the streaming adapters before end of stream and classifies the
 * phase: KDC_INFO_READY once the headers are complete (the stream's
 * metadata is the verdict's — JPEG at SOS, PNG at the first IDAT header
 * [D6]); KDC_NEED_INPUT while suspended; KDC_OUT_OF_MEMORY on a transient
 * allocation failure; a definitive verdict is latched sticky (the same
 * bytes decide the end-of-stream open) and returned. */
kdc_status settle_pre_eof(const kdc_decoder* decoder, kodec::Status verdict) {
    if (verdict == kodec::Status::IncompleteInput) return KDC_NEED_INPUT;
    if (verdict == kodec::Status::OutOfMemory) return KDC_OUT_OF_MEMORY;
    decoder->opened = true;
    decoder->open_status = map_open(verdict);
    return decoder->open_status;
}

kdc_status stream_drive(const kdc_decoder* decoder) {
    if (decoder->jpeg) {
        if (decoder->jpeg->progress()) return KDC_INFO_READY;
        return settle_pre_eof(decoder, decoder->jpeg->status());
    }
    if (decoder->png) {
        if (decoder->png->progress()) return KDC_INFO_READY;
        return settle_pre_eof(decoder, decoder->png->status());
    }
    return KDC_NEED_INPUT;  // WebP: whole input at end of stream [D6]
}

/* The streaming read (see kodec.h): rows from the live decode, at most
 * max_rows per call, resuming after the previous call; *rows counts the
 * rows written by THIS call. */
kdc_status read_streaming(kdc_decoder* decoder, uint8_t* dst, size_t size, size_t stride,
                          int32_t max_rows, int32_t* rows) {
    const int32_t out_w = decoder->out_width, out_h = decoder->out_height;
    const bool region = decoder->region;
    const int32_t region_x = decoder->region_x, region_y = decoder->region_y;
    const int32_t region_w = region ? decoder->region_width : out_w;
    const int32_t region_h = region ? decoder->region_height : out_h;
    const uint64_t row = static_cast<uint64_t>(region_w) * 4u;
    if (stride < row) return KDC_INVALID_ARGUMENT;
    /* dst holds max_rows rows of stride (the streaming contract): only the
     * rows written by this call are touched. */
    const uint64_t limit = std::numeric_limits<uint64_t>::max();
    if (static_cast<uint64_t>(max_rows) - 1 > (limit - row) / stride ||
        (static_cast<uint64_t>(max_rows) - 1) * stride + row > size) return KDC_INVALID_ARGUMENT;
    /* The regime is entered only PAST the argument validation: a rejected
     * read must not flip the end-of-stream regime silently (the session
     * would take the streaming branch at EOF for a read that never
     * delivered anything). */
    decoder->streaming = true;
    if (decoder->read_done) {
        *rows = 0;
        return decoder->read_status;
    }
    *rows = 0;
    /* Drive the live decode, arming it on first use. */
    int32_t available = 0;         // staging rows holding decoded output
    bool frame_complete = false;   // the frame decoded complete (Success)
    bool settled = false;          // the frame verdict is final (truncated/corrupt)
    kdc_status verdict = KDC_NEED_INPUT;
    const uint8_t* source = nullptr;  // the staging canvas
    size_t source_stride = 0;
    bool adam7_extract = false;  // PNG Adam7 sampled: deliver via the kept-column extraction
    if (decoder->jpeg) {
        const size_t tight = static_cast<size_t>(out_w) * 4u;
        if (!decoder->decode_armed) {
            decoder->staging.assign(tight * static_cast<size_t>(out_h), 0);
            decoder->armed_num = decoder->scale_num;
            decoder->armed_den = decoder->scale_den;
            decoder->armed_w = out_w;
            decoder->armed_h = out_h;
            decoder->decode_armed = true;
        }
        decoder->jpeg->decode_begin(decoder->scale_num, decoder->scale_den,
                                    decoder->staging.data(), tight, out_w, out_h);
        const kodec::Status drive = decoder->jpeg->decode_drive(decoder->eof, &frame_complete);
        if (drive == kodec::Status::OutOfMemory) return KDC_OUT_OF_MEMORY;  // transient: retried
        available = decoder->jpeg->rows_written();
        if (available > out_h) available = out_h;
        source = decoder->staging.data();
        source_stride = tight;
        if (drive != kodec::Status::Success && drive != kodec::Status::IncompleteInput) {
            settled = true;        // definitive decode error
            verdict = map_decode(drive);
        } else if (decoder->eof && !frame_complete) {
            settled = true;        // end of stream: truncated (or corrupt) verdict
            verdict = map_decode(drive);
        }
    } else if (decoder->png_live != nullptr) {
        if (!decoder->png_live->frame0_is_default_image()) {
            /* The canvas rows are not the configured frame's pixels: the
             * frame-0 identity is undetermined (no fcTL yet) or the
             * animation's frames live in fdAT chunks — either way the
             * streaming regime has nothing truthful to deliver. The read
             * stays suspended (nothing written) until end of stream,
             * where the whole-frame path decodes the frame for real or
             * the animation's verdict settles. */
            return KDC_NEED_INPUT;
        }
        kodec::PngStream* png = decoder->png_live;
        if (!png->staging_ready()) png->arm_canvas();  // deferred canvas (limits first)
        png->progress();  // feeds; cheap once the tail is in
        available = png->canvas_rows();
        if (available > png->canvas_height()) available = png->canvas_height();
        source = png->canvas().data();
        source_stride = static_cast<size_t>(out_w) * 4u;
        /* The Adam7 sampled staging delivers through the kept-column
         * extraction (the partial-pass rows are full-width, one
         * definition with the whole-frame decode's delivery). */
        adam7_extract = png->sampled_interlaced();
        const kodec::Status s = png->settled_status();
        /* An animation's frame completes at END OF STREAM only: the
         * num_frames-vs-fcTL-count determination is a whole-stream
         * property, so a pre-EOF completion could be retracted by the
         * remaining chunks (the I-4 residue). A static image's rows
         * decide as they stand — the corpus-pinned behaviour. */
        frame_complete = s == kodec::Status::Success &&
                         (!decoder->png_live->animated() || decoder->eof);
        if (s == kodec::Status::ErrorInInput) {
            settled = true;        // the pixel phase died: no more rows will come
            verdict = KDC_CORRUPT;
        } else if (decoder->eof && s == kodec::Status::IncompleteInput) {
            settled = true;
            verdict = KDC_TRUNCATED;
        }
    } else {
        return KDC_INTERNAL;  // the streaming regime without a streaming adapter
    }
    /* Deliver: the region rows overlapping the available staging rows, at
     * most max_rows this call (the zero-filled staging stands in for rows
     * the engine never wrote). The staging rows available for delivery
     * start at region_y + delivered — the cursor is in region rows.
     * At end of stream the settled verdict leads the WHOLE frame across:
     * a settled TRUNCATED/CORRUPT delivers every remaining region row
     * from the staging (the prefill/zero fill beyond the decoded rows —
     * the whole-frame contract, PNG's partial Adam7 pixels of every
     * touched row included) instead of stopping at the decoded row count;
     * refusals (UNSUPPORTED, INVALID_ARGUMENT — kodec.h: nothing written)
     * keep the cap, and a complete frame needs no lift (its staging rows
     * already cover the request). */
    const bool delivers_settled = settled && (verdict == KDC_TRUNCATED || verdict == KDC_CORRUPT);
    const int32_t remaining = region_h - decoder->delivered;
    const int32_t in_staging = available - region_y - decoder->delivered;
    int32_t take = remaining < max_rows ? remaining : max_rows;
    if (!delivers_settled && take > in_staging) take = in_staging;
    if (take < 0) take = 0;
    if (take > 0) {
        const size_t cell = static_cast<size_t>(region_w) * 4u;
        if (adam7_extract) {
            /* The Adam7 sampled delivery: the kept-column extraction
             * (copy_row — one definition with decode_rgba's). The JPEG
             * path never sets the flag; the PNG unsampled and
             * non-interlaced-sampled stagings are plain row copies. */
            for (int32_t y = 0; y < take; ++y)
                decoder->png_live->copy_row(region_y + decoder->delivered + y, region_x, region_w,
                                            dst + static_cast<size_t>(y) * stride);
        } else {
            for (int32_t y = 0; y < take; ++y)
                std::memcpy(dst + static_cast<size_t>(y) * stride,
                            source + static_cast<size_t>(region_y + decoder->delivered + y) * source_stride +
                                static_cast<size_t>(region_x) * 4u,
                            cell);
        }
        decoder->delivered += take;
        *rows = take;
    }
    const bool drained = decoder->delivered >= region_h;
    if (settled) {
        /* The verdict leads as soon as it settles; the remaining decoded
         * rows drain under it, and it latches once everything is out. A
         * settled Success drains under KDC_ROWS until then. */
        if (drained || verdict != KDC_FRAME_DONE) {
            if (drained) {
                decoder->read_done = true;
                decoder->read_status = verdict;
            }
            return verdict;
        }
        return KDC_ROWS;
    }
    if (frame_complete) {
        if (drained) {
            decoder->read_done = true;
            decoder->read_status = KDC_FRAME_DONE;
            return KDC_FRAME_DONE;
        }
        return KDC_ROWS;  // the frame is in; the caller capped this delivery
    }
    if (take > 0) return KDC_ROWS;
    return KDC_NEED_INPUT;  // ring exhausted, decode suspended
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
                decoder->png_live = decoder->png.get();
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
            /* Streaming JPEG/PNG: the info is ready before EOF (JPEG at
             * SOS, PNG at the first IDAT header — the engine's read_header
             * contract [D6]). */
            const kdc_status ready = stream_drive(decoder);
            if (ready != KDC_INFO_READY) return ready;
            // Counts as the verdict's decoder reports them (a static
            // image: 1 frame, 0 extra loops — same at EOF). For PNG the
            // counts are the animation's header facts when the acTL
            // carries them (it precedes IDAT), identical pre-EOF and at
            // EOF — D6's field-by-field pin.
            if (decoder->jpeg) {
                fill_info(decoder->jpeg->metadata(), 1, 0, out);
            } else {
                fill_info(decoder->png->metadata(),
                          decoder->png->frame_count(), decoder->png->repetition_count(), out);
            }
            return KDC_INFO_READY;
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
    try {
        *written = 0;
        if (!decoder->eof) {
            /* The profile is stream metadata: served as soon as its bytes
             * are complete in the stream — the JPEG APP2 set at SOS, the
             * PNG iCCP before the first IDAT [D6] — before end of stream.
             * A definitive header verdict is sticky. */
            if (decoder->opened) return decoder->open_status;
            const kdc_status ready = stream_drive(decoder);
            if (ready != KDC_INFO_READY) return ready;
            const kodec::Metadata& metadata = decoder->jpeg
                ? decoder->jpeg->metadata() : decoder->png->metadata();
            *written = metadata.icc.size();
            if (capacity < metadata.icc.size()) return KDC_INVALID_ARGUMENT;
            if (!metadata.icc.empty()) std::memcpy(dst, metadata.icc.data(), metadata.icc.size());
            return KDC_INFO_READY;
        }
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

namespace {

/* The FrameMeta -> kdc_frame mapping, shared by the end-of-stream table read
 * and the pre-EOF default-image declaration (the disposal/blend conventions
 * are codec_backend.h's: 1/2/3 internal -> 0/1/2 ABI, 0=src 1=srcOver). */
void map_frame(const kodec::FrameMeta& meta, kdc_frame* out) {
    // disposal 1/2/3 -> NONE/BACKGROUND/PREVIOUS ; blend 0/1 -> OVER/SOURCE.
    *out = kdc_frame{meta.x, meta.y, meta.w, meta.h, meta.duration_ms,
                     static_cast<int32_t>(meta.disposal) - 1,
                     meta.blend == 1 ? static_cast<int32_t>(KDC_BLEND_SOURCE)
                                     : static_cast<int32_t>(KDC_BLEND_OVER),
                     meta.required_frame};
}

}  // namespace

kdc_status kdc_decoder_frame(const kdc_decoder* decoder, int32_t index, kdc_frame* out) {
    if (!decoder || !out) return KDC_INVALID_ARGUMENT;
    if (!decoder->eof) {
        /* A definitive header verdict sticks through every call (kodec.h):
         * the frame read returns the same mapped status the info does —
         * `status()` outside Success/IncompleteInput is exactly a settled
         * refusal (the APNG scan's acTL lie, the interlaced refusal, the
         * envelope) or the transient allocation refusal, which
         * `settle_pre_eof` maps without sticking. */
        kodec::PngStream* png = decoder->png_live;
        if (png != nullptr &&
            png->status() != kodec::Status::Success &&
            png->status() != kodec::Status::IncompleteInput) {
            return settle_pre_eof(decoder, png->status());
        }
        /* The one headers-known exception to the end-of-stream gate (the C2
         * fill): an animated PNG whose default image is frame 0 — its fcTL
         * precedes IDAT [D6], so the frame-0 declaration (the duration
         * included) is settled once the headers are — and cannot be
         * retracted by the stream's remainder (exactly one pre-IDAT fcTL
         * may exist, the spec pins it to frame 0). The exception answers
         * ONLY on settled-READY headers (header_seen + Success — the D6
         * withholding: the acTL/fcTL feed before the IDAT header, but the
         * declaration never outruns the info verdict; a refused scan never
         * serves). Everything else stays gated: the table rows of a
         * later-layout fcTL arrive after the IDAT header, and a static
         * image has no table at all. The declaration is pure table data —
         * no open, no canvas, nothing armed. */
        if (png != nullptr && index == 0 && png->header_seen() &&
            png->status() == kodec::Status::Success &&
            png->animated() && png->frame0_is_default_image()) {
            kodec::FrameMeta meta{};
            if (png->frame_info(0, &meta)) {
                map_frame(meta, out);
                return KDC_INFO_READY;
            }
        }
        return KDC_NEED_INPUT;
    }
    try {
        const kdc_status status = ensure_open(decoder);
        if (!decoder->engine) return status;
        const auto& engine = *decoder->engine;
        if (index < 0 || index >= engine.frame_count()) return KDC_INVALID_ARGUMENT;
        kodec::FrameMeta meta{};
        // The frame table: an engine that describes the frame maps it
        // (animated WebP, animated PNG — a single-fdAT-frame animation
        // included, whose table is real even though the count is 1); a
        // static image (or an engine without a table) gets a single
        // synthesized frame over the encoded size. A count the table
        // cannot describe is a TRUNCATED animation — the container ended
        // before the frame's fcTL arrived; never a synthesized frame for
        // a declared one.
        if (engine.frame_info(index, &meta)) {
            map_frame(meta, out);
        } else if (engine.frame_count() > 1) {
            return KDC_TRUNCATED;
        } else {
            *out = kdc_frame{0, 0, engine.metadata().width, engine.metadata().height,
                             0, KDC_DISPOSE_NONE, KDC_BLEND_SOURCE, -1};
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
    try {
        /* The verdict's metadata wherever the session holds it: the engine
         * at end of stream, else the streaming adapter — a configure is
         * served BEFORE end of stream once the headers are READY (JPEG at
         * SOS, PNG at the first IDAT header [D6]); WebP keeps the
         * whole-input path. A definitive header verdict is sticky. */
        const kodec::Metadata* metadata = nullptr;
        int frame_count = 1;
        bool scale_ok = false;
        if (!decoder->eof) {
            if (decoder->opened) return decoder->open_status;
            const kdc_status ready = stream_drive(decoder);
            if (ready != KDC_INFO_READY) return ready;
            if (decoder->jpeg) {
                metadata = &decoder->jpeg->metadata();
                scale_ok = decoder->jpeg->scale_supported();
            } else {
                metadata = &decoder->png->metadata();
                scale_ok = false;  // PNG has no engine scale
            }
        } else {
            const kdc_status status = ensure_open(decoder);
            if (!decoder->engine) return status;
            metadata = &decoder->engine->metadata();
            frame_count = decoder->engine->frame_count();
            scale_ok = decoder->engine->supports_scale();
        }
        if (output->premultiplied != 0 && output->premultiplied != 1) return KDC_INVALID_ARGUMENT;
        if (output->frame < 0 || output->frame >= frame_count) return KDC_INVALID_ARGUMENT;
        if (output->max_width < 0 || output->max_height < 0) return KDC_INVALID_ARGUMENT;
        // The sampled row-skip intent (kdc_output.sample_size): 0/1 keeps
        // the exact current behavior; n >= 2 validates in format scope and
        // exclusivity below and RESOLVES to the phase-grid geometry (the
        // rounded size) instead of the scaling resolution.
        if (output->sample_size < 0) return KDC_INVALID_ARGUMENT;
        const int32_t effective_sample = output->sample_size < 1 ? 1 : output->sample_size;
        const bool sampling = effective_sample >= 2;
        if (sampling) {
            // Mutually exclusive with the native scale and with the region
            // (kodec.h): the sampled grid IS the output geometry — a max
            // bound or a rect on top of it is not a defined contract.
            if (output->max_width != 0 || output->max_height != 0) return KDC_INVALID_ARGUMENT;
            if (output->crop_x != 0 || output->crop_y != 0 ||
                output->crop_width != 0 || output->crop_height != 0) return KDC_INVALID_ARGUMENT;
            // The format scope (kodec.h): PNG — static (non-interlaced and
            // Adam7 alike) and animated, the factor from the canvas IHDR.
            // JPEG keeps its native N/8 route (max_width/max_height) and
            // WebP never samples. An animation over an INTERLACED base is
            // outside the managed decode scope before any of this — its
            // KDC_UNSUPPORTED verdict (the animation's own) answers every
            // configure through the sticky open.
            if (metadata->format != 0) return KDC_UNSUPPORTED;
        }
        // Scaling is engine-native where it exists (JPEG n/8 scale_num/
        // scale_denom, WebP use_scaling — static images only) and refused
        // where it does not (PNG, animated WebP, lossless JPEG —
        // KDC_UNSUPPORTED). choose_scale ALWAYS resolves a geometry: even
        // when the request is smaller than the finest native scale, the
        // finest scale is delivered (never KDC_INVALID_ARGUMENT).
        const bool scaling = output->max_width != 0 || output->max_height != 0;
        int32_t num = 1, den = 1, out_w = metadata->width, out_h = metadata->height;
        if (scaling) {
            if (!scale_ok) return KDC_UNSUPPORTED;
            choose_scale(metadata->format, metadata->width, metadata->height,
                         output->max_width, output->max_height, &num, &den, &out_w, &out_h);
        }
        // The sampled geometry: the walk's rounded size (the exact integer
        // port shared with the stream, sampled_grid.h) — output_size
        // reports it and the reads deliver exactly it.
        if (sampling) {
            out_w = kodec::rounded_dim(metadata->width, effective_sample);
            out_h = kodec::rounded_dim(metadata->height, effective_sample);
        }
        // Region: all four fields 0 = the whole output (an origin without a
        // rect is refused); otherwise a positive rect in the OUTPUT space —
        // the geometry output_size reports after configure (native scale
        // first, then the rect is cut out of the scaled staging; identity
        // without scaling). int64 arithmetic, so crop_x + crop_width
        // cannot wrap.
        int32_t rx = 0, ry = 0, rw = out_w, rh = out_h;
        const bool region = output->crop_width != 0 || output->crop_height != 0;
        if (region) {
            if (output->crop_x < 0 || output->crop_y < 0 ||
                output->crop_width <= 0 || output->crop_height <= 0 ||
                static_cast<int64_t>(output->crop_x) + output->crop_width > out_w ||
                static_cast<int64_t>(output->crop_y) + output->crop_height > out_h)
                return KDC_INVALID_ARGUMENT;
            rx = output->crop_x;
            ry = output->crop_y;
            rw = output->crop_width;
            rh = output->crop_height;
        } else if (output->crop_x != 0 || output->crop_y != 0) {
            return KDC_INVALID_ARGUMENT;
        }
        // The transmission (the design §4.6): the factor reaches the stream
        // BEFORE the deferred staging canvas arms (the first pre-EOF read
        // or the end-of-stream open) — the sampling decision is what the
        // staging geometry becomes, so a sampled session never materializes
        // the full w*4*h staging. Before end of stream a changed factor
        // after the decode armed restarts the decode over the retained
        // input (the jpeg->decode_reset mirror: the replay re-parses from
        // byte 0 and re-arms with the new factor on the next drive). At end
        // of stream the settled canvas cannot re-materialize the skipped
        // rows: a changed factor is refused (the same factor re-configures
        // freely). The refusal — like every validation above — leaves the
        // session's configure state untouched.
        if (decoder->png != nullptr) {
            if (decoder->png->staging_ready() && decoder->png->sample_size() != effective_sample)
                decoder->png->restart();
            decoder->png->set_sample_size(effective_sample);
        } else if (decoder->png_live != nullptr &&
                   decoder->png_live->sample_size() != effective_sample) {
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
        // newly configured frame. In the streaming regime the delivery
        // restarts, and a changed decode geometry (native scale) restarts
        // the decode itself over the retained input.
        decoder->read_done = false;
        decoder->read_status = KDC_NEED_INPUT;
        decoder->delivered = 0;
        if (decoder->decode_armed &&
            (decoder->armed_num != num || decoder->armed_den != den ||
             decoder->armed_w != out_w || decoder->armed_h != out_h)) {
            decoder->decode_armed = false;
            decoder->staging.clear();
            decoder->staging.shrink_to_fit();
            if (decoder->jpeg) decoder->jpeg->decode_reset();
        }
        return KDC_INFO_READY;
    } catch (const std::bad_alloc&) {
        return KDC_OUT_OF_MEMORY;
    } catch (...) {
        return KDC_INTERNAL;
    }
}

kdc_status kdc_decoder_output_size(const kdc_decoder* decoder, int32_t* width, int32_t* height) {
    if (!decoder || !width || !height) return KDC_INVALID_ARGUMENT;
    try {
        if (!decoder->eof) {
            /* Served from the stream once the headers are READY: the
             * configured (scale → region) geometry after a configure, the
             * encoded size before. */
            if (decoder->opened) return decoder->open_status;
            const kdc_status ready = stream_drive(decoder);
            if (ready != KDC_INFO_READY) return ready;
            const kodec::Metadata& metadata = decoder->jpeg
                ? decoder->jpeg->metadata() : decoder->png->metadata();
            if (decoder->configured) {
                *width = decoder->region ? decoder->region_width : decoder->out_width;
                *height = decoder->region ? decoder->region_height : decoder->out_height;
            } else {
                *width = metadata.width;
                *height = metadata.height;
            }
            return KDC_INFO_READY;
        }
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

/* The whole-frame read (the pre-streaming contract): temporary buffer of
 * the engine output (out_width × 4 × out_height — the native scale when
 * configured), whole decode, then copy of the REGION rows (the whole image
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
    try {
        if (!decoder->eof) {
            /* Streaming read before end of stream: served by the JPEG/PNG
             * adapters once the headers are READY [D6] — rows as they
             * stand, max_rows per call, KDC_ROWS/NEED_INPUT. A definitive
             * header verdict is sticky; WebP keeps the whole-input path
             * (nothing to serve before end of stream). */
            if (decoder->opened) return decoder->open_status;
            const kdc_status ready = stream_drive(decoder);
            if (ready != KDC_INFO_READY) return ready;
            if (!decoder->configured) return KDC_INVALID_ARGUMENT;
            return read_streaming(decoder, dst, size, stride, max_rows, rows);
        }
        if (decoder->streaming && decoder->jpeg != nullptr) {
            /* A streaming regime entered before end of stream continues
             * through it. The decode's stable input copy is taken BEFORE
             * any ensure_open (whose open releases the ring); the engine
             * is not needed: the remaining rows drain from the live
             * decode. *rows is defined on every outcome once the read is
             * underway (kodec.h: PNG/JPEG write nothing on OOM): zeroed
             * before the settle, whose transient failure returns without
             * delivering. */
            *rows = 0;
            decoder->jpeg->settle_eof();
            if (!decoder->configured) return KDC_INVALID_ARGUMENT;
            return read_streaming(decoder, dst, size, stride, max_rows, rows);
        }
        const kdc_status status = ensure_open(decoder);
        if (!decoder->engine) return status;
        /* The streaming regime continues through end of stream ONLY for
         * the frame whose pixels the live decode actually produces: the
         * default image, when the animation declared it as frame 0 (a
         * static image included). Any other configured frame — frame ≥ 1
         * of an animation, or frame 0 of an animation whose frames live
         * entirely in fdAT chunks — decodes through the whole-frame path
         * below (I-1: the regime never re-serves the base image for
         * another frame, and never reports a frame complete that the
         * regime cannot decode). */
        if (decoder->streaming && decoder->png_live != nullptr &&
            decoder->output.frame == 0 && decoder->png_live->frame0_is_default_image()) {
            if (!decoder->configured) return KDC_INVALID_ARGUMENT;
            return read_streaming(decoder, dst, size, stride, max_rows, rows);
        }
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
        // Frame 0 is the default image (its pixels ARE the base decode)
        // unless the animation's frames live entirely in fdAT chunks —
        // then even frame 0 decodes through the frame path (the frame-0
        // dispatch must never serve the default image as a frame that is
        // not it). JPEG/WebP/static PNG: always true.
        const bool frame0_default = decoder->png_live == nullptr ||
                                    decoder->png_live->frame0_is_default_image();
        const kodec::Status engine_status =
            webp && decoder->output.premultiplied == 1
                ? scaled ? decoder->engine->decode_scaled_premul(temp.data(), temp.size(), tight,
                                                                  decoder->scale_num, decoder->scale_den,
                                                                  out_w, out_h)
                         : decoder->engine->decode_premul(temp.data(), temp.size(), tight)
                : (decoder->output.frame == 0 && frame0_default)
                    ? scaled ? decoder->engine->decode_scaled_rgba(temp.data(), temp.size(), tight,
                                                                   decoder->scale_num, decoder->scale_den,
                                                                   out_w, out_h)
                             : decoder->engine->decode_rgba(temp.data(), temp.size(), tight)
                    : decoder->engine->decode_frame_rgba(temp.data(), temp.size(), tight, decoder->output.frame);
        // Refusals decode nothing: *rows is forced to 0 (kodec.h), so a
        // stale engine row count can never dress a refusal up as a
        // delivery.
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
        // Unimplemented — animated WebP premultiplied, lossless
        // JPEG scaling, to-srgb colour conversion: spec §6.5) decode
        // nothing: no row can be written.
        const bool refusal = engine_status == kodec::Status::InvalidConversion ||
                             engine_status == kodec::Status::Unimplemented;
        if (refusal) delivered = 0;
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

/* Raw YUV planes of a JPEG, instead of RGBA rows. Sizes: those of
 * kdc_planes. Full-frame: the configured scale and region do NOT apply
 * (planes always cover the whole encoded image). */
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
        const uint64_t chroma_height = (static_cast<uint64_t>(metadata.height) + chroma_height_divisor(chroma) - 1) /
                                       chroma_height_divisor(chroma);
        // The minima are rows × stride, NOT (rows − 1) × stride + line width:
        // libjpeg IDCTs the whole 8-wide block of width_in_blocks on EVERY
        // produced row, the last valid one included, so each written row
        // occupies the whole stride and the block padding right of the last
        // line lives INSIDE the strides (plan-5 §12 obligation — the
        // exact-line minimum let that padding land stride − lineWidth bytes
        // past the caller's buffer; the backend's scratch row only shields
        // rows below the image).
        const uint64_t need_y = static_cast<uint64_t>(metadata.height) * stride_y;
        const uint64_t need_u = chroma_height * stride_u;
        const uint64_t need_v = chroma_height * stride_v;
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
