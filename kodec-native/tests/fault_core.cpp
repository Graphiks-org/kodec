/* Allocation-fault core implementation — extracted verbatim from
 * fault_injection_test.cpp (the probes' commentary lives there). TEST-ONLY.
 *
 * This translation unit carries the process-wide operator new/delete family
 * and — in executable builds on macOS — the C-tier malloc family, so every
 * binary that compiles it (the fault_injection_test executable, the
 * libkodec_fault shared variant) counts kodec's own allocations. The
 * kdc_fault_* C-ABI hooks (include/kodec_fault_hooks.h) expose the same
 * namespace to the JVM fault matrix.
 */
#include "fault_core.h"

#include "kodec_fault_hooks.h"  /* KODEC_API: the hook definitions must override
                                 * the project-wide hidden visibility preset */

#include <cerrno>
#include <cstdlib>
#include <new>

#if defined(__APPLE__)
#include <malloc/malloc.h>
#endif

#if defined(__SANITIZE_ADDRESS__)
#define KODEC_FAULT_ASAN 1
#elif defined(__has_feature)
#if __has_feature(address_sanitizer)
#define KODEC_FAULT_ASAN 1
#endif
#endif

/* A shared-library variant (KODEC_FAULT_DYLIB) never interposes the C tier:
 * under two-level symbol resolution its malloc override would not see the
 * engines' allocations, and a dylib-wide malloc interposition would be
 * unsafe next to the host process's own allocator. */
#if defined(KODEC_FAULT_ASAN) || !defined(__APPLE__) || defined(KODEC_FAULT_DYLIB)
#define KODEC_FAULT_MALLOC_TIER 0
#else
#define KODEC_FAULT_MALLOC_TIER 1
#endif

#include <atomic>

namespace fault {

std::atomic<size_t> g_count{0};
std::atomic<size_t> g_fault_at{0};  // 0: disarmed

void reset() {
    g_fault_at.store(0, std::memory_order_relaxed);
    g_count.store(0, std::memory_order_relaxed);
}
void arm(size_t k) {
    g_count.store(0, std::memory_order_relaxed);
    g_fault_at.store(k, std::memory_order_relaxed);
}
void disarm() { g_fault_at.store(0, std::memory_order_relaxed); }
size_t count() { return g_count.load(std::memory_order_relaxed); }
bool c_tier_active() { return KODEC_FAULT_MALLOC_TIER != 0; }

/* Underlying allocators. macOS executable builds: the malloc-zone API — no
 * bootstrap problem (no dlsym), and free() dispatches on the pointer's own
 * zone. Otherwise: plain libc — under ASan the calls interpose into the
 * runtime's allocator and stay tracked; in the dylib variant they are the
 * plain forwarders the ruling prescribes. */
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
#if defined(_MSC_VER)
/* MSVC has no posix_memalign. The aligned allocations round a malloc base up
 * and register both addresses in a small registry, so the shared real_free
 * frees the exact base (the probes are single-threaded and bounded by the
 * same cap as the log; macOS/Linux keep posix_memalign + plain free). */
constexpr size_t kAlignedRegistryCap = 4096;  // == the log cap
void* g_aligned_ptr[kAlignedRegistryCap];
void* g_aligned_base[kAlignedRegistryCap];
size_t g_aligned_count = 0;
void* real_memalign(size_t align, size_t n) {
    if (g_aligned_count == kAlignedRegistryCap) return nullptr;  // never reached here
    void* base = std::malloc(n + align);
    if (!base) return nullptr;
    uintptr_t address = (reinterpret_cast<uintptr_t>(base) + align - 1) & ~(uintptr_t)(align - 1);
    void* aligned = reinterpret_cast<void*>(address);
    g_aligned_ptr[g_aligned_count] = aligned;
    g_aligned_base[g_aligned_count] = base;
    ++g_aligned_count;
    return aligned;
}
void real_free(void* p) {
    for (size_t i = 0; i < g_aligned_count; ++i) {
        if (g_aligned_ptr[i] == p) {
            std::free(g_aligned_base[i]);
            g_aligned_ptr[i] = g_aligned_ptr[g_aligned_count - 1];
            g_aligned_base[i] = g_aligned_base[g_aligned_count - 1];
            --g_aligned_count;
            return;
        }
    }
    std::free(p);
}
#else
void real_free(void* p) { std::free(p); }
void* real_memalign(size_t align, size_t n) {
    void* p = nullptr;
    return posix_memalign(&p, align, n) == 0 ? p : nullptr;
}
#endif
#endif

/* The measurement log (the tier discipline): tier and size per counted
 * allocation, in call order. Plain arrays — the probes are single-
 * threaded; the atomics above carry the cross-pass state. */
const size_t kLogCap = 4096;  // 4x the sweep cap
Tier g_tier_log[kLogCap];
size_t g_size_log[kLogCap];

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

int new_tier_at(size_t nth) {
    if (nth == 0 || nth > kLogCap) return -1;
    return g_tier_log[nth - 1] == NEW_TIER ? 1 : 0;
}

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

/* --- Per-site injection (the encoder sweep's dedicated sites). ---
 *
 * Plain fixed arrays: the probes are single-threaded and the ids are the
 * compile-time enum above, so the bookkeeping must never allocate (a
 * counting side effect that allocated would be counted by the very
 * machinery it serves). A denied site allocation happens at its site only
 * — no real allocation is attempted, so the global counters (and the
 * decode probes' windows) are untouched by the site mechanism. */

const char* const kSiteNames[kSiteCount_] = {
    "enc-session-new", "enc-png-alloc", "enc-iccp-zalloc", "enc-iccp-staging",
    "enc-png-out", "enc-jpeg-dest-init", "enc-jpeg-dest-grow", "enc-jpeg-rgb-row",
    "enc-webp-staging", "enc-webp-out",
};

size_t g_site_count[kSiteCount_] = {};
size_t g_site_fault_at[kSiteCount_] = {};  // per site, 0: disarmed

void sites_reset() {
    for (int i = 0; i < kSiteCount_; ++i) { g_site_count[i] = 0; g_site_fault_at[i] = 0; }
}
void site_arm(int site, size_t k) {
    g_site_count[site] = 0;
    g_site_fault_at[site] = k;
}
void site_disarm() {
    for (int i = 0; i < kSiteCount_; ++i) g_site_fault_at[i] = 0;
}
size_t site_count(int site) { return g_site_count[site]; }
const char* site_name(int site) { return kSiteNames[site]; }

bool site_denied(int site) {
    const size_t nth = ++g_site_count[site];
    const size_t at = g_site_fault_at[site];
    return at != 0 && nth >= at;
}

void* site_alloc(int site, size_t n, Tier tier) {
    if (site_denied(site)) return nullptr;
    return alloc(n, tier);
}
void* site_realloc(int site, void* p, size_t n, Tier tier) {
    if (site_denied(site)) return nullptr;
    return realloc(p, n, tier);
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

// --- C-ABI hooks of the libkodec_fault variant (kodec_fault_hooks.h). ---

extern "C" {
void kdc_fault_reset(void) { fault::reset(); }
void kdc_fault_arm(size_t k) { fault::arm(k); }
void kdc_fault_disarm(void) { fault::disarm(); }
size_t kdc_fault_count(void) { return fault::count(); }
int kdc_fault_new_tier_at(size_t nth) { return fault::new_tier_at(nth); }
}  // extern "C"
