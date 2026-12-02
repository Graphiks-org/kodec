#include "kodec.h"
#include "codec_backend.h"

#include <png.h>
#include <zlib.h>

#include <csetjmp>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <new>
#include <vector>

namespace {
using kodec::Status;

/* The streaming PNG encoder session, mirroring the decoder session's
 * discipline. Error confinement follows the libpng contract (libpng's
 * pngerror.c: png_error longjmps through the buffer registered by
 * png_set_longjmp_fn — the png_jmpbuf(png_ptr) macro — and calls PNG_ABORT
 * only when no buffer is registered): every C entry point arms its own
 * png_jmpbuf leaf, set in the entry frame over POD-only locals (the decoder's
 * documented rule: neither a library longjmp nor a callback may cross a C++
 * destructor). The png_error policy mirrors the decoder's png_policy::error_fn
 * plus the malloc latch: an allocation failure (ours, the callback's, or
 * libpng's own) is classified OutOfMemory; any other png_error is internal to
 * the encode. No C++ exception escapes a C boundary: new builds the session
 * (and deflates the profile) inside its own try/catch, the leaves manipulate
 * POD state and the heap-owned buffers only.
 *
 * The caller pushes whole RGBA rows and pulls the encoded bytes from one
 * growing buffer through a cursor (the buffer is append-only and holds the
 * whole stream until the session dies — the pull is a read cursor, not a
 * compaction; T5's bounded-pull note refers to this). */

constexpr int32_t kMaxDimension = 1000000;    // libpng's default user limit
constexpr size_t kMaxEncoded = size_t(std::numeric_limits<int32_t>::max());

/* The wire layouts (documented in kodec.h at kdc_encoder_new). */
constexpr int32_t kPngOptionCount = 2;
constexpr int32_t kPngCompressionMin = 0, kPngCompressionMax = 9;
constexpr int32_t kPngFilterMin = 0, kPngFilterMax = 6;

/* The PNG row-filter wire value -> the libpng filter flags. 6 (the library's
 * default heuristic) is encoded as "do not call png_set_filter"; today it
 * produces the same bytes as 5 (all filters, per-row adaptive selection) for
 * 8-bit RGB(A) — two wire values, one behaviour, kept for wire stability. */
bool png_filter_flags(int32_t wire, int* flags) {
    switch (wire) {
        case 0: *flags = PNG_FILTER_NONE; return true;
        case 1: *flags = PNG_FILTER_SUB; return true;
        case 2: *flags = PNG_FILTER_UP; return true;
        case 3: *flags = PNG_FILTER_AVG; return true;
        case 4: *flags = PNG_FILTER_PAETH; return true;
        case 5: *flags = PNG_ALL_FILTERS; return true;
        case 6: *flags = -1; return true; // the library default: no png_set_filter call
        default: return false;
    }
}

/* The profile intent carried by (profile, profile_size). */
enum class ProfileIntent { Untagged, Srgb, Icc };

ProfileIntent profile_intent(const uint8_t* profile, size_t profile_size) {
    if (!profile) return ProfileIntent::Untagged;
    return profile_size == 0 ? ProfileIntent::Srgb : ProfileIntent::Icc;
}

struct EncoderSession {
    // The configuration (POD + the heap-owned iCCP payload, deflated at new —
    // the leaves only read it through data()/size()).
    int32_t width = 0, height = 0;
    bool has_alpha = false;
    int32_t compression = 6;
    int32_t filter = 6;
    bool srgb = false;
    std::vector<uint8_t> iccp;         // name "kodec" + NUL + method + deflate(profile bytes)

    // The pull buffer: realloc-grown by the write callback, read through a
    // cursor; holds the whole encoded stream until the session dies.
    uint8_t* out = nullptr;
    size_t out_size = 0, out_capacity = 0, out_pulled = 0;

    // libpng + the delivery state.
    png_structp png = nullptr;
    png_infop info = nullptr;
    bool header_written = false;
    bool finished = false;
    uint64_t rows_pushed = 0;

    // The sticky refusal of a request that produced no usable encoder (the
    // first write/finish answers it and repeats, like a failed decoder open).
    Status refused = Status::Success;

