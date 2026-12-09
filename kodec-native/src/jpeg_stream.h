#pragma once

#include "codec_backend.h"
#include "ring_buffer.h"

#include <cstddef>
#include <cstdlib>
#include <cstdint>
#include <vector>

/* Suspended JPEG reader over a session's InputBuffer: the headers first
 * (the engine's own parse), then the frame.
 *
 * The session pushes the stream's bytes into the buffer as they arrive;
 * progress() drives libjpeg's header parse — jpeg_read_header, the very
 * call the engine's open path uses — as far as the buffer's unread window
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
 * the end-of-stream open. The verdict's decoder is not retained, but its
 * scale capability is (scale_supported: false for a lossless SOF3/SOF11
 * JPEG).
 *
 * The libjpeg state then CONTINUES into the decode phase: decode_drive
 * starts the decompression with the configured native scale and delivers
 * scanlines into the session's staging canvas as the bytes arrive —
 * baseline rows progressively, progressive JPEG through buffered-image
 * mode (jpeg_start_output at the last complete scan, rows when the input
 * completes; the truncated fallback renders the last complete scan over
 * the arrived bytes, exactly the engine's read-time behavior). Suspension
 * (a dry window) returns and the next call resumes where libjpeg stopped.
 * settle_eof() copies the input into a stable buffer before end of
 * stream, so the facade may release the input while the decode keeps its
 * source; a transient allocation failure discards libjpeg wholesale and
 * the parse restarts from byte 0 over the retained input (deterministic).
 */
class JpegHeaderStream {
public:
    explicit JpegHeaderStream(InputBuffer& ring);
    ~JpegHeaderStream();
    JpegHeaderStream(const JpegHeaderStream&) = delete;
    JpegHeaderStream& operator=(const JpegHeaderStream&) = delete;

    /* Advance the header parse as far as the input allows (once per push
       batch). Returns true when the headers through SOS are parsed —
       status() is then Success and metadata() the engine's. Returns false
       while the parse suspended (status() IncompleteInput: more bytes
       needed), on a transient allocation failure (status() OutOfMemory:
       RETRYABLE, never sticky — see below), or on a definitive engine
       verdict (status() holds it, e.g. InvalidInput for a malformed
       header). An allocation failure in the C++ layer (bad_alloc)
       propagates; the session maps it to KDC_OUT_OF_MEMORY and the state
       stays retryable. progress() is idempotent once the parse is
       complete or definitively failed.

       OutOfMemory is transient BY CONTRACT: progress() then returns false
       without settling into Failed. In the Parsing phase libjpeg's state
       is discarded wholesale (owner rebuilt, input rewound to the start
       of the retained input) and the next progress() call restarts the
       parse from byte 0; in the Headers phase the verdict is simply
       retried. A caller stuck in a genuinely exhausted system keeps
       getting false (OutOfMemory) until memory frees or the stream ends —
       retrying is unbounded by design, the feeding caller controls the
       resources. */
    bool progress();
    kodec::Status status() const { return status_; }
    /* The engine's metadata; valid only after progress() returned true. */
    const kodec::Metadata& metadata() const { return metadata_; }
    /* Frame count and repetition as the verdict's decoder reports them,
       captured before it is discarded; valid only after progress()
       returned true (for a JPEG: the Decoder defaults, 1 and 0). */
    int frame_count() const { return frame_count_; }
    int repetition_count() const { return repetition_count_; }
    /* Whether the verdict's decoder would accept a scaled configure
       (false for a lossless JPEG: the engine refuses scaling); captured
       from the verdict decoder, valid once progress() returned true. */
    bool scale_supported() const { return scale_supported_; }

    /* ---- Decode phase (the facade's streaming read drives it; valid
       once progress() returned true). ---- */

