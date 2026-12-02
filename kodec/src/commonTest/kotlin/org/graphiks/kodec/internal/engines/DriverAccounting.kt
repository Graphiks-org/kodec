package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer

/**
 * The shared driver-accounting harness (the task-1 B2 closure, reused for BMP):
 * wraps an engine and replays the SHARED driver's accounting formula
 * (`PublicSessionAdapter.readRows`/`settled()`) verbatim — the streaming regime
 * counts `Rows` deliveries into `decodedRows`; the whole-input regime takes
 * `max(decodedRows, settled rows)`.
 */
internal class DriverAccounting(val engine: ImageEngine) {
    var decodedRows = 0
    var delivered = 0
    var settledRows = 0
    var settled: EngineStatus? = null
    val stride = engine.width * 4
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
                    // A complete frame's final delivery counts too (the ICO replay is
                    // the first Done-driven case: a real driver's decodedRows for a
                    // complete decode is the full height).
                    decodedRows += read.rows ?: 0
                    delivered += read.rows ?: 0
                    settled = EngineStatus.Done
                }
                EngineStatus.IncompleteInput -> {
                    settledRows = read.rows ?: 0
                    delivered += settledRows
                    settled = EngineStatus.IncompleteInput
                }
                EngineStatus.InvalidInput -> {
                    settledRows = read.rows ?: 0
                    delivered += settledRows
                    settled = EngineStatus.InvalidInput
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
