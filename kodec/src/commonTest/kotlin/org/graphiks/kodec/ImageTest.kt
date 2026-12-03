package org.graphiks.kodec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Pure-transform tests over a synthetic 3x2 mire whose pixel alphas cover
 * 0 / 128 / 255. Every expected byte array is hand-computed from the
 * documented integer rules and the EXIF per-value semantics, not derived from
 * the implementation.
 */
class ImageTest {

    // ── Fixtures ─────────────────────────────────────────────────────────────

    /**
     * 3x2 RGBA mire, row-major, alpha covering the whole 8-bit range. As
     * premultiplied data every channel respects `c <= a`:
     *
     * ```
     *  P0 (10,20,30,255)   P1 (40,50,60,128)  P2 (70,80,90,0)
     *  P3 (100,110,120,255) P4 (64,70,75,128)  P5 (160,170,180,0)
     * ```
     */
    private fun mire(): Image = ImageBuffer(ImageSize(3, 2)).toImage().let { image ->
        val rows = listOf(
            listOf(10, 20, 30, 255),
            listOf(40, 50, 60, 128),
            listOf(70, 80, 90, 0),
            listOf(100, 110, 120, 255),
            listOf(64, 70, 75, 128),
            listOf(160, 170, 180, 0),
        )
        rows.forEachIndexed { pixelIndex, channels ->
            channels.forEachIndexed { channel, value ->
                image.pixels[pixelIndex * 4 + channel] = value.toByte()
            }
        }
        image
    }

    /** An opaque 3x2 image with one distinct RGB value per pixel (P_i = (30i+1, 30i+2, 30i+3)). */
    private fun indexedMire(): Image = ImageBuffer(ImageSize(3, 2)).toImage().let { image ->
        for (i in 0 until 6) {
            image.pixels[i * 4 + 0] = (30 * i + 1).toByte()
            image.pixels[i * 4 + 1] = (30 * i + 2).toByte()
            image.pixels[i * 4 + 2] = (30 * i + 3).toByte()
            image.pixels[i * 4 + 3] = 255.toByte()
        }
        image
    }

    private fun pixelsOf(image: Image): ByteArray = image.pixels.copyOf()

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    // ── ImageFormat capability table (covers the T1-deferred truth tables) ──

    @Test
    fun imageFormatCapabilityTable() {
        // Every format decodes: PNG/JPEG/WebP through the native engine, GIF/BMP/
        // ICO/WBMP through the pure-Kotlin engines (the T7 flip).
        for (format in ImageFormat.entries) {
            assertTrue(format.canDecode, "${format.name} must decode")
        }
        // The encoding plan: PNG/JPEG/WebP encode; the pure-Kotlin formats don't.
        for (format in listOf(ImageFormat.PNG, ImageFormat.JPEG, ImageFormat.WEBP)) {
            assertTrue(format.canEncode, "${format.name} must encode")
        }
        for (format in listOf(ImageFormat.GIF, ImageFormat.BMP, ImageFormat.ICO, ImageFormat.WBMP)) {
            assertTrue(!format.canEncode, "${format.name} must not encode yet")
        }
    }

    @Test
    fun fromMimeTypeRoundTrip() {
        for (format in ImageFormat.entries) {
            assertEquals(format, ImageFormat.fromMimeType(format.mimeType))
        }
        assertEquals(null, ImageFormat.fromMimeType("image/tiff"))
        assertEquals(null, ImageFormat.fromMimeType("IMAGE/PNG"))
    }

    // ── ImageBuffer lifecycle ────────────────────────────────────────────────

    @Test
    fun bufferDefaultsAndGeometry() {
        val buffer = ImageBuffer(ImageSize(3, 2))
        assertEquals(PixelFormat.RGBA_8888, buffer.pixelFormat)
        assertEquals(AlphaMode.UNPREMULTIPLIED, buffer.alphaMode)
        assertEquals(ColorProfile.Untagged, buffer.colorProfile)
        assertEquals(12, buffer.rowStride)
        assertEquals(24, buffer.pixels.size)
        buffer.close()
    }

    @Test
    fun bufferRejectsNonPositiveDimensions() {
        assertFailsWith<IllegalArgumentException> { ImageBuffer(ImageSize(0, 2)) }
        assertFailsWith<IllegalArgumentException> { ImageBuffer(ImageSize(3, -1)) }
    }