    /* Arms a decode of the configured native scale into dst (row =
       stride, the session's staging canvas sized out_width × out_height —
       the engine's real output must equal it, like the engine's own
       guard). Idempotent; after a wholesale restart the next drive
       re-enters it through the re-run parse. */
    void decode_begin(int num, int den, uint8_t* dst, size_t stride,
                      int out_width, int out_height);
    /* Advances the decode as far as the input allows: jpeg_start_decompress
       if still pending, then scanlines — baseline rows progressively;
       progressive through buffered-image mode (jpeg_consume_input to the
       last complete scan, jpeg_start_output, then rows). eof turns a
       suspension into the settled truncated fallback (the last complete
       scan rendered over the arrived bytes for a progressive stream).
       Returns Success once the frame is complete (*frame_complete set),
       IncompleteInput while suspended (more input expected, or at eof a
       truncated frame: the settled verdict), the engine status on a data
       error, and OutOfMemory on a transient allocation failure (the state
       restarts wholesale; the call is retried). */
    kodec::Status decode_drive(bool eof, bool* frame_complete);
    /* Staging rows holding decoded output (0..out_height). */
    int rows_written() const { return rows_written_; }
    /* Keeps the input across end of stream: copies the whole retained
       input (the consumed prefix included — libjpeg's restart point is
       carried over) into a stable buffer the decode sources from; the
       facade may release the input afterwards. Idempotent. A transient
       allocation failure (bad_alloc) propagates BEFORE the settled state
       is taken: the stream stays unsettled and the next call retries the
       copy (never sticky, kodec.h). */
    void settle_eof();
    /* Wholesale teardown back to the parse phase (a re-configure with a
       different native scale): the owner is rebuilt double-fault safe and
       the parse restarts from byte 0 on the next progress(). */
    void decode_reset();

private:
    enum class State { Parsing, Headers, Ready, Failed };
    enum class Phase { Idle, Starting, Rows, Done, Dead };

    /* The input view: the input buffer until end of stream, then the stable copy
       (settle_eof) at the carried restart point. */
    void window(uint8_t** data, size_t* size) {
        if (eof_) {
            *data = stable_.empty() ? nullptr : stable_.data() + stable_pos_;
            *size = stable_.size() - stable_pos_;
        } else {
            ring_.window(data, size);
        }
    }
    void advance(size_t n) {
        if (eof_) stable_pos_ += n;
        else ring_.consume(n);
    }
    void rewind_input() {
        if (eof_) stable_pos_ = 0;
        else ring_.rewind();
    }
    void whole_input(const uint8_t** data, size_t* size) const {
        if (eof_) {
            *data = stable_.empty() ? nullptr : stable_.data();
            *size = stable_.size();
        } else {
            ring_.whole(data, size);
        }
    }

    /* One libjpeg suspension resume: re-arms the source from the input's
       unread window, runs jpeg_read_header (setjmp-confined like the
       engine's header_leaf), then slides the input past what libjpeg
       digested. Returns Success once the headers are complete,
       IncompleteInput while suspended, the engine status on failure. */
    kodec::Status resume();

    /* Re-arms the source window for one libjpeg resume: slides the input
       past a skip that ran past the previous window (the carry waits in
       pending_skip), then hands the unread window to libjpeg. */
    void rearm_window();
    /* Slides the input from the handed window size to the struct's
       restart point (the last INPUT_SYNC): everything before it was
       digested — read and synced, or swallowed by a skip. */
    void reconcile_window(size_t handed);

    InputBuffer& ring_;
    struct JpegHeaderOwner* owner_;  // jpeg state, defined in jpeg_stream.cpp
    State state_ = State::Parsing;
    kodec::Status status_ = kodec::Status::IncompleteInput;
    kodec::Metadata metadata_;
    int frame_count_ = 1;
    int repetition_count_ = 0;
    bool scale_supported_ = true;

    /* End-of-stream stable input. */
    bool eof_ = false;
    std::vector<uint8_t> stable_;
    size_t stable_pos_ = 0;

    /* Decode phase. */
    Phase phase_ = Phase::Idle;
    bool progressive_ = false;
    bool output_open_ = false;   // progressive: jpeg_start_output ran at last_scan_
    bool cmyk_ = false;          // four-component decode: scratch-row conversion
    int last_scan_ = 0;
    int rows_written_ = 0;
    kodec::Status decode_status_ = kodec::Status::IncompleteInput;
    int num_ = 1, den_ = 1;
    uint8_t* dst_ = nullptr;
    size_t stride_ = 0;
    int expected_w_ = 0, expected_h_ = 0;
    /* CMYK/YCCK: one libjpeg row (four bytes per pixel) converting into the
     * RGBA staging (cmyk_row_to_rgba). Set and sized in Starting, cleared
     * in decode_reset. */
    std::vector<uint8_t> cmyk_row_;
};
