/* Matrice de fautes sur l'API session kdc_* (task 5 — port sans JNI).
 *
 * Re-establishes the fault-matrix VALUE of the JNI-era
 * backend_contract_test.cpp on the JNI-free session API: for each probe an
 * allocation failure is injected at iteration k — failing EVERY allocation
 * from the k-th onward while armed (exhausted-from-k; an isolated failure
 * would be absorbed by libjpeg's slop retry) — k sweeping over EVERY
 * allocation site of that path: the predecessor's bounded-fault-matrix
 * philosophy, not allocator-wide. Each faulted call must return
 * KDC_OUT_OF_MEMORY (or its documented mapped failure) without crashing,
 * leaking, corrupting session state or writing stale bytes; afterwards the
 * session recovers IN PLACE (the transient-OOM restart contracts of the
 * streaming adapters, the configure re-arm of a read) or a fresh session on
 * the same input decodes byte-identically to the unfaulted run.
 *
 * Two injection tiers:
 *   - operator new/delete (all C++17 variants): always active — every C++
 *     allocation of the session layer and engines (RingBuffer growth, the
 *     PngStream staging canvas, metadata/ICC vectors, Decoder publication,
 *     EncodeResult publication).
 *   - malloc/calloc/realloc/free/posix_memalign/aligned_alloc (macOS,
 *     non-sanitizer builds): reaches the C allocators of libpng, zlib,
 *     libjpeg-turbo and libwebp (png_create_read_struct, inflate windows,
 *     jpeg alloc_small/alloc_large pools, WebP demuxer/decoder internals).
 *     Disabled under ASan: the sanitizer runtime owns malloc there, and an
 *     executable-side override would sit under its interposition (untracked
 *     allocations, quarantine false positives). The sanitizer build thus
 *     sweeps the new-tier sites only; the C-tier sites are covered by the
 *     regular build, leak-verified with `leaks -atExit`.
 *
 * The overrides bind to the library code because the session sources compile
 * into this binary (see CMakeLists.txt): a macOS shared library resolves its
 * symbols two-level, so an executable-side override never sees libkodec
 * .dylib's allocations. The kdc_* entry points under test are the same
 * sources the harness loads.
 */

#include "kodec.h"
#include "codec_backend.h"

#include <atomic>
#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>
#include <string>
#include <vector>

#if defined(__APPLE__)
#include <malloc/malloc.h>
#endif

static int failures = 0;
#define CHECK(cond) do { if (!(cond)) { std::fprintf(stderr, "%s:%d CHECK(%s)\n", __FILE__, __LINE__, #cond); ++failures; } } while (0)

/* The probes measure allocation windows (reset → call → count); inlining a
 * probe into main would let the scheduler interleave main's own allocations
 * (the next path string) into a measured window — allocation order is not
 * observable to the optimizer, except through these overrides. The call
 * boundaries keep the windows honest. */
#define KODEC_FAULT_PROBE __attribute__((noinline))

/* A path must not grow unbounded sweeps; far above any real allocation
 * count of these fixtures. */
static const size_t kSweepCap = 1024;

// ---------------------------------------------------------------------------
// Fault plumbing.
// ---------------------------------------------------------------------------

#if defined(__SANITIZE_ADDRESS__)
#define KODEC_FAULT_ASAN 1
#elif defined(__has_feature)
#if __has_feature(address_sanitizer)
#define KODEC_FAULT_ASAN 1
#endif
#endif

#if defined(KODEC_FAULT_ASAN) || !defined(__APPLE__)
#define KODEC_FAULT_MALLOC_TIER 0
#else
#define KODEC_FAULT_MALLOC_TIER 1
#endif

