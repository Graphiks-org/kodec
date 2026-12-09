#include "jpeg_stream.h"

#include <cstddef>
#include <cstdint>
#include <new>
#include <setjmp.h>

extern "C" {
#include "jpeglib.h"
#include "jerror.h"
}

namespace {

/* Error confinement mirrors the engine (jpeg_backend.cpp): each setjmp
 * leaf contains only trivial locals, so neither a library longjmp nor our
 * callbacks cross a C++ destructor or escape this file. */
struct JpegError { jpeg_error_mgr base; jmp_buf jump; };
void jpeg_failure(j_common_ptr c) { longjmp(reinterpret_cast<JpegError*>(c->err)->jump, 1); }
void jpeg_quiet(j_common_ptr) {}
/* Same mapping as the engine's failure(): the libjpeg dimension guard
 * (JPEG_MAX_DIMENSION, jdinput.c) is a limit, not a data error — the
 * session maps LimitExceeded to KDC_LIMIT. */
kodec::Status failure(const JpegError& e) {
    if (e.base.msg_code == JERR_OUT_OF_MEMORY) return kodec::Status::OutOfMemory;
    if (e.base.msg_code == JERR_IMAGE_TOO_BIG) return kodec::Status::LimitExceeded;
    return kodec::Status::InvalidInput;
}
/* Pinned original aborts pathological progressive inputs at scan 100 (the
 * engine's jpeg_progress). */
void jpeg_progress(j_common_ptr c) {
    if (reinterpret_cast<j_decompress_ptr>(c)->input_scan_number >= 100) jpeg_failure(c);
}

/* Source manager over the input's unread window. The window is re-armed
 * (next_input_byte/bytes_in_buffer) by resume()/decode_drive before every
 * libjpeg resume; the callbacks only carry suspension state:
 *   - fill_input_buffer: FALSE — the window is dry, the parse suspends
 *     (the session pushes more bytes and calls progress()/decode_drive
 *     again);
 *   - skip_input_data: consumes within the window; a skip that runs past
 *     it consumes the remainder of the window and carries the rest in
 *     pending_skip — libjpeg's skip_variable calls skip_input_data once
 *     and does not loop — applied to the next window by the re-arm. */
struct RingSource {
    jpeg_source_mgr base{};
    size_t pending_skip = 0;
};

void source_init(j_decompress_ptr) {}
boolean source_fill(j_decompress_ptr) {
    /* Suspension: like the engine's fill, never invent EOI or bytes — but
     * unlike the engine (whose whole-buffer suspensions are terminal), a
     * resumable suspension must NOT touch the struct's restart point:
     * bytes read speculatively since the last INPUT_SYNC (libjpeg reads
     * through local copies) are re-read on resume. The re-arm from the
     * input's read position, which reconciles exactly to the restart
     * point, continues the stream in order whatever the push pattern was. */
    return FALSE;
}
void source_skip(j_decompress_ptr c, long count) {
    if (count <= 0) return;
    auto* source = reinterpret_cast<RingSource*>(c->src);
    if (static_cast<size_t>(count) <= c->src->bytes_in_buffer) {
        c->src->next_input_byte += count;
        c->src->bytes_in_buffer -= static_cast<size_t>(count);
        return;
    }
    count -= static_cast<long>(c->src->bytes_in_buffer);
    c->src->next_input_byte += c->src->bytes_in_buffer;
    c->src->bytes_in_buffer = 0;
    source->pending_skip += static_cast<size_t>(count);
}
void source_term(j_decompress_ptr) {}

}  // namespace

/* The owner lives in the session's stream object, across suspensions —
 * hence global scope: the header holds a pointer to it. Its constructor
 * only wires POD fields; jpeg_create_decompress runs inside the setjmp
 * leaf (first resume), where its allocation failures are confined. */
struct JpegHeaderOwner {
    jpeg_decompress_struct c{}; JpegError e{}; RingSource source{}; jpeg_progress_mgr progress{};
    bool created = false;
    JpegHeaderOwner() {
        c.err = jpeg_std_error(&e.base); e.base.error_exit = jpeg_failure;
        e.base.output_message = jpeg_quiet;
        source.base.init_source = source_init; source.base.fill_input_buffer = source_fill;
        source.base.skip_input_data = source_skip;
        source.base.resync_to_restart = jpeg_resync_to_restart;
        source.base.term_source = source_term;
        progress.progress_monitor = jpeg_progress;
    }
    ~JpegHeaderOwner() { if (c.mem) jpeg_destroy_decompress(&c); }
};

