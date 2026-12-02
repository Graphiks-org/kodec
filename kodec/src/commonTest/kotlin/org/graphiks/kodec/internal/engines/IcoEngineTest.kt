package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * The ICO engine over hand-built fixtures: the directory variants (icon/cursor, the
 * 0-byte = 256 edge), embedded BMP entries (palette + 32-bpp alpha + the AND-mask
 * combination rule), the PNG-type scoping verdict, per-entry failure granularity,
 * any-order frames with the driver-accounting shape, and the sniff routing.
 */
class IcoEngineTest {

    // ── fixtures ────────────────────────────────────────────────────────────

    /** An AND mask with only [transparents] (image-row to x) bits set to 1. */
    private fun andMask(width: Int, height: Int, transparents: List<Pair<Int, Int>>): ByteArray {
        val rowBytes = (width + 31) / 32 * 4
        val mask = ByteArray(rowBytes * height)
        for ((imageRow, x) in transparents) {
            val fileRow = height - 1 - imageRow // the mask shares the XOR row order
            mask[fileRow * rowBytes + (x shr 3)] = (1 shl (7 - (x and 7))).toByte()
        }
        return mask
    }

    /** One 8-bpp XOR plane, bottom-up: [imageRows] lists the IMAGE rows top-down. */
    private fun xor8(width: Int, height: Int, imageRows: List<IntArray>): ByteArray {
        val stride = (width + 3) / 4 * 4
        val out = ByteArray(stride * height)
        for (fileRow in 0 until height) {
            val imageRow = height - 1 - fileRow
            imageRows[imageRow].forEachIndexed { x, v -> out[fileRow * stride + x] = v.toByte() }
        }
        return out
    }

    /** One 32-bpp XOR plane, bottom-up: [imageRows] lists the IMAGE rows as 0xAARRGGBB. */
    private fun xor32(width: Int, height: Int, imageRows: List<IntArray>): ByteArray {
        val out = ByteArray(width * 4 * height)
        for (fileRow in 0 until height) {
            val imageRow = height - 1 - fileRow
            for (x in 0 until width) {
                val rgba = imageRows[imageRow][x]
                val o = (fileRow * width + x) * 4
                out[o] = ((rgba shr 16) and 0xFF).toByte() // B
                out[o + 1] = ((rgba shr 8) and 0xFF).toByte() // G
                out[o + 2] = (rgba and 0xFF).toByte() // R
                out[o + 3] = ((rgba shr 24) and 0xFF).toByte() // A
            }
        }
        return out
    }

    /** The row channels of one pixel — this engine's rows are R, G, B, A bytes. */
    private fun pixel(buffer: ByteArray, width: Int, row: Int, x: Int): List<Int> {
        val o = (row * width + x) * 4
        return listOf(buffer[o], buffer[o + 1], buffer[o + 2], buffer[o + 3]).map { it.toInt() and 0xFF }
    }

    /** Identity-palette canvases: the R channel of every pixel equals its index. */
    private fun assertCanvas(buffer: ByteArray, width: Int, expected: List<IntArray>, where: String) {
        for (row in expected.indices) {
            for (x in expected[row].indices) {
                assertEquals(expected[row][x], pixel(buffer, width, row, x)[0], "$where row $row pixel $x")
            }
        }
    }

    // ── frames + embedded BMP ───────────────────────────────────────────────