namespace fault {

std::atomic<size_t> g_count{0};
std::atomic<size_t> g_fault_at{0};  // 0: disarmed
std::atomic<int> g_c_suspended{0};  // C tier pass-through (deflate-swept probes)

/* Fails EVERY allocation from the k-th onward while armed: injection at
 * iteration k means "exhausted from site k", not a one-shot. The one-shot
 * model is unobservable here — libjpeg's alloc_small retries with halved
 * slop and absorbs an isolated failure — and the transient-OOM contracts
 * of the session are written against the exhausted-system model anyway
 * ("a caller stuck in a genuinely exhausted system keeps getting
 * OutOfMemory", the double-fault restart paths of both streams). The
 * disarm restores memory: the recovery call runs unfaulted and must
 * converge byte-identically. */
bool fail_now() {
    const size_t n = g_count.fetch_add(1, std::memory_order_relaxed) + 1;
    const size_t at = g_fault_at.load(std::memory_order_relaxed);
    return at != 0 && n >= at;
}

void reset() {  // count only, never fail
    g_fault_at.store(0, std::memory_order_relaxed);
    g_count.store(0, std::memory_order_relaxed);
}
void arm(size_t k) {  // count and fail from the k-th allocation on
    g_count.store(0, std::memory_order_relaxed);
    g_fault_at.store(k, std::memory_order_relaxed);
}
void disarm() { g_fault_at.store(0, std::memory_order_relaxed); }
void suspend_c_tier(bool on) { g_c_suspended.store(on ? 1 : 0, std::memory_order_relaxed); }
bool c_suspended() { return g_c_suspended.load(std::memory_order_relaxed) != 0; }
size_t count() { return g_count.load(std::memory_order_relaxed); }
bool c_tier_active() { return KODEC_FAULT_MALLOC_TIER != 0; }

/* Underlying allocators. macOS non-sanitizer: the malloc-zone API — no
 * bootstrap problem (no dlsym), and free() dispatches on the pointer's own
 * zone, so a libSystem-allocated pointer crossing the override stays safe.
 * Otherwise: plain libc — under ASan the calls interpose into the runtime's
 * allocator and stay tracked. */
#if KODEC_FAULT_MALLOC_TIER
void* real_malloc(size_t n) { return malloc_zone_malloc(malloc_default_zone(), n ? n : 1); }
void* real_calloc(size_t n, size_t s) {
    if (s && n > SIZE_MAX / s) return nullptr;
    return malloc_zone_calloc(malloc_default_zone(), n ? n : 1, s ? s : 1);
}
void* real_realloc(void* p, size_t n) {
    malloc_zone_t* zone = malloc_zone_from_ptr(p);
    return zone ? malloc_zone_realloc(zone, p, n ? n : 1) : nullptr;
}
void real_free(void* p) {
    malloc_zone_t* zone = malloc_zone_from_ptr(p);
    if (zone) malloc_zone_free(zone, p);
}
void* real_memalign(size_t align, size_t n) {
    return malloc_zone_memalign(malloc_default_zone(), align, n ? n : 1);
}
#else
void* real_malloc(size_t n) { return std::malloc(n); }
void* real_calloc(size_t n, size_t s) { return std::calloc(n, s); }
void* real_realloc(void* p, size_t n) { return std::realloc(p, n); }
void real_free(void* p) { std::free(p); }
void* real_memalign(size_t align, size_t n) {
    void* p = nullptr;
    return posix_memalign(&p, align, n) == 0 ? p : nullptr;
}
#endif

/* Counting entry points shared by the operator-new family and the C tier:
 * one allocation == one counted call, whatever layer asked for it. */
void* alloc(size_t n) { return fail_now() ? nullptr : real_malloc(n); }
void* alloc_zeroed(size_t n, size_t s) { return fail_now() ? nullptr : real_calloc(n, s); }
void* realloc(void* p, size_t n) {
    if (!p) return alloc(n);
    return fail_now() ? nullptr : real_realloc(p, n);
}
void* alloc_aligned(size_t align, size_t n) {
    if (align <= __STDCPP_DEFAULT_NEW_ALIGNMENT__) return alloc(n);  // malloc is 16-aligned
    return fail_now() ? nullptr : real_memalign(align, n);
}
void dealloc(void* p) { real_free(p); }

/* C-tier pass-through while suspended: real allocations, never counted,
 * never failed (see the malloc override below). */
#if KODEC_FAULT_MALLOC_TIER
void* pass_malloc(size_t n) { return real_malloc(n); }
void* pass_calloc(size_t n, size_t s) { return real_calloc(n, s); }
void* pass_realloc(void* p, size_t n) { return p ? real_realloc(p, n) : real_malloc(n); }
#else
void* pass_malloc(size_t) { return nullptr; }
void* pass_calloc(size_t, size_t) { return nullptr; }
void* pass_realloc(void*, size_t) { return nullptr; }
#endif

}  // namespace fault

// --- C++ tier: every operator new/delete of the binary. ---

void* operator new(std::size_t n) {
    if (void* p = fault::alloc(n)) return p;
    throw std::bad_alloc();
}
void* operator new[](std::size_t n) {
    if (void* p = fault::alloc(n)) return p;
    throw std::bad_alloc();
}
void* operator new(std::size_t n, const std::nothrow_t&) noexcept { return fault::alloc(n); }
void* operator new[](std::size_t n, const std::nothrow_t&) noexcept { return fault::alloc(n); }
void operator delete(void* p) noexcept { fault::dealloc(p); }
void operator delete[](void* p) noexcept { fault::dealloc(p); }
void operator delete(void* p, std::size_t) noexcept { fault::dealloc(p); }
void operator delete[](void* p, std::size_t) noexcept { fault::dealloc(p); }
void operator delete(void* p, const std::nothrow_t&) noexcept { fault::dealloc(p); }
void operator delete[](void* p, const std::nothrow_t&) noexcept { fault::dealloc(p); }

