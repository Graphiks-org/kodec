package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * B2 closure: the pure-Kotlin engines (WBMP, BMP) replayed through the SHARED driver's
 * accounting formula
 * (`PublicSessionAdapter.readRows`/`settled()`, mirrored verbatim — the streaming regime
 * counts `Rows` deliveries into `decodedRows`; the whole-input regime takes
 * `max(decodedRows, settled rows)`) over header-only / mid-rows / partial-of-five cases,
 * under whole-file AND 1-byte-dribble sources. Asserts the decodedRows truth in both
 * regimes, the sticky terminal verdict and the re-arm path. Internal only: the public
 * `ImageDecoder` still refuses WBMP until the `canDecode` task.
 */
class EngineDriverAccountingTest {

    /** A bottom-up 24bpp BMP truncated to [rows] of its `height` pixel rows. */
    private fun truncatedBmp(width: Int, height: Int, rows: Int): ByteArray {
        val stride = ((width * 24 + 31) / 32) * 4
        val dib = u32(40) + i32(width) + i32(height) + u16(1) + u16(24) +
            u32(0) + u32(0) + i32(0) + i32(0) + u32(0) + u32(0)
        val dataOffset = 14 + dib.size
        val header = "BM".toByteArray(Charsets.US_ASCII) + u32(dataOffset + rows * stride) +
            u16(0) + u16(0) + u32(dataOffset)
        val pixels = ByteArray(rows * stride)
        repeat(rows) { row -> repeat(width) { x -> pixels[row * stride + x * 4 + 3] = -1 } }
        return header + dib + pixels
    }

    private fun openedEngine(bytes: ByteArray, maxChunk: Int = Int.MAX_VALUE): ImageEngine {
        val opened = BmpEngine.open(ChunkedSource(bytes, maxChunk), Buffer())
        return when (opened) {
            is EngineOpen.Ready -> opened.engine
            is EngineOpen.Refused -> fail("unexpected refusal: ${opened.status} ${opened.detail}")
        }
    }

    /** Opens [bytes] with the engine its magic selects (both suites feed this replay). */
    private fun openForFormat(bytes: ByteArray, chunk: Int): ImageEngine = when {
        bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte() ->
            assertIs<EngineOpen.Ready>(BmpEngine.open(ChunkedSource(bytes, chunk), Buffer())).engine
        bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 1.toByte() && bytes[3] == 0.toByte() ->
            assertIs<EngineOpen.Ready>(IcoEngine.open(ChunkedSource(bytes, chunk), Buffer())).engine
        bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() ->
            assertIs<EngineOpen.Ready>(GifEngine.open(ChunkedSource(bytes, chunk), Buffer())).engine
        else ->
            assertIs<EngineOpen.Ready>(WbmpEngine.open(ChunkedSource(bytes, chunk), Buffer())).engine
    }

    private fun wbmp(width: Int, height: Int, dataRows: Int): ByteArray {
        val rowBytes = (width + 7) / 8
        val data = ByteArray(rowBytes * dataRows) { 0xE0.toByte() } // white rows (deterministic)
        return byteArrayOf(0x00, 0x00) + multibyte(width) + multibyte(height) + data
    }

    private fun u32(v: Int): ByteArray = byteArrayOf(
        v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte(),
    )

    private fun u16(v: Int): ByteArray = byteArrayOf(v.toByte(), (v shr 8).toByte())

    private fun i32(v: Int): ByteArray = u32(v)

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

