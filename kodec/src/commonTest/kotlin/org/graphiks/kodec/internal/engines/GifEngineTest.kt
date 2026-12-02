package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The GIF engine over hand-built fixtures: LZW round-trips with the width schedule
 * (growth to 12 bits, saturation, KwKwK), interlace vs sequential, transparency and
 * the three disposals composed over the single canvas, any-order/replayed reads,
 * NETSCAPE variations, truncation and corruption — plus the sniff routing.
 */
class GifEngineTest {

    private fun gifOpen(bytes: ByteArray): GifEngine =
        when (val opened = GifEngine.open(ChunkedSource(bytes), Buffer())) {
            is EngineOpen.Ready -> opened.engine as GifEngine
            is EngineOpen.Refused -> throw IllegalStateException("unexpected refusal: ${opened.status} ${opened.detail}")
        }

    /** The R, G, B, A channels of one canvas pixel. */
    private fun pixel(buffer: ByteArray, width: Int, row: Int, x: Int): List<Int> {
        val o = row * width * 4 + x * 4
        return listOf(buffer[o], buffer[o + 1], buffer[o + 2], buffer[o + 3]).map { it.toInt() and 0xFF }
    }

    /** The greyscale canvas index of one pixel (fixtures use R = G = B = index). */
    private fun indexAt(buffer: ByteArray, width: Int, row: Int, x: Int): Int = pixel(buffer, width, row, x)[0]

    private fun assertCanvas(buffer: ByteArray, width: Int, expected: List<IntArray>, where: String) {
        for (row in expected.indices) {
            for (x in expected[row].indices) {
                assertEquals(expected[row][x], indexAt(buffer, width, row, x), "$where row $row pixel $x (index)")
                assertEquals(255, pixel(buffer, width, row, x)[3], "$where row $row pixel $x (alpha)")
            }
        }
    }

    // ── LZW round-trips ─────────────────────────────────────────────────────

