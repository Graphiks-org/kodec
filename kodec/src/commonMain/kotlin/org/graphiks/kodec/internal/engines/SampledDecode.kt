package org.graphiks.kodec.internal.engines

import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageSize

/**
 * The sampled-decode routing (design §5.1, the per-format table). The SIZE is
 * shared: [Resampler.computeSampleSize] (the walk) picks the divisor n and
 * [Resampler.sampledSize] gives the decoded dimensions `round(dim/n)` — the
 * size [org.graphiks.kodec.ImageDecodeSession.outputSize] reports. The PIXELS
 * are per format:
 *
 * | Format                        | Delivery                        | Pixels |
 * |---|---|---|
 * | JPEG                          | [SampledDelivery.NativeScaled]  | the native DCT scaled decode (`decode_scaled_rgba`, libjpeg's N/8 fractions), centered cut to the decoded size |
 * | PNG (still) and APNG          | [SampledDelivery.NativeSampled] | the native row-skip decode (`kdc_output.sample_size`): the phase grid `index·n + n/2` over the rounded size, materialized directly at `outW·4·outH` (+ one source row) — no full staging, no Kotlin gather |
 * | BMP, WBMP, ICO, GIF           | the engines' own `sampleSize`   | the Kotlin engines skip the non-kept rows/columns themselves (`BmpEngine`/`WbmpEngine`/`IcoEngine`/`GifEngine`); [SampledEngine] below stays as the executable REFERENCE the arbitration sweeps against |
 * | WebP                          | — (no route)                    | the full decode: the format never samples, the intent is the identity |
 *
 * The APNG route (design §4.5): the factor comes from the canvas IHDR, every
 * `outputSize(frame)` is the sampled canvas, and the fdAT frames map their
 * rect onto the global canvas grid. The one layout the native cannot serve is
 * the fdAT-only animation (the frame-0 identity stays undetermined until end
 * of stream): the configure then refuses, and the driver surfaces it as
 * [org.graphiks.kodec.DecodeError.UNSUPPORTED_FEATURE] — the carried ticket
 * (the row-skip plan's task-2 report §11).
 *
 * The phase gather's tail index clamps to the edge: the walk's ROUNDED size
 * can index one past the source (479 gathered at n = 2 produces 240 columns
 * whose last lands on 479 of a 479-wide image), and the clamp keeps the full
 * field of view at the contract size. The predecessor's truncated decode grid
 * (`dim/n`) never faces the clamp; the rounded-size convention is kodec's.
 * The byte-level arbitration against the predecessor captures settled it
 * (`test-data/sampled-decode/`): on extents where rounded and truncated
 * coincide the states arbitrate byte-pour-bit; on the measured `rounded-tail`
 * states the shared extent is byte-identical to the predecessor's truncated
 * gather and the divergence is exactly the tail row/column — documented and
 * pinned per state, never hidden.
 */
internal enum class SampledDelivery {

    /**
     * JPEG: the native scaled decode delivers the walk's decoded size
     * through the session's own scaled-geometry machinery (the N/8 fraction
     * whose output most closely contains the decoded size, then the centered
     * cut). No Kotlin pixels: the session reads natively as configured.
     */
    NativeScaled,

    /**
     * PNG (still and animated): the native row-skip decode delivers the
     * phase grid over the rounded size straight from `PngStream` (`kdc_output.
     * sample_size`) — the staging materializes at `outW·4·outH` (+ at most one
     * source row, `outH·4·W` for Adam7), the reads stream the sampled rows,
     * and the settle truth stays the full decode's (a cut tail after the last
     * kept row still settles truncated, the design §5.3). The Kotlin gather
     * ([gatherRgba] over the full decode) remains the executable reference
     * the arbitration sweeps against.
     */
    NativeSampled,
}

/**
 * The resolved sampled route of one session: the walk's divisor and decoded
 * size, and the per-format delivery. `null` (the intent answered with the
 * full decode) for the formats that never sample.
 */
