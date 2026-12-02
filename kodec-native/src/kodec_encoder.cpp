#include "kodec.h"
#include "codec_backend.h"

#include <png.h>
#include <zlib.h>

#include <csetjmp>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <new>
#include <vector>

namespace {
using kodec::Status;

/* The streaming PNG encoder session, mirroring the decoder session's
 * discipline: statuses mapped at the C boundary, no exception crosses the
 * libpng frames (libpng is C — allocation failures latch a status and
 * png_error into the jmp point, exactly like the decoder backend's write_fn),
 * the caller's rows are read with the same bounds rule as the native read
 * (the last delivered row only needs width*4 bytes), and the encoded output
 * queues in one growing buffer the caller pulls from.
 *
 * Argument refusals follow the decoder session's sticky-verdict convention:
 * kdc_encoder_new returns a session for every request it could represent and
 * latches the refusal (the first write/finish answers it, and repeats) —
 * kdc_encoder_new returns NULL only when the session itself could not be
 * allocated. This keeps the approved sketch's signature while the statuses
 * stay truthful.
 *
 * Profile handling (spec §6.6 #12): the iCCP chunk is written under kodec's
 * own profile name and the profile bytes are embedded as-is — libpng's
 * validation/canonicalization is not applied to opaque profile payloads (the
 * same policy as the decoder's iCCP inflation, which reads the bytes
 * independently of libpng's ICC semantics). The sRGB intent is the format's
 * native sRGB chunk. Untagged writes neither. */

constexpr int32_t kMaxDimension = 1000000;    // libpng's default user limit
constexpr size_t kMaxEncoded = size_t(std::numeric_limits<int32_t>::max());

/* The wire layouts (documented in kodec.h at kdc_encoder_new). */
constexpr int32_t kPngOptionCount = 2;
constexpr int32_t kPngCompressionMin = 0, kPngCompressionMax = 9;
constexpr int32_t kPngFilterMin = 0, kPngFilterMax = 6;

/* The PNG row-filter wire value -> the libpng filter flags. 6 (the library's
 * default heuristic) is encoded as "do not call png_set_filter". */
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
    int32_t width = 0, height = 0;
    bool has_alpha = false;
    int32_t compression = 6;
    int32_t filter = 6;
    ProfileIntent intent = ProfileIntent::Untagged;
    std::vector<uint8_t> profile;      // the ICC bytes, copied from the caller

    // The sticky refusal of a request that produced no usable encoder (the
    // first write/finish answers it and repeats, like a failed decoder open).
    Status refused = Status::Success;

    // The pull buffer: one growing allocation the caller reads through a
    // cursor. Grown with realloc inside write_fn — no C++ exception may cross
    // the libpng C frames, allocation failures latch OOM and longjmp instead.
    uint8_t* out = nullptr;
    size_t out_size = 0, out_capacity = 0, out_pulled = 0;

    png_structp png = nullptr;
    png_infop info = nullptr;
    bool info_written = false;         // IHDR + sBIT + the profile chunks are out
    bool finished = false;
    jmp_buf jmp;
};

/* The libpng write callback: append to the pull buffer. Allocation failures
 * latch OOM and png_error into the caller's jmp point (no throw through C). */
void encoder_write_fn(png_structp p, png_bytep data, png_size_t count) {
    auto* s = static_cast<EncoderSession*>(png_get_io_ptr(p));
    if (count > kMaxEncoded - s->out_size) {
        s->refused = Status::InternalError;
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
            s->refused = Status::OutOfMemory;
            png_error(p, "allocation failed");
        }
        s->out = next;
        s->out_capacity = capacity;
    }
    std::memcpy(s->out + s->out_size, data, count);
    s->out_size += count;
}

/* The deflate for the raw iCCP chunk: a zlib stream after the profile name and
 * the compression-method byte, with libpng's own text-compression window
 * selection. */
