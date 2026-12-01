#pragma once

#include "codec_backend.h"
#include "ring_buffer.h"

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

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
 * session's RingBuffer, byte for byte as they arrive.
 *
 * progress() feeds the ring's retained bytes into png_process_data in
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
 * late eXIf is ignored], opaque iCCP bytes, sRGB). Rows are combined by
 * libpng's progressive callbacks into a staging canvas (the full image,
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
 * from byte 0 on the next call (the ring retains the whole input); or a
 * definitive verdict (Unimplemented: acTL before IDAT, the engine's
 * open_png animation scan; InvalidInput: dimensions outside the
 * engine's open envelope). A definitive verdict is sticky; the session
 * reports it identically at end of stream.
 *
 * All state lives in public fields following the engine's ReadState
 * pattern: the libpng callbacks (png_stream.cpp) receive the stream
 * through png_get_progressive_ptr and write them under the setjmp leaf. */
class PngStream final : public Decoder {
public:
    explicit PngStream(RingBuffer& ring);
    ~PngStream() override;
    PngStream(const PngStream&) = delete;
    PngStream& operator=(const PngStream&) = delete;

    /* Advance the feed as far as the ring allows (once per call — the
       session polls after each push batch and at end of stream).
       Returns true when the headers are complete (see above); false
       otherwise, with status() holding the phase verdict. Idempotent
       once true or definitively failed. */
    bool progress();
    kodec::Status status() const { return status_; }

private:
    /* The IDAT transition (png_stream.cpp): metadata from the prefix,
     * staging canvas; false when a verdict settled instead. */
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

    RingBuffer& ring_;
    PngOwner* owner_ = nullptr;  // libpng state, created lazily, destroyed on restart

    /* Feed position: every byte below fed_ is inside libpng; the cursor
       re-derives the chunk boundaries around it at each progress(). */
    size_t fed_ = 0;
    bool feeding_done_ = false;   // IEND processed by libpng, or a pixel error
    bool aborted_ = false;        // header-phase png_error: no further feeding

    Status status_ = Status::IncompleteInput;  // the header verdict
    bool definitive_ = false;     // Unimplemented / InvalidInput: sticky

    /* Header signals, all derived from the chunk cursor. */
    bool header_ok_ = false;      // the cursor saw the IDAT header
    size_t idat_offset_ = 0;      // where the IDAT chunk starts
    bool dims_parsed_ = false;    // a complete IHDR payload was walked
    uint32_t dims_width_ = 0, dims_height_ = 0;  // raw IHDR dimensions

    /* Staging canvas and decoder state, all set at the IDAT transition. */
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