void* operator new(std::size_t n, std::align_val_t a) {
    if (void* p = fault::alloc_aligned(static_cast<size_t>(a), n)) return p;
    throw std::bad_alloc();
}
void* operator new[](std::size_t n, std::align_val_t a) {
    if (void* p = fault::alloc_aligned(static_cast<size_t>(a), n)) return p;
    throw std::bad_alloc();
}
void* operator new(std::size_t n, std::align_val_t a, const std::nothrow_t&) noexcept {
    return fault::alloc_aligned(static_cast<size_t>(a), n);
}
void* operator new[](std::size_t n, std::align_val_t a, const std::nothrow_t&) noexcept {
    return fault::alloc_aligned(static_cast<size_t>(a), n);
}
void operator delete(void* p, std::align_val_t) noexcept { fault::dealloc(p); }
void operator delete[](void* p, std::align_val_t) noexcept { fault::dealloc(p); }
void operator delete(void* p, std::size_t, std::align_val_t) noexcept { fault::dealloc(p); }
void operator delete[](void* p, std::size_t, std::align_val_t) noexcept { fault::dealloc(p); }
void operator delete(void* p, std::align_val_t, const std::nothrow_t&) noexcept { fault::dealloc(p); }
void operator delete[](void* p, std::align_val_t, const std::nothrow_t&) noexcept { fault::dealloc(p); }

// --- C tier: the libc allocators of libpng/zlib/libjpeg-turbo/libwebp. ---

#if KODEC_FAULT_MALLOC_TIER
extern "C" {
/* The suspended C tier counts nothing and fails nothing: the PNG-encode
 * probe sweeps its C++ sites alone, because the vendored zlib zeroes its
 * deflate window BEFORE the NULL check (zlib's deflateInit2_, zmemzero
 * against a failed ZALLOC) — an in-deflate denial crashes the dependency
 * instead of returning Z_MEM_ERROR. Surfaced by this matrix; fixing it is
 * a vendored-recipe change, not this test's. */
void* malloc(size_t n) { return fault::c_suspended() ? fault::pass_malloc(n) : fault::alloc(n); }
void* calloc(size_t n, size_t s) { return fault::c_suspended() ? fault::pass_calloc(n, s) : fault::alloc_zeroed(n, s); }
void* realloc(void* p, size_t n) { return fault::c_suspended() ? fault::pass_realloc(p, n) : fault::realloc(p, n); }
void free(void* p) { fault::dealloc(p); }
int posix_memalign(void** out, size_t align, size_t n) {
    if (!out || align < sizeof(void*) || (align & (align - 1))) return EINVAL;
    if (void* p = fault::alloc_aligned(align, n)) { *out = p; return 0; }
    return ENOMEM;
}
void* aligned_alloc(size_t align, size_t n) {
    if (align < sizeof(void*) || (align & (align - 1))) return nullptr;
    return fault::alloc_aligned(align, n);
}
}  // extern "C"
#endif

// ---------------------------------------------------------------------------
// Helpers: references, driven sessions, recovery reads.
// ---------------------------------------------------------------------------

static const char* leaf(const char* path) {
    const char* slash = std::strrchr(path, '/');
    return slash ? slash + 1 : path;
}

static std::vector<uint8_t> read_file(const char* path) {
    std::FILE* f = std::fopen(path, "rb");
    CHECK(f != nullptr);
    std::vector<uint8_t> bytes;
    if (f) {
        uint8_t chunk[4096];
        size_t n;
        while ((n = std::fread(chunk, 1, sizeof chunk, f)) > 0) bytes.insert(bytes.end(), chunk, chunk + n);
        std::fclose(f);
    }
    return bytes;
}

struct Decode {
    kdc_status open = KDC_NEED_INPUT, read = KDC_NEED_INPUT;
    kdc_info info{};
    int32_t rows = 0;
    std::vector<uint8_t> pixels;
};

/* The unfaulted oracle: one fresh session, whole file, full read. */
static Decode decode_file(const std::vector<uint8_t>& file) {
    Decode r;
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    if (!d) return r;
    CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
    kdc_decoder_eof(d);
    r.open = kdc_decoder_info(d, &r.info);
    if (r.open == KDC_INFO_READY) {
        const kdc_output base{0, 0, 0, 0};
        CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
        const size_t stride = static_cast<size_t>(r.info.width) * 4;
        r.pixels.assign(stride * static_cast<size_t>(r.info.height), 0);
        r.read = kdc_decoder_read(d, r.pixels.data(), r.pixels.size(), stride, r.info.height, &r.rows);
    }
    kdc_decoder_free(d);
    return r;
}

/* A session fed the whole file in one push, before or after end of stream. */
static kdc_decoder* driven_session(const std::vector<uint8_t>& file, bool eof) {
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    if (d) {
        CHECK(kdc_decoder_push(d, file.data(), file.size()) == KDC_NEED_INPUT);
        if (eof) kdc_decoder_eof(d);
    }
    return d;
}

/* Configure the whole image and read it — the recovery oracle. Callers
 * compare byte-identically against the unfaulted reference. */
