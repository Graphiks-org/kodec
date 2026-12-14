#pragma once

/* The sampled grid — the shared integer formulas of the row-skip decode
 * (the row-skip plan §5.2): the C surface (kdc_output.sample_size), the
 * session's configure geometry and the PngStream row-skip all compute the
 * SAME grid the Kotlin gather (Resampler.roundedDimension,
 * SampledDecode.phaseCoord) arbitrates. One definition instead of copies
 * kept identical by hand; the equivalence tests hold the independent
 * reference port against these. Integer arithmetic only: int64
 * intermediates, no floating point. */

#include <cstdint>

namespace kodec {

/* max(1, round-half-up(dim / n)) — identical to Resampler.roundedDimension
 * for every dim >= 0, n >= 1: half-up ⇔ remainder >= n − remainder ⇔ the
 * (dim + n/2) / n numerator form (the design §5.2 carries the proof). */
inline int32_t rounded_dim(int32_t dim, int32_t n) {
    if (n < 1) return dim;
    const int64_t rounded = (int64_t(dim) + n / 2) / n;
    return static_cast<int32_t>(rounded > 0 ? rounded : 1);
}

/* The source coordinate output index i gathers at divisor n:
 * i·n + n/2 clamped to src_dim − 1 (the walk's rounded size can index one
 * past the source; the tail gathers the edge pixel) — the Kotlin
 * phaseCoord verbatim. */
inline int32_t phase_coord(int32_t i, int32_t n, int32_t src_dim) {
    const int64_t raw = int64_t(i) * n + n / 2;
    const int64_t last = int64_t(src_dim) - 1;
    return static_cast<int32_t>(raw < last ? raw : last);
}

}  // namespace kodec
