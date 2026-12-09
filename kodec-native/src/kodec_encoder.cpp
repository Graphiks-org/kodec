#include "kodec.h"

#include <cstdio>   // jpeglib.h's stdio target needs FILE first

#include <jpeglib.h>
#include <jerror.h>
#include <webp/encode.h>
#include <webp/mux.h>

#include <png.h>

#include "codec_backend.h"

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

/* The encoder session's dedicated fault-variant sites (K5c, test-only).
 *
 * In the FAULT builds — the C++ fault-matrix binary and the libkodec_fault
 * variant, the only targets that define KODEC_FAULT_SITES — the session's
 * own allocation calls rename onto the shared fault core's per-site
 * allocators (tests/fault_core.h): one named id per armed-leaf site, so
 * the encoder sweep denies each site by name and occurrence instead of by
 * global allocation order (which counted whatever the harness itself
 * allocated inside the window). In the SHIPPING build KODEC_FAULT_SITES
 * is never defined: the macros expand to the plain allocator calls, no
 * fault header is included and no fault symbol exists in libkodec — the
 * shipped bytes and exports are exactly the pre-K5c ones. */
#if defined(KODEC_FAULT_SITES)
#include "fault_core.h"
#define KDC_ENC_SESSION_NEW() fault::site_new<EncoderSession>(fault::kSiteEncSessionNew)
#define KDC_ENC_MALLOC(site, n) fault::site_alloc((site), (n), fault::C_TIER)
#define KDC_ENC_REALLOC(site, p, n) fault::site_realloc((site), (p), (n), fault::C_TIER)
#else
#define KDC_ENC_SESSION_NEW() new EncoderSession
#define KDC_ENC_MALLOC(site, n) std::malloc(n)
#define KDC_ENC_REALLOC(site, p, n) std::realloc((p), (n))
#endif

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
 * (heap-stable). The third-party state the unwind crosses is RELEASED, not
 * abandoned: a denial landing inside the vendored zlib's deflateInit2 would
 * otherwise orphan the half-built deflate_state. The release is EXACT BY
 * CONSTRUCTION — the init's blocks are recorded session-side as they are
 * handed out and the abort frees exactly those, because plain deflateEnd on
 * the half-built state is not safe (this zlib assigns each buffer pointer
 * immediately after allocating it and never clears the rest, so its TRY_FREE
 * walk would free the unassigned fields' garbage — measured: a wild free
 * that SEGVs the sanitizer runtimes). Two release paths: the iCCP stream
 * rolls back through iccp_release in its allocator's failure path, and
 * libpng's IDAT stream (allocating through the session-recorded wrapper
 * zalloc installed by kodec_png_zstream_harden) is released at the landing
 * pad before the destroy through kodec_png_zstream_release, compiled into
 * the codec_png target where pngpriv.h is readable; both NULL the state so
 * the destroy's gated deflateEnd refuses and frees nothing twice.
 * The caller-visible contract for the path is the sticky
 * KDC_OUT_OF_MEMORY. */

constexpr int32_t kMaxDimension = 1000000;    // libpng's default user limit
constexpr size_t kMaxEncoded = size_t(std::numeric_limits<int32_t>::max());

/* The wire layouts (documented in kodec.h at kdc_encoder_new). */
constexpr int32_t kPngOptionCount = 2;
constexpr int32_t kPngCompressionMin = 0, kPngCompressionMax = 9;
constexpr int32_t kPngFilterMin = 0, kPngFilterMax = 6;
constexpr int32_t kJpegOptionCount = 4;
constexpr int32_t kJpegQualityMin = 0, kJpegQualityMax = 100;
constexpr int32_t kJpegMaxDimension = 65500;   // libjpeg's JPEG_MAX_DIMENSION
constexpr int32_t kWebpOptionCount = 2;
constexpr int32_t kWebpQualityMin = 0, kWebpQualityMax = 100;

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

/* The JPEG error tail: allocation failures classify OutOfMemory, the
 * libjpeg dimension guard classifies Limit, anything else is internal to the
 * encode. exit is replaced by the longjmp at the entry-point leaf. */
struct JpegErrorLocal {
    jpeg_error_mgr base;
    jmp_buf jump;
};
constexpr char kJpegIccSignature[] = "ICC_PROFILE"; // 12 bytes with the NUL

/* The encoder session: the per-format config, the delivery state, and the
 * leaf's POD classification (B3: stable across the longjmp — the session is
 * heap-owned, the leaves only touch it through the pointer). */
struct EncoderSession {
    int32_t format = 0;                // kdc_format: PNG=1, JPEG=2, WEBP=3
    int32_t width = 0, height = 0;
    bool has_alpha = false;
    // PNG
    int32_t compression = 6;
    int32_t filter = 6;
    bool srgb = false;
    // JPEG
    int32_t quality = 90;
    int32_t subsampling = 2;           // the kdc_chroma wire value (2 = S420, §6.5's default)
    int32_t progressive = 0;
    int32_t alpha_policy = 0;          // 0 composite-on-black, 1 refuse
    // WebP
    int32_t lossless = 0;
    int32_t webp_quality = 80;
    // The ICC bytes (the intent's payload; Srgb/Untagged keep it empty).
    std::vector<uint8_t> profile;

