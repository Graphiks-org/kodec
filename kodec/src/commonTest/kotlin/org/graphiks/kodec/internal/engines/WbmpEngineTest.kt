package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat

/**
 * The WBMP engine over hand-built fixtures in the SPEC layout (WAP-237 §4.5.1, Table
 * 4-5: `TypeField FixHeaderField Width Height` + packed rows — NO extension header for
 * type 0), every byte asserted, with the native read protocol (progress / final /
 * settled / terminal-repeat / re-arm) and the sniff routing (internal: the public path
 * still refuses WBMP until the `canDecode` task).
 */
class WbmpEngineTest {

    /** The uintvar in the spec layout: 7-bit groups, the MOST-significant group
     *  first (bit 7 = continuation on every byte but the last) — `130` = `81 02`,
     *  `512` = `84 00`, per SkWbmpCodec.cpp:56-73 and the predecessor. */
    private fun multibyte(v: Int): ByteArray {
        val groups = mutableListOf<Int>()
        var value = v
        do {
            groups.add(value and 0x7F)
            value = value ushr 7
        } while (value > 0)
        val out = mutableListOf<Byte>()
        for (i in groups.indices.reversed()) {
            var group = groups[i]
            if (i > 0) group = group or 0x80
            out.add(group.toByte())
        }
        return out.toByteArray()
    }

    /** A type-0 WBMP in the spec layout: `00 00 <uintvar w> <uintvar h>` + packed rows. */
    private fun wbmp(width: Int, height: Int, data: ByteArray): ByteArray =
        byteArrayOf(0x00, 0x00) + multibyte(width) + multibyte(height) + data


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

    private fun assertContentEquals(expected: ByteArray, actual: ByteArray, message: String) {
        assertEquals(expected.size, actual.size, "$message (buffer sizes)")
        val mismatch = expected.indices.firstOrNull { expected[it] != actual[it] }
        assertTrue(mismatch == null, "$message: first differing offset $mismatch")
    }

    // ── polarity mapping (WAP-237 §4.5.1: white=1, black=0, MSB first) ──────

    @Test
    fun oneByOneBlackAndWhite() {
        // 1×1 spec layout `00 00 01 01` + one row byte; bit 7 = the pixel.
        for ((dataByte, red, green) in listOf(
            Triple(0x00.toByte(), 0.toByte(), 0.toByte()),
            Triple(0x80.toByte(), (-1).toByte(), (-1).toByte()),
        )) {
            val engine = opened(wbmp(1, 1, byteArrayOf(dataByte)))
            assertEquals(1, engine.frameCount)
            assertEquals(AlphaMode.OPAQUE, engine.alphaMode)
            val buffer = ByteArray(4)
            val read = engine.read(0, buffer, 0, 4, 1)
            assertEquals(EngineStatus.Done, read.status)
            assertEquals(1, read.rows)
            assertPixel(buffer, 0, red, green, green, "1×1 0x${dataByte.toUByte().toString(16)}")
            engine.close()
        }
    }

    @Test
    fun theConformantThreeByTwoDecodes() {
        // The reviewer's conformant file: 00 00 03 02 60 e0 (3×2, no extension byte).
        val engine = opened(byteArrayOf(0x00, 0x00, 0x03, 0x02, 0x60, 0xE0.toByte()))
        assertEquals(ImageFormat.WBMP, engine.format)
        assertEquals(3, engine.width)
        assertEquals(2, engine.height)
        assertEquals(1, engine.frameCount)
        val buffer = ByteArray(3 * 4 * 2)
        val read = engine.read(0, buffer, 0, 12, 2)
        // One call delivering the whole frame answers the terminal Done with every row.
        assertEquals(EngineStatus.Done, read.status)
        assertEquals(2, read.rows)
        assertPixel(buffer, 0, 0, 0, 0, "row 0 pixel 0 (clear bit = black)")
        assertPixel(buffer, 1, -1, -1, -1, "row 0 pixel 1 (set bit = white)")
        assertPixel(buffer, 2, -1, -1, -1, "row 0 pixel 2")
        for (p in 0 until 3) assertPixel(buffer.copyOfRange(12, 24), p, -1, -1, -1, "row 1 pixel $p")
    }

