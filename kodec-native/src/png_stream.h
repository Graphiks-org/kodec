#pragma once

#include "codec_backend.h"
#include "ring_buffer.h"
#include "sampled_grid.h"

#include <cstddef>
#include <cstdlib>
#include <cstdint>
#include <cstring>
#include <limits>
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

inline uint32_t be16(const uint8_t* p) {
    return (uint32_t(p[0]) << 8) | p[1];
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

/* ── The APNG animation scan (acTL/fcTL/fdAT) ─────────────────────────
 * One definition for both PNG paths (the engine's open_png and the
 * session's PngStream): the chunk walk each of them already runs feeds
 * complete chunks to ApngScan::feed, which builds the frame table and
 * settles the animation's malformed-shape verdicts. The rules follow the
 * APNG specification:
 *   - the acTL must be complete, after IHDR and before IDAT, exactly 8
 *     payload bytes, at most once; num_frames is 0-invalid and the spec
 *     caps its "unsigned int" at 2^31-1, so a count outside that range
 *     (or beyond the ABI's int32) refuses the file as malformed;
 *   - fcTL/fdAT sequence numbers are consecutive from 0 (the fdAT gap is
     the malformed shape), a second fcTL before IDAT is a lie about the
     base frame, an fcTL carrying a frame beyond num_frames proves the
 *     acTL lies (the violating chunk settles the verdict);
 *   - every frame must lie within the IHDR canvas with a positive size,
 *     dispose_op ≤ 2 and blend_op ≤ 1; the default image's fcTL (the one
 *     before IDAT) must cover the whole canvas at (0,0); the first fcTL's
 *     dispose_op PREVIOUS is treated as BACKGROUND;
 *   - the default image MAY or MAY NOT be part of the animation: an fcTL
 *     before IDAT makes it frame 0 (its datastream is the IDAT); an
 *     animation whose first fcTL comes after the IDAT chunks has all its
 *     frames in fdAT chunks, and the default image belongs to no frame;
 *   - a COMPLETE container (IEND reached) carrying fewer frames than
 *     declared settles the lie; a truncated container stays a truncation
 *     (the frames it delivered still decode).
 * The verdicts are Status values the caller latches as its definitive
 * verdicts: InvalidInput (malformed, KDC_CORRUPT) and Unimplemented (a
 * valid animation over an interlaced base image — outside the managed
 * pixel-format scope, KDC_UNSUPPORTED).
 *
 * The frame metadata uses the engine's internal FrameMeta convention
 * (codec_backend.h): disposal 1/2/3 = keep/background/previous and blend
 * 0/1 = srcOver/src — the facade's existing kdc_frame mapping (kodec_api)
 * converts them so that dispose_op 0/1/2 → KDC_DISPOSE_NONE/BACKGROUND/
 * PREVIOUS and blend_op 0/1 → KDC_BLEND_SOURCE/OVER hold numerically.
 * duration_ms = delay_num·1000 / (delay_den ? delay_den : 100), plain
 * integer division (the GIF GCE delay mapping's exact-integer style),
 * clamped to INT32_MAX. num_plays counts TOTAL plays per the spec; kodec's
 * repetition is EXTRA loop iterations (the WebP sibling's semantics):
 * num_plays 0 → −1, N ≥ 1 → N−1 (clamped to INT32_MAX). Every frame is
 * independent: required_frame −1.
 *
 * The fdAT payloads (sequence numbers stripped) accumulate into one
 * buffer; each frame's datastream is the span [data_begin, data_end).
 * The base image's PLTE and tRNS payloads are captured verbatim: each
 * frame "inherits every property specified by any critical or ancillary
 * chunk before the first IDAT" (the APNG spec), and the synthetic
 * single-image stream a frame decodes through carries them. */
struct ApngFrame {
    size_t data_begin = 0, data_end = 0;  // the frame's zlib stream in ApngScan::data
};

struct ApngScan {
    bool active = false;          // a complete, well-formed acTL was parsed
    uint32_t num_frames = 0;
    uint32_t num_plays = 0;
    uint32_t expected_seq = 0;    // the next fcTL/fdAT sequence number
    bool saw_idat = false;        // frame 0's fcTL must precede it
    /* TRUE only once an fcTL BEFORE IDAT has been fed: the default image
     * is that fcTL's frame 0. FALSE while the frame-0 identity is
     * undetermined (no fcTL yet — the spec's second layout legitimately
     * declares every frame after the IDAT chunks) and for every frame the
     * default image does not carry. The streaming regime gates on it:
     * until TRUE, the canvas rows are nobody's frame pixels. */
    bool default_image_is_frame0 = false;
    int canvas_width = 0, canvas_height = 0;  // the IHDR canvas (set at IHDR)
    std::vector<ApngFrame> frame_data;
    std::vector<FrameMeta> frames;
    std::vector<uint8_t> data;    // concatenated fdAT payloads, sequence numbers stripped
    std::vector<uint8_t> plte;    // the base image's PLTE payload (captured verbatim)
    std::vector<uint8_t> trns;    // the base image's tRNS payload (captured verbatim)

    /* num_plays is the TOTAL play count; repetition is EXTRA loops (the
     * WebP sibling's semantics — the controller ruling): 0 → −1, N ≥ 1 →
     * N−1, clamped to the int32 the ABI carries. */
    int repetition() const {
        if (num_plays == 0) return -1;
        const uint64_t extra = uint64_t(num_plays) - 1;
        return extra > uint64_t(std::numeric_limits<int32_t>::max())
                   ? std::numeric_limits<int32_t>::max() : int(extra);
    }

    /* Feed one COMPLETE chunk of the walked container. Returns Success
     * (fact gathered), InvalidInput (malformed animation) or Unimplemented
     * (valid animation, interlaced base). Chunks the scan does not own
     * (IHDR sets the canvas; IDAT marks the base frame's position) return
     * Success. The canvas dimensions must be set (from the IHDR) before
     * the first fcTL — PNG order guarantees it. */
    Status feed(const Chunk& chunk, const uint8_t* data_bytes);
};

/* The animation verdict at the IDAT transition: an active scan over an
 * interlaced base image is outside the managed pixel-format scope (a
 * valid animation, so the unmanaged-feature verdict, not a data error).
 * Whether the base frame's fcTL has arrived is NOT checked here — the
 * spec's second layout puts every fcTL after the IDAT chunks; the
 * declared-vs-delivered count settles at the complete container.
 * Success continues the open. */
Status apng_at_idat(const ApngScan& scan, int interlace_type);

/* The animation verdict at a COMPLETE container (IEND fed): every declared
 * frame must be present. */
Status apng_settled(const ApngScan& scan);

/* Decode one APNG frame's zlib datastream (the concatenated fdAT payload,
 * sequence numbers stripped — ApngScan::data[begin, end)) as a standalone
 * image of the frame's geometry under the base image's pixel format: a
 * synthetic single-image PNG (signature, IHDR with the frame's size, the
 * data as IDAT — deliberately no IEND, see below) through the same libpng
 * progressive policy as the base frame, so the corpus-pinned conversion
 * set (png_policy::transforms) converts every pixel format identically.
 * The destination is the caller's (the mapping decides, the row-skip
 * plan's §4.5):
 *   - map == nullptr: dst receives the tight frame_width×4×frame_height
 *     RGBA image (dst_stride = frame_width*4), prefilled like the
 *     engine's decode target (zeros, or opaque alpha when the base image
 *     is opaque) — the full-materialization shape both engines served
 *     before the row-skip plan;
 *   - map->sampled(): dst IS the sampled canvas of the whole ANIMATION
 *     (dst_stride = the canvas stride; the facade's zero fill stands
 *     beyond the rect): only the rect's pixels ON the canvas's global
 *     phase grid materialize, at their grid positions (dx, dy) — the
 *     kept grid pixels of the rect prefill opaque alpha exactly like the
 *     tight buffer's rows would, the decode overwrites them row by row.
 * *decoded_rows receives the rows libpng actually combined, in the
 * mapping's OUTPUT space (the kept grid rows of the rect when sampled —
 * never the skipped source rows; the settle matrix's rule 1). Truncated
 * frame data settles IncompleteInput over the SOURCE rect rows decoded
 * (the frame's own truncation truth); a pixel-phase png_error settles
 * ErrorInInput; bad_alloc propagates (transient). Declared here, defined
 * in png_backend.cpp next to read_pixels' policy — the engine (PngDecoder)
 * serves the tight shape and the session (PngStream) both shapes. */
struct ApngSampledMap {
    int sample_size = 1;            // the factor from the canvas IHDR
    int canvas_width = 0, canvas_height = 0;  // the IHDR canvas the grid spans
    int rect_x = 0, rect_y = 0;     // the frame's rect origin on the canvas
    bool sampled() const { return sample_size >= 2; }
};

Status apng_decode_frame(const uint8_t* zdata, size_t size, int frame_width, int frame_height,
                         int depth, int color_type, bool opaque, const std::vector<uint8_t>* plte,
                         const std::vector<uint8_t>* trns, uint8_t* dst, size_t dst_stride,
                         int* decoded_rows, const ApngSampledMap* map = nullptr);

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
 * streaming contract defers the staging allocation until the caller
 * asks for rows or end of stream (after the Kotlin limit check), so
 * serving kdc_info pre-EOF never allocates it. The canvas geometry is the
 * transmitted sample_size (set_sample_size): the full w*4*h image, or the
 * sampled grid — non-interlaced: outW*4*outH plus one full-width scratch
 * row; Adam7: outH full-width kept rows (the partial-pass buffer — the
 * passes combine into them and the delivery extracts the kept columns,
 * copy_row). The row-skip never skips libpng's inflate+unfilter (the CPU
 * stays) — only the phase-grid rows materialize. Rows are combined by
 * libpng's progressive callbacks into that canvas (the image,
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
 * definitive verdict (InvalidInput: malformed IHDR or a malformed
 * animation — an acTL lie about the frames, a sequence gap, an animation
 * without its base frame; Unimplemented: a valid animation over an
 * interlaced base image, outside the managed pixel-format scope;
 * LimitExceeded: dimensions outside the engine's open envelope — the
 * session maps it to KDC_LIMIT). A definitive verdict is sticky; the
 * session reports it identically at end of stream.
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

    /* Arms the staging canvas — the deferred allocation (zeros, opaque
       alpha at 255 for an opaque image, like the engine's decode target).
       Feeding stops at the IDAT header until this is called; the session
       arms at the first read or at end of stream. bad_alloc propagates
       (transient: the stream restarts). The geometry is the sampling
       factor sample_size() decides: n >= 2 stages the SAMPLED grid —
       non-interlaced: outW*4*outH plus one full-width scratch row (the
       row-skip, ~n^2 memory); Adam7: outH full-width rows (outH*4*W —
       the partial-pass buffer, ~n memory: every pass combines into the
       kept rows' full-width accumulation targets, the kept columns
       extract at the delivery, copy_row). Anything else stages the full
       image exactly as before. */
    void arm_canvas();
    bool staging_ready() const { return staging_ready_; }
    /* The sampling factor this stream arms with (1 = none). The session
     * transmits it at configure — BEFORE the canvas arms (the first
     * pre-EOF read or the end-of-stream open), so the sampled staging
     * decision is made before any pixel lands. A transient-failure
     * restart() keeps it: the replay re-arms with the same intent. */
    void set_sample_size(int n) { sample_size_ = n < 1 ? 1 : n; }
    int sample_size() const { return sample_size_; }
    /* TRUE when the armed staging is the Adam7 sampled partial-pass buffer
     * (the delivery copies need the kept-column extraction, copy_row). */
    bool sampled_interlaced() const { return adam7_sampled_; }
    /* One armed delivery row into dst, `count` output pixels starting at
     * output column `first`: the plain staging copy, or — for the Adam7
     * sampled staging — the kept-column extraction of the full-width
     * partial-pass row at the phase grid over the source width. The
     * decode (decode_rgba) and the streaming read both deliver through
     * this one definition. Valid once arm_canvas() ran. */
    void copy_row(int dy, int first, int count, uint8_t* dst) const;
    /* The IHDR interlace byte (parsed at the walk): the session validates
     * the sampled scope at configure — the headers are complete there. */
    bool interlaced() const { return dims_interlace_ != 0; }
    /* Final-pass rows combined so far (SOURCE rows — the truncation truth,
     * never the skipped materialization) and the armed delivery geometry;
     * valid once arm_canvas() ran. canvas_rows() is the DELIVERY-space
     * progress (kept rows when sampled — for Adam7 the kept rows whose
     * final-pass slot libpng has fired, the only rows a pre-EOF read may
     * serve, source rows otherwise) — the session's streaming cursor. */
    int canvas_rows() const;
    int canvas_height() const { return out_height_; }
    const std::vector<uint8_t>& canvas() const { return staging_; }
    /* The frame's verdict as the engine's read_pixels would settle it: a
       pixel-phase error leads, then the rows decide (Success at the last
       final-pass row, IncompleteInput short of it). The row count is the
       SOURCE height and the SOURCE rows: a sampled decode that materialized
       every kept row still settles IncompleteInput while libpng has not
       inflated every source row — skipping the queue's materialization must
       never turn a truncated file into a complete one (the settle matrix's
       queue truth; a skipped materialization is not a decoded row). */
    Status settled_status() const;

