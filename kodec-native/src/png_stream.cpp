#include "png_stream.h"

#include <png.h>

#include <algorithm>
#include <cstdlib>
#include <limits>
#include <setjmp.h>

namespace kodec {
namespace {

/* Error confinement mirrors the engine (png_backend.cpp): each setjmp
 * leaf contains only trivial automatic objects, so neither a library
 * longjmp nor our callbacks cross a C++ destructor or escape this file.
 * The error/allocation/pixel-format policy itself (error_fn, the malloc
 * latch, unknown chunks, transforms) is png_policy in png_stream.h: one
 * shared definition for the engine and the stream. */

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
    png_policy::transforms(p, i);
    png_read_update_info(p, i);
}

/* Every decoded row is combined into the staging canvas at its final
 * place; a last-pass row (pass 6 of Adam7, pass 0 otherwise) completes
 * one more output row. Partial earlier passes stay in the canvas at
 * their touched positions — exactly what the corpus goldens pin for
 * truncations (partial Adam7 pixels in every touched row). The canvas is
 * always armed before any IDAT payload is fed (the stream stops at the
 * IDAT header until arm_canvas); the guard is defensive.
 *
 * The sampled staging (the row-skip): libpng inflates and unfilters
 * EVERY source row and calls this for each — the CPU stays at 100%, only
 * the MATERIALIZATION skips.
 *   - Non-interlaced: a source row materializes only when it lands on
 *     the phase grid (y == next_kept_, the monotone phase_coord cursor —
 *     the clamp of the tail kept row is handled by the same cursor); the
 *     combine goes to the full-width scratch row and the kept columns
 *     extract into staging_[kept_rows_].
 *   - Adam7: the passes RE-WALK the output rows (row_fn fires for every
 *     output row of every pass — real expanded data or NULL), so y is not
 *     monotone and the kept-row test is a binary search in the sorted
 *     kept_source_ list; a kept row combines EVERY pass that touches it
 *     into the same full-width staging row (the even passes full-copy
 *     their blocky expansion, the odd passes merge their pixels, pass 6
 *     final-copies the odd rows) — the accumulation the delivery
 *     extracts (copy_row). The accumulate target must persist across
 *     passes, which is exactly the design's partial-pass buffer
 *     (outH*4*W, ~n memory). rows_complete_ counts SOURCE rows either
 *     way (the pass-6 fires — all output rows, NULL included): the
 *     settle truth (a truncated queue must stay truncated) never loses a
 *     row the materialization skipped. */
void row_fn(png_structp p, png_bytep row, png_uint_32 y, int pass) {
    auto* s = static_cast<PngStream*>(png_get_progressive_ptr(p));
    if (!s->staging_ready_) return;
    if (s->adam7_sampled_) {
        const auto it = std::lower_bound(s->kept_source_.begin(), s->kept_source_.end(),
                                         static_cast<int32_t>(y));
        if (it != s->kept_source_.end() && *it == static_cast<int32_t>(y)) {
            const int dy = static_cast<int>(it - s->kept_source_.begin());
            /* NULL rows (the fires libpng uses to walk rows a pass does
             * not own) are no-ops inside png_progressive_combine_row —
             * the count below still advances, exactly like the full
             * decode's canvas would. */
            png_progressive_combine_row(p, s->staging_.data() + size_t(dy) * size_t(s->row_stride_),
                                        row);
        }
    } else if (s->staged_sampled_) {
        if (int(y) == s->next_kept_) {
            png_progressive_combine_row(p, s->scratch_.data(), row);
            uint8_t* dst = s->staging_.data() + size_t(s->kept_rows_) * size_t(s->row_stride_);
            const uint8_t* src = s->scratch_.data();
            for (int dx = 0; dx < s->out_width_; ++dx)
                std::memcpy(dst + size_t(dx) * 4,
                            src + size_t(phase_coord(dx, s->sample_size_, s->width_)) * 4, 4);
            ++s->kept_rows_;
            /* The cursor advances to the next kept source row; past the
             * last kept row the sentinel (the source height) can never
             * match — the queue's rows only count, they never
             * materialize. phase_coord is strictly increasing until the
             * tail clamp, so one cursor pass is exact. */
            s->next_kept_ = s->kept_rows_ < s->out_height_
                                ? phase_coord(s->kept_rows_, s->sample_size_, s->height_)
                                : s->height_;
        }
    } else {
        png_progressive_combine_row(p, s->staging_.data() + size_t(y) * size_t(s->row_stride_), row);
    }
    if (pass == s->final_pass_) {
        ++s->rows_complete_;
        /* The Adam7 delivery-space cursor: a kept row is servable (final)
         * once its pass-6 slot has fired — pass 6 walks the output rows
         * in order, so the kept rows whose SOURCE row is below the fire
         * count are exactly the fired ones. */
        while (s->adam7_sampled_ && s->final_kept_ < s->out_height_ &&
               s->kept_source_[s->final_kept_] < s->rows_complete_)
            ++s->final_kept_;
    }
}

void end_fn(png_structp p, png_infop) {
    auto* s = static_cast<PngStream*>(png_get_progressive_ptr(p));
    s->feeding_done_ = true;
    s->container_complete_ = true;  // libpng processed IEND: the container is complete
}

}  // namespace

