package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageSize

/**
 * The BMP engine over the DIB header variants BITMAPCOREHEADER (12), BITMAPINFOHEADER
 * (40), V4 (108) and V5 (124) — each variant parses exactly the fields it carries
 * (compression, bpp, palette, channel masks); any other DIB size refuses as
 * `Unsupported` (truthful: an unimplemented header revision).
 *
 * **Pixel formats**: 1/4/8 bpp palette-indexed (the palette read at open — RGBTRIPLE
 * entries for CORE, RGBQUAD otherwise; `clrUsed` 0 means `1 << bpp`, an oversized
 * `clrUsed` clamps to `1 << bpp`; an index beyond the palette renders OPAQUE BLACK —
 * the spec leaves such pixels undefined and this matches common decoder behaviour);
 * 24 bpp BGR; 32 bpp BGRA (the fourth byte is ignored and the pixel is opaque unless
 * an alpha mask is defined); 16 bpp with the default 5-5-5 masks for `BI_RGB` or
 * explicit BI_BITFIELDS masks (5-6-5 typical); channel values scale to 8 bits with
 * rounding (`(v * 255 + max / 2) / max`). **RLE8/RLE4** decode with the encoded and
 * absolute modes and the escape set `00 00` end-of-line, `00 01` end-of-bitmap,
 * `00 02 dx dy` delta (absolute-mode payloads pad to even bytes — one pad byte for
 * RLE8, nibble packing for RLE4). Pixels the escapes skip, and any row the bitmap ends
 * before painting, decode as OPAQUE BLACK (the spec leaves them undefined). The RLE
 * state machine is bounded by an operation budget (a malformed stream cannot loop) and
 * a delta running past the row width is corruption (`InvalidInput`).
 *
 * **Compression 4/5 (BI_JPEG/BI_PNG)** refuse as `Unsupported`: they carry an embedded
 * JPEG/PNG payload (printer-output formats), not BMP pixel data.
 *
 * **Row order**: a positive height is bottom-up (the file stores the bottom row
 * first), a negative height is top-down — the order flag lives engine-side and the
 * delivery is always image order (top row first). Because bottom-up files store the
 * bottom rows first, a truncated file renders the BOTTOM rows: the partial image shows
 * the picture's bottom, `decodedRows` counting the rendered rows.
 *
 * **Alpha truth**: `alphaMode` is [AlphaMode.OPAQUE] unless V4/V5 channel masks define
 * a non-zero alpha mask, in which case [AlphaMode.UNPREMULTIPLIED] (BMP alpha is
 * straight alpha). A BITMAPINFOHEADER (or CORE) has no alpha at all: pixels are opaque.
 *
 * **D6 discipline + read protocol**: [open] reads the file header, the DIB header and
 * the palette (headers/entries only) and keeps the [RawSource] open; [read] streams
 * rows lazily with the native session's protocol — progress verdicts
 * ([EngineStatus.Rows]) while rows decode, the terminal [EngineStatus.Done] when the
 * frame completes, a settled lift (zero-filled remaining rows,
 * [EngineStatus.IncompleteInput] with the DECODED-row count as the verdict rows) once
 * the stream can make no more progress, terminal repeats with `rows = 0`, and
 * [restart] re-arming (design §6.2). Decoded rows are staged so a re-armed read
 * re-delivers them byte-identically. Corruption (a delta running past the row width,
 * an exhausted RLE operation budget) settles `InvalidInput` with the decoded count.
 *
 * **The sampled row-skip (the row-skip plan)**: opened with a `target`, the engine
 * computes the walk's divisor and stages ONLY the kept rows/columns (the phase grid
 * at the walk's rounded size — the memory budget drops from `width·4·height` to
 * `outWidth·4·outHeight`). The uncompressed rows skip the non-kept file rows on the
 * source (the real IO/CPU skip, top-down and bottom-up alike — the phase grid anchors
 * in IMAGE coordinates, design §4.3); the RLE machine still walks every op (the
 * truncation/corruption truth is the full stream's) but paints kept rows only; the
 * embedded AND mask pulls every mask row and applies the kept pixels only. The
 * settle truth stays the full decode's: the file rows behind the last kept one are
 * verified before Done (§5.3 — a cut bottom margin settles truncated, never a false
 * Done), and the decoded counts live in the sampled space. [SampledEngine] (the full
 * decode + the Kotlin gather) is the executable reference this machine arbitrates
 * against bit-pour-bit.
 */
