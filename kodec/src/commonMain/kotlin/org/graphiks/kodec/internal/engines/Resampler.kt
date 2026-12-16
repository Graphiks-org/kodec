package org.graphiks.kodec.internal.engines

import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageSize
import org.graphiks.kodec.IntRect

/**
 * The T7 integration point: wraps [engine] when the options demand exact sizing
 * or cropping; the bare engine otherwise (no options = a pure pass-through
 * delegation, zero extra memory).
 */
internal fun maybeResampled(
    engine: ImageEngine,
    target: ImageSize?,
    crop: IntRect?,
): ImageEngine = if (target == null && crop == null) {
    engine
} else {
    ResampledEngine(engine, target, crop)
}

/**
 * The fixed-point resampler for the Kotlin engines (design §9): exact target sizes
 * and regions for WBMP/BMP/ICO/GIF, with the SAME public contract as the native
 * path (plan 4's `choose_scale`/output-space cut discipline, mirrored in
 * `PublicSessionAdapter.geometry`).
 *
 * **The algorithm** (the public documentation duty, design §9 — this KDoc is the
 * source for the plan-7 docs):
 *
 * 1. **No engine upscales**: the requested target clamps to the encoded size
 *    first; a target equal to the encoded size (or larger) decodes at 1/1.
 * 2. **Scale selection**: the candidate scales are the N/8 fractions, N = 8..1 —
 *    the same grid as libjpeg-turbo's N/8 decimation. The scaled dimensions are
 *    `ceil(encoded * N / 8)` (the `jdiv_round_up` formula, identical to
 *    `choose_scale`). A candidate is usable when its output CONTAINS the clamped
 *    target in both axes; the chosen scale is the one with the LEAST SCALED
 *    EXCESS (`scaledW·scaledH − targetW·targetH`, computed in Long), ties prefer
 *    the FINER scale of the tying pair (larger N first in the scan — a larger N
 *    decimates less). A full-size target stays the identity (N = 8). A target
 *    smaller than the 1/8 output is still exact: the 1/8 scale is delivered and
 *    cropped, never refused.
 * 3. **Resampling**: a fixed-point box filter, exact integer arithmetic, no
 *    floating point anywhere. The output pixel x covers the source window
 *    `[x·8, (x+1)·8)` in eighth-of-pixel units; the source pixel p covers
 *    `[p·N, (p+1)·N)` in the same units — both integers, so every overlap
 *    weight is an exact integer and the weights of one axis sum to 8. The 2-D
 *    result is the separable product of the axis weights (the total weight 64),
 *    evaluated as two exact passes: a horizontal sum (no division), then the
 *    vertical division by 64 — one rounding for the whole 2-D filter, and it
 *    TRUNCATES toward zero (the floor: 50 % alpha → 127, not 128).
 *    **Edges**: windows extending past the image are DROPPED from the average
 *    (not edge-replicated): the alpha's divisor is the IN-IMAGE weight coverage
 *    `coveredX·coveredY` (64 only for interior windows), so a 1-row source
 *    downscaled 3/8 stays fully opaque instead of diluting toward transparent.
 * 4. **Alpha** (the coverage rule): the alpha channel is box-averaged like any
 *    channel; the color channels are averaged ALPHA-WEIGHTED (premultiplied
 *    space): `A = Σ(a·w)/Σw`, `C = Σ(c·a·w)/Σ(a·w)`, all-transparent → black.
 *    For GIF's binary transparency this is exactly the coverage rule: a box with
 *    3 opaque and 1 transparent pixels yields the opaque pixels' color at
 *    alpha 191 (3/4 coverage) — no intermediate alpha tint is invented, no
 *    transparent black bleeds into the color. Both divisions (the alpha and the
 *    color) TRUNCATE toward zero (the floor for these non-negative operands):
 *    a 50 % box of 255/0 alpha gives 127, not 128.
 * 5. **Region**: the sizing cut (centered: floor of half the scaled excess per
 *    axis) reaches the exact target; the user crop then selects a rect OF the
 *    target (target coordinates), applied after the cut — the same composition
 *    order as the native path. Without a target, a crop is an encoded-space rect.
 *
 * All arithmetic is integer (the weights and sums fit comfortably in Int/Long);
 * a grep for float/double in this package finds no pixel-path floating point.
 */