struct PngStream::PngOwner {
    png_structp png = nullptr;
    png_infop info = nullptr;
};

PngStream::PngStream(InputBuffer& ring) : ring_(ring) {}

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
    walk_pos_ = 8;
    walk_ihdr_ = walk_plte_ = walk_idat_ = false;
    feeding_done_ = false;
    container_complete_ = false;
    aborted_ = false;
    header_ok_ = false;
    idat_offset_ = 0;
    dims_parsed_ = false;
    dims_width_ = dims_height_ = 0;
    dims_depth_ = 8;
    dims_color_type_ = 6;
    dims_interlace_ = 0;
    anim_ = ApngScan{};  // the whole scan restarts: the replay re-feeds every chunk
    last_decode_rows_ = 0;
    staging_ready_ = false;
    staging_.clear();
    staging_.shrink_to_fit();
    width_ = height_ = final_pass_ = row_stride_ = 0;
    rows_complete_ = 0;
    /* The armed sampled state resets with the canvas it belongs to;
     * sample_size_ STAYS: it is the session's transmitted intent, and the
     * replay re-arms with the same factor (a transient OOM must not drop
     * the sampling decision). */
    staged_sampled_ = false;
    adam7_sampled_ = false;
    out_width_ = out_height_ = 0;
    kept_rows_ = next_kept_ = 0;
    final_kept_ = 0;
    kept_source_.clear();
    kept_source_.shrink_to_fit();
    scratch_.clear();
    scratch_.shrink_to_fit();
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
 * is contiguous and all pre-IDAT chunks are complete in it. The staging
 * canvas is NOT allocated here (the streaming contract defers the full
 * w×4×h buffer until the caller asks for rows or end of stream); the
 * iCCP inflate stays: kdc_info.profile_size is metadata the session must
 * report at first READY, and it is bounded by the iCCP chunk in the ring.
 * Returns false when a verdict settled here instead (dimension envelope,
 * transient OOM). */