internal class BmpEngine private constructor(
    private val source: RawSource,
    private val scratch: Buffer,
    override val alphaMode: AlphaMode,
    override val width: Int,
    override val height: Int,
    private val topDown: Boolean,
    private val bpp: Int,
    private val rle: Int, // 0 = none, 1 = RLE8, 2 = RLE4
    private val fileRowStride: Int,
    private val palette: IntArray,
    private val masks: ChannelMasks?,
    private val embedded: Boolean = false,
    /**
     * The sampled row-skip divisor (the row-skip plan; 1 = the full decode).
     * The engine stages ONLY the kept rows (the phase grid `phaseCoord(dy, n,
     * height)`, the walk's rounded size) and, within a kept row, only the kept
     * columns — the staging materializes at `outW·4·outH` instead of
     * `width·4·height`. The non-kept rows are skipped on the stream (the real
     * IO/CPU skip for the uncompressed rows) and the RLE machine still walks
     * every op (the truncation truth stays the full stream's), painting kept
     * rows only. `width`/`height` stay the ENCODED canvas; [producedSize]
     * answers the sampled geometry.
     */
    private val sampleSize: Int = 1,
) : ImageEngine {

    override val format: ImageFormat = ImageFormat.BMP

    /** The declared bits per pixel (the ICO engine's alpha-classification input). */
    internal val bitsPerPixel: Int get() = bpp

    /**
     * The sampled grid: the produced geometry (the walk's rounded size, the
     * same `rounded_dim` the native uses, sampled_grid.h) and the phase maps
     * — the image row ↔ sampled-row index and the encoded column ↔ sampled-
     * column index (`-1` = not kept). At `sampleSize == 1` both maps are the
     * identity: every shape below runs the v1 code path exactly.
     */
    internal val outWidth: Int = Resampler.roundedDimension(width, sampleSize)
    internal val outHeight: Int = Resampler.roundedDimension(height, sampleSize)
    private val rowToSampled = IntArray(height) { -1 }
    private val columnToSampled = IntArray(width) { -1 }

    init {
        for (dy in 0 until outHeight) rowToSampled[phaseCoord(dy, sampleSize, height)] = dy
        for (dx in 0 until outWidth) columnToSampled[phaseCoord(dx, sampleSize, width)] = dx
    }

    /** The produced (sampled) geometry of the single frame. */
    override fun producedSize(frame: Int): ImageSize = ImageSize(outWidth, outHeight)

    /**
     * Embedded-ICO state: the AND mask (1 bpp, 32-bit-padded rows, XOR row order) is
     * pulled after the last XOR row and applied to the staging before any row is
     * delivered (32-bpp entries carry a real alpha channel and ignore their mask).
     */
    private var frameResolved = false

    /** The delivery cursor (produced rows handed out in the current read sequence). */
    private var row = 0

    /** The pixel bytes of one produced row (`outWidth × 4`). */
    private val pixelWidth = outWidth * 4

    /**
     * Decoded KEPT rows by SAMPLED index (`null` = not decoded yet); retained
     * for re-arms. The staging is `outHeight` rows of `outWidth` pixels — the
     * sampled staging envelope (the row-skip plan's memory budget), never the
     * encoded canvas.
     */
    private val staging = arrayOfNulls<ByteArray>(outHeight)

    /** How many FILE rows the uncompressed decoder has consumed. */
    private var fileRowsConsumed = 0

    /**
     * Whether the pixel-plane tail behind the last kept row was verified
     * (the settle matrix §5.3: the bytes after the last kept row must exist
     * before the frame concludes Done — a file cut in its bottom margin never
     * turns falsely Done; at `sampleSize == 1` every row is kept and the
     * verification is trivially satisfied by the decode itself).
     */
    private var tailVerified = false

    /** The latched terminal verdict; repeats with `rows = 0` until [restart]. */
    private var latched: EngineStatus? = null

    // The RLE state machine (FILE coordinates: `rleY` 0 = the first stored row).
    private var rleX = 0
    /** Whether the previous op auto-staged a full-width row (only then is an EOL redundant). */
    private var justAutoStaged = false
    private var rleY = 0
    private var rleDone = false
    private var rleCorrupt = false
    private var rleBudget = 0L
    private var pendingFileRow = 0

    /**
     * Whether the machine has begun the row at [pendingFileRow] (an op arrived
     * for it). A KEPT row allocates [pendingRow] (sampled width) at the start;
     * a skipped row runs pending with `pendingRow = null` — the machine walks,
     * nothing materializes.
     */
    private var pendingStarted = false
    private var pendingRow: ByteArray? = null

    override fun read(frame: Int, dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead {
        if (frame != 0) return EngineRead(EngineStatus.InvalidArgument, 0) // single-frame engine
        if (maxRows < 1) return EngineRead(EngineStatus.InvalidArgument, 0)
        latched?.let { return EngineRead(it, 0) } // terminal repeat: rows = 0
        if (embedded && !frameResolved) {
            // The embedded frame resolves atomically: the XOR rows decode, then the
            // AND mask pulls (it trails them on the stream) and applies BEFORE any
            // row is delivered — no unmasked row can escape. (The delivery cursor
            // `row` stays 0: the rows serve after the mask.)
            frameResolved = true
            var target = 0
            while (target < outHeight) {
                when (decodeMore(target)) {
                    StageResult.STAGED -> target++
                    StageResult.EXHAUSTED -> return settle(dst, offset, stride, EngineStatus.IncompleteInput)
                    StageResult.CORRUPT -> return settle(dst, offset, stride, EngineStatus.InvalidInput)
                }
            }
            // The XOR plane's tail behind the last kept row must be consumed
            // BEFORE the AND mask pulls (the mask trails the XOR rows on the
            // stream — pulling early would read XOR bytes as mask bits). The
            // same settle-matrix truth as the standalone tail verification;
            // idempotent (a later Done-time call finds nothing left).
            when (verifyTail()) {
                TailResult.Verified -> {}
                TailResult.Truncated -> return settle(dst, offset, stride, EngineStatus.IncompleteInput)
                TailResult.Corrupt -> return settle(dst, offset, stride, EngineStatus.InvalidInput)
            }
            tailVerified = true
            if (bitsPerPixel != 32) {
                // The AND mask trails the XOR rows on the stream; a truncated mask
                // applies the complete rows it holds (parity with the predecessor's
                // decodeIcoMask early-return) and the frame settles IncompleteInput
                // with the DECODED-row count. The mask rows are pulled row-wise and
                // applied to the KEPT rows/columns only — the sampled grid decides
                // what decodes, the stream decides what existed.
                if (!applyAndMaskStreaming()) {
                    return settle(dst, offset, stride, EngineStatus.IncompleteInput)
                }
            }
        }
        var written = 0
        while (true) {
            val next = row + written
            if (next >= outHeight) {
                // The settle matrix §5.3: before the frame concludes Done, the
                // pixel-plane tail behind the last kept row must exist on the
                // stream (the v1 full decode always staged it — the parity rule;
                // a file cut in its bottom margin settles truncated, never a
                // false Done). The cursor advances FIRST (the rows this call
                // delivered count toward it): a settled tail truncation
                // zero-fills only beyond the delivered rows, and the verdict
                // reports the kept rows actually decoded.
                row = next
                if (!tailVerified) {
                    tailVerified = true
                    when (verifyTail()) {
                        TailResult.Verified -> {}
                        TailResult.Truncated -> return settle(dst, offset, stride, EngineStatus.IncompleteInput)
                        TailResult.Corrupt -> return settle(dst, offset, stride, EngineStatus.InvalidInput)
                    }
                }
                row = outHeight
                latched = EngineStatus.Done
                return EngineRead(EngineStatus.Done, written) // the final delivery
            }
            if (written >= maxRows) {
                row = next
                return EngineRead(EngineStatus.Rows, written) // progress; call again
            }
            val staged = staging[next]
            if (staged != null) {
                staged.copyInto(dst, offset + written * stride, 0, pixelWidth)
                written++
                continue
            }
            when (decodeMore(next)) {
                StageResult.STAGED -> continue
                StageResult.EXHAUSTED -> {
                    // With progress this call: report it — the next call settles.
                    if (written > 0) {
                        row = next
                        return EngineRead(EngineStatus.Rows, written)
                    }
                    return settle(dst, offset, stride, EngineStatus.IncompleteInput)
                }
                StageResult.CORRUPT -> return settle(dst, offset, stride, EngineStatus.InvalidInput)
            }
        }
    }

    /**
     * The settled lift (the native whole-input semantics): writes every remaining
     * PRODUCED row at its position — the decoded ones from the staging, the
     * never-decoded ones as zero fill — and the verdict reports the DECODED-row
     * count (the native whole-input `*rows = region_delivered`), so the whole-input
     * driver regime lands on the truthful decodedRows through the settled() formula.
     */
    private fun settle(dst: ByteArray, offset: Int, stride: Int, verdict: EngineStatus): EngineRead {
        var placed = 0
        for (idx in row until outHeight) {
            val start = offset + placed * stride
            val pixels = staging[idx]
            if (pixels != null) {
                pixels.copyInto(dst, start, 0, pixelWidth)
            } else {
                for (i in 0 until pixelWidth) dst[start + i] = 0
            }
            placed++
        }
        val decoded = decodedRowCount()
        row = outHeight
        latched = verdict
        // The orientation truth: a bottom-up truncation decodes a BOTTOM suffix
        // (file rows fill slots height−1−f) — no decoded row is contiguous from
        // the top; a top-down truncation is a true top prefix. In the SAMPLED
        // space the same rule holds: the kept rows of a bottom-up file decode
        // from the sampled bottom (dy = outHeight−1 downward).
        return EngineRead(verdict, decoded, if (topDown) decoded else 0)
    }

    /** The decoded-row truth at this moment: staged produced rows (each counted once). */
    private fun decodedRowCount(): Int = staging.count { it != null }

    override fun restart(frame: Int) {
        if (frame != 0) return // single-frame engine: the driver guards the range
        // Re-arm (design §6.2): the cursor returns to row 0 and a latched verdict is
        // cleared; the staging is retained so the re-armed read re-delivers the decoded
        // rows byte-identically. The TAIL state re-arms with it (the row-skip plan): a
        // tail-truncated frame re-verifies on the re-read and settles truncated again —
        // never a false Done (T4-B5: the re-read re-settles truthfully). The
        // verification itself is idempotent on a completed plane (nothing left to
        // skip/walk) and truthful on a cut one (the skip/walk fails again).
        row = 0
        latched = null
        tailVerified = false
    }

    override fun close() {
        scratch.clear()
    }

    /**
     * The staged footprint in bytes (the row-skip plan's memory-budget probe):
     * the staged KEPT rows plus the pending RLE row and the shared black fill —
     * the engine's whole pixel materialization. The sampled engine holds
     * `outWidth·4·outHeight` (+ at most one pending row), never the encoded
     * canvas; the memory-budget suite measures this against `4·width·height`.
     */
    internal val stagedBytes: Long
        get() {
            var total = 0L
            for (row in staging) if (row != null) total += row.size
            pendingRow?.let { total += it.size }
            sharedBlackFill?.let { total += it.size }
            return total
        }

    /** Stages the pixel row for [targetSampledRow] (or reports why it cannot). */
    private fun decodeMore(targetSampledRow: Int): StageResult {
        if (targetSampledRow < outHeight && staging[targetSampledRow] != null) return StageResult.STAGED
        return if (rle == 0) decodeUncompressedMore(targetSampledRow) else decodeRleMore(targetSampledRow)
    }

    private enum class StageResult { STAGED, EXHAUSTED, CORRUPT }

    // ── uncompressed rows ───────────────────────────────────────────────────

    /**
     * Stages the KEPT row for [targetSampledRow]: the file rows advance in
     * stream order; the non-kept ones are skipped on the source (`skipBytes` —
     * the real IO skip, no decode, no allocation), the kept ones decode their
     * kept columns only. The staged set at any moment is exactly the kept rows
     * the stream delivered so far. The source cursor advances only past
     * VERIFIED rows: a failing pull/skip leaves it at the failing row (the
     * truncation truth persists through restart, the fix round 2's rule).
     */
    private fun decodeUncompressedMore(targetSampledRow: Int): StageResult {
        while (fileRowsConsumed < height) {
            val fileRow = fileRowsConsumed
            val imageRow = if (topDown) fileRow else height - 1 - fileRow
            val sampled = rowToSampled[imageRow]
            if (sampled >= 0) {
                val bytes = pullRowBytes(fileRowStride) ?: return StageResult.EXHAUSTED
                fileRowsConsumed++
                if (staging[sampled] == null) staging[sampled] = decodeKeptRow(bytes)
            } else {
                if (!skipBytes(fileRowStride.toLong())) return StageResult.EXHAUSTED
                fileRowsConsumed++
            }
            if (staging[targetSampledRow] != null) return StageResult.STAGED
        }
        return StageResult.EXHAUSTED
    }

    /**
     * The tail check before Done (the settle matrix §5.3): the file rows
     * behind the last kept one must exist on the stream — skipped, never
     * decoded. At `sampleSize == 1` every row was kept: the decode itself
     * consumed the whole plane and this returns verified without reading.
     *
     * The state machine's rule (the fix round 2): the source cursor advances
     * only past VERIFIED rows — a failing skip leaves it AT the failing row,
     * so every re-read re-attempts the same skip and fails again (the
     * truncation truth persists through restart; a cursor advanced past a
     * failing skip would let a later re-verification pass and conclude a
     * false Done). The machine corruption persists identically: a corrupt
     * tail settles corrupt on every re-read.
     */
    private fun verifyTail(): TailResult {
        if (rleCorrupt) return TailResult.Corrupt // the machine state persists through restart
        if (rle == 0) {
            while (fileRowsConsumed < height) {
                if (!skipBytes(fileRowStride.toLong())) return TailResult.Truncated
                fileRowsConsumed++
            }
            return TailResult.Verified
        }
        // The RLE machine still has ops to walk (rows behind the last kept one
        // resolve at their end ops, exactly the rows the v1 decode staged):
        // drive it to its end; a data end mid-row is the truncation, a machine
        // corruption is the corruption.
        rleBudget = 1024L + width.toLong() * height * 2L + height * 8L
        while (!rleDone && !rleCorrupt && rleY < height) {
            if (--rleBudget < 0L) {
                rleCorrupt = true
                stagePending()
                return TailResult.Corrupt
            }
            when (rleStep()) {
                RleStep.DataEnd -> return TailResult.Truncated
                RleStep.Corrupt -> {
                    rleCorrupt = true
                    stagePending()
                    return TailResult.Corrupt
                }
                else -> {}
            }
        }
        return if (rleCorrupt) TailResult.Corrupt else TailResult.Verified
    }

    /** The outcome of the pre-Done tail verification (the settle matrix §5.3). */
    private enum class TailResult { Verified, Truncated, Corrupt }

    /** Discards exactly [count] bytes through the scratch; `false` at a short read. */
    private fun skipBytes(count: Long): Boolean {
        var remaining = count
        while (remaining > 0L) {
            if (scratch.size == 0L && refill() == 0L) return false
            val take = minOf(remaining, scratch.size)
            scratch.skip(take)
            remaining -= take
        }
        return true
    }

    /**
     * Expands one file row into the KEPT columns only: the sampled row of
     * `outWidth` pixels at the phase columns (`phaseCoord(dx, n, width)`).
     * The per-pixel formulas are the full decode's, applied to the grid —
     * the v1 extraction (full row, then `gatherRgba`) minus the full-row
     * materialization.
     */
    private fun decodeKeptRow(bytes: ByteArray): ByteArray {
        val row = ByteArray(pixelWidth)
        for (dx in 0 until outWidth) {
            val x = keptColumns[dx]
            when (bpp) {
                1 -> {
                    val bit = (bytes[x shr 3].toInt() shr (7 - (x and 7))) and 1
                    placeIndexed(row, dx, bit)
                }
                4 -> {
                    val shift = 4 - (x and 1) * 4
                    placeIndexed(row, dx, (bytes[x shr 1].toInt() shr shift) and 0xF)
                }
                8 -> placeIndexed(row, dx, bytes[x].toInt() and 0xFF)
                16 -> {
                    val pixel = (bytes[x * 2].toInt() and 0xFF) or
                        ((bytes[x * 2 + 1].toInt() and 0xFF) shl 8)
                    placeMasked(row, dx, pixel, masks ?: ChannelMasks(0x7C00, 0x03E0, 0x001F, 0))
                }
                24 -> {
                    val o = x * 3
                    row[dx * 4] = bytes[o + 2]; row[dx * 4 + 1] = bytes[o + 1]; row[dx * 4 + 2] = bytes[o]
                    row[dx * 4 + 3] = -1
                }
                32 -> {
                    val pixel = (bytes[x * 4].toInt() and 0xFF) or
                        ((bytes[x * 4 + 1].toInt() and 0xFF) shl 8) or
                        ((bytes[x * 4 + 2].toInt() and 0xFF) shl 16) or
                        ((bytes[x * 4 + 3].toInt() and 0xFF) shl 24)
                    placeMasked(row, dx, pixel, masks ?: ChannelMasks(0x00FF0000, 0x0000FF00, 0x000000FF, 0))
                }
            }
        }
        return row
    }

    /** The encoded column each produced column gathers at (the phase grid). */
    private val keptColumns = IntArray(outWidth) { phaseCoord(it, sampleSize, width) }

    private fun pullRowBytes(stride: Int): ByteArray? {
        val row = ByteArray(stride)
        var have = 0
        while (have < stride) {
            if (scratch.size == 0L && refill() == 0L) return null
            val n = scratch.readAtMostTo(row, have, stride)
            if (n <= 0L) return null
            have += n
        }
        return row
    }

    private fun refill(): Long {
        var total = 0L
        while (total == 0L) {
            val n = source.readAtMostTo(scratch, 8192L)
            if (n <= 0L) break
            total += n
        }
        return total
    }

    // ── RLE ─────────────────────────────────────────────────────────────────

    private fun decodeRleMore(targetSampledRow: Int): StageResult {
        if (rleDone || rleCorrupt) {
            // Everything the bitmap painted is already staged (EOB stage-black-from or
            // the corrupt lift): the target stays unfilled → exhausted.
            return if (staging[targetSampledRow] != null) StageResult.STAGED else StageResult.EXHAUSTED
        }
        if (staging[targetSampledRow] != null) return StageResult.STAGED
        // The anti-loop bound in Long: width·height·2 overflows Int for e.g. 32768².
        rleBudget = 1024L + width.toLong() * height * 2L + height * 8L
        while (true) {
            if (--rleBudget < 0L) {
                // Anti-loop bound exceeded: corruption — the read loop settles
                // InvalidInput (zero-filling the undelivered rows).
                rleCorrupt = true
                stagePending()
                return StageResult.CORRUPT
            }
            when (rleStep()) {
                RleStep.DataEnd -> return if (staging[targetSampledRow] != null) {
                    StageResult.STAGED
                } else StageResult.EXHAUSTED
                RleStep.Corrupt -> {
                    rleCorrupt = true
                    stagePending()
                    return StageResult.CORRUPT
                }
                RleStep.End -> return if (staging[targetSampledRow] != null) {
                    StageResult.STAGED
                } else StageResult.EXHAUSTED
                RleStep.Progress -> if (staging[targetSampledRow] != null) return StageResult.STAGED
            }
        }
    }

    /** One RLE op's outcome (the machine's verdicts, the callers settle). */
    private enum class RleStep { Progress, End, DataEnd, Corrupt }

    /**
     * Processes ONE op of the RLE stream (the v1 machine, walked op for op —
     * the stream truth is the full decode's, never the grid's). The machine
     * PAINTS only kept rows (`pendingRow` is allocated sampled-width for a
     * kept file row, stays null for a skipped one) and only kept columns
     * ([columnToSampled] gates [placeIndexed]); the cursor `rleX`, the escape
     * semantics and the row resolution are untouched — the deltas and the end
     * ops of the rows the grid skipped still resolve exactly as the v1 decode
     * resolved them.
     */
    private fun rleStep(): RleStep {
        if (rleY >= height) {
            stagePending()
            stageBlackFrom(rleY)
            rleDone = true
            return RleStep.End
        }
        if (!pendingStarted) {
            pendingFileRow = rleY
            pendingStarted = true
            val imageRow = if (topDown) rleY else height - 1 - rleY
            pendingRow = if (rowToSampled[imageRow] >= 0) blackRow() else null
        }
        val op = (pullByte() ?: return RleStep.DataEnd).toInt() and 0xFF
        if (op != 0) { // encoded run: `op` pixels from one index byte (nibble pairs for RLE4)
            val index = pullByte() ?: return RleStep.DataEnd
            paintRun(pendingRow, index.toInt(), op)
            justAutoStaged = rleX >= width
            if (rleX >= width) stagePending()
            return RleStep.Progress
        }
        val escape = (pullByte() ?: return RleStep.DataEnd).toInt() and 0xFF
        return when (escape) {
            0 -> {
                if (justAutoStaged) {
                    justAutoStaged = false // redundant: the previous op filled the row exactly
                } else {
                    stagePending() // end of line — a bare EOL ends a blank line and advances
                }
                RleStep.Progress
            }
            1 -> { // end of bitmap: the rest of the frame is the black fill
                stagePending()
                stageBlackFrom(rleY) // rleY is already the first unpainted row
                rleDone = true
                RleStep.End
            }
            2 -> { // delta: the position moves dx right and dy up FROM the current position
                val dx = pullByte() ?: return RleStep.DataEnd
                val dy = pullByte() ?: return RleStep.DataEnd
                if (rleX + dx.toInt() > width) return RleStep.Corrupt
                val fromX = rleX
                justAutoStaged = false
                if (dy.toInt() > 0) {
                    val current = pendingFileRow // the row being abandoned
                    stagePending() // stages it (its unpainted tail is black); rleY = current + 1
                    rleX = fromX + dx.toInt() // the landing column is relative to where we were
                    stageBlackFrom(current + 1, current + dy.toInt() - 1) // the rows jumped over
                    rleY = minOf(current + dy.toInt(), height)
                    if (rleY >= height) {
                        rleDone = true
                        return RleStep.End
                    }
                } else {
                    rleX = fromX + dx.toInt()
                }
                RleStep.Progress
            }
            else -> { // absolute mode: `escape` literal indices, padded to even bytes
                val payload = pullBytes(absolutePayloadBytes(escape)) ?: return RleStep.DataEnd
                paintAbsolute(pendingRow, payload, escape)
                justAutoStaged = rleX >= width
                if (rleX >= width) stagePending()
                RleStep.Progress
            }
        }
    }

    /** Absolute-mode payload bytes for [count] indices, padded to even (the spec's rule). */
    private fun absolutePayloadBytes(count: Int): Int =
        when (rle) {
            1 -> count + (count and 1)
            else -> ((count + 1) / 2) + (((count + 1) / 2) and 1)
        }

    /**
     * The AND mask, pulled row-wise from the stream (it trails the XOR rows in
     * the same bottom-up row order — the pull consumes every mask row, the
     * stream truth) and applied to the KEPT pixels only. A truncated mask
     * applies the complete rows it holds (the predecessor's decodeIcoMask
     * parity) and the `false` return settles the frame IncompleteInput with
     * the DECODED-row count.
     */
    private fun applyAndMaskStreaming(): Boolean {
        val maskRowBytes = (width + 31) / 32 * 4
        val maskRow = ByteArray(maskRowBytes)
        for (fileRow in 0 until height) {
            var have = 0
            while (have < maskRowBytes) {
                if (scratch.size == 0L && refill() == 0L) return false
                val n = scratch.readAtMostTo(maskRow, have, maskRowBytes)
                if (n <= 0L) return false
                have += n.toInt()
            }
            val imageRow = height - 1 - fileRow // the mask shares the XOR row order
            val sampled = rowToSampled[imageRow]
            val staged = if (sampled >= 0) staging[sampled] else null
            if (staged != null) {
                for (dx in 0 until outWidth) {
                    val x = keptColumns[dx]
                    val bit = (maskRow[x shr 3].toInt() shr (7 - (x and 7))) and 1
                    if (bit == 1) {
                        val o = dx * 4
                        staged[o] = 0; staged[o + 1] = 0; staged[o + 2] = 0; staged[o + 3] = 0
                    }
                }
            }
        }
        return true
    }

    /** The black opaque pixels of one row (a FRESH array — pending rows get painted into). */
    private fun blackRow(): ByteArray {
        val row = ByteArray(pixelWidth)
        for (i in 3 until pixelWidth step 4) row[i] = -1 // opaque
        return row
    }

    /** The shared fill row for staged black rows (read-only once staged, so one array serves all). */
    private var sharedBlackFill: ByteArray? = null

    private fun sharedBlackRow(): ByteArray {
        val existing = sharedBlackFill
        if (existing != null) return existing
        val row = blackRow()
        sharedBlackFill = row
        return row
    }

    /**
     * Stages the pending row at its KEPT slot (the sampled index), advancing to
     * the next row. A skipped file row (no pending row — the machine never
     * allocated one) still advances: the row is resolved exactly as the v1
     * decode resolved it, its (invisible) staging simply never materializes.
     */
    private fun stagePending() {
        val pixels = pendingRow
        if (pixels != null) {
            val imageRow = if (topDown) pendingFileRow else height - 1 - pendingFileRow
            val sampled = if (imageRow in 0 until height) rowToSampled[imageRow] else -1
            if (sampled >= 0 && staging[sampled] == null) staging[sampled] = pixels
            pendingRow = null
        }
        pendingStarted = false
        rleY++
        rleX = 0
    }

    /** Stages the black fill for every row whose FILE row is [fileRow] or later, through [through]. */
    private fun stageBlackFrom(fileRow: Int, through: Int = height - 1) {
        for (candidate in fileRow..through) {
            val imageRow = if (topDown) candidate else height - 1 - candidate
            val sampled = if (imageRow in 0 until height) rowToSampled[imageRow] else -1
            if (sampled >= 0 && staging[sampled] == null) staging[sampled] = sharedBlackRow()
        }
    }

    private fun pullByte(): Byte? {
        val bytes = pullBytes(1) ?: return null
        return bytes[0]
    }

    /** Pulls exactly [count] bytes through the scratch; `null` when the source drains. */
    private fun pullBytes(count: Int): ByteArray? {
        val out = ByteArray(count)
        var have = 0
        while (have < count) {
            if (scratch.size == 0L && refill() == 0L) return null
            val n = scratch.readAtMostTo(out, have, count)
            if (n <= 0L) return null
            have += n
        }
        return out
    }

    /**
     * Paints `count` pixels at the cursor from one RLE index byte (nibble pairs
     * for RLE4), clamped at the width. The cursor advances over every pixel
     * (the op semantics); only the KEPT columns place into [row] (`null` for a
     * skipped row — the machine walks, nothing materializes).
     */
    private fun paintRun(row: ByteArray?, index: Int, count: Int) {
        val hi = (index shr 4) and 0xF
        val lo = index and 0xF
        repeat(count) { step ->
            if (rleX < width) {
                val sampled = columnToSampled[rleX]
                if (row != null && sampled >= 0) {
                    val index4 = if (step % 2 == 0) hi else lo
                    placeIndexed(row, sampled, if (rle == 2) index4 else index and 0xFF)
                }
                rleX++
            }
        }
    }

    /** Paints `count` literal indices (RLE4 alternates nibbles, high first), clamped at the width. */
    private fun paintAbsolute(row: ByteArray?, payload: ByteArray, count: Int) {
        repeat(count) { step ->
            if (rleX < width) {
                val sampled = columnToSampled[rleX]
                if (row != null && sampled >= 0) {
                    if (rle == 1) {
                        placeIndexed(row, sampled, payload[step].toInt() and 0xFF)
                    } else {
                        val byteIndex = step / 2
                        val shift = 4 - (step and 1) * 4
                        placeIndexed(row, sampled, (payload[byteIndex].toInt() shr shift) and 0xF)
                    }
                }
                rleX++
            }
        }
        // The pull (`absolutePayloadBytes`) already consumed the 16-bit word pad —
        // exactly once, independent of how the source chunks.
    }

    /** Places one palette-indexed pixel at [x] (beyond-palette indices render opaque black). */
    private fun placeIndexed(row: ByteArray, x: Int, index: Int) {
        val rgba = if (index < palette.size) palette[index] else OPAQUE_BLACK
        row[x * 4] = ((rgba shr 16) and 0xFF).toByte()
        row[x * 4 + 1] = ((rgba shr 8) and 0xFF).toByte()
        row[x * 4 + 2] = (rgba and 0xFF).toByte()
        row[x * 4 + 3] = ((rgba shr 24) and 0xFF).toByte()
    }

    /** A mask-decoded pixel; an absent alpha mask leaves the pixel opaque. */
    private fun placeMasked(row: ByteArray, x: Int, pixel: Int, masks: ChannelMasks) {
        row[x * 4] = masks.extractByte(pixel, masks.red)
        row[x * 4 + 1] = masks.extractByte(pixel, masks.green)
        row[x * 4 + 2] = masks.extractByte(pixel, masks.blue)
        row[x * 4 + 3] = if (masks.alpha != 0L) masks.extractByte(pixel, masks.alpha) else (-1).toByte()
    }

    companion object {

        /** The overflow-proof absolute per-dimension envelope (see the WBMP engine). */
        private const val ABSOLUTE_DIMENSION = 1 shl 16

        /** The fill for out-of-range palette indices: opaque black (design §6.5). */
        private const val OPAQUE_BLACK = 0xFF000000.toInt()

        fun matches(prefix: ByteArray): Boolean =
            prefix.size >= 2 && prefix[0] == 'B'.code.toByte() && prefix[1] == 'M'.code.toByte()

        fun open(source: RawSource, scratch: Buffer, target: ImageSize? = null): EngineOpen {
            val reader = PullReader(source, scratch)
            // File header: "BM" + fileSize + two reserved u16s + dataOffset.
            val magic = reader.u16le()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the BMP file header is truncated")
            if (magic != 0x4D42) { // "BM" little-endian
                return EngineOpen.Refused(EngineStatus.InvalidInput, "the BMP magic is missing")
            }
            val fileSize = reader.u32le()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the BMP file header is truncated")
            val reserved1 = reader.u16le()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the BMP file header is truncated")
            val reserved2 = reader.u16le()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the BMP file header is truncated")
            if (reserved1 != 0 || reserved2 != 0) {
                return EngineOpen.Refused(EngineStatus.InvalidInput, "the BMP reserved fields must be 0")
            }
            val dataOffset = reader.u32le()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the BMP file header is truncated")
            if (fileSize in 1 until dataOffset) {
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the BMP pixel-data offset ($dataOffset) is past the declared file size ($fileSize)",
                )
            }
            return openDib(source, scratch, reader, dataOffset, embedded = false, target = target)
        }

        /**
         * ICO entries (design §6.5): the payload is a bare DIB — no `BM` file header —
         * whose declared height covers the XOR rows PLUS the 1-bit AND-mask rows. The
         * engine decodes the canvas (half the declared height) and stops, leaving the
         * AND-mask rows on the stream for the ICO engine's transparency combination.
         * RLE payloads inside an entry are refused (`Unsupported`): their XOR extent
         * is data-dependent, which would shift the AND mask unpredictably.
         *
         * [target] is the sampled intent: the divisor is computed from the DIB's OWN
         * geometry (the parsed truth — the directory's declared size is informational),
         * per entry (design §4.1: each entry samples at its own divisor).
         */
        internal fun openEmbeddedDib(source: RawSource, scratch: Buffer, target: ImageSize? = null): EngineOpen =
            openDib(source, scratch, PullReader(source, scratch), dataOffset = null, embedded = true, target = target)

        private fun openDib(
            source: RawSource,
            scratch: Buffer,
            reader: PullReader,
            dataOffset: Long?,
            embedded: Boolean,
            target: ImageSize?,
        ): EngineOpen {
            // DIB header dispatch.
            val headerSize = reader.u32le()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the DIB header is truncated")
            val core = headerSize == 12L
            if (headerSize != 12L && headerSize != 40L && headerSize != 108L && headerSize != 124L) {
                return EngineOpen.Refused(
                    EngineStatus.Unsupported,
                    "a $headerSize-byte DIB header is not supported (CORE=12, INFO=40, V4=108, V5=124)",
                )
            }

            var width: Long
            var signedHeight: Long
            var planes: Int
            var bpp: Int
            var compression: Long = 0
            var clrUsed: Long = 0
            var masks: ChannelMasks? = null

            if (core) {
                width = (reader.u16le() ?: return truncatedDib()).toLong()
                signedHeight = (reader.u16le() ?: return truncatedDib()).toLong()
                planes = reader.u16le() ?: return truncatedDib()
                bpp = reader.u16le() ?: return truncatedDib()
            } else {
                width = reader.i32le() ?: return truncatedDib()
                signedHeight = reader.i32le() ?: return truncatedDib()
                planes = reader.u16le() ?: return truncatedDib()
                bpp = reader.u16le() ?: return truncatedDib()
                compression = reader.u32le() ?: return truncatedDib()
                reader.u32le() ?: return truncatedDib() // imageSize (not authoritative)
                reader.i32le() ?: return truncatedDib() // x pels per meter
                reader.i32le() ?: return truncatedDib() // y pels per meter
                clrUsed = reader.u32le() ?: return truncatedDib()
                reader.u32le() ?: return truncatedDib() // colors important
                if (headerSize == 108L || headerSize == 124L) {
                    if (compression == 3L) {
                        // The channel masks are honoured only under BI_BITFIELDS;
                        // under BI_RGB the fields are ignored (mainstream decoders).
                        val r = reader.u32le() ?: return truncatedDib()
                        val g = reader.u32le() ?: return truncatedDib()
                        val b = reader.u32le() ?: return truncatedDib()
                        val a = reader.u32le() ?: return truncatedDib()
                        masks = ChannelMasks(r, g, b, a)
                    } else {
                        reader.skip(16) // R/G/B/A mask fields, not honoured under this compression
                    }
                    reader.u32le() ?: return truncatedDib() // colour space type
                    reader.skip(36) // CIE XYZ endpoints: 3 × CIEXYZTRIPLE (12 bytes each)
                    reader.u32le() ?: return truncatedDib() // gamma red
                    reader.u32le() ?: return truncatedDib() // gamma green
                    reader.u32le() ?: return truncatedDib() // gamma blue
                    if (headerSize == 124L) {
                        reader.u32le() ?: return truncatedDib() // intent
                        reader.u32le() ?: return truncatedDib() // profile data
                        reader.u32le() ?: return truncatedDib() // profile size (bV5ProfileSize)
                        reader.u32le() ?: return truncatedDib() // reserved
                    }
                }
            }
            if (planes != 1) {
                return EngineOpen.Refused(EngineStatus.InvalidInput, "the BMP planes field must be 1, got $planes")
            }
            if (embedded) {
                // An ICO entry's DIB height covers the XOR rows plus the AND-mask rows
                // (the spec's doubling): the canvas is half of it, always bottom-up.
                if (signedHeight <= 0L || signedHeight % 2L != 0L) {
                    return EngineOpen.Refused(
                        EngineStatus.InvalidInput,
                        "an embedded ICO DIB height must be positive and even (XOR + AND rows), got $signedHeight",
                    )
                }
            }
            val topDown = !embedded && signedHeight < 0
            // A negative height declares a top-down bitmap (the row order flag) —
            // not an invalid dimension.
            val positiveHeight = if (signedHeight < 0) -signedHeight else signedHeight
            val canvasHeight = if (embedded) signedHeight / 2 else positiveHeight
            if (width <= 0 || canvasHeight <= 0) {
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the BMP dimensions must be positive and the height non-zero: ${width}x$signedHeight",
                )
            }
            if (width > ABSOLUTE_DIMENSION || canvasHeight > ABSOLUTE_DIMENSION) {
                return EngineOpen.Refused(
                    EngineStatus.Limit,
                    "the BMP geometry $width×$canvasHeight exceeds the engine's absolute envelope ($ABSOLUTE_DIMENSION)",
                )
            }
            if (bpp !in intArrayOf(1, 4, 8, 16, 24, 32)) {
                return EngineOpen.Refused(EngineStatus.Unsupported, "a $bpp-bpp BMP is not a defined format")
            }

            // Compression dispatch (BI_RGB 0, BI_RLE8 1, BI_RLE4 2, BI_BITFIELDS 3,
            // BI_JPEG 4, BI_PNG 5, BI_ALPHABITFIELDS 6; CORE carries none).
            var masksBytesAfterHeader = 0L
            if (core) {
                compression = 0L // CORE has no compression field: BI_RGB
            } else when (compression) {
                0L -> {}
                1L -> if (embedded) {
                    return EngineOpen.Refused(
                        EngineStatus.Unsupported,
                        "RLE payloads inside an ICO entry are not supported",
                    )
                } else if (bpp != 8) {
                    return EngineOpen.Refused(EngineStatus.InvalidInput, "BI_RLE8 requires 8 bpp, got $bpp")
                }
                2L -> if (embedded) {
                    return EngineOpen.Refused(
                        EngineStatus.Unsupported,
                        "RLE payloads inside an ICO entry are not supported",
                    )
                } else if (bpp != 4) {
                    return EngineOpen.Refused(EngineStatus.InvalidInput, "BI_RLE4 requires 4 bpp, got $bpp")
                }
                3L -> if (bpp != 16 && bpp != 32) {
                    return EngineOpen.Refused(EngineStatus.InvalidInput, "BI_BITFIELDS requires 16 or 32 bpp, got $bpp")
                } else if (headerSize == 40L) {
                    // The three channel masks follow the 40-byte header — exactly three
                    // (the binding re-review's rider: a 4th-mask heuristic mis-decodes
                    // conformant 3-mask files; the 4-mask layout is out of scope).
                    val r = reader.u32le() ?: return truncatedDib()
                    val g = reader.u32le() ?: return truncatedDib()
                    val b = reader.u32le() ?: return truncatedDib()
                    masks = ChannelMasks(r, g, b, 0)
                    masksBytesAfterHeader = 12L
                }
                4L, 5L -> return EngineOpen.Refused(
                    EngineStatus.Unsupported,
                    "a BMP with an embedded JPEG/PNG payload (compression $compression) is not decodable",
                )
                6L -> return EngineOpen.Refused(
                    EngineStatus.Unsupported,
                    "BI_ALPHABITFIELDS (compression 6) is not supported",
                )
                else -> return EngineOpen.Refused(
                    EngineStatus.Unsupported,
                    "BMP compression $compression is not supported",
                )
            }

            // Palette (design §6.2: entries read at open). `clrUsed` 0 → `1 << bpp`
            // for indexed formats; an oversized `clrUsed` clamps (spec).
            val paletteEntries = when {
                bpp > 8 -> 0
                clrUsed > 0 -> clrUsed.coerceAtMost(1L shl bpp).toInt()
                else -> 1 shl bpp
            }
            val entrySize = if (core) 3L else 4L
            val palette = IntArray(paletteEntries)
            repeat(paletteEntries) { index ->
                val blue = reader.byte() ?: return EngineOpen.Refused(
                    EngineStatus.IncompleteInput, "the BMP palette is truncated (entry $index)",
                )
                val green = reader.byte() ?: return EngineOpen.Refused(
                    EngineStatus.IncompleteInput, "the BMP palette is truncated (entry $index)",
                )
                val red = reader.byte() ?: return EngineOpen.Refused(
                    EngineStatus.IncompleteInput, "the BMP palette is truncated (entry $index)",
                )
                if (!core) reader.byte() ?: return EngineOpen.Refused(
                    EngineStatus.IncompleteInput, "the BMP palette is truncated (entry $index)",
                ) // the reserved byte
                palette[index] = ((red.toInt() and 0xFF) shl 16) or
                    ((green.toInt() and 0xFF) shl 8) or
                    (blue.toInt() and 0xFF) or
                    0xFF000000.toInt()
            }

            // 16 bpp without explicit masks: the default 5-5-5 (32 bpp BI_RGB without
            // masks is the plain BGRA layout handled by the defaults below). Masks
            // (from a V4/V5 header or after an INFO header) exist only under
            // BI_BITFIELDS — under BI_RGB they are left null by the gating above.
            // An embedded 32-bpp ICO entry's 4th byte IS the alpha channel (the whole
            // point of 32-bpp icons), so its default masks carry FF000000 alpha.
            val effectiveMasks = when {
                embedded && bpp == 32 && masks == null -> ChannelMasks(0x00FF0000, 0x0000FF00, 0x000000FF, 0xFF000000)
                else -> masks
            }

            // Align the source to the pixel-data offset (the D6 entry end). An embedded
            // entry has no dataOffset: its XOR rows start right after the palette, and
            // the AND-mask rows follow them (the ICO engine reads them there).
            val consumed = (if (embedded) 0L else 14L) + headerSize +
                masksBytesAfterHeader +
                paletteEntries * entrySize
            if (!embedded) {
                val offset = requireNotNull(dataOffset)
                if (offset < consumed) {
                    return EngineOpen.Refused(
                        EngineStatus.InvalidInput,
                        "the BMP pixel-data offset ($offset) is inside the header/palette ($consumed bytes)",
                    )
                }
                if (!reader.skip(offset - consumed)) {
                    return EngineOpen.Refused(
                        EngineStatus.IncompleteInput,
                        "the file ends before the BMP pixel-data offset ($offset)",
                    )
                }
            }

            val fileRowStride = (((width * bpp + 31L) / 32L) * 4L).toInt()
            // An embedded entry declares transparency (32-bpp alpha or the AND mask):
            // straight alpha throughout; standalone BMPs keep their mask-derived mode.
            val alpha = if (embedded) {
                AlphaMode.UNPREMULTIPLIED
            } else {
                effectiveMasks?.takeIf { it.alpha != 0L }?.let { AlphaMode.UNPREMULTIPLIED } ?: AlphaMode.OPAQUE
            }
            val rle = when (compression) {
                1L -> 1
                2L -> 2
                else -> 0
            }
            // The sampled divisor from the DIB's own geometry (the parsed
            // truth — the directory's declaration is informational): the
            // walk's `computeSampleSize`, 1 = the identity (the full decode).
            val sampleSize = target?.let {
                Resampler.computeSampleSize(width.toInt(), canvasHeight.toInt(), it.width, it.height)
            } ?: 1
            return EngineOpen.Ready(
                BmpEngine(
                    source, scratch, alpha, width.toInt(), canvasHeight.toInt(), topDown, bpp, rle,
                    fileRowStride, palette, effectiveMasks, embedded, sampleSize,
                ),
            )
        }

        private fun truncatedDib(): EngineOpen.Refused =
            EngineOpen.Refused(EngineStatus.IncompleteInput, "the DIB header is truncated")

        /** Per-channel extraction masks (the values as stored in the DIB). */
        private data class ChannelMasks(val red: Long, val green: Long, val blue: Long, val alpha: Long) {
            fun extractByte(pixel: Int, mask: Long): Byte {
                if (mask == 0L) return 0
                val bits = mask.countOneBits()
                val shift = mask.countTrailingZeroBits()
                val value = ((pixel.toLong() and mask) shr shift).toInt()
                val max = (1 shl bits) - 1
                val scaled = if (bits >= 8) value shr (bits - 8) else ((value * 255) + max / 2) / max
                return scaled.toByte()
            }
        }
    }
}

/** The outcome of asking the engine to stage one more row. */
private enum class StageResult { STAGED, EXHAUSTED, CORRUPT }