    // The leaf's classification, latched by the callbacks (POD: read after the
    // longjmp in the same entry frame).
    bool oom = false;
    Status leaf_status = Status::InternalError;
};

/* png_error policy (mirrors the decoder's png_policy::error_fn plus the malloc
 * latch): an allocation failure anywhere — our callback, or libpng's own
 * allocator through the latch — classifies OutOfMemory; anything else is
 * internal to the encode. png_longjmp reaches the entry-point leaf (B1: the
 * buffer is registered by png_jmpbuf before any erroring call). */
void encoder_error_fn(png_structp p, png_const_charp) {
    auto* s = static_cast<EncoderSession*>(png_get_error_ptr(p));
    if (s) s->leaf_status = s->oom ? Status::OutOfMemory : Status::InternalError;
    png_longjmp(p, 1);
}
void* encoder_malloc_fn(png_structp p, png_alloc_size_t size) {
    auto* s = static_cast<EncoderSession*>(png_get_mem_ptr(p));
    void* ptr = std::malloc(size);
    if (!ptr && s) {
        s->oom = true;
        s->leaf_status = Status::OutOfMemory;
    }
    return ptr;
}
void encoder_free_fn(png_structp, void* ptr) { std::free(ptr); }

/* The libpng write callback: append to the pull buffer. Allocation failures
 * latch OOM and png_error into the entry-point leaf (no exception crosses the
 * libpng C frames). */
void encoder_write_fn(png_structp p, png_bytep data, png_size_t count) {
    auto* s = static_cast<EncoderSession*>(png_get_io_ptr(p));
    if (count > kMaxEncoded - s->out_size) {
        s->oom = false;
        s->leaf_status = Status::InternalError;
        png_error(p, "encoded output too large");
    }
    const size_t needed = s->out_size + count;
    if (needed > s->out_capacity) {
        size_t capacity = s->out_capacity ? s->out_capacity : 4096;
        while (capacity < needed) {
            if (capacity > kMaxEncoded / 2) { capacity = kMaxEncoded; break; }
            capacity *= 2;
        }
        auto* next = static_cast<uint8_t*>(std::realloc(s->out, capacity));
        if (!next) {
            s->oom = true;
            s->leaf_status = Status::OutOfMemory;
            png_error(p, "allocation failed");
        }
        s->out = next;
        s->out_capacity = capacity;
    }
    std::memcpy(s->out + s->out_size, data, count);
    s->out_size += count;
}

/* The deflated iCCP payload: the profile name "kodec" (kodec-owned, §6.6 #12
 * — never a third-party name), the compression-method byte, then the zlib
 * stream with libpng's own text-compression window selection (matching the
 * CMF the library itself emits for iCCP). Built at new, inside try/catch —
 * never inside a jump region. */
Status build_iccp(const std::vector<uint8_t>& profile, std::vector<uint8_t>* out) {
    const uLong bound = compressBound(profile.size());
    if (bound > size_t(std::numeric_limits<int32_t>::max()) - 7) return Status::OutOfMemory;
    const uint8_t name[] = "kodec";
    out->assign(name, name + 5);
    out->push_back(0); // the profile name NUL
    out->push_back(0); // the compression method byte
    out->resize(7 + bound);
    int window = 15;
    if (profile.size() <= 16384) while (profile.size() + 262 <= (1u << (window - 1))) --window;
    z_stream z{};
    if (deflateInit2(&z, Z_DEFAULT_COMPRESSION, Z_DEFLATED, window, 8, Z_DEFAULT_STRATEGY) != Z_OK)
        return Status::OutOfMemory;
    z.next_in = const_cast<Bytef*>(profile.data());
    z.avail_in = static_cast<uInt>(profile.size());
    z.next_out = out->data() + 7;
    z.avail_out = static_cast<uInt>(bound);
    const int compressed = deflate(&z, Z_FINISH);
    deflateEnd(&z);
    if (compressed != Z_STREAM_END) return Status::InternalError;
    out->resize(7 + z.total_out);
    return Status::Success;
}

/* Frees the libpng structures (the pull buffer stays for the reads). */
void free_png(EncoderSession* s) {
    if (!s->png) return;
    png_structp p = s->png;
    png_infop i = s->info;
    s->png = nullptr;
    s->info = nullptr;
    png_destroy_write_struct(&p, i ? &i : nullptr);
}

/* The encoder refusal -> the C status: the options-vector refusal is the
 * surface's KDC_INVALID_OPTIONS (not the generic argument rejection). */
kdc_status map_encode_refusal(Status status) {
    switch (status) {
        case Status::InvalidOptions: return KDC_INVALID_OPTIONS;
        case Status::InvalidParameters: return KDC_INVALID_ARGUMENT;
        case Status::Unimplemented: return KDC_UNSUPPORTED;
        case Status::LimitExceeded: return KDC_LIMIT;
        case Status::OutOfMemory: return KDC_OUT_OF_MEMORY;
        default: return KDC_INTERNAL;
    }
}

} // namespace