namespace {

/* One libjpeg resume step: create once (the progress monitor and marker
 * saves of the engine's header_leaf), then jpeg_read_header — the
 * engine's own protocol, suspending and resuming in DSTATE_INHEADER. */
kodec::Status header_leaf(JpegHeaderOwner* o) {
    if (setjmp(o->e.jump)) return failure(o->e);
    if (!o->created) {
        jpeg_create_decompress(&o->c);
        o->c.src = &o->source.base;
        o->c.progress = &o->progress;
        jpeg_save_markers(&o->c, JPEG_APP0 + 1, 0xffff);
        jpeg_save_markers(&o->c, JPEG_APP0 + 2, 0xffff);
        o->created = true;
    }
    return jpeg_read_header(&o->c, TRUE) == JPEG_HEADER_OK ? kodec::Status::Success
                                                           : kodec::Status::IncompleteInput;
}

}  // namespace

JpegHeaderStream::JpegHeaderStream(InputBuffer& ring) : ring_(ring), owner_(new JpegHeaderOwner) {}

JpegHeaderStream::~JpegHeaderStream() {
    delete owner_;
}

/* Re-arms the source window: slides the input past a skip that ran past
 * the previous window (while the skipped span exceeds the pushed bytes,
 * the parse stays suspended inside that marker), then hands the unread
 * window to libjpeg. */
void JpegHeaderStream::rearm_window() {
    JpegHeaderOwner* o = owner_;
    if (o->source.pending_skip > 0) {
        uint8_t* data = nullptr;
        size_t size = 0;
        window(&data, &size);
        const size_t take = size < o->source.pending_skip ? size : o->source.pending_skip;
        advance(take);
        o->source.pending_skip -= take;
    }
    uint8_t* data = nullptr;
    size_t size = 0;
    window(&data, &size);
    o->source.base.next_input_byte = data;
    o->source.base.bytes_in_buffer = size;
}

/* Reconcile: the struct's bytes_in_buffer holds the last INPUT_SYNC
 * restart point (libjpeg reads through local copies; a suspension leaves
 * the speculative bytes to be re-read) — everything between it and the
 * window start was digested: read and synced, or swallowed by a skip
 * (whose past-the-end remainder waits in pending_skip, applied at the
 * next re-arm). */
void JpegHeaderStream::reconcile_window(size_t handed) {
    advance(handed - owner_->source.base.bytes_in_buffer);
}

kodec::Status JpegHeaderStream::resume() {
    JpegHeaderOwner* o = owner_;
    rearm_window();
    if (o->source.pending_skip > 0) return kodec::Status::IncompleteInput;
    uint8_t* data = nullptr;
    size_t size = 0;
    window(&data, &size);
    const kodec::Status status = header_leaf(o);
    reconcile_window(size);
    return status;
}

