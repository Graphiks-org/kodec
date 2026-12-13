package org.graphiks.kodec.internal.engines

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The shared integer sample-size walk ([Resampler.computeSampleSize]) against
 * the float32 recipe it ports: the predecessor's sample-size selection
 * (SkAndroidCodec.cpp:212-228) as measured and byte-verified against the
 * predecessor during Phase B (the binding's compositor implements it as the
 * sampled stage — the walk continue-while-not-smaller over the rounded sizes
 * `max(1, Math.round(dim / k))`, the exact-fit shortcuts, the identity).
 *
 * The float32 reference below is the TEST-side oracle — the no-float discipline
 * binds the production code, and the test port is the recipe verbatim. The
 * sweeps assert the integer walk equals the float32 recipe on the returned
 * sample size AND on the decoded dimensions ([Resampler.sampledSize]) —
 * 0 mismatches over the full small domain (~211M requests, the Phase B
 * precedent) plus a deterministic spread across the engines' whole dimension
 * envelope. The measured pins close the loop with the Phase B values.
 */
class ResamplerWalkTest {

    // ── the float32 oracle (the recipe verbatim) ────────────────────────────

    /** The recipe's rounded size: `max(1, Math.round(dim / k))` in float32. */
    private fun roundedFloat(dim: Int, sampleSize: Int): Int =
        maxOf(1, Math.round(dim.toFloat() / sampleSize))

    /** The recipe's walk, structure-faithful to the verified sampled stage:
     *  returns the sample size; the decoded dimensions are the rounded sizes
     *  at that sample size (every recipe branch decodes at exactly that). */
    private fun computeSampleSizeFloat(srcWidth: Int, srcHeight: Int, targetWidth: Int, targetHeight: Int): Int {
        val targetW = maxOf(targetWidth, 1)
        val targetH = maxOf(targetHeight, 1)
        var sampleSize = minOf(srcWidth / targetW, srcHeight / targetH)
        var computedW = roundedFloat(srcWidth, sampleSize)
        var computedH = roundedFloat(srcHeight, sampleSize)
        if (computedW == targetW && computedH == targetH) return sampleSize
        if ((computedW == srcWidth && computedH == srcHeight) || sampleSize == 1) return 1
        if (computedW > targetW && computedH > targetH) {
            while (true) {
                val smallerW = roundedFloat(srcWidth, sampleSize + 1)
                val smallerH = roundedFloat(srcHeight, sampleSize + 1)
                if (smallerW == targetW && smallerH == targetH) return sampleSize + 1
                if ((smallerW == computedW && smallerH == computedH) || smallerW < targetW || smallerH < targetH) {
                    return sampleSize
                }
                sampleSize++
                computedW = smallerW
                computedH = smallerH
            }
        }
        if (computedW >= targetW && computedH >= targetH) return sampleSize
        while (sampleSize > 2) {
            val biggerW = roundedFloat(srcWidth, sampleSize - 1)
            val biggerH = roundedFloat(srcHeight, sampleSize - 1)
            if ((biggerW == targetW && biggerH == targetH) || (biggerW >= targetW && biggerH >= targetH)) {
                return sampleSize - 1
            }
            sampleSize--
        }
        return 1
    }

    /** One arbitration request: the integer walk vs the float32 recipe, the
     *  sample size AND the decoded dimensions. Returns a mismatch description
     *  or null. */
    private fun arbitrate(srcWidth: Int, srcHeight: Int, targetWidth: Int, targetHeight: Int): String? {
        val intN = Resampler.computeSampleSize(srcWidth, srcHeight, targetWidth, targetHeight)
        val floatN = computeSampleSizeFloat(srcWidth, srcHeight, targetWidth, targetHeight)
        if (intN != floatN) {
            return "n mismatch at src ${srcWidth}x$srcHeight target ${targetWidth}x$targetHeight: int $intN vs float32 $floatN"
        }
        val intDims = Resampler.sampledSize(srcWidth, srcHeight, intN)
        val floatW = roundedFloat(srcWidth, floatN)
        val floatH = roundedFloat(srcHeight, floatN)
        if (intDims.first != floatW || intDims.second != floatH) {
            return "decode mismatch at src ${srcWidth}x$srcHeight target ${targetWidth}x$targetHeight: " +
                "int ${intDims.first}x${intDims.second} vs float32 ${floatW}x$floatH"
        }
        return null
    }

    // ── the property sweep ──────────────────────────────────────────────────