internal object Resampler {

    /**
     * Chooses the N/8 scale per the discipline above: the fraction whose output
     * most closely CONTAINS the clamped target (least scaled-excess, ties prefer
     * the FINER scale — larger N decimates less), 8 = identity. The same loop shape as the JPEG branch of
     * the native-mirrored selection.
     */
    internal fun chooseScale(srcWidth: Int, srcHeight: Int, targetWidth: Int, targetHeight: Int): Int {
        val tw = targetWidth.coerceAtMost(srcWidth)
        val th = targetHeight.coerceAtMost(srcHeight)
        var bestN = 8
        var bestWaste = Long.MAX_VALUE
        var n = 8
        while (n >= 1) {
            val w = (srcWidth.toLong() * n + 7) / 8
            val h = (srcHeight.toLong() * n + 7) / 8
            if (w >= tw && h >= th) {
                val waste = w * h - tw.toLong() * th
                if (waste < bestWaste) {
                    bestWaste = waste
                    bestN = n
                }
            }
            n--
        }
        return bestN
    }

    /** The scaled dimensions for the chosen N (the `jdiv_round_up` formula). */
    internal fun scaledSize(srcWidth: Int, srcHeight: Int, n: Int): Pair<Int, Int> =
        Pair(((srcWidth.toLong() * n + 7) / 8).toInt(), ((srcHeight.toLong() * n + 7) / 8).toInt())

    /**
     * The sampled-decode walk (the shared integer port of the predecessor's
     * sample-size selection, SkAndroidCodec.cpp:212-228 — measured and
     * byte-verified against the predecessor as the binding's float32 recipe,
     * then swept integer-vs-float32 over the bounded domain, see
     * ResamplerWalkTest): the sample size n (an integer DIVISOR, 1 = the
     * identity) whose rounded decoded size `round(dim / n)` most closely
     * contains the target without dropping under it on either axis.
     *
     * **The walk**: it starts at `n = min(srcWidth/targetWidth,
     * srcHeight/targetHeight)` and steps n upward while the next rounded size
     * is NOT smaller than the target on BOTH axes — a dimension equal to the
     * target does not stop it (flightAnim 320×240 toward 27×19 walks past
     * 29×22 and decodes at 27×20); it stops at the first size that would go
     * under ("cannot get any smaller without being smaller than desired").
     * An exact hit decodes at the target; a size already too small at the
     * start walks back toward 1/1; short of a fit the identity (n = 1) is the
     * answer. The walk NEVER upscales: a target at or above the source is the
     * identity, and a target the walk cannot reach without going under stays
     * the identity too (640×479 toward 320×240 decodes 640×479, not 320×240 —
     * the divisor 479/240 truncates to 1).
     *
     * The decoded dimensions are [sampledSize] of the answer — never assume
     * they equal the target (see the pins above). This is the decoder's divisor
     * family (n = 1..min(src)), a different parameterization from the N/8
     * fractions of [chooseScale] (the JPEG route keeps the fractions; the
     * sampled routes take this walk).
     *
     * **The contract**: positive dimensions (the predecessor clamps a
     * non-positive target to 1 — mirrored here — but kodec validates the
     * target at option construction upstream, so the walk expects positive
     * dims). All arithmetic is integer; the rounding is round-half-up, the
     * exact equivalent of the recipe's float32 `Math.round(dim / n)` inside
     * the engines' dimension envelope (dims < 2^23 — the float32 quotient of
     * two such integers cannot cross a half-integer boundary).
     */
    internal fun computeSampleSize(srcWidth: Int, srcHeight: Int, targetWidth: Int, targetHeight: Int): Int {
        if (targetWidth == srcWidth && targetHeight == srcHeight) return 1
        if (srcWidth < targetWidth || srcHeight < targetHeight) return 1 // no engine upscales
        // The target ≤ 0 is the caller's validation (refused upstream); the
        // walk mirrors the predecessor's bad-input clamp to stay total.
        val targetW = maxOf(targetWidth, 1)
        val targetH = maxOf(targetHeight, 1)
        var sampleSize = minOf(srcWidth / targetW, srcHeight / targetH)
        var computedW = roundedDimension(srcWidth, sampleSize)
        var computedH = roundedDimension(srcHeight, sampleSize)
        if (computedW == targetW && computedH == targetH) return sampleSize // the exact fit
        if ((computedW == srcWidth && computedH == srcHeight) || sampleSize == 1) return 1 // cannot downscale
        if (computedW > targetW && computedH > targetH) {
            // Strictly bigger: seek a tighter fit. Continue while the next
            // rounded size stays NOT smaller than the target on both axes;
            // stop at the saturation (the rounding stopped moving) or the first
            // size that would drop under the target.
            while (true) {
                val smallerW = roundedDimension(srcWidth, sampleSize + 1)
                val smallerH = roundedDimension(srcHeight, sampleSize + 1)
                if (smallerW == targetW && smallerH == targetH) return sampleSize + 1 // the exact fit, one step down
                if ((smallerW == computedW && smallerH == computedH) || smallerW < targetW || smallerH < targetH) {
                    return sampleSize
                }
                sampleSize++
                computedW = smallerW
                computedH = smallerH
            }
        }
        if (computedW >= targetW && computedH >= targetH) return sampleSize // one equal, one bigger: as close as possible
        // The initial size is already too small: walk back toward 1/1 until the
        // target fits again; short of that the identity is the closest.
        while (sampleSize > 2) {
            val biggerW = roundedDimension(srcWidth, sampleSize - 1)
            val biggerH = roundedDimension(srcHeight, sampleSize - 1)
            if ((biggerW == targetW && biggerH == targetH) || (biggerW >= targetW && biggerH >= targetH)) {
                return sampleSize - 1
            }
            sampleSize--
        }
        return 1
    }

