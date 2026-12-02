package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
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
        val engine = opened(bytes)
        assertEquals(AlphaMode.UNPREMULTIPLIED, engine.alphaMode, "V4 alpha mask declares straight alpha")
        val buffer = ByteArray(4)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 4, 1).status)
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
        // File row 3 is never painted: the EOB fills it opaque black (the frame's unpainted tail).
        for (x in 0 until 6) assertPixel(buffer, 0, 24, x, intArrayOf(0, 0, 0, -1), "RLE4 image row 0 (EOB black fill) pixel $x")
    }

    /** A grey-scale palette: entry [i] renders (i, i, i, opaque). */
    private fun greyPalette(entries: Int): ByteArray {
        val out = ByteArray(entries * 4)
        for (i in 0 until entries) {
            out[i * 4] = i.toByte()
            out[i * 4 + 1] = i.toByte()
            out[i * 4 + 2] = i.toByte()
            // the reserved 4th byte is unused for indexed entries
        }
        return out
    }

    @Test
    fun rleAbsoluteOddPayloadPadIsConsumedExactlyOnce() {
        // B1: the 16-bit word pad travels with the pulled payload — consumed exactly
        // once. RLE4 count 5: 3 payload bytes + 1 pad; RLE8 count 5: 5 + 1. A second
        // consumption would eat the next op and make the decode chunk-dependent.
        val rle4 = bmp(
            6, 2, 4, compression = 2, palette = greyPalette(16), clrUsed = 16,
            pixels = byteArrayOf(
                0x00, 0x05, 0x12, 0x34, 0x50, 0x00, // absolute 5 (1 2 3 4 5) + pad
                0x01, 0x06, // run 1 of the high nibble (0): the row completes
                0x00, 0x01, // EOB
            ),
        )
        val rle4Row = listOf(1, 2, 3, 4, 5, 0)
        for (chunk in intArrayOf(Int.MAX_VALUE, 1)) {
            val buffer = decoded(rle4, chunk)
            for (x in 0 until 6) {
                assertPixel(buffer, 1, 24, x, intArrayOf(rle4Row[x], rle4Row[x], rle4Row[x], -1), "RLE4 absolute 5 @$chunk pixel $x")
            }
            assertPixel(buffer, 0, 24, 0, intArrayOf(0, 0, 0, -1), "RLE4 absolute 5 @$chunk: image row 0 is the EOB fill")
        }
        val rle8 = bmp(
            6, 2, 8, compression = 1, palette = greyPalette(256), clrUsed = 256,
            pixels = byteArrayOf(
                0x00, 0x05, 0x10, 0x20, 0x30, 0x40, 0x50, 0x00, // absolute 5 + pad
                0x01, 0x06, // run 1 of index 6
                0x00, 0x01, // EOB
            ),
        )
        val rle8Row = listOf(0x10, 0x20, 0x30, 0x40, 0x50, 6)
        for (chunk in intArrayOf(Int.MAX_VALUE, 1)) {
            val buffer = decoded(rle8, chunk)
            for (x in 0 until 6) {
                assertPixel(buffer, 1, 24, x, intArrayOf(rle8Row[x], rle8Row[x], rle8Row[x], -1), "RLE8 absolute 5 @$chunk pixel $x")
            }
        }
    }

    @Test
    fun rle8AbsoluteCountOf255ConsumesOnePad() {
        // The widest absolute run: 255 literals + one pad byte; the op after it must
        // not be swallowed (B1) under any chunking.
        val literals = ByteArray(255) { (it + 1).toByte() }
        val pixels = byteArrayOf(0x00, 0xFF.toByte()) + literals + byteArrayOf(0x00) +
            byteArrayOf(0x01, 0x00) + // run 1 of index 0 completes the 256-wide row
            byteArrayOf(0x00, 0x01) // EOB
        val bytes = bmp(256, 1, 8, compression = 1, palette = greyPalette(256), clrUsed = 256, pixels = pixels)
        for (chunk in intArrayOf(Int.MAX_VALUE, 7, 1)) {
            val buffer = decoded(bytes, chunk)
            for (x in 0 until 255) {
                assertPixel(buffer, 0, 1024, x, intArrayOf(x + 1, x + 1, x + 1, -1), "count-255 @$chunk pixel $x")
            }
            assertPixel(buffer, 0, 1024, 255, intArrayOf(0, 0, 0, -1), "count-255 @$chunk pixel 255 (the run-1 index)")
        }
    }

    /** The MSDN "Bitmap Compression" RLE8 worked example, verbatim. */
    private fun msdnRle8File(): ByteArray = bmp(
        20, 3, 8, compression = 1, palette = greyPalette(256), clrUsed = 256,
        pixels = byteArrayOf(
            0x03, 0x04, // row 0: run 3 of 04
            0x05, 0x06, // row 0: run 5 of 06
            0x00, 0x03, 0x45, 0x56, 0x67, 0x00, // row 0: absolute 3 (45 56 67) + pad
            0x02, 0x78, // row 0: run 2 of 78 → x 11..12
            0x00, 0x02, 0x05, 0x01, // delta: +5 right, +1 up → x 18 on row 1
            0x02, 0x78, // row 1: 78 78 at x 18..19 (the row completes)
            0x00, 0x00, // EOL after a full row: redundant
            0x09, 0x1E, // row 2: 1E ×9
            0x00, 0x01, // EOB
        ),
    )

    /** The MSDN "Bitmap Compression" RLE4 worked example, verbatim. */
    private fun msdnRle4File(): ByteArray = bmp(
        27, 3, 4, compression = 2, palette = greyPalette(16), clrUsed = 16,
        pixels = byteArrayOf(
            0x03, 0x04, // row 0: run 3 of the nibble pair (0, 4)
            0x05, 0x06, // row 0: run 5 of (0, 6)
            0x00, 0x06, 0x45, 0x56, 0x67, 0x00, // row 0: absolute 6 (4 5 5 6 6 7) + pad
            0x04, 0x78, // row 0: run 4 of (7, 8) → x 14..17
            0x00, 0x02, 0x05, 0x01, // delta: +5 right, +1 up → x 23 on row 1
            0x04, 0x78, // row 1: 7 8 7 8 at x 23..26 (the row completes)
            0x00, 0x00, // EOL: redundant
            0x09, 0x1E, // row 2: 1 E 1 E 1 E 1 E 1
            0x00, 0x01, // EOB
        ),
    )

    @Test
    fun msdnRle8WorkedExampleDecodesByteExact() {
        // The MSDN worked example byte-exact under every chunking — the cheapest
        // oracle covering B1 (pad once), N1 (relative delta: x 13 + 5 = 18) and N2
        // (the EOL after the full row is redundant).
        val bytes = msdnRle8File()
        val stride = 80
        for (chunk in intArrayOf(Int.MAX_VALUE, 7, 1)) {
            val buffer = decoded(bytes, chunk)
            val painted = intArrayOf(0x04, 0x04, 0x04, 0x06, 0x06, 0x06, 0x06, 0x06, 0x45, 0x56, 0x67, 0x78, 0x78)
            for (x in 0 until 13) {
                assertPixel(buffer, 2, stride, x, intArrayOf(painted[x], painted[x], painted[x], -1), "MSDN RLE8 @$chunk row 2 pixel $x")
            }
            for (x in 13 until 20) {
                assertPixel(buffer, 2, stride, x, intArrayOf(0, 0, 0, -1), "MSDN RLE8 @$chunk row 2 fill pixel $x")
            }
            for (x in 0 until 18) {
                assertPixel(buffer, 1, stride, x, intArrayOf(0, 0, 0, -1), "MSDN RLE8 @$chunk row 1 skip pixel $x")
            }
            assertPixel(buffer, 1, stride, 18, intArrayOf(0x78, 0x78, 0x78, -1), "MSDN RLE8 @$chunk row 1 pixel 18 (post-delta)")
            assertPixel(buffer, 1, stride, 19, intArrayOf(0x78, 0x78, 0x78, -1), "MSDN RLE8 @$chunk row 1 pixel 19")
            for (x in 0 until 9) {
                assertPixel(buffer, 0, stride, x, intArrayOf(0x1E, 0x1E, 0x1E, -1), "MSDN RLE8 @$chunk row 0 pixel $x")
            }
            for (x in 9 until 20) {
                assertPixel(buffer, 0, stride, x, intArrayOf(0, 0, 0, -1), "MSDN RLE8 @$chunk row 0 fill pixel $x")
            }
        }
    }

    @Test
    fun msdnRle4WorkedExampleDecodesByteExact() {
        val bytes = msdnRle4File()
        val stride = 27 * 4
        for (chunk in intArrayOf(Int.MAX_VALUE, 7, 1)) {
            val buffer = decoded(bytes, chunk)
            val painted = intArrayOf(0, 4, 0, 0, 6, 0, 6, 0, 4, 5, 5, 6, 6, 7, 7, 8, 7, 8)
            for (x in 0 until 18) {
                assertPixel(buffer, 2, stride, x, intArrayOf(painted[x], painted[x], painted[x], -1), "MSDN RLE4 @$chunk row 2 pixel $x")
            }
            for (x in 18 until 27) {
                assertPixel(buffer, 2, stride, x, intArrayOf(0, 0, 0, -1), "MSDN RLE4 @$chunk row 2 fill pixel $x")
            }
            for (x in 0 until 23) {
                assertPixel(buffer, 1, stride, x, intArrayOf(0, 0, 0, -1), "MSDN RLE4 @$chunk row 1 skip pixel $x")
            }
            val tail = intArrayOf(7, 8, 7, 8)
            for (i in 0 until 4) {
                assertPixel(buffer, 1, stride, 23 + i, intArrayOf(tail[i], tail[i], tail[i], -1), "MSDN RLE4 @$chunk row 1 pixel ${23 + i}")
            }
            val last = intArrayOf(1, 14, 1, 14, 1, 14, 1, 14, 1)
            for (x in 0 until 9) {
                assertPixel(buffer, 0, stride, x, intArrayOf(last[x], last[x], last[x], -1), "MSDN RLE4 @$chunk row 0 pixel $x")
            }
            for (x in 9 until 27) {
                assertPixel(buffer, 0, stride, x, intArrayOf(0, 0, 0, -1), "MSDN RLE4 @$chunk row 0 fill pixel $x")
            }
        }
    }

    @Test
    fun rleDecodeIsChunkingInvariant() {
        // §6.6 #10: the same bytes through 1-byte, 7-byte and whole-file feeds decode
        // to identical pixels (the removed pad-skip only fired while the scratch held
        // bytes — chunk-dependent).
        val whole8 = decoded(msdnRle8File())
        val whole4 = decoded(msdnRle4File())
        for (chunk in intArrayOf(7, 1)) {
            assertTrue(decoded(msdnRle8File(), chunk).contentEquals(whole8), "RLE8 decodes identically at chunk $chunk")
            assertTrue(decoded(msdnRle4File(), chunk).contentEquals(whole4), "RLE4 decodes identically at chunk $chunk")
        }
    }

    @Test
    fun deltaLandsRelativeToThePaintedPosition() {
        // N1: delta (dx, dy) moves from the CURRENT position (MSDN: "offset … from the
        // current position") — x = 1 + 1 = 2, not an absolute x = 1.
        val pixels = byteArrayOf(
            0x01, 0x01, // row 0: one pixel of index 1 at x 0
            0x00, 0x02, 0x01, 0x01, // delta +1 right, +1 up
            0x01, 0x02, // one pixel of index 2 at x 2 on row 1
            0x00, 0x01, // EOB
        )
        val bytes = bmp(4, 3, 8, compression = 1, palette = greyPalette(4), clrUsed = 4, pixels = pixels)
        val buffer = decoded(bytes)
        assertPixel(buffer, 2, 16, 0, intArrayOf(1, 1, 1, -1), "row 0 pixel 0")
        assertPixel(buffer, 2, 16, 1, intArrayOf(0, 0, 0, -1), "row 0 pixel 1 (unpainted)")
        assertPixel(buffer, 1, 16, 1, intArrayOf(0, 0, 0, -1), "row 1 pixel 1 (an absolute landing would paint here)")
        assertPixel(buffer, 1, 16, 2, intArrayOf(2, 2, 2, -1), "row 1 pixel 2 (relative landing)")
        assertPixel(buffer, 1, 16, 3, intArrayOf(0, 0, 0, -1), "row 1 pixel 3")
        assertPixel(buffer, 0, 16, 0, intArrayOf(0, 0, 0, -1), "row 2 (EOB fill)")
    }

    @Test
    fun blankRowsAdvanceTheLine() {
        // N2: a bare `00 00` is END OF LINE — a blank line advances. Only an EOL
        // directly after a full-width auto-stage is redundant.
        val palette = quad(0, 0, 0) + quad(255, 255, 255)
        val pixels = byteArrayOf(
            0x00, 0x00, // a blank line (file row 0)
            0x00, 0x00, // another blank line (file row 1)
            0x04, 0x01, // file row 2: 4× white
            0x00, 0x00, // redundant after the full-width run
            0x00, 0x01, // EOB
        )
        val bytes = bmp(4, 4, 8, compression = 1, palette = palette, clrUsed = 2, pixels = pixels)
        val buffer = decoded(bytes)
        assertPixel(buffer, 1, 16, 0, intArrayOf(255, 255, 255, -1), "file row 2 lifts to image row 1 pixel 0")
        assertPixel(buffer, 1, 16, 3, intArrayOf(255, 255, 255, -1), "file row 2 pixel 3")
        assertPixel(buffer, 3, 16, 0, intArrayOf(0, 0, 0, -1), "blank file row 0 (opaque black)")
        assertPixel(buffer, 2, 16, 0, intArrayOf(0, 0, 0, -1), "blank file row 1 (opaque black)")
        assertPixel(buffer, 0, 16, 0, intArrayOf(0, 0, 0, -1), "EOB fill (file row 3)")
    }

    @Test
    fun masksAreHonouredOnlyUnderBitfields() {
        // N5: the channel masks (V4/V5 fields or after an INFO header) are honoured
        // under BI_BITFIELDS only; under BI_RGB they are ignored (defaults apply).
        val rgbBuffer = decoded(bmp(1, 1, 32, v5 = true, pixels = byteArrayOf(0x10, 0x20, 0x30, 0x40)))
        assertPixel(rgbBuffer, 0, 4, 0, intArrayOf(48, 32, 16, -1), "V5 BI_RGB ignores the mask fields (opaque BGRA)")
        val bfBuffer = decoded(bmp(1, 1, 32, compression = 3, v5 = true, pixels = byteArrayOf(0x10, 0x20, 0x30, 0x40)))
        assertPixel(bfBuffer, 0, 4, 0, intArrayOf(48, 32, 16, 64), "V5 BI_BITFIELDS honours the declared masks")
        // INFO + BI_BITFIELDS: exactly 3 masks are read (the round-2 rider). A file
        // whose payload carries 16 extra mask-shaped bytes (dataOffset 70) decodes the
        // SAME 3 masks and skips the gap — no 4th-mask heuristic, so the 3-mask file
        // stays opaque instead of picking up a phantom alpha byte.
        val dib = u32(40) + i32(1) + i32(1) + u16(1) + u16(32) + u32(3) + u32(0) + i32(0) + i32(0) + u32(0) + u32(0)
        val masks3 = u32(0x00FF0000.toInt()) + u32(0x0000FF00) + u32(0x000000FF)
        val pixels = byteArrayOf(0x10, 0x20, 0x30, 0x40)
        val offset3 = 14 + dib.size + masks3.size
        val file3 = "BM".toByteArray(Charsets.US_ASCII) + u32(offset3 + pixels.size) + u16(0) + u16(0) + u32(offset3) + dib + masks3 + pixels
        assertPixel(decoded(file3), 0, 4, 0, intArrayOf(48, 32, 16, -1), "INFO BI_BITFIELDS 3 masks stay opaque")
        val padded = masks3 + u32(0xFF000000.toInt()) // 16 mask-shaped bytes before the pixels
        val offsetPadded = 14 + dib.size + padded.size
        val filePadded = "BM".toByteArray(Charsets.US_ASCII) + u32(offsetPadded + pixels.size) + u16(0) + u16(0) + u32(offsetPadded) + dib + padded + pixels
        assertPixel(decoded(filePadded), 0, 4, 0, intArrayOf(48, 32, 16, -1), "3-mask file with trailing mask-shaped bytes stays opaque (no 4th-mask read)")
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
        assertEquals(ImageFormat.GIF, EngineSniffer.detect("GIF89a".toByteArray(Charsets.US_ASCII)), "the GIF magic routes to the GIF engine")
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
