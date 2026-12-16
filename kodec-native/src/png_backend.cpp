#include "codec_backend.h"
#include "png_stream.h"
#include "png.h"
#include "zlib.h"
#include <cstdlib>
#include <cstring>
#include <limits>

namespace kodec {
namespace {
/* The chunk-scan primitives (be32, Chunk, ChunkCursor), the libpng
 * error/allocation/pixel-format policy (png_policy::) and the two byte
 * scanners the streaming adapter reuses (raw_icc, exif_origin) live in
 * png_stream.{h,cpp}: one bounds rule and one policy, one definition,
 * two users — this engine file and the session's PNG stream. */
struct ReadState {
    const uint8_t* data;
    size_t size, offset;
    Status status;
    bool oom;  // latched by png_malloc_latch, consulted by error_fn
    uint8_t* pixels;
    size_t stride;
    bool ended;
    bool rows_complete;
    int height, final_pass;
};
bool read_header(png_structp p, png_infop i, ReadState* s) {
    if (setjmp(png_jmpbuf(p))) return false;
    png_set_crc_action(p, PNG_CRC_ERROR_QUIT, PNG_CRC_WARN_DISCARD);
    png_policy::unknown_policy(p);
    png_set_progressive_read_fn(p, nullptr, nullptr, nullptr, nullptr);
    png_process_data(p, i, const_cast<png_bytep>(s->data), 8);
    // Original Skia opens after seeing the IDAT header without validating or
    // consuming its payload/length; malformed IDAT belongs to getPixels status.
    ChunkCursor cursor{s->data, s->size}; Chunk chunk{};
    while (cursor.next(chunk)) {
        if (chunk.is("IDAT")) return true;
        png_process_data(p, i, const_cast<png_bytep>(s->data + chunk.offset), 8);
        if (!chunk.complete) return false;
        png_process_data(p, i, const_cast<png_bytep>(s->data + chunk.offset + 8), chunk.length + 4);
    }
    return false;
}
void info_fn(png_structp p, png_infop i) {
    auto* s = static_cast<ReadState*>(png_get_progressive_ptr(p));
    s->height = int(png_get_image_height(p, i));
    s->final_pass = png_get_interlace_type(p, i) == PNG_INTERLACE_ADAM7 ? 6 : 0;
    png_policy::transforms(p, i);
    png_read_update_info(p, i);
}
void row_fn(png_structp p, png_bytep row, png_uint_32 y, int pass) {
    auto* s = static_cast<ReadState*>(png_get_progressive_ptr(p));
    png_progressive_combine_row(p, s->pixels + y * s->stride, row);
    if (int(y) == s->height - 1 && pass == s->final_pass) s->rows_complete = true;
}
void end_fn(png_structp p, png_infop) {
    static_cast<ReadState*>(png_get_progressive_ptr(p))->ended = true;
}
Status read_pixels(png_structp p, png_infop i, ReadState* s) {
    if (setjmp(png_jmpbuf(p))) return s->status;
    png_set_crc_action(p, PNG_CRC_ERROR_QUIT, PNG_CRC_WARN_DISCARD);
    png_policy::unknown_policy(p);
    png_set_progressive_read_fn(p, s, info_fn, row_fn, end_fn);
    png_process_data(p, i, const_cast<png_bytep>(s->data), 8);
    ChunkCursor cursor{s->data, s->size}; Chunk chunk{};
    while (cursor.next(chunk)) {
        png_process_data(p, i, const_cast<png_bytep>(s->data + chunk.offset), 8);
        const size_t available = s->size - chunk.offset - 8;
        png_process_data(p, i, const_cast<png_bytep>(s->data + chunk.offset + 8),
            chunk.complete ? chunk.length + 4 : available);
    }
    return s->rows_complete ? Status::Success : Status::IncompleteInput;
}
} // namespace

/* Inflate opaque iCCP bytes independently of libpng's ICC semantic validation.
 * Allocation and container/zlib lengths remain checked; no colour transform.
 * Shared with the streaming adapter (declared in png_stream.h). */
std::vector<uint8_t> raw_icc(const uint8_t* data, size_t size) {
    std::vector<uint8_t> result;
    bool seen = false;
    ChunkCursor cursor{data, size}; Chunk chunk{};
    while (cursor.next(chunk)) {
        const size_t pos = chunk.offset, length = chunk.length;
        if (chunk.complete && chunk.after_ihdr && chunk.before_plte && chunk.before_idat && chunk.is("iCCP")) {
            if (seen) return {};
            seen = true;
            if (length > std::numeric_limits<uInt>::max() - 4 ||
                crc32(0, data + pos + 4, static_cast<uInt>(length + 4)) != be32(data + pos + 8 + length)) return {};
            const uint8_t* payload = data + pos + 8;
            size_t name = 0;
            while (name < length && payload[name] && name < 80) ++name;
            if (name == 0 || name > 79 || name + 2 >= length || payload[name] || payload[name + 1]) return {};
            z_stream z{};
            z.next_in = const_cast<Bytef*>(payload + name + 2);
            z.avail_in = static_cast<uInt>(length - name - 2);
            if (inflateInit(&z) != Z_OK) throw std::bad_alloc();
            try {
                int status = Z_OK;
                while (status == Z_OK) {
                    uint8_t buffer[16384];
                    z.next_out = buffer; z.avail_out = sizeof(buffer);
                    status = inflate(&z, Z_NO_FLUSH);
                    // Window allocation can fail after inflateInit succeeded.
                    // The catch below calls inflateEnd exactly once before open
                    // propagates OutOfMemory; never publish a lost-profile codec.
                    if (status == Z_MEM_ERROR) throw std::bad_alloc();
                    const size_t count = sizeof(buffer) - z.avail_out;
                    if (count > size_t(std::numeric_limits<int32_t>::max()) - result.size()) throw std::bad_alloc();
                    result.insert(result.end(), buffer, buffer + count);
                }
                const bool valid = status == Z_STREAM_END && z.avail_in == 0;
                inflateEnd(&z);
                if (!valid) result.clear();
            } catch (...) { inflateEnd(&z); throw; }
        }
    }
    return result;
}

/* Origin of the first valid eXIf chunk after IHDR in the given span, 1
 * when absent or malformed. Declared in png_stream.h: the legacy open_png
 * passes the whole input; the streaming session passes the pre-IDAT
 * prefix [D6: a late eXIf is ignored]. */
int exif_origin(const uint8_t* data, size_t size) {
    ChunkCursor cursor{data, size}; Chunk chunk{};
    while (cursor.next(chunk)) {
        const size_t pos = chunk.offset, length = chunk.length;
        if (chunk.complete && chunk.after_ihdr && chunk.is("eXIf") && length >= 8 &&
            length <= std::numeric_limits<uInt>::max() - 4 &&
            crc32(0, data + pos + 4, static_cast<uInt>(length + 4)) == be32(data + pos + 8 + length)) {
            const uint8_t* tiff = data + pos + 8;
            const bool little = tiff[0] == 'I' && tiff[1] == 'I';
            if (!little && !(tiff[0] == 'M' && tiff[1] == 'M')) return 1;
            auto short_at = [tiff, little](size_t at) -> uint16_t {
                return little ? uint16_t(tiff[at] | (uint16_t(tiff[at + 1]) << 8)) :
                    uint16_t((uint16_t(tiff[at]) << 8) | tiff[at + 1]);
            };
            auto long_at = [tiff, little](size_t at) -> uint32_t {
                return little ? uint32_t(tiff[at]) | (uint32_t(tiff[at + 1]) << 8) |
                    (uint32_t(tiff[at + 2]) << 16) | (uint32_t(tiff[at + 3]) << 24) : be32(tiff + at);
            };
            if (short_at(2) != 42) return 1;
            const size_t ifd = long_at(4);
            if (ifd > length - 2) return 1;
            const size_t count = short_at(ifd);
            if (count > (length - ifd - 2) / 12) return 1;
            for (size_t index = 0; index < count; ++index) {
                const size_t entry = ifd + 2 + index * 12;
                if (short_at(entry) == 0x112 && short_at(entry + 2) == 3 && long_at(entry + 4) == 1) {
                    const int origin = short_at(entry + 8);
                    return origin >= 1 && origin <= 8 ? origin : 1;
                }
            }
        }
    }
    return 1;
}

/* ── The APNG animation scan (declared in png_stream.h; one definition for
 * the engine's open_png and the session's PngStream) ── */

namespace {

/* The plain-integer duration mapping (the GIF GCE delay's exact-integer
 * style): num·1000 / (den ? den : 100) — the APNG convention reads a zero
 * denominator as 100 — clamped to the int32 the ABI carries. */
int32_t apng_duration(uint32_t num, uint32_t den) {
    const uint64_t ms = uint64_t(num) * 1000u / (den ? den : 100u);
    return ms > uint64_t(std::numeric_limits<int32_t>::max())
               ? std::numeric_limits<int32_t>::max() : int32_t(ms);
}

}  // namespace

Status ApngScan::feed(const Chunk& chunk, const uint8_t* data_bytes) {
    const uint8_t* payload = data_bytes + chunk.offset + 8;
    const uint32_t length = chunk.length;
    if (chunk.after_ihdr && chunk.before_idat && chunk.is("acTL")) {
        // Exactly one, complete and exactly 8 bytes; the spec's "unsigned
        // int" runs 0..2^31-1, so a count of zero — or one beyond the
        // range, which the ABI's int32 frame_count could not represent
        // truthfully either — refuses the file as malformed. A partial
        // acTL never reaches here (the caller feeds complete chunks only
        // — a truncated container stays a truncation, the caller's
        // settled verdict).
        if (active || length != 8) return Status::InvalidInput;
        num_frames = be32(payload);
        num_plays = be32(payload + 4);
        if (num_frames == 0 || num_frames > uint32_t(std::numeric_limits<int32_t>::max()))
            return Status::InvalidInput;
        active = true;
        return Status::Success;
    }
    if (chunk.is("PLTE")) {
        // The palette the frames inherit ("each frame inherits every
        // property specified by any critical or ancillary chunk before
        // the first IDAT"). Captured verbatim for the synthetic frame
        // streams — captured whether or not the acTL has been seen yet
        // (the chunk order between PLTE and acTL is unspecified). A
        // duplicate PLTE is a broken file the base decode refuses
        // through libpng regardless.
        if (plte.empty()) plte.assign(payload, payload + length);
        return Status::Success;
    }
    if (chunk.is("tRNS")) {
        if (trns.empty()) trns.assign(payload, payload + length);
        return Status::Success;
    }
    if (!active) return Status::Success;  // fcTL/fdAT without acTL: unknown ancillary chunks
    if (chunk.is("fcTL")) {
        if (length < 26) return Status::InvalidInput;
        const uint32_t seq = be32(payload);
        if (seq != expected_seq) return Status::InvalidInput;  // out of sequence
        const uint32_t w = be32(payload + 4), h = be32(payload + 8);
        const uint32_t x = be32(payload + 12), y = be32(payload + 16);
        const uint32_t delay_num = be16(payload + 20), delay_den = be16(payload + 22);
        const uint8_t dispose = payload[24], blend = payload[25];
        // The geometry check in 64 bits: x + w must not wrap in uint32
        // (a crafted pair could wrap to 0 and slip a frame past the canvas).
        if (w == 0 || h == 0 || uint64_t(x) + w > uint64_t(canvas_width) ||
            uint64_t(y) + h > uint64_t(canvas_height))
            return Status::InvalidInput;  // every frame must lie within the canvas
        if (dispose > 2 || blend > 1) return Status::InvalidInput;
        if (chunk.before_idat) {
            // The default image's fcTL: exactly one may precede IDAT, the
            // animation may not already carry a later frame, and the spec
            // pins it to the whole canvas at (0,0).
            if (!frame_data.empty()) return Status::InvalidInput;
            if (x != 0 || y != 0 || w != uint32_t(canvas_width) || h != uint32_t(canvas_height))
                return Status::InvalidInput;
            default_image_is_frame0 = true;
        } else {
            if (frame_data.size() >= num_frames) return Status::InvalidInput;  // more frames than declared
            // The flag stays FALSE: a fdAT frame's datastream is never the
            // default image (for layout 2 this is even frame 0).
        }
        // The spec's normalization: the first fcTL's dispose_op PREVIOUS
        // is treated as BACKGROUND.
        const uint8_t effective_dispose = frame_data.empty() && dispose == 2 ? 1 : dispose;
        FrameMeta meta{};
        meta.x = int(x); meta.y = int(y); meta.w = int(w); meta.h = int(h);
        meta.duration_ms = apng_duration(delay_num, delay_den);
        // The internal convention (codec_backend.h: disposal 1/2/3,
        // blend 0=srcOver 1=src); the facade's kdc_frame mapping turns
        // this back into dispose_op/blend_op exactly.
        meta.disposal = int(effective_dispose) + 1;
        meta.blend = 1 - int(blend);
        meta.required_frame = -1;  // APNG frames are independent
        meta.fully_received = true;
        ApngFrame span;
        span.data_begin = span.data_end = data.size();  // the default image's frame: its data is the IDAT, never assembled here
        frames.push_back(meta);
        frame_data.push_back(span);
        expected_seq = seq + 1;
        return Status::Success;
    }
    if (chunk.is("fdAT")) {
        if (length < 4) return Status::InvalidInput;
        if (!saw_idat) return Status::InvalidInput;            // data before the base frame
        const uint32_t seq = be32(payload);
        if (seq != expected_seq) return Status::InvalidInput;  // the sequence gap
        if (frame_data.empty()) return Status::InvalidInput;   // data before any frame
        expected_seq = seq + 1;
        data.insert(data.end(), payload + 4, payload + length);
        frame_data.back().data_end = data.size();
        return Status::Success;
    }
    if (chunk.is("IDAT")) saw_idat = true;
    return Status::Success;
}

Status apng_at_idat(const ApngScan& scan, int interlace_type) {
    if (!scan.active) return Status::Success;
    // An interlaced base image puts every frame under Adam7 in its own
    // rect — outside the managed pixel-format scope (a valid animation,
    // so the unmanaged-feature verdict, not a data error). Whether the
    // base frame's fcTL has arrived is NOT checked: the spec's second
    // layout legitimately puts every fcTL after the IDAT chunks, and the
    // declared-vs-delivered count settles at the complete container.
    if (interlace_type != 0) return Status::Unimplemented;
    return Status::Success;
}

Status apng_settled(const ApngScan& scan) {
    if (!scan.active) return Status::Success;
    // The container is complete (IEND fed): the declared frame count must
    // hold (the "more frames than declared" lie already fired at its
    // fcTL; this catches the lie in the other direction).
    return scan.frames.size() == scan.num_frames ? Status::Success : Status::InvalidInput;
}

/* One frame's datastream as a synthetic single-image PNG through the same
 * libpng progressive policy as the base frame (read_pixels below): the
 * corpus-pinned conversion set converts every pixel format identically,
 * and the truncated-data discipline (rows decide, not IEND) comes free.
 * The destination is the caller's (see png_stream.h): the tight frame
 * buffer (map == nullptr), or the sampled canvas of the whole animation —
 * the fdAT rect mapped onto the canvas's global phase grid, only the
 * rect's kept pixels materializing, one rect row of scratch at a time. */
Status apng_decode_frame(const uint8_t* zdata, size_t size, int frame_width, int frame_height,
                         int depth, int color_type, bool opaque, const std::vector<uint8_t>* plte,
                         const std::vector<uint8_t>* trns, uint8_t* dst, size_t dst_stride,
                         int* decoded_rows, const ApngSampledMap* map) {
    // The frame geometry is the IHDR truth of the synthetic image; the
    // pixel format is the base image's. An interlaced base never reaches
    // here (apng_at_idat refuses it up front); the guard keeps the
    // synthetic IHDR honest regardless.
    const int stride = frame_width * 4;
    *decoded_rows = 0;
    if (frame_width <= 0 || frame_height <= 0 || size == 0) return Status::IncompleteInput;
    const bool sampled = map != nullptr && map->sampled();
    const size_t row_bytes = sampled ? dst_stride : size_t(stride);
    if (sampled) {
        /* The kept grid pixels of the rect prefill opaque alpha exactly
         * like the tight buffer's rows would (the same per-pixel state
         * the full decode carries at this point); the zeros stand — the
         * caller's fill — for everything the rect never touches. The
         * decode below overwrites the prefilled pixels row by row. */
        if (opaque)
            for (int r = 0; r < frame_height; ++r) {
                const int dy = phase_inverse(map->rect_y + r, map->sample_size, map->canvas_height);
                if (dy < 0) continue;  // the row lands off the canvas grid
                uint8_t* dstrow = dst + size_t(dy) * dst_stride;
                for (int x = 0; x < frame_width; ++x) {
                    const int dx = phase_inverse(map->rect_x + x, map->sample_size, map->canvas_width);
                    if (dx >= 0) dstrow[size_t(dx) * 4 + 3] = 255;
                }
            }
    } else {
        std::memset(dst, 0, row_bytes * size_t(frame_height));
        if (opaque)
            for (int y = 0; y < frame_height; ++y)
                for (int x = 0; x < frame_width; ++x) dst[size_t(y) * row_bytes + size_t(x) * 4 + 3] = 255;
    }
    std::vector<uint8_t> stream;
    stream.reserve(8 + 25 + 12 + size + size / 65536 * 12 + 12);
    stream.insert(stream.end(), "\x89PNG\r\n\x1a\n", "\x89PNG\r\n\x1a\n" + 8);
    const auto append_chunk = [&stream](const char* type, const uint8_t* payload, uint32_t length) {
        const uint32_t crc =
            crc32(crc32(0, reinterpret_cast<const Bytef*>(type), 4),
                  reinterpret_cast<const Bytef*>(payload), length);
        uint8_t header[8] = {uint8_t(length >> 24), uint8_t(length >> 16), uint8_t(length >> 8),
                             uint8_t(length), uint8_t(type[0]), uint8_t(type[1]),
                             uint8_t(type[2]), uint8_t(type[3])};
        stream.insert(stream.end(), header, header + 8);
        stream.insert(stream.end(), payload, payload + length);
        stream.insert(stream.end(), {uint8_t(crc >> 24), uint8_t(crc >> 16),
                                     uint8_t(crc >> 8), uint8_t(crc)});
    };
    uint8_t ihdr[13] = {uint8_t(frame_width >> 24), uint8_t(frame_width >> 16),
                        uint8_t(frame_width >> 8), uint8_t(frame_width),
                        uint8_t(frame_height >> 24), uint8_t(frame_height >> 16),
                        uint8_t(frame_height >> 8), uint8_t(frame_height),
                        uint8_t(depth), uint8_t(color_type), 0, 0, 0};
    append_chunk("IHDR", ihdr, 13);
    // The frame inherits the base image's PLTE and tRNS ("each frame
    // inherits every property ... before the first IDAT" — the APNG
    // spec): the chunks go in verbatim, before the IDAT, palette first.
    if (plte != nullptr && !plte->empty())
        append_chunk("PLTE", plte->data(), static_cast<uint32_t>(plte->size()));
    if (trns != nullptr && !trns->empty())
        append_chunk("tRNS", trns->data(), static_cast<uint32_t>(trns->size()));
    // IDAT chunks of at most 1<<30 payload bytes (the PNG length field is
    // 32-bit); libpng concatenates them.
    for (size_t off = 0; off < size || off == 0; off += uint32_t(1) << 30) {
        const uint32_t span = uint32_t(size - off > (size_t(1) << 30) ? (size_t(1) << 30) : size - off);
        append_chunk("IDAT", zdata + off, span);
        if (off + span >= size) break;
    }
    // Deliberately NO IEND: the rows decide, not the end marker (the base
    // frame's read_pixels rule). A synthetic IEND would make libpng raise
    // "not enough image data" — a data error — wherever the datastream is
    // truncated, and a truncation must settle IncompleteInput over the
    // rows it produced. The progressive reader simply suspends at the end
    // of the buffer.
    struct FrameState {
        uint8_t* pixels;
        size_t stride;
        int rows_complete;  // final-pass SOURCE rows combined so far (the verdict)
        int kept_rows;      // OUTPUT rows materialized (the report — sampled only)
        int canvas_width, frame_width;  // the sampled mapping's spans
        int height, final_pass;
        const ApngSampledMap* map;
        std::vector<uint8_t> scratch;  // one rect row (the sampled combine target)
        Status status;
        bool oom;
    } state{dst, sampled ? dst_stride : size_t(stride), 0, 0,
            sampled ? map->canvas_width : frame_width, frame_width,
            frame_height, 0, map, {}, Status::ErrorInInput, false};
    if (sampled) state.scratch.assign(size_t(frame_width) * 4, 0);
    png_structp png = png_create_read_struct_2(PNG_LIBPNG_VER_STRING, &state.status,
                                               png_policy::error_fn, png_policy::warning_fn,
                                               &state.oom, png_policy::png_malloc_latch,
                                               png_policy::png_free_latch);
    if (!png) return Status::OutOfMemory;
    png_infop info = png_create_info_struct(png);
    if (!info) {
        png_destroy_read_struct(&png, nullptr, nullptr);
        return Status::OutOfMemory;
    }
    const auto info_fn = [](png_structp p, png_infop i) {
        auto* s = static_cast<FrameState*>(png_get_progressive_ptr(p));
        s->height = int(png_get_image_height(p, i));
        s->final_pass = png_get_interlace_type(p, i) == PNG_INTERLACE_ADAM7 ? 6 : 0;
        png_policy::transforms(p, i);
        png_read_update_info(p, i);
    };
    const auto row_fn = [](png_structp p, png_bytep row, png_uint_32 y, int pass) {
        auto* s = static_cast<FrameState*>(png_get_progressive_ptr(p));
        if (s->map == nullptr) {
            // The tight shape: the row combines at its place, all of it.
            png_progressive_combine_row(p, s->pixels + size_t(y) * s->stride, row);
        } else {
            // The sampled shape: the rect row materializes ONLY at the
            // canvas grid — the kept columns of the kept rows (the
            // design §4.5); every other byte of the canvas stays the
            // caller's fill. The synthetic image is non-interlaced (an
            // interlaced base is refused at apng_at_idat), so rows arrive
            // once, in order. phase_inverse is O(1) per row/column —
            // no mapping table is ever allocated.
            const int dy = phase_inverse(s->map->rect_y + int(y), s->map->sample_size,
                                         s->map->canvas_height);
            if (dy >= 0) {
                png_progressive_combine_row(p, s->scratch.data(), row);
                uint8_t* dstrow = s->pixels + size_t(dy) * s->stride;
                const uint8_t* src = s->scratch.data();
                for (int x = 0; x < s->frame_width; ++x) {
                    const int dx = phase_inverse(s->map->rect_x + x, s->map->sample_size,
                                                 s->map->canvas_width);
                    if (dx >= 0)
                        std::memcpy(dstrow + size_t(dx) * 4, src + size_t(x) * 4, 4);
                }
                ++s->kept_rows;  // one grid row per completing rect row (the injective mapping)
            }
        }
        if (pass == s->final_pass) ++s->rows_complete;
    };
    const auto end_fn = [](png_structp, png_infop) {};
    Status verdict = Status::Success;
    if (setjmp(png_jmpbuf(png))) {
        // The pixel phase died: the error policy's verdict (a denied
        // allocation reads OutOfMemory, any data error ErrorInInput).
        verdict = state.status;
    } else {
        png_set_crc_action(png, PNG_CRC_ERROR_QUIT, PNG_CRC_WARN_DISCARD);
        png_policy::unknown_policy(png);
        png_set_progressive_read_fn(png, &state, info_fn, row_fn, end_fn);
        png_process_data(png, info, reinterpret_cast<png_bytep>(stream.data()),
                         static_cast<png_size_t>(stream.size()));
        // The rows decide, not IEND (the base frame's read_pixels rule):
        // a truncated datastream settles over the rect rows it produced.
        verdict = state.rows_complete >= state.height ? Status::Success : Status::IncompleteInput;
    }
    *decoded_rows = sampled ? state.kept_rows : state.rows_complete;
    png_destroy_read_struct(&png, &info, nullptr);
    return verdict;
}

namespace {

class PngDecoder final : public Decoder {
    Metadata m_;
    std::vector<uint8_t> input_;
    // The animation facts (an empty scan for a static image): the frame
    // table, the repetition mapping, and every frame's compressed
    // datastream (the fdAT payloads concatenated, sequence numbers
    // stripped — the base image's IDAT stays where it is, frame 0 decodes
    // through the ordinary path below).
    ApngScan anim_;
    int depth_ = 8, color_type_ = PNG_COLOR_TYPE_RGBA;
    int last_rows_ = 0;  // decoded rows of the LAST engine call (frame reads report progress)
public:
    PngDecoder(Metadata m, const uint8_t* data, size_t size, ApngScan anim,
               int depth, int color_type)
        : m_(std::move(m)), input_(data, data + size), anim_(std::move(anim)),
          depth_(depth), color_type_(color_type) {}
    const Metadata& metadata() const override { return m_; }
    /* The DECLARED frame count — a header fact (the acTL precedes IDAT),
     * identical before and after end of stream, which the streaming
     * contract pins field by field. The frame TABLE (frame_info) holds
     * the frames the container actually delivered; a count beyond it can
     * only exist on a truncated container, whose frame reads refuse. */
    int frame_count() const override { return anim_.active ? int(anim_.num_frames) : 1; }
    int repetition_count() const override { return anim_.active ? anim_.repetition() : 0; }
    bool frame_info(int index, FrameMeta* out) const override {
        if (!anim_.active || index < 0 || index >= int(anim_.frames.size()) || !out) return false;
        *out = anim_.frames[index];
        return true;
    }
    int decoded_rows() const override { return last_rows_; }
    Status decode_rgba(uint8_t* dst, size_t size, size_t stride) override {
        last_rows_ = 0;
        const size_t row = size_t(m_.width) * 4;
        if (!dst || stride < row || size < row || size_t(m_.height - 1) > (size - row) / stride)
            return Status::InvalidParameters;
        for (int y = 0; y < m_.height; ++y) {
            std::memset(dst + size_t(y) * stride, 0, row);
            if (m_.opaque) for (int x = 0; x < m_.width; ++x) dst[size_t(y) * stride + size_t(x) * 4 + 3] = 255;
        }
        ReadState s{input_.data(), input_.size(), 0, Status::ErrorInInput, false, dst, stride, false};
        png_structp p = png_create_read_struct_2(PNG_LIBPNG_VER_STRING, &s.status, png_policy::error_fn,
                                                 png_policy::warning_fn, &s.oom, png_policy::png_malloc_latch,
                                                 png_policy::png_free_latch);
        if (!p) return Status::OutOfMemory;
        png_infop i = png_create_info_struct(p);
        if (!i) { png_destroy_read_struct(&p, nullptr, nullptr); return Status::OutOfMemory; }
        const Status status = read_pixels(p, i, &s);
        png_destroy_read_struct(&p, &i, nullptr);
        last_rows_ = status == Status::Success ? m_.height : s.rows_complete;
        return status;
    }
    /* One frame's RAW rect pixels at the rect position of the canvas-size
     * dst — the compositor is the consumer's job (disposal/blend are
     * metadata the facade already serves). Frame 0 is the base image's
     * ordinary decode when the animation declared the default image
     * (an fcTL before IDAT); otherwise every frame — frame 0 included —
     * inflates its own datastream (read_pixels' policy over a synthetic
     * single-image PNG carrying the base image's PLTE/tRNS) and its rows
     * land in the rect. */
    Status decode_frame_rgba(uint8_t* dst, size_t size, size_t stride, int index) override {
        last_rows_ = 0;  // every outcome below reports a fresh row count (never a stale one)
        if (!anim_.active || index < 0 || index >= frame_count())
            return index == 0 ? decode_rgba(dst, size, stride) : Status::InvalidParameters;
        if (index >= int(anim_.frames.size())) return Status::IncompleteInput;  // declared, never delivered (truncated container)
        if (index == 0 && anim_.default_image_is_frame0) return decode_rgba(dst, size, stride);
        const FrameMeta& meta = anim_.frames[index];
        const size_t row = size_t(m_.width) * 4;
        if (!dst || stride < row || size < row || size_t(m_.height - 1) > (size - row) / stride)
            return Status::InvalidParameters;
        const ApngFrame& span = anim_.frame_data[index];
        std::vector<uint8_t> tight(size_t(meta.w) * 4 * size_t(meta.h), 0);
        int decoded = 0;
        const Status status = apng_decode_frame(anim_.data.data() + span.data_begin,
                                                span.data_end - span.data_begin,
                                                meta.w, meta.h, depth_, color_type_, m_.opaque != 0,
                                                &anim_.plte, &anim_.trns,
                                                tight.data(), size_t(meta.w) * 4, &decoded);
        if (status == Status::OutOfMemory) return Status::OutOfMemory;  // transient, retried
        const size_t cell = size_t(meta.w) * 4;
        for (int r = 0; r < meta.h; ++r)
            std::memcpy(dst + size_t(meta.y + r) * stride + size_t(meta.x) * 4,
                        tight.data() + size_t(r) * cell, cell);
        last_rows_ = status == Status::Success ? m_.height : std::min(decoded, m_.height);
        return status;
    }
};
struct WriteState { uint8_t* data; size_t size, capacity; Status status; };
void write_fn(png_structp p, png_bytep data, png_size_t count) {
    auto* s = static_cast<WriteState*>(png_get_io_ptr(p));
    const size_t limit = size_t(std::numeric_limits<int32_t>::max());
    if (count > limit - s->size) { s->status = Status::OutOfMemory; png_error(p, "output too large"); }
    const size_t needed = s->size + count;
    if (needed > s->capacity) {
        const size_t capacity = needed > limit / 2 ? limit : needed * 2;
        auto* next = static_cast<uint8_t*>(std::realloc(s->data, capacity));
        if (!next) { s->status = Status::OutOfMemory; png_error(p, "allocation failed"); }
        s->data = next; s->capacity = capacity;
    }
    std::memcpy(s->data + s->size, data, count); s->size += count;
}
bool write_pixels(png_structp p, png_infop i, WriteState* s, const Metadata* m,
                  const uint8_t* rgba, size_t stride, const EncodeOptions* o,
                  const uint8_t* iccp, size_t iccp_size) {
    if (setjmp(png_jmpbuf(p))) return false;
    png_set_write_fn(p, s, write_fn, nullptr);
    png_set_IHDR(p, i, m->width, m->height, 8, m->opaque ? PNG_COLOR_TYPE_RGB : PNG_COLOR_TYPE_RGBA,
        PNG_INTERLACE_NONE, PNG_COMPRESSION_TYPE_BASE, PNG_FILTER_TYPE_BASE);
    png_color_8 bits{}; bits.red = bits.green = bits.blue = bits.alpha = 8;
    png_set_sBIT(p, i, &bits);
    png_set_filter(p, PNG_FILTER_TYPE_BASE, o->png_filters);
    png_set_compression_level(p, o->zlib_level);
    if (m->color_kind == 1) png_set_sRGB(p, i, PNG_sRGB_INTENT_PERCEPTUAL);
    png_write_info(p, i);
    // Do not let libpng validate, canonicalize or drop opaque profile bytes.
    // At this point IHDR and sBIT have been emitted, matching original ordering.
    if (iccp_size) png_write_chunk(p, reinterpret_cast<png_const_bytep>("iCCP"), iccp, iccp_size);
    if (m->opaque) png_set_filler(p, 0, PNG_FILLER_AFTER);
    for (int y = 0; y < m->height; ++y) png_write_row(p, const_cast<png_bytep>(rgba + size_t(y) * stride));
    png_write_end(p, i);
    return true;
}
} // namespace

OpenResult open_png(const uint8_t* data, size_t size) {
    /* The animation scan (one definition with the session's stream): the
     * chunk walk feeds every complete chunk to ApngScan — the acTL/fcTL/
     * fdAT facts assemble here and the animation's malformed-shape
     * verdicts settle exactly where their evidence is (an acTL lie about
     * the frame count at its fcTL, a base frame missing before IDAT, a
     * complete container carrying fewer frames than declared). A static
     * image never activates the scan: every verdict below is Success for
     * it, byte for byte the pre-animation behavior. */
    ApngScan anim;
    Status anim_verdict = Status::Success;
    bool complete_container = false;
    int interlace = 0;
    {
        ChunkCursor cursor{data, size}; Chunk chunk{};
        while (cursor.next(chunk)) {
            if (chunk.is("IHDR") && chunk.complete && chunk.length == 13 && !anim.canvas_width) {
                anim.canvas_width = int(be32(data + chunk.offset + 8));
                anim.canvas_height = int(be32(data + chunk.offset + 12));
                interlace = data[chunk.offset + 8 + 12];
            }
            if (chunk.is("IDAT") && anim.active && !anim.saw_idat) {
                // The IDAT transition: the animation must have declared its
                // base frame and be inside the managed pixel-format scope.
                anim_verdict = apng_at_idat(anim, interlace);
                if (anim_verdict != Status::Success)
                    return {anim_verdict, nullptr};
            }
            if (chunk.complete) {
                anim_verdict = anim.feed(chunk, data);
                if (anim_verdict != Status::Success) return {anim_verdict, nullptr};
            }
            if (chunk.is("IEND")) { complete_container = true; break; }
        }
    }
    if (anim_verdict != Status::Success) return {anim_verdict, nullptr};
    if (complete_container) {
        anim_verdict = apng_settled(anim);
        if (anim_verdict != Status::Success) return {anim_verdict, nullptr};
    }
    auto icc = raw_icc(data, size);
    ReadState s{data, size, 0, Status::ErrorInInput, false, nullptr, 0, false};
    png_structp p = png_create_read_struct_2(PNG_LIBPNG_VER_STRING, &s.status, png_policy::error_fn,
                                             png_policy::warning_fn, &s.oom, png_policy::png_malloc_latch,
                                             png_policy::png_free_latch);
    if (!p) return {Status::OutOfMemory, nullptr};
    png_infop i = png_create_info_struct(p);
    if (!i) { png_destroy_read_struct(&p, nullptr, nullptr); return {Status::OutOfMemory, nullptr}; }
    if (!read_header(p, i, &s)) {
        png_destroy_read_struct(&p, &i, nullptr);
        return {s.status == Status::OutOfMemory ? Status::OutOfMemory : Status::IncompleteInput, nullptr};
    }
    Metadata m{int(png_get_image_width(p, i)), int(png_get_image_height(p, i)), 0, exif_origin(data, size),
        !(png_get_color_type(p, i) & PNG_COLOR_MASK_ALPHA) && !png_get_valid(p, i, PNG_INFO_tRNS), 0, {}};
    const int depth = int(png_get_bit_depth(p, i));
    const int color_type = int(png_get_color_type(p, i));
    if (!icc.empty()) { m.icc = std::move(icc); m.color_kind = 2; }
    else if (png_get_valid(p, i, PNG_INFO_sRGB)) m.color_kind = 1;
    png_destroy_read_struct(&p, &i, nullptr);
    /* The engine's open-time dimension guards: zero dimensions are a
     * malformed image (InvalidInput); the envelope (w×4×h over INT32_MAX)
     * is the limit the session maps to KDC_LIMIT. The corpus never
     * reaches either from here (its zero/oversized fixtures carry no
     * IDAT: read_header already fails IncompleteInput). */
    if (m.width <= 0 || m.height <= 0) return {Status::InvalidInput, nullptr};
    if (uint64_t(m.width) * 4 * uint64_t(m.height) > uint64_t(std::numeric_limits<int32_t>::max()))
        return {Status::LimitExceeded, nullptr};
    return {Status::Success, std::make_unique<PngDecoder>(std::move(m), data, size, std::move(anim),
                                                          depth, color_type)};
}
EncodeResult encode_png(const Metadata& m, const uint8_t* rgba, size_t stride, const EncodeOptions& o) {
    if ((o.png_filters & ~248) || o.zlib_level < 0 || o.zlib_level > 9 || m.color_kind < 0 || m.color_kind > 2 ||
        m.opaque < 0 || m.opaque > 1 || (m.color_kind == 2 && m.icc.empty()) || m.icc.size() > size_t(std::numeric_limits<int32_t>::max()))
        return {Status::InvalidParameters, {}};
    std::vector<uint8_t> iccp;
    if (m.color_kind == 2) {
        const uLong bound = compressBound(m.icc.size());
        if (bound > size_t(std::numeric_limits<int32_t>::max()) - 6) return {Status::OutOfMemory, {}};
        iccp.resize(bound + 6);
        std::memcpy(iccp.data(), "Skia\0\0", 6);
        // Match libpng's text-compression window selection and CMF optimization.
        int window = 15;
        if (m.icc.size() <= 16384) while (m.icc.size() + 262 <= (1u << (window - 1))) --window;
        z_stream z{};
        if (deflateInit2(&z, Z_DEFAULT_COMPRESSION, Z_DEFLATED, window, 8, Z_DEFAULT_STRATEGY) != Z_OK)
            return {Status::OutOfMemory, {}};
        z.next_in = const_cast<Bytef*>(m.icc.data()); z.avail_in = static_cast<uInt>(m.icc.size());
        z.next_out = iccp.data() + 6; z.avail_out = static_cast<uInt>(bound);
        const int compressed = deflate(&z, Z_FINISH);
        const size_t length = z.total_out;
        deflateEnd(&z);
        // Z_MEM_ERROR (an allocation denial reached the deflate state):
        // OutOfMemory, not InternalError — the mapped failure this matrix
        // sweeps through the vendored zlib's ZALLOC.
        if (compressed != Z_STREAM_END)
            return {compressed == Z_MEM_ERROR ? Status::OutOfMemory : Status::InternalError, {}};
        iccp.resize(length + 6);
        if (m.icc.size() <= 16384) {
            unsigned info = iccp[6] >> 4;
            while (info > 0 && m.icc.size() <= (1u << (info + 7))) --info;
            const unsigned cmf = (info << 4) | 8;
            const unsigned flags = iccp[7] & 0xe0;
            iccp[6] = static_cast<uint8_t>(cmf);
            iccp[7] = static_cast<uint8_t>(flags + 31 - ((cmf << 8) + flags) % 31);
        }
    }
    WriteState s{nullptr, 0, 0, Status::InvalidInput};
    png_structp p = png_create_write_struct(PNG_LIBPNG_VER_STRING, &s.status, png_policy::error_fn, png_policy::warning_fn);
    if (!p) return {Status::OutOfMemory, {}};
    png_infop i = png_create_info_struct(p);
    if (!i) { png_destroy_write_struct(&p, nullptr); return {Status::OutOfMemory, {}}; }
    const bool success = write_pixels(p, i, &s, &m, rgba, stride, &o, iccp.data(), iccp.size());
    png_destroy_write_struct(&p, &i);
    EncodeResult result{success ? Status::Success : s.status, {}};
    try { if (success) result.bytes.assign(s.data, s.data + s.size); }
    catch (...) { std::free(s.data); throw; }
    std::free(s.data);
    return result;
}
} // namespace kodec
