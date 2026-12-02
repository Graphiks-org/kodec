package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat

/**
 * The WAP WBMP engine (type 0, the only defined WAP bitmap type — WAP-237-WAEMT-20010515-a
 * §4.5.1, Table 4-5): `Header = TypeField FixHeaderField Width Height` — three multi-byte
 * fields (7-bit groups, lowest group first, bit 7 = continuation) for type, fix header and
 * then width and height. There is NO extension header for type 0: FixHeaderField bit 7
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
 * [EngineStatus.Done] when the frame completes, a settled lift (zero-filled remainder,
 * [EngineStatus.IncompleteInput] with the full remainder as the row count) once the
 * stream can make no more progress, terminal repeats with `rows = 0`, and
 * [restart] re-arming (design §6.2: any frame, any order, twice). Decoded rows are
 * staged so a re-armed read re-delivers them byte-identically.
 */
internal class WbmpEngine private constructor(
    private val source: RawSource,
    private val scratch: Buffer,
    override val width: Int,
    override val height: Int,
) : ImageEngine {

    override val format: ImageFormat = ImageFormat.WBMP

    /** WBMP type 0 declares no alpha channel (design §6.5: `OPAQUE`). */
    override val alphaMode: AlphaMode = AlphaMode.OPAQUE

    /** The delivery cursor: the next row to hand out in the current read sequence. */
    private var row = 0

    /** The packed byte width of one bitmap row (`ceil(width / 8)`). */
    private val rowBytes = (width + 7) / 8

    /** The pixel bytes of one row (`width × 4`). */
    private val pixelWidth = width * 4

    /** Decoded rows, retained so a re-armed read re-delivers byte-identically. */
    private val staging = ArrayList<ByteArray>()

    /** The latched terminal verdict; repeats with `rows = 0` until [restart]. */
    private var latched: EngineStatus? = null

    /** One packed row, allocated lazily at the first read (M2: open allocates nothing). */
    private var packed: ByteArray? = null

    override fun read(frame: Int, dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead {
        if (frame != 0) return EngineRead(EngineStatus.InvalidArgument, 0) // single-frame engine
        latched?.let { return EngineRead(it, 0) } // terminal repeat: rows = 0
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
            val pixels = if (next < staging.size) staging[next] else decodeNextRow()?.also { staging.add(it) } ?: break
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
        val zeroRows = height - row
        for (r in 0 until zeroRows) {
            val start = offset + r * stride
            for (i in 0 until pixelWidth) dst[start + i] = 0
        }
        row = height
        latched = EngineStatus.IncompleteInput
        return EngineRead(EngineStatus.IncompleteInput, staging.size)
    }

    override fun restart(frame: Int) {
        if (frame != 0) return // single-frame engine: the driver guards the range
        // Re-arm (design §6.2): the cursor returns to row 0 and a latched verdict is
        // cleared; the staging is retained so the re-armed read re-delivers the decoded
        // rows byte-identically (the same truth the first delivery reported).
        row = 0
        latched = null
    }

    override fun close() {
        // The source is the caller's (kodec never closes it); only the scratch resets.
        scratch.clear()
    }

    /** Pulls the next packed row from the source, decodes it into the staging; `null` on drain. */
    private fun decodeNextRow(): ByteArray? {
        val packedRow = packed ?: ByteArray(rowBytes).also { packed = it }
        var have = 0
        while (have < rowBytes) {
            if (scratch.size == 0L && refill() == 0L) return null
            val n = scratch.readAtMostTo(packedRow, have, rowBytes) // startIndex/endIndex
            if (n <= 0L) return null
            have += n.toInt()
        }
        val pixels = ByteArray(pixelWidth)
        var o = 0
        for (p in 0 until width) {
            val bit = (packedRow[p ushr 3].toInt() shr (7 - (p and 7))) and 1
            if (bit == 1) {
                pixels[o] = -1; pixels[o + 1] = -1; pixels[o + 2] = -1 // white
            } else {
                pixels[o] = 0; pixels[o + 1] = 0; pixels[o + 2] = 0 // black
            }
            pixels[o + 3] = -1 // opaque
            o += 4
        }
        return pixels
    }

    /** Places one staged row at [start]. */
    private fun copyRow(pixels: ByteArray, dst: ByteArray, start: Int) {
        pixels.copyInto(dst, start, 0, pixelWidth)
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
                !(prefix.size >= 4 && prefix[2] == 1.toByte() && prefix[3] == 0.toByte())

        /**
         * Opens the stream: parses the header (the D6 header-only read — the bitmap
         * streams at [read]) and refuses with the engine's verdict vocabulary when the
         * stream is truncated, malformed, unsupported or oversized.
         */
        fun open(source: RawSource, scratch: Buffer): EngineOpen {
            val reader = HeaderReader(source, scratch)
            val type = reader.multibyte()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the WBMP type field is truncated")
            if (type != 0L) {
                return EngineOpen.Refused(
                    EngineStatus.Unsupported,
                    "WBMP type $type is not defined (type 0 is the only standard WAP bitmap)",
                )
            }
            val fix = reader.multibyte()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the WBMP fix-header field is truncated")
            if (fix > 0x7F) {
                // A continuation bit announces extension header fields, which MUST NOT
                // be presented for type 0 (WAP-237 §4.5.1, Table 4-6).
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the WBMP fix-header field must be a single 0x00 byte for type 0, got 0x${fix.toString(16)}",
                )
            }
            if (fix != 0L) {
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the WBMP fix-header field must be 0, got 0x${fix.toString(16)}",
                )
            }
            val width = reader.multibyte()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the WBMP width field is truncated")
            val height = reader.multibyte()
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
            return EngineOpen.Ready(WbmpEngine(source, scratch, width.toInt(), height.toInt()))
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

/**
 * A minimal pull-reader over the source: bytes arrive through [Buffer] scratch
 * (refilled with the at-most-one-segment loop) and multi-byte integers follow the WBMP
 * uintvar rule (WAP-237 §4.3: 7 bits per byte, lowest group first, bit 7 = continuation),
 * accumulated in 64 bits so an absurd field overflows into the caller's limit verdict
 * instead of a negative dimension (design §6.6 #11: integer overflow is the limit error).
 */
private class HeaderReader(private val source: RawSource, private val scratch: Buffer) {
    fun byte(): Byte? {
        if (scratch.size == 0L && refill() == 0L) return null
        return scratch.readByte()
    }

    fun multibyte(): Long? {
        var value = 0L
        var shift = 0L
        while (true) {
            val b = byte() ?: return null
            value += (b.toLong() and 0x7F) shl shift.toInt()
            if (b.toInt() and 0x80 == 0) return value
            shift += 7
            if (shift > 63) return Long.MAX_VALUE // absurd field length: the caller guards
        }
    }

    private fun refill(): Long {
        var total = 0L
        while (total == 0L) {
            val n = source.readAtMostTo(scratch, 256L)
            if (n <= 0L) break
            total += n
        }
        return total
    }
}
