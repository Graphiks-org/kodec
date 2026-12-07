#pragma once

#include "codec_backend.h"
#include "ring_buffer.h"

#include <cstddef>
#include <cstdlib>
#include <cstdint>
#include <cstring>
#include <vector>

#include <cstdio>
#include <png.h>

namespace kodec {

/* Chunk-scan primitives shared by the engine (png_backend.cpp) and the
 * session's PNG stream (png_stream.cpp): one bounds/termination rule for
 * all container scans. A partial header/payload cannot advance the cursor
 * into payload bytes. IEND terminates even if partial. */
inline uint32_t be32(const uint8_t* p) {
    return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | p[3];
}

struct Chunk {
    size_t offset, length;
    const uint8_t* type;
    bool complete, after_ihdr, before_plte, before_idat;
    bool is(const char* name) const { return std::memcmp(type, name, 4) == 0; }
};

struct ChunkCursor {
    const uint8_t* data;
    size_t size, pos = 8;
    bool ended = false, ihdr = false, plte = false, idat = false;
    bool next(Chunk& chunk) {
        if (ended || pos > size || size - pos < 8) return false;
        const size_t length = be32(data + pos);
        const bool complete = length <= size - pos - 8 && size - pos - 8 - length >= 4;
        chunk = {pos, length, data + pos + 4, complete, ihdr, !plte, !idat};
        if (pos == 8 && chunk.is("IHDR") && complete && length == 13) ihdr = true;
        if (chunk.is("PLTE")) plte = true;
        if (chunk.is("IDAT")) idat = true;
        if (!complete || chunk.is("IEND")) ended = true;
        else pos += length + 12;
        return true;
    }
};

/* The libpng error/allocation/pixel-format policy, shared by the engine
 * (png_backend.cpp) and the session's PNG stream (png_stream.cpp) — one
 * definition instead of two copies that must be kept identical by hand.
 * The verdict mapping: a denied libpng allocation latches the owner's
 * oom flag (png_malloc_warn only warns for the zlib window, so the ensuing
 * inflate failure's message is a generic data error) and error_fn then maps
 * any png_error to OutOfMemory (transient); anything else is a data error
 * whose meaning the phase decides. */
namespace png_policy {

inline void* png_malloc_latch(png_structp p, png_alloc_size_t size) {
    auto* oom = static_cast<bool*>(png_get_mem_ptr(p));
    void* ptr = std::malloc(size);
    if (!ptr && oom) *oom = true;
    return ptr;
}
inline void png_free_latch(png_structp, void* ptr) { std::free(ptr); }
inline void error_fn(png_structp p, png_const_charp message) {
    auto* status = static_cast<Status*>(png_get_error_ptr(p));
    auto* oom = static_cast<bool*>(png_get_mem_ptr(p));
    if (status && ((oom && *oom) || (message && std::strstr(message, "memory"))))
        *status = Status::OutOfMemory;
    png_longjmp(p, 1);
}
inline void warning_fn(png_structp, png_const_charp) {}
inline int ignore_unknown(png_structp, png_unknown_chunkp) { return 1; }
inline void unknown_policy(png_structp p) {
    // Original Skia's composite chunk reader accepts unknown critical
    // chunks, but libpng still checks their critical CRC. Do not suppress
    // fatal errors.
    png_set_keep_unknown_chunks(p, PNG_HANDLE_CHUNK_ALWAYS, nullptr, 0);
    png_set_read_user_chunk_fn(p, nullptr, ignore_unknown);
}

/* The one pixel-format conversion set the corpus pins (palette/gray/16-bit/
 * tRNS expansion to RGBA, then the interlace handler). The corpus
 * byte-compares the engine decode and the stream decode. */
inline void transforms(png_structp p, png_infop i) {
    const int type = png_get_color_type(p, i);
    const int depth = png_get_bit_depth(p, i);
    if (depth == 16) png_set_strip_16(p);
    if (type == PNG_COLOR_TYPE_PALETTE) png_set_palette_to_rgb(p);
    if (type == PNG_COLOR_TYPE_GRAY && depth < 8) png_set_expand_gray_1_2_4_to_8(p);
    if (png_get_valid(p, i, PNG_INFO_tRNS)) png_set_tRNS_to_alpha(p);
    if (type == PNG_COLOR_TYPE_GRAY || type == PNG_COLOR_TYPE_GRAY_ALPHA) png_set_gray_to_rgb(p);
    if (!(type & PNG_COLOR_MASK_ALPHA) && !png_get_valid(p, i, PNG_INFO_tRNS)) png_set_add_alpha(p, 255, PNG_FILLER_AFTER);
    png_set_interlace_handling(p);
}

}  // namespace png_policy

/* Inflate opaque iCCP bytes independently of libpng's ICC semantic
 * validation. Allocation and container/zlib lengths remain checked; no
 * colour transform. Throws std::bad_alloc (transient). Defined in
 * png_backend.cpp next to its only other user, open_png. */
std::vector<uint8_t> raw_icc(const uint8_t* data, size_t size);

/* Origin of the first valid eXIf chunk after IHDR within the given span:
 * EXIF 1..8, 1 when absent or malformed. The streaming session calls it
 * on the pre-IDAT prefix [D6: a late eXIf is ignored]; the legacy
 * open_png keeps scanning the whole input. Defined in png_backend.cpp. */
int exif_origin(const uint8_t* data, size_t size);

/* PNG session stream: libpng's own progressive reader driven by the
 * session's InputBuffer, byte for byte as they arrive.
 *
 * progress() feeds the input's retained bytes into png_process_data in
 * stream order — libpng buffers partial chunk headers internally, so any
 * push pattern (one byte at a time included) parses exactly like a whole
 * file. The feeding follows the engine's cursor contract exactly: the
 * signature, then each chunk's header, then its payload and CRC; a
 * partial tail chunk is fed only in its available bytes, and nothing
 * after IEND is ever presented to libpng.
 *
 * When the chunk cursor first sees the IDAT header — the exact point
 * where the engine's read_header turns true — the headers are complete:
 * progress() returns true, status() holds Success and metadata() the
 * verdict (dimensions, alpha, origin from the PRE-IDAT chunks [D6: a
 * late eXIf is ignored], opaque iCCP bytes, sRGB). Feeding then STOPS at
 * the IDAT header until arm_canvas() allocated the staging canvas — the
 * streaming contract defers the full w×4×h allocation until the caller
 * asks for rows or end of stream (after the Kotlin limit check), so
 * serving kdc_info pre-EOF never allocates it. Rows are combined by
 * libpng's progressive callbacks into that canvas (the full image,
 * prefilled like the engine's decode target); the decoder interface
 * serves the staged pixels: at end of stream decode_rgba copies the
 * canvas and reports the settled verdict — Success when the final-pass
 * rows are all in (IEND or not: rows mid-IDAT decide, as the engine's
 * read_pixels), IncompleteInput when the stream ran out earlier (the
 * partial Adam7 pixels of every touched row stay in the buffer),
 * ErrorInInput after a pixel-phase png_error.
 *
 * status() while progress() returns false: IncompleteInput — more bytes
 * are needed, or the header phase died (a pre-IDAT png_error, e.g. a
 * CRC failure: the engine's read_header gives the same IncompleteInput
 * at end of stream); OutOfMemory — transient BY CONTRACT, like the
 * JPEG stream: libpng's state is discarded wholesale, the feed restarts
 * from byte 0 on the next call (the input retains the whole stream); or a
 * definitive verdict (Unimplemented: acTL before IDAT, the engine's
 * open_png animation scan; InvalidInput: malformed IHDR; LimitExceeded:
 * dimensions outside the engine's open envelope — the session maps it
 * to KDC_LIMIT). A definitive verdict is sticky; the session
 * reports it identically at end of stream.
 *
 * All state lives in public fields following the engine's ReadState
 * pattern: the libpng callbacks (png_stream.cpp) receive the stream
 * through png_get_progressive_ptr and write them under the setjmp leaf. */
class PngStream final : public Decoder {
public:
    explicit PngStream(InputBuffer& ring);
    ~PngStream() override;
    PngStream(const PngStream&) = delete;
    PngStream& operator=(const PngStream&) = delete;