    /**
     * The rounded decoded dimensions for the walk's [sampleSize] — the
     * companion of [scaledSize] on the sampled-decode side: this family rounds
     * (`round(dim / n)`, the predecessor's decode size), the fraction family
     * ceils ([scaledSize]).
     */
    internal fun sampledSize(srcWidth: Int, srcHeight: Int, sampleSize: Int): Pair<Int, Int> =
        Pair(roundedDimension(srcWidth, sampleSize), roundedDimension(srcHeight, sampleSize))

    /**
     * `max(1, round-half-up(dim / sampleSize))` — the integer form of the
     * recipe's float32 rounding (see [computeSampleSize]). Shared with the
     * sampled engines: the row-skip engines derive their produced geometry
     * from the same formula the walk reports (the native's `rounded_dim`,
     * sampled_grid.h).
     */
    internal fun roundedDimension(dim: Int, sampleSize: Int): Int {
        val quotient = dim / sampleSize
        val remainder = dim % sampleSize
        return maxOf(1, if (remainder >= sampleSize - remainder) quotient + 1 else quotient)
    }

    /**
     * Resamples an RGBA image (4 bytes per pixel, [srcWidth]×[srcHeight], row
     * stride = srcWidth·4) by the N/8 box filter into [dst]
     * ([outWidth]×[outHeight], stride = outWidth·4). `outWidth·outHeight` must
     * equal `ceil(srcWidth·N/8) × ceil(srcHeight·N/8)`. Exact integer arithmetic:
     * the axis overlap weights are integers in eighth-of-pixel units summing to
     * 8 per axis (64 for the 2-D filter); the horizontal pass accumulates
     * unrounded sums (each ≤ 255·8), the vertical pass divides by 64 once.
     */
    internal fun resampleRgba(
        src: ByteArray,
        srcWidth: Int,
        srcHeight: Int,
        n: Int,
        dst: ByteArray,
        outWidth: Int,
        outHeight: Int,
    ) {
        if (n == 8) {
            // The identity: a pure copy (byte-exact).
            for (row in 0 until outHeight) {
                src.copyInto(dst, row * outWidth * 4, row * srcWidth * 4, row * srcWidth * 4 + outWidth * 4)
            }
            return
        }
        // The horizontal axis weights per output column: the source window
        // [x·8, (x+1)·8) in eighth-units, the source pixel p covering [p·N, (p+1)·N).
        val first = IntArray(outWidth)
        val weightX = Array(outWidth) { IntArray(8) }
        val coveredX = IntArray(outWidth)
        for (x in 0 until outWidth) {
            val start = x * 8
            val end = start + 8
            first[x] = start / n // the source pixel containing the window's start
            var i = 0
            var covered = 0
            var cursor = start
            var p = start / n
            while (cursor < end) {
                val overlap = minOf((p + 1) * n, end) - cursor
                weightX[x][i++] = overlap
                covered += overlap
                cursor += overlap
                p++
            }
            while (i < 8) weightX[x][i++] = 0
            check(covered == 8) { "the box weights must sum to 8 per axis" }
            // The covered weight per column (the in-image part of the window) for
            // the alpha's edge-dropped normalization — the window weights against
            // the image bounds only, so it is per column, not per row.
            var inImage = 0
            for (i in 0 until 8) if (first[x] + i < srcWidth) inImage += weightX[x][i]
            coveredX[x] = inImage
        }
        // The horizontal pass: the PREMULTIPLIED channel sums (Σ c·a·weightX, the
        // per-pixel c·a product first — no cross-channel products) and the alpha
        // sums (Σ a·weightX); unrounded, ≤ 520200 per channel (fits Int).
        val mid = IntArray(outWidth * 4 * srcHeight)
        for (y in 0 until srcHeight) {
            val srcRow = y * srcWidth * 4
            val midRow = y * outWidth * 4
            for (x in 0 until outWidth) {
                var r = 0
                var g = 0
                var b = 0
                var a = 0
                for (i in 0 until 8) {
                    val px = first[x] + i
                    if (px >= srcWidth) continue
                    val o = srcRow + px * 4
                    val w = weightX[x][i]
                    val alpha = src[o + 3].toInt() and 0xFF
                    a += alpha * w
                    r += (src[o].toInt() and 0xFF) * alpha * w
                    g += (src[o + 1].toInt() and 0xFF) * alpha * w
                    b += (src[o + 2].toInt() and 0xFF) * alpha * w
                }
                mid[midRow + x * 4] = r
                mid[midRow + x * 4 + 1] = g
                mid[midRow + x * 4 + 2] = b
                mid[midRow + x * 4 + 3] = a
            }
        }
        // The vertical axis weights per output row (the same construction).
        val firstY = IntArray(outHeight)
        val weightY = Array(outHeight) { IntArray(8) }
        for (y in 0 until outHeight) {
            val start = y * 8
            val end = start + 8
            firstY[y] = start / n // the source row containing the window's start
            var i = 0
            var covered = 0
            var cursor = start
            var p = start / n
            while (cursor < end) {
                val overlap = minOf((p + 1) * n, end) - cursor
                weightY[y][i++] = overlap
                covered += overlap
                cursor += overlap
                p++
            }
            while (i < 8) weightY[y][i++] = 0
            check(covered == 8) { "the box weights must sum to 8 per axis" }
        }
        // The vertical pass — the single rounding of the whole 2-D filter:
        // A = Σ a·weightY / (the in-image weight coverage); the color channels are
        // the ALPHA-WEIGHTED averages C = Σ (c·a)·weightY / Σ a·weightY (the
        // premultiplied-space box, exact). Weights of rows/columns beyond the
        // source are excluded from the alpha's normalization (the edge-dropped
        // box — a 1-row source downscaled 3/8 stays fully opaque, not diluted).
        // All-transparent → transparent black (the color sums are 0 too).
        for (y in 0 until outHeight) {
            var coveredY = 0
            for (i in 0 until 8) {
                if (firstY[y] + i < srcHeight) coveredY += weightY[y][i]
            }
            for (x in 0 until outWidth) {
                var a = 0
                var r = 0
                var g = 0
                var b = 0
                for (i in 0 until 8) {
                    val srcY = firstY[y] + i
                    if (srcY >= srcHeight) break
                    val w = weightY[y][i]
                    val midRow = (srcY * outWidth + x) * 4
                    a += mid[midRow + 3] * w
                    r += mid[midRow] * w
                    g += mid[midRow + 1] * w
                    b += mid[midRow + 2] * w
                }
                val o = (y * outWidth + x) * 4
                val alpha = a / (coveredX[x] * coveredY)
                dst[o] = channel(r, a)
                dst[o + 1] = channel(g, a)
                dst[o + 2] = channel(b, a)
                dst[o + 3] = alpha.toByte()
            }
        }
    }