    // The sticky refusal (the first write/finish answers it and repeats).
    Status refused = Status::Success;

    // The pull buffer: realloc-grown by the encode callbacks, read through a
    // cursor; append-only.
    uint8_t* out = nullptr;
    size_t out_size = 0, out_capacity = 0, out_pulled = 0;

    // PNG + the delivery state (shared).
    png_structp png = nullptr;
    png_infop info = nullptr;
    bool header_written = false;
    bool finished = false;
    uint64_t rows_pushed = 0;

    // The iCCP staging (PNG) / the WebP whole-frame RGBA staging (POD,
    // session-owned, freed from the guards and the session).
    uint8_t* staging = nullptr;
    size_t staging_size = 0;
    // The in-flight deflate block registries — the EXACT release of a
    // half-built stream. The vendored zlib assigns each buffer pointer
    // (window/prev/head/pending_buf) immediately after allocating it and
    // never clears the ones a mid-init abort has not reached, so a rollback
    // must free the blocks the init actually RECEIVED — deflateEnd's
    // TRY_FREE walk would free the unassigned fields' garbage (measured: a
    // wild free that SEGVs the sanitizer runtimes; macOS's zone-checked
    // real_free merely ignores it, hiding the bug from the darwin builds).
    // PNG: the wrapped zstream allocators (kodec_png_wrap_alloc, installed
    // by kodec_png_zstream_harden at create); iCCP: iccp_zalloc's own
    // allocator. Both registries reset when their init starts and clear
    // when it ends; deflateEnd through the wrappers unrecords as it frees.
    static constexpr int kDeflateBlockCap = 8;  // the init allocates 5: state, window, prev, head, pending_buf
    void* png_wrap_blocks[kDeflateBlockCap] = {};
    int png_wrap_count = 0;
    void* iccp_blocks[kDeflateBlockCap] = {};
    int iccp_block_count = 0;

    // JPEG (embedded zero-init; created at the first write's leaf — libjpeg's
    // jmem failures raise JERR_OUT_OF_MEMORY through the error manager, which
    // longjmps to the entry leaf).
    jpeg_compress_struct cinfo = {};
    JpegErrorLocal jerr = {};
    bool jpeg_created = false;
    struct JpegDest {
        jpeg_destination_mgr base;
        EncoderSession* session = nullptr;
    } jpeg_dest = {};
    uint8_t* rgb_row = nullptr;        // the composite staging row (width*3)

    // The leaf state (B3: POD, written by the callbacks in the leaf frame).
    bool oom = false;
    bool leaf_armed = false;
    Status leaf_status = Status::InternalError;
};

/* The JPEG destination manager over the session's pull buffer: libjpeg
 * appends compressed bytes as it produces them; growth failures latch OOM
 * and longjmp into the entry leaf (the armed allocator policy). */
void jpeg_dest_init(j_compress_ptr c) {
    auto* d = reinterpret_cast<EncoderSession::JpegDest*>(c->dest);
    EncoderSession* s = d->session;
    const size_t capacity = 4096;
    s->out = static_cast<uint8_t*>(KDC_ENC_MALLOC(fault::kSiteEncJpegDestInit, capacity));
    if (!s->out) {
        s->oom = true;
        s->leaf_status = Status::OutOfMemory;
        longjmp(s->jerr.jump, 1);
    }
    s->out_capacity = capacity;
    s->out_size = 0;
    d->base.next_output_byte = s->out;
    d->base.free_in_buffer = s->out_capacity;
}
boolean jpeg_dest_empty(j_compress_ptr c) {
    auto* d = reinterpret_cast<EncoderSession::JpegDest*>(c->dest);
    EncoderSession* s = d->session;
    const size_t used = s->out_capacity;
    if (used > kMaxEncoded / 2) {
        s->oom = false;
        s->leaf_status = Status::InternalError;
        longjmp(s->jerr.jump, 1);
    }
    const size_t capacity = used * 2;
    auto* next = static_cast<uint8_t*>(KDC_ENC_REALLOC(fault::kSiteEncJpegDestGrow, s->out, capacity));
    if (!next) {
        s->oom = true;
        s->leaf_status = Status::OutOfMemory;
        longjmp(s->jerr.jump, 1);
    }
    s->out = next;
    s->out_capacity = capacity;
    d->base.next_output_byte = s->out + used;
    d->base.free_in_buffer = capacity - used;
    return TRUE;
}
void jpeg_dest_term(j_compress_ptr c) {
    auto* d = reinterpret_cast<EncoderSession::JpegDest*>(c->dest);
    EncoderSession* s = d->session;
    s->out_size = s->out_capacity - d->base.free_in_buffer;
}

void jpeg_session_quiet(j_common_ptr) {}
void jpeg_session_failure(j_common_ptr c) {
    // The classification happens in the leaf from base.msg_code; here we only
    // unwind to it (libjpeg checked its allocation and refuses to continue).
    longjmp(reinterpret_cast<JpegErrorLocal*>(c->err)->jump, 1);
}