bool PngStream::begin_idat(const uint8_t* data, size_t idat) {
    header_ok_ = true;
    idat_offset_ = idat;
    /* The engine's open_png guards, applied at the same point: read_header
     * succeeded (the IDAT header is seen), dimensions known. A malformed
     * IHDR never reaches here — libpng refused it while it was fed (the
     * engine's read_header then fails the same way). Zero dimensions are a
     * malformed image (InvalidInput); the envelope (w×4×h over INT32_MAX)
     * is the engine's open-time dimension limit (LimitExceeded → KDC_LIMIT). */
    if (dims_width_ == 0 || dims_height_ == 0) {
        definitive_ = true;
        status_ = Status::InvalidInput;
        return false;
    }
    if (uint64_t(dims_width_) * 4u * uint64_t(dims_height_) >
        uint64_t(std::numeric_limits<int32_t>::max())) {
        definitive_ = true;
        status_ = Status::LimitExceeded;
        return false;
    }
    /* The animation's verdict at the IDAT transition (mirrors the engine's
     * open_png): an interlaced base image is outside the managed
     * pixel-format scope. For the frame-0 identity the spec needs the
     * first fcTL: a pre-IDAT fcTL settles it here (the animation's
     * headers are complete — the info reports READY at the IDAT header,
     * D6); with no fcTL yet the identity is legally undetermined (the
     * spec's second layout declares frames after IDAT) and the session
     * stays SUSPENDED — the info does not report, the reads stay
     * NEED_INPUT — until the first fcTL arrives or the stream ends. */
    bool animation_ready = true;
    if (anim_.active) {
        const Status animation = apng_at_idat(anim_, dims_interlace_);
        if (animation != Status::Success) {
            definitive_ = true;
            status_ = animation;
            return false;
        }
        animation_ready = !anim_.frames.empty();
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
    // The verdict settles READY only when the animation's headers are
    // complete; an undetermined frame-0 identity keeps the session
    // suspended (IncompleteInput → NEED_INPUT) until the first fcTL or
    // end of stream — never a READY the remaining stream could retract.
    status_ = animation_ready ? Status::Success : Status::IncompleteInput;
    return true;
}

void PngStream::arm_canvas() {
    if (!header_ok_ || staging_ready_) return;
    /* The staging canvas, prefilled like the engine's decode target
     * (PngDecoder::decode_rgba): zeros, with the alpha channel at 255 for
     * an opaque image. Rows only arrive from the IDAT payload, fed after
     * this — no callback can observe the canvas before the prefill. */
    width_ = metadata_.width;
    height_ = metadata_.height;
    /* The sampled staging decision (the row-skip): the transmitted factor
     * n >= 2 stages the phase grid's geometry, whatever the interlace
     * mode — the session validates the scope (PNG static and animated
     * alike; an animated base is non-interlaced by the animation's own
     * verdict) at configure. Non-interlaced stages the reduced grid
     * (~n^2); Adam7 stages the kept rows at FULL width (the partial-pass
     * buffer, ~n): every pass combines into the same row, so the
     * accumulation target must survive across passes. */
    staged_sampled_ = sample_size_ >= 2;
    adam7_sampled_ = staged_sampled_ && dims_interlace_ != 0;
    out_width_ = staged_sampled_ ? rounded_dim(width_, sample_size_) : width_;
    out_height_ = staged_sampled_ ? rounded_dim(height_, sample_size_) : height_;
    row_stride_ = (adam7_sampled_ ? width_ : out_width_) * 4;
    staging_.assign(size_t(row_stride_) * size_t(out_height_), 0);
    if (staged_sampled_) {
        if (adam7_sampled_) {
            /* The sorted kept SOURCE rows: row_fn's membership test (the
             * passes re-walk the output rows, so a cursor cannot work) —
             * outH*4 bytes, part of the ~n staging. */
            kept_source_.resize(size_t(out_height_));
            for (int dy = 0; dy < out_height_; ++dy)
                kept_source_[size_t(dy)] = phase_coord(dy, sample_size_, height_);
            final_kept_ = 0;
        } else {
            /* One full-width scratch row: the combine target of a kept row
             * (png_progressive_combine_row writes the full W*4 row bytes)
             * before the kept columns extract into staging_. Reused across
             * rows — the memory gain stays ~n^2 (outW*4*outH + 4*W). */
            scratch_.assign(size_t(width_) * 4, 0);
            kept_rows_ = 0;
            next_kept_ = phase_coord(0, sample_size_, height_);
        }
    }
    if (metadata_.opaque)
        for (int y = 0; y < out_height_; ++y)
            for (int x = 0; x < (adam7_sampled_ ? width_ : out_width_); ++x)
                staging_[size_t(y) * size_t(row_stride_) + size_t(x) * 4 + 3] = 255;
    staging_ready_ = true;
}

/* The DELIVERY-space progress (the streaming read's cursor): the kept rows
 * servable right now. Non-interlaced sampled: a kept row is final the
 * moment its source row materializes (kept_rows_). Adam7 sampled: a kept
 * row is final once its pass-6 slot has fired (final_kept_ — pass 6 walks
 * the output rows in order, so earlier passes have fully settled the row
 * by then; an unfired kept row may still change under the later passes and
 * must not cross a streaming read). Unsampled: the source rows. */
int PngStream::canvas_rows() const {
    if (!staged_sampled_) return rows_complete_;
    return adam7_sampled_ ? final_kept_ : kept_rows_;
}

void PngStream::copy_row(int dy, int first, int count, uint8_t* dst) const {
    const uint8_t* src = staging_.data() + size_t(dy) * size_t(row_stride_);
    if (adam7_sampled_) {
        /* The kept-column extraction at the delivery (the design §4.4):
         * the partial-pass row is full-width; the output gathers the
         * phase grid over the source width. */
        for (int dx = 0; dx < count; ++dx)
            std::memcpy(dst + size_t(dx) * 4,
                        src + size_t(phase_coord(first + dx, sample_size_, width_)) * 4, 4);
    } else {
        std::memcpy(dst, src + size_t(first) * 4, size_t(count) * 4);
    }
}

Status PngStream::settled_status() const {
    if (pixel_status_ != Status::Success) return pixel_status_;  // ErrorInInput
    /* Rows decide, not IEND: the engine's read_pixels returns Success as
     * soon as the last row's final pass is in, even mid-IDAT (the
     * corpus's interlace truncations past the last row decode to
     * Success). The count is the SOURCE rows and the SOURCE height: a
     * sampled decode that materialized every kept row still settles
     * IncompleteInput while libpng has not inflated every source row —
     * skipping the queue's materialization must never turn a truncated
     * file into a complete one (the settle matrix's queue truth; the
     * mutation proof: the delivery-space check turns tall-cut-r7 into a
     * false FRAME_DONE and the matrix pin goes red). */
    return rows_complete_ >= height_ ? Status::Success : Status::IncompleteInput;
}

bool PngStream::progress() {
    if (definitive_) return false;      // settled verdict: sticky
    // "Headers complete" = READY: for an animation whose frame-0 identity
    // is still undetermined the session stays suspended (FALSE — the info
    // does not report until the first fcTL or end of stream), so neither
    // early return can promise a READY the remaining stream could retract.
    if (feeding_done_ || aborted_) return header_ok_ && status_ == Status::Success;
    if (header_ok_ && !staging_ready_) return status_ == Status::Success;  // canvas deferred: stop at the IDAT header until arm_canvas()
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
                                                    png_policy::error_fn, png_policy::warning_fn,
                                                    &libpng_oom_, png_policy::png_malloc_latch,
                                                    png_policy::png_free_latch);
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
            png_policy::unknown_policy(created->png);
            png_set_progressive_read_fn(created->png, this, info_fn, row_fn, end_fn);
            owner_ = created;
        }
        /* The feed follows the engine's cursor contract exactly: the
         * signature, then per chunk its header, then payload and CRC (or
         * only the available bytes of a partial tail — never a double
         * feed, fed_ tracks the exact position). Nothing after IEND is
         * ever presented to libpng. The chunk walk resumes from walk_pos_
         * (the last boundary the cursor reached): O(new bytes) per call,
         * whatever the poll pattern. */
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
        cursor.pos = walk_pos_;
        cursor.ihdr = walk_ihdr_;
        cursor.plte = walk_plte_;
        cursor.idat = walk_idat_;
        while (!feeding_done_ && !aborted_) {
            Chunk chunk{};
            /* The walk resumes at the last chunk it reached (its START,
             * with the flags as they stood before it): the cursor drives
             * the feeding (fed_ catches up per chunk), so the cached
             * position may never skip an unfed chunk — a resumed walk
             * re-reads one chunk header, O(1) per call. */
            walk_pos_ = cursor.pos;
            walk_ihdr_ = cursor.ihdr;
            walk_plte_ = cursor.plte;
            walk_idat_ = cursor.idat;
            if (!cursor.next(chunk)) break;  // <8 bytes for a header: wait
            if (chunk.is("IHDR") && chunk.complete && chunk.length == 13 && !dims_parsed_) {
                dims_width_ = be32(data + chunk.offset + 8);
                dims_height_ = be32(data + chunk.offset + 12);
                dims_depth_ = data[chunk.offset + 8 + 8];
                dims_color_type_ = data[chunk.offset + 8 + 9];
                dims_interlace_ = data[chunk.offset + 8 + 12];
                dims_parsed_ = true;
                anim_.canvas_width = int(dims_width_);
                anim_.canvas_height = int(dims_height_);
            }
            /* The animation scan rides the walk: every COMPLETE chunk the
             * cursor reaches feeds the scan, whose verdicts settle here —
             * exactly where their evidence is (an acTL lie at its fcTL, a
             * sequence gap at the gap, the base-frame absence at the IDAT
             * header). A partial tail chunk waits for its remainder. */
            if (chunk.complete && dims_parsed_) {
                const Status animation = anim_.feed(chunk, data);
                if (animation != Status::Success) {
                    definitive_ = true;
                    status_ = animation;
                    return false;
                }
                // The first fcTL completes the animation's headers: the
                // suspended session settles READY here (the frame-0
                // identity is known — the default image's frame or an
                // fdAT frame).
                if (header_ok_ && status_ != Status::Success && anim_.active && !anim_.frames.empty())
                    status_ = Status::Success;
            }
            const size_t header_end = chunk.offset + 8;
            const size_t chunk_end = chunk.complete ? header_end + chunk.length + 4 : size;
            if (chunk.is("IDAT") && !header_ok_) {
                if (!begin_idat(data, chunk.offset)) return false;   // definitive verdict (malformed IHDR / dimension envelope)
                if (!staging_ready_) break;  // canvas deferred: the next progress() (after arm_canvas) feeds the IDAT payload
            }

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
        /* A complete container (libpng processed IEND) must carry every
         * frame the acTL declared — the settled half of the lie check
         * (the "more frames than declared" direction fired at its fcTL).
         * Truncated containers stay truncations: the base frame still
         * decodes, the absent frames' reads report the truth (a frame
         * read of an undelivered index refuses, kodec.h's frame-layout
         * discipline). */
        if (container_complete_ && !definitive_) {
            const Status settled = apng_settled(anim_);
            if (settled != Status::Success) {
                definitive_ = true;
                status_ = settled;
                return false;
            }
        }
        // The streaming contract's "headers complete": for an animation
        // whose frame-0 identity is still undetermined the session stays
        // suspended (NEED_INPUT — the info does not report until the
        // first fcTL or end of stream), so a READY can never be retracted.
        return header_ok_ && status_ == Status::Success;
    } catch (const std::bad_alloc&) {
        /* A prefix scan or the staging canvas ran out of memory:
         * transient by contract, the replay starts from byte 0. */
        restart();
        status_ = Status::OutOfMemory;
        return false;
    }
}