internal class SampledRoute internal constructor(
    /** The walk's divisor (1 = the identity: the full decode). */
    val sampleSize: Int,

    /** The decoded width — the walk's rounded size, the session's output size. */
    val width: Int,

    /** The decoded height — the walk's rounded size, the session's output size. */
    val height: Int,

    /** How the decoded pixels are produced. */
    val delivery: SampledDelivery,
) {
    companion object {

        /**
         * Resolves [target] against the encoded size [srcWidth]×[srcHeight]
         * of [format]. Returns `null` when the format never samples (WebP):
         * the intent is accepted and answered with the full decode at every
         * target — the identity.
         *
         * Only the NATIVE-route formats reach this (the pure-Kotlin formats
         * sample in their engines before the native session exists). The
         * animated PNG rides the same native row-skip as the still image:
         * the factor comes from the canvas IHDR and every frame serves the
         * sampled canvas (design §4.5) — the v1 refusal is unlocked.
         *
         * @throws IllegalStateException for a format that can never reach the
         * native sampled route (a routing invariant: the engine-route formats
         * carry their sampling in their engines, `SampledRoute` never sees
         * them).
         */
        internal fun resolve(
            format: ImageFormat,
            srcWidth: Int,
            srcHeight: Int,
            target: ImageSize,
        ): SampledRoute? {
            if (format == ImageFormat.WEBP) return null
            check(format == ImageFormat.PNG || format == ImageFormat.JPEG) {
                "the sampled intent reached the native routing for $format: " +
                    "the engine-route formats (GIF/BMP/WBMP/ICO) sample in their engines"
            }
            val sampleSize = Resampler.computeSampleSize(srcWidth, srcHeight, target.width, target.height)
            val (width, height) = Resampler.sampledSize(srcWidth, srcHeight, sampleSize)
            val delivery = when (format) {
                ImageFormat.JPEG -> SampledDelivery.NativeScaled
                else -> SampledDelivery.NativeSampled
            }
            return SampledRoute(sampleSize, width, height, delivery)
        }
    }
}

/**
 * The phase grid: the source coordinate the output [index] gathers at the
 * divisor [n] — `index·n + n/2` (the GetStartCoord phase, SkCodecPriv.h),
 * clamped to [sourceExtent] − 1: the walk's rounded size can index one past
 * the source, and the tail gathers the edge pixel.
 */
internal fun phaseCoord(index: Int, n: Int, sourceExtent: Int): Int =
    (index * n + n / 2).coerceAtMost(sourceExtent - 1)

/**
 * The animation route's nearest pick: the source coordinate the output
 * [index] of a [dst]-wide gathered image takes from a [sourceExtent]-wide
 * source — `ceil((2·index+1)·source / (2·dst)) − 1`, the exact integer form
 * of the recipe's float32 pick `ceil((d + 0.5f)·src/dst) − 1` (the nearest
 * texel, left/above on an exact hit). Always in bounds: the last pick stays
 * below the source extent.
 *
 * The float32 recipe's double rounding (`1f/(dw/ow)` before the multiply)
 * crosses the ceiling on boundary cases the sweep measured (118 of 357 208
 * indices over the 1..512 domain — 0.033 %, always by one texel, always on
 * an exact-integer quotient); kodec serves the exact rational. The
 * byte-level arbitration against the predecessor captures settled the split
 * (`test-data/sampled-decode/README.md`): 2 341 of the 2 780 covered states
 * arbitrate byte-pour-bit (the picks agree); on the 404 measured
 * `integer-pick` states the float32 pick jumps one texel right/down at 1–4
 * indices, pinned per state as the documented divergence class — kodec's
 * exact rational is the served convention (the predecessor's shift is a
 * float artifact; the no-float discipline binds production), the binding
 * side re-anchors at its delegation (the sampled plan, Task 4).
 */
internal fun nearestPick(index: Int, dst: Int, sourceExtent: Int): Int =
    (((2 * index + 1).toLong() * sourceExtent + 2L * dst - 1) / (2L * dst) - 1).toInt()

/**
 * How many gathered rows a TOP PREFIX of [decodedSourceRows] source rows
 * fully delivers, at the decoded height [decodedHeight]: the phase gather's
 * row [y] needs the source row `y·n + n/2` (< [sourceExtent] during a
 * prefix decode, so no clamp enters), the nearest gather's row [y] needs
 * [nearestPick]. The count is monotone and closed-form; the caller delivers
 * exactly these rows (the prefix rule — a delivered row is never derived
 * from a row the engine did not decode).
 */