/* The JPEG leaf's status classification. */
Status jpeg_leaf_status(const JpegErrorLocal& e) {
    if (e.base.msg_code == JERR_OUT_OF_MEMORY) return Status::OutOfMemory;
    if (e.base.msg_code == JERR_IMAGE_TOO_BIG) return Status::LimitExceeded;
    return Status::InternalError;
}

/* libpng's own allocator (the zstream's is the session-recorded wrapper
 * kodec_png_wrap_alloc, installed by kodec_png_zstream_harden — see the
 * registry note in the session comment): it serves libpng's direct blocks
 * (row_buf, prev_row, the compression buffer list) with the same site and
 * the same policy. While a leaf is ARMED it never returns
 * NULL — a failure latches OOM and png_errors into the armed leaf (R2: the
 * vendored zlib's deflateInit2 zmemzeros its window/prev without a NULL
 * check, so a NULL into that init would signal; the png_error longjmp unwinds only C
 * frames, which hold no destructors). Outside a leaf (create) it returns NULL
 * normally: the create path answers NULL. */
void* encoder_png_malloc_fn(png_structp p, png_alloc_size_t size) {
    auto* s = static_cast<EncoderSession*>(png_get_mem_ptr(p));
    void* ptr = KDC_ENC_MALLOC(fault::kSiteEncPngAlloc, size);
    if (!ptr && s) {
        s->oom = true;
        s->leaf_status = Status::OutOfMemory;
        if (s->leaf_armed) png_error(p, "allocation failed");
    }
    return ptr;
}
void encoder_png_free_fn(png_structp, void* ptr) { std::free(ptr); }

/* The exact release of the iCCP stream's recorded blocks (the session
 * registry note above): frees what the init actually received — the state
 * struct first, then whichever buffers were assigned — and clears the
 * registry. Never reads the state's unassigned fields. */
void iccp_release(EncoderSession* s) {
    while (s->iccp_block_count > 0) std::free(s->iccp_blocks[--s->iccp_block_count]);
}

/* The zlib-side allocator pair for the iCCP deflate (opaque = the session):
 * under the armed leaf the same never-NULL rule holds — a failure latches OOM
 * and png_errors into the leaf. Successes are recorded session-side; the
 * failure path releases exactly those blocks (a denial INSIDE deflateInit2
 * orphans the half-built deflate_state unless rolled back here — the longjmp
 * abandons the leaf-local frame that owns the z_stream) and never lets the
 * unwind cross an unrolled-back partial state. */
void* iccp_zalloc(void* opaque, uInt items, uInt size) {
    auto* s = static_cast<EncoderSession*>(opaque);
    void* ptr = KDC_ENC_MALLOC(fault::kSiteEncIccpZalloc, size_t(items) * size_t(size));
    if (ptr && s && s->iccp_block_count < EncoderSession::kDeflateBlockCap)
        s->iccp_blocks[s->iccp_block_count++] = ptr;
    if (!ptr && s) {
        s->oom = true;
        s->leaf_status = Status::OutOfMemory;
        iccp_release(s);
        png_error(s->png, "allocation failed");
    }
    return ptr;
}
void iccp_zfree(void* opaque, void* ptr) {
    (void)opaque;
    std::free(ptr);
}

/* The PNG leaf's png_error policy (mirrors the decoder's
 * png_policy::error_fn plus the malloc latch): allocation failures classify
 * OutOfMemory, anything else is internal; png_longjmp reaches the entry
 * leaf. */
void encoder_error_fn(png_structp p, png_const_charp) {
    auto* s = static_cast<EncoderSession*>(png_get_error_ptr(p));
    if (s) s->leaf_status = s->oom ? Status::OutOfMemory : Status::InternalError;
    png_longjmp(p, 1);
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
        auto* next = static_cast<uint8_t*>(KDC_ENC_REALLOC(fault::kSiteEncPngOut, s->out, capacity));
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
    s->staging = static_cast<uint8_t*>(KDC_ENC_MALLOC(fault::kSiteEncIccpStaging, size_t(bound) + 7));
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
    s->iccp_block_count = 0; // the registry tracks this init from scratch
    if (deflateInit2_(&z, s->compression, Z_DEFLATED, 15, 8, Z_DEFAULT_STRATEGY,
                            ZLIB_VERSION, static_cast<int>(sizeof(z_stream))) != Z_OK) {
        // The allocation failures already longjmped (the allocator never
        // returns NULL under the leaf, and it releases the recorded blocks
        // first); any other init failure is internal.
        s->leaf_status = Status::InternalError;
        png_error(s->png, "the deflate init failed");
    }
    z.next_in = const_cast<Bytef*>(s->profile.data());
    z.avail_in = static_cast<uInt>(s->profile.size());
    z.next_out = s->staging + 7;
    z.avail_out = static_cast<uInt>(bound);
    const int compressed = deflate(&z, Z_FINISH);
    deflateEnd(&z);
    s->iccp_block_count = 0; // ended normally: deflateEnd freed through iccp_zfree
    if (compressed != Z_STREAM_END) {
        s->leaf_status = Status::InternalError;
        png_error(s->png, "the profile deflate failed");
    }
    s->staging_size = 7 + z.total_out;
}

