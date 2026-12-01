/* Allocation-fault matrix over the kdc_* session API (task 5 — JNI-free
 * port).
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
 *     allocation of the session layer and engines (InputBuffer growth, the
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
 *     regular build, leak-verified with `leaks -atExit` (CI).
 *
 * The measurement pass logs every counted allocation's tier (new vs libc)
 * and size, and the probes hold the tier discipline: a NEW-tier k must
 * yield the exact KDC_OUT_OF_MEMORY — kodec's own C++ cannot hide behind
 * the engines' reporting — while only a C-tier k may degenerate to the
 * mapped statuses each probe documents. The tier histogram is printed per
 * probe. One named exception exists: the vendored zlib zeroes its deflate
 * window BEFORE its NULL check (deflate.c:484/:489), so the PNG-encode
 * sweep skips exactly those calibrated allocations — a denial there
 * crashes the dependency instead of returning Z_MEM_ERROR (surfaced by
 * this matrix; fixing it is a vendored-recipe change, not this test's).
 *
 * The overrides bind to the library code because the session sources compile
 * into this binary (see CMakeLists.txt): a macOS shared library resolves its
 * symbols two-level, so an executable-side override never sees libkodec
 * .dylib's allocations. The kdc_* entry points under test are the same
 * sources the harness loads.
 */

#include "kodec.h"
#include "codec_backend.h"
#include "test_read_file.h"

#include <zlib.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>
#include <string>
#include <utility>
#include <vector>

#if defined(__APPLE__)
#include <malloc/malloc.h>
#endif

static int failures = 0;
/* A red run must name its probe (and iteration): the thread-local context
 * string is stamped by each probe (ProbeStamp below) and printed with every
 * failure — helpers called underneath inherit it. */
static thread_local char g_probe_context[160] = "";
#define CHECK(cond) do { if (!(cond)) { \
    std::fprintf(stderr, "%s:%d CHECK(%s) [%s]\n", __FILE__, __LINE__, #cond, g_probe_context); \
    ++failures; } } while (0)

/* RAII over the probe context: constructed with the probe's name (fixture
 * included), refreshed with the sweep's k on every iteration, cleared on
 * destruction. */
class ProbeStamp {
public:
    explicit ProbeStamp(const char* name) {
        const int written = std::snprintf(g_probe_context, sizeof g_probe_context, "%s", name);
        name_len_ = written < 0 ? 0
            : (static_cast<size_t>(written) >= sizeof g_probe_context ? sizeof g_probe_context - 1
                                                                      : static_cast<size_t>(written));
    }
    void at(size_t k) {
        std::snprintf(g_probe_context + name_len_, sizeof g_probe_context - name_len_, " k=%zu", k);
    }
    ProbeStamp(const ProbeStamp&) = delete;
    ProbeStamp& operator=(const ProbeStamp&) = delete;
    ~ProbeStamp() { g_probe_context[0] = '\0'; }
private:
    size_t name_len_ = 0;
};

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

/* Fails EVERY allocation from the k-th onward while armed: injection at
 * iteration k means "exhausted from site k", not a one-shot. The one-shot
 * model is unobservable here — libjpeg's alloc_small retries with halved
 * slop and absorbs an isolated failure — and the transient-OOM contracts
 * of the session are written against the exhausted-system model anyway
 * ("a caller stuck in a genuinely exhausted system keeps getting
 * OutOfMemory", the double-fault restart paths of both streams). The
 * disarm restores memory: the recovery call runs unfaulted and must
 * converge byte-identically. */
void reset() {  // count only, never fail
    g_fault_at.store(0, std::memory_order_relaxed);
    g_count.store(0, std::memory_order_relaxed);
}
void arm(size_t k) {  // count and fail from the k-th allocation on
    g_count.store(0, std::memory_order_relaxed);
    g_fault_at.store(k, std::memory_order_relaxed);
}
void disarm() { g_fault_at.store(0, std::memory_order_relaxed); }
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

/* The measurement log (the tier discipline): tier and size per counted
 * allocation, in call order. Plain arrays — the probes are single-
 * threaded; the atomics above carry the cross-pass state. Written on every
 * allocation, measurement and faulted passes alike; a probe snapshots
 * right after its measurement pass, before the later passes overwrite. */