private:
    /* The IDAT transition (png_stream.cpp): metadata from the prefix;
       false when a verdict settled instead. The canvas is NOT allocated
       here — see arm_canvas(). */
    bool begin_idat(const uint8_t* data, size_t idat);

public:
    /* Wholesale reset: a fresh libpng state re-reads the whole retained
       input (the PNG stream never consumes the ring) and the next
       progress() replays the parse from byte 0 with the same deterministic
       results. Two callers: the session after a TRANSIENT allocation
       failure (the retry path), and the session's configure when the
       sampling factor changes after the canvas already armed (the
       jpeg->decode_reset mirror — the replay re-arms with the new factor;
       the transmitted sample_size() survives, kodec.h). A settled
       definitive verdict stays sticky through it. */
    void restart();
    /* Decoder over the staged pixels (the session serves read from it
       after end of stream). metadata() is valid once progress() returned
       true; frame_count/repetition_count carry the animation facts (an
       acTL before IDAT) or the static defaults (1 frame, 0 extra
       loops). */
    const Metadata& metadata() const override { return metadata_; }
    Status decode_rgba(uint8_t* dst, size_t size, size_t stride) override;
    /* The LAST decode's delivered row count (DELIVERY space — the kept
       rows the decode completed; a skipped source row is never counted);
       the session reports it as the delivered row count when the verdict
       is not Success. */
    int decoded_rows() const override { return last_decode_rows_; }
    /* The animation surface (the WebP mirror): 1 frame / 0 repetition for
       a static image; the acTL facts for an animated one. frame_count is
       the DECLARED count (the acTL precedes IDAT — a header fact, so the
       pre-EOF info equals the at-EOF one); frame_info holds the frames
       the container actually delivered. */
    int frame_count() const override { return anim_.active ? int(anim_.num_frames) : 1; }
    int repetition_count() const override { return anim_.active ? anim_.repetition() : 0; }
    bool frame_info(int index, FrameMeta* out) const override {
        if (!anim_.active || index < 0 || index >= int(anim_.frames.size()) || !out) return false;
        *out = anim_.frames[index];
        return true;
    }
    /* One frame's RAW rect pixels at the rect position of the canvas-size
       dst (the compositor is the consumer's job — Phase B). Frame 0 is
       the default image when the animation declared it (an fcTL before
       IDAT); otherwise every frame — frame 0 included — inflates its own
       fdAT datastream through the shared apng_decode_frame. */
    Status decode_frame_rgba(uint8_t* dst, size_t size, size_t stride, int index) override;

    /* Whether frame 0's pixels are the default image (the base decode).
       TRUE for a static image and for an animation that declared the
       default image as frame 0 (an fcTL before IDAT — fed before the IDAT
       header, so the answer is settled at regime entry). FALSE while the
       frame-0 identity is undetermined (no fcTL yet) and for an animation
       whose frames live entirely in fdAT chunks (the spec's "default
       image not part of the animation" layout) — the facade gates the
       streaming regime on it: until TRUE, the canvas rows are nobody's
       frame pixels, and a frame whose data is pending stays suspended
       until the whole-frame path decodes it at end of stream. */
    bool frame0_is_default_image() const { return !anim_.active || anim_.default_image_is_frame0; }

    /* Whether an acTL made this an animated PNG session (the streaming
       regime's completion rule: an animation's frame settles at end of
       stream — the num_frames-vs-fcTL-count determination is a
       whole-stream property — while a static image's rows decide, as the
       corpus pins). */
    bool animated() const { return anim_.active; }

    /* The IDAT header was walked (the canvas geometry is known): the
       end-of-stream open arms the deferred canvas from it, whether or
       not the animation's readiness has settled. */
    bool header_seen() const { return header_ok_; }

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
    bool feeding_done_ = false;        // IEND processed by libpng, or a pixel error
    bool container_complete_ = false;  // true only when libpng processed IEND
    bool aborted_ = false;             // header-phase png_error: no further feeding

    Status status_ = Status::IncompleteInput;  // the header verdict
    bool definitive_ = false;     // Unimplemented / InvalidInput / Limit: sticky

    /* Header signals, all derived from the chunk cursor. */
    bool header_ok_ = false;      // the cursor saw the IDAT header
    size_t idat_offset_ = 0;      // where the IDAT chunk starts
    bool dims_parsed_ = false;    // a complete IHDR payload was walked
    uint32_t dims_width_ = 0, dims_height_ = 0;  // raw IHDR dimensions
    int dims_depth_ = 8, dims_color_type_ = 6, dims_interlace_ = 0;  // raw IHDR pixel format

    /* The animation scan (png_stream.h): fed every complete chunk the walk
     * reaches; the animation's verdicts settle here and the frame table
     * serves the session's frame surface at end of stream. The fdAT
     * payloads accumulate into the scan's own buffer — the ring is
     * released at open, the stream must own its frames' bytes. */
    ApngScan anim_;

    /* Rows of the LAST decode this engine served (the base canvas rows for
     * decode_rgba, the frame's decoded rows for a frame read): the facade
     * reports truthful delivered rows from it. */
    int last_decode_rows_ = 0;

    /* Metadata at the IDAT transition; the staging canvas and decoder
       state, armed later by arm_canvas(). */
    Metadata metadata_{};
    bool staging_ready_ = false;
    std::vector<uint8_t> staging_;
    int width_ = 0, height_ = 0, final_pass_ = 0, row_stride_ = 0;
    int rows_complete_ = 0;
    /* The sampled decode (the row-skip): sample_size_ is the session's
     * transmitted factor (1 = none; survives restart()), the rest is armed
     * state. staged_sampled_: the staging IS the sampled grid (non-
     * interlaced: outW*4*outH, row_fn materializes only the phase-grid
     * rows into it; Adam7: outH full-width rows, every pass combines into
     * the kept rows' accumulation targets). adam7_sampled_: the armed
     * staging is the Adam7 partial-pass buffer (the delivery extracts).
     * out_width_/out_height_: the armed DELIVERY geometry (== width_/
     * height_ when unsampled). row_stride_: the ARMED row stride (outW*4,
     * or W*4 for Adam7 sampled and the full image). kept_rows_/next_kept_:
     * the non-interlaced phase cursor — the next source row that
     * materializes is next_kept_ = phase_coord(kept_rows_, n, H);
     * kept_rows_ is the delivery-space row count (canvas_rows()).
     * kept_source_: the sorted kept SOURCE rows (Adam7 — the row_fn
     * membership test: the passes re-walk the output rows, so y is not
     * monotone and a binary search picks the staging row dy);
     * final_kept_: the kept rows whose final-pass slot has fired (the
     * Adam7 delivery-space count, canvas_rows()). scratch_: one full-width
     * combined row (W*4) — the non-interlaced combine target of a kept row
     * before the kept columns extract into staging_. */
    int sample_size_ = 1;
    bool staged_sampled_ = false;
    bool adam7_sampled_ = false;
    int out_width_ = 0, out_height_ = 0;
    int kept_rows_ = 0, next_kept_ = 0;
    int final_kept_ = 0;
    std::vector<int32_t> kept_source_;
    std::vector<uint8_t> scratch_;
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
