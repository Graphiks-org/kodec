package org.graphiks.kodec

import kotlinx.io.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The public encoding surface (design §6.5 « Encodage », nominal): the
 * capability tables, the §6.5 defaults, the pure validation matrix (every
 * documented boundary), the wrong-options-class pairing rule with its
 * truthful diagnostics, and the ordering pin — the pure validation runs
 * BEFORE any native session work, on every entry point, while valid requests
 * produce real encoded bytes (deterministic across runs).
 */
class EncodeOptionsValidationTest {

    private fun png(level: Int) = EncodeOptions.Png(compressionLevel = level)
    private fun jpeg(quality: Int) = EncodeOptions.Jpeg(quality = quality)
    private fun webp(quality: Int) = EncodeOptions.Webp(quality = quality)

    /** A 4×4 opaque image (the §6.5-shaped internal construction). */
    private fun image() = Image(
        ImageSize(4, 4),
        PixelFormat.RGBA_8888,
        AlphaMode.OPAQUE,
        ColorProfile.Untagged,
        ExifOrientation.NORMAL,
        isComplete = true,
    )

    /** The pure validation as a throwing call: asserts INVALID_OPTIONS. */
    private fun assertInvalid(body: () -> Unit) {
        val thrown = assertFailsWith<ImageEncodingException> { body() }
        assertEquals(EncodeError.INVALID_OPTIONS, thrown.reason)
    }

    // ── the capability tables ───────────────────────────────────────────────

    @Test
    fun canEncodeTables() {
        for (format in listOf(ImageFormat.PNG, ImageFormat.JPEG, ImageFormat.WEBP)) {
            assertTrue(ImageEncoder.canEncode(format), "$format must encode")
            assertTrue(format.canEncode, "$format must report canEncode")
        }
        for (format in listOf(ImageFormat.GIF, ImageFormat.BMP, ImageFormat.ICO, ImageFormat.WBMP)) {
            assertFalse(ImageEncoder.canEncode(format), "$format must not encode")
            assertFalse(format.canEncode, "$format must report canEncode = false")
        }
    }

    // ── the §6.5 defaults (plain classes: asserted property-wise) ───────────

    @Test
    fun defaultOptionsMatchDesign65() {
        val pngOptions = assertIs<EncodeOptions.Png>(ImageEncoder.defaultOptions(ImageFormat.PNG))
        assertEquals(6, pngOptions.compressionLevel)
        assertEquals(PngFilter.ADAPTIVE, pngOptions.filter)

        val jpegOptions = assertIs<EncodeOptions.Jpeg>(ImageEncoder.defaultOptions(ImageFormat.JPEG))
        assertEquals(90, jpegOptions.quality)
        assertEquals(ChromaSubsampling.S420, jpegOptions.chromaSubsampling)
        assertEquals(false, jpegOptions.progressive)
        assertEquals(JpegAlpha.COMPOSITE_ON_BLACK, jpegOptions.alpha)

        val webpOptions = assertIs<EncodeOptions.Webp>(ImageEncoder.defaultOptions(ImageFormat.WEBP))
        assertEquals(false, webpOptions.lossless)
        assertEquals(80, webpOptions.quality)

        // A format without an encoder has no defaults: defaultOptions answers
        // UNSUPPORTED_FORMAT (the same reason encode(image, GIF) reports).
        for (format in listOf(ImageFormat.GIF, ImageFormat.BMP, ImageFormat.ICO, ImageFormat.WBMP)) {
            val thrown = assertFailsWith<ImageEncodingException> { ImageEncoder.defaultOptions(format) }
            assertEquals(EncodeError.UNSUPPORTED_FORMAT, thrown.reason)
            assertTrue("has no encoder" in thrown.message!!, "the message names the capability gap")
        }
    }

    // ── the pure validation: every documented boundary ──────────────────────

    @Test
    fun pngCompressionBoundaries() {
        // 0 (store), 1, 9 valid; -1 and 10 INVALID_OPTIONS.
        assertTrue(ImageEncoder.validOptions(ImageFormat.PNG, png(0)))
        assertTrue(ImageEncoder.validOptions(ImageFormat.PNG, png(1)))
        assertTrue(ImageEncoder.validOptions(ImageFormat.PNG, png(9)))
        assertFalse(ImageEncoder.validOptions(ImageFormat.PNG, png(-1)))
        assertFalse(ImageEncoder.validOptions(ImageFormat.PNG, png(10)))
        assertInvalid { ImageEncoder.validate(ImageFormat.PNG, png(-1)) }
        assertInvalid { ImageEncoder.validate(ImageFormat.PNG, png(10)) }
    }

