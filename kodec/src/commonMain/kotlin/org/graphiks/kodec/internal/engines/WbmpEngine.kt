package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageSize

/**
 * The WAP WBMP engine (type 0, the only defined WAP bitmap type — WAP-237-WAEMT-20010515-a
 * §4.5.1, Table 4-5): `Header = TypeField FixHeaderField Width Height` — three multi-byte
 * fields (7-bit groups, the MOST-significant group first, bit 7 = continuation) for type,
 * fix header and then width and height. There is NO extension header for type 0: FixHeaderField bit 7
 * announces one and "extension headers MUST NOT be presented in this format" (Table 4-6),
 * so a set continuation/extension bit is refused as InvalidInput. A conformant type-0
 * header is `00 00 <uintvar width> <uintvar height>` — which is why the format magic is
 * `00 00`.
 *
 * **Polarity mapping (documented choice)**: §4.5.1 "one bit represents a pixel
 * (white=1, black=0); the high bit of each byte is the left-most pixel". kodec renders
 * into 32-bit opaque pixels — a set bit becomes `0xFFFFFFFF` (white) and a clear bit
 * becomes `0xFF000000` (opaque black); WBMP type 0 carries no alpha, so every alpha
 * byte is `FF` ([alphaMode] = [AlphaMode.OPAQUE]). Rows are `ceil(width / 8)` packed
 * bytes each, 0-padded to the byte boundary.
 *
 * **D6 discipline + read protocol**: [open] reads only the header and keeps the
 * [RawSource] open; [read] streams rows lazily with the native session's protocol —
 * progress verdicts ([EngineStatus.Rows]) while rows decode, the terminal
 * [EngineStatus.Done] when the frame completes, a settled lift (zero-filled remaining
 * rows, [EngineStatus.IncompleteInput] with the DECODED-row count as the verdict rows)
 * once the stream can make no more progress, terminal repeats with `rows = 0`, and
 * [restart] re-arming (design §6.2: any frame, any order, twice). Decoded rows are
 * staged so a re-armed read re-delivers them byte-identically.
 *
 * **The sampled row-skip (the row-skip plan)**: opened with a `target`, the engine
 * computes the walk's divisor and stages ONLY the kept rows (the phase grid at the
 * walk's rounded size), each decoding its kept columns only; the non-kept rows are
 * skipped byte-wise on the source — the real IO/CPU skip the format's flat row layout
 * affords (design §5.1: memory `~n²`, CPU real). The settle truth stays the full
 * decode's: the rows behind the last kept one are verified before Done (§5.3), and
 * the settled count is the kept rows the stream delivered. [SampledEngine] is the
 * executable reference this machine arbitrates against bit-pour-bit.
 */