    /** The un-premultiplied color channel: the alpha-weighted sum over the alpha sum. */
    private fun channel(weightedSum: Int, alphaSum: Int): Byte =
        if (alphaSum == 0) 0 else (weightedSum / alphaSum).coerceIn(0, 255).toByte()
}

/**
 * The engine wrapper that routes `DecodeOptions.outputSize`/`crop` through the
 * fixed-point resampler for the Kotlin engines (WBMP/BMP/ICO/GIF) — the same
 * public contract as the native path (the exact target via scale+cut, the user
 * crop in target coordinates composed after it; no engine upscales). T7's public
 * wiring constructs this wrapper from `DecodeOptions` for the Kotlin-engine
 * formats; the native formats stay on the plan-4 path.
 *
 * The frame axis passes through per frame: every frame is planned, staged and
 * delivered at ITS OWN produced geometry (`frameSize(frame)` — the engines with
 * per-frame geometries, ICO's per-entry DIBs, produce at their own size; the
 * class `width`/`height` are frame 0's, the SPI facts for single-canvas callers).
 * A frame whose inner read fails (truncation) settles the wrapper's frame with
 * the inner verdict: a TOP-prefix truncation delivers the resampled rows fully
 * derived from the decoded rows (floor mapped, cut-aware); a non-top-prefix
 * truncation (a bottom-up BMP / ICO-DIB, the decoded rows a bottom suffix)
 * mirrors the bare engines — the full resample of the lifted image with the
 * inner decoded-row count.
 */