static std::vector<uint8_t> settled_read(kdc_decoder* d, kdc_info* info, kdc_status* read_status, int32_t* rows) {
    CHECK(kdc_decoder_info(d, info) == KDC_INFO_READY);
    const kdc_output base{0, 0, 0, 0};
    CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
    const size_t stride = static_cast<size_t>(info->width) * 4;
    std::vector<uint8_t> pixels(stride * static_cast<size_t>(info->height), 0);
    *rows = 0;
    *read_status = kdc_decoder_read(d, pixels.data(), pixels.size(), stride, info->height, rows);
    return pixels;
}

static std::vector<uint8_t> noise_rgba(int width, int height) {
    std::vector<uint8_t> pixels(static_cast<size_t>(width) * 4 * static_cast<size_t>(height));
    uint32_t rng = 42;
    for (size_t i = 0; i < pixels.size(); ++i) {
        rng = rng * 1664525u + 1013904223u;
        pixels[i] = static_cast<uint8_t>(rng >> 16);
    }
    return pixels;
}

/* A real ICC profile (png.icc.png, 488 bytes) through the session API —
 * the encode probes encode it tagged, exercising the iCCP deflate. */
static std::vector<uint8_t> icc_from_png(const char* test_data) {
    const std::vector<uint8_t> file = read_file((std::string(test_data) + "/images/png.icc.png").c_str());
    kdc_decoder* d = driven_session(file, true);
    kdc_info info{};
    CHECK(kdc_decoder_info(d, &info) == KDC_INFO_READY);
    CHECK(info.profile_kind == KDC_PROFILE_ICC && info.profile_size == 488);
    std::vector<uint8_t> icc(static_cast<size_t>(info.profile_size), 0);
    size_t written = 0;
    CHECK(kdc_decoder_profile(d, icc.data(), icc.size(), &written) == KDC_INFO_READY);
    CHECK(written == icc.size());
    kdc_decoder_free(d);
    return icc;
}

// ---------------------------------------------------------------------------
// Probe family 1 — session allocation failures.
// ---------------------------------------------------------------------------

/* kdc_decoder_new under an allocator denial: nullptr, no crash, and
 * free(nullptr) stays a no-op (the double-close guard). */
KODEC_FAULT_PROBE static void session_creation_survives_allocator_denial() {
    for (size_t k = 1; k <= 2; ++k) {
        fault::arm(k);
        kdc_decoder* d = kdc_decoder_new();
        fault::disarm();
        if (k == 1) CHECK(d == nullptr);  // the decoder object itself
        else CHECK(d != nullptr);         // beyond the path: no failure, clean object
        kdc_decoder_free(d);              // null-safe by contract
        kdc_decoder_free(nullptr);
    }
    std::printf("  session_new: k=1..2\n");
}

/* kdc_decoder_push under a ring-growth / stream-construction denial:
 * KDC_OUT_OF_MEMORY, no crash, and the session stays recoverable. Whatever
 * the ring retained is consistent: continuing the SAME session (the zero-
 * byte push is the caller's re-sniff tick; re-pushing the chunk when the
 * append itself was refused) decodes byte-identically to the unfaulted run. */
KODEC_FAULT_PROBE static void push_denial_keeps_input_consistent(const char* path) {
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    kdc_decoder* m = kdc_decoder_new();
    CHECK(m != nullptr);
    fault::reset();
    CHECK(kdc_decoder_push(m, file.data(), file.size()) == KDC_NEED_INPUT);
    const size_t total = fault::count();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        kdc_decoder* f = kdc_decoder_new();
        CHECK(f != nullptr);
        fault::arm(k);
        const kdc_status st = kdc_decoder_push(f, file.data(), file.size());
        fault::disarm();
        CHECK(st == KDC_OUT_OF_MEMORY);
        // Same-session recovery: a zero-byte push re-arms the sniff windows
        // over the retained bytes (accepted or empty — the API says which).
        CHECK(kdc_decoder_push(f, nullptr, 0) == KDC_NEED_INPUT);
        kdc_info info{};
        if (kdc_decoder_info(f, &info) != KDC_INFO_READY) {
            // The append itself was refused (k = 1): the ring honestly holds
            // nothing; re-pushing the chunk repairs the session.
            CHECK(kdc_decoder_push(f, file.data(), file.size()) == KDC_NEED_INPUT);
            CHECK(kdc_decoder_info(f, &info) == KDC_INFO_READY);
        }
        kdc_decoder_eof(f);
        int32_t rows = 0;
        kdc_status read = KDC_NEED_INPUT;
        const std::vector<uint8_t> pixels = settled_read(f, &info, &read, &rows);
        CHECK(read == reference.read && rows == reference.rows);
        CHECK(pixels == reference.pixels);  // no lost, duplicated or stale byte
        kdc_decoder_free(f);
    }
    std::printf("  push %s: k=1..%zu\n", leaf(path), total);
}

// ---------------------------------------------------------------------------
// Probe families 2 & 3 — the streaming adapters under allocator denial.
// ---------------------------------------------------------------------------