Status PngStream::decode_rgba(uint8_t* dst, size_t size, size_t stride) {
    /* The delivery geometry (the sampling factor decides — the same
     * derivation arm_canvas() runs, computed WITHOUT arming so a refusing
     * read allocates nothing): the engine's decode target guard, then the
     * whole canvas: zeros and opaque alpha beyond the decoded pixels,
     * partial Adam7 pixels in every touched row — the facade copies all
     * armed rows for a PNG regardless of the verdict. */
    last_decode_rows_ = 0;
    const bool sampled = sample_size_ >= 2;
    const int width = sampled ? rounded_dim(metadata_.width, sample_size_) : metadata_.width;
    const int height = sampled ? rounded_dim(metadata_.height, sample_size_) : metadata_.height;
    const size_t row = size_t(width) * 4;
    if (!dst || stride < row || size < row || size_t(height - 1) > (size - row) / stride)
        return Status::InvalidParameters;
    /* The deferred canvas: a session that never read before end of stream
     * arms here (the end-of-stream open path). bad_alloc propagates —
     * transient, the replay restarts from byte 0. */
    if (!staging_ready_) arm_canvas();
    if (!staging_ready_) return Status::InternalError;
    for (int y = 0; y < height; ++y)
        copy_row(y, 0, width, dst + size_t(y) * stride);
    const Status status = settled_status();
    /* The delivered count in DELIVERY space (the settle matrix rule 1: a
     * skipped source row is never counted): the kept rows whose source row
     * libpng completed — for Adam7, whose pass-6 slot fired. Success
     * delivers every armed row. */
    int delivered = rows_complete_;
    if (staged_sampled_) {
        delivered = 0;
        while (delivered < out_height_ && phase_coord(delivered, sample_size_, height_) < rows_complete_)
            ++delivered;
    }
    last_decode_rows_ = status == Status::Success ? height
                        : std::min(delivered, height);
    return status;
}