internal class ResampledEngine internal constructor(
    private val engine: ImageEngine,
    private val target: ImageSize?,
    private val crop: IntRect?,
) : ImageEngine {

    override val format: ImageFormat = engine.format
    override val alphaMode: AlphaMode = engine.alphaMode
    override val frameCount: Int = engine.frameCount

    /** The produced size of frame 0 (the SPI facts for the single-canvas callers). */
    override val width: Int = producedGeometry(0).width
    override val height: Int = producedGeometry(0).height

    /** The truncated settle delivers only its fully-derived rows (the prefix rule, B1). */
    override val zeroFillsTailOnSettle: Boolean = false

    /** The per-frame produced size (design §6.5 `outputSize(frame)`): the scale
     * selection and the cut run PER FRAME — the engines with per-frame geometries
     * (ICO's per-entry DIBs) produce at their own size, engines with one canvas
     * (GIF) produce at the canvas for every frame.
     */
    override fun frameSize(frame: Int): ImageSize = producedGeometry(frame)

    private fun producedGeometry(frame: Int): ImageSize {
        val plan = planFor(frame)
        return ImageSize(plan.outW, plan.outH)
    }

    /** The per-frame scale/selection plan (B2: the frame's own geometry drives it). */
    private fun planFor(frame: Int): Plan {
        val fs = engine.frameSize(frame)
        val t = target
        if (t == null) {
            // No explicit target: the output is the frame's own size; a crop is a
            // frame-space rect.
            return Plan(
                n = 8, scaledW = fs.width, scaledH = fs.height,
                cutX = crop?.left ?: 0, cutY = crop?.top ?: 0,
                outW = crop?.width ?: fs.width, outH = crop?.height ?: fs.height,
                srcW = fs.width, srcH = fs.height,
            )
        }
        val tw = t.width.coerceAtMost(fs.width) // no engine upscales
        val th = t.height.coerceAtMost(fs.height)
        val n = Resampler.chooseScale(fs.width, fs.height, tw, th)
        val (scaledW, scaledH) = Resampler.scaledSize(fs.width, fs.height, n)
        return Plan(
            n = n, scaledW = scaledW, scaledH = scaledH,
            cutX = (scaledW - tw) / 2 + (crop?.left ?: 0),
            cutY = (scaledH - th) / 2 + (crop?.top ?: 0),
            outW = crop?.width ?: tw, outH = crop?.height ?: th,
            srcW = fs.width, srcH = fs.height,
        )
    }

    private class Plan(
        val n: Int,
        val scaledW: Int,
        val scaledH: Int,
        val cutX: Int,
        val cutY: Int,
        val outW: Int,
        val outH: Int,
        val srcW: Int,
        val srcH: Int,
    )

    /** The staged output of [stagedFrame]: the produced geometry, the verdict. */
    private var staged: ByteArray? = null
    private var stagedFrame = -1
    private var stagedRows = 0
    private var stagedStatus: EngineStatus? = null

    /** The staged frame's own produced width (F1: rows are sliced per frame). */
    private var stagedOutW = 0

    /** The settled count a failure verdict reports (the truth, per the orientation). */
    private var stagedTruthRows = 0

    override fun read(frame: Int, dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead {
        if (frame < 0 || frame >= frameCount) {
            return EngineRead(EngineStatus.InvalidArgument, 0)
        }
        if (maxRows < 1) return EngineRead(EngineStatus.InvalidArgument, 0)
        latches[frame]?.let { return EngineRead(it, 0) } // terminal repeat: rows = 0
        if (stagedFrame != frame) stage(frame)
        if (stagedFrame != frame) {
            // The staging rolled back (the transient allocation refusal): nothing
            // is staged or latched — answer OutOfMemory WITHOUT settle so the
            // driver throws the named transient OOM and a disarmed same-session
            // retry re-stages (re-decodes) in place, byte-identically (the
            // embedded route's transient disposition, mirrored at the wrapper).
            return EngineRead(EngineStatus.OutOfMemory, 0)
        }
        val failure = stagedStatus
        if (failure == EngineStatus.Unsupported || failure == EngineStatus.Limit) {
            // kodec.h delivery rules: conversion refusals write NOTHING, rows = 0.
            latches[frame] = failure
            return EngineRead(failure, 0)
        }
        var written = 0
        while (cursors[frame] < stagedRows && written < maxRows) {
            val staged = requireNotNull(staged)
            // F1: the staged rows belong to THIS frame's produced width — slicing
            // with frame 0's width leaves stale buffer bytes (or overruns).
            staged.copyInto(dst, offset + written * stride, cursors[frame] * stagedOutW * 4, (cursors[frame] + 1) * stagedOutW * 4)
            cursors[frame]++
            written++
        }
        if (cursors[frame] >= stagedRows) {
            val verdict = failure ?: EngineStatus.Done
            latches[frame] = verdict
            // The settled count: the truth per orientation (F3) — the floor-mapped
            // output rows for a top prefix, the inner decoded count for a bottom
            // suffix; the delivered count for a complete frame.
            return EngineRead(verdict, if (failure != null) stagedTruthRows else written)
        }
        return EngineRead(EngineStatus.Rows, written) // progress; call again
    }

    override fun restart(frame: Int) {
        if (frame < 0 || frame >= frameCount) return // out-of-range: guarded at read
        cursors[frame] = 0
        latches[frame] = null
        if (stagedFrame == frame) {
            stagedFrame = -1 // B3: the next read re-stages = re-arms the INNER engine
            staged = null
            stagedStatus = null
        }
    }

    override fun close() {
        engine.close()
    }

    private val cursors = IntArray(frameCount)
    private val latches = arrayOfNulls<EngineStatus>(frameCount)

    /**
     * Stages [frame] per its OWN geometry: re-arms the inner engine (B3 — a
     * previously read frame is latched `Done` and would otherwise write nothing),
     * then drives it to a TERMINAL verdict per the SPI read protocol (B1 — the
     * BMP/WBMP engines answer a non-terminal `Rows` with rows already written and
     * settle only on the next call), then resamples/cuts/crops per the plan.
     *
     * kodec.h delivery rules: `Done` stages the produced canvas; the truncation
     * and corruption stage the decoded prefix (the inner engine lifts it) with
     * the truthful verdict and the decoded-row count; `Unsupported`/`Limit` stage
     * NOTHING (`read` reports the refusal with `rows = 0`, the buffer untouched).
     */
    private fun stage(frame: Int) {
        stagedFrame = frame
        val fs = engine.frameSize(frame)
        val plan = planFor(frame)
        stagedOutW = plan.outW // F1: this frame's delivery width
        engine.restart(frame) // B3: re-arm — a latched frame would write nothing
        val buffer = ByteArray(fs.width * 4 * (fs.height + 1))
        var delivered = 0
        var status: EngineStatus
        var decodedRows: Int
        var topRows: Int
        while (true) {
            // The SPI read protocol (the driver's consumption, mirrored): ask until
            // a TERMINAL verdict — BMP/WBMP answer a non-terminal `Rows` on
            // truncation and settle only on the NEXT call. maxRows stays >= 1
            // (0 is an InvalidArgument); the engines latch at the frame end and
            // answer Done(0) without writing the spare row.
            val read = engine.read(frame, buffer, delivered * fs.width * 4, fs.width * 4, (fs.height - delivered).coerceAtLeast(1))
            if (read.status == EngineStatus.Rows) {
                val rows = read.rows ?: 0
                if (rows <= 0) {
                    // A protocol stall (never produced by the engines): settle the
                    // decoded prefix truthfully instead of looping forever.
                    status = EngineStatus.IncompleteInput
                    decodedRows = delivered
                    topRows = delivered
                    break
                }
                delivered += rows
                continue
            }
            status = read.status
            decodedRows = if (status == EngineStatus.Done) delivered else (read.rows ?: delivered)
            // F3: how many decoded rows are contiguous from the TOP (null = the
            // top-prefix sources; 0 with rows > 0 = a bottom-up suffix).
            topRows = if (status == EngineStatus.Done) decodedRows else (read.topRows ?: decodedRows)
            break
        }
        when (status) {
            EngineStatus.Done -> {
                staged = compose(buffer, fs.width, fs.height, plan, plan.outH)
                stagedRows = plan.outH
                stagedStatus = null
            }
            EngineStatus.Unsupported, EngineStatus.Limit -> {
                staged = null // kodec.h: the refusals write nothing
                stagedRows = 0
                stagedStatus = status
            }
            EngineStatus.OutOfMemory -> {
                // The transient allocation refusal is NOT a verdict: roll the
                // staging back entirely (stagedFrame = -1 → `read` answers
                // OutOfMemory without settle, and the next read re-stages = the
                // inner re-decodes — the embedded route's transient disposition,
                // mirrored; the inner already rolled its own pass back).
                staged = null
                stagedRows = 0
                stagedTruthRows = 0
                stagedStatus = null
                stagedOutW = 0
                stagedFrame = -1
            }
            else -> {
                if (topRows > 0) {
                    // A TOP prefix of [topRows] decoded source rows: the honest
                    // delivery = the resampled output rows FULLY derived from them
                    // (a delivered row is scaled row cutY+y; it is fully derived iff
                    // cutY + y < floor(top·N/8) — F4: the cut offset is part of the
                    // floor term). kodec.h: the settled count is the truthful
                    // deliverable row count, in the wrapper's OUTPUT space.
                    val scaledHt = Resampler.scaledSize(fs.width, topRows, plan.n).second
                    val outRows = ((topRows * plan.n) / 8 - plan.cutY)
                        .coerceAtLeast(0)
                        .coerceAtMost(plan.outH)
                        .coerceAtMost((scaledHt - plan.cutY).coerceAtLeast(0))
                    staged = compose(buffer, fs.width, topRows, plan, outRows)
                    stagedRows = outRows
                    stagedTruthRows = outRows
                } else {
                    // A NON-TOP prefix (a bottom-up BMP / ICO-DIB: the decoded rows
                    // are a bottom suffix lifted at their positions): mirror the
                    // bare engines — deliver the FULL resample of the lifted image
                    // (the never-decoded top rows blend as the transparent canvas
                    // state through the box), and the settled count = the inner
                    // decoded count (the T2 convention: rows wherever they are).
                    staged = compose(buffer, fs.width, fs.height, plan, plan.outH)
                    stagedRows = plan.outH
                    stagedTruthRows = decodedRows
                }
                stagedStatus = status
            }
        }
    }

    /** Resamples [srcH] source rows to the scaled geometry, then applies the sizing cut + the crop. */
    private fun compose(src: ByteArray, srcW: Int, srcH: Int, plan: Plan, outRows: Int): ByteArray {
        val (scaledW, scaledH) = Resampler.scaledSize(srcW, srcH, plan.n)
        val scaled = ByteArray(scaledW * 4 * scaledH)
        Resampler.resampleRgba(src, srcW, srcH, plan.n, scaled, scaledW, scaledH)
        val out = ByteArray(plan.outW * 4 * outRows)
        for (y in 0 until outRows) {
            val srcRow = (plan.cutY + y) * scaledW * 4 + plan.cutX * 4
            scaled.copyInto(out, y * plan.outW * 4, srcRow, srcRow + plan.outW * 4)
        }
        return out
    }
}
