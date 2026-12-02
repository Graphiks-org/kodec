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
 *    the coarser scale (larger N first in the scan). A full-size target stays
 *    the identity (N = 8). A target smaller than the 1/8 output is still exact:
 *    the 1/8 scale is delivered and cropped, never refused.
 * 3. **Resampling**: a fixed-point box filter, exact integer arithmetic, no
 *    floating point anywhere. The output pixel x covers the source window
 *    `[x·8, (x+1)·8)` in eighth-of-pixel units; the source pixel p covers
 *    `[p·N, (p+1)·N)` in the same units — both integers, so every overlap
 *    weight is an exact integer and the weights of one axis sum to 8. The 2-D
 *    result is the separable product of the axis weights (the total weight 64),
 *    evaluated as two exact passes: a horizontal sum (no division), then the
 *    vertical division by 64 — one rounding for the whole 2-D filter.
 * 4. **Alpha** (the coverage rule): the alpha channel is box-averaged like any
 *    channel; the color channels are averaged ALPHA-WEIGHTED (premultiplied
 *    space): `A = Σ(a·w)/Σw`, `C = Σ(c·a·w)/Σ(a·w)`, all-transparent → black.
 *    For GIF's binary transparency this is exactly the coverage rule: a box with
 *    3 opaque and 1 transparent pixels yields the opaque pixels' color at
 *    alpha 191 (3/4 coverage) — no intermediate alpha tint is invented, no
 *    transparent black bleeds into the color.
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
     * the coarser scale), 8 = identity. The same loop shape as the JPEG branch of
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
        }
        // The horizontal pass: the PREMULTIPLIED channel sums (Σ c·a·weightX, the
        // per-pixel c·a product first — no cross-channel products) and the alpha
        // sums (Σ a·weightX); unrounded, ≤ 520200 per channel (fits Int). The
        // covered weight per column (the in-image part of the window) is tracked
        // for the alpha's edge-clamped normalization.
        val mid = IntArray(outWidth * 4 * srcHeight)
        val coveredX = IntArray(outWidth)
        for (y in 0 until srcHeight) {
            val srcRow = y * srcWidth * 4
            val midRow = y * outWidth * 4
            for (x in 0 until outWidth) {
                var r = 0
                var g = 0
                var b = 0
                var a = 0
                var covered = 0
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
                    covered += w
                }
                coveredX[x] = covered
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
        // source are excluded from the alpha's normalization (the edge-clamped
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
 * The frame axis passes through: every frame renders at ITS geometry (T4's
 * canvas-bounds frames) and is resampled to the same target — `width`/`height`
 * are coherent for every frame. A frame whose inner read fails (truncation)
 * settles the wrapper's frame with the inner verdict, the staged prefix lifted
 * (the decode-the-prefix discipline).
 */
internal class ResampledEngine internal constructor(
    private val engine: ImageEngine,
    private val target: ImageSize?,
    private val crop: IntRect?,
) : ImageEngine {

    override val format: ImageFormat = engine.format
    override val alphaMode: AlphaMode = engine.alphaMode
    override val frameCount: Int = engine.frameCount

    /** The output geometry (the native-mirrored selection, computed once). */
    override val width: Int
    override val height: Int

    /** The chosen N/8 scale (8 = identity: a pure pass-through copy). */
    private val scaleN: Int

    /** The scaled intermediate's dimensions (before the sizing cut). */
    private val scaledWidth: Int
    private val scaledHeight: Int

    /** The sizing cut's origin in the scaled output. */
    private val cutX: Int
    private val cutY: Int

    init {
        if (target == null) {
            // No explicit target: the output is the encoded image; a crop is an
            // encoded-space rect.
            scaleN = 8
            scaledWidth = engine.width
            scaledHeight = engine.height
            cutX = crop?.left ?: 0
            cutY = crop?.top ?: 0
            width = crop?.width ?: engine.width
            height = crop?.height ?: engine.height
        } else {
            val tw = target.width.coerceAtMost(engine.width)
            val th = target.height.coerceAtMost(engine.height)
            val n = Resampler.chooseScale(engine.width, engine.height, tw, th)
            scaleN = n
            val (sw, sh) = Resampler.scaledSize(engine.width, engine.height, n)
            scaledWidth = sw
            scaledHeight = sh
            cutX = (sw - tw) / 2 + (crop?.left ?: 0)
            cutY = (sh - th) / 2 + (crop?.top ?: 0)
            width = crop?.width ?: tw
            height = crop?.height ?: th
        }
    }

    /** The staged output of the last decoded frame (the full output geometry). */
    private var staged: ByteArray? = null
    private var stagedFrame = -1
    private var stagedStatus: EngineStatus? = null

    override fun read(frame: Int, dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead {
        if (frame < 0 || frame >= frameCount) {
            return EngineRead(EngineStatus.InvalidArgument, 0)
        }
        if (maxRows < 1) return EngineRead(EngineStatus.InvalidArgument, 0)
        latches[frame]?.let { return EngineRead(it, 0) } // terminal repeat: rows = 0
        if (stagedFrame != frame || staged == null) {
            stage(frame)
        }
        var written = 0
        while (cursors[frame] < height && written < maxRows) {
            staged!!.copyInto(dst, offset + written * stride, cursors[frame] * width * 4, (cursors[frame] + 1) * width * 4)
            cursors[frame]++
            written++
        }
        if (cursors[frame] >= height) {
            val failure = stagedStatus // a truncated inner frame: truthful, every read
            if (failure != null) {
                latches[frame] = failure
                return EngineRead(failure, written)
            }
            latches[frame] = EngineStatus.Done
            return EngineRead(EngineStatus.Done, written) // the final delivery
        }
        return EngineRead(EngineStatus.Rows, written) // progress; call again
    }

    /** Decodes the inner frame fully and stages the resampled+cut+cropped output. */
    private fun stage(frame: Int) {
        val inner = ByteArray(engine.width * 4 * engine.height)
        val innerRead = engine.read(frame, inner, 0, engine.width * 4, engine.height)
        var stagedPixels = ByteArray(width * 4 * height)
        // Resample (or copy at the identity), then apply the sizing cut + the crop.
        if (target == null && crop == null) {
            inner.copyInto(stagedPixels)
        } else {
            val scaled = ByteArray(scaledWidth * 4 * scaledHeight)
            Resampler.resampleRgba(inner, engine.width, engine.height, scaleN, scaled, scaledWidth, scaledHeight)
            for (y in 0 until height) {
                val srcRow = (cutY + y) * scaledWidth * 4 + cutX * 4
                scaled.copyInto(stagedPixels, y * width * 4, srcRow, srcRow + width * 4)
            }
        }
        staged = stagedPixels
        stagedFrame = frame
        // A failed inner frame (truncated data): the staged prefix is the truth.
        // A failed inner frame (truncated data): the staged prefix is the truth —
        // the wrapper's frame settles with the inner verdict on every complete read.
        stagedStatus = if (innerRead.status == EngineStatus.Done) null else innerRead.status
    }

    override fun restart(frame: Int) {
        if (frame < 0 || frame >= frameCount) return // out-of-range: guarded at read
        cursors[frame] = 0
        latches[frame] = null
    }

    override fun close() {
        engine.close()
    }

    private val cursors = IntArray(frameCount)
    private val latches = arrayOfNulls<EngineStatus>(frameCount)
}