internal fun deliverableGatheredRows(
    decodedSourceRows: Int,
    sourceExtent: Int,
    sampleSize: Int,
    decodedHeight: Int,
    nearest: Boolean,
): Int {
    if (decodedSourceRows <= 0) return 0
    if (!nearest) {
        val phase = sampleSize / 2
        if (decodedSourceRows <= phase) return 0
        // y·n + phase ≤ decoded − 1  ⇒  y ≤ (decoded − phase − 1)/n.
        return ((decodedSourceRows - phase - 1) / sampleSize + 1).coerceAtMost(decodedHeight)
    }
    // nearestPick(y) ≤ decoded − 1  ⇔  ceil((2y+1)·S/(2D)) ≤ decoded
    //  ⇔  (2y+1)·S ≤ 2·D·decoded  ⇔  2y+1 ≤ ⌊2·D·decoded/S⌋.
    val bound = (2L * decodedHeight * decodedSourceRows) / sourceExtent
    if (bound <= 0) return 0
    // 2y+1 ≤ bound  ⇒  y ≤ (bound − 1)/2; the count is that + 1.
    var rows = (((bound - 1) / 2).toInt() + 1).coerceAtMost(decodedHeight)
    // Belt and suspenders over the closed form: the picks are monotone, so a
    // single walk back never loops and a formula slip cannot over-deliver.
    while (rows > 0 && nearestPick(rows - 1, decodedHeight, sourceExtent) >= decodedSourceRows) rows--
    return rows
}

/**
 * Gathers the decoded source image into the output buffer: the phase grid at
 * the divisor [sampleSize] ([phaseCoord]) or the nearest picks of the
 * animation route ([nearestPick]). The source is [srcWidth]×[srcHeight] RGBA
 * (row stride = width·4); the output is [outWidth]×[outHeight], exactly the
 * first [rows] rows written into [dst] (row stride = outWidth·4).
 */
internal fun gatherRgba(
    src: ByteArray,
    srcWidth: Int,
    srcHeight: Int,
    sampleSize: Int,
    outWidth: Int,
    outHeight: Int,
    rows: Int,
    nearest: Boolean,
    dst: ByteArray,
) {
    if (sampleSize == 1 && outWidth == srcWidth && outHeight == srcHeight) {
        // The identity walk: a pure copy (the sampled intent at or above the
        // encoded size is the full decode).
        src.copyInto(dst, 0, 0, minOf(src.size, dst.size))
        return
    }
    for (y in 0 until rows) {
        val srcY = if (nearest) nearestPick(y, outHeight, srcHeight) else phaseCoord(y, sampleSize, srcHeight)
        val srcRow = srcY * srcWidth * 4
        val dstRow = y * outWidth * 4
        for (x in 0 until outWidth) {
            val srcX = if (nearest) nearestPick(x, outWidth, srcWidth) else phaseCoord(x, sampleSize, srcWidth)
            val s = srcRow + srcX * 4
            val d = dstRow + x * 4
            dst[d] = src[s]
            dst[d + 1] = src[s + 1]
            dst[d + 2] = src[s + 2]
            dst[d + 3] = src[s + 3]
        }
    }
}

/** Wraps [engine] with [SampledEngine] when the options carry the sampled intent. */
internal fun maybeSampled(engine: ImageEngine, target: ImageSize?): ImageEngine =
    if (target == null) engine else SampledEngine(engine, target)

/**
 * The engine wrapper that routes `DecodeOptions.targetSize` through the
 * shared walk and the Kotlin gather for the pure-Kotlin engines
 * (GIF/BMP/ICO/WBMP): the walk runs PER FRAME (the engines with per-frame
 * geometries — ICO's per-entry DIBs — sample at their own divisor; GIF's
 * frames sample at the canvas), the staged frame is then gathered at the
 * phase (the still-image formats) or by the nearest picks (GIF, the
 * animation route).
 *
 * **The executable reference (the row-skip plan's arbitration, design §5.4)**:
 * production no longer routes through this wrapper — the engines carry the
 * sampling themselves (the row-skip engines' `sampleSize`, the memory-serving
 * routes). This class stays compiled as the full-decode-then-gather
 * definition of the sampled result, and the arbitration suite sweeps it
 * bit-pour-bit against the machines (the sampled engines, the native
 * `sample_size` route): 0 bytes of difference, the statuses and the decoded
 * counts identical, over the corpus extended with the per-format truncations.
 * One documented delta on the BOTTOM-UP truncation states (design §4.3): the
 * wrapper's settled count is the inner's SOURCE-space decoded count (the T2
 * convention it inherited — rows wherever they are), while the sampled
 * engines report the sampled space (the kept rows actually decoded — the
 * §4.3 machine contract, what the §5.3 matrix pins). The pixels agree
 * bit-pour-bit; the count is the wrapper's source-space value, deliberately
 * different from the machine's sampled-space value on those states only.
 *
 * The staging protocol mirrors [ResampledEngine] exactly (B3: the inner
 * engine is re-armed per stage; B1: the SPI read protocol asks until a
 * TERMINAL verdict; the truncation stages the gathered rows FULLY derived
 * from the decoded top prefix, a bottom-up source stages the FULL gather of
 * the lifted image with the inner decoded count as the truth). The public
 * contract is the session's: `frameSize(frame)` reports the walk's decoded
 * size per frame — never the target.
 */