Status deflate_profile(const std::vector<uint8_t>& profile, std::vector<uint8_t>* out) {
    const uLong bound = compressBound(profile.size());
    if (bound > size_t(std::numeric_limits<int32_t>::max()) - 6) return Status::OutOfMemory;
    const uint8_t name[] = "kodec"; // the iCCP profile name: kodec-owned (§6.6 #12)
    out->assign(name, name + 5);
    out->push_back(0); // the profile name NUL
    out->push_back(0); // the compression method byte
    out->resize(7 + bound);
    z_stream z{};
    if (deflateInit2(&z, Z_DEFAULT_COMPRESSION, Z_DEFLATED, 15, 8, Z_DEFAULT_STRATEGY) != Z_OK)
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

/* The first write() completes the header: IHDR, sBIT, the profile chunks
 * (sRGB via libpng, iCCP as kodec's own raw chunk right after png_write_info —
 * the established policy of not letting libpng validate, canonicalize or drop
 * opaque profile bytes; IHDR and sBIT are already out, matching the canonical
 * chunk order). Returns false on a latched failure. */
bool write_header(EncoderSession* s) {
    if (setjmp(s->jmp)) return false;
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
    if (s->intent == ProfileIntent::Srgb) {
        png_set_sRGB(s->png, s->info, PNG_sRGB_INTENT_PERCEPTUAL);
    }
    png_write_info(s->png, s->info);
    if (s->intent == ProfileIntent::Icc) {
        std::vector<uint8_t> iccp;
        if (deflate_profile(s->profile, &iccp) != Status::Success) {
            s->refused = Status::InternalError;
            png_error(s->png, "the profile could not be embedded");
        }
        png_write_chunk(s->png, reinterpret_cast<png_const_bytep>("iCCP"),
                        reinterpret_cast<png_const_bytep>(iccp.data()), png_size_t(iccp.size()));
    }
    if (!s->has_alpha) {
        // RGB output from RGBA rows: the pushed rows carry the fourth byte and
        // libpng's filler transform drops it (the same mechanism as the
        // decoder backend's write path).
        png_set_filler(s->png, 0, PNG_FILLER_AFTER);
    }
    s->info_written = true;
    return true;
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
kdc_status map_encode_refusal(kodec::Status status) {
    switch (status) {
        case kodec::Status::InvalidOptions: return KDC_INVALID_OPTIONS;
        case kodec::Status::InvalidParameters: return KDC_INVALID_ARGUMENT;
        case kodec::Status::Unimplemented: return KDC_UNSUPPORTED;
        case kodec::Status::LimitExceeded: return KDC_LIMIT;
        case kodec::Status::OutOfMemory: return KDC_OUT_OF_MEMORY;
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
    int flags = 0;
    if (!png_filter_flags(options[1], &flags)) {
        session->refused = Status::InvalidParameters;
        return reinterpret_cast<kdc_encoder*>(session);
    }
    session->width = width;
    session->height = height;
    session->has_alpha = has_alpha != 0;
    session->compression = options[0];
    session->filter = options[1];
    session->intent = profile_intent(profile, profile_size);
    if (session->intent == ProfileIntent::Icc) {
        try {
            session->profile.assign(profile, profile + profile_size);
        } catch (...) {
            delete session;
            return nullptr; // the profile copy could not exist: NULL (OOM)
        }
    }
    session->png = png_create_write_struct(PNG_LIBPNG_VER_STRING, nullptr, nullptr, nullptr);
    if (!session->png) {
        delete session;
        return nullptr;
    }
    session->info = png_create_info_struct(session->png);
    if (!session->info) {
        png_destroy_write_struct(&session->png, nullptr);
        delete session;
        return nullptr;
    }
    if (setjmp(session->jmp)) {
        png_destroy_write_struct(&session->png, session->info ? &session->info : nullptr);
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
    if (size < (size_t(rows - 1) * stride) + size_t(s->width) * 4) return KDC_INVALID_ARGUMENT;
    if (setjmp(s->jmp)) {
        // write_fn latched the failure (allocation, the output budget).
        free_png(s);
        s->finished = true;
        return s->refused == Status::OutOfMemory ? KDC_OUT_OF_MEMORY : KDC_INTERNAL;
    }
    if (!s->info_written) {
        if (!write_header(s)) {
            free_png(s);
            s->finished = true;
            return s->refused == Status::OutOfMemory ? KDC_OUT_OF_MEMORY : KDC_INTERNAL;
        }
    }
    for (int32_t row = 0; row < rows; ++row) {
        png_write_row(s->png, const_cast<png_bytep>(rgba + size_t(row) * stride));
    }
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
    if (!s->info_written) return KDC_INVALID_ARGUMENT; // no rows were ever pushed
    if (setjmp(s->jmp)) {
        free_png(s);
        s->finished = true;
        s->refused = s->refused == Status::OutOfMemory ? Status::OutOfMemory : Status::InternalError;
        return map_encode_refusal(s->refused);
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
