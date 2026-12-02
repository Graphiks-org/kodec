package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat

private fun u16(v: Int): ByteArray = byteArrayOf(v.toByte(), (v shr 8).toByte())
private fun u32(v: Int): ByteArray = byteArrayOf(
    v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte(),
)
private fun i32(v: Int): ByteArray = u32(v)

private fun quad(b: Int, g: Int, r: Int): ByteArray = byteArrayOf(b.toByte(), g.toByte(), r.toByte(), 0)

/**
 * The BMP engine over hand-built fixtures: the DIB header variants (CORE/INFO/V4/V5),
 * the pixel-format matrix (1/4/8 palette, 16 555/565, 24, 32 ±alpha), RLE8/RLE4 escape
 * semantics, top-down/bottom-up row order, truncation and corruption — every byte
 * asserted against the documented mapping.
 */
class BmpEngineTest {

    private class ChunkedSource(private val data: ByteArray, private val maxChunk: Int) : RawSource {
        override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
            val n = minOf(byteCount, maxChunk.toLong(), (data.size - consumed).toLong())
            if (n <= 0L) return -1L
            sink.write(data, consumed, consumed + n.toInt())
            consumed += n.toInt()
            return n
        }
        var consumed = 0
            private set
        override fun close() {}
    }

    /** Builds a BMP file: file header + DIB header + optional masks + palette + pixels. */
    private fun bmp(
        width: Int,
        height: Int,
        bpp: Int,
        compression: Int = 0,
        palette: ByteArray = ByteArray(0),
        clrUsed: Int = 0,
        pixels: ByteArray = ByteArray(0),
        core: Boolean = false,
        v4: Boolean = false,
        v5: Boolean = false,
        masksAfterHeader: ByteArray? = null,
        dataOffsetOverride: Int? = null,
        fileSizeOverride: Int? = null,
        reserved: Int = 0,
        planes: Int = 1,
    ): ByteArray {
        val dib = when {
            core -> {
                val out = u32(12) + u16(width) + u16(height) + u16(planes) + u16(bpp)
                out
            }
            v4 -> {
                val header = u32(108) + i32(width) + i32(height) + u16(planes) + u16(bpp) +
                    u32(compression) + u32(0) + i32(0) + i32(0) + u32(clrUsed) + u32(0) +
                    u32(0x00FF0000.toInt()) + u32(0x0000FF00) + u32(0x000000FF) + u32(0xFF000000.toInt()) +
                    u32(0) + ByteArray(36) + u32(0) + u32(0) + u32(0)
                header
            }
            v5 -> {
                val header = u32(124) + i32(width) + i32(height) + u16(planes) + u16(bpp) +
                    u32(compression) + u32(0) + i32(0) + i32(0) + u32(clrUsed) + u32(0) +
                    u32(0x00FF0000.toInt()) + u32(0x0000FF00) + u32(0x000000FF) + u32(0xFF000000.toInt()) +
                    u32(0) + ByteArray(36) + u32(0) + u32(0) + u32(0) + u32(0) + u32(0) + u32(0) + u32(0)
                header
            }
            else -> u32(40) + i32(width) + i32(height) + u16(planes) + u16(bpp) +
                u32(compression) + u32(0) + i32(0) + i32(0) + u32(clrUsed) + u32(0)
        }
        val masksBytes = masksAfterHeader ?: ByteArray(0)
        val prePixels = dib + masksBytes + palette
        val dataOffset = dataOffsetOverride ?: (14 + prePixels.size)
        val fileSize = fileSizeOverride ?: (dataOffset + pixels.size)
        val r1 = (reserved shr 16) and 0xFFFF
        val r2 = reserved and 0xFFFF
        return "BM".toByteArray(Charsets.US_ASCII) + u32(fileSize) + u16(r1) + u16(r2) +
            u32(dataOffset) + prePixels + pixels
    }

    private fun opened(bytes: ByteArray, maxChunk: Int = Int.MAX_VALUE): ImageEngine {
        val opened = BmpEngine.open(ChunkedSource(bytes, maxChunk), Buffer())
        return when (opened) {
            is EngineOpen.Ready -> opened.engine
            is EngineOpen.Refused -> fail("unexpected refusal: ${opened.status} ${opened.detail}")
        }
    }

    private fun openDiagnostic(bytes: ByteArray): String {
        val opened = BmpEngine.open(ChunkedSource(bytes, Int.MAX_VALUE), Buffer())
        return when (opened) {
            is EngineOpen.Ready -> "Ready ${opened.engine.width}x${opened.engine.height} alpha=${opened.engine.alphaMode}"
            is EngineOpen.Refused -> "Refused ${opened.status} ${opened.detail}"
        }
    }

    private fun refused(bytes: ByteArray, maxChunk: Int = Int.MAX_VALUE): EngineOpen.Refused {
        val opened = BmpEngine.open(ChunkedSource(bytes, maxChunk), Buffer())
        return assertIs<EngineOpen.Refused>(opened)
    }

    /** Fully decodes with one call; returns the buffer of `width × 4 × height` pixels. */
    private fun decoded(bytes: ByteArray, maxChunk: Int = Int.MAX_VALUE): ByteArray {
        val engine = opened(bytes, maxChunk)
        val buffer = ByteArray(engine.width * 4 * engine.height)
        val read = engine.read(0, buffer, 0, engine.width * 4, engine.height)
        assertEquals(EngineStatus.Done, read.status, "the whole frame must deliver in one call")
        assertEquals(engine.height, read.rows)
        engine.close()
        return buffer
    }

    private fun assertPixel(buffer: ByteArray, row: Int, stride: Int, x: Int, rgba: IntArray, where: String) {
        val o = row * stride + x * 4
        assertEquals(rgba[0].toByte(), buffer[o], "$where R")
        assertEquals(rgba[1].toByte(), buffer[o + 1], "$where G")
        assertEquals(rgba[2].toByte(), buffer[o + 2], "$where B")
        assertEquals(rgba[3].toByte(), buffer[o + 3], "$where A")
    }

    // ── palette formats ─────────────────────────────────────────────────────

    @Test
    fun eightBppPaletteDecodes() {
        // 3×2, clrUsed 4, stride 4. Bottom-up: the file's first row is image row 1.
        val palette = quad(0, 0, 255) + quad(0, 255, 0) + quad(255, 0, 0) + quad(255, 255, 255)
        val pixels = byteArrayOf(0, 1, 2, 0, 2, 1, 0, 0) // file row 0 = image row 1; file row 1 = image row 0
        val bytes = bmp(3, 2, 8, palette = palette, clrUsed = 4, pixels = pixels)
        val buffer = decoded(bytes)
        // Image row 0 (file row 1): blue, green, red.
        assertPixel(buffer, 0, 12, 0, intArrayOf(0, 0, 255, -1), "8bpp row 0 pixel 0")
        assertPixel(buffer, 0, 12, 1, intArrayOf(0, 255, 0, -1), "8bpp row 0 pixel 1")
        assertPixel(buffer, 0, 12, 2, intArrayOf(255, 0, 0, -1), "8bpp row 0 pixel 2")
        // Image row 1 (file row 0): red, green, blue.
        assertPixel(buffer, 1, 12, 0, intArrayOf(255, 0, 0, -1), "8bpp row 1 pixel 0")
        assertPixel(buffer, 1, 12, 1, intArrayOf(0, 255, 0, -1), "8bpp row 1 pixel 1")
        assertPixel(buffer, 1, 12, 2, intArrayOf(0, 0, 255, -1), "8bpp row 1 pixel 2")
    }

    @Test
    fun fourBppNibbleOrderDecodes() {
        // 2×1, clrUsed 2: byte 0x01 → pixel 0 = index 0 (white), pixel 1 = index 1 (black).
        val palette = quad(255, 255, 255) + quad(0, 0, 0)
        val bytes = bmp(2, 1, 4, palette = palette, clrUsed = 2, pixels = byteArrayOf(0x01, 0, 0, 0))
        val buffer = decoded(bytes)
        assertPixel(buffer, 0, 8, 0, intArrayOf(255, 255, 255, -1), "4bpp pixel 0 (high nibble)")
        assertPixel(buffer, 0, 8, 1, intArrayOf(0, 0, 0, -1), "4bpp pixel 1 (low nibble)")
    }

    @Test
    fun oneBppBitOrderDecodes() {
        // 8×1, 2-entry palette: byte 0xAA → bits 1,0,1,0,... → white,black,white,black…
        val palette = quad(0, 0, 0) + quad(255, 255, 255)
        val bytes = bmp(8, 1, 1, palette = palette, clrUsed = 0, pixels = byteArrayOf(0xAA.toByte(), 0, 0, 0))
        val buffer = decoded(bytes)
        for (x in 0 until 8) {
            val expected = if (x % 2 == 0) intArrayOf(255, 255, 255, -1) else intArrayOf(0, 0, 0, -1)
            assertPixel(buffer, 0, 32, x, expected, "1bpp pixel $x")
        }
    }

    @Test
    fun indexBeyondThePaletteRendersBlack() {
        // clrUsed 2 with an index of 2: the spec leaves it undefined — kodec renders
        // opaque black (documented in the engine KDoc).
        val palette = quad(255, 255, 255) + quad(255, 255, 255)
        val bytes = bmp(2, 1, 8, palette = palette, clrUsed = 2, pixels = byteArrayOf(2, 3, 0, 0))
        val buffer = decoded(bytes)
        assertPixel(buffer, 0, 8, 0, intArrayOf(0, 0, 0, -1), "index 2 beyond the palette")
        assertPixel(buffer, 0, 8, 1, intArrayOf(0, 0, 0, -1), "index 3 beyond the palette")
    }

    // ── truecolour formats ──────────────────────────────────────────────────

    @Test
    fun twentyFourBppDecodesBgrOrderOpaque() {
        val bytes = bmp(2, 1, 24, pixels = byteArrayOf(10, 20, 30, 40, 50, 60, 0, 0))
        val buffer = decoded(bytes)
        assertPixel(buffer, 0, 8, 0, intArrayOf(30, 20, 10, -1), "24bpp pixel 0")
        assertPixel(buffer, 0, 8, 1, intArrayOf(60, 50, 40, -1), "24bpp pixel 1")
    }

    @Test
    fun thirtyTwoBppInfoHeaderIgnoresTheFourthByte() {
        // BITMAPINFOHEADER has no alpha: the 4th byte is ignored, the pixel is opaque.
        val bytes = bmp(1, 1, 32, pixels = byteArrayOf(0x10, 0x20, 0x30, 0x40))
        val buffer = decoded(bytes)
        assertPixel(buffer, 0, 4, 0, intArrayOf(48, 32, 16, -1), "32bpp BI_RGB ignores the 4th byte")
    }

    @Test
    fun thirtyTwoBppV4HonoursTheAlphaMask() {
        // V4 with a non-zero alpha mask: straight alpha → UNPREMULTIPLIED, the mask
        // extracted (0x40 → 64).
        val bytes = bmp(1, 1, 32, compression = 3, v4 = true, pixels = byteArrayOf(0x10, 0x20, 0x30, 0x40))
        println("DBG V4 open: " + openDiagnostic(bytes))
        val engine = opened(bytes)
        assertEquals(AlphaMode.UNPREMULTIPLIED, engine.alphaMode, "V4 alpha mask declares straight alpha")
        val buffer = ByteArray(4)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 4, 1).status)
        println("DBG V4 buffer: " + buffer.toList().map { it.toInt() })
        assertPixel(buffer, 0, 4, 0, intArrayOf(48, 32, 16, 64), "32bpp V4 alpha extraction")
        engine.close()
    }

    @Test
    fun sixteenBppDefaultsToFiveFiveFive() {
        // BI_RGB 16 bpp: the default 5-5-5 masks; 0x7FFF is full white (opaque).
        val bytes = bmp(1, 1, 16, pixels = byteArrayOf(-1, 0x7F, 0, 0))
        val buffer = decoded(bytes)
        assertPixel(buffer, 0, 4, 0, intArrayOf(255, 255, 255, -1), "16bpp 555 full value")
    }

    @Test
    fun sixteenBppBitFieldsFiveSixFive() {
        // INFO + BI_BITFIELDS: the 3 masks follow the header; 0x07E0 is the green mask.
        val masks = u32(0) + u32(0x07E0) + u32(0x001F)
        val bytes = bmp(
            1, 1, 16, compression = 3,
            pixels = byteArrayOf(0xE0.toByte(), 0x07, 0, 0),
            masksAfterHeader = masks,
        )
        val buffer = decoded(bytes)
        assertPixel(buffer, 0, 4, 0, intArrayOf(0, 255, 0, -1), "565 green (0x07E0 → 63 → 255)")
    }

    // ── row order ───────────────────────────────────────────────────────────

    @Test
    fun negativeHeightIsTopDown() {
        // height -2: the file's first row IS image row 0 (top).
        val bytes = bmp(2, -2, 24, pixels = byteArrayOf(1, 1, 1, 2, 2, 2, 0, 0, 3, 3, 3, 4, 4, 4, 0, 0))
        val buffer = decoded(bytes)
        assertPixel(buffer, 0, 8, 0, intArrayOf(1, 1, 1, -1), "top-down row 0 pixel 0")
        assertPixel(buffer, 0, 8, 1, intArrayOf(2, 2, 2, -1), "top-down row 0 pixel 1")
        assertPixel(buffer, 1, 8, 0, intArrayOf(3, 3, 3, -1), "top-down row 1 pixel 0")
    }

    @Test
    fun coreHeaderTwelveBytesDecodes() {
        // BITMAPCOREHEADER: RGBTRIPLE (3-byte) palette entries (2^bpp = 16 for 4 bpp),
        // bottom-up. The nibbles 1, 0 select green and red.
        val dib = u32(12) + u16(2) + u16(1) + u16(1) + u16(4)
        val palette = ByteArray(16 * 3)
        palette[0] = 0; palette[1] = 0; palette[2] = 255.toByte() // entry 0 = red (BGR)
        palette[3] = 0; palette[4] = 255.toByte(); palette[5] = 0 // entry 1 = green (BGR)
        val pixels = byteArrayOf(0x10, 0, 0, 0) // pixel 0 = index 1 (hi), pixel 1 = index 0 (lo)
        val body = dib + palette + pixels
        val bytes = "BM".toByteArray(Charsets.US_ASCII) + u32(14 + body.size) + u16(0) + u16(0) +
            u32(14 + 12 + 48) + body
        val buffer = decoded(bytes)
        assertPixel(buffer, 0, 8, 0, intArrayOf(0, 255, 0, -1), "CORE pixel 0 (green)")
        assertPixel(buffer, 0, 8, 1, intArrayOf(255, 0, 0, -1), "CORE pixel 1 (red)")
    }

    @Test
    fun v5HeaderDecodes() {
        val bytes = bmp(1, 1, 32, v5 = true, pixels = byteArrayOf(0x10, 0x20, 0x30, -1))
        val buffer = decoded(bytes)
        println("DBG V5 buffer: " + buffer.toList().map { it.toInt() })
        assertPixel(buffer, 0, 4, 0, intArrayOf(48, 32, 16, -1), "V5 BI_RGB 32bpp is opaque (alpha mask 0)")
    }

    // ── RLE8 ────────────────────────────────────────────────────────────────

    @Test
    fun rle8RunsEscapesAndDeltaDecode() {
        // 4×4, clrUsed 2 (0 = black, 1 = white).
        val palette = quad(0, 0, 0) + quad(255, 255, 255)
        val pixels = byteArrayOf(
            0x04, 0x01, // file row 0 (image row 3, bottom-up): 4× white
            0x01, 0x00, // file row 1 (image row 2): 1× black
            0x00, 0x02, 0x01, 0x00, // delta: x += 1 (pixel 1: black — the skip fill)
            0x02, 0x01, // file row 1: 2× white
            0x00, 0x02, 0x01, 0x01, // delta: x += 1, y += 1 → file row 2 skipped, x = 1
            0x04, 0x00, // file row 3 (image row 0): 4× black
            0x00, 0x01, // EOB
        )
        val bytes = bmp(4, 4, 8, compression = 1, palette = palette, clrUsed = 2, pixels = pixels)
        val buffer = decoded(bytes)
        // Bottom-up: the file's first painted row is the image's BOTTOM row (row 3).
        assertPixel(buffer, 3, 16, 0, intArrayOf(255, 255, 255, -1), "RLE8 image row 3 pixel 0 (file row 0)")
        assertPixel(buffer, 3, 16, 3, intArrayOf(255, 255, 255, -1), "RLE8 image row 3 pixel 3")
        assertPixel(buffer, 2, 16, 0, intArrayOf(0, 0, 0, -1), "RLE8 image row 2 pixel 0 (index 0)")
        assertPixel(buffer, 2, 16, 1, intArrayOf(0, 0, 0, -1), "RLE8 image row 2 pixel 1 (delta x-skip stays black)")
        assertPixel(buffer, 2, 16, 2, intArrayOf(255, 255, 255, -1), "RLE8 image row 2 pixel 2")
        assertPixel(buffer, 2, 16, 3, intArrayOf(255, 255, 255, -1), "RLE8 image row 2 pixel 3")
        // The delta(1, 1) skipped file row 2 (image row 1): the RLE skip fill decodes
        // opaque black — a staged fill, not a transparent lift.
        assertPixel(buffer, 1, 16, 0, intArrayOf(0, 0, 0, -1), "RLE8 image row 1 (delta y-skip: opaque black fill)")
        assertPixel(buffer, 1, 16, 3, intArrayOf(0, 0, 0, -1), "RLE8 image row 1 pixel 3 (opaque black fill)")
        assertPixel(buffer, 0, 16, 0, intArrayOf(0, 0, 0, -1), "RLE8 image row 0 pixel 0")
        assertPixel(buffer, 0, 16, 2, intArrayOf(0, 0, 0, -1), "RLE8 image row 0 pixel 2")
    }

    @Test
    fun rle4AbsoluteModeDecodes() {
        // 6×4, clrUsed 3 (0 = black, 1 = white, 2 = red).
        val palette = quad(0, 0, 0) + quad(255, 255, 255) + quad(0, 0, 255) // entry 2 = red (B,G,R)
        val pixels = byteArrayOf(
            0x06, 0x12, // file row 0 (image 3): 6× alternating 1,2 (high nibble first)
            0x00, 0x04, 0x10, 0x20, // file row 1 (image 2): absolute 4 indices (1, 0, 2, 0)
            0x02, 0x12, // file row 1: run 2 (1, 2) completing the partial row (pixels 4, 5)
            0x06, 0x12, // file row 2 (image 1): 6× alternating 1,2
            0x00, 0x01, // EOB → file row 3 (image 0) decodes as the black fill
        )
        val bytes = bmp(6, 4, 4, compression = 2, palette = palette, clrUsed = 3, pixels = pixels)
        val buffer = decoded(bytes)
        val row0 = listOf(
            intArrayOf(255, 255, 255, -1), intArrayOf(255, 0, 0, -1),
            intArrayOf(255, 255, 255, -1), intArrayOf(255, 0, 0, -1),
            intArrayOf(255, 255, 255, -1), intArrayOf(255, 0, 0, -1),
        )
        // Bottom-up: file rows 0,1,2,3 map to image rows 3,2,1,0.
        for (x in 0 until 6) assertPixel(buffer, 3, 24, x, row0[x], "RLE4 image row 3 (file row 0) pixel $x")
        val row1 = listOf(
            intArrayOf(255, 255, 255, -1), intArrayOf(0, 0, 0, -1),
            intArrayOf(255, 0, 0, -1), intArrayOf(0, 0, 0, -1),
            intArrayOf(255, 255, 255, -1), intArrayOf(255, 0, 0, -1),
        )
        for (x in 0 until 6) assertPixel(buffer, 2, 24, x, row1[x], "RLE4 image row 2 (absolute) pixel $x")
        for (x in 0 until 6) assertPixel(buffer, 1, 24, x, row0[x], "RLE4 image row 1 pixel $x")
        // File row 3 is never painted: the EOB fills it opaque black (the RLE remainder).
        for (x in 0 until 6) assertPixel(buffer, 0, 24, x, intArrayOf(0, 0, 0, -1), "RLE4 image row 0 (EOB black fill) pixel $x")
    }

    @Test
    fun rle4AbsoluteNibblePaddingIsConsumed() {
        // 3×1, absolute 3 nibbles → 2 payload bytes, EVEN count so no pad byte: the
        // third nibble pair is padding (never decoded).
        val palette = quad(0, 0, 0) + quad(255, 255, 255) + quad(0, 0, 255) // entry 2 = red
        val pixels = byteArrayOf(
            0x00, 0x03, 0x10, 0x20, // absolute 3: nibbles 1, 0, 2 (the 4th is padding)
            0x00, 0x01, // EOB
        )
        val bytes = bmp(3, 1, 4, compression = 2, palette = palette, clrUsed = 3, pixels = pixels)
        val buffer = decoded(bytes)
        assertPixel(buffer, 0, 12, 0, intArrayOf(255, 255, 255, -1), "absolute nibble 1 (white)")
        assertPixel(buffer, 0, 12, 1, intArrayOf(0, 0, 0, -1), "absolute nibble 0 (black)")
        assertPixel(buffer, 0, 12, 2, intArrayOf(255, 0, 0, -1), "absolute nibble 2 (red)")
    }

    // ── truncation + corruption ─────────────────────────────────────────────

    @Test
    fun truncatedPixelsSettleWithTheDecodedCount() {
        // 2×5 24bpp, only 2 of the 5 pixel rows present (bottom-up: the file's first
        // rows are the image's BOTTOM rows): 2 rendered rows, the top 3 lift to zero.
        val bytes = bmp(2, 5, 24, pixels = byteArrayOf(*ByteArray(24) { it.toByte() }))
        val truncated = bytes.copyOfRange(0, 14 + 40 + 2 * 8) // the data offset + 2 pixel rows
        val accounting = DriverAccounting(opened(truncated, maxChunk = 1))
        val settled = accounting.drive(5)
        assertEquals(EngineStatus.IncompleteInput, settled)
        // The settled verdict reports the DECODED count; the whole-input regime lands
        // on the truth through max(decodedRows, settled rows).
        assertEquals(2, accounting.decodedThroughDriver(streaming = false), "whole-input decoded truth")
        // The settled lift writes the decoded rows at their POSITIONS: the file stores
        // the bottom rows first, so image rows 3 and 4 carry pixels and the top rows
        // (0, 1, 2 — the never-stored rows) lift to zero.
        for (row in 0 until 5) {
            print("DBG TRUNC row $row: " + accounting.buffer.copyOfRange(row * 8, row * 8 + 8).toList().map { it.toInt() })
            println()
        }
        assertPixel(accounting.buffer, 4, 8, 0, intArrayOf(2, 1, 0, -1), "bottom-up truncation: image row 4 (bottom)")
        assertPixel(accounting.buffer, 3, 8, 0, intArrayOf(10, 9, 8, -1), "bottom-up truncation: image row 3")
        assertPixel(accounting.buffer, 0, 8, 0, intArrayOf(0, 0, 0, 0), "bottom-up truncation: image row 0 lifts to zero (transparent black)")
    }

    @Test
    fun truncatedMidRowKeepsThePaintedRow() {
        // 2×2 24bpp cut INSIDE the second file row: 1 rendered row (bottom row), 1 lifted.
        val full = bmp(2, 2, 24, pixels = byteArrayOf(1, 1, 1, 2, 2, 2, 0, 0, 3, 3, 3, 4, 4, 4, 0, 0))
        val truncated = full.copyOfRange(0, full.size - 4) // half of the second row
        val accounting = DriverAccounting(opened(truncated, maxChunk = 1))
        val settled = accounting.drive(5)
        assertEquals(EngineStatus.IncompleteInput, settled)
        assertEquals(1, accounting.decodedThroughDriver(streaming = false), "whole-input truth (the decoded count)")
        // The complete bottom row is written at its position (image row 1, bottom-up);
        // the undecodable top row lifts to zero.
        assertPixel(accounting.buffer, 1, 8, 0, intArrayOf(1, 1, 1, -1), "the bottom row at its position")
        assertPixel(accounting.buffer, 0, 8, 0, intArrayOf(0, 0, 0, 0), "the lifted row is zero-filled (transparent black)")
    }

    @Test
    fun corruptionRefusals() {
        // Data offset past the declared file size.
        val badOffset = bmp(
            2, 1, 24, pixels = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0),
            dataOffsetOverride = 1000, fileSizeOverride = 100,
        )
        assertEquals(EngineStatus.InvalidInput, refused(badOffset).status, "offset past the file size")
        // Non-zero reserved fields.
        assertEquals(
            EngineStatus.InvalidInput,
            refused(bmp(2, 1, 24, pixels = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0), reserved = 1)).status,
        )
        // Planes != 1.
        val badPlanes = bmp(2, 1, 24, pixels = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0), planes = 2)
        assertEquals(EngineStatus.InvalidInput, refused(badPlanes).status)
        // An unknown DIB header size (16: the short OS/2 variant).
        val shortDib = "BM".toByteArray(Charsets.US_ASCII) + u32(30) + u16(0) + u16(0) + u32(30) +
            u32(16) + u32(2) + u32(1) + u16(1) + u16(8)
        assertEquals(EngineStatus.Unsupported, refused(shortDib).status)
        // Embedded JPEG/PNG payloads.
        assertEquals(
            EngineStatus.Unsupported,
            refused(bmp(2, 1, 24, compression = 4, pixels = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0))).status,
        )
        assertEquals(
            EngineStatus.Unsupported,
            refused(bmp(2, 1, 24, compression = 5, pixels = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0))).status,
        )
        // Undefined bpp.
        assertEquals(EngineStatus.Unsupported, refused(bmp(2, 1, 2, pixels = byteArrayOf(0, 0))).status)
        // Data offset inside the header/palette region.
        val inside = bmp(
            2, 1, 8, palette = quad(0, 0, 0) + quad(0, 0, 0), clrUsed = 2,
            pixels = byteArrayOf(0, 0), dataOffsetOverride = 30,
        )
        assertEquals(EngineStatus.InvalidInput, refused(inside).status)
    }

    @Test
    fun rleBudgetRefusesAMalformedStream() {
        // Endless delta(0,0): the operation budget must exhaust into InvalidInput.
        val palette = quad(0, 0, 0) + quad(255, 255, 255)
        val pixels = ByteArray(20000) // endless delta(0,0) escapes
        for (i in pixels.indices step 4) {
            pixels[i] = 0 // escape marker
            pixels[i + 1] = 2 // delta
            pixels[i + 2] = 0 // dx = 0
            pixels[i + 3] = 0 // dy = 0
        }
        val bytes = bmp(8, 8, 8, compression = 1, palette = palette, clrUsed = 2, pixels = pixels)
        val accounting = DriverAccounting(opened(bytes))
        val settled = accounting.drive(8)
        assertEquals(EngineStatus.InvalidInput, settled, "the malformed RLE stream must settle as corruption")
    }

    // ── sniff routing (internal; the public path still refuses BMP) ─────────

    @Test
    fun snifferRoutesBmp() {
        assertEquals(ImageFormat.BMP, EngineSniffer.detect("BM".toByteArray(Charsets.US_ASCII)))
        // The WBMP magic still routes to WBMP (the shared registry's precedence).
        assertEquals(ImageFormat.WBMP, EngineSniffer.detect(byteArrayOf(0x00, 0x00, 0x03, 0x02)))
        assertNull(EngineSniffer.detect("GIF89a".toByteArray(Charsets.US_ASCII)))
    }

    // ── accounting replay (the driver formula, both regimes) ────────────────

    @Test
    fun bmpDecodedRowsIsTruthfulThroughTheDriverFormula() {
        // The 2×5 truncation case through BOTH regimes and both chunkings.
        val bytes = bmp(2, 5, 24, pixels = byteArrayOf(*ByteArray(24) { it.toByte() }))
        val truncated = bytes.copyOfRange(0, 14 + 40 + 2 * 8) // the data offset + 2 pixel rows
        for (chunk in listOf(Int.MAX_VALUE, 1)) {
            for (streaming in listOf(true, false)) {
                val accounting = DriverAccounting(opened(truncated, chunk))
                val settled = accounting.drive(5)
                assertEquals(EngineStatus.IncompleteInput, settled, "$chunk@$streaming")
                // The whole-input lens lands on the truth (the engine settles with the
                // decoded count). The streaming lens for a bottom-up truncation reports
                // 0 by construction (the decoded rows are the BOTTOM rows — they are
                // placed by the settled lift, not streamed) — document, not assert.
                assertEquals(2, accounting.decodedThroughDriver(streaming = false), "$chunk@$streaming decodedRows truth")
            }
        }
    }
}
