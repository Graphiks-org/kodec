package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kodec.ImageFormat

/**
 * The WBMP engine over hand-built fixtures (every byte asserted), the sniff routing
 * (internal: the public path still refuses WBMP until the plan's `canDecode` task) and
 * the D6/truncation discipline.
 */
class WbmpEngineTest {

    private fun multibyte(v: Int): ByteArray {
        var value = v
        val out = mutableListOf<Byte>()
        do {
            var group = value and 0x7F
            value = value ushr 7
            if (value > 0) group = group or 0x80
            out.add(group.toByte())
        } while (value > 0)
        return out.toByteArray()
    }

    /** A type-0 WBMP: type(0x00), fix(0x00), extended(0x00), width, height, packed rows. */
    private fun wbmp(width: Int, height: Int, data: ByteArray): ByteArray =
        byteArrayOf(0x00, 0x00, 0x00) + multibyte(width) + multibyte(height) + data

    private class ChunkedSource(private val data: ByteArray, private val maxChunk: Int) : RawSource {
        var consumed = 0
            private set
        override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
            val n = minOf(byteCount, maxChunk.toLong(), (data.size - consumed).toLong())
            if (n <= 0L) return -1L
            sink.write(data, consumed, consumed + n.toInt())
            consumed += n.toInt()
            return n
        }
        override fun close() {}
    }

    /** Opens with a fresh scratch; the engine retains the source for lazy reads. */
    private fun opened(bytes: ByteArray, maxChunk: Int = Int.MAX_VALUE): ImageEngine {
        val opened = WbmpEngine.open(ChunkedSource(bytes, maxChunk), Buffer())
        return assertIs<EngineOpen.Ready>(opened).engine
    }

    private fun refused(bytes: ByteArray, maxChunk: Int = Int.MAX_VALUE): EngineOpen.Refused {
        val opened = WbmpEngine.open(ChunkedSource(bytes, maxChunk), Buffer())
        return assertIs<EngineOpen.Refused>(opened)
    }

    /** Asserts one pixel of a delivered row. */
    private fun assertPixel(row: ByteArray, pixel: Int, red: Byte, green: Byte, blue: Byte, where: String) {
        val o = pixel * 4
        assertEquals(red, row[o], "$where R")
        assertEquals(green, row[o + 1], "$where G")
        assertEquals(blue, row[o + 2], "$where B")
        assertEquals(-1, row[o + 3], "$where A (WBMP is opaque)")
    }

    // ── polarity mapping ────────────────────────────────────────────────────

    @Test
    fun oneByOneBlackAndWhite() {
        // 1×1: row bytes = 1; bit 7 = the pixel. 0x00 → black, 0x80 → white.
        for ((dataByte, red, green) in listOf(
            Triple(0x00.toByte(), 0.toByte(), 0.toByte()),
            Triple(0x80.toByte(), (-1).toByte(), (-1).toByte()),
        )) {
            val engine = opened(wbmp(1, 1, byteArrayOf(dataByte)))
            assertEquals(1, engine.frameCount)
            val buffer = ByteArray(4)
            val read = engine.read(buffer, 0, 4, 1)
            assertEquals(EngineStatus.Ok, read.status)
            assertEquals(1, read.rows)
            assertPixel(buffer, 0, red, green, green, "1×1 0x${dataByte.toUByte().toString(16)}")
            engine.close()
        }
    }

    @Test
    fun threeByTwoPolarityRowByRow() {
        // Row 0: black, white, white → 0b011_00000 = 0x60; row 1: all white → 0xE0.
        val engine = opened(wbmp(3, 2, byteArrayOf(0x60, 0xE0.toByte())))
        assertEquals(ImageFormat.WBMP, engine.format)
        assertEquals(3, engine.width)
        assertEquals(2, engine.height)
        val buffer = ByteArray(3 * 4 * 2)
        val read = engine.read(buffer, 0, 12, 2)
        assertEquals(EngineStatus.Ok, read.status)
        assertEquals(2, read.rows)
        assertPixel(buffer, 0, 0, 0, 0, "row 0 pixel 0 (clear bit = black)")
        assertPixel(buffer, 1, -1, -1, -1, "row 0 pixel 1 (set bit = white)")
        assertPixel(buffer, 2, -1, -1, -1, "row 0 pixel 2")
        // Row 1 (bytes 12..23): all white.
        for (p in 0 until 3) assertPixel(buffer.copyOfRange(12, 24), p, -1, -1, -1, "row 1 pixel $p")
    }

    @Test
    fun rowPaddingWidthNine() {
        // Width 9 → 2 bytes per row; byte 0 = pixels 0..7 (0x7F: pixel 0 black, 1..7
        // white), byte 1 = pixel 8 (0x80: white). The unused bits do not exist here —
        // 9 pixels consume exactly 9 bits of the 16.
        val engine = opened(wbmp(9, 1, byteArrayOf(0x7F, 0x80.toByte())))
        assertEquals(9, engine.width)
        val buffer = ByteArray(9 * 4)
        assertEquals(EngineStatus.Ok, engine.read(buffer, 0, 36, 1).status)
        assertPixel(buffer, 0, 0, 0, 0, "padded row pixel 0")
        for (p in 1 until 9) assertPixel(buffer, p, -1, -1, -1, "padded row pixel $p")
    }

    @Test
    fun wideDimensionUsesMultiByteGroups() {
        // Width 130 → 0x82 0x01 (7-bit groups, lowest first, bit 7 = continuation).
        val header = byteArrayOf(0x00, 0x00, 0x00) + byteArrayOf(0x82.toByte(), 0x01) + multibyte(2)
        val rowBytes = (130 + 7) / 8 // 17
        val data = ByteArray(rowBytes * 2)
        data[0] = 0x80.toByte() // row 0's pixel 0 is white
        data[rowBytes - 1] = 0x01 // row 0's last pixel (129) is black
        data[rowBytes] = 0x80.toByte() // row 1's pixel 0 is white
        data[rowBytes * 2 - 1] = 0x01 // row 1's last pixel (129) is black
        val engine = opened(header + data, maxChunk = 3)
        assertEquals(130, engine.width)
        assertEquals(2, engine.height)
        val buffer = ByteArray(130 * 4 * 2)
        assertEquals(EngineStatus.Ok, engine.read(buffer, 0, 130 * 4, 2).status)
        assertPixel(buffer, 0, -1, -1, -1, "wide row first pixel (bit 7 of byte 0)")
        assertPixel(buffer, 129, 0, 0, 0, "wide row last pixel (bit 129 → byte 16 bit 0)")
        assertPixel(buffer.copyOfRange(130 * 4, 130 * 8), 0, -1, -1, -1, "second row first pixel")
        assertPixel(buffer.copyOfRange(130 * 4, 130 * 8), 129, 0, 0, 0, "second row last pixel")
    }

    @Test
    fun readsContinueAcrossCalls() {
        // The native-mirror contract: the caller places each delivery at
        // `offset = deliveredRows * stride`; the engine's cursor continues.
        val engine = opened(wbmp(3, 2, byteArrayOf(0x60, 0xE0.toByte())))
        val buffer = ByteArray(24)
        assertEquals(EngineStatus.Ok, engine.read(buffer, 0, 12, 1).status)
        assertPixel(buffer, 0, 0, 0, 0, "first call row")
        assertEquals(EngineStatus.Ok, engine.read(buffer, 12, 12, 1).status)
        assertPixel(buffer.copyOfRange(12, 24), 0, -1, -1, -1, "second call row")
        // The cursor sits at the frame's end: no more rows.
        assertEquals(0, engine.read(buffer, 24, 12, 1).rows)
    }

    @Test
    fun dribblingSourcesDecodeIdentically() {
        // The D6 lazy discipline: a source handing out 1 byte per read decodes
        // exactly like a whole-file one.
        val bytes = wbmp(3, 2, byteArrayOf(0x60, 0xE0.toByte()))
        val whole = opened(bytes).let { engine ->
            val buffer = ByteArray(24)
            engine.read(buffer, 0, 12, 2)
            engine.close()
            buffer
        }
        val engine = opened(bytes, maxChunk = 1)
        val buffer = ByteArray(24)
        assertEquals(EngineStatus.Ok, engine.read(buffer, 0, 12, 2).status)
        assertContentEquals(whole, buffer)
        engine.close()
    }

    // ── truncation ──────────────────────────────────────────────────────────

    @Test
    fun truncatedHeaderRefusesAtOpen() {
        // type(0x00), fix(0x00), extended(0x00) — then the stream ends before width.
        val refused = refused(byteArrayOf(0x00, 0x00, 0x00))
        assertEquals(EngineStatus.IncompleteInput, refused.status)
        assertTrue(refused.detail.contains("truncated"))
    }

    @Test
    fun headerOnlyFileSettlesIncompleteWithZeroFilledRows() {
        // A complete header, no bitmap: the first read lifts the whole remainder
        // (zero-filled rows) and reports the remainder as the row count.
        val engine = opened(wbmp(4, 2, ByteArray(0)))
        val buffer = ByteArray(4 * 4 * 2) { 0x5A }
        val read = engine.read(buffer, 0, 16, 2)
        assertEquals(EngineStatus.IncompleteInput, read.status)
        assertEquals(2, read.rows)
        assertTrue(buffer.all { it == 0.toByte() }, "the settled lift zero-fills the undelivered rows")
    }

    @Test
    fun midRowsTruncationMirrorsTheSettledLift() {
        // 4×2 (1 byte per row): the source ends after row 0 — row 0 delivers, the
        // remainder (1 row) zero-fills, and the verdict reports the remainder.
        val engine = opened(wbmp(4, 2, byteArrayOf(0xF0.toByte())), maxChunk = 1)
        val buffer = ByteArray(4 * 4 * 2) { 0x5A }
        val read = engine.read(buffer, 0, 16, 2)
        assertEquals(EngineStatus.IncompleteInput, read.status)
        assertEquals(1, read.rows)
        assertPixel(buffer, 0, -1, -1, -1, "the delivered row keeps its pixels")
        assertPixel(buffer, 1, -1, -1, -1, "row 0 pixel 1")
        for (p in 0 until 4) assertPixel(buffer, p, -1, -1, -1, "delivered row pixel $p")
        assertTrue(buffer.copyOfRange(16, 32).all { it == 0.toByte() }, "the undelivered row is zero-filled")
    }

    // ── refusals ────────────────────────────────────────────────────────────

    @Test
    fun nonZeroFixHeaderIsInvalid() {
        // type(0x00), fix(0x01): the fix-header byte must be 0 for type 0.
        val refused = refused(byteArrayOf(0x00, 0x01, 0x02, 0x03))
        assertEquals(EngineStatus.InvalidInput, refused.status)
        assertTrue(refused.detail.contains("fix-header"))
    }

    @Test
    fun nonZeroExtendedHeaderIsInvalid() {
        // type 0, fix 0, extended 0x03.
        val refused = refused(wbmpHeader(0x00, 0x03, 3, 2))
        assertEquals(EngineStatus.InvalidInput, refused.status)
        assertTrue(refused.detail.contains("extended header"))
    }

    @Test
    fun unknownTypeIsUnsupported() {
        // Type 128: a continuation first group (0x80) + 0x01 — the type field spans
        // two bytes, so the sniff (which keys on the leading 00) never sees it; the
        // engine itself refuses through the verdict vocabulary.
        val bytes = byteArrayOf(0x80.toByte(), 0x01, 0x00, 0x00) + multibyte(3) + multibyte(2)
        val refused = refused(bytes)
        assertEquals(EngineStatus.Unsupported, refused.status)
        assertTrue(refused.detail.contains("type 128"))
    }

    @Test
    fun zeroDimensionsAreInvalid() {
        assertEquals(EngineStatus.InvalidInput, refused(wbmpHeader(0x00, 0x00, 0, 2)).status)
        assertEquals(EngineStatus.InvalidInput, refused(wbmpHeader(0x00, 0x00, 3, 0)).status)
    }

    @Test
    fun oversizedDimensionsHitTheInternalLimit() {
        val refused = refused(wbmpHeader(0x00, 0x00, 20000, 2))
        assertEquals(EngineStatus.Limit, refused.status)
        assertTrue(refused.detail.contains("envelope"))
    }

    /** A WBMP header with an explicit fix/extended byte pair (the type byte is 0x00). */
    private fun wbmpHeader(fix: Byte, extended: Byte, width: Int, height: Int): ByteArray =
        byteArrayOf(0x00, fix, extended) + multibyte(width) + multibyte(height)

    // ── sniff routing (internal; the public path still refuses WBMP) ────────

    @Test
    fun snifferRoutesWbmpAndLeavesTheAmbiguitiesAlone() {
        assertEquals(ImageFormat.WBMP, EngineSniffer.detect(byteArrayOf(0x00, 0x00, 0x03, 0x00, 0x02)))
        assertEquals(ImageFormat.WBMP, EngineSniffer.detect(byteArrayOf(0x00, 0x00)))
        // ICO shares the leading 00 00 — its complete magic wins first.
        assertNull(EngineSniffer.detect(byteArrayOf(0x00, 0x00, 0x01, 0x00)))
        // Non-WBMP magics.
        assertNull(EngineSniffer.detect("BM".toByteArray(Charsets.US_ASCII)))
        assertNull(EngineSniffer.detect("GIF89a".toByteArray(Charsets.US_ASCII)))
        assertNull(EngineSniffer.detect(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
        assertNull(EngineSniffer.detect(ByteArray(0)))
    }

    private fun assertContentEquals(expected: ByteArray, actual: ByteArray) {
        assertEquals(expected.size, actual.size, "buffer sizes")
        val mismatch = expected.indices.firstOrNull { expected[it] != actual[it] }
        assertTrue(mismatch == null, "first differing offset $mismatch")
    }
}