    @Test
    fun theWalkMatchesTheFloat32RecipeOverTheFullSmallDomain() {
        // Every source up to 170×170 against every target inside it: 14535² =
        // 211 266 225 requests — the Phase B sweep's scale (~210M).
        var requests = 0L
        var mismatches = 0
        for (srcWidth in 1..170) {
            for (srcHeight in 1..170) {
                for (targetWidth in 1..srcWidth) {
                    for (targetHeight in 1..srcHeight) {
                        requests++
                        val mismatch = arbitrate(srcWidth, srcHeight, targetWidth, targetHeight)
                        if (mismatch != null) {
                            if (mismatches == 0) println("FIRST: $mismatch")
                            mismatches++
                        }
                    }
                }
            }
        }
        assertEquals(211_266_225L, requests, "the sweep domain must stay whole")
        assertEquals(0, mismatches, "the integer walk must equal the float32 recipe over the whole domain")
    }

    @Test
    fun theWalkMatchesTheFloat32RecipeAcrossTheDimensionEnvelope() {
        // The engines' dimension envelope runs far past the small domain; the
        // float32-vs-integer equivalence is a magnitude question, so the walk
        // is re-arbitrated on a deterministic spread of source sizes up to the
        // envelope's edge, each against a target grid mixing exact divisors,
        // near misses and tiny targets.
        val dims = buildList {
            for (d in 1..64) add(d)
            for (k in 7..16) { add((1 shl k) - 1); add(1 shl k); add((1 shl k) + 1) }
            for (d in 65528..65535) add(d)
            var d = 251
            while (d <= 65535) { add(d); d += 251 }
            var e = 101
            while (e <= 65535) { add(e); e += 101 }
        }.distinct().sorted()
        var requests = 0L
        var mismatches = 0
        for (srcWidth in dims) {
            for (srcHeight in dims) {
                // The target grid: for small sources every target (the small
                // domain already owns that), for large ones a fixed spread.
                val widths = if (srcWidth <= 64) (1..srcWidth).toList() else targetSpread(srcWidth)
                val heights = if (srcHeight <= 64) (1..srcHeight).toList() else targetSpread(srcHeight)
                for (targetWidth in widths) {
                    for (targetHeight in heights) {
                        requests++
                        val mismatch = arbitrate(srcWidth, srcHeight, targetWidth, targetHeight)
                        if (mismatch != null) {
                            if (mismatches == 0) println("FIRST: $mismatch")
                            mismatches++
                        }
                    }
                }
            }
        }
        // The built domain is ~1.37 billion requests; lock the billion scale
        // (a silently shrunk spread must fail).
        assertTrue(requests >= 1_000_000_000L, "the envelope spread must cover the billion-request scale, got $requests")
        assertEquals(0, mismatches, "the integer walk must equal the float32 recipe across the envelope")
    }

    /** A deterministic target grid for a large source axis. */
    private fun targetSpread(src: Int): List<Int> = buildList {
        add(1); add(2); add(3); add(7)
        for (j in 1..32) add((src * j + 31) / 32)
        add(src - 1); add(src)
    }.distinct().filter { it in 1..src }

    @Test
    fun theRoundedDimensionMatchesFloat32AcrossTheEnvelope() {
        // The rounding primitive itself: the exact-equivalence envelope claim
        // (dims < 2^23) exercised at every magnitude the engines serve. Small
        // dimensions get every divisor; large ones get the low divisors plus a
        // stride across the saturating range.
        val dims = buildList {
            for (d in 1..2048) add(d)
            for (k in 12..16) for (e in -3..3) add((1 shl k) + e)
            var d = 2051
            while (d <= 65535) { add(d); d += 13 }
            for (e in 65528..65535) add(e)
        }.distinct().filter { it in 1..65535 }
        var requests = 0L
        var mismatches = 0
        for (dim in dims) {
            val lowLimit = if (dim <= 2048) 2 * dim else 512
            for (sampleSize in 1..lowLimit) {
                requests++
                val intR = roundedReferenceInt(dim, sampleSize)
                val floatR = roundedFloat(dim, sampleSize)
                if (intR != floatR) {
                    if (mismatches == 0) println("FIRST: round mismatch at dim $dim n $sampleSize: int $intR vs float32 $floatR")
                    mismatches++
                }
            }
            if (dim > 2048) {
                var sampleSize = 513
                while (sampleSize <= 2 * dim) {
                    requests++
                    val intR = roundedReferenceInt(dim, sampleSize)
                    val floatR = roundedFloat(dim, sampleSize)
                    if (intR != floatR) {
                        if (mismatches == 0) println("FIRST: round mismatch at dim $dim n $sampleSize: int $intR vs float32 $floatR")
                        mismatches++
                    }
                    sampleSize += 17
                }
            }
        }
        assertTrue(requests >= 10_000_000L, "the rounding sweep must stay substantial, got $requests")
        assertEquals(0, mismatches, "the integer rounding must equal the float32 rounding across the envelope")
    }

