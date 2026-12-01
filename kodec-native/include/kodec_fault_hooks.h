/* TEST-ONLY allocation-fault hooks of the libkodec_fault variant.
 *
 * These entry points exist exclusively for the JVM fault matrix
 * (kodec/src/jvmTest/.../KodecFaultMatrixTest.kt): they expose the same
 * exhausted-from-k injection model the C++ matrix drives through namespace
 * fault (see tests/fault_core.h). They are NOT part of the kodec public C
 * API — kodec.h is frozen and untouched — and they leave the binary only in
 * the libkodec_fault test variant, never in the shipping libkodec
 * (config/exported_symbols_fault.txt is the variant's own allowlist).
 *
 * Model: arm(k) fails EVERY allocation from the k-th onward while armed
 * ("exhausted from site k"); disarm() restores memory so the recovery call
 * runs unfaulted; count() is the allocation count since the last arm/reset
 * (the probe window); new_tier_at(nth) reports the measured tier of the
 * nth allocation (1 = kodec's own C++ new tier, 0 = C tier, -1 = not
 * logged) — in the dylib variant only the new tier exists.
 */
#ifndef KODEC_FAULT_HOOKS_H
#define KODEC_FAULT_HOOKS_H

#include <stddef.h>

#include "kodec.h"  /* KODEC_API — visibility only; the API surface is unchanged */

#ifdef __cplusplus
extern "C" {
#endif

KODEC_API void kdc_fault_reset(void);
KODEC_API void kdc_fault_arm(size_t k);
KODEC_API void kdc_fault_disarm(void);
KODEC_API size_t kdc_fault_count(void);
KODEC_API int kdc_fault_new_tier_at(size_t nth);

#ifdef __cplusplus
}  // extern "C"
#endif

#endif /* KODEC_FAULT_HOOKS_H */