    /* Advance the feed as far as the input allows (once per call — the
       session polls after each push batch and at end of stream; feeding
       resumes only once the canvas is armed). Returns true when the
       headers are complete (see above); false otherwise, with status()
       holding the phase verdict. Idempotent once true or definitively
       failed. */
    bool progress();
    kodec::Status status() const { return status_; }

    /* Arms the staging canvas — the deferred w×4×h allocation (zeros,
       opaque alpha at 255 for an opaque image, like the engine's decode
       target). Feeding stops at the IDAT header until this is called; the
       session arms at the first read or at end of stream. bad_alloc
       propagates (transient: the stream restarts). */
    void arm_canvas();
    bool staging_ready() const { return staging_ready_; }
    /* Final-pass rows combined so far, and the canvas geometry; valid once
       arm_canvas() ran. */
    int canvas_rows() const { return rows_complete_; }
    int canvas_height() const { return height_; }
    const std::vector<uint8_t>& canvas() const { return staging_; }
    /* The frame's verdict as the engine's read_pixels would settle it: a
       pixel-phase error leads, then the rows decide (Success at the last
       final-pass row, IncompleteInput short of it). */
    Status settled_status() const;

private:
    /* The IDAT transition (png_stream.cpp): metadata from the prefix;
       false when a verdict settled instead. The canvas is NOT allocated
       here — see arm_canvas(). */
    bool begin_idat(const uint8_t* data, size_t idat);
    /* Wholesale reset after a transient allocation failure (the replay
       re-reads the whole retained input). */
    void restart();

public:
    /* Decoder over the staged pixels (the session serves read from it
       after end of stream). metadata() is valid once progress() returned
       true; frame_count/repetition_count are the Decoder defaults (a
       static image: 1 frame, 0 extra loops). */
    const Metadata& metadata() const override { return metadata_; }
    Status decode_rgba(uint8_t* dst, size_t size, size_t stride) override;
    /* Final-pass rows combined so far; the session reports it as the
       delivered row count when the verdict is not Success. */
    int decoded_rows() const override { return rows_complete_; }

