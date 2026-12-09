/* Shared allocation-fault core — extracted verbatim from
 * fault_injection_test.cpp so the C++ matrix and the libkodec_fault
 * variant (the JVM fault matrix) share ONE implementation. TEST-ONLY:
 * nothing here ships in libkodec; the variant is a separate binary.
 *
 * The model is "exhausted from allocation k onward" while armed (an
 * isolated failure would be absorbed by libjpeg's slop retry): arm(k)
 * counts and fails every allocation from the k-th on, disarm() restores
 * memory, count()/snapshot() measure a probe's allocation window.
 *
 * Two injection tiers:
 *   - operator new/delete (all C++17 variants): kodec's own C++ — the
 *     session layer and the engines' C++ wrappers.
 *   - malloc/calloc/realloc/free/posix_memalign/aligned_alloc (macOS,
 *     non-sanitizer EXECUTABLE builds only): the C allocators of libpng,
 *     zlib, libjpeg-turbo and libwebp. A shared-library variant never
 *     enables the C tier (KODEC_FAULT_DYLIB): under two-level symbol
 *     resolution a dylib-side malloc override would not see — and must
 *     not interpose — the engines' (or the host process's) allocators.
 *     The encoder session's OWN allocation calls are the exception: under
 *     KODEC_FAULT_SITES they rename onto this core's per-site allocators
 *     (site_alloc/site_realloc below), so they are counted and injectable
 *     in every fault build across the tiers they use, while the libraries'
 *     internal allocations stay invisible to a dylib exactly like the
 *     sanitizer build's.
 */
#ifndef KODEC_FAULT_CORE_H
#define KODEC_FAULT_CORE_H

#include <cstddef>
#include <cstdint>
#include <new>
#include <vector>

namespace fault {

enum Tier : uint8_t { NEW_TIER = 'N', C_TIER = 'C' };

void reset();      // count only, never fail
void arm(size_t k);  // count and fail from the k-th allocation on; 0 disarms
void disarm();
size_t count();
bool c_tier_active();

/* Per-allocation tier query (1-based): 1 = new tier, 0 = C tier, -1 = not
 * logged (0, or beyond the log cap). The JVM fault matrix uses it to hold
 * the tier discipline the C++ probes hold inline. */
int new_tier_at(size_t nth);

struct TierInfo {
    size_t total = 0, new_tier = 0, c_tier = 0;
    std::vector<uint8_t> tier;  // per allocation, [0, total)
    std::vector<size_t> size;
};

/* Snapshot of the last measured window (call right after a measurement pass;
 * later passes overwrite the log). */
TierInfo snapshot();

/* --- Per-site injection: the encoder's dedicated fault-variant sites. ---
 *
 * The global arm(k) above fails every allocation from the process-wide
 * k-th onward, so an arm index counts whatever the harness itself
 * allocates inside the measured window and cannot name the site it
 * denies. The encoder sweep (K5c) instead targets the encoder session's
 * OWN allocation sites precisely: under the KODEC_FAULT_SITES build
 * definition — the fault-matrix binary and the libkodec_fault variant,
 * never the shipping libkodec — kodec_encoder.cpp's allocation calls
 * rename onto site_alloc/site_realloc/site_new below, one id per site
 * (the armed-leaf machinery of plan 6's R2). A site denial fails that
 * site's allocations from its k-th occurrence on ("exhausted from site
 * k", the same model per site), while every other allocation stays real.
 *
 * TEST-ONLY: the ids, the name table and the counters live in the fault
 * core, which compiles into the fault builds alone; the shipping library
 * expands the rename macros to the plain allocator calls and carries no
 * fault symbol. The per-site counters are parallel bookkeeping — the
 * global counters and the tier log above keep their semantics (a denied
 * site allocation is counted at its site only, since no real allocation
 * happens). */
enum {
    kSiteEncSessionNew = 0,  /* new EncoderSession (kdc_encoder_new's shield) */
    kSiteEncPngAlloc,        /* encoder_png_malloc_fn: the libpng/zlib write path */
    kSiteEncIccpZalloc,      /* iccp_zalloc: the iCCP deflate's zlib allocations */
    kSiteEncIccpStaging,     /* build_iccp_in_leaf's session-owned staging */
    kSiteEncPngOut,          /* encoder_write_fn's pull-buffer growth realloc */
    kSiteEncJpegDestInit,    /* jpeg_dest_init's first destination block */
    kSiteEncJpegDestGrow,    /* jpeg_dest_empty's doubling reallocs */
    kSiteEncJpegRgbRow,      /* the composite policy's RGB staging row */
    kSiteEncWebpStaging,     /* webp_stage_rows' whole-frame staging reallocs */
    kSiteEncWebpOut,         /* the WebP writer's out growth realloc */
    kSiteCount_
};

extern const char* const kSiteNames[kSiteCount_];

void sites_reset();              // zero every per-site counter, disarm
void site_arm(int site, size_t k);  // count and fail that site from its k-th on (resets its counter)
void site_disarm();              // disarm every site; the counters keep counting
size_t site_count(int site);     // allocations attempted at that site since its last arm/reset
const char* site_name(int site);

/* Counts one attempt at the site and answers whether it is denied (the
 * site armed at its k-th occurrence or beyond). The site's own callers
 * (site_alloc/site_realloc/site_new, and nothing else) build on this. */
bool site_denied(int site);

void* site_alloc(int site, size_t n, Tier tier);          // tier is the underlying one
void* site_realloc(int site, void* p, size_t n, Tier tier);

/* The session-object site: a denial throws bad_alloc — exactly the
 * exception the shipping `new EncoderSession` would raise inside
 * kdc_encoder_new's try shield, so the NULL-answer contract is unchanged;
 * a live arm reaches operator new (counted in the global new tier). */
template <class T>
T* site_new(int site) {
    if (site_denied(site)) throw std::bad_alloc();
    return new T;
}

}  // namespace fault

#endif /* KODEC_FAULT_CORE_H */