internal class SampledEngine internal constructor(
    private val engine: ImageEngine,
    private val target: ImageSize,
) : ImageEngine {

    override val format: ImageFormat = engine.format
    override val alphaMode: AlphaMode = engine.alphaMode
    override val frameCount: Int = engine.frameCount

    /** The nearest gather is the animation route's; the phase grid serves the rest. */
    private val nearest: Boolean = engine.format == ImageFormat.GIF

    /** The produced size of frame 0 (the SPI facts for the single-canvas callers). */
    override val width: Int = producedGeometry(0).width
    override val height: Int = producedGeometry(0).height

    /** The truncated settle delivers only its fully-derived rows (the prefix rule, B1). */
    override val zeroFillsTailOnSettle: Boolean = false

    /** The per-frame decoded size (the walk per frame — the design's animated-GIF route). */
    override fun frameSize(frame: Int): ImageSize = producedGeometry(frame)

    private fun planFor(frame: Int): Plan {
        val fs = engine.frameSize(frame)
        val n = Resampler.computeSampleSize(fs.width, fs.height, target.width, target.height)
        val (outW, outH) = Resampler.sampledSize(fs.width, fs.height, n)
        return Plan(n, outW, outH, fs.width, fs.height)
    }

    private fun producedGeometry(frame: Int): ImageSize {
        val plan = planFor(frame)
        return ImageSize(plan.outW, plan.outH)
    }

    private class Plan(
        val sampleSize: Int,
        val outW: Int,
        val outH: Int,
        val srcW: Int,
        val srcH: Int,
    )

    /** The staged output of [stagedFrame]: the produced pixels, the verdict. */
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
            // retry re-stages in place, byte-identically (mirrored from the
            // resampled wrapper).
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
            staged.copyInto(dst, offset + written * stride, cursors[frame] * stagedOutW * 4, (cursors[frame] + 1) * stagedOutW * 4)
            cursors[frame]++
            written++
        }
        if (cursors[frame] >= stagedRows) {
            val verdict = failure ?: EngineStatus.Done
            latches[frame] = verdict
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
     * previously read frame is latched `Done` and would otherwise write
     * nothing), drives it to a TERMINAL verdict per the SPI read protocol
     * (B1 — the BMP/WBMP engines answer a non-terminal `Rows` with rows
     * already written and settle only on the next call), then gathers per
     * the plan. The verdict handling mirrors [ResampledEngine.stage] row
     * for row; only the composition differs (the gather instead of the box
     * filter + cut).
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
            // The SPI read protocol (the driver's consumption, mirrored): ask
            // until a TERMINAL verdict — BMP/WBMP answer a non-terminal `Rows`
            // on truncation and settle only on the NEXT call. maxRows stays >= 1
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
                staged = compose(buffer, plan, plan.outH)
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
                // OutOfMemory without settle, and the next read re-stages —
                // the inner already rolled its own pass back).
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
                    // delivery = the gathered output rows FULLY derived from them
                    // (a delivered row needs its gathered source row decoded).
                    // kodec.h: the settled count is the truthful deliverable row
                    // count, in the wrapper's OUTPUT space.
                    val outRows = deliverableGatheredRows(topRows, fs.height, plan.sampleSize, plan.outH, nearest)
                    staged = compose(buffer, plan, outRows)
                    stagedRows = outRows
                    stagedTruthRows = outRows
                } else {
                    // A NON-TOP prefix (a bottom-up BMP / ICO-DIB: the decoded rows
                    // are a bottom suffix lifted at their positions): mirror the
                    // bare engines — deliver the FULL gather of the lifted image
                    // (the never-decoded top rows gather as their transparent
                    // canvas state), and the settled count = the inner decoded
                    // count (the T2 convention: rows wherever they are).
                    staged = compose(buffer, plan, plan.outH)
                    stagedRows = plan.outH
                    stagedTruthRows = decodedRows
                }
                stagedStatus = status
            }
        }
    }

    /** Gathers the first [rows] output rows of the staged source per the plan. */
    private fun compose(src: ByteArray, plan: Plan, rows: Int): ByteArray {
        val out = ByteArray(plan.outW * 4 * rows)
        gatherRgba(src, plan.srcW, plan.srcH, plan.sampleSize, plan.outW, plan.outH, rows, nearest, out)
        return out
    }
}
