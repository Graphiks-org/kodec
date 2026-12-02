#include "kodec.h"
#include "codec_backend.h"

#include <png.h>

// The vendored zlib (chromeconf-renamed symbols, statically linked through
// codec_zlib) — the same zlib instance libpng uses, never the system libz.
#include "chromeconf.h"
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
 * plus the malloc latch: an allocation failure anywhere — ours, the write
 * callback's, or libpng's own allocator — is classified OutOfMemory; anything
 * else is internal to the encode. No C++ exception escapes a C boundary: new
 * builds the session inside its own try/catch, the leaves manipulate POD state
 * and the heap-owned buffers only.
 *
 * The allocation policy under memory pressure (the R2 bar: every
 * allocation-failure k ends in NULL or a sticky KDC_OUT_OF_MEMORY, never a
 * signal): while a leaf is ARMED, the session's zlib allocator never returns
 * NULL — a failure latches OOM and png_errors into the armed leaf, whose
 * longjmp unwinds only C frames (zlib and libpng hold no destructors), so the
 * vendored zlib's unchecked window/prev zmemzero can never observe a NULL.
 * Before the first leaf (kdc_encoder_new's create allocations) the allocator
 * returns NULL normally and the create path answers NULL. The ICC profile's
 * deflate runs inside the first write's leaf for the same reason (its zlib
 * allocations go through the same allocator), into a session-owned staging
 * buffer; on the OOM abandon path the staging is freed from the error handler
 * (heap-stable) while libpng/zlib state is intentionally abandoned — a
 * bounded, documented leak (~130 KiB of deflate window/state) that beats a
 * signal. The caller-visible contract for that path is the sticky
 * KDC_OUT_OF_MEMORY. */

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
    // The configuration (POD + the raw ICC bytes, copied at new inside the
    // try/catch; the deflated iCCP payload is built in the first write's leaf
    // through the session allocator).
    int32_t width = 0, height = 0;
    bool has_alpha = false;
    int32_t compression = 6;
    int32_t filter = 6;
    bool srgb = false;
    std::vector<uint8_t> profile;      // the raw ICC bytes (copied at new)

    // The sticky refusal of a request that produced no usable encoder (the
    // first write/finish answers it and repeats, like a failed decoder open).
    Status refused = Status::Success;

    // The pull buffer: realloc-grown by the write callback, read through a
    // cursor; append-only (never compacted — the reads move the cursor).
    uint8_t* out = nullptr;
    size_t out_size = 0, out_capacity = 0, out_pulled = 0;

    // The iCCP staging buffer (the deflated payload, built in the first
    // write's leaf); freed from the leaf and from the abandon handler.
    uint8_t* staging = nullptr;
    size_t staging_size = 0;

    // libpng + the delivery state.
    png_structp png = nullptr;
    png_infop info = nullptr;
    bool header_written = false;
    bool finished = false;
    uint64_t rows_pushed = 0;

    // The leaf state (B3: POD only, stable across the longjmp): the allocator
    // latch and the leaf's classification, written by the callbacks in the
    // leaf frame and read by the guard.
    bool oom = false;
    bool leaf_armed = false;
    Status leaf_status = Status::InternalError;
};

/* png_error policy (mirrors the decoder's png_policy::error_fn plus the malloc
 * latch): an allocation failure classifies OutOfMemory; anything else is
 * internal to the encode. png_longjmp reaches the entry-point leaf. */
void encoder_error_fn(png_structp p, png_const_charp) {
    auto* s = static_cast<EncoderSession*>(png_get_error_ptr(p));
    if (s) s->leaf_status = s->oom ? Status::OutOfMemory : Status::InternalError;
    png_longjmp(p, 1);
}

/* The zlib allocator of the encode: while a leaf is ARMED it never returns
 * NULL — a failure latches OOM and png_errors into the armed leaf (R2: the
 * vendored zlib's deflateInit2 zmemzeros its window/prev without a NULL
 * check, so a NULL here would signal; the png_error longjmp unwinds only C
 * frames, which hold no destructors). Outside a leaf (create) it returns NULL
 * normally: the create path answers NULL. */
