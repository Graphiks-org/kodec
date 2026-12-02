package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * B1's fix item (b): an independent-encoder oracle — the JDK's own WBMP writer
 * produces the SPEC layout (`TypeField FixHeaderField Width Height` + packed rows, no
 * extension header), and the engine must decode its bytes to the same white/black
 * classification the BufferedImage carries (WAP-237 §4.5.1: white=1, black=0, opaque).
 */
class WbmpImageIoOracleTest {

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

    @Test
    fun jdkWrittenWbmpDecodesWithTheEngine() {
        val width = 13
        val height = 7
        val image = BufferedImage(width, height, BufferedImage.TYPE_BYTE_BINARY)
        for (y in 0 until height) {
            for (x in 0 until width) {
                image.setRGB(x, y, if ((x + y) % 3 == 0) 0x00FFFFFF else 0x00000000)
            }
        }
        val out = ByteArrayOutputStream()
        assertTrue(ImageIO.write(image, "wbmp", out), "the JDK must carry a WBMP writer")
        val bytes = out.toByteArray()
        // The spec layout in the wild: the two leading bytes are type + fix header.
        assertEquals(0x00, bytes[0])
        assertEquals(0x00, bytes[1])

        val engine = assertIs<EngineOpen.Ready>(WbmpEngine.open(ChunkedSource(bytes, 1), Buffer())).engine
        assertEquals(width, engine.width)
        assertEquals(height, engine.height)
        val buffer = ByteArray(width * 4 * height)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, width * 4, height).status)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val expectedWhite = image.getRGB(x, y) and 0x00FFFFFF == 0x00FFFFFF
                val o = (y * width + x) * 4
                val engineWhite = buffer[o] == (-1).toByte() && buffer[o + 1] == (-1).toByte() && buffer[o + 2] == (-1).toByte()
                assertEquals(expectedWhite, engineWhite, "pixel ($x, $y): the engine must match the JDK encoder")
                assertEquals(-1, buffer[o + 3], "pixel ($x, $y): WBMP is opaque")
            }
        }
    }
}