bool JpegHeaderStream::progress() {
    if (state_ == State::Ready || state_ == State::Failed) return state_ == State::Ready;
    if (state_ == State::Parsing) {
        /* After a double allocation fault the owner is null (see below):
         * the replacement is allocated BEFORE any resume, so resume() is
         * never entered with a null or poisoned owner; a fresh owner runs
         * jpeg_create_decompress on its first leaf, a clean restart over
         * the rewound input. */
        if (owner_ == nullptr) {
            try {
                owner_ = new JpegHeaderOwner;
            } catch (const std::bad_alloc&) {
                status_ = kodec::Status::OutOfMemory;
                return false;  // input already rewound, state_ still Parsing
            }
        }
        const kodec::Status status = resume();
        if (status == kodec::Status::OutOfMemory) {
            /* Transient (libjpeg allocation failure longjmp'd out of the
             * header leaf): the parse state is undefined after the jump —
             * discard it wholesale and restart from byte 0 on the next
             * progress call. The replacement owner is allocated BEFORE the
             * teardown; if even that allocation fails, the poisoned owner
             * is destroyed too (never re-entered) and left null, the input
             * is rewound, and the next call retries the allocation first. */
            JpegHeaderOwner* fresh = nullptr;
            try {
                fresh = new JpegHeaderOwner;
            } catch (const std::bad_alloc&) {
                delete owner_;   // destructor guards c.mem (jpeg_destroy)
                owner_ = nullptr;
                rewind_input();  // resume() already consumed the digested prefix
                status_ = kodec::Status::OutOfMemory;
                return false;
            }
            delete owner_;
            owner_ = fresh;
            rewind_input();  // parse restarts at the first retained byte
            status_ = kodec::Status::OutOfMemory;
            return false;
        }
        if (status != kodec::Status::Success) {
            status_ = status;
            if (status != kodec::Status::IncompleteInput) state_ = State::Failed;
            return false;
        }
        state_ = State::Headers;  // libjpeg is at SOS; the verdict remains
    }
    /* Headers through SOS parsed: the engine's own open runs over the
     * bytes accumulated so far — its parsing stops at SOS — so the
     * verdict (status, Exif origin, ICC) matches the end-of-stream open.
     * The decoder is not retained; its scale capability is. */
    const uint8_t* data = nullptr;
    size_t size = 0;
    whole_input(&data, &size);
    const kodec::OpenResult verdict = kodec::open_jpeg(data, size);
    if (!verdict.decoder) {
        if (verdict.status == kodec::Status::OutOfMemory) {
            /* Transient: open_jpeg owns its libjpeg state, ours is intact
             * and the input is unconsumed — the next progress call simply
             * retries the verdict. */
            status_ = kodec::Status::OutOfMemory;
            return false;
        }
        status_ = verdict.status;
        state_ = State::Failed;
        return false;
    }
    status_ = kodec::Status::Success;
    metadata_ = verdict.decoder->metadata();  // bad_alloc: retried via Headers
    frame_count_ = verdict.decoder->frame_count();
    repetition_count_ = verdict.decoder->repetition_count();
    scale_supported_ = verdict.decoder->supports_scale();
    state_ = State::Ready;
    return true;
}

/* ---- Decode phase ---- */

void JpegHeaderStream::settle_eof() {
    if (eof_) return;
    const uint8_t* data = nullptr;
    size_t size = 0;
    ring_.whole(&data, &size);
    /* eof_ moves AFTER the copy: a transient allocation failure must
     * leave the stream unsettled (eof_ false, the ring untouched) so the
     * next settle retries — an early eof_ would strand an empty stable
     * buffer behind a settled stream, a silent truncation (kodec.h: a
     * transient allocation failure is not sticky). vector::assign is
     * strong for these trivial bytes: it throws before touching the old
     * contents. */
    stable_.assign(data, data + size);
    eof_ = true;
    /* The unread window is libjpeg's restart point: the stable copy
     * resumes the source exactly there. */
    stable_pos_ = size - ring_.readable();
}

void JpegHeaderStream::decode_begin(int num, int den, uint8_t* dst, size_t stride,
                                    int out_width, int out_height) {
    num_ = num;
    den_ = den;
    dst_ = dst;
    stride_ = stride;
    expected_w_ = out_width;
    expected_h_ = out_height;
    if (phase_ == Phase::Idle) phase_ = Phase::Starting;
}

void JpegHeaderStream::decode_reset() {
    /* Wholesale teardown back to the parse phase (a re-configure with a
     * different native scale): the fresh owner is allocated BEFORE the
     * poisoned one is destroyed (the double-fault guarantee), and the
     * retained input replays from byte 0 — deterministic like any other
     * restart. */
    JpegHeaderOwner* fresh = nullptr;
    try {
        fresh = new JpegHeaderOwner;
    } catch (const std::bad_alloc&) {
        delete owner_;   // destructor guards c.mem (jpeg_destroy)
        owner_ = nullptr;
        rewind_input();
        state_ = State::Parsing;
        status_ = kodec::Status::IncompleteInput;
        phase_ = Phase::Idle;
        rows_written_ = 0;
        last_scan_ = 0;
        output_open_ = false;
        progressive_ = false;
        cmyk_ = false;
        cmyk_row_.clear();
        cmyk_row_.shrink_to_fit();
        decode_status_ = kodec::Status::IncompleteInput;
        return;
    }
    delete owner_;
    owner_ = fresh;
    rewind_input();
    state_ = State::Parsing;
    status_ = kodec::Status::IncompleteInput;
    phase_ = Phase::Idle;
    rows_written_ = 0;
    last_scan_ = 0;
    output_open_ = false;
    progressive_ = false;
    cmyk_ = false;
    cmyk_row_.clear();
    cmyk_row_.shrink_to_fit();
    decode_status_ = kodec::Status::IncompleteInput;
}

