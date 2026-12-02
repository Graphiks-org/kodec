package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource

/**
 * A minimal pull-reader over an engine's [RawSource]: bytes arrive through [Buffer]
 * scratch (refilled with the at-most-one-segment loop kotlinx-io requires) and the
 * little-endian integer reads cover the DIB header fields, while [uintvar] covers the
 * WBMP multi-byte rule (7 bits per byte, lowest group first, bit 7 = continuation).
 * Multi-byte accumulations saturate instead of wrapping negative: an absurd field is
 * the caller's limit verdict, never a negative dimension (design §6.6 #11).
 */
internal class PullReader(private val source: RawSource, private val scratch: Buffer) {

    fun byte(): Byte? {
        if (scratch.size == 0L && refill() == 0L) return null
        return scratch.readByte()
    }

    fun u16le(): Int? {
        val lo = byte() ?: return null
        val hi = byte() ?: return null
        return (lo.toInt() and 0xFF) or ((hi.toInt() and 0xFF) shl 8)
    }

    fun u32le(): Long? {
        var value = 0L
        repeat(4) { index ->
            val b = byte() ?: return null
            value += (b.toLong() and 0xFF) shl (8 * index)
        }
        return value
    }

    fun i32le(): Long? {
        val raw = u32le() ?: return null
        return if (raw >= 0x80000000L) raw - 0x1_0000_0000L else raw
    }

    /** Pulls exactly [count] bytes into a fresh array; `null` when the source drains first. */
    fun pullBytes(count: Int): ByteArray? {
        val out = ByteArray(count)
        for (i in 0 until count) {
            out[i] = byte() ?: return null
        }
        return out
    }

    /** The WBMP multi-byte integer (7-bit groups, lowest first, bit 7 = continuation). */
    fun uintvar(): Long? {
        var value = 0L
        var shift = 0L
        while (true) {
            if (shift >= 63L) {
                // A tenth group would land at (or past) bit 63 — saturate, but still
                // consume the group so the stream stays aligned (R2: `80×9 01` must
                // yield the Limit verdict, not a wrapped 0×1 or a shifted stream).
                var tail = byte() ?: return null
                while (tail.toInt() and 0x80 != 0) tail = byte() ?: return null
                return Long.MAX_VALUE
            }
            val b = byte() ?: return null
            value += (b.toLong() and 0x7F) shl shift.toInt()
            if (b.toInt() and 0x80 == 0) return value
            shift += 7
            if (value < 0) return Long.MAX_VALUE // saturate: the caller's limit verdict
        }
    }

    /** Pulls and discards [count] bytes; `false` when the source drains first. */
    fun skip(count: Long): Boolean {
        var left = count
        while (left > 0L) {
            if (scratch.size == 0L && refill() == 0L) return false
            val take = minOf(left, scratch.size)
            scratch.skip(take)
            left -= take
        }
        return true
    }

    private fun refill(): Long {
        var total = 0L
        while (total == 0L) {
            val n = source.readAtMostTo(scratch, 4096L)
            if (n <= 0L) break
            total += n
        }
        return total
    }
}