    /**
     * The B2 truth table, both regimes, both chunkings: a call that decoded rows
     * reports progress without settling; the next call lifts; the driver's decodedRows
     * formula lands on the truth (0 / k / k) in every cell.
     */
    @Test
    fun decodedRowsIsTruthfulThroughTheDriverFormulaInBothRegimes() {
        // (label, bytes, truth, streamingTruth, decodedImageRow): the WBMP cases decode
        // top-down so the Rows-progress protocol carries the truth into the streaming
        // regime too; a bottom-up BMP truncated below its decoded rows cannot make
        // positional progress (the missing rows precede the decoded ones) — the
        // streaming regime honestly counts 0 and the truth lands through the settled max.
        class Replay(val label: String, val bytes: ByteArray, val truth: Int, val streamingTruth: Int, val decodedImageRow: Int)
        val cases = listOf(
            Replay("wbmp header-only", wbmp(4, 2, 0), 0, 0, 0),
            Replay("wbmp one data row", wbmp(4, 2, 1), 1, 1, 0),
            Replay("wbmp three of five rows", wbmp(4, 5, 3), 3, 3, 0),
            Replay("bmp truncated two of five", truncatedBmp(2, 5, 2), 2, 0, 4),
            Replay("bmp truncated one of five", truncatedBmp(2, 5, 1), 1, 0, 4),
        )
        for (case in cases) {
            for (chunk in listOf(Int.MAX_VALUE, 1)) {
                for (streaming in listOf(true, false)) {
                    val expected = if (streaming) case.streamingTruth else case.truth
                    val accounting = DriverAccounting(openForFormat(case.bytes, chunk))
                    val settled = accounting.drive(5) // the public read shape: the whole remaining frame
                    assertEquals(EngineStatus.IncompleteInput, settled, "${case.label}@$chunk@$streaming verdict")
                    assertEquals(expected, accounting.decodedThroughDriver(streaming), "${case.label}@$chunk@$streaming decodedRows through the driver formula")
                    if (case.truth > 0) {
                        assertEquals(-1, accounting.buffer[case.decodedImageRow * accounting.stride + 3], "${case.label}@$chunk@$streaming decoded row alpha")
                    }
                }
            }
        }
    }

    @Test
    fun decodedRowsIsTruthfulWithOneRowPerCall() {
        // One row per call (the tightest chunking): Rows(1)×k, then the lift.
        val accounting = DriverAccounting(
            assertIs<EngineOpen.Ready>(WbmpEngine.open(ChunkedSource(wbmp(4, 5, 3), 1), Buffer())).engine,
        )
        val settled = accounting.drive(1)
        assertEquals(EngineStatus.IncompleteInput, settled)
        assertEquals(3, accounting.decodedThroughDriver(streaming = true), "streaming truth")
        assertEquals(3, accounting.decodedThroughDriver(streaming = false), "whole-input truth")
    }

    @Test
    fun settledVerdictIsStickyAndTheReArmReplaysTheTruth() {
        val accounting = DriverAccounting(
            assertIs<EngineOpen.Ready>(WbmpEngine.open(ChunkedSource(wbmp(4, 5, 3), 1), Buffer())).engine,
        )
        assertEquals(EngineStatus.IncompleteInput, accounting.drive(5))
        // Sticky: terminal repeats with rows = 0, buffer untouched.
        assertEquals(EngineStatus.IncompleteInput, accounting.drive(5))
        assertEquals(EngineStatus.IncompleteInput, accounting.drive(5))
        // Re-arm: the decoded rows re-deliver byte-identically and the formula lands on
        // the same truth (design §6.2: any frame, any order, twice).
        accounting.restart()
        assertEquals(EngineStatus.IncompleteInput, accounting.drive(5))
        assertEquals(3, accounting.decodedRows, "the re-armed read replays the decoded rows")
        assertTrue(accounting.buffer[3] == (-1).toByte(), "the re-armed read keeps the delivered pixels")
    }

