package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat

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
) : ImageEngine {

    override val format: ImageFormat = ImageFormat.BMP

    /** The declared bits per pixel (the ICO engine's alpha-classification input). */
    internal val bitsPerPixel: Int get() = bpp

    /**
     * Embedded-ICO state: the AND mask (1 bpp, 32-bit-padded rows, XOR row order) is
     * pulled after the last XOR row and applied to the staging before any row is
     * delivered (32-bpp entries carry a real alpha channel and ignore their mask).
     */
    private val andMaskBytes = (((width + 31L) / 32L) * 4L * height).toInt()
    private var frameResolved = false

    /** The delivery cursor (image rows handed out in the current read sequence). */
    private var row = 0

    /** The pixel bytes of one row (`width × 4`). */
    private val pixelWidth = width * 4

    /** Decoded rows by IMAGE index (`null` = not decoded yet); retained for re-arms. */
    private val staging = arrayOfNulls<ByteArray>(height)

    /** How many FILE rows the uncompressed decoder has consumed. */
    private var fileRowsConsumed = 0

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
            while (target < height) {
                when (decodeMore(target)) {
                    StageResult.STAGED -> target++
                    StageResult.EXHAUSTED -> return settle(dst, offset, stride, EngineStatus.IncompleteInput)
                    StageResult.CORRUPT -> return settle(dst, offset, stride, EngineStatus.InvalidInput)
                }
            }
            if (bitsPerPixel != 32) {
                // The AND mask trails the XOR rows on the stream; a truncated mask
                // applies the complete rows it holds (parity with the predecessor's
                // decodeIcoMask early-return) and the frame settles IncompleteInput
                // with the DECODED-row count.
                val mask = pullBytesAtMost(andMaskBytes)
                applyAndMask(mask)
                if (mask.size < andMaskBytes) {
                    return settle(dst, offset, stride, EngineStatus.IncompleteInput)
                }
            }
        }
        var written = 0
        while (true) {
            val next = row + written
            if (next >= height) {
                row = height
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
     * The settled lift (the native whole-input semantics): writes every remaining row
     * at its position — the decoded ones from the staging, the never-decoded ones as
     * zero fill — and the verdict reports the DECODED-row count (the native whole-input
     * `*rows = region_delivered`), so the whole-input driver regime lands on the
     * truthful decodedRows through the settled() formula.
     */
    private fun settle(dst: ByteArray, offset: Int, stride: Int, verdict: EngineStatus): EngineRead {
        var placed = 0
        for (idx in row until height) {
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
        row = height
        latched = verdict
        // The orientation truth: a bottom-up truncation decodes a BOTTOM suffix
        // (file rows fill slots height−1−f) — no decoded row is contiguous from
        // the top; a top-down truncation is a true top prefix.
        return EngineRead(verdict, decoded, if (topDown) decoded else 0)
    }

    /** The decoded-row truth at this moment: staged image rows (each counted once). */
    private fun decodedRowCount(): Int = staging.count { it != null }

    override fun restart(frame: Int) {
        if (frame != 0) return // single-frame engine: the driver guards the range
        // Re-arm (design §6.2): the cursor returns to row 0 and a latched verdict is
        // cleared; the staging is retained so the re-armed read re-delivers the decoded
        // rows byte-identically.
        row = 0
        latched = null
    }

    override fun close() {
        scratch.clear()
    }

    /** Stages the pixel row for [targetImageRow] (or reports why it cannot). */
    private fun decodeMore(targetImageRow: Int): StageResult {
        if (targetImageRow < height && staging[targetImageRow] != null) return StageResult.STAGED
        return if (rle == 0) decodeUncompressedMore(targetImageRow) else decodeRleMore(targetImageRow)
    }

    private enum class StageResult { STAGED, EXHAUSTED, CORRUPT }

    // ── uncompressed rows ───────────────────────────────────────────────────

    private fun decodeUncompressedMore(targetImageRow: Int): StageResult {
        while (fileRowsConsumed < height) {
            val fileRow = fileRowsConsumed++
            val slot = if (topDown) fileRow else height - 1 - fileRow
            if (staging[slot] == null) {
                val bytes = pullRowBytes(fileRowStride) ?: return StageResult.EXHAUSTED
                staging[slot] = decodePixels(bytes, 0, fileRowStride)
            }
            if (staging[targetImageRow] != null) return StageResult.STAGED
        }
        return StageResult.EXHAUSTED
    }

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

    private fun decodeRleMore(targetImageRow: Int): StageResult {
        if (rleDone || rleCorrupt) {
            // Everything the bitmap painted is already staged (EOB stage-black-from or
            // the corrupt lift): the target stays unfilled → exhausted.
            return if (staging[targetImageRow] != null) StageResult.STAGED else StageResult.EXHAUSTED
        }
        if (staging[targetImageRow] != null) return StageResult.STAGED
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
            if (rleY >= height) {
                stagePending()
                stageBlackFrom(rleY)
                rleDone = true
                return if (staging[targetImageRow] != null) StageResult.STAGED else StageResult.EXHAUSTED
            }
            if (pendingRow == null) {
                pendingFileRow = rleY
                pendingRow = blackRow()
            }
            val op = (pullByte() ?: return if (staging[targetImageRow] != null) {
                StageResult.STAGED
            } else StageResult.EXHAUSTED).toInt() and 0xFF
            if (op != 0) { // encoded run: `op` pixels from one index byte (nibble pairs for RLE4)
                val index = (pullByte() ?: return if (staging[targetImageRow] != null) {
                    StageResult.STAGED
                } else StageResult.EXHAUSTED).toInt()
                paintRun(pendingRow!!, index, op)
                justAutoStaged = rleX >= width
                if (rleX >= width) stagePending()
                if (staging[targetImageRow] != null) return StageResult.STAGED
                continue
            }
            val escape = (pullByte() ?: return if (staging[targetImageRow] != null) {
                StageResult.STAGED
            } else StageResult.EXHAUSTED).toInt() and 0xFF
            when (escape) {
                0 -> if (justAutoStaged) {
                    justAutoStaged = false // redundant: the previous op filled the row exactly
                } else {
                    stagePending() // end of line — a bare EOL ends a blank line and advances
                }
                1 -> { // end of bitmap: the rest of the frame is the black fill
                    stagePending()
                    stageBlackFrom(rleY) // rleY is already the first unpainted row
                    rleDone = true
                    return if (staging[targetImageRow] != null) StageResult.STAGED else StageResult.EXHAUSTED
                }
                2 -> { // delta: the position moves dx right and dy up FROM the current position
                    val dx = (pullByte() ?: return if (staging[targetImageRow] != null) {
                        StageResult.STAGED
                    } else StageResult.EXHAUSTED).toInt()
                    val dy = (pullByte() ?: return if (staging[targetImageRow] != null) {
                        StageResult.STAGED
                    } else StageResult.EXHAUSTED).toInt()
                    if (rleX + dx > width) {
                        rleCorrupt = true
                        stagePending()
                        return StageResult.CORRUPT
                    }
                    val fromX = rleX
                    justAutoStaged = false
                    if (dy > 0) {
                        val current = pendingFileRow // the row being abandoned
                        stagePending() // stages it (its unpainted tail is black); rleY = current + 1
                        rleX = fromX + dx // the landing column is relative to where we were
                        stageBlackFrom(current + 1, current + dy - 1) // the rows jumped over
                        rleY = minOf(current + dy, height)
                        if (rleY >= height) {
                            rleDone = true
                            return if (staging[targetImageRow] != null) StageResult.STAGED else StageResult.EXHAUSTED
                        }
                    } else {
                        rleX = fromX + dx
                    }
                }
                else -> { // absolute mode: `escape` literal indices, padded to even bytes
                    val payload = pullBytes(absolutePayloadBytes(escape)) ?: return if (staging[targetImageRow] != null) {
                        StageResult.STAGED
                    } else StageResult.EXHAUSTED
                    paintAbsolute(pendingRow!!, payload, escape)
                    justAutoStaged = rleX >= width
                    if (rleX >= width) stagePending()
                    if (staging[targetImageRow] != null) return StageResult.STAGED
                }
            }
        }
    }

    /** Absolute-mode payload bytes for [count] indices, padded to even (the spec's rule). */
    private fun absolutePayloadBytes(count: Int): Int =
        when (rle) {
            1 -> count + (count and 1)
            else -> ((count + 1) / 2) + (((count + 1) / 2) and 1)
        }

    /** AND bit 1 → the pixel turns fully transparent (0, 0, 0, 0); bit 0 → the XOR color. */
    private fun applyAndMask(mask: ByteArray) {
        val rowBytes = (width + 31) / 32 * 4
        val rowsApplied = mask.size / rowBytes // a truncated mask applies its complete rows
        for (fileRow in 0 until rowsApplied) {
            val imageRow = height - 1 - fileRow // the mask shares the XOR row order
            val staged = staging[imageRow] ?: continue
            for (x in 0 until width) {
                val bit = (mask[fileRow * rowBytes + (x shr 3)].toInt() shr (7 - (x and 7))) and 1
                if (bit == 1) {
                    val o = x * 4
                    staged[o] = 0; staged[o + 1] = 0; staged[o + 2] = 0; staged[o + 3] = 0
                }
            }
        }
    }

    /** Pulls up to [count] bytes (short only at the source's end). */
    private fun pullBytesAtMost(count: Int): ByteArray {
        val out = ByteArray(count)
        var have = 0
        while (have < count) {
            val b = pullByte() ?: break
            out[have++] = b
        }
        return if (have == count) out else out.copyOf(have)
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

    /** Stages the pending row at the slot its FILE row maps to, advancing to the next row. */
    private fun stagePending() {
        val pixels = pendingRow ?: return
        val slot = if (topDown) pendingFileRow else height - 1 - pendingFileRow
        if (slot in 0 until height && staging[slot] == null) staging[slot] = pixels
        pendingRow = null
        rleY++
        rleX = 0
    }

    /** Stages the black fill for every row whose FILE row is [fileRow] or later, through [through]. */
    private fun stageBlackFrom(fileRow: Int, through: Int = height - 1) {
        for (candidate in fileRow..through) {
            val slot = if (topDown) candidate else height - 1 - candidate
            if (slot in 0 until height && staging[slot] == null) staging[slot] = sharedBlackRow()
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

    /** Paints `count` pixels at the cursor from one RLE index byte (nibble pairs for RLE4), clamped at the width. */
    private fun paintRun(row: ByteArray, index: Int, count: Int) {
        val hi = (index.toInt() shr 4) and 0xF
        val lo = index.toInt() and 0xF
        repeat(count) { step ->
            if (rleX < width) {
                val index4 = if (step % 2 == 0) hi else lo
                placeIndexed(row, rleX, if (rle == 2) index4 else index and 0xFF)
                rleX++
            }
        }
    }

    /** Paints `count` literal indices (RLE4 alternates nibbles, high first), clamped at the width. */
    private fun paintAbsolute(row: ByteArray, payload: ByteArray, count: Int) {
        repeat(count) { step ->
            if (rleX < width) {
                if (rle == 1) {
                    placeIndexed(row, rleX, payload[step].toInt() and 0xFF)
                } else {
                    val byteIndex = step / 2
                    val shift = 4 - (step and 1) * 4
                    placeIndexed(row, rleX, (payload[byteIndex].toInt() shr shift) and 0xF)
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

    /** Expands one uncompressed row: palette indices or raw channel bytes → RGBA. */
    private fun decodePixels(bytes: ByteArray, from: Int, stride: Int): ByteArray {
        val row = ByteArray(pixelWidth)
        when (bpp) {
            1 -> for (x in 0 until width) {
                val bit = (bytes[from + (x ushr 3)].toInt() shr (7 - (x and 7))) and 1
                placeIndexed(row, x, bit)
            }
            4 -> for (x in 0 until width) {
                val shift = 4 - (x and 1) * 4
                placeIndexed(row, x, (bytes[from + (x shr 1)].toInt() shr shift) and 0xF)
            }
            8 -> for (x in 0 until width) placeIndexed(row, x, bytes[from + x].toInt() and 0xFF)
            16 -> {
                val masks = masks ?: ChannelMasks(0x7C00, 0x03E0, 0x001F, 0)
                for (x in 0 until width) {
                    val pixel = (bytes[from + x * 2].toInt() and 0xFF) or
                        ((bytes[from + x * 2 + 1].toInt() and 0xFF) shl 8)
                    placeMasked(row, x, pixel, masks)
                }
            }
            24 -> for (x in 0 until width) {
                val o = from + x * 3
                row[x * 4] = bytes[o + 2]; row[x * 4 + 1] = bytes[o + 1]; row[x * 4 + 2] = bytes[o]
                row[x * 4 + 3] = -1
            }
            32 -> {
                val masks = masks ?: ChannelMasks(0x00FF0000, 0x0000FF00, 0x000000FF, 0)
                for (x in 0 until width) {
                    val pixel = (bytes[from + x * 4].toInt() and 0xFF) or
                        ((bytes[from + x * 4 + 1].toInt() and 0xFF) shl 8) or
                        ((bytes[from + x * 4 + 2].toInt() and 0xFF) shl 16) or
                        ((bytes[from + x * 4 + 3].toInt() and 0xFF) shl 24)
                    placeMasked(row, x, pixel, masks)
                }
            }
        }
        return row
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

        fun open(source: RawSource, scratch: Buffer): EngineOpen {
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
            return openDib(source, scratch, reader, dataOffset, embedded = false)
        }

        /**
         * ICO entries (design §6.5): the payload is a bare DIB — no `BM` file header —
         * whose declared height covers the XOR rows PLUS the 1-bit AND-mask rows. The
         * engine decodes the canvas (half the declared height) and stops, leaving the
         * AND-mask rows on the stream for the ICO engine's transparency combination.
         * RLE payloads inside an entry are refused (`Unsupported`): their XOR extent
         * is data-dependent, which would shift the AND mask unpredictably.
         */
        internal fun openEmbeddedDib(source: RawSource, scratch: Buffer): EngineOpen =
            openDib(source, scratch, PullReader(source, scratch), dataOffset = null, embedded = true)

        private fun openDib(
            source: RawSource,
            scratch: Buffer,
            reader: PullReader,
            dataOffset: Long?,
            embedded: Boolean,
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
            return EngineOpen.Ready(
                BmpEngine(
                    source, scratch, alpha, width.toInt(), canvasHeight.toInt(), topDown, bpp, rle,
                    fileRowStride, palette, effectiveMasks, embedded,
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
