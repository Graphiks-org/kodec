package org.graphiks.kodec

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.io.Buffer
import org.graphiks.kodec.internal.jvm.KodecEncoder
import org.graphiks.kodec.internal.jvm.KodecEncoderSession
import org.graphiks.kodec.internal.jvm.KodecLibrary
import org.graphiks.kodec.internal.jvm.Status
import org.graphiks.kodec.internal.jvm.generated.kdc_status
import kotlin.test.assertIs
import org.graphiks.kodec.internal.jvm.statusOf

/**
 * The encoder adapter end-to-end: round-trips through the public decode (the
 * corpus samples re-encode pixel-identical when the format is lossless),
 * determinism, the §6.6 #12 profile pass-through, the JPEG alpha policies,
 * the BGRA staging swap, the sink discipline, and the session lifetime
 * (double-close safe, dead after close). The status mapping is pinned by the
 * exhaustive failure() table test (the native fault sweep — kodec-native's
 * C++ fault matrix, over the libkodec_fault variant — stays the injection
 * authority for the live latch; the variant's export list still carries no
 * encoder kdc_* symbols: the encoder fault sites are build-time renames
 * inside the test-only fault core (KODEC_FAULT_SITES), swept there, never
 * exported surface — the K5c architecture, no longer a carry-forward),
 * and the session's native footprint is pinned O(block), not O(image).
 */
class EncodeSessionTest {

    private fun dataDir(): Path = Path.of(requireNotNull(System.getProperty("kodec.test.data")) {
        "kodec.test.data is not set (wired by the Gradle jvmTest task)"
    })

    private fun fixture(relative: String): ByteArray = Files.readAllBytes(dataDir().resolve(relative))

