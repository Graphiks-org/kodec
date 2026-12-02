package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource

/**
 * The one shared test source: [data] delivered in slices of at most [maxChunk] bytes,
 * to prove the engines decode identically under every chunking (§6.6 #10).
 */
internal class ChunkedSource(private val data: ByteArray, private val maxChunk: Int = Int.MAX_VALUE) : RawSource {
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