    @Test
    fun icoFramesReplayThroughTheDriverFormula() {
        // A complete 2×2 ICO frame: the entry decodes atomically, then the rows stream
        // out — Rows(k) progress and Done both land on the truth in both regimes.
        val xor = ByteArray(8) { 1 }
        val complete = icoFile(listOf(IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor))))
        for (chunk in listOf(Int.MAX_VALUE, 1)) {
            val accounting = DriverAccounting(openForFormat(complete, chunk))
            assertEquals(EngineStatus.Done, accounting.drive(1), "complete frame @$chunk")
            assertEquals(2, accounting.decodedThroughDriver(streaming = true), "streaming truth @$chunk")
            assertEquals(2, accounting.decodedThroughDriver(streaming = false), "whole-input truth @$chunk")
            assertEquals(-1, accounting.buffer[3], "delivered row alpha @$chunk")
        }
        // A payload truncated mid-XOR: the frame settles in ONE call with the inner's
        // verdict and the DECODED count — the streaming lens honestly counts 0 (no
        // Rows progress precedes the settle), the whole-input lands via the max().
        // (A 2-color palette keeps the payload small: 40 header + 8 palette + 8 XOR + 8 mask.)
        val truncated = icoFile(listOf(IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor, palette = greyPalette(2)).copyOfRange(0, 52))))
        for (chunk in listOf(Int.MAX_VALUE, 1)) {
            val accounting = DriverAccounting(openForFormat(truncated, chunk))
            assertEquals(EngineStatus.IncompleteInput, accounting.drive(2), "truncated frame @$chunk")
            assertEquals(1, accounting.decodedThroughDriver(streaming = false), "whole-input truth @$chunk")
            assertEquals(0, accounting.decodedThroughDriver(streaming = true), "the streaming lens counts deliveries @$chunk")
        }
        // RR1: a truncated FILE (bytesInRes still cites the full window) decodes its
        // cached prefix — the driver formula lands on the truthful decoded count
        // (whole k, streaming 0: the settle precedes any Rows progress).
        val cutFile = icoFile(listOf(IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor, palette = greyPalette(2)))))
            .copyOfRange(0, 22 + 52) // dir 22 + header 40 + palette 8 + one XOR row
        for (chunk in listOf(Int.MAX_VALUE, 1)) {
            val accounting = DriverAccounting(openForFormat(cutFile, chunk))
            assertEquals(EngineStatus.IncompleteInput, accounting.drive(2), "truncated FILE @$chunk")
            assertEquals(1, accounting.decodedThroughDriver(streaming = false), "whole-input truth @$chunk")
            assertEquals(0, accounting.decodedThroughDriver(streaming = true), "the streaming lens counts deliveries @$chunk")
        }
        // A static GIF frame: the canvas streams Rows(k)/Done — both regimes land on
        // the canvas height (Done rows count in the streaming lens too).
        val staticGif = gifFile(4, 2, byteArrayOf(0, 0, 0, 10, 0, 0, 20, 0, 0, 30, 0, 0),
            listOf(GifFrameFixture(0, 0, 4, 2, byteArrayOf(0, 1, 2, 3, 3, 2, 1, 0), minCodeSize = 2)))
        for (chunk in listOf(Int.MAX_VALUE, 1)) {
            val accounting = DriverAccounting(openForFormat(staticGif, chunk))
            assertEquals(EngineStatus.Done, accounting.drive(1), "static GIF @$chunk")
            assertEquals(2, accounting.decodedThroughDriver(streaming = true), "streaming truth @$chunk")
            assertEquals(2, accounting.decodedThroughDriver(streaming = false), "whole-input truth @$chunk")
            assertEquals(0, accounting.buffer[0].toInt() and 0xFF, "delivered pixel (index 0 = black) @$chunk")
            assertEquals(10, accounting.buffer[4].toInt() and 0xFF, "delivered pixel (index 1) @$chunk")
        }
        // A truncated FILE: the cached frames render; the canvas settles Incomplete
        // with the full lift (streaming 0, whole = the canvas height).
        val cutGif = staticGif.copyOfRange(0, 47) // the trailer, the terminator and 2 LZW bytes are gone
        for (chunk in listOf(Int.MAX_VALUE, 1)) {
            val accounting = DriverAccounting(openForFormat(cutGif, chunk))
            assertEquals(EngineStatus.IncompleteInput, accounting.drive(2), "truncated GIF @$chunk")
            assertEquals(2, accounting.decodedThroughDriver(streaming = false), "whole-input truth @$chunk")
            assertEquals(0, accounting.decodedThroughDriver(streaming = true), "the streaming lens counts deliveries @$chunk")
        }
        // Any-order frames: the deepest read first, then the earlier one re-delivers.
        val twoFrames = icoFile(
            listOf(
                IcoEntry(2, 2, icoBmpEntry(2, 2, 8, xor)),
                IcoEntry(2, 2, icoBmpEntry(2, 2, 8, ByteArray(8) { 3 })),
            ),
        )
        val accounting = DriverAccounting(openForFormat(twoFrames, Int.MAX_VALUE))
        assertEquals(EngineStatus.Done, accounting.engine.read(1, accounting.buffer, 0, 8, 2).status, "the deepest frame first")
        assertEquals(EngineStatus.Done, accounting.engine.read(0, ByteArray(16), 0, 8, 2).status, "the earlier frame re-delivers")
        accounting.engine.close()
    }
}