/* One frame's RAW rect pixels at the rect position of the canvas-size dst
 * (the compositor is the consumer's job — Phase B). Frame 0 IS the base
 * image when the animation declared it (an fcTL before IDAT): the
 * ordinary canvas decode above. Otherwise every frame — frame 0 included
 * — inflates its own fdAT datastream (the shared apng_decode_frame,
 * carrying the base image's PLTE/tRNS, through a synthetic single-image
 * PNG, so every pixel format converts exactly like the base image's) and
 * its rows land in the rect; the rest of dst stays untouched (the
 * facade's zero fill). Sampled: the rect's kept pixels land at their
 * GLOBAL canvas-grid positions directly (the design §4.5 — the factor
 * comes from the canvas IHDR, outputSize(frame) stays the sampled
 * canvas), no rect copy follows. */
Status PngStream::decode_frame_rgba(uint8_t* dst, size_t size, size_t stride, int index) {
    last_decode_rows_ = 0;  // every outcome below reports a fresh row count (never a stale one)
    if (!anim_.active || index < 0 || index >= frame_count())
        return index == 0 ? decode_rgba(dst, size, stride) : Status::InvalidParameters;
    if (index >= int(anim_.frames.size())) return Status::IncompleteInput;  // declared, never delivered (truncated container)
    if (index == 0 && anim_.default_image_is_frame0) return decode_rgba(dst, size, stride);
    const FrameMeta& meta = anim_.frames[index];
    /* The delivery geometry (the sampling factor decides — the same
     * derivation decode_rgba runs, computed WITHOUT arming): the caller's
     * buffer is the SAMPLED canvas for a sampled session. */
    const bool sampled = sample_size_ >= 2;
    const int width = sampled ? rounded_dim(metadata_.width, sample_size_) : metadata_.width;
    const int height = sampled ? rounded_dim(metadata_.height, sample_size_) : metadata_.height;
    const size_t row = size_t(width) * 4;
    if (!dst || stride < row || size < row || size_t(height - 1) > (size - row) / stride)
        return Status::InvalidParameters;
    const ApngFrame& span = anim_.frame_data[index];
    int decoded = 0;
    Status status;
    if (sampled) {
        /* The fdAT rect mapped onto the canvas's global phase grid: the
         * kept pixels of the rect materialize straight into the sampled
         * canvas at (dx, dy) — only one rect row of scratch lives outside
         * the canvas (the design's honest-gain table, ~n^2 total). */
        ApngSampledMap map;
        map.sample_size = sample_size_;
        map.canvas_width = metadata_.width;
        map.canvas_height = metadata_.height;
        map.rect_x = meta.x;
        map.rect_y = meta.y;
        status = apng_decode_frame(anim_.data.data() + span.data_begin,
                                   span.data_end - span.data_begin,
                                   meta.w, meta.h, dims_depth_, dims_color_type_,
                                   metadata_.opaque != 0, &anim_.plte, &anim_.trns,
                                   dst, stride, &decoded, &map);
    } else {
        std::vector<uint8_t> tight(size_t(meta.w) * 4 * size_t(meta.h), 0);
        status = apng_decode_frame(anim_.data.data() + span.data_begin,
                                   span.data_end - span.data_begin,
                                   meta.w, meta.h, dims_depth_, dims_color_type_,
                                   metadata_.opaque != 0, &anim_.plte, &anim_.trns,
                                   tight.data(), size_t(meta.w) * 4, &decoded);
        if (status != Status::OutOfMemory) {
            const size_t cell = size_t(meta.w) * 4;
            for (int r = 0; r < meta.h; ++r)
                std::memcpy(dst + size_t(meta.y + r) * stride + size_t(meta.x) * 4,
                            tight.data() + size_t(r) * cell, cell);
        }
    }
    /* A transient denial reports ZERO rows in both shapes (aligned: the
     * decode delivered nothing the retry would not re-produce; the
     * pre-denial partial count stays inside the engine — the caller
     * checks *rows only on a settled verdict). */
    if (status == Status::OutOfMemory) {
        last_decode_rows_ = 0;
        return status;
    }
    last_decode_rows_ = status == Status::Success ? height : std::min(decoded, height);
    return status;
}

}  // namespace kodec