internal class WbmpEngine private constructor(
    private val source: RawSource,
    private val scratch: Buffer,
    override val width: Int,
    override val height: Int,
    /**
     * The sampled row-skip divisor (the row-skip plan; 1 = the full decode).
     * The engine stages ONLY the kept rows (the phase grid `phaseCoord(dy, n,
     * height)`, the walk's rounded size) and, within a kept row, only the kept
     * columns; the non-kept rows are skipped on the source (`skipBytes` — the
     * real IO skip). The staging is `outWidth·4·outHeight`, never the encoded
     * canvas. `width`/`height` stay the ENCODED canvas; [producedSize] answers
     * the sampled geometry.
     */
    private val sampleSize: Int = 1,
) : ImageEngine {

    override val format: ImageFormat = ImageFormat.WBMP

    /** WBMP type 0 declares no alpha channel (design §6.5: `OPAQUE`). */
    override val alphaMode: AlphaMode = AlphaMode.OPAQUE

    /** The delivery cursor: the next PRODUCED row to hand out in the current read sequence. */
    private var row = 0

    /** The sampled geometry: the produced size and the phase column grid. */
    internal val outWidth: Int = Resampler.roundedDimension(width, sampleSize)
    internal val outHeight: Int = Resampler.roundedDimension(height, sampleSize)
    private val keptColumns = IntArray(outWidth) { phaseCoord(it, sampleSize, width) }

    /** The produced (sampled) geometry of the single frame. */
    override fun producedSize(frame: Int): ImageSize = ImageSize(outWidth, outHeight)

    /** The packed byte width of one bitmap row (`ceil(width / 8)`). */
    private val rowBytes = (width + 7) / 8

    /** The pixel bytes of one produced row (`outWidth × 4`). */
    private val pixelWidth = outWidth * 4

    /**
     * The decoded KEPT rows, in image order (WBMP is top-down: the file rows
     * and the sampled rows advance together) — `staging[dy]` is the dy-th
     * kept row. Retained so a re-armed read re-delivers byte-identically.
     */
    private val staging = ArrayList<ByteArray>()

    /** How many FILE rows the decoder has consumed (kept and skipped alike). */
    private var fileRowsConsumed = 0

    /**
     * Whether the tail behind the last kept row was verified (the settle
     * matrix §5.3 — the bytes after the last kept row must exist before the
     * frame concludes Done; at `sampleSize == 1` the decode itself consumed
     * every row and the verification is trivially satisfied).
     */
    private var tailVerified = false

    /** The latched terminal verdict; repeats with `rows = 0` until [restart]. */
    private var latched: EngineStatus? = null

    /** One packed row, allocated lazily at the first read (open allocates nothing). */
    private var packed: ByteArray? = null

    override fun read(frame: Int, dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead {
        if (frame != 0) return EngineRead(EngineStatus.InvalidArgument, 0) // single-frame engine
        if (maxRows < 1) return EngineRead(EngineStatus.InvalidArgument, 0)
        latched?.let { return EngineRead(it, 0) } // terminal repeat: rows = 0
        var written = 0
        while (true) {
            val next = row + written
            if (next >= outHeight) {
                // The settle matrix §5.3: the rows behind the last kept one
                // must exist on the stream (the v1 full decode always pulled
                // them) — a file cut in its bottom margin settles truncated,
                // never a false Done. The cursor advances FIRST (the rows
                // this call delivered count toward it): a settled tail
                // truncation zero-fills only beyond the delivered rows, and
                // the verdict reports the kept rows actually decoded.
                row = next
                if (!tailVerified) {
                    tailVerified = true
                    // The source cursor advances only past VERIFIED rows (the
                    // fix round 2's rule): a failing skip leaves it at the
                    // failing row — every re-read re-attempts the same skip
                    // and settles truncated again, never a false Done.
                    while (fileRowsConsumed < height) {
                        if (!skipBytes(rowBytes.toLong())) {
                            return settle(dst, offset, stride)
                        }
                        fileRowsConsumed++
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
            val pixels = if (next < staging.size) staging[next] else decodeNextKeptRow() ?: break
            copyRow(pixels, dst, offset + written * stride)
            written++
        }
        // The source drained. With progress this call: report the PROGRESS verdict —
        // the next call, finding nothing decodable, performs the lift. With nothing
        // decodable at all: perform the lift NOW — every remaining row is written
        // (undecoded rows zero-filled) and the verdict reports the DECODED-row count
        // (the native whole-input `*rows = region_delivered`), so both driver regimes
        // land on the truthful decodedRows through the settled() formula.
        if (written > 0) {
            row += written
            return EngineRead(EngineStatus.Rows, written)
        }
        return settle(dst, offset, stride)
    }

    /**
     * The settled lift: the remaining PRODUCED rows (the decoded ones from the
     * staging, the never-decoded ones zero-filled) and the verdict reporting
     * the DECODED-row count — in the SAMPLED space (the kept rows the stream
     * delivered; a skipped row is never counted, the settle matrix §5.3).
     */
    private fun settle(dst: ByteArray, offset: Int, stride: Int): EngineRead {
        val zeroRows = outHeight - row
        for (r in 0 until zeroRows) {
            val start = offset + r * stride
            for (i in 0 until pixelWidth) dst[start + i] = 0
        }
        row = outHeight
        latched = EngineStatus.IncompleteInput
        return EngineRead(EngineStatus.IncompleteInput, staging.size)
    }

    override fun restart(frame: Int) {
        if (frame != 0) return // single-frame engine: the driver guards the range
        // Re-arm (design §6.2): the cursor returns to row 0 and a latched verdict is
        // cleared; the staging is retained so the re-armed read re-delivers the decoded
        // rows byte-identically (the same truth the first delivery reported). The TAIL
        // state re-arms with it (the row-skip plan): a tail-truncated frame re-verifies
        // on the re-read and settles truncated again — never a false Done (T4-B5: the
        // re-read re-settles truthfully).
        row = 0
        latched = null
        tailVerified = false
    }

    override fun close() {
        // The source is the caller's (kodec never closes it); only the scratch resets.
        scratch.clear()
    }

    /**
     * The staged footprint in bytes (the row-skip plan's memory-budget probe):
     * the decoded KEPT rows — `outWidth·4·outHeight` at most, never the
     * encoded canvas.
     */
    internal val stagedBytes: Long
        get() {
            var total = 0L
            for (row in staging) total += row.size
            return total
        }

    /** Places one staged row at [start]. */
    private fun copyRow(pixels: ByteArray, dst: ByteArray, start: Int) {
        pixels.copyInto(dst, start, 0, pixelWidth)
    }

    /**
     * Pulls packed rows from the source, skipping the non-kept ones on the
     * stream, until the NEXT kept row decodes into the staging (`null` on
     * drain). WBMP is top-down: the dy-th kept row is the file row
     * `phaseCoord(dy, sampleSize, height)` — the rows before it are skipped
     * byte-wise (`rowBytes` each, no decode, no allocation).
     */
    private fun decodeNextKeptRow(): ByteArray? {
        val keptFileRow = phaseCoord(staging.size, sampleSize, height)
        while (fileRowsConsumed < keptFileRow) {
            // The cursor advances only past VERIFIED rows (the fix round 2's
            // rule): a failing skip leaves it at the failing row.
            if (!skipBytes(rowBytes.toLong())) return null
            fileRowsConsumed++
        }
        val packedRow = packed ?: ByteArray(rowBytes).also { packed = it }
        var have = 0
        while (have < rowBytes) {
            if (scratch.size == 0L && refill() == 0L) return null
            val n = scratch.readAtMostTo(packedRow, have, rowBytes) // startIndex/endIndex
            if (n <= 0L) return null
            have += n.toInt()
        }
        fileRowsConsumed++
        val pixels = ByteArray(pixelWidth)
        var o = 0
        for (dx in 0 until outWidth) {
            val p = keptColumns[dx]
            val bit = (packedRow[p shr 3].toInt() shr (7 - (p and 7))) and 1
            if (bit == 1) {
                pixels[o] = -1; pixels[o + 1] = -1; pixels[o + 2] = -1 // white
            } else {
                pixels[o] = 0; pixels[o + 1] = 0; pixels[o + 2] = 0 // black
            }
            pixels[o + 3] = -1 // opaque
            o += 4
        }
        staging.add(pixels)
        return pixels
    }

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

    /** Refills the scratch from the source; kotlinx-io moves at most one segment per call. */
    private fun refill(): Long {
        var total = 0L
        while (total == 0L) {
            val n = source.readAtMostTo(scratch, 4096L)
            if (n <= 0L) break
            total += n
        }
        return total
    }

    companion object {

        /**
         * The magic decision from a stream prefix: WBMP type 0 starts `00 00`. The ICO
         * container shares the leading `00 00` and its complete magic (`00 00 01 00`)
         * wins first — the same precedence the shared sniff uses.
         */
        fun matches(prefix: ByteArray): Boolean =
            prefix.size >= 2 && prefix[0] == 0.toByte() && prefix[1] == 0.toByte() &&
                !(prefix.size >= 4 && prefix[3] == 0.toByte() && (prefix[2] == 1.toByte() || prefix[2] == 2.toByte()))

        /**
         * Opens the stream: parses the header (the D6 header-only read — the bitmap
         * streams at [read]) and refuses with the engine's verdict vocabulary when the
         * stream is truncated, malformed, unsupported or oversized. [target] is the
         * sampled intent (the row-skip plan): the divisor is computed from the header's
         * own geometry, 1 = the identity (the full decode).
         */
        fun open(source: RawSource, scratch: Buffer, target: ImageSize? = null): EngineOpen {
            val reader = PullReader(source, scratch)
            val type = reader.uintvar()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the WBMP type field is truncated")
            if (type != 0L) {
                return EngineOpen.Refused(
                    EngineStatus.Unsupported,
                    "WBMP type $type is not defined (type 0 is the only standard WAP bitmap)",
                )
            }
            // FixHeaderField: for type 0 exactly one 0x00 byte (WAP-237 §4.5.1, Table
            // 4-6). Bit 7 announces extension header fields, which MUST NOT be presented
            // for type 0; a non-zero value violates the type-0 fix header as well.
            val fix = reader.byte()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the WBMP fix-header field is truncated")
            if (fix.toInt() and 0x80 != 0) {
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the WBMP fix-header field announces extension headers (bit 7 set, got " +
                        "0x${fix.toUByte().toString(16)}), which MUST NOT be presented for type 0",
                )
            }
            if (fix != 0.toByte()) {
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the WBMP fix-header field must be 0, got 0x${fix.toUByte().toString(16)}",
                )
            }
            val width = reader.uintvar()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the WBMP width field is truncated")
            val height = reader.uintvar()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the WBMP height field is truncated")
            if (width == 0L || height == 0L) {
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the WBMP dimensions must be positive: ${width}x${height}",
                )
            }
            if (width > ABSOLUTE_DIMENSION || height > ABSOLUTE_DIMENSION) {
                return EngineOpen.Refused(
                    EngineStatus.Limit,
                    "the WBMP geometry $width×$height exceeds the engine's absolute envelope ($ABSOLUTE_DIMENSION)",
                )
            }
            return EngineOpen.Ready(
                WbmpEngine(
                    source, scratch, width.toInt(), height.toInt(),
                    sampleSize = target?.let { Resampler.computeSampleSize(width.toInt(), height.toInt(), it.width, it.height) } ?: 1,
                ),
            )
        }

        /**
         * The overflow-proof absolute per-dimension envelope. The PUBLIC limits (the
         * caller's `DecodeLimits`) are applied by the shared driver at configure; this
         * guard only keeps the engine's own arithmetic (row bytes, staging indices)
         * overflow-free regardless of any raised limits.
         */
        private const val ABSOLUTE_DIMENSION = 1 shl 16
    }
}