    /** The integer rounding re-derived here independently (the same arithmetic
     *  the production primitive must equal — a transcription, not a call, so a
     *  production-side regression cannot hide behind a shared helper). */
    private fun roundedReferenceInt(dim: Int, sampleSize: Int): Int {
        val quotient = dim / sampleSize
        val remainder = dim - quotient * sampleSize
        return maxOf(1, if (remainder * 2 >= sampleSize) quotient + 1 else quotient)
    }

    // ── the measured pins (Phase B) ─────────────────────────────────────────

    @Test
    fun flightAnimToward27x19DecodesAt27x20() {
        // The measured Phase B value: the walk continues past the 29×22 start
        // (a dimension equal to the target does not stop it) and stops before
        // dropping under the target — decode 27×20, the target reached by the
        // final linear stretch 20→19 downstream.
        val sampleSize = Resampler.computeSampleSize(320, 240, 27, 19)
        assertEquals(12, sampleSize, "flightAnim must walk from the 29×22 start to the divisor 12")
        assertEquals(Pair(27, 20), Resampler.sampledSize(320, 240, sampleSize), "the decode size is 27×20, not the target")
        assertEquals(Pair(29, 22), Resampler.sampledSize(320, 240, 11), "the naive first stop (divisor 11) is 29×22 — what the walk avoids")
    }

    @Test
    fun test640x479Toward320x239DecodesAt320x240() {
        // The measured Phase B value: the rounded height 479/2 → 240 (the
        // target 239 fits under it).
        val sampleSize = Resampler.computeSampleSize(640, 479, 320, 239)
        assertEquals(2, sampleSize)
        assertEquals(Pair(320, 240), Resampler.sampledSize(640, 479, sampleSize), "the decode size is 320×240")
    }

    @Test
    fun targetAtOrAboveTheSourceIsTheIdentity() {
        assertEquals(1, Resampler.computeSampleSize(100, 80, 100, 80), "the equal target is the identity")
        assertEquals(1, Resampler.computeSampleSize(100, 80, 200, 40), "a target above the source on one axis is the identity")
        assertEquals(1, Resampler.computeSampleSize(100, 80, 1, 200), "a target above the source on the other axis is the identity")
        assertEquals(Pair(100, 80), Resampler.sampledSize(100, 80, 1), "the identity decodes at the encoded size")
    }

    @Test
    fun aTargetTheWalkCannotReachWithoutGoingUnderStaysTheIdentity() {
        // 640×479 toward 320×240: the divisor 479/240 truncates to 1 — the walk
        // refuses to decode at 320×239 (under the target's height); the decode
        // stays 640×479 (the contract the session reports via outputSize).
        assertEquals(1, Resampler.computeSampleSize(640, 479, 320, 240))
        assertEquals(Pair(640, 479), Resampler.sampledSize(640, 479, 1))
    }

    @Test
    fun theExactFitStopsTheWalkAtTheTarget() {
        // 100×80 toward 25×27: the start divisor 4 decodes 50×40 (strictly
        // bigger), divisor 3 decodes 33×27 — the exact fit, one step down.
        assertEquals(3, Resampler.computeSampleSize(100, 80, 25, 27))
        assertEquals(Pair(33, 27), Resampler.sampledSize(100, 80, 3))
    }

    @Test
    fun oneDimensionEqualOneBiggerIsAsCloseAsPossible() {
        // 100×80 toward 49×40: the start divisor 2 decodes 50×40 — the width is
        // above, the height equal; no tighter divisor keeps both axes up.
        assertEquals(2, Resampler.computeSampleSize(100, 80, 49, 40))
        assertEquals(Pair(50, 40), Resampler.sampledSize(100, 80, 2))
    }

    @Test
    fun theWalkTakesPositiveDimensionsAndStaysTotalOnBadInput() {
        // The contract: the walk expects positive dims (the target ≤ 0 is the
        // caller's validation, refused at option construction upstream — Task 2);
        // the predecessor's bad-input clamp keeps the walk total regardless.
        for (bad in listOf(0, -1, -17)) {
            val sampleSize = Resampler.computeSampleSize(100, 80, bad, bad)
            assertTrue(sampleSize in 1..100, "the walk stays total on target $bad, got $sampleSize")
            val dims = Resampler.sampledSize(100, 80, sampleSize)
            assertTrue(dims.first in 1..100 && dims.second in 1..80, "the decode stays in bounds on target $bad")
        }
    }
}