/* The suspended JPEG header reader (jpeg_create_decompress pools, marker
 * stores, the verdict's open_jpeg with its save_markers alloc_large runs):
 * OutOfMemory is transient BY CONTRACT — libjpeg's state is discarded
 * wholesale and the parse restarts from byte 0 — so the very next call must
 * settle INFO_READY and the session must decode byte-identically.
 * jpeg.icc.split.jpeg drives the APP2 marker stores of the verdict. */
KODEC_FAULT_PROBE static void jpeg_header_stream_denial_is_transient(const char* path) {
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    kdc_decoder* m = driven_session(file, false);
    kdc_info info{};
    fault::reset();
    CHECK(kdc_decoder_info(m, &info) == KDC_INFO_READY);
    const size_t total = fault::count();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        kdc_decoder* f = driven_session(file, false);
        fault::arm(k);
        const kdc_status st = kdc_decoder_info(f, &info);
        fault::disarm();
        CHECK(st == KDC_OUT_OF_MEMORY);
        // Transient: the retry restarts the parse (or merely re-runs the
        // verdict) and must succeed.
        CHECK(kdc_decoder_info(f, &info) == KDC_INFO_READY);
        kdc_decoder_eof(f);
        int32_t rows = 0;
        kdc_status read = KDC_NEED_INPUT;
        const std::vector<uint8_t> pixels = settled_read(f, &info, &read, &rows);
        CHECK(read == reference.read && rows == reference.rows && pixels == reference.pixels);
        kdc_decoder_free(f);
    }
    std::printf("  jpeg stream %s: k=1..%zu\n", leaf(path), total);
}

/* The PNG session stream (png_create_read_struct, the ICC inflate's zlib
 * window, the staging canvas): same transient contract — wholesale restart,
 * replay from byte 0, INFO_READY on the next call, byte-identical decode.
 * No pending error may survive the restart (the predecessor's
 * pending-error-consistency probe). */
KODEC_FAULT_PROBE static void png_stream_denial_is_transient(const char* path) {
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    kdc_decoder* m = driven_session(file, false);
    kdc_info info{};
    fault::reset();
    CHECK(kdc_decoder_info(m, &info) == KDC_INFO_READY);
    const size_t total = fault::count();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        kdc_decoder* f = driven_session(file, false);
        fault::arm(k);
        const kdc_status st = kdc_decoder_info(f, &info);
        fault::disarm();
        // OutOfMemory, or the mapped degeneration explained at the read
        // below (the png_malloc_warn warning-NULL path).
        CHECK(st == KDC_OUT_OF_MEMORY || st == KDC_INFO_READY);
        const bool benign_tail = st == KDC_INFO_READY;
        CHECK(kdc_decoder_info(f, &info) == KDC_INFO_READY);  // verdict settled
        kdc_decoder_eof(f);
        int32_t rows = 0;
        kdc_status read = KDC_NEED_INPUT;
        const std::vector<uint8_t> pixels = settled_read(f, &info, &read, &rows);
        if (benign_tail) {
            // Full frame (the failure only killed unused window
            // bookkeeping), honest truncation, or the pixel-phase data
            // error over the completed rows — never anything else, never
            // beyond the reference rows. The degeneration: libpng's zlib
            // allocator hook (png_malloc_warn) reports a window-allocation
            // denial as a warning + NULL, so the ensuing inflate failure
            // reads as the generic "Decompression error in IDAT" (no
            // "memory" in the message) — the header verdict settles
            // (INFO_READY) and the pixel phase pins ErrorInInput. A mapped
            // failure and an OOM misclassification surfaced by this matrix
            // (flagged in the report); no crash, no leak, no cross-session
            // effect.
            CHECK(read == reference.read || read == KDC_TRUNCATED || read == KDC_CORRUPT);
            CHECK(rows >= 0 && rows <= reference.rows);
            if (read == reference.read) {
                CHECK(rows == reference.rows);
                CHECK(pixels == reference.pixels);
            }
        } else {
            CHECK(read == reference.read && rows == reference.rows && pixels == reference.pixels);
        }
        kdc_decoder_free(f);
        if (benign_tail) {
            // Fresh session: the same input still decodes byte-identically.
            const Decode fresh = decode_file(file);
            CHECK(fresh.read == reference.read && fresh.rows == reference.rows &&
                  fresh.pixels == reference.pixels);
        }
    }
    std::printf("  png stream %s: k=1..%zu\n", leaf(path), total);
}

// ---------------------------------------------------------------------------
// Probe family 5 — the end-of-stream open under allocator denial.
// ---------------------------------------------------------------------------

/* kodec::open's engine path at end of stream (the Decoder publication's
 * make_unique, libjpeg pools and save_markers alloc_large, the WebP demuxer):
 * a FAILED open is STICKY BY CONTRACT — every later call repeats the mapped
 * status until the decoder is freed — and a fresh session on the same input
 * decodes byte-identically. WebP also accepts KDC_CORRUPT: libwebp's demuxer
 * reports an allocation failure as a parse error (WEBP_DEMUX_PARSE_ERROR),
 * which the engine maps to InvalidInput (flagged in the report). */
