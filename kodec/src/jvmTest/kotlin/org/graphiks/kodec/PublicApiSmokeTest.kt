package org.graphiks.kodec

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.graphiks.kodec.internal.jvm.KodecSession
import org.graphiks.kodec.internal.jvm.Status

/**
 * End-to-end smoke tests of the PUBLIC decode pipeline against the corpus
 * fixtures: one PNG, one JPEG and one WebP decoded through [ImageDecoder]
 * must be pixel-identical to the internal session's output for the same
 * options (the full corpus replay is the separate gate; these pin the public
 * plumbing).
 */
class PublicApiSmokeTest {

    private companion object {
        const val CHUNK = 64 * 1024
    }

    /** A Success/Success corpus image per format: (bytes, width). */
    private fun corpusImage(extension: String, smallest: Boolean = true): Pair<ByteArray, Int> {
        val corpusDir = requireNotNull(System.getProperty("kodec.corpus.dir")) {
            "kodec.corpus.dir is not set (wired by the Gradle jvmTest task)"
        }
        val dataDir = requireNotNull(System.getProperty("kodec.test.data")) {
            "kodec.test.data is not set (wired by the Gradle jvmTest task)"
        }
        val best = Files.readAllLines(Path.of(corpusDir, "decode.tsv")).drop(1)
            .mapNotNull { line ->
                val cells = line.split("\t")
                if (cells.size != 12) return@mapNotNull null
                val file = cells[1]
                if (cells[2] != "Success" || cells[3] != "Success") return@mapNotNull null
                if (cells[8] == "BGRA" || cells[7] != "0") return@mapNotNull null
                if (!file.endsWith(".$extension")) return@mapNotNull null
                val path = Path.of(dataDir, file)
                if (!Files.isRegularFile(path)) return@mapNotNull null
                Triple(path, cells[4].toInt(), Files.size(path))
            }
            .let { if (smallest) it.minByOrNull { e -> e.third } else it.maxByOrNull { e -> e.third } }
            ?: error("no Success/Success corpus image for .$extension")
        return Pair(Files.readAllBytes(best.first), best.second)
    }

    /** The internal session's whole-image RGBA output for the same input (the oracle). */
    private fun internalDecode(bytes: ByteArray): Image =
        KodecSession.open().use { session ->
            assertEquals(Status.NeedInput, session.push(bytes))
            session.eof()
            val verdict = session.info()
            assertEquals(Status.Success, verdict.status)
            val info = requireNotNull(verdict.value)
            assertEquals(Status.Success, session.configure())
            val buffer = ImageBuffer(ImageSize(info.width, info.height))
            val read = session.read(buffer.pixels, stride = buffer.rowStride, maxRows = info.height)
            assertEquals(Status.Success, read.status)
            buffer.toImage()
        }

    /** A RawSource over [bytes] plus [padding] trailing bytes, to prove partial consumption. */
    private fun sourceOf(bytes: ByteArray, padding: Int): Buffer =
        Buffer().apply {
            write(bytes, 0, bytes.size)
            write(ByteArray(padding), 0, padding)
        }

    @Test
    fun publicDecodeMatchesInternalSessionPerPixel() {
        for (extension in listOf("png", "jpg", "webp")) {
            val (bytes, width) = corpusImage(extension)
            val public = ImageDecoder.decode(Buffer().apply { write(bytes, 0, bytes.size) })
            val internal = internalDecode(bytes)
            assertEquals(internal.size, public.size, "$extension: dimensions")
            assertTrue(width > 0)
            assertEquals(PixelFormat.RGBA_8888, public.pixelFormat)
            assertTrue(public.isComplete, "$extension: a Success/Success decode is complete")
            assertContentEquals(internal.pixels, public.pixels, "$extension: pixels")
        }
    }

    @Test
    fun probeReadsHeadersWithoutDrainingTheSource() {
        // The smallest JPEG reaches its READY point (SOS, D6) before the last
        // byte; appending 64 KiB of trailing bytes makes the non-drain
        // observable: a probe that reads to EOF would consume everything, one
        // that stops at the headers consumes only the prefix around SOS.
        val (jpeg, _) = corpusImage("jpg")
        val padded = jpeg + ByteArray(CHUNK) // CHUNK = 64 KiB of trailing bytes
        val source = CountingSource(padded, maxChunk = 100)
        val info = ImageDecoder.probe(source)
        assertEquals(ImageFormat.JPEG, info.format)
        assertTrue(info.size.width > 0 && info.size.height > 0)
        assertTrue(
            source.consumed < padded.size,
            "probe consumed ${source.consumed} of ${padded.size} bytes — it must stop at the headers",
        )
    }

    /** A RawSource serving at most [maxChunk] bytes per read, counting what left the source. */
    private class CountingSource(private val data: ByteArray, private val maxChunk: Int) : RawSource {
        var consumed: Int = 0
            private set

        private var position: Int = 0

        override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
            if (position >= data.size) return 0L
            val n = minOf(byteCount.toInt(), maxChunk, data.size - position)
            sink.write(data, position, position + n)
            position += n
            consumed += n
            return n.toLong()
        }

        override fun close() {}
    }

    @Test
    fun probeReportsPngInfoMatchingTheDecode() {
        val (bytes, width) = corpusImage("png")
        val info = ImageDecoder.probe(Buffer().apply { write(bytes, 0, bytes.size) })
        assertEquals(ImageFormat.PNG, info.format)
        assertEquals(width, info.size.width)
        assertTrue(info.frameCount >= 1)
    }

    @Test
    fun nonNativeFormatIsUnsupportedFormat() {
        // A GIF: kodec does not decode it yet (the pure-Kotlin engines arrive in a later plan).
        val dataDir = requireNotNull(System.getProperty("kodec.test.data"))
        val gif = Files.readAllBytes(Path.of(dataDir, "capture-2026-11/inputs/flightAnim.gif"))
        val source = Buffer().apply { write(gif, 0, gif.size) }
        val thrown = assertFailsWith<ImageDecodingException> { ImageDecoder.probe(source) }
        assertEquals(DecodeError.UNSUPPORTED_FORMAT, thrown.reason)
        val openThrown = assertFailsWith<ImageDecodingException> {
            ImageDecoder.open(source).close()
        }
        assertEquals(DecodeError.UNSUPPORTED_FORMAT, openThrown.reason)
    }

    @Test
    fun configuredLimitsAreEnforcedWithNamedReason() {
        val (bytes, width) = corpusImage("jpg")
        assertTrue(width > 1, "the fixture must exceed the tiny limit for this test")
        val thrown = assertFailsWith<ImageDecodingException> {
            ImageDecoder.decode(
                Buffer().apply { write(bytes, 0, bytes.size) },
                DecodeOptions(limits = DecodeLimits(maxWidth = 1, maxHeight = 1)),
            )
        }
        assertEquals(DecodeError.LIMIT_EXCEEDED, thrown.reason)
    }
}
