package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
        assertEquals(0, pixel(buffer, 256, 0, 0)[0], "256-edge pixel (0, 0)")
        assertEquals(128, pixel(buffer, 256, 128, 200)[0], "256-edge pixel (200, 128)")
        assertEquals(255, pixel(buffer, 256, 255, 255)[0], "256-edge pixel (255, 255)")
        engine.close()
    }

    @Test
    fun reverseOrderedEntriesDecodeCorrectlyAssigned() {
        // B1: the body stores B BEFORE A (the offsets are truthful) — each frame must
        // decode ITS OWN window, never the contiguous position.
        val payloadA = icoBmpEntry(
            2, 2, 8,
            xor8(2, 2, listOf(intArrayOf(1, 1), intArrayOf(1, 1))),
            palette = greyPalette(2),
        )
        val payloadB = icoBmpEntry(
            2, 2, 8,
            xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(0, 0))),
            palette = greyPalette(2),
        )
        val body = payloadB + payloadA // storage order: B first
        val bytes = icoFile(
            listOf(
                IcoEntry(2, 2, payloadA, offset = (38 + payloadB.size).toLong()),
                IcoEntry(2, 2, payloadB, offset = 38L),
            ),
            body = body,
        )
        val engine = icoOpen(bytes)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(1, buffer, 0, 8, 2).status)
        assertEquals(0, pixel(buffer, 2, 0, 0)[0], "frame 1 = B (stored first)")
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(1, pixel(buffer, 2, 0, 0)[0], "frame 0 = A (stored second) — no silent swap")
        engine.close()
    }

    @Test
    fun aGapBetweenEntriesLeavesEachWindowItsOwn() {
        // B1: a 16-byte FF gap between the payloads — each entry decodes its own
        // window; the gap bytes are never interpreted.
        val xorA = xor8(2, 2, listOf(intArrayOf(1, 1), intArrayOf(1, 1)))
        val xorB = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(0, 0)))
        val payloadA = icoBmpEntry(2, 2, 8, xorA, palette = greyPalette(2))
        val payloadB = icoBmpEntry(2, 2, 8, xorB, palette = greyPalette(2))
        val gap = ByteArray(16) { 0xFF.toByte() }
        val body = payloadA + gap + payloadB
        val bytes = icoFile(
            listOf(
                IcoEntry(2, 2, payloadA, offset = 38L),
                IcoEntry(2, 2, payloadB, offset = (38 + payloadA.size + 16).toLong()),
            ),
            body = body,
        )
        val engine = icoOpen(bytes)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(1, pixel(buffer, 2, 0, 0)[0], "entry 0 decodes its own window (white)")
        assertEquals(EngineStatus.Done, engine.read(1, buffer, 0, 8, 2).status)
        assertEquals(0, pixel(buffer, 2, 0, 0)[0], "entry 1 decodes its own window past the gap (black)")
        engine.close()
    }

    @Test
    fun anOffsetInsideTheDirectoryRefusesThatFrame() {
        // B1: an imageOffset inside the directory is undecodable from a forward
        // stream — the frame settles InvalidInput (documented granularity).
        val xor = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(1, 1)))
        val engine = icoOpen(
            icoFile(listOf(IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor, palette = greyPalette(2)), offset = 8L))),
        )
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.InvalidArgument, engine.read(3, buffer, 0, 8, 2).status)
        assertEquals(EngineStatus.InvalidInput, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(0, engine.read(0, buffer, 0, 8, 2).rows)
        engine.close()
    }

    @Test
    fun overlappingWindowsRefuseTruthfullyAndWriteNothing() {
        // B1 + M5: the second entry's window overlaps the first's → InvalidInput, and
        // kodec.h delivery rules say a refusal writes NOTHING (the sentinel survives).
        val xor = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(1, 1)))
        val payload = icoBmpEntry(2, 2, 8, xor, palette = greyPalette(2))
        val engine = icoOpen(
            icoFile(
                listOf(
                    IcoEntry(2, 2, payload, offset = 38L),
                    IcoEntry(2, 2, payload, offset = 48L), // inside entry 0's window
                ),
            ),
        )
        val first = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, first, 0, 8, 2).status)
        val lifted = ByteArray(2 * 4 * 2) { 0x5A.toByte() }
        val refused = engine.read(1, lifted, 0, 8, 2)
        assertEquals(EngineStatus.InvalidInput, refused.status)
        assertEquals(0, refused.rows)
        assertEquals("the entry window [48, 112) overlaps an already-decoded entry", engine.refusalDetail(1))
        // InvalidInput delivers the whole frame per kodec.h: nothing decoded → zeros.
        assertTrue(lifted.all { it == 0.toByte() }, "the settled lift zero-fills the undecoded frame")
        engine.close()
    }

    @Test
    fun truncatedAndMaskAppliesThePresentRows() {
        // M3: a mask cut mid-way applies the complete rows it holds (the predecessor's
        // decodeIcoMask parity) and settles IncompleteInput with the DECODED count.
        val xor = xor8(4, 2, listOf(intArrayOf(2, 2, 2, 2), intArrayOf(1, 1, 1, 1)))
        val mask = andMask(4, 2, listOf(1 to 2)) // image row 1 pixel 2 → transparent
        val full = icoBmpEntry(4, 2, 8, xor, mask)
        val engine = icoOpen(icoFile(listOf(IcoEntry(4, 2, full.copyOfRange(0, full.size - 4)))))
        val buffer = ByteArray(4 * 4 * 2)
        val read = engine.read(0, buffer, 0, 16, 2)
        assertEquals(EngineStatus.IncompleteInput, read.status)
        assertEquals(2, read.rows, "all XOR rows decoded; only the mask is short")
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 4, 1, 2), "the present mask row applies")
        assertEquals(listOf(1, 1, 1, 255), pixel(buffer, 4, 1, 0), "the present mask row keeps its other pixels")
        assertEquals(listOf(2, 2, 2, 255), pixel(buffer, 4, 0, 0), "the missing mask row leaves the XOR color")
        engine.close()
    }

    @Test
    fun hugeDeclaredDibRefusesLimitWithoutCrashing() {
        // M1: a declared 30000×60000 canvas (Int-overflowing allocation) refuses
        // Limit in Long arithmetic — no NegativeArraySize/AIOOBE.
        val header = u32le(40) + i32le(30000) + i32le(120000) + u16le(1) + u16le(8) + u32le(0) +
            u32le(0) + i32le(0) + i32le(0) + u32le(2) + u32le(0)
        val engine = icoOpen(icoFile(listOf(IcoEntry(30000, 60000, header + greyPalette(2) + ByteArray(8)))))
        val refused = engine.read(0, ByteArray(16), 0, 16, 1)
        assertEquals(EngineStatus.Limit, refused.status)
        assertEquals(0, refused.rows)
        assertTrue(engine.refusalDetail(0)!!.contains("exceeds the frame budget"), "the truthful budget detail")
        engine.close()
    }

    @Test
    fun pngRefusalIsExplicitAndWritesNothing() {
        // M4: the PNG magic at the entry offset is RECOGNIZED (a truthful refusal,
        // not a nonsense DIB-size message); M5: the refusal writes nothing.
        val xor = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(1, 1)))
        val engine = icoOpen(
            icoFile(
                listOf(
                    IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor, palette = greyPalette(2))),
                    IcoEntry(2, 2, icoPngEntry()),
                ),
            ),
        )
        val buffer = ByteArray(2 * 4 * 2) { 0x5A.toByte() }
        assertEquals(EngineStatus.Unsupported, engine.read(1, buffer, 0, 8, 2).status)
        assertTrue(
            engine.refusalDetail(1)!!.contains("PNG decoder"),
            "the explicit PNG-type refusal: ${engine.refusalDetail(1)}",
        )
        assertTrue(buffer.all { it == 0x5A.toByte() }, "a refusal writes nothing (kodec.h)")
        engine.close()
    }

    @Test
    fun mixedSizesAndFormatsDecodeAnyOrder() {
        // M6b: three sizes and three formats (8-bpp palette, 24-bpp truecolour,
        // 32-bpp alpha) in one directory — the FRAME ORDER is the largest area
        // first (the SkCodec-compatible policy, SkIcoCodec.cpp:202-206): frame 0 =
        // the 4×2 wide entry, then the two 2×2 (ties keep the file order), each
        // frame decoding at its own DIB geometry.
        val small = IcoEntry(
            2, 2,
            icoBmpEntry(2, 2, 8, xor8(2, 2, listOf(intArrayOf(1, 1), intArrayOf(1, 1))), palette = greyPalette(2)),
        )
        val wide = IcoEntry(
            4, 2,
            icoBmpEntry(4, 2, 24, xor24(4, 2, listOf(intArrayOf(0x0A0B0C, 0x0A0B0C, 0x0A0B0C, 0x0A0B0C), intArrayOf(0x0D0E0F, 0x0D0E0F, 0x0D0E0F, 0x0D0E0F)))),
        )
        val alpha = IcoEntry(
            2, 2,
            icoBmpEntry(2, 2, 32, xor32(2, 2, listOf(intArrayOf((0x80 shl 24) or 0x0A0B0C, (0xFF shl 24) or 0x010203), intArrayOf((0x40 shl 24) or 0x030201, (0xFF shl 24) or 0x040506)))),
        )
        val engine = icoOpen(icoFile(listOf(small, wide, alpha)))
        assertEquals(3, engine.frameCount)
        assertEquals(4, engine.width, "the SPI facts = the LARGEST entry (the SkCodec policy)")
        assertEquals(2, engine.height)
        val wideBuffer = ByteArray(4 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, wideBuffer, 0, 16, 2).status)
        assertEquals(listOf(10, 11, 12, 255), pixel(wideBuffer, 4, 0, 0), "24-bpp truecolour (R, G, B, opaque)")
        assertEquals(listOf(13, 14, 15, 255), pixel(wideBuffer, 4, 1, 3), "24-bpp image row 1")
        val alphaBuffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(2, alphaBuffer, 0, 8, 2).status)
        assertEquals(listOf(12, 11, 10, 128), pixel(alphaBuffer, 2, 0, 0), "32-bpp alpha stands")
        val smallBuffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(1, smallBuffer, 0, 8, 2).status)
        assertEquals(1, pixel(smallBuffer, 2, 0, 0)[0], "8-bpp palette frame")
        engine.close()
    }

    @Test
    fun frameOrderIsLargestEntryFirst() {
        // The frame order = the LARGEST area first — the
        // SkCodec-compatible policy (SkIcoCodec.cpp:202-206 « the largest candidate
        // image by default »), ties keeping the file order. The canonical icon
        // layout 16/32/48/64/128 must serve 128×128 as frame 0 — the original
        // file-order policy served the first (16×16) entry.
        val e16 = IcoEntry(16, 16, icoBmpEntry(16, 16, 32, xor32(16, 16, List(16) { IntArray(16) { 0xFF000000.toInt() } })))
        val e128 = IcoEntry(128, 128, icoBmpEntry(128, 128, 32, xor32(128, 128, List(128) { IntArray(128) { 0xFF00FF00.toInt() } })))
        val e48 = IcoEntry(48, 48, icoBmpEntry(48, 48, 32, xor32(48, 48, List(48) { IntArray(48) { 0xFF0000FF.toInt() } })))
        val engine = icoOpen(icoFile(listOf(e16, e128, e48)))
        assertEquals(3, engine.frameCount)
        assertEquals(128, engine.width, "frame 0 = the largest entry (128×128)")
        assertEquals(128, engine.height)
        // the file order inside the ties: not exercised here (all areas distinct),
        // the frame list by area desc = [128, 48, 16]
        val buffer = ByteArray(48 * 48 * 4)
        assertEquals(EngineStatus.Done, engine.read(1, buffer, 0, 48 * 4, 48).status)
        assertEquals(listOf(255, 0, 0, 255), pixel(buffer, 48, 0, 0),
            "frame 1 = the 48×48 entry (the 0xFF0000FF corner pixel: A=FF, B=00, G=00, R=FF — red)")
        val b16 = ByteArray(16 * 16 * 4)
        assertEquals(EngineStatus.Done, engine.read(2, b16, 0, 16 * 4, 16).status)
        engine.close()
    }

    /** One 24-bpp XOR plane, bottom-up: [imageRows] lists the IMAGE rows as 0xRRGGBB. */
    private fun xor24(width: Int, height: Int, imageRows: List<IntArray>): ByteArray {
        val stride = (width * 3 + 3) / 4 * 4
        val out = ByteArray(stride * height)
        for (fileRow in 0 until height) {
            val imageRow = height - 1 - fileRow
            for (x in 0 until width) {
                val rgb = imageRows[imageRow][x]
                val o = fileRow * stride + x * 3
                out[o] = (rgb and 0xFF).toByte() // B
                out[o + 1] = ((rgb shr 8) and 0xFF).toByte() // G
                out[o + 2] = ((rgb shr 16) and 0xFF).toByte() // R
            }
        }
        return out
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
        // The scoping decision, now the NULL-DEFAULT hook's verdict: without an
        // injected [EmbeddedPngDecoder] (the pure-Kotlin default) the PNG-typed
        // payload (the magic at the entry offset) refuses Unsupported, per entry;
        // the BMP entries before and after still decode.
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

    // ── embedded PNG entries (the K2 route, fake-injected) ──────────────────

    /** Opens with an injected decoder fake. */
    private fun icoOpenWith(bytes: ByteArray, decoder: EmbeddedPngDecoder): IcoEngine =
        when (val opened = IcoEngine.open(ChunkedSource(bytes), Buffer(), decoder)) {
            is EngineOpen.Ready -> opened.engine as IcoEngine
            is EngineOpen.Refused -> throw IllegalStateException("unexpected refusal: ${opened.status} ${opened.detail}")
        }

    /** A fake PNG frame: row 0 renders (y*10, x*3, 7, 255). */
    private fun fakePngFrame(width: Int, height: Int, settledRows: Int = height): FakePngEngine =
        FakePngEngine(
            width,
            height,
            rowFill = { y ->
                ByteArray(width * 4) { i -> when {
                    i % 4 == 0 -> (y * 10).toByte()
                    i % 4 == 1 -> ((i / 4) * 3).toByte()
                    i % 4 == 2 -> 7
                    else -> 255.toByte()
                } }
            },
            settledRows = settledRows,
        )

    @Test
    fun pngPayloadEntryDecodes() {
        // The hook's Ready engine takes the DIB product's place: the PNG-typed
        // entry decodes through the fake, the truthfully mapped surface.
        val png = icoPngEntryBytes(2, 2)
        val decoder = fakePngDecoder(fakePngFrame(2, 2))
        val engine = icoOpenWith(icoFile(listOf(IcoEntry(2, 2, png))), decoder)
        assertEquals(1, engine.frameCount)
        assertEquals(ImageSize(2, 2), engine.frameSize(0), "the IHDR truth is the produced geometry")
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(listOf(0, 0, 7, 255), pixel(buffer, 2, 0, 0), "the fake's row 0")
        assertEquals(listOf(10, 3, 7, 255), pixel(buffer, 2, 1, 1), "the fake's row 1")
        engine.close()
    }

    @Test
    fun pngPayloadRefusedWritesNothingWithoutTheHook() {
        // The null default keeps the refusal truthful AND inert: a PNG entry whose
        // magic carries the full 8-byte signature refuses exactly like the 4-byte
        // probe (the decode checks the whole signature now).
        val engine = icoOpen(icoFile(listOf(IcoEntry(2, 2, icoPngEntryBytes(2, 2)))))
        val buffer = ByteArray(2 * 4 * 2) { 0x5A.toByte() }
        assertEquals(EngineStatus.Unsupported, engine.read(0, buffer, 0, 8, 2).status)
        assertTrue(buffer.all { it == 0x5A.toByte() }, "a refusal writes nothing (kodec.h)")
        assertTrue(engine.refusalDetail(0)!!.contains("PNG decoder"), "the explicit PNG-type refusal")
        engine.close()
    }

    @Test
    fun pngPayloadTruncatedTruthful() {
        // The fake settles IncompleteInput after 1 of 2 rows: the entry settles
        // IncompleteInput with the DECODED-row count, the decoded row at its
        // position, the never-decoded row zero-filled.
        val png = icoPngEntryBytes(2, 2)
        val decoder = fakePngDecoder(fakePngFrame(2, 2, settledRows = 1))
        val engine = icoOpenWith(icoFile(listOf(IcoEntry(2, 2, png))), decoder)
        val buffer = ByteArray(2 * 4 * 2) { 0x5A.toByte() }
        val read = engine.read(0, buffer, 0, 8, 2)
        assertEquals(EngineStatus.IncompleteInput, read.status)
        assertEquals(1, read.rows, "the decoded-row truth crosses the hook")
        assertEquals(listOf(0, 0, 7, 255), pixel(buffer, 2, 0, 0), "the decoded row lifts")
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 2, 1, 1), "the never-decoded row zero-fills")
        engine.close()
    }

    @Test
    fun pngPayloadHookRefusalCrossesVerbatim() {
        // A hook REFUSAL (the real adapter's mapped verdicts: truncated
        // internals, invalid bytes, limits) settles the entry with the mapped
        // verdict, the other frames untouched.
        val png = icoPngEntryBytes(2, 2)
        val refusing = EmbeddedPngDecoder { _, _ ->
            EngineOpen.Refused(EngineStatus.InvalidInput, "the embedded PNG payload is corrupt")
        }
        val engine = icoOpenWith(
            icoFile(listOf(IcoEntry(2, 2, png), IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor8(2, 2, listOf(intArrayOf(1), intArrayOf(1))))))),
            refusing,
        )
        val buffer = ByteArray(2 * 4 * 2) { 0x5A.toByte() }
        assertEquals(EngineStatus.InvalidInput, engine.read(0, buffer, 0, 8, 2).status, "the mapped refusal")
        assertTrue(engine.refusalDetail(0)!!.contains("corrupt"), "the hook's detail crosses")
        assertEquals(EngineStatus.Done, engine.read(1, buffer, 0, 8, 2).status, "the sibling frame decodes")
        engine.close()
    }

    @Test
    fun pngPayloadLargestFirstOrderPreserved() {
        // The frame order stays the largest area first (the SkCodec policy) with a
        // PNG entry in the mix: the PNG 128 entry serves frame 0 (SkCodec's own
        // pick), the BMP entries follow in the area order; the FILE layout is
        // untouched (the entries decode by index exactly as stored).
        val e16 = IcoEntry(16, 16, icoBmpEntry(16, 16, 32, xor32(16, 16, List(16) { IntArray(16) { 0xFF000000.toInt() } })))
        val png128 = IcoEntry(128, 128, icoPngEntryBytes(128, 128))
        val e48 = IcoEntry(48, 48, icoBmpEntry(48, 48, 32, xor32(48, 48, List(48) { IntArray(48) { 0xFF0000FF.toInt() } })))
        val decoder = fakePngDecoder(fakePngFrame(128, 128))
        val engine = icoOpenWith(icoFile(listOf(e16, png128, e48)), decoder)
        assertEquals(3, engine.frameCount)
        assertEquals(128, engine.width, "frame 0 = the largest entry (the 128×128 PNG)")
        assertEquals(ImageSize(128, 128), engine.frameSize(0), "the PNG frame at the IHDR truth")
        assertEquals(ImageSize(48, 48), engine.frameSize(1), "frame 1 = the 48×48 BMP (area order)")
        assertEquals(ImageSize(16, 16), engine.frameSize(2), "frame 2 = the 16×16 BMP")
        val pngBuffer = ByteArray(128 * 4 * 128)
        assertEquals(EngineStatus.Done, engine.read(0, pngBuffer, 0, 128 * 4, 128).status)
        assertEquals(listOf(0, 0, 7, 255), pixel(pngBuffer, 128, 0, 0), "the PNG frame's fake pixels")
        val bmpBuffer = ByteArray(48 * 48 * 4)
        assertEquals(EngineStatus.Done, engine.read(1, bmpBuffer, 0, 48 * 4, 48).status)
        assertEquals(listOf(255, 0, 0, 255), pixel(bmpBuffer, 48, 0, 0), "the BMP frame's real pixels (red)")
        engine.close()
    }

    @Test
    fun overlappingPngWindowRefused() {
        // The overlapping-window refusal stands for PNG-typed entries: a second
        // entry whose window PARTIALLY overlaps the decoded PNG window (a start
        // inside it, a different end) refuses InvalidInput, the decoded PNG frame
        // untouched.
        val png = icoPngEntryBytes(2, 2)
        val bmp = icoBmpEntry(2, 2, 8, xor8(2, 2, listOf(intArrayOf(1), intArrayOf(1))))
        val engine = icoOpenWith(
            icoFile(
                listOf(
                    IcoEntry(2, 2, png),
                    // The payload starts inside the PNG's window and ends after it:
                    // a partial overlap (byte-identical duplicates stay allowed).
                    IcoEntry(2, 2, bmp, offset = 54L + 8L, declaredSize = png.size.toLong()),
                    IcoEntry(2, 2, bmp),
                ),
            ),
            fakePngDecoder(fakePngFrame(2, 2)),
        )
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status, "the PNG frame decodes")
        val refused = engine.read(1, buffer, 0, 8, 2)
        assertEquals(EngineStatus.InvalidInput, refused.status, "the overlap refusal stands")
        assertTrue(engine.refusalDetail(1)!!.contains("overlaps"), "the truthful overlap detail")
        engine.close()
    }

    @Test
    fun pngFrameSizeLiesByTheIhdrTruthNotTheDirectory() {
        // The lying-directory rule, PNG flavor: the directory declares 32×32, the
        // embedded IHDR declares 64×64 — frameSize answers the IHDR truth (the
        // embedded header wins; the directory declaration is informational), and
        // `frameSize` needs no decoder at all (plain header bytes).
        val png = icoPngEntryBytes(64, 64)
        val engine = icoOpenWith(icoFile(listOf(IcoEntry(32, 32, png))), fakePngDecoder(fakePngFrame(64, 64)))
        assertEquals(ImageSize(64, 64), engine.frameSize(0), "the IHDR truth")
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
    fun aTruncatedFileDecodesTheCachedPrefix() {
        // RR1: the directory is intact and bytesInRes still cites the FULL window,
        // but the FILE is cut — the cached prefix decodes (the truthful decoded
        // count), never a silent zero frame.
        val xor = xor8(4, 2, listOf(intArrayOf(2, 2, 2, 2), intArrayOf(1, 1, 1, 1)))
        val full = icoFile(listOf(IcoEntry(4, 2, icoBmpEntry(4, 2, 8, xor)))) // 1080 bytes
        val engine = icoOpen(full.copyOfRange(0, full.size - 11)) // 1 XOR row + nothing else
        val buffer = ByteArray(4 * 4 * 2)
        val read = engine.read(0, buffer, 0, 16, 2)
        assertEquals(EngineStatus.IncompleteInput, read.status)
        assertEquals(1, read.rows, "the cached prefix decodes: one XOR row")
        assertEquals(listOf(1, 1, 1, 255), pixel(buffer, 4, 1, 3), "the decoded bottom row lifts to its position")
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 4, 0, 3), "the never-decoded row zero-fills")
        engine.close()
    }

    @Test
    fun aTruncatedSecondEntryStillDecodesItsPrefix() {
        // RR1, the two-entry A/B shape: the file cuts 10 bytes into entry 1's payload
        // (bytesInRes intact) — frame 1 settles with ITS decoded count, frame 0 done.
        val xor = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(1, 1)))
        val payload = icoBmpEntry(2, 2, 8, xor, palette = greyPalette(2))
        val bytes = icoFile(listOf(IcoEntry(2, 2, payload), IcoEntry(2, 2, payload)))
        val engine = icoOpen(bytes.copyOfRange(0, bytes.size - 10))
        val first = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, first, 0, 8, 2).status)
        val buffer = ByteArray(2 * 4 * 2)
        val read = engine.read(1, buffer, 0, 8, 2)
        assertEquals(EngineStatus.IncompleteInput, read.status)
        assertEquals(1, read.rows, "entry 1's cached prefix decodes (one XOR row)")
        assertEquals(listOf(1, 1, 1, 255), pixel(buffer, 2, 1, 1), "entry 1's decoded bottom row lifts")
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 2, 0, 1), "entry 1's never-decoded row zero-fills")
        engine.close()
    }

    @Test
    fun aGiantDeclaredWindowStaysWithinTheRealBytes() {
        // RR2: the cache grows AS BYTES ARRIVE — a tiny file citing a 1 GiB window
        // (or a huge offset) never pre-allocates; the frames refuse truthfully.
        val xor = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(1, 1)))
        val payload = icoBmpEntry(2, 2, 8, xor, palette = greyPalette(2))
        // The offset cites 50 MB past EOF: the window starts outside the file.
        val far = icoFile(listOf(IcoEntry(2, 2, payload, offset = 50_000_000L)))
        val farEngine = icoOpen(far)
        assertEquals(EngineStatus.IncompleteInput, farEngine.read(0, ByteArray(16), 0, 8, 2).status)
        assertEquals("the stream ends before the entry window", farEngine.refusalDetail(0))
        farEngine.close()
        // bytesInRes cites a 1 GiB window from a valid offset: the engine consumes
        // only the bytes that exist (the cache grows on reads, never to the declared
        // end — RR2) and the complete payload decodes Done.
        val giant = icoFile(
            listOf(IcoEntry(2, 2, payload, declaredSize = 1L shl 30)),
        )
        val giantEngine = icoOpen(giant)
        val giantBuffer = ByteArray(16)
        val read = giantEngine.read(0, giantBuffer, 0, 8, 2)
        assertEquals(EngineStatus.Done, read.status, "only the real bytes are consumed (no 1 GiB pre-allocation)")
        assertEquals(2, read.rows)
        assertEquals(listOf(1, 1, 1, 255), pixel(giantBuffer, 2, 1, 0), "the frame decodes from the real bytes")
        giantEngine.close()
    }

    @Test
    fun duplicateWindowsDecodeBothFrames() {
        // The ruling: byte-identical duplicate windows decode BOTH (predecessor
        // parity — the cache makes the re-decode cheap); only partial overlaps refuse.
        val xor = xor8(2, 2, listOf(intArrayOf(0, 0), intArrayOf(1, 1)))
        val payload = icoBmpEntry(2, 2, 8, xor, palette = greyPalette(2))
        val engine = icoOpen(
            icoFile(
                listOf(
                    IcoEntry(2, 2, payload, offset = 38L),
                    IcoEntry(2, 2, payload, offset = 38L),
                ),
            ),
        )
        val first = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, first, 0, 8, 2).status)
        val second = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(1, second, 0, 8, 2).status, "the duplicate decodes too")
        assertTrue(first.contentEquals(second), "both frames deliver the same bytes")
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
