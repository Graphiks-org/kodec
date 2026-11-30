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
kodec::Status failure(const JpegError& e) {
    return e.base.msg_code == JERR_OUT_OF_MEMORY ? kodec::Status::OutOfMemory
                                                 : kodec::Status::InvalidInput;
}

/* Source manager over the ring's unread window. The window is re-armed
 * (next_input_byte/bytes_in_buffer) by JpegHeaderStream::resume before
 * every libjpeg resume; the callbacks only carry suspension state:
 *   - fill_input_buffer: FALSE — the window is dry, the parse suspends
 *     (the session pushes more bytes and calls progress() again);
 *   - skip_input_data: consumes within the window; a skip that runs past
 *     it consumes the remainder of the window and carries the rest in
 *     pending_skip — libjpeg's skip_variable calls skip_input_data once
 *     and does not loop — applied to the next window by resume(). */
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
     * through local copies) are re-read on resume. resume() re-arms the
     * window from the ring's read position, which reconciles exactly to
     * the restart point. */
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
    jpeg_decompress_struct c{}; JpegError e{}; RingSource source{};
    bool created = false;
    JpegHeaderOwner() {
        c.err = jpeg_std_error(&e.base); e.base.error_exit = jpeg_failure;
        e.base.output_message = jpeg_quiet;
        source.base.init_source = source_init; source.base.fill_input_buffer = source_fill;
        source.base.skip_input_data = source_skip;
        source.base.resync_to_restart = jpeg_resync_to_restart;
        source.base.term_source = source_term;
    }
    ~JpegHeaderOwner() { if (c.mem) jpeg_destroy_decompress(&c); }
};

namespace {

/* One libjpeg resume step: create once, then jpeg_read_header — the
 * engine's own protocol, suspending and resuming in DSTATE_INHEADER. */
kodec::Status header_leaf(JpegHeaderOwner* o) {
    if (setjmp(o->e.jump)) return failure(o->e);
    if (!o->created) {
        jpeg_create_decompress(&o->c);
        o->c.src = &o->source.base;
        o->created = true;
    }
    return jpeg_read_header(&o->c, TRUE) == JPEG_HEADER_OK ? kodec::Status::Success
                                                           : kodec::Status::IncompleteInput;
}

}  // namespace

JpegHeaderStream::JpegHeaderStream(RingBuffer& ring) : ring_(ring), owner_(new JpegHeaderOwner) {}

JpegHeaderStream::~JpegHeaderStream() {
    delete owner_;
}

kodec::Status JpegHeaderStream::resume() {
    JpegHeaderOwner* o = owner_;
    /* Slide the ring past a skip that ran past the previous window; while
     * the skipped span exceeds the pushed bytes, the parse stays suspended
     * inside that marker. */
    if (o->source.pending_skip > 0) {
        uint8_t* data = nullptr;
        size_t size = 0;
        ring_.window(&data, &size);
        const size_t take = size < o->source.pending_skip ? size : o->source.pending_skip;
        ring_.consume(take);
        o->source.pending_skip -= take;
        if (o->source.pending_skip > 0) return kodec::Status::IncompleteInput;
    }
    /* Re-arm from the ring's unread window: the read position is exactly
     * where the last resume left libjpeg (reconciled below), so the parse
     * continues in stream order whatever the push pattern was. */
    uint8_t* data = nullptr;
    size_t size = 0;
    ring_.window(&data, &size);
    o->source.base.next_input_byte = data;
    o->source.base.bytes_in_buffer = size;
    const kodec::Status status = header_leaf(o);
    /* Reconcile: the struct's bytes_in_buffer holds the last INPUT_SYNC
     * restart point (libjpeg reads through local copies; a suspension
     * leaves the speculative bytes to be re-read) — everything between it
     * and the window start was digested: read and synced, or swallowed by
     * a skip (whose past-the-end remainder waits in pending_skip, applied
     * above at the next resume). */
    ring_.consume(size - o->source.base.bytes_in_buffer);
    return status;
}

bool JpegHeaderStream::progress() {
    if (state_ == State::Ready || state_ == State::Failed) return state_ == State::Ready;
    if (state_ == State::Parsing) {
        /* After a double allocation fault the owner is null (see below):
         * the replacement is allocated BEFORE any resume, so resume() is
         * never entered with a null or poisoned owner; a fresh owner runs
         * jpeg_create_decompress on its first leaf, a clean restart over
         * the rewound ring. */
        if (owner_ == nullptr) {
            try {
                owner_ = new JpegHeaderOwner;
            } catch (const std::bad_alloc&) {
                status_ = kodec::Status::OutOfMemory;
                return false;  // ring already rewound, state_ still Parsing
            }
        }
        const kodec::Status status = resume();
        if (status == kodec::Status::OutOfMemory) {
            /* Transient (libjpeg allocation failure longjmp'd out of the
             * header leaf): the parse state is undefined after the jump —
             * discard it wholesale and restart from byte 0 on the next
             * progress call. The replacement owner is allocated BEFORE the
             * teardown; if even that allocation fails, the poisoned owner
             * is destroyed too (never re-entered) and left null, the ring
             * is rewound, and the next call retries the allocation first. */
            JpegHeaderOwner* fresh = nullptr;
            try {
                fresh = new JpegHeaderOwner;
            } catch (const std::bad_alloc&) {
                delete owner_;   // destructor guards c.mem (jpeg_destroy)
                owner_ = nullptr;
                ring_.rewind();  // resume():138 already consumed the digested prefix
                status_ = kodec::Status::OutOfMemory;
                return false;
            }
            delete owner_;
            owner_ = fresh;
            ring_.rewind();  // parse restarts at the first retained byte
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
     * The decoder is not retained: it would only hold these bytes. */
    const uint8_t* data = nullptr;
    size_t size = 0;
    ring_.whole(&data, &size);
    const kodec::OpenResult verdict = kodec::open_jpeg(data, size);
    if (!verdict.decoder) {
        if (verdict.status == kodec::Status::OutOfMemory) {
            /* Transient: open_jpeg owns its libjpeg state, ours is intact
             * and the ring is unconsumed — the next progress call simply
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
    state_ = State::Ready;
    return true;
}