    struct PngOwner;  // libpng read struct; defined in png_stream.cpp

    InputBuffer& ring_;
    PngOwner* owner_ = nullptr;  // libpng state, created lazily, destroyed on restart

    /* Feed position: every byte below fed_ is inside libpng; the chunk
       walk resumes from walk_pos_ (the last complete-chunk boundary the
       cursor reached — O(new bytes) per progress() instead of re-walking
       the whole retained input on every poll). */
    size_t fed_ = 0;
    size_t walk_pos_ = 8;
    bool walk_ihdr_ = false, walk_plte_ = false, walk_idat_ = false;
    bool feeding_done_ = false;   // IEND processed by libpng, or a pixel error
    bool aborted_ = false;        // header-phase png_error: no further feeding

    Status status_ = Status::IncompleteInput;  // the header verdict
    bool definitive_ = false;     // Unimplemented / InvalidInput / Limit: sticky

    /* Header signals, all derived from the chunk cursor. */
    bool header_ok_ = false;      // the cursor saw the IDAT header
    size_t idat_offset_ = 0;      // where the IDAT chunk starts
    bool dims_parsed_ = false;    // a complete IHDR payload was walked
    uint32_t dims_width_ = 0, dims_height_ = 0;  // raw IHDR dimensions

    /* Metadata at the IDAT transition; the staging canvas and decoder
       state, armed later by arm_canvas(). */
    Metadata metadata_{};
    bool staging_ready_ = false;
    std::vector<uint8_t> staging_;
    int width_ = 0, height_ = 0, final_pass_ = 0, row_stride_ = 0;
    int rows_complete_ = 0;
    Status pixel_status_ = Status::Success;      // pixel-phase png_error verdict
    Status leaf_status_ = Status::ErrorInInput;  // error_fn's verdict per feed
    /* Latched by the stream's png malloc_fn when libpng's own (or its
     * zlib's) allocation is denied and png_malloc_warn only warns (the
     * zlib window allocation): the ensuing png_error — whatever message —
     * must read OutOfMemory, not a data error. Reset with leaf_status_
     * before every feed (mirrors the engine's ReadState flag). */
    bool libpng_oom_ = false;
};

}  // namespace kodec