    @Test
    fun staticGifDecodesByteExact() {
        // 4×2, 4-entry palette: every pixel a distinct index per row pair.
        val pixels = byteArrayOf(0, 1, 2, 3, 3, 2, 1, 0)
        val palette = byteArrayOf(0, 0, 0, 10, 0, 0, 20, 0, 0, 30, 0, 0)
        val bytes = gifFile(
            4, 2, palette,
            listOf(GifFrameFixture(0, 0, 4, 2, pixels, minCodeSize = 2)),
            version = "GIF87a",
        )
        val engine = gifOpen(bytes)
        assertEquals(1, engine.frameCount)
        assertEquals(ImageFormat.GIF, engine.format)
        assertEquals(AlphaMode.OPAQUE, engine.alphaMode, "no declared transparency → OPAQUE (B3)")
        val buffer = ByteArray(4 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 16, 2).status)
        assertCanvas(
            buffer, 4,
            listOf(intArrayOf(0, 10, 20, 30), intArrayOf(30, 20, 10, 0)),
            "static GIF87a",
        )
        engine.close()
    }

    @Test
    fun lzwKwKwKCaseDecodesTheDefinedString() {
        // Hand-written codes: clear, root 1, root 1, then code 6 == nextCode (the
        // KwKwK case) — the emitted string is prev + first(prev), 4 pixels total.
        val clear = 4
        val writer = LzwBitWriter()
        var width = 3
        fun emit(code: Int) = writer.write(code, width)
        emit(clear)
        emit(1) // root: prev = -1 → no table add
        emit(1) // root: adds table[6] = "11"; next = 7
        emit(clear + 2) // KwKwK: code == nextCode → emits "11" + first(prev)
        emit(clear + 1) // EOI
        val bytes = handSplicedGif(
            2, 2,
            byteArrayOf(0, 0, 0, 10, 0, 0, 10, 0, 0, 10, 0, 0, 10, 0, 0),
            writer.toByteArray(),
            minCodeSize = 2,
        )
        val engine = gifOpen(bytes)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        for (row in 0 until 2) for (x in 0 until 2) {
            assertEquals(listOf(10, 0, 0, 255), pixel(buffer, 2, row, x), "KwKwK pixel ($x, $row)")
        }
        engine.close()
    }

    /** A minimal GIF89a whose LZW data is the hand-written stream, verbatim. */
    private fun handSplicedGif(width: Int, height: Int, palette: ByteArray, lzwData: ByteArray, minCodeSize: Int): ByteArray {
        val out = ArrayList<Byte>()
        fun b(v: Int) = out.add(v.toByte())
        fun u16(v: Int) { b(v and 0xFF); b((v shr 8) and 0xFF) }
        "GIF89a".forEach { b(it.code) }
        u16(width); u16(height)
        b(0x80 or 7) // a 256-entry global color table slot (the fixture palette is padded below)
        b(0); b(0)
        repeat(256 * 3) { i -> b((palette.getOrElse(i) { 0 }).toInt() and 0xFF) }
        b(0x2C)
        u16(0); u16(0); u16(width); u16(height)
        b(0) // no local table, no interlace
        b(minCodeSize)
        var at = 0
        while (at < lzwData.size) {
            val chunk = minOf(255, lzwData.size - at)
            b(chunk)
            for (i in 0 until chunk) b(lzwData[at + i].toInt() and 0xFF)
            at += chunk
        }
        b(0)
        b(0x3B)
        return out.toByteArray()
    }

    @Test
    fun lzwWidthGrowsToTwelveBitsAndSaturates() {
        // 64×32 = 2048 8-bpp pixels of pseudo-random indices: the table grows past
        // 1024 (11 bits) and 2048 (12 bits) and saturates at 4096 (a clear resets).
        val pixels = ByteArray(64 * 32) { i -> lcgPixel(i) }
        val palette = ByteArray(256 * 3) { i -> (i % 256).toByte() }
        val bytes = gifFile(
            64, 32, palette,
            listOf(GifFrameFixture(0, 0, 64, 32, pixels, minCodeSize = 8)),
        )
        val engine = gifOpen(bytes)
        val buffer = ByteArray(64 * 4 * 32)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 256, 32).status, "the 12-bit LZW round-trip")
        for (row in 0 until 32 step 5) {
            for (x in 0 until 64 step 7) {
                val index = lcgPixel(row * 64 + x).toInt() and 0xFF
                assertEquals((3 * index) % 256, indexAt(buffer, 64, row, x), "pixel ($x, $row): palette R = (3*index) % 256")
            }
        }
        engine.close()
    }

    private fun lcgPixel(i: Int): Byte = ((i * 1103515245 + 12345) shr 16 and 0xFF).toByte()

    // ── interlace ───────────────────────────────────────────────────────────

    @Test
    fun interlaceMatchesSequentialByteExact() {
        // The same 8-row image stored sequential vs interlaced (passes 8/8/4/2/1):
        // identical canvases.
        val rows = List(8) { r -> IntArray(8) { (r * 8 + it) % 64 } }
        val pixelsSequential = ByteArray(8 * 8) { i -> rows[i / 8][i % 8].toByte() }
        val palette = ByteArray(64 * 3) { i -> (i / 3).toByte() } // grey: entry i renders (i, i, i)
        val sequential = gifFile(8, 8, palette, listOf(GifFrameFixture(0, 0, 8, 8, pixelsSequential, minCodeSize = 6)))
        // Interlaced: the STREAM rows follow the pass order (0, 4, 2, 1 starts).
        val streamOrder = buildList {
            for (r in 0 until 8 step 8) add(r)
            for (r in 4 until 8 step 8) add(r)
            for (r in 2 until 8 step 4) add(r)
            for (r in 1 until 8 step 2) add(r)
        }
        val pixelsInterlaced = ByteArray(8 * 8)
        streamOrder.forEachIndexed { streamRow, canvasRow ->
            for (x in 0 until 8) pixelsInterlaced[streamRow * 8 + x] = rows[canvasRow][x].toByte()
        }
        val interlaced = gifFile(8, 8, palette, listOf(GifFrameFixture(0, 0, 8, 8, pixelsInterlaced, minCodeSize = 6, interlaced = true)))
        val a = ByteArray(8 * 4 * 8)
        val b = ByteArray(8 * 4 * 8)
        assertEquals(EngineStatus.Done, gifOpen(sequential).read(0, a, 0, 32, 8).status)
        assertEquals(EngineStatus.Done, gifOpen(interlaced).read(0, b, 0, 32, 8).status)
        assertTrue(a.contentEquals(b), "interlace de-orders to the same canvas")
        assertCanvas(a, 8, rows, "interlaced canvas")
    }

    // ── composition: transparency + the three disposals ─────────────────────

    @Test
    fun transparencyAndDisposalsComposeOverTheSingleCanvas() {
        // 4×2 canvas. Frame 0 paints the full canvas (TO_BACKGROUND with
        // transparency declared → the bounds restore to TRANSPARENT). Frame 1
        // paints a 2×1 rect at (1,0), its second pixel transparent (keeps the
        // canvas), disposal RESTORE_PREVIOUS. Frame 2 paints 2×1 at (0,0) — over
        // the RESTORED (cleared) canvas.
        val palette = byteArrayOf(
            0, 0, 0, // 0 = black (declared transparent in frames 0/1 → keep-canvas)
            10, 20, 30, // 1 = blue-ish
            40, 50, 60, // 2 = teal
            70, 80, 90, // 3 = red-ish
        )
        val frame0 = GifFrameFixture(0, 0, 4, 2, byteArrayOf(1, 1, 2, 2, 1, 1, 2, 2), disposal = 2, transparentIndex = 0)
        val frame1 = GifFrameFixture(1, 0, 2, 1, byteArrayOf(3, 0), disposal = 3, transparentIndex = 0)
        val frame2 = GifFrameFixture(0, 0, 2, 1, byteArrayOf(1, 2), disposal = 0)
        val engine = gifOpen(gifFile(4, 2, palette, listOf(frame0, frame1, frame2)))
        assertEquals(AlphaMode.UNPREMULTIPLIED, engine.alphaMode, "a declared transparent index → UNPREMULTIPLIED (B3)")
        val buffer = ByteArray(4 * 4 * 2)

        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 16, 2).status)
        assertEquals(listOf(10, 20, 30, 255), pixel(buffer, 4, 0, 0), "frame 0 paints index 1")
        assertEquals(listOf(40, 50, 60, 255), pixel(buffer, 4, 0, 3), "frame 0 paints index 2")

        assertEquals(EngineStatus.Done, engine.read(1, buffer, 0, 16, 2).status)
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 4, 0, 0), "TO_BACKGROUND cleared to transparent")
        assertEquals(listOf(70, 80, 90, 255), pixel(buffer, 4, 0, 1), "frame 1 paints index 3")
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 4, 0, 2), "frame 1's transparent index keeps the canvas")
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 4, 1, 0), "the cleared row 1 stays")

        assertEquals(EngineStatus.Done, engine.read(2, buffer, 0, 16, 2).status)
        assertEquals(listOf(10, 20, 30, 255), pixel(buffer, 4, 0, 0), "RESTORE_PREVIOUS rewound to pre-frame-1")
        assertEquals(listOf(40, 50, 60, 255), pixel(buffer, 4, 0, 1), "frame 2 paints index 2")
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 4, 0, 2), "the restored (cleared) pixel 2")
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 4, 1, 0), "the restored row 1")
        engine.close()
    }

    @Test
    fun toBackgroundRestoresTransparentEvenWithoutDeclaredTransparency() {
        // m1: TO_BACKGROUND fills the rect TRANSPARENT unconditionally (wuffs/Skia/
        // Blink/Firefox never honor the background color index) — a frame 0 with
        // disposal 2 and NO transparency flag still clears its bounds.
        val palette = byteArrayOf(
            0, 0, 0, // 0 = black
            10, 20, 30, // 1 = blue-ish
            (200).toByte(), 100, 50, // 2 = the BACKGROUND color (declared, but not honored)
            40, 50, 60, // 3 = teal
        )
        val frame0 = GifFrameFixture(0, 0, 4, 2, byteArrayOf(1, 1, 1, 1, 2, 2, 2, 2), disposal = 2, transparentIndex = -1)
        val frame1 = GifFrameFixture(0, 0, 1, 1, byteArrayOf(1), disposal = 0)
        val bytes = gifFile(4, 2, palette, listOf(frame0, frame1), backgroundColorIndex = 2)
        val engine = gifOpen(bytes)
        val buffer = ByteArray(4 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(1, buffer, 0, 16, 2).status)
        assertEquals(listOf(10, 20, 30, 255), pixel(buffer, 4, 0, 0), "frame 1 paints over the cleared bounds")
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 4, 0, 3), "TO_BACKGROUND cleared to TRANSPARENT (not the bg color)")
        assertEquals(listOf(0, 0, 0, 0), pixel(buffer, 4, 1, 3), "the cleared row 1")
        engine.close()
    }

    // ── frames: any order, replay, repetition ───────────────────────────────

    @Test
    fun anyOrderBackwardAndRepeatedReadsAreIdentical() {
        val palette = ByteArray(16 * 3) { i -> ((i / 3) % 16).toByte() }
        fun frame(value: Int) = GifFrameFixture(
            0, 0, 4, 4, ByteArray(16) { ((it + value) % 16).toByte() }, minCodeSize = 4,
        )
        val engine = gifOpen(gifFile(4, 4, palette, listOf(frame(1), frame(5), frame(9))))
        val reference = Array(3) { ByteArray(4 * 4 * 4) }
        for (frame in 0 until 3) {
            engine.restart(frame)
            assertEquals(EngineStatus.Done, engine.read(frame, reference[frame], 0, 16, 4).status)
        }
        for (attempt in 0 until 2) {
            for (frame in listOf(2, 0, 1, 2, 0)) {
                engine.restart(frame) // clear the terminal latch: the re-read re-delivers
                val buffer = ByteArray(4 * 4 * 4)
                assertEquals(EngineStatus.Done, engine.read(frame, buffer, 0, 16, 4).status)
                assertTrue(buffer.contentEquals(reference[frame]), "frame $frame read ${attempt + 1}: identical bytes")
            }
        }
        engine.close()
    }

    @Test
    fun netscapeVariationsMapToRepetitionCount() {
        // Pinned against the capture: NETSCAPE loop 0 → −1 (test640x479/flightAnim);
        // no NETSCAPE block → 0 (randPixelsAnim2/alphabetAnim/required). loop N ≥ 1
        // maps to N (additional plays) — the flagged ambiguity (see the report).
        val palette = ByteArray(2 * 3) { 0 }
        val frames = listOf(GifFrameFixture(0, 0, 2, 2, ByteArray(4)))
        assertEquals(0, gifOpen(gifFile(2, 2, palette, frames)).repetitionCount, "no NETSCAPE block: play once")
        assertEquals(-1, gifOpen(gifFile(2, 2, palette, frames, netscapeLoop = 0)).repetitionCount, "loop 0: endless")
        assertEquals(1, gifOpen(gifFile(2, 2, palette, frames, netscapeLoop = 1)).repetitionCount, "loop 1: one extra play")
        assertEquals(5, gifOpen(gifFile(2, 2, palette, frames, netscapeLoop = 5)).repetitionCount, "loop 5: five additional plays (Skia parity, flagged)")
    }

    @Test
    fun truncatedFrameReReadAfterRestartStaysIncomplete() {
        // B5: a restart of a truncated frame re-delivers the same partial pixels
        // with the same truthful verdict — never a latched Done.
        val palette = ByteArray(256 * 3) { i -> (i / 3).toByte() }
        val f1 = GifFrameFixture(0, 0, 8, 8, ByteArray(64) { (it % 4).toByte() }, minCodeSize = 2)
        val f2Pixels = ByteArray(16 * 16) { i -> lcgPixel(i) }
        val full = gifFile(16, 16, palette, listOf(f1, GifFrameFixture(0, 0, 16, 16, f2Pixels, minCodeSize = 8)))
        val cut = full.size - 120
        val engine = gifOpen(full.copyOfRange(0, cut))
        val canvas = ByteArray(16 * 4 * 16)
        assertEquals(EngineStatus.Done, engine.read(0, canvas, 0, 64, 16).status, "frame 0: complete")
        val first = engine.read(1, canvas, 0, 64, 16)
        assertEquals(EngineStatus.IncompleteInput, first.status, "frame 1: the data ended early")
        val afterRestart = ByteArray(16 * 4 * 16)
        engine.restart(1)
        val second = engine.read(1, afterRestart, 0, 64, 16)
        assertEquals(EngineStatus.IncompleteInput, second.status, "the re-read settles the same truthful verdict")
        assertTrue(canvas.contentEquals(afterRestart), "the re-read re-delivers the same partial bytes")
        engine.close()
    }

    // ── truncation + corruption ─────────────────────────────────────────────

    @Test
    fun truncatedGifRendersCompleteFramesAndThePartialTail() {
        // A complete first frame + a 16×16 pseudo-random second frame whose LZW data
        // is cut mid-pixels (the directory and bytesInRes still cite the full size —
        // the real-world shape): frame 0 renders byte-complete; frame 1 settles
        // IncompleteInput, the decoded prefix pixels render, the rest zero-fills.
        val palette = ByteArray(256 * 3) { i -> (i / 3).toByte() }
        val f1 = GifFrameFixture(0, 0, 8, 8, ByteArray(64) { (it % 4).toByte() }, minCodeSize = 2)
        val f2Pixels = ByteArray(16 * 16) { i -> lcgPixel(i) }
        val full = gifFile(16, 16, palette, listOf(f1, GifFrameFixture(0, 0, 16, 16, f2Pixels, minCodeSize = 8)))
        val cut = full.size - 120 // mid-LZW-data of frame 1 (the codes span ~330 bytes)
        val engine = gifOpen(full.copyOfRange(0, cut))
        assertEquals(2, engine.frameCount)
        val canvas = ByteArray(16 * 4 * 16)
        assertEquals(EngineStatus.Done, engine.read(0, canvas, 0, 64, 16).status, "frame 0: complete")
        val read = engine.read(1, canvas, 0, 64, 16) // reuse: frame 1 renders its prefix
        assertEquals(EngineStatus.IncompleteInput, read.status, "frame 1: the data ended early")
        val index00 = lcgPixel(0).toInt() and 0xFF
        assertEquals((3 * index00) % 256, (canvas[0].toInt() and 0xFF), "the decoded prefix renders (pixel 0)")
        engine.close()
    }

    @Test
    fun corruptLzwRefusesInvalidInputAndTerminates() {
        // A hand-written undefined code (9 while nextCode is 8): corruption settles
        // InvalidInput; further reads latch (the stream terminates, no hang).
        val writer = LzwBitWriter()
        var width = 3
        var decoderNext = 6 // after a clear (min code 2: roots 0-3, next 6)
        fun emit(code: Int) {
            writer.write(code, width)
            decoderNext++
            if (decoderNext == (1 shl width)) width++
        }
        emit(4) // clear (min code 2)
        emit(1)
        emit(1)
        emit(9) // undefined: decoderNext is 8, defined codes are 0..7 → corruption
        emit(1) // (never reached — proves termination by the assertion below)
        val bytes = handSplicedGif(
            2, 2,
            byteArrayOf(0, 0, 0, 10, 0, 0, 10, 0, 0, 10, 0, 0, 10, 0, 0),
            writer.toByteArray(),
            minCodeSize = 2,
        )
        val engine = gifOpen(bytes)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.InvalidInput, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(EngineStatus.InvalidInput, engine.read(0, buffer, 0, 8, 2).status, "the settled verdict latches")
        engine.close()
    }

    @Test
    fun kwkwkRightAfterClearRefusesCorrupt() {
        // m3: code == nextCode with no previous string (right after a clear) is
        // corruption, not two bogus pixels.
        val writer = LzwBitWriter()
        var width = 3
        fun emit(code: Int) = writer.write(code, width)
        emit(4) // clear
        emit(6) // code == nextCode with previous == -1 → corruption
        emit(5) // EOI
        val bytes = handSplicedGif(
            2, 2,
            byteArrayOf(0, 0, 0, 10, 0, 0, 10, 0, 0, 10, 0, 0, 10, 0, 0),
            writer.toByteArray(),
            minCodeSize = 2,
        )
        val engine = gifOpen(bytes)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.InvalidInput, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(0, engine.read(0, buffer, 0, 8, 2).rows, "the settled repeat: rows = 0")
        engine.close()
    }

    @Test
    fun eoiBeforeThePixelCountRefusesInvalidInput() {
        // m4 (Skia's split): an explicit EOI with pixels missing = corruption
        // (InvalidInput); only a SHORT STREAM (data ended) is IncompleteInput.
        val writer = LzwBitWriter()
        var width = 3
        fun emit(code: Int) = writer.write(code, width)
        emit(4) // clear
        emit(1) // one pixel of the declared 4×2 (8 pixels)
        emit(5) // EOI early
        val bytes = handSplicedGif(
            4, 2,
            byteArrayOf(0, 0, 0, 10, 0, 0, 10, 0, 0, 10, 0, 0, 10, 0, 0),
            writer.toByteArray(),
            minCodeSize = 2,
        )
        val engine = gifOpen(bytes)
        val buffer = ByteArray(4 * 4 * 2)
        assertEquals(EngineStatus.InvalidInput, engine.read(0, buffer, 0, 16, 2).status)
        engine.close()
    }

    @Test
    fun aHugeDeclaredFrameRefusesLimitWithoutCrashing() {
        // B4: the declared 65535×65535 rect exceeds the per-frame envelope → Limit;
        // no allocation, no crash (the bytes that exist are the only cost).
        val header = u32le(40) + i32le(65535) + i32le(131070) + u16le(1) + u16le(8) + u32le(0) +
            u32le(0) + i32le(0) + i32le(0) + u32le(2) + u32le(0)
        // B2 + the budget: the declared rect expands the canvas, which exceeds the
        // 256 MiB budget → Limit AT OPEN (nothing allocated, nothing written).
        val opened = GifEngine.open(ChunkedSource(icoOpenStyleGifBytes(4, 4, 65535, 65535, header + ByteArray(6))), Buffer())
        val refused = assertIs<EngineOpen.Refused>(opened)
        assertEquals(EngineStatus.Limit, refused.status, "the giant canvas refuses Limit at open")
    }

    @Test
    fun hugeDeclaredRectsRefuseTruthfullyWithoutCrashing() {
        // B4: no allocation past the real bytes. A declared rect that would expand
        // the canvas past the budget refuses Limit AT OPEN (nothing allocated); a
        // within-budget declared rect with a tiny data stream decodes its prefix
        // and settles IncompleteInput (the sink never allocates the declared rect).
        val header = u32le(40) + i32le(30000) + i32le(60000) + u16le(1) + u16le(8) + u32le(0) +
            u32le(0) + i32le(0) + i32le(0) + u32le(2) + u32le(0)
        val opened = GifEngine.open(ChunkedSource(icoOpenStyleGifBytes(4, 4, 30000, 30000, header + ByteArray(6))), Buffer())
        assertEquals(EngineStatus.Limit, (assertIs<EngineOpen.Refused>(opened)).status, "the giant canvas refuses Limit at open")

        val headerSmall = u32le(40) + i32le(500) + i32le(1000) + u16le(1) + u16le(8) + u32le(0) +
            u32le(0) + i32le(0) + i32le(0) + u32le(2) + u32le(0)
        val engine = gifOpen(icoOpenStyleGifBytes(4, 4, 500, 1000, headerSmall + ByteArray(6)))
        assertEquals(500, engine.width, "the first frame expands the canvas width")
        assertEquals(1000, engine.height, "the first frame expands the canvas height")
        val refused = engine.read(0, ByteArray(500 * 4 * 1000), 0, 2000, 1000)
        assertEquals(EngineStatus.IncompleteInput, refused.status, "the tiny data stream settles truthfully")
        assertEquals(1000, refused.rows, "the settled lift reports the canvas height")
        engine.close()
    }

    /** The bytes of a tiny GIF with a raw hand-built frame payload (the declared rect configurable). */
    private fun icoOpenStyleGifBytes(screenW: Int, screenH: Int, rectW: Int, rectH: Int, framePayload: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        fun b(v: Int) = out.add(v.toByte())
        fun u16(v: Int) { b(v and 0xFF); b((v shr 8) and 0xFF) }
        "GIF89a".forEach { b(it.code) }
        u16(screenW); u16(screenH)
        b(0); b(0); b(0) // no global palette
        b(0x2C)
        u16(0); u16(0); u16(rectW); u16(rectH) // the declared rect
        b(0) // no local table, no interlace
        b(8) // min code size
        b(2) // the data sub-block: 2 bytes
        b(0x4C); b(0x5C) // clear, KwKwK-ish payload
        b(0)
        b(0x3B)
        return out.toByteArray()
    }

    @Test
    fun aLaterFrameBeyondTheScreenIsCroppedNotFatal() {
        // Mainstream practice: the FIRST frame expands the canvas (B2); a LATER
        // frame exceeding it is cropped (the LZW stream still decodes its full
        // declared rect).
        val palette = ByteArray(2 * 3) { 0 }
        val pixels = ByteArray(4 * 4) { 1 }
        val engine = gifOpen(
            gifFile(
                2, 2, palette,
                listOf(
                    GifFrameFixture(0, 0, 2, 2, ByteArray(4) { 1 }),
                    GifFrameFixture(1, 1, 4, 4, pixels),
                ),
            ),
        )
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(1, buffer, 0, 8, 2).status, "the cropped frame renders")
        assertEquals(255, pixel(buffer, 2, 1, 1)[3], "the intersection pixel painted (opaque)")
        engine.close()
    }

    @Test
    fun theFirstFrameExpandsTheCanvas() {
        // B2 (wuffs): the canvas bounds = max(screen, the first frame's extent) —
        // a 6×5 first frame over a 4×4 screen yields a 6×5 canvas, fully painted.
        val palette = ByteArray(2 * 3) { 0 }
        val pixels = ByteArray(6 * 5) { 1 }
        val engine = gifOpen(gifFile(4, 4, palette, listOf(GifFrameFixture(0, 0, 6, 5, pixels))))
        assertEquals(6, engine.width, "the first frame's extent expands the canvas width")
        assertEquals(5, engine.height, "the first frame's extent expands the canvas height")
        val buffer = ByteArray(6 * 4 * 5)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 24, 5).status, "the expanded canvas renders")
        assertEquals(255, pixel(buffer, 6, 4, 5)[3], "the bottom-right pixel painted (opaque)")
        engine.close()
    }

    // ── sniff ───────────────────────────────────────────────────────────────

    @Test
    fun snifferRoutesTheGifMagics() {
        assertEquals(ImageFormat.GIF, EngineSniffer.detect("GIF89a".toByteArray(Charsets.US_ASCII)))
        assertEquals(ImageFormat.GIF, EngineSniffer.detect("GIF87a".toByteArray(Charsets.US_ASCII)))
        assertEquals(ImageFormat.GIF, EngineSniffer.detect("GIF89a".toByteArray(Charsets.US_ASCII) + byteArrayOf(1)))
        assertEquals(ImageFormat.BMP, EngineSniffer.detect("BM".toByteArray(Charsets.US_ASCII)))
        assertEquals(ImageFormat.WBMP, EngineSniffer.detect(byteArrayOf(0x00, 0x00, 0x03, 0x02)))
        assertEquals(ImageFormat.ICO, EngineSniffer.detect(byteArrayOf(0x00, 0x00, 0x01, 0x00)))
        assertEquals(null, EngineSniffer.detect("GIF89".toByteArray(Charsets.US_ASCII)), "the 5-byte prefix is not a GIF magic")
        assertEquals(null, EngineSniffer.detect(ByteArray(0)))
    }
}
