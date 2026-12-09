package org.graphiks.kodec

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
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
    fun kotlinEngineFormatsRouteThroughThePublicApi() {
        // The T7 flip: GIF/BMP/ICO/WBMP route to the pure-Kotlin engines — the
        // probe identifies them and the open serves real frames (the old
        // UNSUPPORTED_FORMAT refusal is gone).
        val dataDir = requireNotNull(System.getProperty("kodec.test.data"))
        val gif = Files.readAllBytes(Path.of(dataDir, "capture-2026-11/inputs/flightAnim.gif"))
        val info = ImageDecoder.probe(Buffer().apply { write(gif, 0, gif.size) })
        assertEquals(ImageFormat.GIF, info.format)
        assertEquals(320, info.size.width)
        assertEquals(60, info.frameCount)
        ImageDecoder.open(Buffer().apply { write(gif, 0, gif.size) }).use { session ->
            assertEquals(60, session.info.frameCount)
            // The plan-6 limitation (duration = 0 for engine-routed GIF) is lifted:
            // the GCE delays now flow engine → SPI → public session.frames[].duration.
            // (The exact values depend on the fixture; the pin is non-zero for at
            // least one frame.)
            assertTrue(
                session.frames.any { it.duration > kotlin.time.Duration.ZERO },
                "at least one frame has a non-zero duration (the GCE delays flow)",
            )
            val image = session.readFrame(0)
            assertEquals(ImageSize(320, 240), image.size)
        }
        val wbmp = wbmpSynthesis(8, 2)
        val wbmpInfo = ImageDecoder.probe(Buffer().apply { write(wbmp, 0, wbmp.size) })
        assertEquals(ImageFormat.WBMP, wbmpInfo.format)
    }

    /** A minimal 1-bpp WBMP (type 0 header + `rows` row bytes, MSB first). */
    private fun wbmpSynthesis(width: Int, height: Int): ByteArray {
        val out = ArrayList<Byte>()
        fun multibyte(v: Int) {
            var value = v
            do {
                val group = value and 0x7F
                value = value ushr 7
                out.add((group or (if (value > 0) 0x80 else 0)).toByte())
            } while (value > 0)
        }
        out.add(0); out.add(0)
        multibyte(width)
        multibyte(height)
        val rowBytes = (width + 7) / 8
        repeat(rowBytes * height) { out.add(0) }
        return out.toByteArray()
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
                var consumedAtFirstDelivery = -1
                var complete = false
                while (!complete) {
                    when (val result = session.read(buffer, 0)) {
                        is ReadResult.Rows -> {
                            assertTrue(result.count > 0, "$relative: Rows must carry a count")
                        }
                        ReadResult.Complete -> complete = true
                        is ReadResult.Incomplete -> fail("$relative: unexpected Incomplete: $result")
                    }
                    // STRUCTURAL D6 bound: the first delivery — a Rows batch
                    // or the single Complete — must land while the source
                    // still holds unread bytes. Vacuous for neither fixture:
                    // every result here carries rows.
                    if (consumedAtFirstDelivery == -1) {
                        consumedAtFirstDelivery = source.consumed
                        assertTrue(
                            consumedAtFirstDelivery < bytes.size,
                            "$relative: the first delivery landed with the source fully consumed " +
                                "(${source.consumed} of ${bytes.size})",
                        )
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
    fun cmykDecodesThroughThePublicApi() {
        // K1: the four-component JPEG decodes to RGBA (the UNSUPPORTED_FEATURE
        // refusal this test used to pin is replaced by the SkCodec-captured
        // parity, arbitrated by the corpus's common/jpeg.cmyk row).
        val dataDir = requireNotNull(System.getProperty("kodec.test.data"))
        val bytes = Files.readAllBytes(Path.of(dataDir, "images/jpeg.cmyk.jpeg"))
        val image = ImageDecoder.decode(Buffer().apply { write(bytes, 0, bytes.size) })
        assertEquals(ImageSize(6, 2), image.size)
        // The first pixels of the capture (test-data/expected.json, jpeg.cmyk):
        // opaque RGBA — R,G,B from the inverted-CMYK formula, alpha 255.
        val expected = byteArrayOf(
            0x00, 0x10, 0x20, 0xff.toByte(), 0x02, 0x02, 0x03, 0xff.toByte(),
            0x18, 0x2d, 0x44, 0xff.toByte(), 0x1f, 0x25, 0x01, 0xff.toByte(),
            0x3b, 0x58, 0x74, 0xff.toByte(), 0x4a, 0x03, 0x0f, 0xff.toByte(),
        )
        for (row in 0 until 2) {
            for (i in expected.indices) {
                assertEquals(
                    expected[i], image.pixels[row * 6 * 4 + i],
                    "pixel ($i, row $row)",
                )
            }
        }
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
    fun scaleRefusalSurfacesUnsupportedFeatureTruthfullyOnRetry() {
        // T4: PNG + outputSize now cuts exactly (unscaled), so the public
        // scale refusal vehicle is LOSSLESS JPEG — no native scale at all.
        // The configure refusal surfaces as UNSUPPORTED_FEATURE and a retry
        // reports the SAME reason (the failed configure is not cached and
        // not misreported as CORRUPT).
        val dataDir = requireNotNull(System.getProperty("kodec.test.data"))
        val bytes = Files.readAllBytes(Path.of(dataDir, "images/jpeg.lossless.jpeg"))
        val source = Buffer().apply { write(bytes, 0, bytes.size) }
        val session = ImageDecoder.open(source, DecodeOptions(outputSize = ImageSize(10, 10)))
        try {
            session.readFrame(0)
            fail("lossless JPEG + a scale request must not decode")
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
    fun truncatedDecodesReportTheTrueDecodedRows() {
        // `Incomplete.decodedRows` counts the rows the engine DECODED before
        // the truncation (the native's own pre-EOF delivery count), never the
        // frame height the settled remainder zero-fills. The same truth must
        // hold whatever the source's chunking.
        val expected = mapOf(
            "jpeg-task6/tall-cut-1000.jpg" to 14,
            "jpeg-task6/tall-cut-999.jpg" to 14,
            "jpeg-task6/tall-cut-386.jpg" to 0,
            "jpeg-task6/tall-cut-693.jpg" to 0,
            "png-task5/interlace-truncate-41.png" to 0,
        )
        for ((relative, truth) in expected) {
            val bytes = fixtureBytes(relative)
            for (maxChunk in listOf(100, 7)) {
                val session = ImageDecoder.open(
                    CountingSource(bytes, maxChunk),
                    DecodeOptions(incomplete = IncompletePolicy.ACCEPT_PARTIAL),
                )
                try {
                    val out = session.outputSize(0)
                    val buffer = ImageBuffer(out)
                    var deliveredRows = 0
                    var settled: ReadResult.Incomplete? = null
                    while (settled == null) {
                        when (val result = session.read(buffer, 0)) {
                            is ReadResult.Rows -> deliveredRows += result.count
                            ReadResult.Complete -> fail("$relative@$maxChunk must NOT complete (truncated)")
                            is ReadResult.Incomplete -> settled = result
                        }
                    }
                    assertEquals(truth, settled.decodedRows, "$relative@$maxChunk decodedRows")
                    assertEquals(
                        deliveredRows,
                        settled.decodedRows,
                        "$relative@$maxChunk: the reported count must equal the rows actually delivered",
                    )
                    assertTrue(settled.decodedRows < out.height, "$relative@$maxChunk: below the height")
                } finally {
                    session.close()
                }
            }
        }
        // Truncated WEBP (the whole-input regime: EOF in at open): the
        // settled read is the engine's single verdict and its native *rows
        // IS the decoded count (kdc_api's region_delivered) — §6.6 #1, the
        // rows actually written. Whole-source and throttled alike.
        val webp = mapOf(
            "webp-task7/tall0-cut-1006.webp" to 31,
            "webp-task7/tall0-cut-1023.webp" to 31,
            "webp-task7/tall0-cut-1346.webp" to 47,
            "webp-task7/tall0-cut-666.webp" to 15,
            "webp-task7/tall1-cut-207.webp" to 48,
        )
        for ((relative, truth) in webp) {
            val bytes = fixtureBytes(relative)
            for (throttled in listOf(true, false)) {
                val source = if (throttled) CountingSource(bytes, 7) else Buffer().apply { write(bytes, 0, bytes.size) }
                val session = ImageDecoder.open(
                    source,
                    DecodeOptions(incomplete = IncompletePolicy.ACCEPT_PARTIAL),
                )
                try {
                    val out = session.outputSize(0)
                    val buffer = ImageBuffer(out)
                    var settled: ReadResult.Incomplete? = null
                    while (settled == null) {
                        when (val result = session.read(buffer, 0)) {
                            is ReadResult.Rows -> {}
                            ReadResult.Complete -> fail("$relative@$throttled must NOT complete (corpus: IncompleteInput)")
                            is ReadResult.Incomplete -> settled = result
                        }
                    }
                    assertEquals(truth, settled.decodedRows, "$relative@$throttled decodedRows")
                    assertTrue(settled.decodedRows < out.height, "$relative@$throttled: below the height")
                } finally {
                    session.close()
                }
            }
        }
    }

    @Test
    fun corruptWebpBgraLeavesTheCallerFillIntact() {
        // A WebP bitstream error writes ONLY its completed rows: the
        // caller's undelivered tail must stay EXACTLY as the caller left it
        // — in BGRA too (the staging swap bounds to the written rows; the
        // swapped-in-place fill would read [3,2,1,4]).
        val fixtures = listOf(
            "images/webp.truncated.webp",
            "webp-task7/mode1-cut-32.webp",
        )
        for (relative in fixtures) {
            val bytes = fixtureBytes(relative)
            for (pixelFormat in listOf(PixelFormat.RGBA_8888, PixelFormat.BGRA_8888)) {
                val session = ImageDecoder.open(
                    Buffer().apply { write(bytes, 0, bytes.size) },
                    DecodeOptions(incomplete = IncompletePolicy.ACCEPT_PARTIAL, pixelFormat = pixelFormat),
                )
                try {
                    val out = session.outputSize(0)
                    val buffer = ImageBuffer(out, pixelFormat)
                    val pattern = byteArrayOf(1, 2, 3, 4)
                    for (i in buffer.pixels.indices) buffer.pixels[i] = pattern[i % 4]
                    val result = session.read(buffer, 0)
                    assertTrue(result is ReadResult.Incomplete, "$relative@$pixelFormat: $result")
                    val decoded = result.decodedRows
                    for (row in decoded until out.height) {
                        for (col in 0 until out.width) {
                            val i = (row * out.width + col) * 4
                            assertEquals(pattern[0], buffer.pixels[i], "$relative@$pixelFormat row $row: R intact")
                            assertEquals(pattern[1], buffer.pixels[i + 1], "$relative@$pixelFormat row $row: G intact")
                            assertEquals(pattern[2], buffer.pixels[i + 2], "$relative@$pixelFormat row $row: B intact")
                            assertEquals(pattern[3], buffer.pixels[i + 3], "$relative@$pixelFormat row $row: A intact")
                        }
                    }
                } finally {
                    session.close()
                }
            }
        }
    }

    @Test
    fun truncatedFailMessageNamesTheTrueRowCount() {
        // Under FAIL the exception message carries the same truth.
        val bytes = fixtureBytes("jpeg-task6/tall-cut-1000.jpg")
        val thrown = assertFailsWith<ImageDecodingException> {
            ImageDecoder.decode(
                CountingSource(bytes, 100),
                DecodeOptions(incomplete = IncompletePolicy.FAIL),
            )
        }
        assertEquals(DecodeError.TRUNCATED, thrown.reason)
        assertTrue(
            thrown.message.orEmpty().contains("after 14 complete row(s)"),
            "the FAIL message must name the true count, got: ${thrown.message}",
        )
    }

    @Test
    fun kotlinEngineMagicSplitAcrossReadsStillRoutes() {
        // The sniff accumulates the longest format magic (12 bytes) before
        // the route decision: a GIF/BMP/ICO whose magic arrives 1-2-3 bytes
        // per read routes to the pure-Kotlin engines exactly like a
        // whole-file read — chunking never changes the verdict.
        val fixtures = mapOf(
            "capture-2026-11/inputs/flightAnim.gif" to ImageFormat.GIF,
            "capture-2026-11/inputs/rgb24prof.bmp" to ImageFormat.BMP,
            "capture-2026-11/inputs/color_wheel.ico" to ImageFormat.ICO,
        )
        for ((relative, format) in fixtures) {
            val bytes = fixtureBytes(relative)
            for (maxChunk in listOf(1, 2, 3, 100)) {
                val info = ImageDecoder.probe(CountingSource(bytes, maxChunk))
                assertEquals(format, info.format, "$relative@$maxChunk")
            }
        }
    }

    @Test
    fun rereadingTheSameFrameIsSupported() {
        // T4 resolves R5: a terminal read clears the configured frame, so
        // the next readFrame re-configures — a successful configure re-arms
        // the native read (kodec.h) — and the frame rewrites fresh.
        // Design §6.2: any frame, in any order, twice.
        val (bytes, _) = corpusImage("png")
        val session = ImageDecoder.open(Buffer().apply { write(bytes, 0, bytes.size) })
        try {
            val first = session.readFrame(0)
            val second = session.readFrame(0)
            assertEquals(first.size, second.size)
            assertContentEquals(first.pixels, second.pixels)
        } finally {
            session.close()
        }
    }

    @Test
    fun bgraDecodesThroughThePublicPath() {
        // BGRA output must equal the whole-file BGRA byte for byte — ALL
        // channels (R and B swapped, G and A preserved) — whether the rows
        // arrive in one delivery or stream in several: a throttled source
        // splits the deliveries and the channel swap is row-exact per call.
        val fixtures = listOf(
            "png-task5/suffix-on-icc.png",
            "jpeg-task6/tall-cut-1282.jpg",
        )
        for (relative in fixtures) {
            val bytes = fixtureBytes(relative)
            val rgba = ImageDecoder.decode(Buffer().apply { write(bytes, 0, bytes.size) })
            val whole = ImageDecoder.decode(
                Buffer().apply { write(bytes, 0, bytes.size) },
                DecodeOptions(pixelFormat = PixelFormat.BGRA_8888),
            )
            assertEquals(rgba.size, whole.size, relative)
            assertEquals(rgba.pixels.size, whole.pixels.size, relative)
            for (i in whole.pixels.indices) {
                if (i % 4 == 1 || i % 4 == 3) {
                    assertEquals(rgba.pixels[i], whole.pixels[i], "$relative channel $i at pixel ${i / 4}")
                }
            }
            for (maxChunk in listOf(100, 7)) {
                val streamed = ImageDecoder.decode(
                    CountingSource(bytes, maxChunk),
                    DecodeOptions(pixelFormat = PixelFormat.BGRA_8888),
                )
                assertEquals(whole.size, streamed.size, "$relative@$maxChunk")
                assertContentEquals(whole.pixels, streamed.pixels, "$relative@$maxChunk ALL channels")
            }
        }
    }

    @Test
    fun probeOfAHugeDeclaredHeaderStaysCheap() {
        // A 16384x16384 header: the probe must stay at the headers — no
        // pixel canvas may arm.
        val header = buildPngHeader(16384, 16384)
        // Warm the native library out of the timing bound (the first call
        // otherwise pays System.load).
        ImageDecoder.probe(Buffer().apply {
            val (tiny, _) = corpusImage("png")
            write(tiny, 0, tiny.size)
        })
        // STRUCTURAL, and discriminating: a padded stream must leave the
        // padding unread. The old canvas-arming bug drained the source (all
        // 262 190 bytes); a D6 probe consumes exactly the first chunk.
        val padding = ByteArray(256 * 1024)
        val padded = CountingSource(header + padding, maxChunk = 100)
        val paddedInfo = ImageDecoder.probe(padded)
        assertEquals(ImageFormat.PNG, paddedInfo.format)
        assertEquals(16384, paddedInfo.size.width)
        // The T7 route sniff consumes the 12-byte magic prefix before the native
        // drive replays it, so the bound moves by exactly one sniff step.
        assertEquals(112, padded.consumed, "the probe must not read past the first chunk (plus the route sniff)")
        // The 46-byte bare header: consumed bound + the warmed wall clock
        // (an armed canvas measured 1.1-1.4 s, the unarmed probe 0-3 ms).
        val source = CountingSource(header, maxChunk = 100)
        val started = System.currentTimeMillis()
        val info = ImageDecoder.probe(source)
        val elapsed = System.currentTimeMillis() - started
        assertEquals(ImageFormat.PNG, info.format)
        assertEquals(16384, info.size.width)
        assertEquals(16384, info.size.height)
        assertEquals(header.size, source.consumed)
        assertTrue(elapsed < 200, "a header-only probe took ${elapsed}ms — the canvas must not arm")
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