kodec::Status JpegHeaderStream::decode_drive(bool eof, bool* frame_complete) {
    *frame_complete = phase_ == Phase::Done;
    if (phase_ == Phase::Done) return kodec::Status::Success;
    if (phase_ == Phase::Dead) return decode_status_;
    /* After a wholesale restart the parse re-runs first: progress()
     * drives Parsing → Headers → Ready over the same bytes. */
    if (state_ != State::Ready && !progress()) return status_;
    if (owner_ == nullptr) return kodec::Status::OutOfMemory;  // double-fault: the next call retries the owner
    if (phase_ == Phase::Idle) phase_ = Phase::Starting;
    JpegHeaderOwner* o = owner_;
    if (setjmp(o->e.jump)) {
        /* libjpeg jumped out of the decode. A transient allocation
         * failure discards the state wholesale (the armed settings
         * survive; the next call re-parses and re-enters Starting) —
         * retryable like every other OOM. A data error settles the phase
         * dead. */
        const kodec::Status mapped = failure(o->e);
        if (mapped == kodec::Status::OutOfMemory) {
            decode_reset();
            return kodec::Status::OutOfMemory;
        }
        phase_ = Phase::Dead;
        decode_status_ = mapped;
        return mapped;
    }
    auto* c = &o->c;
    /* Re-arm the source window for this drive (the skip carry first). */
    rearm_window();
    if (o->source.pending_skip > 0) {
        if (eof) {
            phase_ = Phase::Dead;
            decode_status_ = kodec::Status::IncompleteInput;
            return decode_status_;
        }
        return kodec::Status::IncompleteInput;
    }
    uint8_t* window_data = nullptr;
    size_t window_size = 0;
    window(&window_data, &window_size);
    const size_t handed = window_size;
    if (phase_ == Phase::Starting) {
        /* The engine's color-space gate (jpeg_backend pixels_leaf), at the
         * same point of the same protocol — between read_header and
         * start_decompress. Four-component JPEG is decoded since the K1
         * round: CMYK and YCCK map to the library's CMYK output (libjpeg
         * converts YCCK→CMYK itself, jdcolor's ycck_cmyk_convert) and the
         * row loop converts to RGBA below — byte-parity with the original
         * oracle's captures (test-data/expected.json). Everything else the
         * engine does not manage is still refused with InvalidConversion
         * (the session maps it to KDC_UNSUPPORTED): without the gate,
         * libjpeg's own refusal (JERR_CONVERSION_NOTIMPL) would surface as
         * a generic data error (KDC_CORRUPT) — a verdict the engine never
         * gives for these bytes. */
        const bool cmyk = c->jpeg_color_space == JCS_CMYK || c->jpeg_color_space == JCS_YCCK;
        if (c->jpeg_color_space != JCS_RGB && c->jpeg_color_space != JCS_YCbCr &&
            c->jpeg_color_space != JCS_GRAYSCALE && !cmyk) {
            phase_ = Phase::Dead;
            decode_status_ = kodec::Status::InvalidConversion;
            return decode_status_;
        }
        /* The engine's pixel-leaf settings, between read_header and
         * start_decompress (num=den=1 is the library default: the
         * unscaled path is untouched). */
        c->out_color_space = cmyk ? JCS_CMYK : JCS_EXT_RGBA;
        cmyk_ = cmyk;
        if (cmyk) {
            /* The libjpeg rows are four-component; the staging canvas is
             * RGBA. One scratch row converts through — allocated BEFORE
             * jpeg_start_decompress, so a denial (bad_alloc propagating to
             * the session's KDC_OUT_OF_MEMORY) leaves the phase at Starting
             * with no library state advanced: the retry re-enters Starting
             * cleanly and deterministically. A library longjmp LATER in the
             * leaf crosses no destructor: the scratch is a member holding
             * plain bytes, not a leaf-local. */
            cmyk_row_.assign(static_cast<size_t>(expected_w_) * 4u, 0);
        }
        c->scale_num = num_;
        c->scale_denom = den_;
        c->dct_method = JDCT_ISLOW;
        c->do_fancy_upsampling = TRUE;
        c->buffered_image = c->progressive_mode;
        progressive_ = c->progressive_mode != 0;
        if (!jpeg_start_decompress(c)) {
            /* Suspended (or, at end of stream, truncated before any
             * output row — zero rows delivered, the engine's verdict). */
            reconcile_window(handed);
            if (!eof) return kodec::Status::IncompleteInput;
            phase_ = Phase::Dead;
            decode_status_ = kodec::Status::IncompleteInput;
            return decode_status_;
        }
        /* The engine's real output must equal the caller's resolved
         * geometry (ceil(dim*num/den)); any mismatch — a clamped fraction
         * above all — would overflow the tightly sized staging: refuse
         * before writing a single byte. */
        if (c->output_width != expected_w_ || c->output_height != expected_h_) {
            phase_ = Phase::Dead;
            decode_status_ = kodec::Status::InvalidParameters;
            return decode_status_;
        }
        phase_ = Phase::Rows;
    }
    if (progressive_) {
        /* Buffered-image mode: drive the scans; rows render at the last
         * complete scan (jpeg_start_output per complete scan). */
        while (!jpeg_input_complete(c)) {
            jpeg_progress(reinterpret_cast<j_common_ptr>(c));
            const int result = jpeg_consume_input(c);
            if (result == JPEG_SUSPENDED) {
                reconcile_window(handed);
                if (!eof) return kodec::Status::IncompleteInput;
                /* End of stream mid-scans: the last complete scan renders
                 * over the arrived bytes (the engine's truncated read
                 * fallback); the frame settles truncated below. */
                if (last_scan_ == 0) {
                    /* No scan ever completed (the engine's pixels_leaf
                     * `!last` verdict): nothing can render — entering
                     * jpeg_read_scanlines without a jpeg_start_output is
                     * a libjpeg state error (JERR_BAD_STATE), a CORRUPT
                     * the engine never gives. IncompleteInput, zero rows,
                     * the staging zero-filled. */
                    phase_ = Phase::Dead;
                    decode_status_ = kodec::Status::IncompleteInput;
                    return decode_status_;
                }
                if (!output_open_) {
                    jpeg_start_output(c, last_scan_);
                    output_open_ = true;
                }
                break;
            }
            if (result == JPEG_SCAN_COMPLETED) last_scan_ = c->input_scan_number;
        }
        if (jpeg_input_complete(c) && last_scan_ == 0) {
            /* EOI without a single completed scan (degenerate stream):
             * the engine returns IncompleteInput with no rows. */
            phase_ = Phase::Dead;
            decode_status_ = kodec::Status::IncompleteInput;
            return decode_status_;
        }
        if (jpeg_input_complete(c) && last_scan_ > 0 && !output_open_) {
            jpeg_start_output(c, last_scan_);
            output_open_ = true;
        }
    }
    while (c->output_scanline < c->output_height) {
        const int y = c->output_scanline;  // the row this call writes
        JSAMPROW row = cmyk_ ? cmyk_row_.data() : dst_ + static_cast<size_t>(y) * stride_;
        if (!jpeg_read_scanlines(c, &row, 1)) {
            reconcile_window(handed);
            if (!eof) return kodec::Status::IncompleteInput;  // suspended: more bytes
            break;  // end of stream: the frame settles truncated
        }
        // c->output_scanline has advanced past y: convert into y, not into
        // the next row (a y+1 conversion on the last row would run past the
        // staging).
        if (cmyk_) kodec::cmyk_row_to_rgba(dst_ + static_cast<size_t>(y) * stride_,
                                           cmyk_row_.data(), c->output_width);
        ++rows_written_;
    }
    if (c->output_scanline < c->output_height) {
        /* End of stream before the last row: rows_written stands (the
         * staging's zero fill covers the rest, like the engine's
         * IncompleteInput delivery). */
        phase_ = Phase::Dead;
        decode_status_ = kodec::Status::IncompleteInput;
        return decode_status_;
    }
    /* All rows rendered. The engine reads all rows without requiring
     * finish_decompress/EOI; in buffered-image mode the current pass
     * output closes here. */
    if (progressive_ && output_open_) jpeg_finish_output(c);
    phase_ = Phase::Done;
    *frame_complete = true;
    return kodec::Status::Success;
}
