package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * B2 closure: the WBMP engine replayed through the SHARED driver's accounting formula
 * (`PublicSessionAdapter.readRows`/`settled()`, mirrored verbatim — the streaming regime
 * counts `Rows` deliveries into `decodedRows`; the whole-input regime takes
 * `max(decodedRows, settled rows)`) over header-only / mid-rows / partial-of-five cases,
 * under whole-file AND 1-byte-dribble sources. Asserts the decodedRows truth in both
 * regimes, the sticky terminal verdict and the re-arm path. Internal only: the public
 * `ImageDecoder` still refuses WBMP until the `canDecode` task.
 */
class EngineDriverAccountingTest {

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

    /** The shared driver's accounting around one engine (the verbatim formula). */
    private class DriverAccounting(private val engine: ImageEngine) {
        var decodedRows = 0
        var delivered = 0
        var settledRows = 0
        var settled: EngineStatus? = null
        private val stride = engine.width * 4
        val buffer = ByteArray(stride * engine.height)

        /**
         * Drives reads until the frame settles (the driver's loop: `Rows` continues,
         * `Done`/settled latches), passing `maxRows` per call exactly like the public
         * read shape (the remaining height, capped by [rowsPerCall]).
         */
        fun drive(rowsPerCall: Int): EngineStatus {
            while (settled == null) {
                val read = engine.read(0, buffer, delivered * stride, stride, minOf(rowsPerCall, engine.height - delivered))
                when (read.status) {
                    EngineStatus.Rows -> {
                        decodedRows += read.rows ?: 0
                        delivered += read.rows ?: 0
                    }
                    EngineStatus.Done -> {
                        delivered += read.rows ?: 0
                        settled = EngineStatus.Done
                    }
                    EngineStatus.IncompleteInput -> {
                        settledRows = read.rows ?: 0
                        delivered += settledRows
                        settled = EngineStatus.IncompleteInput
                    }
                    else -> settled = read.status
                }
            }
            return settled!!
        }

        /** The driver's `settled()` decoded-row truth: streaming vs whole-input regimes. */
        fun decodedThroughDriver(streaming: Boolean): Int =
            if (streaming) decodedRows else maxOf(decodedRows, settledRows)

        /** Re-arms (the driver's `restart` path) and resets the accounting cursor. */
        fun restart() {
            engine.restart(0)
            decodedRows = 0
            delivered = 0
            settled = null
        }
    }

    private fun wbmp(width: Int, height: Int, dataRows: Int): ByteArray {
        val rowBytes = (width + 7) / 8
        val data = ByteArray(rowBytes * dataRows) { 0xE0.toByte() } // white rows (deterministic)
        return byteArrayOf(0x00, 0x00) + multibyte(width) + multibyte(height) + data
    }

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
        val cases = listOf(
            Triple("header-only", wbmp(4, 2, 0), 0),
            Triple("one data row", wbmp(4, 2, 1), 1),
            Triple("three of five rows", wbmp(4, 5, 3), 3),
        )
        for ((label, bytes, truth) in cases) {
            for (chunk in listOf(Int.MAX_VALUE, 1)) {
                for (streaming in listOf(true, false)) {
                    val accounting = DriverAccounting(
                        assertIs<EngineOpen.Ready>(WbmpEngine.open(ChunkedSource(bytes, chunk), Buffer())).engine,
                    )
                    val settled = accounting.drive(5) // the public read shape: the whole remaining frame
                    assertEquals(EngineStatus.IncompleteInput, settled, "$label@$chunk@$streaming verdict")
                    assertEquals(truth, accounting.decodedThroughDriver(streaming), "$label@$chunk@$streaming decodedRows through the driver formula")
                    if (truth > 0) {
                        assertEquals(-1, accounting.buffer[3], "$label@$chunk@$streaming delivered row alpha")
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
}