    @Test
    fun rowPaddingWidthNine() {
        // Width 9 → 2 bytes per row; byte 0 = pixels 0..7 (0x7F: pixel 0 black, 1..7
        // white), byte 1 = pixel 8 (0x80: white).
        val engine = opened(wbmp(9, 1, byteArrayOf(0x7F, 0x80.toByte())))
        assertEquals(9, engine.width)
        val buffer = ByteArray(9 * 4)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 36, 1).status)
        assertPixel(buffer, 0, 0, 0, 0, "padded row pixel 0")
        for (p in 1 until 9) assertPixel(buffer, p, -1, -1, -1, "padded row pixel $p")
    }

    @Test
    fun wideDimensionUsesMultiByteGroups() {
        // Width 130 → 0x81 0x02 (7-bit groups, the MOST-significant group first,
        // bit 7 = continuation — 1 << 7 | 2 = 130, SkWbmpCodec.cpp:56-73);
        // pixel 129 sits in byte 16 bit 6; bit 7 of byte 16 (pixel 128) stays 0.
        val data = ByteArray(17 * 2)
        data[0] = 0x80.toByte() // row 0 pixel 0 white
        data[16] = 0x40.toByte() // row 0 pixel 129 white (bit 6 of byte 16)
        data[17] = 0x80.toByte() // row 1 pixel 0 white
        data[17 + 16] = 0x40.toByte() // row 1 pixel 129 white (bit 6 of row 1’s byte 16)
        val engine = opened(byteArrayOf(0x00, 0x00, 0x81.toByte(), 0x02) + multibyte(2) + data, maxChunk = 3)
        assertEquals(130, engine.width)
        assertEquals(2, engine.height)
        val buffer = ByteArray(130 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 130 * 4, 2).status)
        assertPixel(buffer, 0, -1, -1, -1, "wide row first pixel")
        assertPixel(buffer, 128, 0, 0, 0, "wide row pixel 128 (padding bit, cleared)")
        assertPixel(buffer, 129, -1, -1, -1, "wide row last pixel (byte 16 bit 6)")
        assertPixel(buffer.copyOfRange(130 * 4, 130 * 8), 0, -1, -1, -1, "second row first pixel")
        assertPixel(buffer.copyOfRange(130 * 4, 130 * 8), 129, -1, -1, -1, "second row last pixel")
    }

    // ── the native read protocol (B2) ───────────────────────────────────────

    @Test
    fun progressAndTerminalVerdictsFollowTheNativeCallShape() {
        // 3 rows, maxRows 1 per call, each delivery placed at its row offset:
        // Rows, Rows, Done(rows=1); then the terminal repeat Done(rows=0) until a
        // re-arm, which re-delivers every row byte-identically.
        val engine = opened(wbmp(3, 3, byteArrayOf(0xE0.toByte(), 0xE0.toByte(), 0xE0.toByte())))
        val buffer = ByteArray(36)
        assertEquals(EngineStatus.Rows, engine.read(0, buffer, 0, 12, 1).status)
        assertEquals(EngineStatus.Rows, engine.read(0, buffer, 12, 12, 1).status)
        val done = engine.read(0, buffer, 24, 12, 1)
        assertEquals(EngineStatus.Done, done.status)
        assertEquals(1, done.rows)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 24, 12, 1).status)
        assertEquals(0, engine.read(0, buffer, 24, 12, 1).rows)
        // Re-arm (design §6.2: the frame reads again, byte-identically).
        engine.restart(0)
        val again = engine.read(0, buffer, 0, 12, 3)
        assertEquals(EngineStatus.Done, again.status)
        assertEquals(3, again.rows)
        engine.read(0, buffer, 0, 12, 3).let { repeated -> assertEquals(EngineStatus.Done, repeated.status) }
        assertEquals(0, engine.read(0, buffer, 0, 12, 3).rows)
        engine.close()
    }

    @Test
    fun outOfRangeFramesAnswerInvalidArgument() {
        val engine = opened(wbmp(3, 2, byteArrayOf(0x60, 0xE0.toByte())))
        val read = engine.read(1, ByteArray(24), 0, 12, 2)
        assertEquals(EngineStatus.InvalidArgument, read.status)
        assertEquals(0, read.rows)
    }

    // ── truncation: progress call, then the settled lift ────────────────────

    @Test
    fun headerOnlyFileSettlesWithZeroRowsDecoded() {
        // Nothing decodable: the FIRST call performs the settled lift (the
        // never-decoded rows zero-filled). The verdict reports the DECODED-row count —
        // 0 — the native
        // whole-input `*rows = region_delivered` semantic, so both driver regimes land
        // on the truthful decodedRows (the placement cursor is the caller's concern).
        val engine = opened(wbmp(4, 2, ByteArray(0)))
        val buffer = ByteArray(4 * 4 * 2) { 0x5A }
        val read = engine.read(0, buffer, 0, 16, 2)
        assertEquals(EngineStatus.IncompleteInput, read.status)
        assertEquals(0, read.rows)
        assertTrue(buffer.all { it == 0.toByte() }, "the settled lift zero-fills the undelivered rows")
        // Sticky: the terminal repeats with rows = 0.
        val repeat = engine.read(0, buffer, 0, 16, 2)
        assertEquals(EngineStatus.IncompleteInput, repeat.status)
        assertEquals(0, repeat.rows)
    }

    @Test
    fun midRowsTruncationIsProgressThenLift() {
        // 4×2 (1 byte per row): the source ends after row 0 — call 1 reports the
        // PROGRESS verdict (1 row, nothing settled); call 2 performs the lift.
        val engine = opened(wbmp(4, 2, byteArrayOf(0xF0.toByte())), maxChunk = 1)
        val buffer = ByteArray(4 * 4 * 2) { 0x5A }
        val progress = engine.read(0, buffer, 0, 16, 2)
        assertEquals(EngineStatus.Rows, progress.status, "a call that decoded rows must not settle")
        assertEquals(1, progress.rows)
        assertPixel(buffer, 0, -1, -1, -1, "delivered row pixel 0")
        assertTrue(buffer.copyOfRange(16, 32).all { it == 0x5A.toByte() }, "nothing is written before the lift")
        val lift = engine.read(0, buffer, 16, 16, 1)
        assertEquals(EngineStatus.IncompleteInput, lift.status)
        assertEquals(1, lift.rows, "the lift reports the DECODED-row count")
        assertTrue(buffer.copyOfRange(16, 32).all { it == 0.toByte() }, "the lift zero-fills the never-decoded rows")
        // Sticky repeat.
        assertEquals(0, engine.read(0, buffer, 16, 16, 1).rows)
    }

    @Test
    fun dribblingSourcesDecodeIdentically() {
        // The D6 lazy discipline: a source handing out 1 byte per read decodes
        // exactly like a whole-file one.
        val bytes = wbmp(3, 2, byteArrayOf(0x60, 0xE0.toByte()))
        val whole = opened(bytes).let { engine ->
            val buffer = ByteArray(24)
            engine.read(0, buffer, 0, 12, 2)
            engine.close()
            buffer
        }
        val engine = opened(bytes, maxChunk = 1)
        val buffer = ByteArray(24)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 12, 2).status)
        assertContentEquals(whole, buffer, "dribbling vs whole-file")
        engine.close()
    }

    @Test
    fun stridePaddingStaysUntouched() {
        // stride > width × 4: the padding bytes between rows are never written.
        val engine = opened(wbmp(3, 2, byteArrayOf(0x60, 0xE0.toByte())))
        val buffer = ByteArray(2 * 16) { 0x5A }
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 16, 2).status)
        for (row in 0 until 2) {
            for (i in 12 until 16) {
                assertEquals(0x5A.toByte(), buffer[row * 16 + i], "stride padding at row $row byte $i")
            }
        }
    }

    // ── refusals ────────────────────────────────────────────────────────────

    @Test
    fun truncatedHeaderRefusesAtOpen() {
        // type(0x00), fix(0x00) — then the stream ends before width.
        val refused = refused(byteArrayOf(0x00, 0x00))
        assertEquals(EngineStatus.IncompleteInput, refused.status)
        assertTrue(refused.detail.contains("truncated"))
    }

    @Test
    fun nonZeroFixHeaderFieldIsInvalid() {
        // FixHeaderField with the continuation bit set announces extension header
        // fields, which MUST NOT be presented for type 0 (WAP-237 §4.5.1, Table 4-6):
        // `00 80 03 02 …` is refused exactly like any non-zero fix header.
        for (fix in listOf(0x80.toByte(), 0x01)) {
            val refused = refused(byteArrayOf(0x00, fix) + multibyte(3) + multibyte(2) + byteArrayOf(0xE0.toByte(), 0xE0.toByte()))
            assertEquals(EngineStatus.InvalidInput, refused.status, "fix 0x${fix.toUByte().toString(16)}")
            assertTrue(refused.detail.contains("fix-header"))
        }
    }

    @Test
    fun unknownTypeIsUnsupported() {
        // Type 128: MSB-first groups (1, 0) = `81 00` — the sniff never sees it
        // (it keys on the leading 00); the engine refuses through the vocabulary.
        val bytes = byteArrayOf(0x81.toByte(), 0x00, 0x00, 0x00) + multibyte(3) + multibyte(2)
        val refused = refused(bytes)
        assertEquals(EngineStatus.Unsupported, refused.status)
        assertTrue(refused.detail.contains("type 128"))
    }

    @Test
    fun zeroDimensionsAreInvalid() {
        assertEquals(EngineStatus.InvalidInput, refused(wbmp(0, 2, ByteArray(0))).status)
        assertEquals(EngineStatus.InvalidInput, refused(wbmp(3, 0, ByteArray(0))).status)
    }

    @Test
    fun aWideImageOpensAndDecodesUnderTheAbsoluteGuard() {
        // M2: the hard 16384 guard is gone — the caller's DecodeLimits are the
        // driver's layer. A 20000-wide WBMP (beyond the default) opens and decodes
        // under the engine's overflow-proof absolute guard (65536).
        val engine = opened(wbmp(20000, 1, ByteArray((20000 + 7) / 8)))
        assertEquals(20000, engine.width)
        val buffer = ByteArray(20000 * 4)
        val read = engine.read(0, buffer, 0, 20000 * 4, 1)
        assertEquals(EngineStatus.Done, read.status)
        assertEquals(1, read.rows)
    }

    @Test
    fun overflowingDimensionsReachTheLimitVerdictNotNegativeDimensions() {
        // M1: `88 80 80 80 00` is 2³¹ in the MSB-first groups (8,0,0,0,0) — the uintvar
        // accumulation must overflow into the LIMIT verdict (design §6.6 #11), never a
        // negative dimension InvalidInput. (The kodec max width/height rejects 2³¹ too.)
        val refused = refused(byteArrayOf(0x00, 0x00) + byteArrayOf(0x88.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x00) + multibyte(2))
        assertEquals(EngineStatus.Limit, refused.status)
    }

    @Test
    fun fixHeaderContinuationBitRefusesEvenWhenTheValueIsZero() {
        // R1 (T1 re-review): `00 80 00 03 02 …` — the FixHeaderField's continuation bit
        // announces extension header fields (MUST NOT for type 0, Table 4-6), and the
        // value 0 after the continuation must NOT open as a 3×2 image.
        val refused = refused(byteArrayOf(0x00, 0x80.toByte(), 0x00, 0x03, 0x02, 0x60, 0xE0.toByte()))
        assertEquals(EngineStatus.InvalidInput, refused.status)
        assertTrue(refused.detail.contains("extension"))
    }

    @Test
    fun tenGroupDimensionsReachTheLimitVerdict() {
        // R2 (T1 re-review), MSB-first terms: a uintvar whose VALUE needs ≥ 64 bits
        // overflows the accumulation into the LIMIT verdict, never a negative (0×1)
        // engine. Ten groups, the top group 1 → the tenth shift lands at bit 63:
        // `81 80 80 80 80 80 80 80 80 00` = 2^63 (overflow → saturate → Limit).
        assertEquals(
            EngineStatus.Limit,
            refused(
                byteArrayOf(0x00, 0x00) + byteArrayOf(0x81.toByte()) + ByteArray(8) { 0x80.toByte() } +
                    byteArrayOf(0x00) + multibyte(2),
            ).status,
        )
        // The same with the low bits set (the old wrap-to-zero shape): `…02 01` — the
        // shift still crosses bit 63 → Limit.
        assertEquals(
            EngineStatus.Limit,
            refused(
                byteArrayOf(0x00, 0x00) + byteArrayOf(0x81.toByte()) + ByteArray(7) { 0x80.toByte() } +
                    byteArrayOf(0x82.toByte(), 0x01) + multibyte(2),
            ).status,
        )
        // Nine groups of all-ones = 2^63 − 1 : the largest fitting value — the engine's
        // dimension envelope still refuses it (Limit), but the PARSER must not saturate
        // early: the 9-group run terminates and yields MAX_VALUE.
        assertEquals(
            EngineStatus.Limit,
            refused(
                byteArrayOf(0x00, 0x00) + ByteArray(8) { 0xFF.toByte() } + byteArrayOf(0x7F) + multibyte(2),
            ).status,
        )
    }

    @Test
    fun multiByteDimensionsFollowTheSpecGroupOrder() {
        // The WBMP multi-byte integer: 7-bit groups, the MOST-significant group first
        // (SkWbmpCodec.cpp:56-73; the predecessor's decodeIcoMask-era reader). The
        // regression this pins: the original lowest-first reading decoded mandrill.wbmp
        // (`00 00 84 00 84 00`) as 4×4 instead of 512×512.
        // 512 = `84 00` (group 4, then 0)
        assertEquals(512, opened(byteArrayOf(0x00, 0x00, 0x84.toByte(), 0x00, 0x84.toByte(), 0x00)).width)
        assertEquals(512, opened(byteArrayOf(0x00, 0x00, 0x84.toByte(), 0x00, 0x84.toByte(), 0x00)).height)
        // 130 = `81 02` (group 1, then 2)
        assertEquals(130, opened(byteArrayOf(0x00, 0x00, 0x81.toByte(), 0x02, 0x81.toByte(), 0x02)).width)
        // 16383 = `FF 7F` (the 14-bit boundary: two all-ones groups)
        assertEquals(16383, opened(byteArrayOf(0x00, 0x00, 0xFF.toByte(), 0x7F, 0xFF.toByte(), 0x7F)).width)
        // 16384 = `81 80 00` (three groups: 1, 0, 0)
        assertEquals(16384, opened(byteArrayOf(0x00, 0x00, 0x81.toByte(), 0x80.toByte(), 0x00, 0x81.toByte(), 0x80.toByte(), 0x00)).width)
    }

    @Test
    fun dimensionsBeyondTheAbsoluteEnvelopeRefuse() {
        // 70000-wide: beyond the engine's absolute guard (the caller's limits are the
        // driver's layer) → Limit.
        val refused = refused(wbmp(70000, 2, ByteArray(0)))
        assertEquals(EngineStatus.Limit, refused.status)
    }

    // ── sniff routing (internal; the public path still refuses WBMP) ────────

    @Test
    fun snifferRoutesWbmpAndLeavesTheAmbiguitiesAlone() {
        assertEquals(ImageFormat.WBMP, EngineSniffer.detect(byteArrayOf(0x00, 0x00, 0x03, 0x02)))
        assertEquals(ImageFormat.WBMP, EngineSniffer.detect(byteArrayOf(0x00, 0x00)))
        // ICO shares the leading 00 00 — its complete magic (icon or cursor) wins first.
        assertEquals(ImageFormat.ICO, EngineSniffer.detect(byteArrayOf(0x00, 0x00, 0x01, 0x00)))
        assertEquals(ImageFormat.ICO, EngineSniffer.detect(byteArrayOf(0x00, 0x00, 0x02, 0x00)))
        // Non-WBMP magics.
        assertEquals(ImageFormat.BMP, EngineSniffer.detect("BM".toByteArray(Charsets.US_ASCII)), "BM routes to the BMP engine")
        assertEquals(ImageFormat.GIF, EngineSniffer.detect("GIF89a".toByteArray(Charsets.US_ASCII)), "the GIF magic routes to the GIF engine")
        assertNull(EngineSniffer.detect(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
        assertNull(EngineSniffer.detect(ByteArray(0)))
    }
}