    @Test
    fun bufferCloseIsIdempotentAndToImageAfterCloseThrows() {
        val buffer = ImageBuffer(ImageSize(3, 2))
        buffer.close()
        buffer.close() // idempotent: the second close is a no-op
        assertFailsWith<IllegalStateException> { buffer.toImage() }
    }

    @Test
    fun toImageCopiesAndDoesNotAliasTheBuffer() {
        val buffer = ImageBuffer(ImageSize(3, 2))
        buffer.pixels[0] = 7
        val image = buffer.toImage()
        assertEquals(7.toByte(), image.pixels[0])
        // Mutating (or closing) the buffer must not touch the image.
        buffer.pixels[0] = 99
        assertEquals(7.toByte(), image.pixels[0])
        buffer.close()
        assertEquals(7.toByte(), image.pixels[0])
    }

    // ── toPixelFormat ────────────────────────────────────────────────────────

    @Test
    fun toPixelFormatSwapsRAndBAndKeepsAlpha() {
        val bgra = mire().toPixelFormat(PixelFormat.BGRA_8888)
        assertEquals(PixelFormat.BGRA_8888, bgra.pixelFormat)
        assertEquals(AlphaMode.UNPREMULTIPLIED, bgra.alphaMode)
        // Hand-computed: channels 0 and 2 swap, channel 1 and alpha stay.
        assertContentEquals(
            bytes(
                30, 20, 10, 255, 60, 50, 40, 128, 90, 80, 70, 0,
                120, 110, 100, 255, 75, 70, 64, 128, 180, 170, 160, 0,
            ),
            bgra.pixels,
        )
    }

    @Test
    fun toPixelFormatSameFormatReturnsSameInstance() {
        val mire = mire()
        assertTrue(mire.toPixelFormat(PixelFormat.RGBA_8888) === mire)
    }

    @Test
    fun channelSwapTwiceIsIdentity() {
        val mire = mire()
        val roundTrip = mire.toPixelFormat(PixelFormat.BGRA_8888).toPixelFormat(PixelFormat.RGBA_8888)
        assertContentEquals(pixelsOf(mire), roundTrip.pixels)
    }

    // ── toAlphaMode ──────────────────────────────────────────────────────────

    @Test
    fun premultipliedToUnpremultipliedExactBytes() {
        // The mire is built UNPREMULTIPLIED; premultiply it first (documented
        // rule c' = (c * a + 127) / 255):
        //   P1 (40,50,60,128) -> (20,25,30,128); P4 (64,70,75,128) -> (32,35,38,128).
        val premul = mire().toAlphaMode(AlphaMode.PREMULTIPLIED)
        assertContentEquals(
            bytes(
                10, 20, 30, 255, 20, 25, 30, 128, 0, 0, 0, 0,
                100, 110, 120, 255, 32, 35, 38, 128, 0, 0, 0, 0,
            ),
            premul.pixels,
        )
        // Back to UNPREMULTIPLIED with c' = 0 when a = 0, else
        // c' = (c * 255 + a / 2) / a. What this pins:
        //   P0 a=255: identity (10,20,30,255).
        //   P1 a=128: the chosen pair round-trips exactly (20,25,30 -> 40,50,60).
        //   P2/P5 a=0: premultiplied black unpremultiplies to (0,0,0,0) — the
        //     original channel values (70,80,90 / 160,170,180) are unrecoverable.
        //   P4 a=128: 64 and 70 round-trip, but 75 does NOT: 75 -> 38 -> 76.
        //     The general 8-bit round trip is NOT lossless — pinned here.
        val unpremul = premul.toAlphaMode(AlphaMode.UNPREMULTIPLIED)
        assertEquals(AlphaMode.UNPREMULTIPLIED, unpremul.alphaMode)
        assertContentEquals(
            bytes(
                10, 20, 30, 255, 40, 50, 60, 128, 0, 0, 0, 0,
                100, 110, 120, 255, 64, 70, 76, 128, 0, 0, 0, 0,
            ),
            unpremul.pixels,
        )
    }

    @Test
    fun unpremultipliedToPremultipliedExactBytes() {
        val premul = mire().toAlphaMode(AlphaMode.PREMULTIPLIED)
        assertEquals(AlphaMode.PREMULTIPLIED, premul.alphaMode)
        // Hand-computed with c' = (c * a + 127) / 255:
        //   P0 a=255: identity
        //   P1 a=128: (40*128+127)/255 = 20, (50*128+127)/255 = 25, (60*128+127)/255 = 30
        //   P2 a=0:   0,0,0
        //   P3 a=255: identity
        //   P4 a=128: (64*128+127)/255 = 32, (70*128+127)/255 = 35, (75*128+127)/255 = 38
        //   P5 a=0:   0,0,0
        assertContentEquals(
            bytes(
                10, 20, 30, 255, 20, 25, 30, 128, 0, 0, 0, 0,
                100, 110, 120, 255, 32, 35, 38, 128, 0, 0, 0, 0,
            ),
            premul.pixels,
        )
    }