void* encoder_png_malloc_fn(png_structp p, png_alloc_size_t size) {
    auto* s = static_cast<EncoderSession*>(png_get_mem_ptr(p));
    void* ptr = std::malloc(size);
    if (!ptr && s) {
        s->oom = true;
        s->leaf_status = Status::OutOfMemory;
        if (s->leaf_armed) png_error(p, "allocation failed");
    }
    return ptr;
}
void encoder_png_free_fn(png_structp, void* ptr) { std::free(ptr); }

/* The zlib-side allocator pair for the iCCP deflate (opaque = the session):
 * under the armed leaf the same never-NULL rule holds — a failure latches OOM
 * and png_errors into the leaf. */
void* iccp_zalloc(void* opaque, uInt items, uInt size) {
    auto* s = static_cast<EncoderSession*>(opaque);
    void* ptr = std::malloc(size_t(items) * size_t(size));
    if (!ptr && s) {
        s->oom = true;
        s->leaf_status = Status::OutOfMemory;
        png_error(s->png, "allocation failed");
    }
    return ptr;
}
void iccp_zfree(void* opaque, void* ptr) {
    (void)opaque;
    std::free(ptr);
}

/* The libpng write callback: append to the pull buffer (same policy). */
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

/* The deflated iCCP payload, built in the first write's leaf: the profile
 * name "kodec" (kodec-owned, §6.6 #12 — never a third-party name), the
 * compression-method byte, then the zlib stream (window selected like
 * libpng's own iCCP writer). All allocations go through the session
 * allocator — failures longjmp into this leaf as KDC_OUT_OF_MEMORY. The
 * staging buffer is session-owned (POD pointers); on the abandon path the
 * guard frees it from the handler. */
void build_iccp_in_leaf(EncoderSession* s) {
    const uLong bound = compressBound(size_t(s->profile.size()));
    if (bound > size_t(std::numeric_limits<int32_t>::max()) - 7) {
        s->oom = false;
        s->leaf_status = Status::InternalError;
        png_error(s->png, "the profile exceeds the embeddable size");
    }
    const uint8_t name[] = "kodec";
    s->staging = static_cast<uint8_t*>(std::malloc(size_t(bound) + 7));
    if (!s->staging) {
        s->oom = true;
        s->leaf_status = Status::OutOfMemory;
        png_error(s->png, "allocation failed");
    }
    std::memcpy(s->staging, name, 5);
    s->staging[5] = 0; // the profile name NUL
    s->staging[6] = 0; // the compression method byte
    z_stream z{};
    z.zalloc = iccp_zalloc;
    z.zfree = iccp_zfree;
    z.opaque = s;
    if (deflateInit2_(&z, s->compression, Z_DEFLATED, 15, 8, Z_DEFAULT_STRATEGY,
                            ZLIB_VERSION, static_cast<int>(sizeof(z_stream))) != Z_OK) {
        // The allocation failures already longjmped (the allocator never
        // returns NULL under the leaf); any other init failure is internal.
        s->leaf_status = Status::InternalError;
        png_error(s->png, "the deflate init failed");
    }
    z.next_in = const_cast<Bytef*>(s->profile.data());
    z.avail_in = static_cast<uInt>(s->profile.size());
    z.next_out = s->staging + 7;
    z.avail_out = static_cast<uInt>(bound);
    const int compressed = deflate(&z, Z_FINISH);
    deflateEnd(&z);
    if (compressed != Z_STREAM_END) {
        s->leaf_status = Status::InternalError;
        png_error(s->png, "the profile deflate failed");
    }
    s->staging_size = 7 + z.total_out;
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
    // R1: the WHOLE body lives inside one exception shield — nothing built
    // here (the session, the profile copy) may let an exception cross the C
    // boundary; a refused-but-representable request returns a latched session,
    // an allocation failure returns NULL.
    EncoderSession* session = nullptr;
    try {
        session = new EncoderSession;
        if (format != KDC_FORMAT_PNG && format != KDC_FORMAT_JPEG && format != KDC_FORMAT_WEBP) {
            session->refused = Status::InvalidParameters;
            return reinterpret_cast<kdc_encoder*>(session);
        }
        if (format != KDC_FORMAT_PNG) {
            session->refused = Status::Unimplemented; // JPEG/WebP: their own tasks
            return reinterpret_cast<kdc_encoder*>(session);
        }
        const ProfileIntent intent = profile_intent(profile, profile_size);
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
        session->srgb = intent == ProfileIntent::Srgb;
        if (intent == ProfileIntent::Icc) {
            session->profile.assign(profile, profile + profile_size);
        }
        session->png = png_create_write_struct_2(PNG_LIBPNG_VER_STRING, session, encoder_error_fn,
                                                 nullptr, session, encoder_png_malloc_fn, encoder_png_free_fn);
        if (!session->png) {
            delete session;
            return nullptr; // the create allocations failed: NULL (OOM) — never a contract refusal
        }
        session->info = png_create_info_struct(session->png);
        if (!session->info) {
            png_destroy_write_struct(&session->png, nullptr);
            delete session;
            return nullptr;
        }
        png_set_write_fn(session->png, session, encoder_write_fn, nullptr);
        return reinterpret_cast<kdc_encoder*>(session);
    } catch (...) {
        delete session;
        return nullptr; // R1: nothing escapes extern "C" (OOM -> NULL)
    }
}