/* The JPEG write body, run inside the entry leaf (the setjmp in
 * kdc_encoder_write arms jerr.jump). The first call creates the compressor
 * and configures it (quality, the luma sampling factors per the kdc_chroma
 * wire value, progressive, the profile markers after start_compress), then
 * the rows are pushed — with the composite policy flattening the alpha over
 * black per row (a session-owned RGB staging row, POD realloc — kept for the
 * session's lifetime, freed in kdc_encoder_free; never a jump-region
 * object). */
kdc_status jpeg_write_leaf(EncoderSession* s, const uint8_t* rgba, size_t stride, int32_t rows) {
    if (!s->jpeg_created) {
        // B1 (the decoder's own pattern, jpeg_stream.cpp:86/105): the error
        // manager is installed BEFORE create — jpeg_CreateCompress allocates
        // twice and reports through cinfo.err, which must not be NULL.
        std::memset(&s->cinfo, 0, sizeof s->cinfo);
        s->cinfo.err = jpeg_std_error(&s->jerr.base);
        s->jerr.base.error_exit = jpeg_session_failure;
        s->jerr.base.output_message = jpeg_session_quiet;
        // R1‴: the created flag goes up BEFORE create — create can fail at its
        // second allocation, and the abandon path must reach
        // jpeg_destroy_compress (a no-op while mem == NULL) to free the
        // memory-manager block.
        s->jpeg_created = true;
        jpeg_create_compress(&s->cinfo);
        // R1: libjpeg's own allocator is kept — it never returns NULL (its
        // failures raise JERR_OUT_OF_MEMORY through the installed error
        // manager, which longjmps into this leaf), and jpeg_destroy_compress
        // (free_encoder_libs) frees every pool through the REAL
        // self_destruct. No armed override: the pool buffers bypass the
        // method pointers (jmemmgr's static allocators) and an override's
        // self_destruct would strand them.
        s->jpeg_dest.base.init_destination = jpeg_dest_init;
        s->jpeg_dest.base.empty_output_buffer = jpeg_dest_empty;
        s->jpeg_dest.base.term_destination = jpeg_dest_term;
        s->jpeg_dest.session = s;
        s->cinfo.dest = &s->jpeg_dest.base;
    }
    if (!s->header_written) {
        static const int lh[6][2] = {{1, 1}, {2, 1}, {2, 2}, {1, 2}, {4, 1}, {4, 2}};
        s->cinfo.image_width = static_cast<unsigned>(s->width);
        s->cinfo.image_height = static_cast<unsigned>(s->height);
        // B2: the pushed rows are always RGBA-shaped. The composite policy
        // flattens into a packed-RGB staging row (3 components); the
        // non-composite path feeds the RGBA rows through JCS_EXT_RGBX, whose
        // converter reads 4 bytes per pixel and ignores the fourth (the
        // header's "0 encodes RGB and ignores the fourth byte").
        s->cinfo.input_components = (s->has_alpha && s->alpha_policy == 0) ? 3 : 4;
        s->cinfo.in_color_space = (s->has_alpha && s->alpha_policy == 0) ? JCS_EXT_RGB : JCS_EXT_RGBX;
        jpeg_set_defaults(&s->cinfo);
        s->cinfo.comp_info[0].h_samp_factor = lh[s->subsampling][0];
        s->cinfo.comp_info[0].v_samp_factor = lh[s->subsampling][1];
        jpeg_set_quality(&s->cinfo, s->quality, TRUE);
        // Huffman table optimization is NOT offered in v0.1 (the option is not
        // in the documented layout; its two-pass machinery raises
        // JERR_HUFF_MISSING_CODE under allocation exhaustion — unreachable
        // without the optimize pass).
        if (s->progressive) jpeg_simple_progression(&s->cinfo);
        jpeg_start_compress(&s->cinfo, TRUE);
        // The ICC profile as APP2 markers ("ICC_PROFILE\0" chunking), after
        // start_compress — the bytes are written as-is (§6.6 #12). An sRGB or
        // untagged intent writes nothing (the plain JFIF stream).
        if (!s->profile.empty()) {
            constexpr size_t payload = 65533 - 14;
            const size_t count = (s->profile.size() + payload - 1) / payload;
            uint8_t marker[65533];
            std::memcpy(marker, kJpegIccSignature, 12);
            marker[12] = 0;
            marker[13] = static_cast<uint8_t>(count);
            for (size_t i = 0; i < count; ++i) {
                size_t length = s->profile.size() - i * payload;
                if (length > payload) length = payload;
                marker[12] = static_cast<uint8_t>(i + 1);
                std::memcpy(marker + 14, s->profile.data() + i * payload, length);
                jpeg_write_marker(&s->cinfo, JPEG_APP0 + 2, marker,
                                  static_cast<unsigned int>(length + 14));
            }
        }
        if (s->has_alpha && s->alpha_policy == 0 && !s->rgb_row) {
            s->rgb_row = static_cast<uint8_t*>(KDC_ENC_MALLOC(fault::kSiteEncJpegRgbRow, size_t(s->width) * 3));
            if (!s->rgb_row) {
                s->oom = true;
                s->leaf_status = Status::OutOfMemory;
                longjmp(s->jerr.jump, 1);
            }
        }
        s->header_written = true;
    }
    if (s->has_alpha && s->alpha_policy == 0) {
        // The composite policy: RGB flattened over black (c*a/255).
        for (int32_t r = 0; r < rows; ++r) {
            const uint8_t* src = rgba + size_t(r) * stride;
            for (int32_t x = 0; x < s->width; ++x) {
                const int a = src[size_t(x) * 4 + 3];
                s->rgb_row[size_t(x) * 3 + 0] = uint8_t((src[size_t(x) * 4 + 0] * a + 127) / 255);
                s->rgb_row[size_t(x) * 3 + 1] = uint8_t((src[size_t(x) * 4 + 1] * a + 127) / 255);
                s->rgb_row[size_t(x) * 3 + 2] = uint8_t((src[size_t(x) * 4 + 2] * a + 127) / 255);
            }
            uint8_t* row = s->rgb_row;
            jpeg_write_scanlines(&s->cinfo, &row, 1);
        }
    } else {
        for (int32_t r = 0; r < rows; ++r) {
            JSAMPROW row = const_cast<JSAMPROW>(rgba + size_t(r) * stride);
            jpeg_write_scanlines(&s->cinfo, &row, 1);
        }
    }
    return KDC_INFO_READY;
}