enum Tier : uint8_t { NEW_TIER = 'N', C_TIER = 'C' };
const size_t kLogCap = 4096;  // 4x the sweep cap
Tier g_tier_log[kLogCap];
size_t g_size_log[kLogCap];

struct TierInfo {
    size_t total = 0, new_tier = 0, c_tier = 0;
    std::vector<uint8_t> tier;  // per allocation, [0, total)
    std::vector<size_t> size;
};

/* Counting entry points shared by the operator-new family and the C tier:
 * one allocation == one counted call, whatever layer asked for it; the
 * exhausted-from-k decision reads the fetched index. */
void* alloc(size_t n, Tier tier) {
    const size_t nth = g_count.fetch_add(1, std::memory_order_relaxed) + 1;
    if (nth <= kLogCap) { g_tier_log[nth - 1] = tier; g_size_log[nth - 1] = n; }
    const size_t at = g_fault_at.load(std::memory_order_relaxed);
    return at != 0 && nth >= at ? nullptr : real_malloc(n);
}
void* alloc_zeroed(size_t n, size_t s, Tier tier) {
    const size_t nth = g_count.fetch_add(1, std::memory_order_relaxed) + 1;
    if (nth <= kLogCap) { g_tier_log[nth - 1] = tier; g_size_log[nth - 1] = n; }
    const size_t at = g_fault_at.load(std::memory_order_relaxed);
    return at != 0 && nth >= at ? nullptr : real_calloc(n, s);
}
void* realloc(void* p, size_t n, Tier tier) {
    if (!p) return alloc(n, tier);
    const size_t nth = g_count.fetch_add(1, std::memory_order_relaxed) + 1;
    if (nth <= kLogCap) { g_tier_log[nth - 1] = tier; g_size_log[nth - 1] = n; }
    const size_t at = g_fault_at.load(std::memory_order_relaxed);
    return at != 0 && nth >= at ? nullptr : real_realloc(p, n);
}
void* alloc_aligned(size_t align, size_t n, Tier tier) {
    if (align <= __STDCPP_DEFAULT_NEW_ALIGNMENT__) return alloc(n, tier);  // malloc is 16-aligned
    const size_t nth = g_count.fetch_add(1, std::memory_order_relaxed) + 1;
    if (nth <= kLogCap) { g_tier_log[nth - 1] = tier; g_size_log[nth - 1] = n; }
    const size_t at = g_fault_at.load(std::memory_order_relaxed);
    return at != 0 && nth >= at ? nullptr : real_memalign(align, n);
}
void dealloc(void* p) { real_free(p); }

TierInfo snapshot() {
    size_t n = g_count.load(std::memory_order_relaxed);
    if (n > kLogCap) n = kLogCap;
    TierInfo t;
    t.total = n;
    t.tier.resize(n);
    t.size.resize(n);
    for (size_t i = 0; i < n; ++i) {
        t.tier[i] = g_tier_log[i];
        t.size[i] = g_size_log[i];
        if (g_tier_log[i] == NEW_TIER) ++t.new_tier; else ++t.c_tier;
    }
    return t;
}

}  // namespace fault

// --- C++ tier: every operator new/delete of the binary. ---

void* operator new(std::size_t n) {
    if (void* p = fault::alloc(n, fault::NEW_TIER)) return p;
    throw std::bad_alloc();
}
void* operator new[](std::size_t n) {
    if (void* p = fault::alloc(n, fault::NEW_TIER)) return p;
    throw std::bad_alloc();
}
void* operator new(std::size_t n, const std::nothrow_t&) noexcept { return fault::alloc(n, fault::NEW_TIER); }
void* operator new[](std::size_t n, const std::nothrow_t&) noexcept { return fault::alloc(n, fault::NEW_TIER); }
void operator delete(void* p) noexcept { fault::dealloc(p); }
void operator delete[](void* p) noexcept { fault::dealloc(p); }
void operator delete(void* p, std::size_t) noexcept { fault::dealloc(p); }
void operator delete[](void* p, std::size_t) noexcept { fault::dealloc(p); }
void operator delete(void* p, const std::nothrow_t&) noexcept { fault::dealloc(p); }
void operator delete[](void* p, const std::nothrow_t&) noexcept { fault::dealloc(p); }

