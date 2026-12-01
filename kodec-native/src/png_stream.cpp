#include "png_stream.h"

#include <png.h>

#include <cstdlib>
#include <limits>
#include <setjmp.h>

namespace kodec {
namespace {

/* Error confinement mirrors the engine (png_backend.cpp): each setjmp
 * leaf contains only trivial automatic objects, so neither a library
 * longjmp nor our callbacks cross a C++ destructor or escape this file.
 * The verdict mapping: a denied libpng allocation latches the stream's
 * libpng_oom_ flag (png_malloc_warn only warns for the zlib window, so
 * the ensuing inflate failure's message is a generic data error) and
 * error_fn then maps any png_error to OutOfMemory (transient: the stream
 * restarts); anything else is a data error whose meaning the phase
 * decides. The error_fn/malloc_fn/free_fn/warning_fn/ignore_unknown
 * policy block is the same as the engine's (png_backend.cpp, with its
 * unknown_policy) — keep the copies identical. */
void* png_malloc_latch(png_structp p, png_alloc_size_t size) {
    auto* oom = static_cast<bool*>(png_get_mem_ptr(p));
    void* ptr = std::malloc(size);
    if (!ptr && oom) *oom = true;
    return ptr;
}
void png_free_latch(png_structp, void* ptr) { std::free(ptr); }
void error_fn(png_structp p, png_const_charp message) {
    auto* status = static_cast<Status*>(png_get_error_ptr(p));
    auto* oom = static_cast<bool*>(png_get_mem_ptr(p));
    if (status && ((oom && *oom) || (message && std::strstr(message, "memory"))))
        *status = Status::OutOfMemory;
    png_longjmp(p, 1);
}
void warning_fn(png_structp, png_const_charp) {}
int ignore_unknown(png_structp, png_unknown_chunkp) { return 1; }
void unknown_policy(png_structp p) {
    // Original Skia's composite chunk reader accepts unknown critical
    // chunks, but libpng still checks their critical CRC. Do not suppress
    // fatal errors. (Verbatim from the engine's png_backend.cpp.)
    png_set_keep_unknown_chunks(p, PNG_HANDLE_CHUNK_ALWAYS, nullptr, 0);
    png_set_read_user_chunk_fn(p, nullptr, ignore_unknown);
}

/* Verbatim from the engine's png_backend.cpp: the one pixel-format
 * conversion set the corpus pins (palette/gray/16-bit/tRNS expansion to
 * RGBA, then the interlace handler). Both copies must stay identical —
 * the corpus byte-compares the two decodes. */
void transforms(png_structp p, png_infop i) {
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

enum class Feed { Clean, OutOfMemory, DataError };

/* All libpng jumps terminate in this leaf: only trivial automatic objects
 * live between setjmp and png_process_data; the callbacks mutate the
 * stream's fields from outside. */
Feed feed_leaf(png_structp png, png_infop info, Status* verdict,
               const uint8_t* bytes, size_t count) {
    if (setjmp(png_jmpbuf(png)))
        return *verdict == Status::OutOfMemory ? Feed::OutOfMemory : Feed::DataError;
    png_process_data(png, info, const_cast<png_bytep>(bytes), count);
    return Feed::Clean;
}

/* info_fn fires when the first IDAT header reaches libpng — the D6 point.
 * The session's metadata itself was built earlier, at the cursor's sight
 * of the same header (the engine's read_header contract); this callback
 * only arms the row format for the combining callbacks. */
void info_fn(png_structp p, png_infop i) {
    auto* s = static_cast<PngStream*>(png_get_progressive_ptr(p));
    s->height_ = int(png_get_image_height(p, i));
    s->final_pass_ = png_get_interlace_type(p, i) == PNG_INTERLACE_ADAM7 ? 6 : 0;
    transforms(p, i);
    png_read_update_info(p, i);
}

/* Every decoded row is combined into the staging canvas at its final
 * place; a last-pass row (pass 6 of Adam7, pass 0 otherwise) completes
 * one more output row. Partial earlier passes stay in the canvas at
 * their touched positions — exactly what the corpus goldens pin for
 * truncations (partial Adam7 pixels in every touched row). */
void row_fn(png_structp p, png_bytep row, png_uint_32 y, int pass) {
    auto* s = static_cast<PngStream*>(png_get_progressive_ptr(p));
    png_progressive_combine_row(p, s->staging_.data() + size_t(y) * size_t(s->row_stride_), row);
    if (pass == s->final_pass_) ++s->rows_complete_;
}

void end_fn(png_structp p, png_infop) {
    static_cast<PngStream*>(png_get_progressive_ptr(p))->feeding_done_ = true;
}

}  // namespace

struct PngStream::PngOwner {
    png_structp png = nullptr;
    png_infop info = nullptr;
};

PngStream::PngStream(RingBuffer& ring) : ring_(ring) {}

PngStream::~PngStream() {
    if (owner_) {
        if (owner_->png) png_destroy_read_struct(&owner_->png, &owner_->info, nullptr);
        delete owner_;
    }
}

void PngStream::restart() {
    /* Wholesale reset after a transient allocation failure: a fresh
     * libpng state re-reads the whole retained input (the PNG stream
     * never consumes the ring), so the next progress() replays the parse
     * from byte 0 with the same deterministic results. */
    if (owner_) {
        if (owner_->png) png_destroy_read_struct(&owner_->png, &owner_->info, nullptr);
        delete owner_;
        owner_ = nullptr;
    }
    fed_ = 0;
    feeding_done_ = false;
    aborted_ = false;
    header_ok_ = false;
    idat_offset_ = 0;
    dims_parsed_ = false;
    dims_width_ = dims_height_ = 0;
    staging_ready_ = false;
    staging_.clear();
    staging_.shrink_to_fit();
    width_ = height_ = final_pass_ = row_stride_ = 0;
    rows_complete_ = 0;
    pixel_status_ = Status::Success;
    leaf_status_ = Status::ErrorInInput;
    libpng_oom_ = false;
    status_ = Status::IncompleteInput;
    /* definitive_ is sticky on purpose: a settled verdict cannot change
     * (the same bytes decide it again on the replay). */
}

/* The IDAT transition: the chunk cursor just saw the IDAT header — the
 * point where the engine's read_header turns true. Build the verdict's
 * metadata from the byte prefix [0, idat) — zero copies, the ring window
 * is contiguous and all pre-IDAT chunks are complete in it — and set up
 * the staging canvas the row callbacks combine into. Returns false when
 * a verdict settled here instead (dimension envelope, transient OOM). */
bool PngStream::begin_idat(const uint8_t* data, size_t idat) {
    header_ok_ = true;
    idat_offset_ = idat;
    /* The engine's open_png envelope, applied at the same point:
     * read_header succeeded (the IDAT header is seen), dimensions known.
     * A malformed IHDR never reaches here — libpng refused it while it
     * was fed (the engine's read_header then fails the same way). */
    if (dims_width_ == 0 || dims_height_ == 0 ||
        uint64_t(dims_width_) * 4u * uint64_t(dims_height_) >
            uint64_t(std::numeric_limits<int32_t>::max())) {
        definitive_ = true;
        status_ = Status::InvalidInput;
        return false;
    }
    /* Metadata: the engine's open_png fields from the same prefix. The
     * libpng queries read the pre-IDAT chunk state (IHDR through the last
     * ancillary chunk are all fed); the scans walk the window in place. */
    png_structp png = owner_->png;
    png_infop info = owner_->info;
    metadata_.format = 0;  // PNG
    metadata_.width = int(png_get_image_width(png, info));
    metadata_.height = int(png_get_image_height(png, info));
    const int color_type = int(png_get_color_type(png, info));
    const bool trns = png_get_valid(png, info, PNG_INFO_tRNS) != 0;
    metadata_.opaque = !(color_type & PNG_COLOR_MASK_ALPHA) && !trns ? 1 : 0;
    /* D6: the eXIf scan stops at the IDAT header — a late eXIf (after
     * the pixels) is ignored, matching original Skia. */
    metadata_.origin = exif_origin(data, idat_offset_);
    const std::vector<uint8_t> icc = raw_icc(data, idat_offset_);
    metadata_.icc = icc;
    metadata_.color_kind = !icc.empty() ? 2 : (png_get_valid(png, info, PNG_INFO_sRGB) ? 1 : 0);
    /* The staging canvas, prefilled like the engine's decode target
     * (PngDecoder::decode_rgba): zeros, with the alpha channel at 255 for
     * an opaque image. Rows only arrive from the IDAT payload, fed after
     * this — no callback can observe the canvas before the prefill. */
    width_ = metadata_.width;
    height_ = metadata_.height;
    row_stride_ = width_ * 4;
    staging_.assign(size_t(row_stride_) * size_t(height_), 0);
    if (metadata_.opaque)
        for (int y = 0; y < height_; ++y)
            for (int x = 0; x < width_; ++x)
                staging_[size_t(y) * size_t(row_stride_) + size_t(x) * 4 + 3] = 255;
    staging_ready_ = true;
    status_ = Status::Success;
    return true;
}

bool PngStream::progress() {
    if (definitive_) return false;      // settled verdict: sticky
    if (feeding_done_ || aborted_) return header_ok_;  // nothing more to feed
    const uint8_t* data = nullptr;
    size_t size = 0;
    ring_.whole(&data, &size);
    if (size < 8) return false;         // not even the signature yet
    try {
        /* One libpng state for the whole stream. Creation returns null
         * on exhaustion (no longjmp yet — the jump buffer is only armed
         * in the feed leaf); failure here is transient like any other. */
        if (!owner_) {
            PngOwner* created = new PngOwner;
            created->png = png_create_read_struct_2(PNG_LIBPNG_VER_STRING, &leaf_status_,
                                                    error_fn, warning_fn, &libpng_oom_,
                                                    png_malloc_latch, png_free_latch);
            if (!created->png) {
                delete created;
                status_ = Status::OutOfMemory;
                return false;
            }
            created->info = png_create_info_struct(created->png);
            if (!created->info) {
                png_destroy_read_struct(&created->png, nullptr, nullptr);
                delete created;
                status_ = Status::OutOfMemory;
                return false;
            }
            png_set_crc_action(created->png, PNG_CRC_ERROR_QUIT, PNG_CRC_WARN_DISCARD);
            unknown_policy(created->png);
            png_set_progressive_read_fn(created->png, this, info_fn, row_fn, end_fn);
            owner_ = created;
        }
        /* The feed follows the engine's cursor contract exactly: the
         * signature, then per chunk its header, then payload and CRC (or
         * only the available bytes of a partial tail — never a double
         * feed, fed_ tracks the exact position). Nothing after IEND is
         * ever presented to libpng. */
        if (fed_ < 8) {
            leaf_status_ = Status::ErrorInInput;
            libpng_oom_ = false;
            const Feed leaf = feed_leaf(owner_->png, owner_->info, &leaf_status_, data, 8);
            if (leaf != Feed::Clean) {
                if (leaf == Feed::OutOfMemory) {
                    restart();
                    status_ = Status::OutOfMemory;
                    return false;
                }
                aborted_ = true;  // a sniffed signature cannot trip libpng; uniform anyway
                return false;
            }
            fed_ = 8;
        }
        ChunkCursor cursor{data, size};
        while (!feeding_done_ && !aborted_) {
            Chunk chunk{};
            if (!cursor.next(chunk)) break;  // <8 bytes for a header: wait
            if (chunk.after_ihdr && chunk.before_idat && chunk.is("acTL")) {
                /* The engine's open_png animation scan: a complete or
                 * partial acTL before IDAT is a definitive verdict, and
                 * the same bytes decide it at end of stream. */
                definitive_ = true;
                status_ = Status::Unimplemented;
                return false;
            }
            if (chunk.is("IHDR") && chunk.complete && chunk.length == 13 && !dims_parsed_) {
                dims_width_ = be32(data + chunk.offset + 8);
                dims_height_ = be32(data + chunk.offset + 12);
                dims_parsed_ = true;
            }
            const size_t header_end = chunk.offset + 8;
            const size_t chunk_end = chunk.complete ? header_end + chunk.length + 4 : size;
            if (chunk.is("IDAT") && !header_ok_ && !begin_idat(data, chunk.offset))
                return false;   // definitive InvalidInput (dimension envelope)
            if (fed_ < chunk_end) {
                const size_t from = fed_ < chunk.offset ? chunk.offset : fed_;
                leaf_status_ = Status::ErrorInInput;
                libpng_oom_ = false;
                const Feed leaf = feed_leaf(owner_->png, owner_->info, &leaf_status_,
                                            data + from, chunk_end - from);
                fed_ = chunk_end;
                if (leaf != Feed::Clean) {
                    if (leaf == Feed::OutOfMemory) {
                        restart();
                        status_ = Status::OutOfMemory;
                        return false;
                    }
                    if (header_ok_) {
                        /* Pixel-phase data error (IDAT CRC, late
                         * critical chunk, misplaced IHDR): the engine's
                         * read_pixels longjmps out the same way and
                         * reports ErrorInInput over the rows decoded so
                         * far. The libpng state is dead: no further
                         * feeding — the verdict settles at read time. */
                        pixel_status_ = Status::ErrorInInput;
                        feeding_done_ = true;
                    } else {
                        /* Header-phase data error (a bad critical CRC,
                         * an invalid IHDR): the engine's read_header
                         * fails the same way and open_png turns that
                         * into IncompleteInput at end of stream. */
                        aborted_ = true;
                    }
                    break;
                }
            }
        }
        return header_ok_;  // status_ was set to Success by begin_idat
    } catch (const std::bad_alloc&) {
        /* A prefix scan or the staging canvas ran out of memory:
         * transient by contract, the replay starts from byte 0. */
        restart();
        status_ = Status::OutOfMemory;
        return false;
    }
}

Status PngStream::decode_rgba(uint8_t* dst, size_t size, size_t stride) {
    /* The engine's decode target guard (PngDecoder::decode_rgba), then
     * the whole canvas: zeros and opaque alpha beyond the decoded
     * pixels, partial Adam7 pixels in every touched row — the facade
     * copies all height rows for a PNG regardless of the verdict. */
    const size_t row = size_t(width_) * 4;
    if (!dst || stride < row || size < row || size_t(height_ - 1) > (size - row) / stride)
        return Status::InvalidParameters;
    if (!staging_ready_) return Status::InternalError;
    for (int y = 0; y < height_; ++y)
        std::memcpy(dst + size_t(y) * stride, staging_.data() + size_t(y) * size_t(row_stride_), row);
    if (pixel_status_ != Status::Success) return pixel_status_;  // ErrorInInput
    /* Rows decide, not IEND: the engine's read_pixels returns Success as
     * soon as the last row's final pass is in, even mid-IDAT (the
     * corpus's interlace truncations past the last row decode to
     * Success). */
    return rows_complete_ >= height_ ? Status::Success : Status::IncompleteInput;
}

}  // namespace kodec
