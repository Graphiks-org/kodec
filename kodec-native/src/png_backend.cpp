#include "codec_backend.h"
#include "png_stream.h"
#include "png.h"
#include "zlib.h"
#include <cstdlib>
#include <cstring>
#include <limits>

namespace kodec {
namespace {
/* The chunk-scan primitives (be32, Chunk, ChunkCursor) and the two byte
 * scanners the streaming adapter reuses (raw_icc, exif_origin) live in
 * png_stream.{h,cpp}: one bounds rule, one definition, two users — this
 * engine file and the session's PNG stream. */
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
/* A libpng allocation denial reports through two channels, and neither
 * alone classifies: direct png_malloc failures png_error with a message
 * containing "memory", but the zlib window allocation goes through
 * png_malloc_warn — warning + NULL, no error — so the ensuing inflate
 * failure reads as the generic "Decompression error in IDAT". The read
 * structs therefore get this malloc_fn: a denied allocation latches the
 * oom flag, and error_fn maps ANY ensuing png_error to OutOfMemory. The
 * strstr stays as the second channel (and for the write struct, which
 * keeps libpng's default allocator and its "Out of memory" message). */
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
    // Original Skia's composite chunk reader accepts unknown critical chunks,
    // but libpng still checks their critical CRC. Do not suppress fatal errors.
    png_set_keep_unknown_chunks(p, PNG_HANDLE_CHUNK_ALWAYS, nullptr, 0);
    png_set_read_user_chunk_fn(p, nullptr, ignore_unknown);
}
bool read_header(png_structp p, png_infop i, ReadState* s) {
    if (setjmp(png_jmpbuf(p))) return false;
    png_set_crc_action(p, PNG_CRC_ERROR_QUIT, PNG_CRC_WARN_DISCARD);
    unknown_policy(p);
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
void info_fn(png_structp p, png_infop i) {
    auto* s = static_cast<ReadState*>(png_get_progressive_ptr(p));
    s->height = int(png_get_image_height(p, i));
    s->final_pass = png_get_interlace_type(p, i) == PNG_INTERLACE_ADAM7 ? 6 : 0;
    transforms(p, i);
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
    unknown_policy(p);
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
namespace {

class PngDecoder final : public Decoder {
    Metadata m_;
    std::vector<uint8_t> input_;
public:
    PngDecoder(Metadata m, const uint8_t* data, size_t size) : m_(std::move(m)), input_(data, data + size) {}
    const Metadata& metadata() const override { return m_; }
    Status decode_rgba(uint8_t* dst, size_t size, size_t stride) override {
        const size_t row = size_t(m_.width) * 4;
        if (!dst || stride < row || size < row || size_t(m_.height - 1) > (size - row) / stride)
            return Status::InvalidParameters;
        for (int y = 0; y < m_.height; ++y) {
            std::memset(dst + size_t(y) * stride, 0, row);
            if (m_.opaque) for (int x = 0; x < m_.width; ++x) dst[size_t(y) * stride + size_t(x) * 4 + 3] = 255;
        }
        ReadState s{input_.data(), input_.size(), 0, Status::ErrorInInput, false, dst, stride, false};
        png_structp p = png_create_read_struct_2(PNG_LIBPNG_VER_STRING, &s.status, error_fn,
                                                 warning_fn, &s.oom, png_malloc_latch, png_free_latch);
        if (!p) return Status::OutOfMemory;
        png_infop i = png_create_info_struct(p);
        if (!i) { png_destroy_read_struct(&p, nullptr, nullptr); return Status::OutOfMemory; }
        const Status status = read_pixels(p, i, &s);
        png_destroy_read_struct(&p, &i, nullptr);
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
    // Bounds-safe animation scan, including a partial acTL payload.
    ChunkCursor cursor{data, size}; Chunk chunk{};
    while (cursor.next(chunk)) {
        if (chunk.after_ihdr && chunk.before_idat && chunk.is("acTL")) return {Status::Unimplemented, nullptr};
    }
    auto icc = raw_icc(data, size);
    ReadState s{data, size, 0, Status::ErrorInInput, false, nullptr, 0, false};
    png_structp p = png_create_read_struct_2(PNG_LIBPNG_VER_STRING, &s.status, error_fn,
                                             warning_fn, &s.oom, png_malloc_latch, png_free_latch);
    if (!p) return {Status::OutOfMemory, nullptr};
    png_infop i = png_create_info_struct(p);
    if (!i) { png_destroy_read_struct(&p, nullptr, nullptr); return {Status::OutOfMemory, nullptr}; }
    if (!read_header(p, i, &s)) {
        png_destroy_read_struct(&p, &i, nullptr);
        return {s.status == Status::OutOfMemory ? Status::OutOfMemory : Status::IncompleteInput, nullptr};
    }
    Metadata m{int(png_get_image_width(p, i)), int(png_get_image_height(p, i)), 0, exif_origin(data, size),
        !(png_get_color_type(p, i) & PNG_COLOR_MASK_ALPHA) && !png_get_valid(p, i, PNG_INFO_tRNS), 0, {}};
    if (!icc.empty()) { m.icc = std::move(icc); m.color_kind = 2; }
    else if (png_get_valid(p, i, PNG_INFO_sRGB)) m.color_kind = 1;
    png_destroy_read_struct(&p, &i, nullptr);
    if (m.width <= 0 || m.height <= 0 || uint64_t(m.width) * 4 * uint64_t(m.height) > uint64_t(std::numeric_limits<int32_t>::max()))
        return {Status::InvalidInput, nullptr};
    return {Status::Success, std::make_unique<PngDecoder>(std::move(m), data, size)};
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
    png_structp p = png_create_write_struct(PNG_LIBPNG_VER_STRING, &s.status, error_fn, warning_fn);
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
