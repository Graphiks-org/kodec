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

/* The inverse: the unique output index i with phase_coord(i, n, src_dim) ==
 * c, or −1 when the source coordinate c sits off the phase grid (the APNG
 * fdAT mapping §4.5: a rect row/column contributes exactly when its canvas
 * coordinate is a grid coordinate, and its kept pixels land at (dx, dy)).
 * Domain: c is a CANVAS coordinate — 0 <= c < src_dim (the fcTL geometry
 * validation guarantees the rect inside the canvas, so every rect
 * row/column lands in this domain); anything outside it is off-domain and
 * returns −1 like any off-grid coordinate (a caller passing an
 * out-of-canvas entry gets "no grid row", never a wrapped index).
 * Uniqueness: phase_coord is strictly increasing until the single tail
 * clamp (two kept rows colliding on the clamped edge needs n <= 1), so for
 * n >= 2 at most one i maps to c — the unclamped rows hit the modular test,
 * the clamped tail is the rounded size's last index. Both branches agree
 * when the tail coordinate is also modular (the index they return is the
 * same outH−1). Integer arithmetic only; n >= 2 required (n < 2 has no
 * grid). */
inline int32_t phase_inverse(int32_t c, int32_t n, int32_t src_dim) {
    if (c < 0 || c >= src_dim) return -1;  // off-domain: not a canvas coordinate
    const int32_t half = n / 2;
    const int32_t out = rounded_dim(src_dim, n);
    if (c >= half && (c - half) % n == 0) {
        const int32_t i = (c - half) / n;
        return i < out ? i : -1;
    }
    const int32_t last = out - 1;  // the tail clamp candidate
    return last >= 0 && phase_coord(last, n, src_dim) == c ? last : -1;
}

}  // namespace kodec