KODEC_FAULT_PROBE static void eof_open_denial_is_sticky(const char* path, bool accept_corrupt) {
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    kdc_decoder* m = driven_session(file, true);
    kdc_info info{};
    fault::reset();
    CHECK(kdc_decoder_info(m, &info) == KDC_INFO_READY);
    const size_t total = fault::count();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        kdc_decoder* f = driven_session(file, true);
        fault::arm(k);
        const kdc_status st = kdc_decoder_info(f, &info);
        fault::disarm();
        CHECK(st == KDC_OUT_OF_MEMORY || (accept_corrupt && st == KDC_CORRUPT));
        // Stickiness pinned across info, configure and read: the same mapped
        // status until the decoder is freed (stuck state = contract, not bug).
        CHECK(kdc_decoder_info(f, &info) == st);
        const kdc_output base{0, 0, 0, 0};
        CHECK(kdc_decoder_configure(f, &base) == st);
        uint8_t scratch[16];
        int32_t rows = -1;
        CHECK(kdc_decoder_read(f, scratch, sizeof scratch, 16, 1, &rows) == st);
        kdc_decoder_free(f);
    }
    // Fresh session: the same input decodes byte-identically.
    const Decode fresh = decode_file(file);
    CHECK(fresh.open == KDC_INFO_READY && fresh.read == reference.read && fresh.pixels == reference.pixels);
    std::printf("  eof open %s: k=1..%zu\n", leaf(path), total);
}

// ---------------------------------------------------------------------------
// Probe family 1 — read-path staging under allocator denial.
// ---------------------------------------------------------------------------

/* The one-pass read: the facade's staging temp (the PNG 6×2 canvas, the
 * JPEG/WebP equivalent) and, C tier only, the engines' own decode
 * allocations (libjpeg start_decompress buffers, the libwebp incremental
 * decoder). Contract: OOM writes NOTHING into the caller's buffer for
 * PNG/JPEG (no delivered rows on OOM); WebP's engine-side denial may
 * deliver the completed rows (the pinned bitstream-error family). The
 * terminal read is re-armed by a fresh configure, and the SAME session then
 * decodes byte-identically to the unfaulted run. */
KODEC_FAULT_PROBE static void read_staging_denial_writes_nothing(const char* path, bool engine_can_deliver) {
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    const size_t stride = static_cast<size_t>(reference.info.width) * 4;
    const size_t size = stride * static_cast<size_t>(reference.info.height);
    const kdc_output whole{0, 0, 0, 0};
    // Measure the read call on a configured session.
    kdc_decoder* m = driven_session(file, true);
    CHECK(kdc_decoder_configure(m, &whole) == KDC_INFO_READY);
    std::vector<uint8_t> mbuf(size, 0);
    fault::reset();
    int32_t mrows = 0;
    CHECK(kdc_decoder_read(m, mbuf.data(), mbuf.size(), stride, reference.info.height, &mrows) ==
          KDC_FRAME_DONE);
    const size_t total = fault::count();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        kdc_decoder* f = driven_session(file, true);
        CHECK(kdc_decoder_configure(f, &whole) == KDC_INFO_READY);
        std::vector<uint8_t> buf(size, 0x5a);
        const std::vector<uint8_t> intact(buf);
        fault::arm(k);
        int32_t rows = 0;
        const kdc_status st = kdc_decoder_read(f, buf.data(), buf.size(), stride,
                                               reference.info.height, &rows);
        fault::disarm();
        // OutOfMemory (facade staging or VP8_STATUS_OUT_OF_MEMORY), or
        // KDC_CORRUPT: libwebp's VP8-level allocation failures surface as a
        // generic bitstream error (Status::InvalidInput) rather than
        // VP8_STATUS_OUT_OF_MEMORY — a mapped failure, flagged in the
        // report. Either way the completed rows are delivered and the
        // session recovers byte-identically (asserted below).
        CHECK(st == KDC_OUT_OF_MEMORY || st == KDC_CORRUPT);
        if (!engine_can_deliver) {
            CHECK(rows == 0);
            CHECK(buf == intact);  // nothing written, no stale byte
        } else {
            CHECK(rows >= 0 && rows <= reference.info.height);
        }
        // Re-arm on the SAME session and recover byte-identically.
        CHECK(kdc_decoder_configure(f, &whole) == KDC_INFO_READY);
        buf.assign(buf.size(), 0);
        int32_t rows2 = 0;
        const kdc_status again = kdc_decoder_read(f, buf.data(), buf.size(), stride,
                                                  reference.info.height, &rows2);
        CHECK(again == reference.read && rows2 == reference.rows);
        CHECK(buf == reference.pixels);
        kdc_decoder_free(f);
    }
    std::printf("  read staging %s: k=1..%zu\n", leaf(path), total);
}