    /** A deterministic RGBA mire: gradients plus an alpha ramp (UNPREMULTIPLIED). */
    private fun alphaMire(width: Int = 16, height: Int = 16): Image {
        val image = Image(
            ImageSize(width, height),
            PixelFormat.RGBA_8888,
            AlphaMode.UNPREMULTIPLIED,
            ColorProfile.Untagged,
            ExifOrientation.NORMAL,
            isComplete = true,
        )
        val pixels = image.pixels
        var i = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixels[i] = (x * 255 / (width - 1)).toByte()
                pixels[i + 1] = (y * 255 / (height - 1)).toByte()
                pixels[i + 2] = ((x + y) * 255 / (width + height - 2)).toByte()
                pixels[i + 3] = ((x * height + y) * 255 / (width * height - 1)).toByte()
                i += 4
            }
        }
        return image
    }

    // ── round-trips ─────────────────────────────────────────────────────────

    @Test
    fun pngRoundTripIsPixelIdentical() {
        // The corpus sample (a palette PNG) decodes to RGBA; re-encoding it
        // and decoding again reproduces the same RAW pixels.
        val original = ImageDecoder.decode(fixture("images/png.palette.png"))
        val encoded = ImageEncoder.encode(original, ImageFormat.PNG)
        val redecoded = ImageDecoder.decode(encoded)
        assertEquals(original.size, redecoded.size)
        assertEquals(original.alphaMode, redecoded.alphaMode)
        assertTrue(original.pixels.contentEquals(redecoded.pixels), "palette PNG round-trips pixel-identical")

        // The synthetic alpha mire keeps every straight-alpha byte (RAW).
        val mire = alphaMire()
        val mireEncoded = ImageEncoder.encode(mire, ImageFormat.PNG)
        val mireRedecoded = ImageDecoder.decode(mireEncoded)
        assertEquals(AlphaMode.UNPREMULTIPLIED, mireRedecoded.alphaMode)
        assertTrue(mire.pixels.contentEquals(mireRedecoded.pixels), "the alpha mire round-trips pixel-identical")
    }

    @Test
    fun webpLosslessRoundTripIsPixelIdentical() {
        // A lossy WebP corpus sample decoded to pixels, then losslessly
        // re-encoded: the lossless path reproduces exactly those pixels.
        val original = ImageDecoder.decode(fixture("images/webp.20x20.webp"))
        val encoded = ImageEncoder.encode(original, ImageFormat.WEBP, EncodeOptions.Webp(lossless = true))
        val redecoded = ImageDecoder.decode(encoded)
        assertEquals(original.size, redecoded.size)
        assertTrue(original.pixels.contentEquals(redecoded.pixels), "lossless WebP round-trips pixel-identical")

        // The synthetic alpha mire through lossless WebP keeps straight alpha.
        val mire = alphaMire()
        val mireEncoded = ImageEncoder.encode(mire, ImageFormat.WEBP, EncodeOptions.Webp(lossless = true))
        val mireRedecoded = ImageDecoder.decode(mireEncoded)
        assertTrue(mire.pixels.contentEquals(mireRedecoded.pixels), "lossless WebP keeps the alpha mire")
    }

    @Test
    fun jpegRoundTripPreservesDimensionsAndIsDeterministic() {
        // JPEG is lossy: the round-trip pins the dimensions, the opaque
        // alpha verdict, and byte determinism — not pixel equality.
        val original = ImageDecoder.decode(fixture("images/jpeg.20x20.jpeg"))
        val options = EncodeOptions.Jpeg(quality = 95, chromaSubsampling = ChromaSubsampling.S444)
        val encoded = ImageEncoder.encode(original, ImageFormat.JPEG, options)
        val redecoded = ImageDecoder.decode(encoded)
        assertEquals(original.size, redecoded.size)
        assertEquals(AlphaMode.OPAQUE, redecoded.alphaMode)
        assertTrue(encoded.contentEquals(ImageEncoder.encode(original, ImageFormat.JPEG, options)), "deterministic")
    }

    @Test
    fun webpLossyRoundTripPreservesDimensionsAndIsDeterministic() {
        val original = ImageDecoder.decode(fixture("images/webp.20x20.webp"))
        val encoded = ImageEncoder.encode(original, ImageFormat.WEBP, EncodeOptions.Webp(lossless = false, quality = 80))
        assertEquals(original.size, ImageDecoder.decode(encoded).size)
        assertTrue(encoded.contentEquals(ImageEncoder.encode(original, ImageFormat.WEBP, EncodeOptions.Webp(lossless = false, quality = 80))))
    }

    // ── the §6.6 #12 profile pass-through (decoded back end-to-end) ─────────

    private val iccBlob = ByteArray(32) { (0x40 + it).toByte() }

    @Test
    fun profilesPassThroughEndToEnd() {
        val mire = alphaMire()

        // PNG: ICC bytes as-is (an iCCP chunk), sRGB as the native chunk, untagged as nothing.
        // (the untagged baseline first)
        assertEquals(ColorProfile.Untagged, ImageDecoder.decode(ImageEncoder.encode(mire, ImageFormat.PNG)).colorProfile)
        val iccImage = Image(
            mire.size, mire.pixelFormat, mire.alphaMode, ColorProfile.Icc(iccBlob), mire.orientation, mire.isComplete, mire.pixels,
        )
        val pngProfile = assertIs<ColorProfile.Icc>(ImageDecoder.decode(ImageEncoder.encode(iccImage, ImageFormat.PNG)).colorProfile)
        assertTrue(iccBlob.contentEquals(pngProfile.bytes()), "the iCCP bytes survive as-is")

        val srgbImage = Image(
            mire.size, mire.pixelFormat, mire.alphaMode, ColorProfile.Srgb, mire.orientation, mire.isComplete, mire.pixels,
        )
        assertEquals(ColorProfile.Srgb, ImageDecoder.decode(ImageEncoder.encode(srgbImage, ImageFormat.PNG)).colorProfile)

        // JPEG: ICC as APP2 markers (bytes as-is); an sRGB intent is the plain
        // JFIF stream (no profile blob) so it decodes Untagged.
        val jpegProfile = assertIs<ColorProfile.Icc>(ImageDecoder.decode(ImageEncoder.encode(iccImage, ImageFormat.JPEG)).colorProfile)
        assertTrue(iccBlob.contentEquals(jpegProfile.bytes()), "the APP2 bytes survive as-is")
        assertEquals(ColorProfile.Untagged, ImageDecoder.decode(ImageEncoder.encode(srgbImage, ImageFormat.JPEG)).colorProfile)

        // WebP: ICC as the container's ICCP chunk; WebP has no sRGB chunk, so
        // an sRGB intent encodes like untagged (documented in kodec.h).
        val webpProfile = assertIs<ColorProfile.Icc>(
            ImageDecoder.decode(ImageEncoder.encode(iccImage, ImageFormat.WEBP, EncodeOptions.Webp(lossless = true))).colorProfile,
        )
        assertTrue(iccBlob.contentEquals(webpProfile.bytes()), "the ICCP bytes survive as-is")
        assertEquals(
            ColorProfile.Untagged,
            ImageDecoder.decode(ImageEncoder.encode(srgbImage, ImageFormat.WEBP, EncodeOptions.Webp(lossless = true))).colorProfile,
        )
    }

    // ── the JPEG alpha policies ─────────────────────────────────────────────

    @Test
    fun alphaCompositeOverBlack() {
        // A uniform (100, 150, 200, 128) image flattened over black: each
        // channel scales by a/255 with the §6.6 #2 rounding (c*a+127)/255 —
        // (100*128+127)/255 = 50, (150*128+127)/255 = 75, (200*128+127)/255 = 100.
        val size = ImageSize(8, 8)
        val image = Image(size, PixelFormat.RGBA_8888, AlphaMode.UNPREMULTIPLIED, ColorProfile.Untagged, ExifOrientation.NORMAL, isComplete = true)
        for (i in 0 until size.width * size.height * 4 step 4) {
            image.pixels[i] = 100.toByte(); image.pixels[i + 1] = 150.toByte()
            image.pixels[i + 2] = 200.toByte(); image.pixels[i + 3] = 128.toByte()
        }
        val encoded = ImageEncoder.encode(image, ImageFormat.JPEG, EncodeOptions.Jpeg(quality = 100, alpha = JpegAlpha.COMPOSITE_ON_BLACK))
        val redecoded = ImageDecoder.decode(encoded)
        assertEquals(AlphaMode.OPAQUE, redecoded.alphaMode, "the flatten removes the alpha channel")
        val expected = intArrayOf((100 * 128 + 127) / 255, (150 * 128 + 127) / 255, (200 * 128 + 127) / 255)
        // A uniform image through quality 100 re-decodes within ±2 of the
        // flatten targets (the lossy DC quantization is the only deviation).
        for (i in 0 until size.width * size.height * 4 step 4) {
            for (c in 0..2) {
                val actual = redecoded.pixels[i + c].toInt() and 0xFF
                assertTrue(kotlin.math.abs(actual - expected[c]) <= 2, "channel $c: $actual vs ${expected[c]}")
            }
        }
    }

    @Test
    fun alphaRefuseRefusesAlphaAndEncodesOpaque() {
        val mire = alphaMire()
        val thrown = assertFailsWith<ImageEncodingException> {
            ImageEncoder.encode(mire, ImageFormat.JPEG, EncodeOptions.Jpeg(alpha = JpegAlpha.REFUSE))
        }
        assertEquals(EncodeError.UNSUPPORTED_INPUT, thrown.reason, "the sticky refusal surfaces as UNSUPPORTED_INPUT")
        assertTrue("refused" in thrown.message!! || "refus" in thrown.message!!, "the message names the refusal")

        // An OPAQUE image under REFUSE encodes normally (has_alpha = 0).
        val opaque = Image(mire.size, mire.pixelFormat, AlphaMode.OPAQUE, ColorProfile.Untagged, mire.orientation, mire.isComplete, mire.pixels)
        val bytes = ImageEncoder.encode(opaque, ImageFormat.JPEG, EncodeOptions.Jpeg(alpha = JpegAlpha.REFUSE))
        assertEquals(0xFF.toByte(), bytes[0])
    }

    // ── the BGRA staging swap ───────────────────────────────────────────────

    @Test
    fun bgraRowsAreSwappedToRgbaForTheNativeSession() {
        val size = ImageSize(4, 4)
        val buffer = ImageBuffer(size, PixelFormat.BGRA_8888, AlphaMode.OPAQUE)
        for (i in 0 until size.width * size.height * 4 step 4) {
            buffer.pixels[i] = 10.toByte(); buffer.pixels[i + 1] = 20.toByte()
            buffer.pixels[i + 2] = 30.toByte(); buffer.pixels[i + 3] = 255.toByte()
        }
        val viaSink = Buffer()
        ImageEncoder.encode(buffer, ImageFormat.PNG, viaSink, EncodeOptions.Png())
        val pngBytes = ByteArray(64 * 1024)
        val pngRead = viaSink.readAtMostTo(pngBytes)
        val redecoded = ImageDecoder.decode(pngBytes.copyOf(pngRead))
        for (i in 0 until size.width * size.height * 4 step 4) {
            assertEquals(30, redecoded.pixels[i].toInt() and 0xFF, "red came from BGRA's slot 2")
            assertEquals(20, redecoded.pixels[i + 1].toInt() and 0xFF)
            assertEquals(10, redecoded.pixels[i + 2].toInt() and 0xFF, "blue came from BGRA's slot 0")
        }
    }

    // ── the sink discipline ─────────────────────────────────────────────────

    /** A sink that records close()/flush() and swallows nothing. */
    private class RecordingSink : kotlinx.io.RawSink {
        val received = mutableListOf<Int>()
        var closed = false
        var flushed = false
        override fun write(source: kotlinx.io.Buffer, byteCount: Long) {
            val chunk = ByteArray(byteCount.toInt())
            val read = source.readAtMostTo(chunk)
            assertEquals(byteCount.toInt(), read, "the driver hands exactly byteCount bytes")
            received.add(read)
        }
        override fun flush() {
            flushed = true
        }
        override fun close() {
            closed = true
        }
    }

    /** A sink whose write always fails (the caller's stream error). */
    private class FailingSink : kotlinx.io.RawSink {
        override fun write(source: kotlinx.io.Buffer, byteCount: Long) {
            throw java.io.IOException("boom")
        }
        override fun flush() {}
        override fun close() {}
    }

    @Test
    fun sinkIsNeverClosedAndErrorsPropagateUnwrapped() {
        val mire = alphaMire()
        val sink = RecordingSink()
        ImageEncoder.encode(mire, ImageFormat.PNG, sink, EncodeOptions.Png())
        assertTrue(sink.received.sum() > 0, "bytes reached the sink")
        assertTrue(sink.flushed, "the §6.5 flush contract: written, then flushed")
        assertFalse(sink.closed, "kodec never closes the caller's sink")

        val failing = FailingSink()
        val thrown = assertFailsWith<java.io.IOException> {
            ImageEncoder.encode(mire, ImageFormat.PNG, failing, EncodeOptions.Png())
        }
        assertEquals("boom", thrown.message, "the sink's error propagates unwrapped")
    }

    // ── the session lifetime ────────────────────────────────────────────────

    @Test
    fun sessionIsDoubleCloseSafeAndDeadAfterClose() {
        KodecLibrary.ensureLoaded()
        val session = KodecEncoderSession.open(
            ImageFormat.PNG, 4, 4, hasAlpha = false, profile = ColorProfile.Untagged, options = EncodeOptions.Png(),
        )
        val rows = ByteArray(4 * 16) { 0x7F } // 4 whole rows of a 4-px-wide image
        assertEquals(Status.InfoReady, session.writeRows(rows, 0, rows.size, 4 * 4, 4))
        session.close()
        session.close() // the second close is a no-op
        assertFailsWith<IllegalStateException> { session.writeRows(rows, 0, rows.size, 4 * 4, 4) }
        assertFailsWith<IllegalStateException> { session.finish() }
    }

    // ── the status-mapping pins ─────────────────────────────────────────────

    @Test
    fun invalidOptionsMapsToStatusInvalidOptions() {
        // The bindings gained KDC_INVALID_OPTIONS with the encoder contract;
        // the internal mapping carries it exhaustively (defense in depth:
        // the facade rejects before the session, so this is a pin, not a
        // live path).
        assertEquals(Status.InvalidOptions, statusOf(kdc_status.KDC_INVALID_OPTIONS))
    }

    @Test
    fun failureMapsEveryStatusToItsSurface() {
        // The exhaustive mapping table: the three mapped reasons plus the
        // please-report catch-all. The live OOM/limits latch is injected by
        // the native fault sweep (kodec-native's C++ fault matrix); JVM-side
        // injection is not reachable (the fault variant still exports no
        // encoder kdc_* — the encoder fault sites are build-time renames in
        // the test-only fault core, swept there, not exported surface), so
        // the mapping function is the pin.
        for (status in Status.entries) {
            val thrown = assertFailsWith<RuntimeException> { KodecEncoder.failure(status, "probe") }
            when (status) {
                Status.InvalidOptions -> {
                    assertIs<ImageEncodingException>(thrown)
                    assertEquals(EncodeError.INVALID_OPTIONS, thrown.reason)
                }
                Status.Unsupported, Status.Limit -> {
                    assertIs<ImageEncodingException>(thrown)
                    assertEquals(EncodeError.UNSUPPORTED_INPUT, thrown.reason)
                }
                Status.OutOfMemory -> {
                    assertIs<ImageEncodingException>(thrown)
                    assertEquals(EncodeError.OUT_OF_MEMORY, thrown.reason)
                    assertTrue(thrown.cause is OutOfMemoryError, "the OOM cause is inspectable: ${thrown.cause}")
                }
                else -> {
                    assertEquals(KodecException::class, thrown::class, "the exact catch-all type for $status")
                    assertTrue("please report" in thrown.message!!, "the catch-all names itself: ${thrown.message}")
                }
            }
        }
    }

    // ── the bounded native footprint (B1's structural proof) ────────────────

    @Test
    fun arenaFootprintIsBoundedByTheBlockNotTheImage() {
        // A 2000×2000 opaque image (15.6 MB of pixels → 63 pushes of ≤ 256 KiB):
        // the arena's total allocations stay O(block) — the first push sizes the
        // staging, every later push reuses it (zero allocations in steady state),
        // so the native copy is bounded while the encode runs, not a second
        // O(image) copy.
        val width = 2000
        val height = 2000
        val stride = width * 4
        val session = KodecEncoderSession.open(
            ImageFormat.PNG, width, height, hasAlpha = false,
            profile = ColorProfile.Untagged, options = EncodeOptions.Png(),
        )
        try {
            val rowsPerBlock = maxOf(1, KodecEncoderSession.WRITE_BLOCK_BYTES / stride)
            val rows = ByteArray(rowsPerBlock * stride)
            var pushed = 0
            var row = 0
            var baseline = -1L
            while (row < height) {
                val count = minOf(rowsPerBlock, height - row) * stride
                assertEquals(Status.InfoReady, session.writeRows(rows, 0, count, stride, count / stride))
                row += count / stride
                pushed++
                if (pushed == 1) {
                    // The first push sizes the staging: the footprint is now final, and
                    // the baseline is captured HERE (inside the first-push branch — the
                    // T5 fix-round rider; a capture after the loop could mask a
                    // steady-state allocation).
                    assertTrue(session.arenaAllocatedBytes() < 512 * 1024, "the block bound: ${session.arenaAllocatedBytes()}")
                    baseline = session.arenaAllocatedBytes()
                } else {
                    assertEquals(baseline, session.arenaAllocatedBytes(), "push #$pushed must not allocate")
                }
            }
            assertEquals(Status.FrameDone, session.finish())
            // Drain through a large-capacity read (the M1 guard: bounded asks loop).
            val drained = ByteArray(64 * 1024 * 1024 / 4)
            var total = 0L
            while (true) {
                val pulled = session.read(drained, 0, drained.size)
                total += requireNotNull(pulled.value)
                if (pulled.status != Status.InfoReady) break
            }
            assertEquals(baseline, session.arenaAllocatedBytes(), "no allocation after the first push (the O(block) proof)")
            assertTrue(total > 0, "the stream drained")
            assertTrue(total < 4 * width * height, "the encoded stream is smaller than the pixels")
        } finally {
            session.close()
        }
    }

    @Test
    fun largeCapacityReadPullsExactlyTheStream() {
        // The reviewer's overrun probe shape: a 400 000-byte capacity against the
        // 65 536-byte staging must produce EXACTLY the facade's stream — the read
        // loops in staging-bounded asks, never more per native call.
        val width = 300
        val height = 300
        val stride = width * 4
        val pixels = ByteArray(stride * height) { (it % 251).toByte() }
        val image = Image(
            ImageSize(width, height), PixelFormat.RGBA_8888, AlphaMode.OPAQUE,
            ColorProfile.Untagged, ExifOrientation.NORMAL, true, pixels,
        )
        val facadeBytes = ImageEncoder.encode(image, ImageFormat.PNG)

        val session = KodecEncoderSession.open(
            ImageFormat.PNG, width, height, hasAlpha = false,
            profile = ColorProfile.Untagged, options = EncodeOptions.Png(),
        )
        try {
            val rowsPerBlock = maxOf(1, KodecEncoderSession.WRITE_BLOCK_BYTES / stride)
            var row = 0
            while (row < height) {
                val rows = minOf(rowsPerBlock, height - row)
                assertEquals(Status.InfoReady, session.writeRows(pixels, row * stride, rows * stride, stride, rows))
                row += rows
            }
            assertEquals(Status.FrameDone, session.finish())
            val dst = ByteArray(400_000)
            val pulled = session.read(dst, 0, dst.size)
            assertEquals(Status.FrameDone, pulled.status, "one large pull drains the whole stream")
            val written = requireNotNull(pulled.value)
            assertEquals(facadeBytes.size, written, "exactly the facade's byte count")
            assertTrue(facadeBytes.contentEquals(dst.copyOf(written)), "exactly the facade's bytes")
        } finally {
            session.close()
        }
    }

    // ── the projection pins (M4) ────────────────────────────────────────────

    @Test
    fun optionsProjectionPinnedPerFormat() {
        // PNG: the level as-is, the filter's explicit codes (ADAPTIVE is 6,
        // the library's default heuristic — not 5, the explicit all-filters).
        assertTrue(
            KodecEncoderSession.projectOptions(ImageFormat.PNG, EncodeOptions.Png(compressionLevel = 0, filter = PngFilter.NONE))
                .contentEquals(intArrayOf(0, 0)),
        )
        assertTrue(
            KodecEncoderSession.projectOptions(ImageFormat.PNG, EncodeOptions.Png(filter = PngFilter.SUB))
                .contentEquals(intArrayOf(6, 1)),
        )
        assertTrue(
            KodecEncoderSession.projectOptions(ImageFormat.PNG, EncodeOptions.Png(filter = PngFilter.UP))
                .contentEquals(intArrayOf(6, 2)),
        )
        assertTrue(
            KodecEncoderSession.projectOptions(ImageFormat.PNG, EncodeOptions.Png(filter = PngFilter.AVERAGE))
                .contentEquals(intArrayOf(6, 3)),
        )
        assertTrue(
            KodecEncoderSession.projectOptions(ImageFormat.PNG, EncodeOptions.Png(filter = PngFilter.PAETH))
                .contentEquals(intArrayOf(6, 4)),
        )
        assertTrue(
            KodecEncoderSession.projectOptions(ImageFormat.PNG, EncodeOptions.Png(filter = PngFilter.ADAPTIVE))
                .contentEquals(intArrayOf(6, 6)),
        )

        // JPEG: the chroma codes are the explicit mapping (a reordered enum
        // must not silently flip 422/440), progressive and the alpha policy.
        for ((sub, code) in listOf(
            ChromaSubsampling.S444 to 0, ChromaSubsampling.S422 to 1, ChromaSubsampling.S420 to 2,
            ChromaSubsampling.S440 to 3, ChromaSubsampling.S411 to 4, ChromaSubsampling.S410 to 5,
        )) {
            assertTrue(
                KodecEncoderSession.projectOptions(
                    ImageFormat.JPEG,
                    EncodeOptions.Jpeg(quality = 50, chromaSubsampling = sub, progressive = true, alpha = JpegAlpha.REFUSE),
                ).contentEquals(intArrayOf(50, code, 1, 1)),
                "$sub must project to $code",
            )
        }
        assertTrue(
            KodecEncoderSession.projectOptions(
                ImageFormat.JPEG, EncodeOptions.Jpeg(quality = 90, alpha = JpegAlpha.COMPOSITE_ON_BLACK),
            ).contentEquals(intArrayOf(90, 2, 0, 0)),
        )

        // WebP: the lossless flag and the quality.
        assertTrue(
            KodecEncoderSession.projectOptions(ImageFormat.WEBP, EncodeOptions.Webp(lossless = true, quality = 0))
                .contentEquals(intArrayOf(1, 0)),
        )
        assertTrue(
            KodecEncoderSession.projectOptions(ImageFormat.WEBP, EncodeOptions.Webp(lossless = false, quality = 80))
                .contentEquals(intArrayOf(0, 80)),
        )
    }

    // ── the empty-profile refusal (M5) ──────────────────────────────────────

    @Test
    fun emptyIccProfileIsRefusedNotReinterpreted() {
        val mire = alphaMire()
        val empty = Image(
            mire.size, mire.pixelFormat, mire.alphaMode, ColorProfile.Icc(ByteArray(0)), mire.orientation, mire.isComplete, mire.pixels,
        )
        val thrown = assertFailsWith<ImageEncodingException> { ImageEncoder.encode(empty, ImageFormat.PNG) }
        assertEquals(EncodeError.UNSUPPORTED_INPUT, thrown.reason)
        assertTrue("no bytes" in thrown.message!!, "the message names the empty profile: ${thrown.message}")
        assertEquals(
            EncodeError.UNSUPPORTED_INPUT,
            assertFailsWith<ImageEncodingException> { ImageEncoder.encode(empty, ImageFormat.JPEG, Buffer()) }.reason,
        )
    }

    // ── the ordering observable: invalid options never open a session ───────

    @Test
    fun nullAtNewSurfacesAsInternalNamingTheRequest() {
        // The §6.5 amendment: the session allocation's NULL (unreachable in practice —
        // an allocation failure only) surfaces as INTERNAL, not a bare
        // IllegalStateException, and the message names the request state.
        val thrown = assertFailsWith<ImageEncodingException> {
            KodecEncoderSession.newReturnedNull(
                ImageFormat.PNG, 64, 64, hasAlpha = true, profileSize = 488L,
            )
        }
        assertEquals(EncodeError.INTERNAL, thrown.reason)
        assertTrue("returned NULL" in thrown.message!!, "the message names the failure: ${thrown.message}")
        assertTrue("64x64" in thrown.message!! && "has_alpha=1" in thrown.message!!, "the request state: ${thrown.message}")
    }

    @Test
    fun invalidOptionsNeverCreateANativeSession() {
        val mire = alphaMire()
        val before = KodecEncoderSession.sessionsOpened.get()
        assertFailsWith<ImageEncodingException> { ImageEncoder.encode(mire, ImageFormat.PNG, EncodeOptions.Png(compressionLevel = -1)) }
        assertFailsWith<ImageEncodingException> { ImageEncoder.encode(mire, ImageFormat.JPEG, Buffer(), EncodeOptions.Jpeg(quality = 101)) }
        assertEquals(before, KodecEncoderSession.sessionsOpened.get(), "no native session for an invalid request")
        ImageEncoder.encode(mire, ImageFormat.PNG)
        assertEquals(before + 1, KodecEncoderSession.sessionsOpened.get(), "a valid request opens exactly one session")
    }
}