kdc_status kdc_encoder_write(kdc_encoder* encoder, const uint8_t* rgba, size_t size, size_t stride,
                             int32_t rows) {
    auto* s = reinterpret_cast<EncoderSession*>(encoder);
    if (!s || !rgba || rows <= 0) return KDC_INVALID_ARGUMENT;
    if (s->refused != Status::Success) return map_encode_refusal(s->refused);
    if (s->finished) return KDC_INVALID_ARGUMENT;
    if (stride < size_t(s->width) * 4) return KDC_INVALID_ARGUMENT;
    // The overflow-safe size rule of the native read (the last row only needs
    // width*4 bytes; no wrap on 32-bit size_t).
    const uint64_t need = (uint64_t(rows - 1) * stride) + uint64_t(s->width) * 4;
    if (need > uint64_t(std::numeric_limits<size_t>::max()) || size < need) return KDC_INVALID_ARGUMENT;
    // B4: rows beyond the declared height are refused, not silently accepted.
    if (s->rows_pushed + uint64_t(rows) > uint64_t(s->height)) return KDC_INVALID_ARGUMENT;
    // The leaf: one setjmp per entry frame, POD-only locals (B1/B3) —
    // png_jmpbuf REGISTERS the buffer, so every png_error (including the
    // allocator's, anywhere inside libpng/zlib) longjmps here instead of
    // aborting; the truthful classification comes from the callbacks.
    if (setjmp(png_jmpbuf(s->png))) {
        s->leaf_armed = false;
        std::free(s->staging); // heap-stable: freed from the guard, never a leak
        s->staging = nullptr;
        s->staging_size = 0;
        const Status st = s->leaf_status == Status::OutOfMemory ? Status::OutOfMemory : Status::InternalError;
        free_png(s);
        s->finished = true;
        s->refused = st; // the sticky verdict repeats on the later calls
        return map_encode_refusal(st);
    }
    s->leaf_armed = true;
    s->oom = false; // the leaf resets the latch (the decoder resets per feed)
    s->leaf_status = Status::InternalError;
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
        if (!s->profile.empty()) {
            // The ICC chunk, written raw after png_write_info (IHDR and sBIT are
            // already out): kodec's own name, the payload deflated in this leaf
            // through the session allocator.
            build_iccp_in_leaf(s);
            png_write_chunk(s->png, reinterpret_cast<png_const_bytep>("iCCP"),
                            reinterpret_cast<png_const_bytep>(s->staging),
                            png_size_t(s->staging_size));
            std::free(s->staging); // emitted: the staging is done (success path)
            s->staging = nullptr;
            s->staging_size = 0;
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
    s->leaf_armed = false;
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
        s->leaf_armed = false;
        std::free(s->staging);
        s->staging = nullptr;
        s->staging_size = 0;
        const Status st = s->leaf_status == Status::OutOfMemory ? Status::OutOfMemory : Status::InternalError;
        free_png(s);
        s->finished = true;
        s->refused = st;
        return map_encode_refusal(st);
    }
    s->leaf_armed = true;
    s->oom = false;
    s->leaf_status = Status::InternalError;
    png_write_end(s->png, s->info);
    s->leaf_armed = false;
    free_png(s);
    s->finished = true;
    return KDC_FRAME_DONE;
}

void kdc_encoder_free(kdc_encoder* encoder) {
    if (!encoder) return;
    auto* s = reinterpret_cast<EncoderSession*>(encoder);
    free_png(s);
    std::free(s->staging);
    std::free(s->out);
    delete s;
}

} // extern "C"