    @Test
    fun opaqueConversionForcesAlphaTo255AndKeepsChannels() {
        // OPAQUE target: channels pass through, alpha forced to 255.
        val opaque = mire().toAlphaMode(AlphaMode.OPAQUE)
        assertEquals(AlphaMode.OPAQUE, opaque.alphaMode)
        assertContentEquals(
            bytes(
                10, 20, 30, 255, 40, 50, 60, 255, 70, 80, 90, 255,
                100, 110, 120, 255, 64, 70, 75, 255, 160, 170, 180, 255,
            ),
            opaque.pixels,
        )
        // OPAQUE source: alpha treated as 255, channels unchanged, target alpha set to 255.
        val premul = opaque.toAlphaMode(AlphaMode.PREMULTIPLIED)
        assertEquals(AlphaMode.PREMULTIPLIED, premul.alphaMode)
        assertContentEquals(opaque.pixels, premul.pixels)
    }

    @Test
    fun toBufferCopiesAndDoesNotAliasTheImage() {
        val image = indexedMire()
        val buffer = image.toBuffer()
        assertContentEquals(image.pixels, buffer.pixels)
        // Simulate the source changing after the copy: the buffer keeps its own bytes.
        image.pixels[0] = 99
        assertEquals(1.toByte(), buffer.pixels[0])
    }

    @Test
    fun transformsNeverMutateTheirInput() {
        val mire = mire()
        val before = pixelsOf(mire)
        mire.toPixelFormat(PixelFormat.BGRA_8888)
        mire.toAlphaMode(AlphaMode.PREMULTIPLIED)
        mire.oriented(ExifOrientation.ROTATE_90)
        assertContentEquals(before, mire.pixels)
    }

    @Test
    fun sameAlphaModeReturnsSameInstance() {
        val premul = mire().toAlphaMode(AlphaMode.PREMULTIPLIED)
        assertTrue(premul.toAlphaMode(AlphaMode.PREMULTIPLIED) === premul)
    }

    @Test
    fun premultipliedRoundTripIsNotBitLossless() {
        // The documented rounding loss, pinned: (3, 128) premultiplies to 2
        // ((3*128+127)/255 = 2), and unpremultiplying gives
        // (2*255+64)/128 = 4 — not the original 3.
        val buffer = ImageBuffer(ImageSize(1, 1))
        buffer.pixels[0] = 3
        buffer.pixels[1] = 3
        buffer.pixels[2] = 3
        buffer.pixels[3] = 128.toByte()
        val once = buffer.toImage().toAlphaMode(AlphaMode.PREMULTIPLIED)
        assertEquals(2.toByte(), once.pixels[0])
        val twice = once.toAlphaMode(AlphaMode.UNPREMULTIPLIED)
        assertEquals(4.toByte(), twice.pixels[0])
    }

    // ── oriented(): geometry and pixel placement, all 8 orientations ────────
    // The indexed fixture places Pi at (row = i / 3, col = i % 3). Expected
    // placement derived from the EXIF standard's per-value semantics (where
    // the stored 0th row and 0th column land in the upright image), e.g.
    // ROTATE_90 maps the stored top row to the result's right column and the
    // stored left column to the result's top row.

    private fun expectedIndexedPixels(placement: List<List<Int>>): ByteArray {
        val out = ByteArray(placement.size * placement[0].size * 4)
        for (r in placement.indices) {
            for (c in placement[r].indices) {
                val i = placement[r][c]
                out[r * placement[r].size * 4 + c * 4 + 0] = (30 * i + 1).toByte()
                out[r * placement[r].size * 4 + c * 4 + 1] = (30 * i + 2).toByte()
                out[r * placement[r].size * 4 + c * 4 + 2] = (30 * i + 3).toByte()
                out[r * placement[r].size * 4 + c * 4 + 3] = 255.toByte()
            }
        }
        return out
    }

