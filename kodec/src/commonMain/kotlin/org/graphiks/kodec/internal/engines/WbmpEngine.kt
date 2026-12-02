package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import org.graphiks.kodec.ImageFormat

/**
 * The WAP WBMP engine (type 0, the only standard WAP bitmap): a multi-byte type field,
 * the fix-header byte, a type-0 extended header, multi-byte width/height (7-bit
 * groups, lowest first, bit 7 = continuation), then rows of packed 1-bit pixels
 * padded to a byte boundary per row.
 *
 * **Polarity mapping (documented choice)**: the WAP WAE spec defines bit 1 = white and
 * bit 0 = black, leftmost pixel first (bit 7 of each byte). kodec renders into 32-bit
 * opaque pixels — a set bit becomes `0xFFFFFFFF` (white) and a clear bit becomes
 * `0xFF000000` (opaque black); there is no alpha in WBMP type 0, so every alpha byte
 * is `FF`.
 *
 * **D6 discipline**: [open] reads only the header and keeps the [RawSource] open; the
 * bitmap rows stream at [read]. Rows are `ceil(width / 8)` bytes each. A source that
 * drains mid-frame mirrors the native settled lift: every remaining row is written
 * (undecoded rows zero-filled) and the verdict is `IncompleteInput` with the full
 * remainder as the row count.
 */
internal class WbmpEngine private constructor(
    private val source: RawSource,
    private val scratch: Buffer,
    override val width: Int,
    override val height: Int,
) : ImageEngine {

    override val format: ImageFormat = ImageFormat.WBMP

    /** The row cursor: the next row to deliver (continues across read calls). */
    private var row = 0

    /** The packed byte width of one bitmap row (`ceil(width / 8)`). */
    private val rowBytes = (width + 7) / 8

    /** One packed row, reused across reads (deterministic scratch, never observed). */
    private val packed = ByteArray(rowBytes)

    override fun read(dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead {
        // The native-mirror contract: [offset] PLACES this delivery's first row
        // (the caller passes its delivered-rows cursor × stride); the engine decodes
        // from its own cursor and writes the rows at the placed position.
        val take = minOf(height - row, maxRows)
        var written = 0
        while (written < take) {
            val bytes = readPackedRow()
            if (bytes == null) break
            expandRow(bytes, dst, offset + written * stride)
            row++
            written++
        }
        if (written < take) {
            // The source drained mid-frame: the settled lift mirrors the native —
            // every remaining row is written (undecoded rows zero-filled) and the
            // verdict reports the WHOLE remainder.
            val remainder = height - row
            for (r in 0 until remainder) {
                val start = offset + (written + r) * stride
                for (i in 0 until pixelWidth) dst[start + i] = 0
            }
            row = height
            return EngineRead(EngineStatus.IncompleteInput, remainder)
        }
        return EngineRead(EngineStatus.Ok, written)
    }

    override fun close() {
        // The source is the caller's (kodec never closes it); only the scratch resets.
        scratch.clear()
    }

    /** The pixel bytes of one row (`width × 4`). */
    private val pixelWidth = width * 4

    /** Pulls the next packed row from the source; `null` when it drains early. */
    private fun readPackedRow(): ByteArray? {
        var have = 0
        while (have < rowBytes) {
            if (scratch.size == 0L && refill() == 0L) return null
            val n = scratch.readAtMostTo(packed, have, rowBytes) // startIndex/endIndex
            if (n <= 0L) return null
            have += n.toInt()
        }
        return packed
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

    /** Expands one packed row: bit 7 first; 1 = white, 0 = black (opaque, see KDoc). */
    private fun expandRow(bytes: ByteArray, dst: ByteArray, start: Int) {
        var o = start
        for (p in 0 until width) {
            val bit = (bytes[p ushr 3].toInt() shr (7 - (p and 7))) and 1
            if (bit == 1) {
                dst[o] = -1; dst[o + 1] = -1; dst[o + 2] = -1; dst[o + 3] = -1 // white
            } else {
                dst[o] = 0; dst[o + 1] = 0; dst[o + 2] = 0; dst[o + 3] = -1 // opaque black
            }
            o += 4
        }
    }

    companion object {

        /**
         * The magic decision from a stream prefix: WBMP type 0 starts `00 00`. The ICO
         * container shares the leading `00 00` and its complete magic (`00 00 01 00`)
         * wins first — the same precedence the plan-4 sniff uses.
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
            if (type != 0) {
                return EngineOpen.Refused(
                    EngineStatus.Unsupported,
                    "WBMP type $type is not defined (type 0 is the only standard WAP bitmap)",
                )
            }
            val fix = reader.byte()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the WBMP fix-header byte is truncated")
            if (fix != 0.toByte()) {
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the WBMP fix-header byte must be 0, got 0x${fix.toUByte().toString(16)}",
                )
            }
            val extended = reader.byte()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the WBMP extended header is truncated")
            if (extended != 0.toByte()) {
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the WBMP extended header must be 0 for type 0, got 0x${extended.toUByte().toString(16)}",
                )
            }
            val width = reader.multibyte()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the WBMP width field is truncated")
            val height = reader.multibyte()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the WBMP height field is truncated")
            if (width <= 0 || height <= 0) {
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the WBMP dimensions must be positive: ${width}x${height}",
                )
            }
            if (width > MAX_DIMENSION || height > MAX_DIMENSION) {
                return EngineOpen.Refused(
                    EngineStatus.Limit,
                    "the WBMP geometry ${width}x${height} exceeds the engine's envelope ($MAX_DIMENSION)",
                )
            }
            return EngineOpen.Ready(WbmpEngine(source, scratch, width, height))
        }

        /** The internal geometry envelope, mirroring the public decode limits' scale. */
        private const val MAX_DIMENSION = 16384

        /**
         * A minimal pull-reader over the source: bytes arrive through [Buffer] scratch
         * (refilled with the at-most-one-segment loop) and multi-byte integers follow
         * the WBMP rule — 7 bits per byte, lowest group first, bit 7 = continuation.
         */
        private class HeaderReader(private val source: RawSource, private val scratch: Buffer) {
            fun byte(): Byte? {
                if (scratch.size == 0L && refill() == 0L) return null
                return scratch.readByte()
            }

            fun multibyte(): Int? {
                var value = 0
                var shift = 0
                while (true) {
                    val b = byte() ?: return null
                    value += (b.toInt() and 0x7F) shl shift
                    if (b.toInt() and 0x80 == 0) return value
                    shift += 7
                    if (shift > 28) return Int.MAX_VALUE // absurd field: the caller guards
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
    }
}
