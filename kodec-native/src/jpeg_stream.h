#pragma once

#include "codec_backend.h"
#include "ring_buffer.h"

/* Suspended JPEG header reader over a session's RingBuffer.
 *
 * The session pushes the stream's bytes into the ring as they arrive;
 * progress() drives libjpeg's header parse — jpeg_read_header, the very
 * call the engine's open path uses — as far as the ring's unread window
 * allows, resuming across calls through libjpeg's suspension protocol:
 * the source manager hands the window to libjpeg, returns FALSE (suspend)
 * when the window runs dry, and carries a skip that ran past the window
 * into the next one. One byte pushed at a time therefore parses exactly
 * like a whole file: marker parsing is prefix-stable, and every byte is
 * presented to libjpeg in stream order.
 *
 * When the headers through SOS are complete, the engine's own open_jpeg
 * runs over the bytes accumulated so far (header parsing stops at SOS) so
 * the verdict — status, Exif origin, ICC — is the engine's, identical to
 * the end-of-stream open. The decoder it builds is not retained: its
 * buffer would only cover the bytes pushed so far.
 */
class JpegHeaderStream {
public:
    explicit JpegHeaderStream(RingBuffer& ring);
    ~JpegHeaderStream();
    JpegHeaderStream(const JpegHeaderStream&) = delete;
    JpegHeaderStream& operator=(const JpegHeaderStream&) = delete;

    /* Advance the parse as far as the ring allows (once per push batch).
       Returns true when the headers through SOS are parsed — status() is
       then Success and metadata() the engine's. Returns false while the
       parse suspended (status() IncompleteInput: more bytes needed), on a
       transient allocation failure (status() OutOfMemory: RETRYABLE, never
       sticky — see below), or on a definitive engine verdict (status()
       holds it, e.g. InvalidInput for a malformed header; Failed). An
       allocation failure in the C++ layer (bad_alloc) propagates; the
       session maps it to KDC_OUT_OF_MEMORY and the state stays retryable.
       progress() is idempotent once the parse is complete or definitively
       failed.

       OutOfMemory is transient BY CONTRACT: progress() then returns false
       without settling into Failed. In the Parsing phase libjpeg's state
       is discarded wholesale (owner rebuilt, ring rewound to the start of
       the retained input) and the next progress() call restarts the parse
       from byte 0; in the Headers phase the verdict is simply retried.
       A caller stuck in a genuinely exhausted system keeps getting false
       (OutOfMemory) until memory frees or the stream ends — retrying is
       unbounded by design, the feeding caller controls the resources. */
    bool progress();
    kodec::Status status() const { return status_; }
    /* The engine's metadata; valid only after progress() returned true. */
    const kodec::Metadata& metadata() const { return metadata_; }
    /* Frame count and repetition as the verdict's decoder reports them,
       captured before it is discarded; valid only after progress()
       returned true (for a JPEG: the Decoder defaults, 1 and 0). */
    int frame_count() const { return frame_count_; }
    int repetition_count() const { return repetition_count_; }

private:
    enum class State { Parsing, Headers, Ready, Failed };

    /* One libjpeg suspension resume: re-arms the source from the ring's
       unread window, runs jpeg_read_header (setjmp-confined like the
       engine's header_leaf), then slides the ring past what libjpeg
       digested. Returns Success once the headers are complete,
       IncompleteInput while suspended, the engine status on failure. */
    kodec::Status resume();

    RingBuffer& ring_;
    struct JpegHeaderOwner* owner_;  // jpeg state, defined in jpeg_stream.cpp
    State state_ = State::Parsing;
    kodec::Status status_ = kodec::Status::IncompleteInput;
    kodec::Metadata metadata_;
    int frame_count_ = 1;
    int repetition_count_ = 0;
};