    @Test
    fun jpegQualityBoundaries() {
        // kodec's range: 0..100 (libjpeg's scale; 0 is the scale's floor —
        // libjpeg clamps it to its own worst-quality rung internally).
        assertTrue(ImageEncoder.validOptions(ImageFormat.JPEG, jpeg(0)))
        assertTrue(ImageEncoder.validOptions(ImageFormat.JPEG, jpeg(1)))
        assertTrue(ImageEncoder.validOptions(ImageFormat.JPEG, jpeg(100)))
        assertFalse(ImageEncoder.validOptions(ImageFormat.JPEG, jpeg(-1)))
        assertFalse(ImageEncoder.validOptions(ImageFormat.JPEG, jpeg(101)))
        assertInvalid { ImageEncoder.validate(ImageFormat.JPEG, jpeg(-1)) }
        assertInvalid { ImageEncoder.validate(ImageFormat.JPEG, jpeg(101)) }
    }

    @Test
    fun jpegQualityZeroAccepted() {
        // The floor quality encodes for real — a JPEG stream (SOI), not a
        // validation refusal: the wire and the facade share the 0..100 range.
        val bytes = ImageEncoder.encode(image(), ImageFormat.JPEG, jpeg(0))
        assertTrue(
            bytes.size > 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte(),
            "a real JPEG stream at quality 0: ${bytes.toList().take(4)}",
        )
    }

    @Test
    fun jpegFlagsAndSubsamplingAreAlwaysValid() {
        // Any enum value is in range (§6.5: the enum IS the domain).
        for (sub in ChromaSubsampling.entries) {
            assertTrue(ImageEncoder.validOptions(ImageFormat.JPEG, EncodeOptions.Jpeg(chromaSubsampling = sub)))
        }
        assertTrue(ImageEncoder.validOptions(ImageFormat.JPEG, EncodeOptions.Jpeg(progressive = true)))
        assertTrue(ImageEncoder.validOptions(ImageFormat.JPEG, EncodeOptions.Jpeg(alpha = JpegAlpha.REFUSE)))
    }

    @Test
    fun webpQualityBoundaries() {
        // 0..100 inclusive (lossy: the quality scale; lossless: no pixel effect).
        assertTrue(ImageEncoder.validOptions(ImageFormat.WEBP, webp(0)))
        assertTrue(ImageEncoder.validOptions(ImageFormat.WEBP, webp(100)))
        assertFalse(ImageEncoder.validOptions(ImageFormat.WEBP, webp(-1)))
        assertFalse(ImageEncoder.validOptions(ImageFormat.WEBP, webp(101)))
        assertInvalid { ImageEncoder.validate(ImageFormat.WEBP, webp(-1)) }
        assertInvalid { ImageEncoder.validate(ImageFormat.WEBP, webp(101)) }
    }

    // ── the options-class pairing (§6.5: « doit convenir au format ») ───────

    @Test
    fun wrongOptionsClassPairingIsInvalidOptions() {
        assertFalse(ImageEncoder.validOptions(ImageFormat.PNG, jpeg(90)))
        assertFalse(ImageEncoder.validOptions(ImageFormat.JPEG, webp(80)))
        assertFalse(ImageEncoder.validOptions(ImageFormat.WEBP, png(6)))
        assertInvalid { ImageEncoder.validate(ImageFormat.PNG, jpeg(90)) }
        assertInvalid { ImageEncoder.validate(ImageFormat.JPEG, webp(80)) }
        assertInvalid { ImageEncoder.validate(ImageFormat.WEBP, png(6)) }
    }

    @Test
    fun pairingMessagesNameTheClassAndFormatWithoutFalseRangeLines() {
        // Every wrong-class pairing must produce a truthful message: it names
        // the pairing; it must NOT print a range line for a value that is not
        // out of range (the review's false-diagnostic finding).
        for ((format, options) in mapOf(
            ImageFormat.PNG to jpeg(90),
            ImageFormat.JPEG to webp(80),
            ImageFormat.WEBP to png(6),
        )) {
            val thrown = assertFailsWith<ImageEncodingException> { ImageEncoder.validate(format, options) }
            assertEquals(EncodeError.INVALID_OPTIONS, thrown.reason)
            assertTrue(
                "do not apply to $format" in thrown.message!!,
                "the message names the pairing: ${thrown.message}",
            )
            assertFalse(
                "out of range" in thrown.message!!,
                "no false range line: ${thrown.message}",
            )
        }
    }

