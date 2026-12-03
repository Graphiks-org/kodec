package org.graphiks.kodec

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Task 4 — the public encoding surface (design §6.5 « Encodage », nominal):
 * the capability tables, the §6.5 defaults, the pure validation matrix
 * (every documented boundary) and the wrong-options-class pairing rule.
 * The JVM encode actuals are the T5 wiring point (this task's encode calls
 * throw UNSUPPORTED_FORMAT after running the pure validation).
 */
class EncodeOptionsValidationTest {

    private fun png(level: Int) = EncodeOptions.Png(compressionLevel = level)
    private fun jpeg(quality: Int) = EncodeOptions.Jpeg(quality = quality)
    private fun webp(quality: Int) = EncodeOptions.Webp(quality = quality)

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
            assertFalse(ImageEncoder.canEncode(format), "$format must not encode yet")
            assertFalse(format.canEncode, "$format must report canEncode = false")
        }
    }

    // ── the §6.5 defaults ───────────────────────────────────────────────────

    @Test
    fun defaultOptionsMatchDesign65() {
        assertEquals(EncodeOptions.Png(compressionLevel = 6, filter = PngFilter.ADAPTIVE),
            ImageEncoder.defaultOptions(ImageFormat.PNG))
        assertEquals(EncodeOptions.Jpeg(quality = 90, chromaSubsampling = ChromaSubsampling.S420,
            progressive = false, alpha = JpegAlpha.COMPOSITE_ON_BLACK),
            ImageEncoder.defaultOptions(ImageFormat.JPEG))
        assertEquals(EncodeOptions.Webp(lossless = false, quality = 80),
            ImageEncoder.defaultOptions(ImageFormat.WEBP))
        // The non-encodable formats carry no defaults.
        assertNull(ImageEncoder.defaultOptions(ImageFormat.GIF))
        assertNull(ImageEncoder.defaultOptions(ImageFormat.BMP))
        assertNull(ImageEncoder.defaultOptions(ImageFormat.ICO))
        assertNull(ImageEncoder.defaultOptions(ImageFormat.WBMP))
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
        // kodec's wire range: 1..100 (libjpeg itself clamps 0 to 1; kodec
        // rejects 0 so the range is explicit and the surface mirrors it).
        assertTrue(ImageEncoder.validOptions(ImageFormat.JPEG, jpeg(1)))
        assertTrue(ImageEncoder.validOptions(ImageFormat.JPEG, jpeg(100)))
        assertFalse(ImageEncoder.validOptions(ImageFormat.JPEG, jpeg(0)))
        assertFalse(ImageEncoder.validOptions(ImageFormat.JPEG, jpeg(101)))
        assertInvalid { ImageEncoder.validate(ImageFormat.JPEG, jpeg(0)) }
        assertInvalid { ImageEncoder.validate(ImageFormat.JPEG, jpeg(101)) }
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

    // ── the encode entry points validate before the hook ────────────────────

    @Test
    fun encodeSurfacesValidateBeforeThePlaceholder() {
        // The JVM actuals run the pure validation BEFORE the encode hook: an
        // out-of-range request surfaces INVALID_OPTIONS (not the T5
        // placeholder's UNSUPPORTED_FORMAT).
        val image = Image(
            ImageSize(4, 4),
            PixelFormat.RGBA_8888,
            AlphaMode.OPAQUE,
            ColorProfile.Untagged,
            ExifOrientation.NORMAL,
            isComplete = true,
        )
        val thrown = assertFailsWith<ImageEncodingException> {
            ImageEncoder.encode(image, ImageFormat.PNG, png(-1))
        }
        assertEquals(EncodeError.INVALID_OPTIONS, thrown.reason)
    }
}