// ---------------------------------------------------------------------------
// Probe family 4 — the encode path (zlib, destination growth, publication).
// ---------------------------------------------------------------------------

/* encode_png under allocator denial, over its C++ sites: the iCCP buffer
 * and the result publication (the "success-result" allocation of the
 * facade). The C tier is suspended here ON PURPOSE: the vendored zlib
 * zeroes its deflate window BEFORE the NULL check, so a denial inside
 * deflateInit2_ crashes the dependency instead of returning Z_MEM_ERROR —
 * surfaced by this matrix, fixed in the vendored recipe, not here. The
 * zlib window denials are swept where they are safe: the inflate side
 * (the ICC probes above, Z_MEM_ERROR → bad_alloc → KDC_OUT_OF_MEMORY).
 * Untagged: OutOfMemory strictly. The ICC-tagged variant also accepts
 * InternalError: the explicit iCCP deflate reports Z_MEM_ERROR as "not
 * Z_STREAM_END" (InternalError) — a mapped failure, flagged in the
 * report. A retry on the same inputs converges byte-identically. */
KODEC_FAULT_PROBE static void png_encode_allocation_matrix(const std::vector<uint8_t>& icc) {
    const std::vector<uint8_t> pixels = noise_rgba(64, 64);
    const size_t stride = 256;
    const kodec::EncodeOptions options{90, 444, 0, 0, 6, 0, 75.0f};
    for (int variant = 0; variant < 2; ++variant) {
        kodec::Metadata metadata{};
        metadata.width = 64;
        metadata.height = 64;
        metadata.format = 0;
        metadata.origin = 1;
        metadata.opaque = 1;
        metadata.color_kind = variant == 0 ? 0 : 2;  // untagged / ICC-tagged
        if (variant != 0) metadata.icc = icc;
        const kodec::EncodeResult reference =
            kodec::encode(0, metadata, pixels.data(), pixels.size(), stride, options);
        CHECK(reference.status == kodec::Status::Success);
        CHECK(!reference.bytes.empty());
        fault::suspend_c_tier(true);
        fault::reset();
        const kodec::EncodeResult m =
            kodec::encode(0, metadata, pixels.data(), pixels.size(), stride, options);
        const size_t total = fault::count();
        CHECK(m.status == kodec::Status::Success && m.bytes == reference.bytes);
        CHECK(total > 0 && total <= kSweepCap);
        for (size_t k = 1; k <= total; ++k) {
            fault::arm(k);
            const kodec::EncodeResult r =
                kodec::encode(0, metadata, pixels.data(), pixels.size(), stride, options);
            fault::disarm();
            if (variant == 0) CHECK(r.status == kodec::Status::OutOfMemory);
            else CHECK(r.status == kodec::Status::OutOfMemory || r.status == kodec::Status::InternalError);
            CHECK(r.bytes.empty());
            const kodec::EncodeResult retry =
                kodec::encode(0, metadata, pixels.data(), pixels.size(), stride, options);
            CHECK(retry.status == kodec::Status::Success && retry.bytes == reference.bytes);
        }
        fault::suspend_c_tier(false);
        std::printf("  encode_png(%s): k=1..%zu\n", variant == 0 ? "untagged" : "icc", total);
    }
}

/* encode_jpeg under allocator denial: libjpeg's compression pools and,
 * deliberately, the destination manager's growth — init_destination's first
 * 4096 block, then the doubling reallocs of empty_output_buffer. The
 * reference encode of 96×96 noise at quality 90 produces > 4096 bytes, so
 * destination_grow really runs. Every denial raises JERR_OUT_OF_MEMORY →
 * Status::OutOfMemory, the result stays empty, and the retry converges
 * byte-identically. */
KODEC_FAULT_PROBE static void jpeg_encode_destination_growth_matrix() {
    const std::vector<uint8_t> pixels = noise_rgba(96, 96);
    const size_t stride = 96 * 4;
    kodec::Metadata metadata{};
    metadata.width = 96;
    metadata.height = 96;
    metadata.format = 1;
    metadata.origin = 1;
    metadata.opaque = 1;
    metadata.color_kind = 0;
    const kodec::EncodeOptions options{90, 444, 0, 0, 6, 0, 75.0f};
    const kodec::EncodeResult reference =
        kodec::encode(1, metadata, pixels.data(), pixels.size(), stride, options);
    CHECK(reference.status == kodec::Status::Success);
    CHECK(reference.bytes.size() > 4096);  // destination_grow really ran
    fault::reset();
    const kodec::EncodeResult m =
        kodec::encode(1, metadata, pixels.data(), pixels.size(), stride, options);
    const size_t total = fault::count();
    CHECK(m.status == kodec::Status::Success && m.bytes == reference.bytes);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        fault::arm(k);
        const kodec::EncodeResult r =
            kodec::encode(1, metadata, pixels.data(), pixels.size(), stride, options);
        fault::disarm();
        CHECK(r.status == kodec::Status::OutOfMemory);
        CHECK(r.bytes.empty());
        const kodec::EncodeResult retry =
            kodec::encode(1, metadata, pixels.data(), pixels.size(), stride, options);
        CHECK(retry.status == kodec::Status::Success && retry.bytes == reference.bytes);
    }
    std::printf("  encode_jpeg: k=1..%zu\n", total);
}

