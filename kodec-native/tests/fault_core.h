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
 *     The variant therefore sweeps kodec's own new tier only, exactly
 *     like the sanitizer build of the C++ matrix.
 */
#ifndef KODEC_FAULT_CORE_H
#define KODEC_FAULT_CORE_H

#include <cstddef>
#include <cstdint>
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

}  // namespace fault

#endif /* KODEC_FAULT_CORE_H */