    @Test
    fun nonEncodableFormatAnswersUnsupportedFormatWithOrWithoutOptions() {
        // Capability first: a format without an encoder answers
        // UNSUPPORTED_FORMAT whether options are defaulted or explicit — and
        // never folds into an options-defect message.
        for (format in listOf(ImageFormat.GIF, ImageFormat.BMP, ImageFormat.ICO, ImageFormat.WBMP)) {
            val thrown = assertFailsWith<ImageEncodingException> { ImageEncoder.validate(format, png(6)) }
            assertEquals(EncodeError.UNSUPPORTED_FORMAT, thrown.reason)
            assertTrue("has no encoder" in thrown.message!!, "${thrown.message}")
            assertFalse("out of range" in thrown.message!!, "no range line for a capability answer")

            val defaulted = assertFailsWith<ImageEncodingException> { ImageEncoder.encode(image(), format) }
            assertEquals(EncodeError.UNSUPPORTED_FORMAT, defaulted.reason)
            assertEquals(thrown.message, defaulted.message, "one capability answer on both paths")
        }
    }

    // ── the ordering pin: validation runs before the encode work ────────────

    /** The PNG file magic (the first bytes of any real PNG encode). */
    private fun isPngMagic(bytes: ByteArray) = bytes.size >= 4 &&
        bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
        bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()

    /** A wrong-CLASS pairing is the facade-distinguishing refusal: the pure
     *  validation answers INVALID_OPTIONS naming the pairing, while a request
     *  that had reached the native session would surface as a plain
     *  KodecException (please report). So the pairing assertions prove the
     *  facade validated — no native contact. (The out-of-range sibling is
     *  pinned session-side by the sessionsOpened counter test.) */
    private fun assertFacadeValidated(body: () -> Unit) {
        val thrown = assertFailsWith<ImageEncodingException> { body() }
        assertEquals(EncodeError.INVALID_OPTIONS, thrown.reason)
        assertTrue("do not apply to" in thrown.message!!, "the facade's pairing message: ${thrown.message}")
    }

    @Test
    fun encodeSurfacesValidateBeforeTheNativeSession() {
        // All three entry points run the pure validation BEFORE any native
        // session work: an invalid request surfaces the facade's own refusal
        // (a wrong-class pairing cannot come from the native), a valid request
        // produces real encoded bytes, deterministic across two runs.
        val img = image()

        // 1. the ByteArray-returning overload.
        assertFacadeValidated { ImageEncoder.encode(img, ImageFormat.PNG, EncodeOptions.Jpeg(quality = 90)) }
        val first = ImageEncoder.encode(img, ImageFormat.PNG, png(6))
        assertTrue(isPngMagic(first), "real bytes: ${first.toList().take(4)}")
        val second = ImageEncoder.encode(img, ImageFormat.PNG, png(6))
        assertTrue(first.contentEquals(second), "the PNG encode is deterministic")

        // 2. the image → sink overload.
        assertFacadeValidated { ImageEncoder.encode(img, ImageFormat.JPEG, Buffer(), webp(80)) }
        val jpegSinkA = Buffer()
        ImageEncoder.encode(img, ImageFormat.JPEG, jpegSinkA, jpeg(90))
        val jpegSinkB = Buffer()
        ImageEncoder.encode(img, ImageFormat.JPEG, jpegSinkB, jpeg(90))
        val jpegA = ByteArray(1024).also { jpegSinkA.readAtMostTo(it) }
        val jpegB = ByteArray(1024).also { jpegSinkB.readAtMostTo(it) }
        assertTrue(jpegA[0] == 0xFF.toByte() && jpegA[1] == 0xD8.toByte(), "a real JPEG stream (SOI)")
        assertTrue(jpegA.contentEquals(jpegB), "the JPEG sink encode is deterministic")

        // 3. the buffer → sink overload.
        assertFacadeValidated { ImageEncoder.encode(ImageBuffer(ImageSize(4, 4)), ImageFormat.WEBP, Buffer(), png(6)) }
        val webpSinkA = Buffer()
        ImageEncoder.encode(ImageBuffer(ImageSize(4, 4)), ImageFormat.WEBP, webpSinkA, webp(80))
        val webpSinkB = Buffer()
        ImageEncoder.encode(ImageBuffer(ImageSize(4, 4)), ImageFormat.WEBP, webpSinkB, webp(80))
        val webpA = ByteArray(1024).also { webpSinkA.readAtMostTo(it) }
        val webpB = ByteArray(1024).also { webpSinkB.readAtMostTo(it) }
        assertEquals("RIFF", String(webpA, 0, 4))
        assertEquals("WEBP", String(webpA, 8, 4))
        assertTrue(webpA.contentEquals(webpB), "the WebP sink encode is deterministic")
    }
}