// ---------------------------------------------------------------------------
// Probe family 6 — null guards / double close.
// ---------------------------------------------------------------------------

/* free(nullptr) twice, every entry point on a null decoder refuses with
 * KDC_INVALID_ARGUMENT, and a session freed mid-stream (bytes pushed, never
 * opened) tears down cleanly. Reuse of a DANGLING pointer is out of scope
 * (UB by the C contract); these are the internal null guards the dispatch
 * pins. */
KODEC_FAULT_PROBE static void guards_survive_without_state(const char* test_data) {
    kdc_decoder_free(nullptr);
    kdc_decoder_free(nullptr);
    const uint8_t bytes[4] = {0x89, 'P', 'N', 'G'};
    uint8_t buf[64] = {};
    size_t written = 0;
    kdc_info info{};
    kdc_frame frame{};
    kdc_planes planes{};
    int32_t width = 0, height = 0, rows = 0;
    const kdc_output output{};
    CHECK(kdc_decoder_push(nullptr, bytes, 4) == KDC_INVALID_ARGUMENT);
    kdc_decoder_eof(nullptr);
    CHECK(kdc_decoder_info(nullptr, &info) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_profile(nullptr, buf, sizeof buf, &written) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_frame(nullptr, 0, &frame) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_planes(nullptr, &planes) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_configure(nullptr, &output) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_output_size(nullptr, &width, &height) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read(nullptr, buf, sizeof buf, 16, 1, &rows) == KDC_INVALID_ARGUMENT);
    CHECK(kdc_decoder_read_planes(nullptr, buf, sizeof buf, buf, sizeof buf, buf, sizeof buf) ==
          KDC_INVALID_ARGUMENT);
    // Mid-stream teardown: half a file, no eof, straight to free.
    const std::vector<uint8_t> file = read_file((std::string(test_data) + "/images/png.rgba.png").c_str());
    kdc_decoder* d = kdc_decoder_new();
    CHECK(d != nullptr);
    CHECK(kdc_decoder_push(d, file.data(), file.size() / 2) == KDC_NEED_INPUT);
    kdc_decoder_free(d);
    std::printf("  guards: null decoder, double free(nullptr), mid-stream teardown\n");
}

// ---------------------------------------------------------------------------

int main(int argc, char** argv) {
    if (argc != 2) {
        std::fprintf(stderr, "usage: fault_injection_test <test-data>\n");
        return 2;
    }
    const char* test_data = argv[1];
    std::printf("fault_injection: malloc tier %s\n",
                fault::c_tier_active() ? "on (new + libc allocators)" : "off (sanitizer build: new tier only)");
    // Determinism sanity: two unfaulted runs converge byte-identically.
    {
        const std::vector<uint8_t> file = read_file((std::string(test_data) + "/images/png.rgba.png").c_str());
        const Decode a = decode_file(file);
        const Decode b = decode_file(file);
        CHECK(a.open == KDC_INFO_READY && b.open == KDC_INFO_READY);
        CHECK(a.pixels == b.pixels && a.rows == b.rows);
    }
    session_creation_survives_allocator_denial();
    for (const char* name : {"images/png.rgba.png", "images/jpeg.rgb.jpeg"})
        push_denial_keeps_input_consistent((std::string(test_data) + "/" + name).c_str());
    for (const char* name : {"images/jpeg.rgb.jpeg", "images/jpeg.icc.split.jpeg"})
        jpeg_header_stream_denial_is_transient((std::string(test_data) + "/" + name).c_str());
    for (const char* name : {"images/png.rgba.png", "images/png.icc.png", "images/png.interlaced.png"})
        png_stream_denial_is_transient((std::string(test_data) + "/" + name).c_str());
    eof_open_denial_is_sticky((std::string(test_data) + "/images/webp.lossy.webp").c_str(), true);
    eof_open_denial_is_sticky((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str(), false);
    eof_open_denial_is_sticky((std::string(test_data) + "/images/jpeg.progressive.jpeg").c_str(), false);
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/png.rgba.png").c_str(), false);
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str(), false);
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/jpeg.progressive.jpeg").c_str(), false);
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/webp.lossy.webp").c_str(), true);
    png_encode_allocation_matrix(icc_from_png(test_data));
    jpeg_encode_destination_growth_matrix();
    guards_survive_without_state(test_data);
    if (failures) std::printf("fault_injection: %d failure(s)\n", failures);
    else std::printf("fault_injection: OK\n");
    return failures ? 1 : 0;
}
