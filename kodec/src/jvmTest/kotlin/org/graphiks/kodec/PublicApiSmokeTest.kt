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
import kotlin.test.fail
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

    private fun fixtureBytes(relative: String): ByteArray =
        Files.readAllBytes(Path.of(requireNotNull(System.getProperty("kodec.test.data")), relative))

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
        // A fresh source for the open: the probe consumed the first one.
        val openThrown = assertFailsWith<ImageDecodingException> {
            ImageDecoder.open(Buffer().apply { write(gif, 0, gif.size) }).close()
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

    // ── Fix-round regressions (B1 lazy streaming, B2 probe bound, B3 short reads,
    //    B4 status truthfulness, M3 configure honesty, M4 isComplete, source errors) ──

    @Test
    fun openStopsAtTheHeadersAndRowsStreamBeforeFullConsumption() {
        // Fixtures whose header point (JPEG SOS at byte 348 of 1282, PNG IDAT
        // header right after IHDR) sits well before end of stream. The first
        // read returns Rows(count > 0) while the source still holds unread
        // bytes: the D6 row streaming, observable from the caller.
        val fixtures = listOf(
            "jpeg-task6/tall-cut-1282.jpg",
            "png-task5/suffix-on-icc.png",
        )
        for (relative in fixtures) {
            val bytes = fixtureBytes(relative)
            val source = CountingSource(bytes, maxChunk = 100)
            val session = ImageDecoder.open(source)
            try {
                assertTrue(
                    source.consumed < bytes.size,
                    "$relative: open consumed ${source.consumed} of ${bytes.size} bytes — " +
                        "it must stop at the headers",
                )
                assertEquals(1, session.info.frameCount, "$relative: one frame pre-EOF")
                assertEquals(ExifOrientation.NORMAL, session.info.orientation)
                val buffer = ImageBuffer(session.outputSize(0))
                var firstRows = -1
                var complete = false
                while (!complete) {
                    val consumedBefore = source.consumed
                    when (val result = session.read(buffer, 0)) {
                        is ReadResult.Rows -> {
                            assertTrue(result.count > 0, "$relative: Rows must carry a count")
                            if (firstRows == -1) {
                                firstRows = result.count
                                assertTrue(
                                    source.consumed < bytes.size,
                                    "$relative: the first Rows arrived with the source fully consumed",
                                )
                            }
                            assertTrue(source.consumed >= consumedBefore, "$relative: reads must progress")
                        }
                        ReadResult.Complete -> complete = true
                        is ReadResult.Incomplete -> fail("$relative: unexpected Incomplete: $result")
                    }
                }
                // Assemble: compare with the internal oracle.
                val internal = internalDecode(bytes)
                assertEquals(internal.size, buffer.size)
                assertContentEquals(internal.pixels, buffer.pixels, "$relative: streamed pixels")
            } finally {
                session.close()
            }
        }
    }
    @Test
    fun shortFirstReadsAreAccepted() {
        // A source handing out ONE byte per read: the sniff accumulates and
        // valid PNG/JPEG/WebP decode exactly as with a whole-file source.
        for (extension in listOf("png", "jpg", "webp")) {
            val (bytes, _) = corpusImage(extension)
            val public = ImageDecoder.decode(CountingSource(bytes, maxChunk = 1))
            val internal = internalDecode(bytes)
            assertEquals(internal.size, public.size, "$extension: dimensions")
            assertContentEquals(internal.pixels, public.pixels, "$extension: pixels")
        }
    }

    @Test
    fun cmykSurfacesUnsupportedFeature() {
        val dataDir = requireNotNull(System.getProperty("kodec.test.data"))
        val bytes = Files.readAllBytes(Path.of(dataDir, "images/jpeg.cmyk.jpeg"))
        val thrown = assertFailsWith<ImageDecodingException> {
            ImageDecoder.decode(Buffer().apply { write(bytes, 0, bytes.size) })
        }
        assertEquals(DecodeError.UNSUPPORTED_FEATURE, thrown.reason)
    }

    @Test
    fun animatedWebPWithPremultipliedAlphaSurfacesUnsupportedFeature() {
        val dataDir = requireNotNull(System.getProperty("kodec.test.data"))
        val bytes = Files.readAllBytes(Path.of(dataDir, "images/webp.animated.webp"))
        val thrown = assertFailsWith<ImageDecodingException> {
            ImageDecoder.decode(
                Buffer().apply { write(bytes, 0, bytes.size) },
                DecodeOptions(alphaMode = AlphaMode.PREMULTIPLIED),
            )
        }
        assertEquals(DecodeError.UNSUPPORTED_FEATURE, thrown.reason)
    }

    @Test
    fun pngOutputSizeSurfacesUnsupportedFeatureTruthfullyOnRetry() {
        // PNG does not scale: the configure refusal surfaces as
        // UNSUPPORTED_FEATURE and a retry reports the SAME reason (the failed
        // configure is not cached and not misreported as CORRUPT).
        val (bytes, width) = corpusImage("png")
        // A target SMALLER than the encoded image requests a scale, which PNG
        // does not support (kodec.h: PNG never scales at read time).
        val options = DecodeOptions(outputSize = ImageSize(width - 1, height = 1))
        val source = Buffer().apply { write(bytes, 0, bytes.size) }
        val session = ImageDecoder.open(source, options)
        try {
            session.readFrame(0)
            fail("PNG + outputSize must not decode")
        } catch (expected: ImageDecodingException) {
            assertEquals(DecodeError.UNSUPPORTED_FEATURE, expected.reason)
        }
        val again = assertFailsWith<ImageDecodingException> { session.readFrame(0) }
        assertEquals(DecodeError.UNSUPPORTED_FEATURE, again.reason)
        session.close()
    }

    @Test
    fun acceptedPartialFrameReportsIsCompleteFalse() {
        val dataDir = requireNotNull(System.getProperty("kodec.test.data"))
        val bytes = Files.readAllBytes(Path.of(dataDir, "png-task5/interlace-truncate-41.png"))
        val session = ImageDecoder.open(
            Buffer().apply { write(bytes, 0, bytes.size) },
            DecodeOptions(incomplete = IncompletePolicy.ACCEPT_PARTIAL),
        )
        try {
            val image = session.readFrame(0)
            assertTrue(!image.isComplete, "an ACCEPT_PARTIAL image must report isComplete = false")
        } finally {
            session.close()
        }
    }

    @Test
    fun sourceErrorsPropagateUnwrapped() {
        val boom = java.io.IOException("disk on fire")
        val throwing = object : RawSource {
            override fun readAtMostTo(sink: kotlinx.io.Buffer, byteCount: Long): Long = throw boom
            override fun close() {}
        }
        val thrown = assertFailsWith<java.io.IOException> { ImageDecoder.probe(throwing) }
        assertEquals("disk on fire", thrown.message)
        assertTrue(thrown === boom, "the source error must propagate unwrapped")
    }

    @Test
    fun bgraDecodesThroughThePublicPath() {
        val (bytes, width) = corpusImage("png")
        val rgba = ImageDecoder.decode(Buffer().apply { write(bytes, 0, bytes.size) })
        val bgra = ImageDecoder.decode(
            Buffer().apply { write(bytes, 0, bytes.size) },
            DecodeOptions(pixelFormat = PixelFormat.BGRA_8888),
        )
        assertEquals(width, bgra.size.width)
        // Byte-swapped channels, same alpha, same geometry.
        for (i in bgra.pixels.indices) {
            if (i % 4 == 1 || i % 4 == 3) {
                assertEquals(rgba.pixels[i], bgra.pixels[i], "channel $i at pixel ${i / 4}")
            }
        }
        assertEquals(rgba.pixels.size, bgra.pixels.size)
    }

    @Test
    fun probeOfAHugeDeclaredHeaderStaysCheap() {
        // A 16384x16384 header (46 bytes of PNG): the probe must stay at the
        // headers — no canvas allocation, no decode. Consumed == the header
        // size and a generous wall-clock bound stand in for the allocation.
        val header = buildPngHeader(16384, 16384)
        val source = CountingSource(header, maxChunk = 100)
        val started = System.currentTimeMillis()
        val info = ImageDecoder.probe(source)
        val elapsed = System.currentTimeMillis() - started
        assertEquals(ImageFormat.PNG, info.format)
        assertEquals(16384, info.size.width)
        assertEquals(16384, info.size.height)
        assertEquals(header.size, source.consumed)
        assertTrue(elapsed < 2_000, "a header-only probe took ${elapsed}ms — the canvas must not arm")
    }

    /** 46-byte PNG: signature + IHDR(16384x16384, 8-bit RGB) + an empty IDAT + IEND. */
    private fun buildPngHeader(width: Int, height: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(
            byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            ),
        )
        val ihdr = ByteArray(13)
        ihdr[0] = (width ushr 24).toByte(); ihdr[1] = (width ushr 16).toByte()
        ihdr[2] = (width ushr 8).toByte(); ihdr[3] = width.toByte()
        ihdr[4] = (height ushr 24).toByte(); ihdr[5] = (height ushr 16).toByte()
        ihdr[6] = (height ushr 8).toByte(); ihdr[7] = height.toByte()
        ihdr[8] = 8 // bit depth
        ihdr[9] = 2 // colour type: truecolour RGB
        // compression (0), filter (0), interlace (0) stay zero
        fun crc32(data: ByteArray): Int {
            var crc = -1
            for (b in data) {
                crc = crc xor (b.toInt() and 0xFF)
                repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor -306674912 else crc ushr 1 }
            }
            return crc.inv()
        }
        fun chunk(type: String, data: ByteArray) {
            val length = data.size
            out.write(byteArrayOf((length ushr 24).toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte()))
            val typed = type.toByteArray(Charsets.US_ASCII) + data
            out.write(typed)
            val crc = crc32(typed)
            out.write(byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte()))
        }
        chunk("IHDR", ihdr)
        chunk("IDAT", ByteArray(0))
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }
}