void* operator new(std::size_t n, std::align_val_t a) {
    if (void* p = fault::alloc_aligned(static_cast<size_t>(a), n, fault::NEW_TIER)) return p;
    throw std::bad_alloc();
}
void* operator new[](std::size_t n, std::align_val_t a) {
    if (void* p = fault::alloc_aligned(static_cast<size_t>(a), n, fault::NEW_TIER)) return p;
    throw std::bad_alloc();
}
void* operator new(std::size_t n, std::align_val_t a, const std::nothrow_t&) noexcept {
    return fault::alloc_aligned(static_cast<size_t>(a), n, fault::NEW_TIER);
}
void* operator new[](std::size_t n, std::align_val_t a, const std::nothrow_t&) noexcept {
    return fault::alloc_aligned(static_cast<size_t>(a), n, fault::NEW_TIER);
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
void* malloc(size_t n) { return fault::alloc(n, fault::C_TIER); }
void* calloc(size_t n, size_t s) { return fault::alloc_zeroed(n, s, fault::C_TIER); }
void* realloc(void* p, size_t n) { return fault::realloc(p, n, fault::C_TIER); }
void free(void* p) { fault::dealloc(p); }
int posix_memalign(void** out, size_t align, size_t n) {
    if (!out || align < sizeof(void*) || (align & (align - 1))) return EINVAL;
    if (void* p = fault::alloc_aligned(align, n, fault::C_TIER)) { *out = p; return 0; }
    return ENOMEM;
}
void* aligned_alloc(size_t align, size_t n) {
    if (align < sizeof(void*) || (align & (align - 1))) return nullptr;
    return fault::alloc_aligned(align, n, fault::C_TIER);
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
    ProbeStamp stamp("session_new");
    for (size_t k = 1; k <= 2; ++k) {
        stamp.at(k);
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
    ProbeStamp stamp((std::string("push ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    kdc_decoder* m = kdc_decoder_new();
    CHECK(m != nullptr);
    fault::reset();
    CHECK(kdc_decoder_push(m, file.data(), file.size()) == KDC_NEED_INPUT);
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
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
    std::printf("  push %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total, tiers.new_tier, tiers.c_tier);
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
    ProbeStamp stamp((std::string("jpeg stream ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    kdc_decoder* m = driven_session(file, false);
    kdc_info info{};
    fault::reset();
    CHECK(kdc_decoder_info(m, &info) == KDC_INFO_READY);
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_decoder* f = driven_session(file, false);
        fault::arm(k);
        const kdc_status st = kdc_decoder_info(f, &info);
        fault::disarm();
        // Exact for every k, both tiers: the adapter's own sites throw
        // bad_alloc; libjpeg's C-tier denials raise JERR_OUT_OF_MEMORY.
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
    std::printf("  jpeg stream %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total,
                tiers.new_tier, tiers.c_tier);
}

/* The PNG session stream (png_create_read_struct, the ICC inflate's zlib
 * window, the staging canvas): same transient contract — wholesale restart,
 * replay from byte 0, INFO_READY on the next call, byte-identical decode.
 * No pending error may survive the restart (the predecessor's
 * pending-error-consistency probe). */
KODEC_FAULT_PROBE static void png_stream_denial_is_transient(const char* path) {
    ProbeStamp stamp((std::string("png stream ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    kdc_decoder* m = driven_session(file, false);
    kdc_info info{};
    fault::reset();
    CHECK(kdc_decoder_info(m, &info) == KDC_INFO_READY);
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_decoder* f = driven_session(file, false);
        fault::arm(k);
        const kdc_status st = kdc_decoder_info(f, &info);
        fault::disarm();
        // Tier discipline: a NEW-tier k — the stream's own C++ (the
        // PngOwner, the staging canvas, the metadata/ICC vectors) — must
        // yield the exact KDC_OUT_OF_MEMORY; a misclassification there
        // would silently pass under an accept-either. Only a C-tier k
        // (libpng/zlib internals reporting through their own protocols)
        // may degenerate: since the OOM latch (png_stream.cpp's
        // png_malloc_latch), a denied libpng allocation maps to
        // OutOfMemory even when the ensuing png_error carries a generic
        // data-error message; the accepted INFO_READY tail now covers
        // only the warning-only skips libpng itself survives.
        const bool new_tier = tiers.tier[k - 1] == fault::NEW_TIER;
        if (new_tier) CHECK(st == KDC_OUT_OF_MEMORY);
        else CHECK(st == KDC_OUT_OF_MEMORY || st == KDC_INFO_READY);
        const bool benign_tail = st == KDC_INFO_READY;
        CHECK(kdc_decoder_info(f, &info) == KDC_INFO_READY);  // verdict settled
        kdc_decoder_eof(f);
        int32_t rows = 0;
        kdc_status read = KDC_NEED_INPUT;
        const std::vector<uint8_t> pixels = settled_read(f, &info, &read, &rows);
        if (benign_tail) {
            // Full frame (the failure only killed bookkeeping libpng
            // survives without — e.g. a warning-only unknown-chunk save),
            // honest truncation, or the pixel-phase data error over the
            // completed rows — never anything else, never beyond the
            // reference rows.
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
    std::printf("  png stream %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total,
                tiers.new_tier, tiers.c_tier);
}

/* The JPEG streaming settle under allocator denial (regime B): a session
 * whose streaming read was entered BEFORE end of stream must survive a
 * denial of settle_eof's stable copy — the settle is transient BY CONTRACT
 * (kodec.h: an allocation failure is not sticky): eof_ moves only AFTER
 * the copy succeeds, so the faulted read returns KDC_OUT_OF_MEMORY
 * (nothing written) and the very next read re-settles over the intact ring
 * and drains the COMPLETE frame, byte-identically to the unfaulted run.
 * An early eof_ would strand an empty stable buffer behind a settled
 * stream — a silent TRUNCATED. Fed byte-wise so the decode is genuinely
 * mid-flight at end of stream; the at-EOF read then renders every row
 * from the settled copy. */
KODEC_FAULT_PROBE static void streaming_settle_denial_is_transient(const char* path) {
    ProbeStamp stamp((std::string("streaming settle ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    const size_t stride = static_cast<size_t>(reference.info.width) * 4;
    const size_t size = stride * static_cast<size_t>(reference.info.height);
    const kdc_output base{0, 0, 0, 0};
    /* The regime-B session shape under test: byte-wise pushes, the regime
     * entered before end of stream with one read (the decode suspends
     * there — no entropy has arrived at READY), everything then pushed,
     * and the whole frame rendered at the end-of-stream read. */
    auto build = [&](kdc_info* info) {
        kdc_decoder* d = kdc_decoder_new();
        CHECK(d != nullptr);
        size_t offset = 0;
        bool ready = false;
        while (offset < file.size()) {
            CHECK(kdc_decoder_push(d, file.data() + offset, 1) == KDC_NEED_INPUT);
            ++offset;
            if (!ready && kdc_decoder_info(d, info) == KDC_INFO_READY) {
                ready = true;
                CHECK(kdc_decoder_configure(d, &base) == KDC_INFO_READY);
                uint8_t row[256] = {};
                int32_t rows = -1;
                CHECK(kdc_decoder_read(d, row, sizeof row, stride, 1, &rows) == KDC_NEED_INPUT);
                CHECK(rows == 0);
            }
        }
        kdc_decoder_eof(d);
        return d;
    };
    // Measurement pass: the allocation window of the at-EOF read.
    kdc_info minfo{};
    kdc_decoder* m = build(&minfo);
    CHECK(minfo.width == reference.info.width && minfo.height == reference.info.height);
    std::vector<uint8_t> mbuf(size, 0);
    fault::reset();
    int32_t mrows = 0;
    CHECK(kdc_decoder_read(m, mbuf.data(), mbuf.size(), stride,
                           reference.info.height, &mrows) == KDC_FRAME_DONE);
    CHECK(mrows == reference.info.height);
    CHECK(mbuf == reference.pixels);  // the settled copy really fed the decode
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_info info{};
        kdc_decoder* f = build(&info);
        std::vector<uint8_t> buf(size, 0x5a);
        const std::vector<uint8_t> intact(buf);
        fault::arm(k);
        int32_t rows = -1;  // the API defines *rows on every outcome
        const kdc_status st = kdc_decoder_read(f, buf.data(), buf.size(), stride,
                                               reference.info.height, &rows);
        fault::disarm();
        // The faulted read is the exact transient OOM (a new-tier k is the
        // stable copy itself; a C-tier k is libjpeg's own decode state,
        // mapped) with nothing written.
        CHECK(st == KDC_OUT_OF_MEMORY);
        CHECK(rows == 0);
        CHECK(buf == intact);
        // Transient: the next read re-settles (or re-parses) and drains
        // the complete frame byte-identically.
        rows = 0;
        CHECK(kdc_decoder_read(f, buf.data(), buf.size(), stride,
                               reference.info.height, &rows) == KDC_FRAME_DONE);
        CHECK(rows == reference.info.height);
        CHECK(buf == reference.pixels);
        kdc_decoder_free(f);
    }
    std::printf("  streaming settle %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total,
                tiers.new_tier, tiers.c_tier);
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
 * which the engine maps to InvalidInput — but only for a C-tier k: kodec's
 * own publication (the make_unique and its vectors) must give the exact
 * KDC_OUT_OF_MEMORY. */
KODEC_FAULT_PROBE static void eof_open_denial_is_sticky(const char* path, bool accept_corrupt) {
    ProbeStamp stamp((std::string("eof open ") + leaf(path)).c_str());
    const std::vector<uint8_t> file = read_file(path);
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    kdc_decoder* m = driven_session(file, true);
    kdc_info info{};
    fault::reset();
    CHECK(kdc_decoder_info(m, &info) == KDC_INFO_READY);
    const size_t total = fault::count();
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_decoder* f = driven_session(file, true);
        fault::arm(k);
        const kdc_status st = kdc_decoder_info(f, &info);
        fault::disarm();
        const bool new_tier = tiers.tier[k - 1] == fault::NEW_TIER;
        if (new_tier) CHECK(st == KDC_OUT_OF_MEMORY);
        else CHECK(st == KDC_OUT_OF_MEMORY || (accept_corrupt && st == KDC_CORRUPT));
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
    std::printf("  eof open %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total,
                tiers.new_tier, tiers.c_tier);
}

// ---------------------------------------------------------------------------
// Probe family 1 — read-path staging under allocator denial.
// ---------------------------------------------------------------------------

/* The one-pass read: the facade's staging temp (the PNG 6×2 canvas, the
 * JPEG/WebP equivalent) and, C tier only, the engines' own decode
 * allocations (libjpeg start_decompress buffers, the libwebp incremental
 * decoder). Contract (kodec.h): PNG/JPEG OOM writes NOTHING into the
 * caller's buffer; WebP OOM delivery is engine-dependent — the engine
 * exports its completed rows on VP8_STATUS_OUT_OF_MEMORY (valid bytes,
 * memory-safe) — so the caller checks *rows (never beyond height) and
 * re-delivery stays deterministic, like the other partial statuses. The C
 * engines' VP8-level denial may also surface as a generic bitstream error
 * (KDC_CORRUPT — a mapped failure, flagged in the report). New-tier k's
 * are held exact: kodec's own staging denial precedes any engine output —
 * OOM, *rows = 0, buffer untouched. The terminal read is re-armed by a
 * fresh configure, and the SAME session then decodes byte-identically to
 * the unfaulted run. */
KODEC_FAULT_PROBE static void read_staging_denial_writes_nothing(const char* path, bool engine_can_deliver) {
    ProbeStamp stamp((std::string("read staging ") + leaf(path)).c_str());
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
    const fault::TierInfo tiers = fault::snapshot();
    kdc_decoder_free(m);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
        kdc_decoder* f = driven_session(file, true);
        CHECK(kdc_decoder_configure(f, &whole) == KDC_INFO_READY);
        std::vector<uint8_t> buf(size, 0x5a);
        const std::vector<uint8_t> intact(buf);
        const bool new_tier = tiers.tier[k - 1] == fault::NEW_TIER;
        fault::arm(k);
        int32_t rows = -1;  // the API must define *rows: this rows == 0 check is real
        const kdc_status st = kdc_decoder_read(f, buf.data(), buf.size(), stride,
                                               reference.info.height, &rows);
        fault::disarm();
        if (new_tier) {
            // kodec's own staging (the facade temp, the engines' vectors):
            // exact OOM, nothing written — the denial precedes any engine
            // output, whatever the engine's own delivery protocol.
            CHECK(st == KDC_OUT_OF_MEMORY);
            CHECK(rows == 0);
            CHECK(buf == intact);
        } else if (!engine_can_deliver) {
            // PNG/JPEG: the C engines map an internal denial to OOM (or a
            // degenerate data error) and deliver nothing.
            CHECK(st == KDC_OUT_OF_MEMORY || st == KDC_CORRUPT);
            CHECK(rows == 0);
            CHECK(buf == intact);  // nothing written, no stale byte
        } else {
            // WebP (kodec.h): OOM delivery is engine-dependent — the
            // completed engine rows may be delivered — and a VP8-level
            // denial maps to KDC_CORRUPT. Either way *rows is honest
            // (never beyond height) and the re-delivery below is
            // byte-identical.
            CHECK(st == KDC_OUT_OF_MEMORY || st == KDC_CORRUPT);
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
    std::printf("  read staging %s: k=1..%zu (new %zu, c %zu)\n", leaf(path), total,
                tiers.new_tier, tiers.c_tier);
}

/* The SCALED read (JPEG n/8, WebP use_scaling) and the REGION read
 * (output-space crop served from the scaled staging) under allocator
 * denial: same discipline as read_staging — kodec's own staging denial
 * (new tier) precedes any engine output and must give the exact
 * KDC_OUT_OF_MEMORY with nothing written; a C-tier k may degenerate to
 * the mapped statuses. Recovery: a fresh configure re-arms and the SAME
 * session decodes byte-identically to the unfaulted reference. */
KODEC_FAULT_PROBE static void scaled_and_region_read_denial_is_clean(const char* path) {
    const std::vector<uint8_t> file = read_file(path);
    // Reference A: the whole image (the scaled cell compares against it).
    const Decode reference = decode_file(file);
    CHECK(reference.open == KDC_INFO_READY && reference.read == KDC_FRAME_DONE);
    for (int variant = 0; variant < 2; ++variant) {
        const kdc_output request = variant == 0
            ? kdc_output{0, 3, 0, 0}                     // scaled: JPEG 1/2 → 3×1
            : kdc_output{0, 0, 0, 0, 1, 0, 2, 1};        // region: columns 1..2, output space
        const size_t out_w = variant == 0 ? 3 : 2;
        const size_t out_h = variant == 0 ? 1 : 1;
        ProbeStamp stamp(variant == 0 ? "scaled read" : "region read");
        const size_t stride = out_w * 4;
        const size_t size = stride * out_h;
        kdc_decoder* m = driven_session(file, true);
        CHECK(kdc_decoder_configure(m, &request) == KDC_INFO_READY);
        std::vector<uint8_t> mbuf(size, 0);
        fault::reset();
        int32_t mrows = 0;
        CHECK(kdc_decoder_read(m, mbuf.data(), mbuf.size(), stride, static_cast<int32_t>(out_h), &mrows) ==
              KDC_FRAME_DONE);
        const size_t total = fault::count();
        const fault::TierInfo tiers = fault::snapshot();
        kdc_decoder_free(m);
        CHECK(total > 0 && total <= kSweepCap);
        for (size_t k = 1; k <= total; ++k) {
            stamp.at(k);
            kdc_decoder* f = driven_session(file, true);
            CHECK(kdc_decoder_configure(f, &request) == KDC_INFO_READY);
            std::vector<uint8_t> buf(size, 0x5a);
            const std::vector<uint8_t> intact(buf);
            const bool new_tier = tiers.tier[k - 1] == fault::NEW_TIER;
            fault::arm(k);
            int32_t rows = -1;
            const kdc_status st = kdc_decoder_read(f, buf.data(), buf.size(), stride,
                                                   static_cast<int32_t>(out_h), &rows);
            fault::disarm();
            if (new_tier) {
                CHECK(st == KDC_OUT_OF_MEMORY);
                CHECK(rows == 0);
                CHECK(buf == intact);  // nothing written, no stale byte
            } else {
                CHECK(st == KDC_OUT_OF_MEMORY || st == KDC_CORRUPT);
                CHECK(rows == 0 || rows == static_cast<int32_t>(out_h));
            }
            // Re-arm on the SAME session and recover byte-identically.
            CHECK(kdc_decoder_configure(f, &request) == KDC_INFO_READY);
            buf.assign(buf.size(), 0);
            int32_t rows2 = 0;
            CHECK(kdc_decoder_read(f, buf.data(), buf.size(), stride,
                                   static_cast<int32_t>(out_h), &rows2) == KDC_FRAME_DONE);
            if (variant == 1) {
                // The region is a pure view of the whole-image read.
                CHECK(std::memcmp(buf.data(), reference.pixels.data() + 4, size) == 0);
            } else {
                CHECK(buf == mbuf);
            }
            kdc_decoder_free(f);
        }
        std::printf("  %s %s: k=1..%zu (new %zu, c %zu)\n", variant == 0 ? "scaled read" : "region read",
                    leaf(path), total, tiers.new_tier, tiers.c_tier);
    }
}

// ---------------------------------------------------------------------------
// Probe family 4 — the encode path (zlib, destination growth, publication).
// ---------------------------------------------------------------------------

/* Calibration: the vendored zlib's deflateInit2_ allocation signature —
 * deflate_state, window, prev, head, pending_buf, in this order (zlib
 * deflate.c:453, 479, 485, 490, 535). The window and prev allocations are
 * ZEROED by the vendored zlib BEFORE its NULL check — deflate.c:484
 * zmemzero right after the :479 ZALLOC ("avoid use of uninitialized
 * values", crbug.com/1137613), :489 the same after the :485 ZALLOC — so
 * denying exactly those two crashes the dependency instead of returning
 * Z_MEM_ERROR. The encode sweep denies everything EXCEPT those k's: the
 * deflate_state denial exercises encode_png's Z_MEM_ERROR mapping
 * (png_backend.cpp), and the skips are named at the sweep's print. The
 * calibration covers EVERY windowBits 8..15 (deduplicated: zlib itself
 * bumps 8 to 9), because libpng adjusts the windowBits it claims against
 * the data size (png_deflate_claim) — the sweeps here see the iCCP
 * deflate's windowBits 10 (the 488-byte profile, memLevel 8) and libpng's
 * IDAT deflate (windowBits 14 for the 12288-byte 64×64 image, memLevel 8),
 * and the sweep must stay crash-free across any such adjustment. */
static std::vector<std::pair<size_t, size_t>> deflate_window_prev_sizes() {
    std::vector<std::pair<size_t, size_t>> sizes;
    if (!fault::c_tier_active()) return sizes;  // sanitizer build: no C tier, nothing to skip
    for (int window_bits = 8; window_bits <= 15; ++window_bits) {
        fault::reset();
        z_stream z{};
        CHECK(deflateInit2(&z, Z_DEFAULT_COMPRESSION, Z_DEFLATED, window_bits, 8,
                           Z_DEFAULT_STRATEGY) == Z_OK);
        deflateEnd(&z);
        const fault::TierInfo t = fault::snapshot();
        CHECK(t.total == 5);  // state, window, prev, head, pending_buf
        if (t.total != 5) break;
        const std::pair<size_t, size_t> pair{t.size[1], t.size[2]};
        if (std::find(sizes.begin(), sizes.end(), pair) == sizes.end()) sizes.push_back(pair);
    }
    return sizes;
}

/* encode_png under allocator denial, over its FULL allocation sequence —
 * the C tier is ACTIVE here: the iCCP buffer and the result publication
 * (new tier), the vendored zlib's deflateInit2_ allocations, libpng's
 * write path (create structs, compression buffers, the destination
 * manager's growth reallocs — C tier). Every denial must map to the exact
 * OutOfMemory: new-tier bad_alloc, the deflate_state's Z_MEM_ERROR
 * (png_backend.cpp's deflateInit2 check), an in-deflate Z_MEM_ERROR, and
 * libpng's write-side denials (png_error over a "memory" message or a NULL
 * create — the write struct keeps libpng's default allocator). EXCEPT the
 * two calibrated vendored-crash allocations (window/prev, skipped and
 * named). Untagged and ICC-tagged alike; a retry on the same inputs
 * converges byte-identically. */
KODEC_FAULT_PROBE static void png_encode_allocation_matrix(const std::vector<uint8_t>& icc) {
    std::vector<std::pair<size_t, size_t>> window_prev;
    {
        ProbeStamp calibration("encode_png calibration");
        window_prev = deflate_window_prev_sizes();
    }
    const std::vector<uint8_t> pixels = noise_rgba(64, 64);
    const size_t stride = 256;
    const kodec::EncodeOptions options{90, 444, 0, 0, 6, 0, 75.0f};
    for (int variant = 0; variant < 2; ++variant) {
        ProbeStamp stamp(variant == 0 ? "encode_png untagged" : "encode_png icc");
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
        fault::reset();
        const kodec::EncodeResult m =
            kodec::encode(0, metadata, pixels.data(), pixels.size(), stride, options);
        const size_t total = fault::count();
        const fault::TierInfo tiers = fault::snapshot();
        CHECK(m.status == kodec::Status::Success && m.bytes == reference.bytes);
        CHECK(total > 0 && total <= kSweepCap);
        // Find the (window, prev) pairs in the measured sequence: each match
        // is a deflate cluster whose window/prev denial would crash the
        // vendored zlib (see the calibration). The match count is pinned —
        // libpng's IDAT cluster must appear in both variants, and the
        // tagged variant also carries its own iCCP cluster — so a drifted
        // zlib or libpng trips these CHECKs instead of crashing the sweep
        // below.
        std::vector<size_t> skipped;  // named-skip k's (1-based)
        size_t matches = 0;
        for (size_t i = 0; i + 1 < tiers.total; ++i) {
            for (const auto& pair : window_prev) {
                if (tiers.size[i] == pair.first && tiers.size[i + 1] == pair.second) {
                    skipped.push_back(i + 1);
                    skipped.push_back(i + 2);
                    ++matches;
                }
            }
        }
        // The pins hold only where the C tier exists (the sanitizer build
        // sweeps the new tier alone — no zlib allocations, nothing to skip).
        if (fault::c_tier_active()) CHECK(matches >= (variant == 0 ? 1u : 2u));
        for (size_t k = 1; k <= total; ++k) {
            if (std::find(skipped.begin(), skipped.end(), k) != skipped.end())
                continue;  // vendored-crash allocation — named at the print
            stamp.at(k);
            fault::arm(k);
            const kodec::EncodeResult r =
                kodec::encode(0, metadata, pixels.data(), pixels.size(), stride, options);
            fault::disarm();
            CHECK(r.status == kodec::Status::OutOfMemory);
            CHECK(r.bytes.empty());
            const kodec::EncodeResult retry =
                kodec::encode(0, metadata, pixels.data(), pixels.size(), stride, options);
            CHECK(retry.status == kodec::Status::Success && retry.bytes == reference.bytes);
        }
        std::printf("  encode_png(%s): k=1..%zu (new %zu, c %zu)", variant == 0 ? "untagged" : "icc",
                    total, tiers.new_tier, tiers.c_tier);
        if (!skipped.empty()) {
            std::printf("; skipped k={");
            for (size_t i = 0; i < skipped.size(); ++i) std::printf("%s%zu", i ? "," : "", skipped[i]);
            std::printf("} — vendored zlib deflate.c:484/:489 zmemzero before the NULL check");
        }
        std::printf("\n");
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
    ProbeStamp stamp("encode_jpeg");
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
    const fault::TierInfo tiers = fault::snapshot();
    CHECK(m.status == kodec::Status::Success && m.bytes == reference.bytes);
    CHECK(total > 0 && total <= kSweepCap);
    for (size_t k = 1; k <= total; ++k) {
        stamp.at(k);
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
    std::printf("  encode_jpeg: k=1..%zu (new %zu, c %zu)\n", total, tiers.new_tier, tiers.c_tier);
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
    ProbeStamp stamp("guards");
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
        ProbeStamp stamp("determinism");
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
    for (const char* name : {"images/jpeg.rgb.jpeg", "images/jpeg.progressive.jpeg"})
        streaming_settle_denial_is_transient((std::string(test_data) + "/" + name).c_str());
    eof_open_denial_is_sticky((std::string(test_data) + "/images/webp.lossy.webp").c_str(), true);
    eof_open_denial_is_sticky((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str(), false);
    eof_open_denial_is_sticky((std::string(test_data) + "/images/jpeg.progressive.jpeg").c_str(), false);
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/png.rgba.png").c_str(), false);
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str(), false);
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/jpeg.progressive.jpeg").c_str(), false);
    read_staging_denial_writes_nothing((std::string(test_data) + "/images/webp.lossy.webp").c_str(), true);
    scaled_and_region_read_denial_is_clean((std::string(test_data) + "/images/jpeg.rgb.jpeg").c_str());
    {
        ProbeStamp stamp("icc_from_png");
        png_encode_allocation_matrix(icc_from_png(test_data));
    }
    jpeg_encode_destination_growth_matrix();
    guards_survive_without_state(test_data);
    if (failures) std::printf("fault_injection: %d failure(s)\n", failures);
    else std::printf("fault_injection: OK\n");
    return failures ? 1 : 0;
}