    private fun assertOriented(orientation: ExifOrientation, expectedPlacement: List<List<Int>>) {
        val result = indexedMire().oriented(orientation)
        assertEquals(
            ImageSize(expectedPlacement[0].size, expectedPlacement.size),
            result.size,
            "${orientation.name}: dimensions",
        )
        assertEquals(ExifOrientation.NORMAL, result.orientation, "${orientation.name}: result orientation")
        assertEquals(result.rowStride, result.size.width * 4)
        assertContentEquals(expectedIndexedPixels(expectedPlacement), result.pixels)
    }

    @Test
    fun orientationNormalKeepsGeometry() = assertOriented(
        ExifOrientation.NORMAL,
        listOf(listOf(0, 1, 2), listOf(3, 4, 5)),
    )

    @Test
    fun orientationFlipHorizontalMirrorsRows() = assertOriented(
        ExifOrientation.FLIP_HORIZONTAL,
        listOf(listOf(2, 1, 0), listOf(5, 4, 3)),
    )

    @Test
    fun orientationRotate180ReversesEverything() = assertOriented(
        ExifOrientation.ROTATE_180,
        listOf(listOf(5, 4, 3), listOf(2, 1, 0)),
    )

    @Test
    fun orientationFlipVerticalMirrorsColumns() = assertOriented(
        ExifOrientation.FLIP_VERTICAL,
        listOf(listOf(3, 4, 5), listOf(0, 1, 2)),
    )

    @Test
    fun orientationTransposeMapsRowZeroToTheLeftColumn() = assertOriented(
        ExifOrientation.TRANSPOSE,
        listOf(listOf(0, 3), listOf(1, 4), listOf(2, 5)),
    )

    @Test
    fun orientationRotate90MapsRowZeroToTheRightColumn() = assertOriented(
        ExifOrientation.ROTATE_90,
        listOf(listOf(3, 0), listOf(4, 1), listOf(5, 2)),
    )

    @Test
    fun orientationTransverseFlipsTheAntiDiagonal() = assertOriented(
        ExifOrientation.TRANSVERSE,
        listOf(listOf(5, 2), listOf(4, 1), listOf(3, 0)),
    )

    @Test
    fun orientationRotate270MapsRowZeroToTheLeftColumnReversed() = assertOriented(
        ExifOrientation.ROTATE_270,
        listOf(listOf(2, 5), listOf(1, 4), listOf(0, 3)),
    )

    // ── Composition semantics ────────────────────────────────────────────────

    @Test
    fun applyingTheSameOrientationTwiceComposes() {
        val source = indexedMire()
        // FLIP_HORIZONTAL twice: identity bytes, orientation stamped NORMAL.
        val twiceFlipped = source.oriented(ExifOrientation.FLIP_HORIZONTAL)
            .oriented(ExifOrientation.FLIP_HORIZONTAL)
        assertContentEquals(pixelsOf(source), twiceFlipped.pixels)
        assertEquals(ExifOrientation.NORMAL, twiceFlipped.orientation)
        assertEquals(source.size, twiceFlipped.size)
        // ROTATE_180 twice: identity too.
        val twice180 = source.oriented(ExifOrientation.ROTATE_180).oriented(ExifOrientation.ROTATE_180)
        assertContentEquals(pixelsOf(source), twice180.pixels)
        // ROTATE_90 twice: equals one ROTATE_180.
        val twice90 = source.oriented(ExifOrientation.ROTATE_90).oriented(ExifOrientation.ROTATE_90)
        val once180 = source.oriented(ExifOrientation.ROTATE_180)
        assertEquals(once180.size, twice90.size)
        assertContentEquals(once180.pixels, twice90.pixels)
        assertEquals(ExifOrientation.NORMAL, twice90.orientation)
    }

    @Test
    fun orientedNormalReturnsThePixelsWithNormalStamped() {
        val source = indexedMire()
        val result = source.oriented(ExifOrientation.NORMAL)
        assertContentEquals(pixelsOf(source), result.pixels)
        assertEquals(ExifOrientation.NORMAL, result.orientation)
        assertEquals(source.size, result.size)
    }

    @Test
    fun orientedPreservesFormatAlphaProfileAndCompleteness() {
        val source = mire()
            .toPixelFormat(PixelFormat.BGRA_8888)
            .toAlphaMode(AlphaMode.OPAQUE)
        val rotated = source.oriented(ExifOrientation.ROTATE_90)
        assertEquals(source.pixelFormat, rotated.pixelFormat)
        assertEquals(source.alphaMode, rotated.alphaMode)
        assertEquals(source.colorProfile, rotated.colorProfile)
        assertTrue(rotated.isComplete)
    }
}