    @Test
    fun multiEntryFramesDecodeInAnyOrder() {
        // Three 2×2 8-bpp entries; frame 2 is requested FIRST (the deepest read pulls
        // and stages entries 0 and 1 too), then 0 and 1 re-deliver from the staging.
        fun entry(topLeft: Int) = IcoEntry(
            2, 2,
            icoBmpEntry(2, 2, 8, xor8(2, 2, listOf(intArrayOf(topLeft, topLeft + 1), intArrayOf(topLeft + 2, topLeft + 3)))),
        )
        val engine = icoOpen(icoFile(listOf(entry(0), entry(10), entry(20))))
        assertEquals(3, engine.frameCount)
        assertEquals(2, engine.width) // the FIRST entry's declared canvas
        assertEquals(2, engine.height)
        assertEquals(AlphaMode.UNPREMULTIPLIED, engine.alphaMode)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(2, buffer, 0, 8, 2).status)
        assertCanvas(buffer, 2, listOf(intArrayOf(20, 21), intArrayOf(22, 23)), "frame 2 (read first)")
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertCanvas(buffer, 2, listOf(intArrayOf(0, 1), intArrayOf(2, 3)), "frame 0 (any order)")
        assertEquals(EngineStatus.Done, engine.read(1, buffer, 0, 8, 2).status)
        assertCanvas(buffer, 2, listOf(intArrayOf(10, 11), intArrayOf(12, 13)), "frame 1 (any order)")
        engine.close()
    }

    @Test
    fun andMaskMakesPixelsTransparent() {
        // 8-bpp: the mask decides per pixel. Image row 0 pixel 3 has AND=1 → fully
        // transparent; everything else AND=0 → the opaque XOR color.
        val xor = xor8(4, 2, listOf(intArrayOf(2, 2, 2, 2), intArrayOf(1, 1, 1, 1)))
        val mask = andMask(4, 2, listOf(0 to 3))
        val engine = icoOpen(icoFile(listOf(IcoEntry(4, 2, icoBmpEntry(4, 2, 8, xor, mask)))))
        val buffer = ByteArray(4 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 16, 2).status)
        assertEquals(listOf(2, 2, 2, 255), pixel(buffer, 4, 0, 0), "AND=0 keeps the opaque XOR color")
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 4, 0, 3), "AND=1 → fully transparent")
        assertEquals(listOf(1, 1, 1, 255), pixel(buffer, 4, 1, 1), "image row 1 (file row 0) untouched")
        engine.close()
    }

    @Test
    fun the32BppAlphaChannelIgnoresTheAndMask() {
        // A 32-bpp entry carries a real alpha channel: its AND mask is ignored even
        // when it is all-1 (the spec's masks are typically all-0 there; combining per
        // pixel would let a stale mask clobber declared alpha).
        val top = intArrayOf((0x80 shl 24) or 0x0A0B0C, (0xFF shl 24) or 0x010203)
        val bottom = intArrayOf((0x40 shl 24) or 0x030201, (0xFF shl 24) or 0x040506)
        val xor = xor32(2, 2, listOf(top, bottom))
        val allOpaque = ByteArray(((2 + 31) / 32 * 4) * 2) // AND=0 → all opaque
        val allTransparent = ByteArray(((2 + 31) / 32 * 4) * 2) { 0xFF.toByte() } // AND=1
        val engine = icoOpen(
            icoFile(
                listOf(
                    IcoEntry(2, 2, icoBmpEntry(2, 2, 32, xor, allTransparent)),
                    IcoEntry(2, 2, icoBmpEntry(2, 2, 32, xor, allOpaque)),
                ),
            ),
        )
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(listOf(12, 11, 10, 128), pixel(buffer, 2, 0, 0), "the XOR alpha stands (R, G, B, A)")
        assertEquals(listOf(1, 2, 3, 64), pixel(buffer, 2, 1, 0), "the all-1 mask did not clobber the alpha")
        assertEquals(EngineStatus.Done, engine.read(1, buffer, 0, 8, 2).status)
        assertEquals(listOf(12, 11, 10, 128), pixel(buffer, 2, 0, 0), "an all-0 mask decodes identically")
        engine.close()
    }

    @Test
    fun theDirectoryWidthByteZeroMeans256() {
        // The spec's edge: width/height bytes 0 declare a 256×256 canvas.
        val xor = xor8(256, 256, List(256) { row -> IntArray(256) { row.coerceAtMost(255) } })
        val engine = icoOpen(icoFile(listOf(IcoEntry(256, 256, icoBmpEntry(256, 256, 8, xor)))))
        assertEquals(256, engine.width)
        assertEquals(256, engine.height)
        val buffer = ByteArray(256 * 4 * 256)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 1024, 256).status)
        engine.close()
    }

    @Test
    fun cursorTypeDirectoryDecodesLikeAnIcon() {
        // Type 2 = cursor: the payload layout is identical (the entry's planes/bitCount
        // fields would carry the hotspot, which the SPI does not expose — documented).
        val xor = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(1, 1)))
        val engine = icoOpen(icoFile(listOf(IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor))), type = 2))
        assertEquals(1, engine.frameCount)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        engine.close()
    }

    // ── scoping + granularity ───────────────────────────────────────────────

    @Test
    fun pngTypedEntryRefusesUnsupportedWhileTheOthersDecode() {
        // The scoping decision: PNG-typed payloads (the magic at the entry offset) →
        // Unsupported, per entry; the BMP entries before and after still decode.
        val xor = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(1, 1)))
        val engine = icoOpen(
            icoFile(
                listOf(
                    IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor)),
                    IcoEntry(2, 2, icoPngEntry()),
                    IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor)),
                ),
            ),
        )
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        val refused = engine.read(1, buffer, 0, 8, 2)
        assertEquals(EngineStatus.Unsupported, refused.status, "the PNG-typed payload refuses per entry")
        assertEquals(0, refused.rows)
        assertEquals(EngineStatus.Done, engine.read(2, buffer, 0, 8, 2).status, "a deeper frame still decodes")
        engine.close()
    }

    @Test
    fun rlePayloadInsideAnEntryRefusesUnsupported() {
        val palette = greyPalette(2)
        val header = u32le(40) + i32le(4) + i32le(8) + u16le(1) + u16le(8) + u32le(1) +
            u32le(0) + i32le(0) + i32le(0) + u32le(2) + u32le(0)
        val engine = icoOpen(icoFile(listOf(IcoEntry(4, 4, header + palette + byteArrayOf(0x04, 0x01, 0x00, 0x01)))))
        val buffer = ByteArray(4 * 4 * 4)
        assertEquals(EngineStatus.Unsupported, engine.read(0, buffer, 0, 16, 4).status, "RLE XOR planes are out of scope per entry")
        engine.close()
    }

    @Test
    fun truncatedPayloadSettlesWithTheDecodedCount() {
        // The entry's payload is cut mid-XOR: the frame settles IncompleteInput with
        // the DECODED-row count and the lift writes the decoded rows + zero fill.
        val xor = xor8(4, 2, listOf(intArrayOf(2, 2, 2, 2), intArrayOf(1, 1, 1, 1)))
        val full = icoBmpEntry(4, 2, 8, xor) // header 40 + palette 1024 + xor 8 + mask 8
        val engine = icoOpen(icoFile(listOf(IcoEntry(4, 2, full.copyOfRange(0, full.size - 11)))))
        val buffer = ByteArray(4 * 4 * 2)
        val read = engine.read(0, buffer, 0, 16, 2)
        assertEquals(EngineStatus.IncompleteInput, read.status)
        assertEquals(1, read.rows, "the settled verdict reports the DECODED count")
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 4, 0, 3), "the never-decoded row zero-fills")
        assertEquals(listOf(1, 1, 1, 255), pixel(buffer, 4, 1, 3), "the decoded bottom row lifts to its position")
        engine.close()
    }

    @Test
    fun anEntryBeyondEofFailsOnlyItsOwnFrame() {
        // Per-entry granularity: the last entry's payload is cut short (its declared
        // extent points past EOF) — open still succeeds; the lying entry's frame
        // settles IncompleteInput; the healthy earlier frame is untouched.
        val xor = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(1, 1)))
        val bytes = icoFile(
            listOf(
                IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor)),
                IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor)),
            ),
        )
        val cut = bytes.copyOfRange(0, bytes.size - 10) // the second payload truncated
        val engine = icoOpen(cut)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(EngineStatus.IncompleteInput, engine.read(1, buffer, 0, 8, 2).status)
        engine.close()
    }

    @Test
    fun directoryStructureCorruptionFailsAtOpen() {
        fun open(bytes: ByteArray): EngineOpen.Refused =
            assertIs<EngineOpen.Refused>(IcoEngine.open(ChunkedSource(bytes), Buffer()))
        val xor = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(1, 1)))
        val good = icoFile(listOf(IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor))))
        // Reserved must be 0.
        assertEquals(
            EngineStatus.InvalidInput,
            open(byteArrayOf(0x01, 0x00) + good.copyOfRange(2, good.size)).status,
            "a non-zero reserved field is structural corruption",
        )
        // Type must be 1 or 2.
        assertEquals(
            EngineStatus.InvalidInput,
            open(icoFile(listOf(IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor))), type = 3)).status,
        )
        // Count 0 declares no images.
        assertEquals(EngineStatus.InvalidInput, open(icoFile(emptyList())).status)
        // A directory truncated inside its entries (count 2, entries cut).
        assertEquals(
            EngineStatus.IncompleteInput,
            open(icoFile(listOf(IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor)), IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor)))).copyOfRange(0, 6 + 24)).status,
        )
    }

    // ── protocol ────────────────────────────────────────────────────────────

    @Test
    fun outOfBoundsFramesAndArgsAnswerInvalidArgument() {
        val xor = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(1, 1)))
        val engine = icoOpen(icoFile(listOf(IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor)))))
        assertEquals(EngineStatus.InvalidArgument, engine.read(1, ByteArray(8), 0, 8, 2).status)
        assertEquals(EngineStatus.InvalidArgument, engine.read(-1, ByteArray(8), 0, 8, 2).status)
        assertEquals(EngineStatus.InvalidArgument, engine.read(0, ByteArray(8), 0, 8, 0).status)
        engine.restart(5) // out of range: a guarded no-op
        engine.close()
    }

    @Test
    fun restartReArmsTheFrameFromItsStaging() {
        val xor = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(1, 1)))
        val engine = icoOpen(icoFile(listOf(IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor)))))
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Rows, engine.read(0, buffer, 0, 8, 1).status) // one row
        engine.restart(0)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status, "the re-armed read re-delivers from row 0")
        assertEquals(0, engine.read(0, buffer, 0, 8, 2).rows, "the terminal repeats with rows = 0")
        engine.close()
    }

    // ── sniff ───────────────────────────────────────────────────────────────

    @Test
    fun snifferRoutesTheCompleteIcoMagics() {
        assertEquals(ImageFormat.ICO, EngineSniffer.detect(byteArrayOf(0x00, 0x00, 0x01, 0x00)))
        assertEquals(ImageFormat.ICO, EngineSniffer.detect(byteArrayOf(0x00, 0x00, 0x02, 0x00)), "the cursor magic routes to ICO too")
        assertEquals(ImageFormat.WBMP, EngineSniffer.detect(byteArrayOf(0x00, 0x00, 0x03, 0x02)), "WBMP keeps the non-ICO prefixes")
        assertEquals(ImageFormat.BMP, EngineSniffer.detect("BM".toByteArray(Charsets.US_ASCII)))
        assertEquals(ImageFormat.WBMP, EngineSniffer.detect(byteArrayOf(0x00, 0x00)), "the bare prefix stays WBMP's")
        assertNull(EngineSniffer.detect(ByteArray(0)))
    }
}