/* The WebP row staging: the whole frame accumulates in a session-owned
 * buffer (bounded by WEBP_MAX_DIMENSION at new — the encode is whole-frame
 * at finish; the bytes become pullable there, documented in kodec.h). The
 * staging copies are POD reallocs under the armed policy: a failure returns
 * KDC_OUT_OF_MEMORY (WebP is return-code based — nothing to longjmp). */
kdc_status webp_stage_rows(EncoderSession* s, const uint8_t* rgba, size_t stride, int32_t rows) {
    const size_t row_bytes = size_t(s->width) * 4;
    const size_t need = (s->rows_pushed + uint64_t(rows)) * row_bytes;
    if (need > s->staging_size) {
        size_t capacity = s->staging_size ? s->staging_size : 4096;
        while (capacity < need) capacity *= 2;
        auto* next = static_cast<uint8_t*>(KDC_ENC_REALLOC(fault::kSiteEncWebpStaging, s->staging, capacity));
        if (!next) {
            // M5: sticky per the session convention (the row was not accepted;
            // the session is failed and every later call repeats the OOM).
            s->refused = Status::OutOfMemory;
            return KDC_OUT_OF_MEMORY;
        }
        s->staging = next;
        s->staging_size = capacity;
    }
    for (int32_t r = 0; r < rows; ++r) {
        std::memcpy(s->staging + (s->rows_pushed + uint64_t(r)) * row_bytes,
                    rgba + size_t(r) * stride, row_bytes);
    }
    s->rows_pushed += uint64_t(rows);
    return KDC_INFO_READY;
}

/* The per-format teardown (B6: the libjpeg pools are destroyed on every
 * path — jpeg_destroy_compress frees every pool through libjpeg's own
 * self_destruct; the pull buffer and the composite row stay for the
 * reads/free). */
/* The wrapped IDAT zstream allocators and the release hooks, compiled into
 * the codec_png target (pngpriv.h — the zstream, its mem_ptr and the
 * ZSTREAM_INITIALIZED flag png_write_destroy's deflateEnd is gated on — is
 * includable only inside the libpng build; see kodec_png_zstream_release.c).
 * The wrappers preserve encoder_png_malloc_fn's exact semantics — the same
 * site, the same items*size sizes, the same armed-leaf never-NULL png_error —
 * and add the session-side recording the exact mid-init release needs: the
 * vendored zlib leaves a half-built state's unassigned buffer pointers as
 * garbage, so the release frees the RECORDED blocks and NULLs the state
 * instead of walking the state. */
extern "C" void kodec_png_zstream_harden(png_structp png_ptr);
extern "C" void kodec_png_zstream_release(png_structp png_ptr);

extern "C" void* kodec_png_wrap_alloc(voidpf opaque, uInt items, uInt size) {
    auto* s = static_cast<EncoderSession*>(png_get_mem_ptr(static_cast<png_structp>(opaque)));
    void* ptr = KDC_ENC_MALLOC(fault::kSiteEncPngAlloc, size_t(items) * size_t(size));
    if (ptr && s && s->png_wrap_count < EncoderSession::kDeflateBlockCap)
        s->png_wrap_blocks[s->png_wrap_count++] = ptr;
    if (!ptr && s) {
        s->oom = true;
        s->leaf_status = Status::OutOfMemory;
        if (s->leaf_armed) png_error(static_cast<png_structp>(opaque), "allocation failed");
    }
    return ptr;
}