extern "C" {

kdc_encoder* kdc_encoder_new(int32_t format, int32_t width, int32_t height, int32_t has_alpha,
                             const uint8_t* profile, size_t profile_size,
                             const int32_t* options, int32_t option_count) {
    EncoderSession* session = nullptr;
    try {
        session = new EncoderSession;
    } catch (...) {
        return nullptr; // the session itself could not exist: NULL (OOM)
    }
    // The sticky refusal path: every rejected request produces a session whose
    // first write/finish answers the mapped status (the decoder convention).
    if (format != KDC_FORMAT_PNG && format != KDC_FORMAT_JPEG && format != KDC_FORMAT_WEBP) {
        session->refused = Status::InvalidParameters;
        return reinterpret_cast<kdc_encoder*>(session);
    }
    if (format != KDC_FORMAT_PNG) {
        session->refused = Status::Unimplemented; // JPEG/WebP: their own tasks
        return reinterpret_cast<kdc_encoder*>(session);
    }
    if (profile_intent(profile, profile_size) == ProfileIntent::Icc && (!profile || profile_size == 0)) {
        session->refused = Status::InvalidParameters;
        return reinterpret_cast<kdc_encoder*>(session);
    }
    if (!profile && profile_size > 0) {
        session->refused = Status::InvalidParameters;
        return reinterpret_cast<kdc_encoder*>(session);
    }
    if (width <= 0 || height <= 0) {
        session->refused = Status::InvalidParameters;
        return reinterpret_cast<kdc_encoder*>(session);
    }
    if (width > kMaxDimension || height > kMaxDimension ||
        uint64_t(width) * uint64_t(height) > (uint64_t(1) << 32)) {
        session->refused = Status::LimitExceeded;
        return reinterpret_cast<kdc_encoder*>(session);
    }
    if (has_alpha != 0 && has_alpha != 1) {
        session->refused = Status::InvalidParameters;
        return reinterpret_cast<kdc_encoder*>(session);
    }
    if (option_count != kPngOptionCount || !options) {
        session->refused = Status::InvalidOptions; // the count must match the layout
        return reinterpret_cast<kdc_encoder*>(session);
    }
    if (options[0] < kPngCompressionMin || options[0] > kPngCompressionMax ||
        options[1] < kPngFilterMin || options[1] > kPngFilterMax) {
        session->refused = Status::InvalidOptions;
        return reinterpret_cast<kdc_encoder*>(session);
    }
    session->width = width;
    session->height = height;
    session->has_alpha = has_alpha != 0;
    session->compression = options[0];
    session->filter = options[1];
    const ProfileIntent intent = profile_intent(profile, profile_size);
    session->srgb = intent == ProfileIntent::Srgb;
    if (intent == ProfileIntent::Icc) {
        // B3: the profile is deflated HERE, inside the try/catch — never inside
        // a jump region; the leaves only read the finished payload.
        const std::vector<uint8_t> source(profile, profile + profile_size);
        if (build_iccp(source, &session->iccp) != Status::Success) {
            delete session;
            return nullptr; // the profile payload could not be prepared (OOM/internal)
        }
    }
    session->png = png_create_write_struct_2(PNG_LIBPNG_VER_STRING, session, encoder_error_fn,
                                             nullptr, session, encoder_malloc_fn, encoder_free_fn);
    if (!session->png) {
        delete session;
        return nullptr; // create-time allocation failure: NULL (OOM) — libpng aborts internally, the decoder shares this reality
    }
    session->info = png_create_info_struct(session->png);
    if (!session->info) {
        png_destroy_write_struct(&session->png, nullptr);
        delete session;
        return nullptr;
    }
    png_set_write_fn(session->png, session, encoder_write_fn, nullptr);
    return reinterpret_cast<kdc_encoder*>(session);
}

kdc_status kdc_encoder_write(kdc_encoder* encoder, const uint8_t* rgba, size_t size, size_t stride,
                             int32_t rows) {
    auto* s = reinterpret_cast<EncoderSession*>(encoder);
    if (!s || !rgba || rows <= 0) return KDC_INVALID_ARGUMENT;
    if (s->refused != Status::Success) return map_encode_refusal(s->refused);
    if (s->finished) return KDC_INVALID_ARGUMENT;
    if (stride < size_t(s->width) * 4) return KDC_INVALID_ARGUMENT;
    // The overflow-safe size rule of the native read (the last row only needs
    // width*4 bytes; M6: no wrap on 32-bit size_t).
    const uint64_t need = (uint64_t(rows - 1) * stride) + uint64_t(s->width) * 4;
    if (need > uint64_t(std::numeric_limits<size_t>::max()) || size < need) return KDC_INVALID_ARGUMENT;
    // B4: rows beyond the declared height are refused, not silently accepted.
    if (s->rows_pushed + uint64_t(rows) > uint64_t(s->height)) return KDC_INVALID_ARGUMENT;
    // The leaf: one setjmp per entry frame, POD-only locals (B1/B3) — png_jmpbuf
    // REGISTERS the buffer, so every png_error longjmps here instead of
    // aborting; the truthful classification comes from the callbacks.
    if (setjmp(png_jmpbuf(s->png))) {
        const Status st = s->leaf_status == Status::OutOfMemory ? Status::OutOfMemory : Status::InternalError;
        free_png(s);
        s->finished = true;
        s->refused = st; // the sticky verdict repeats on the later calls
        return map_encode_refusal(st);
    }
    if (!s->header_written) {
        const int color_type = s->has_alpha ? PNG_COLOR_TYPE_RGBA : PNG_COLOR_TYPE_RGB;
        png_set_IHDR(s->png, s->info, png_uint_32(s->width), png_uint_32(s->height), 8, color_type,
                     PNG_INTERLACE_NONE, PNG_COMPRESSION_TYPE_BASE, PNG_FILTER_TYPE_BASE);
        png_color_8 bits{};
        bits.red = bits.green = bits.blue = bits.alpha = 8;
        png_set_sBIT(s->png, s->info, &bits);
        png_set_compression_level(s->png, s->compression);
        if (s->filter >= 0 && s->filter <= 5) {
            int flags = 0;
            png_filter_flags(s->filter, &flags);
            png_set_filter(s->png, PNG_FILTER_TYPE_BASE, flags);
        } // 6: the library's default heuristic — no png_set_filter call
        if (s->srgb) {
            png_set_sRGB(s->png, s->info, PNG_sRGB_INTENT_PERCEPTUAL);
        }
        png_write_info(s->png, s->info);
        if (!s->iccp.empty()) {
            // The ICC chunk, written raw after png_write_info (IHDR and sBIT are
            // already out): kodec's own name, the payload deflated at new — the
            // established policy of not letting libpng validate, canonicalize or
            // drop opaque profile bytes.
            png_write_chunk(s->png, reinterpret_cast<png_const_bytep>("iCCP"),
                            reinterpret_cast<png_const_bytep>(s->iccp.data()),
                            png_size_t(s->iccp.size()));
        }
        if (!s->has_alpha) {
            // RGB output from RGBA rows: the pushed rows carry the fourth byte
            // and libpng's filler transform drops it (the same mechanism as the
            // decoder backend's write path).
            png_set_filler(s->png, 0, PNG_FILLER_AFTER);
        }
        s->header_written = true;
    }
    for (int32_t row = 0; row < rows; ++row) {
        png_write_row(s->png, const_cast<png_bytep>(rgba + size_t(row) * stride));
    }
    s->rows_pushed += uint64_t(rows);
    return KDC_INFO_READY;
}

kdc_status kdc_encoder_read(kdc_encoder* encoder, uint8_t* dst, size_t capacity, size_t* written) {
    auto* s = reinterpret_cast<EncoderSession*>(encoder);
    if (!s || !dst || !written || capacity == 0) return KDC_INVALID_ARGUMENT;
    if (s->refused != Status::Success) return map_encode_refusal(s->refused);
    const size_t available = s->out_size - s->out_pulled;
    if (available == 0) {
        *written = 0;
        return s->finished ? KDC_FRAME_DONE : KDC_NEED_INPUT;
    }
    const size_t count = available < capacity ? available : capacity;
    std::memcpy(dst, s->out + s->out_pulled, count);
    s->out_pulled += count;
    *written = count;
    return KDC_INFO_READY;
}

kdc_status kdc_encoder_finish(kdc_encoder* encoder) {
    auto* s = reinterpret_cast<EncoderSession*>(encoder);
    if (!s) return KDC_INVALID_ARGUMENT;
    if (s->refused != Status::Success) return map_encode_refusal(s->refused);
    if (s->finished) return KDC_FRAME_DONE; // terminal: repeats, the tail stays pullable
    if (!s->header_written) return KDC_INVALID_ARGUMENT; // no rows were ever pushed
    // B4: the stream is complete only at the declared height — a shortfall is
    // a caller argument error, truthful and without any write.
    if (s->rows_pushed != uint64_t(s->height)) return KDC_INVALID_ARGUMENT;
    if (setjmp(png_jmpbuf(s->png))) {
        const Status st = s->leaf_status == Status::OutOfMemory ? Status::OutOfMemory : Status::InternalError;
        free_png(s);
        s->finished = true;
        s->refused = st;
        return map_encode_refusal(st);
    }
    png_write_end(s->png, s->info);
    free_png(s);
    s->finished = true;
    return KDC_FRAME_DONE;
}

void kdc_encoder_free(kdc_encoder* encoder) {
    if (!encoder) return;
    auto* s = reinterpret_cast<EncoderSession*>(encoder);
    free_png(s);
    std::free(s->out);
    delete s;
}

} // extern "C"