extern "C" void kodec_png_wrap_free(voidpf opaque, voidpf block) {
    auto* s = static_cast<EncoderSession*>(png_get_mem_ptr(static_cast<png_structp>(opaque)));
    if (s) {
        for (int i = 0; i < s->png_wrap_count; ++i) {
            if (s->png_wrap_blocks[i] == block) {
                s->png_wrap_blocks[i] = s->png_wrap_blocks[--s->png_wrap_count];
                break;
            }
        }
    }
    std::free(block);
}

extern "C" void kodec_png_wrap_release(void* session, z_streamp zstream) {
    auto* s = static_cast<EncoderSession*>(session);
    if (!s) return;
    while (s->png_wrap_count > 0) std::free(s->png_wrap_blocks[--s->png_wrap_count]);
    if (zstream) zstream->state = Z_NULL;
}

void free_encoder_libs(EncoderSession* s) {
    if (s->png) {
        png_structp p = s->png;
        png_infop i = s->info;
        s->png = nullptr;
        s->info = nullptr;
        // Release the zstream BEFORE the destroy: a png_error unwinding from
        // inside deflateInit2 (the armed-leaf allocator's denial path) leaves
        // PNG_FLAG_ZSTREAM_INITIALIZED unset, so png_write_destroy's own
        // deflateEnd is skipped and the half-built state would leak through
        // the destroy. The hook dispatches: no state — nothing; a fully
        // initialized stream — deflateEnd (exact, idempotent); a mid-init
        // state — the recorded blocks' exact release (deflateEnd would free
        // the unassigned fields' garbage).
        kodec_png_zstream_release(p);
        png_destroy_write_struct(&p, i ? &i : nullptr);
    }
    if (s->jpeg_created) {
        jpeg_destroy_compress(&s->cinfo);
        s->jpeg_created = false;
    }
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
        session = KDC_ENC_SESSION_NEW();
        if (format != KDC_FORMAT_PNG && format != KDC_FORMAT_JPEG && format != KDC_FORMAT_WEBP) {
            session->refused = Status::InvalidParameters;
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
        if (has_alpha != 0 && has_alpha != 1) {
            session->refused = Status::InvalidParameters;
            return reinterpret_cast<kdc_encoder*>(session);
        }
        session->format = format;
        session->width = width;
        session->height = height;
        session->has_alpha = has_alpha != 0;
        if (intent == ProfileIntent::Icc) {
            session->profile.assign(profile, profile + profile_size);
        }
        if (format == KDC_FORMAT_PNG) {
            if (width > kMaxDimension || height > kMaxDimension ||
                uint64_t(width) * uint64_t(height) > (uint64_t(1) << 32)) {
                session->refused = Status::LimitExceeded;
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
            session->compression = options[0];
            session->filter = options[1];
            session->srgb = intent == ProfileIntent::Srgb;
        } else if (format == KDC_FORMAT_JPEG) {
            if (width > kJpegMaxDimension || height > kJpegMaxDimension) {
                session->refused = Status::LimitExceeded;
                return reinterpret_cast<kdc_encoder*>(session);
            }
            if (option_count != kJpegOptionCount || !options) {
                session->refused = Status::InvalidOptions;
                return reinterpret_cast<kdc_encoder*>(session);
            }
            if (options[0] < kJpegQualityMin || options[0] > kJpegQualityMax ||
                options[1] < 0 || options[1] > 5 || options[2] < 0 || options[2] > 1 ||
                options[3] < 0 || options[3] > 1) {
                session->refused = Status::InvalidOptions;
                return reinterpret_cast<kdc_encoder*>(session);
            }
            session->quality = options[0];
            session->subsampling = options[1];
            session->progressive = options[2];
            session->alpha_policy = options[3];
            if (session->alpha_policy == 1 && session->has_alpha) {
                session->refused = Status::Unimplemented; // the REFUSE policy: sticky UNSUPPORTED
                return reinterpret_cast<kdc_encoder*>(session);
            }
        } else { // WEBP
            if (width > 16383 || height > 16383) { // WEBP_MAX_DIMENSION
                session->refused = Status::LimitExceeded;
                return reinterpret_cast<kdc_encoder*>(session);
            }
            if (option_count != kWebpOptionCount || !options) {
                session->refused = Status::InvalidOptions;
                return reinterpret_cast<kdc_encoder*>(session);
            }
            if (options[0] < 0 || options[0] > 1 ||
                options[1] < kWebpQualityMin || options[1] > kWebpQualityMax) {
                session->refused = Status::InvalidOptions;
                return reinterpret_cast<kdc_encoder*>(session);
            }
            session->lossless = options[0];
            session->webp_quality = options[1];
        }
        session->png = png_create_write_struct_2(PNG_LIBPNG_VER_STRING, session, encoder_error_fn,
                                                 nullptr, session, encoder_png_malloc_fn, encoder_png_free_fn);
        if (!session->png) {
            delete session;
            return nullptr; // the create allocations failed: NULL (OOM) — never a contract refusal
        }
        // The wrapped zstream allocators (exact mid-init release): installed
        // before any claim can run — the create path itself never claims.
        kodec_png_zstream_harden(session->png);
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
    if (s->format == KDC_FORMAT_JPEG) {
        // The JPEG leaf: the libjpeg errors longjmp through jerr.jump.
        if (setjmp(s->jerr.jump)) {
            s->leaf_armed = false;
            // B5: the session's own latches (the destination manager, the
            // composite row) classify FIRST; libjpeg's msg_code is the
            // fallback for libjpeg-internal failures.
            const Status st = (s->oom || s->leaf_status == Status::OutOfMemory)
                ? Status::OutOfMemory
                : jpeg_leaf_status(s->jerr);
            std::free(s->rgb_row);
            s->rgb_row = nullptr;
            free_encoder_libs(s);
            s->finished = true;
            s->refused = st; // the sticky verdict repeats on the later calls
            return map_encode_refusal(st);
        }
        s->leaf_armed = true;
        s->oom = false;
        s->leaf_status = Status::InternalError;
        const kdc_status status = jpeg_write_leaf(s, rgba, stride, rows);
        s->rows_pushed += uint64_t(rows);
        s->leaf_armed = false;
        return status;
    }
    if (s->format == KDC_FORMAT_WEBP) {
        // The WebP body is return-code based (libwebp never longjmps): the
        // staging copies report KDC_OUT_OF_MEMORY directly (nothing to unwind).
        s->oom = false;
        s->leaf_status = Status::InternalError;
        const kdc_status status = webp_stage_rows(s, rgba, stride, rows);
        return status;
    }
    if (setjmp(png_jmpbuf(s->png))) {
        s->leaf_armed = false;
        std::free(s->staging); // heap-stable: freed from the guard, never a leak
        s->staging = nullptr;
        s->staging_size = 0;
        const Status st = s->leaf_status == Status::OutOfMemory ? Status::OutOfMemory : Status::InternalError;
        free_encoder_libs(s);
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
    if (s->rows_pushed == 0) return KDC_INVALID_ARGUMENT; // no rows were ever pushed
    // B4: the stream is complete only at the declared height — a shortfall is
    // a caller argument error, truthful and without any write.
    if (s->rows_pushed != uint64_t(s->height)) return KDC_INVALID_ARGUMENT;
    if (s->format == KDC_FORMAT_JPEG) {
        // The JPEG leaf for the final flush (term_destination commits the pull
        // buffer here).
        if (setjmp(s->jerr.jump)) {
            s->leaf_armed = false;

            const Status st = s->oom ? Status::OutOfMemory : jpeg_leaf_status(s->jerr);
            std::free(s->rgb_row);
            s->rgb_row = nullptr;
            free_encoder_libs(s);
            s->finished = true;
            s->refused = st;
            return map_encode_refusal(st);
        }
        s->leaf_armed = true;
        s->oom = false;
        s->leaf_status = Status::InternalError;
        jpeg_finish_compress(&s->cinfo);
        s->leaf_armed = false;
        free_encoder_libs(s);
        s->finished = true;
        return KDC_FRAME_DONE;
    }
    if (s->format == KDC_FORMAT_WEBP) {
        // The whole-frame encode: import the staged RGBA, encode through the
        // session's writer (the pull buffer), assemble the ICC chunk when an
        // ICC intent was requested (WebP has no sRGB chunk). Failures are
        // return codes: OOM codes classify OutOfMemory truthfully. B4: the
        // session becomes terminal on EVERY completion path.
        s->oom = false;
        s->leaf_status = Status::InternalError;
        WebPPicture picture{};
        if (!WebPPictureInit(&picture)) {
            s->refused = Status::InternalError;

            return KDC_INTERNAL;
        }
        picture.width = s->width;
        picture.height = s->height;
        picture.use_argb = s->lossless != 0;
        // B3: has_alpha 0 imports without an alpha plane (WebPPictureImportRGBX
        // — no ALPH chunk, the filler byte never becomes alpha); has_alpha 1
        // imports the straight alpha as-is (no premultiplication).
        const bool imported = s->has_alpha
            ? WebPPictureImportRGBA(&picture, s->staging, s->width * 4)
            : WebPPictureImportRGBX(&picture, s->staging, s->width * 4);
        if (!imported) {
            WebPPictureFree(&picture);
            s->refused = Status::OutOfMemory;
            return KDC_OUT_OF_MEMORY;
        }
        struct Writer {
            static int append(const uint8_t* data, size_t size, const WebPPicture* picture) {
                auto* session = static_cast<EncoderSession*>(picture->custom_ptr);
                if (size > kMaxEncoded - session->out_size) return 0;
                const size_t needed = session->out_size + size;
                if (needed > session->out_capacity) {
                    size_t capacity = session->out_capacity ? session->out_capacity : 4096;
                    while (capacity < needed) {
                        if (capacity > kMaxEncoded / 2) { capacity = kMaxEncoded; break; }
                        capacity *= 2;
                    }
                    auto* next = static_cast<uint8_t*>(KDC_ENC_REALLOC(fault::kSiteEncWebpOut, session->out, capacity));
                    if (!next) { session->oom = true; return 0; }
                    session->out = next;
                    session->out_capacity = capacity;
                }
                std::memcpy(session->out + session->out_size, data, size);
                session->out_size += size;
                return 1;
            }
        };
        picture.writer = &Writer::append;
        picture.custom_ptr = s;
        WebPConfig config{};
        if (!WebPConfigPreset(&config, WEBP_PRESET_DEFAULT, float(s->webp_quality))) {
            WebPPictureFree(&picture);
            s->leaf_armed = false;
            s->refused = Status::InternalError;

            return KDC_INTERNAL;
        }
        config.lossless = s->lossless != 0;
        config.method = s->lossless ? 0 : 3;
        if (!WebPEncode(&config, &picture)) {
            const bool oom = s->oom || picture.error_code == VP8_ENC_ERROR_OUT_OF_MEMORY ||
                             picture.error_code == VP8_ENC_ERROR_BITSTREAM_OUT_OF_MEMORY;
            WebPPictureFree(&picture);
            std::free(s->staging);
            s->staging = nullptr;
            s->staging_size = 0;
            s->finished = true;
            s->refused = oom ? Status::OutOfMemory : Status::InternalError;

            return map_encode_refusal(s->refused);
        }
        WebPPictureFree(&picture);
        // The ICC profile as the container's ICCP chunk (bytes as-is); WebP
        // has no sRGB chunk — an sRGB intent encodes like untagged.
        if (!s->profile.empty()) {
            WebPData encoded{s->out, s->out_size};
            WebPData icc{s->profile.data(), s->profile.size()};
            WebPMux* mux = WebPMuxNew();
            if (!mux) {
                s->refused = Status::OutOfMemory;
                s->finished = true;
                return KDC_OUT_OF_MEMORY;
            }
            kdc_status status = KDC_INTERNAL;
            WebPData assembled{};
            const WebPMuxError set_image = WebPMuxSetImage(mux, &encoded, 0);
            const WebPMuxError set_chunk = set_image == WEBP_MUX_OK ? WebPMuxSetChunk(mux, "ICCP", &icc, 0) : WEBP_MUX_OK;
            const WebPMuxError assembled_ok = set_chunk == WEBP_MUX_OK ? WebPMuxAssemble(mux, &assembled) : WEBP_MUX_OK;
            if (set_image == WEBP_MUX_OK && set_chunk == WEBP_MUX_OK && assembled_ok == WEBP_MUX_OK) {
                // B4: terminal on the mux success path too — the pull buffer
                // takes ownership of libwebp's allocation (no copy).
                std::free(s->out);
                s->out = const_cast<uint8_t*>(assembled.bytes);
                s->out_size = assembled.size;
                s->out_capacity = assembled.size;
                s->out_pulled = 0;
                assembled.bytes = nullptr; // owned by the session now
                assembled.size = 0;
                status = KDC_FRAME_DONE;
            } else if (set_image == WEBP_MUX_MEMORY_ERROR || set_chunk == WEBP_MUX_MEMORY_ERROR ||
                       assembled_ok == WEBP_MUX_MEMORY_ERROR) {
                status = KDC_OUT_OF_MEMORY;
                s->refused = Status::OutOfMemory;
            } else {
                // The mux assembles the validated encode; its failures under
                // this session are exhaustion-shaped (v0.1: mapped to OOM —
                // the sweep's webp-icc shapes prove it).
                status = KDC_OUT_OF_MEMORY;
                s->refused = Status::OutOfMemory;
            }
            WebPDataClear(&assembled);
            WebPMuxDelete(mux);
            std::free(s->staging);
            s->staging = nullptr;
            s->staging_size = 0;
            s->finished = true; // B4: terminal on every completion path
            return status;
        }
        std::free(s->staging);
        s->staging = nullptr;
        s->staging_size = 0;
        s->finished = true; // the stream is complete and drained below
        return KDC_FRAME_DONE;
    }
    if (setjmp(png_jmpbuf(s->png))) {
        s->leaf_armed = false;
        std::free(s->staging);
        s->staging = nullptr;
        s->staging_size = 0;
        const Status st = s->leaf_status == Status::OutOfMemory ? Status::OutOfMemory : Status::InternalError;
        free_encoder_libs(s);
        s->finished = true;
        s->refused = st;
        return map_encode_refusal(st);
    }
    s->leaf_armed = true;
    s->oom = false;
    s->leaf_status = Status::InternalError;
    png_write_end(s->png, s->info);
    s->leaf_armed = false;
    free_encoder_libs(s);
    s->finished = true;
    return KDC_FRAME_DONE;
}

void kdc_encoder_free(kdc_encoder* encoder) {
    if (!encoder) return;
    auto* s = reinterpret_cast<EncoderSession*>(encoder);
    free_encoder_libs(s);
    std::free(s->rgb_row); // R1′: the composite staging row (the success path keeps it)
    std::free(s->staging);
    std::free(s->out);
    delete s;
}

} // extern "C"
