package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageSize
import org.graphiks.kodec.IntRect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The fixed-point resampler over hand-computed fixtures: the N/8 selection mirrors
 * the native-mirrored JPEG discipline (least scaled-excess, ties coarser), the box
 * filter is exact integer arithmetic (the hand computations below), the identity
 * is a byte-exact copy, the alpha rule is the coverage-weighted premultiplied
 * average, and the composition is scale → centered cut → user crop.
 */
class ResamplerTest {

    private fun rgba(vararg rgba: Int): ByteArray {
        val out = ByteArray(rgba.size * 4)
        for (i in rgba.indices) {
            val v = rgba[i]
            out[i * 4] = ((v shr 16) and 0xFF).toByte()
            out[i * 4 + 1] = ((v shr 8) and 0xFF).toByte()
            out[i * 4 + 2] = (v and 0xFF).toByte()
            out[i * 4 + 3] = ((v shr 24) and 0xFF).toByte()
        }
        return out
    }

    /** A grey RGBA image: pixel (x, y) = 16·y + x (0..255, needs ≥ 16 px per row). */
    private fun grey(width: Int, height: Int): ByteArray {
        val out = ByteArray(width * 4 * height)
        for (y in 0 until height) for (x in 0 until width) {
            val v = (y * 16 + x).coerceAtMost(255)
            out[(y * width + x) * 4] = v.toByte()
            out[(y * width + x) * 4 + 1] = v.toByte()
            out[(y * width + x) * 4 + 2] = v.toByte()
            out[(y * width + x) * 4 + 3] = 0xFF.toByte()
        }
        return out
    }

    // ── scale selection (the native-mirrored discipline) ────────────────────

    @Test
    fun chooseScaleMirrorsTheNativeDiscipline() {
        // 800×600 → 400×300: the 4/8 output is EXACT (zero excess) → 4.
        assertEquals(4, Resampler.chooseScale(800, 600, 400, 300))
        // 800×600 → 300×300: 3/8 fails the height (225 < 300); 4/8 contains with
        // the least excess (400·300 − 300·300 = 30000) → 4.
        assertEquals(4, Resampler.chooseScale(800, 600, 300, 300))
        // 1000×600 → 600×450: 5/8 fails the height (375 < 450); 6/8 = 750×450,
        // excess 67500 (vs 7/8's 189375 and 8/8's 330000) → 6.
        assertEquals(6, Resampler.chooseScale(1000, 600, 600, 450))
        // 100×100 → 5×5: every candidate contains; the least excess is 1/8
        // (13·13 − 25 = 144 < 2/8's 600) → 1 (the ties-prefer-coarser scan).
        assertEquals(1, Resampler.chooseScale(100, 100, 5, 5))
        // The identity target → 8.
        assertEquals(8, Resampler.chooseScale(100, 100, 100, 100))
        // No engine upscales: a larger target clamps to the identity.
        assertEquals(8, Resampler.chooseScale(100, 100, 500, 500))
    }

    // ── the box filter: hand-computed exact bytes ───────────────────────────

    @Test
    fun halfBoxAveragesEachBlockExactly() {
        // 4×4 grey (0..15) at 1/2 → 2×2: each output = the 2×2 block average.
        val src = grey(4, 4)
        val dst = ByteArray(2 * 4 * 2)
        Resampler.resampleRgba(src, 4, 4, 4, dst, 2, 2)
        // (0+1+4+5)/4 = 2 · (2+3+6+7)/4 = 4
        // (8+9+12+13)/4 = 10 · (10+11+14+15)/4 = 12
        assertEquals(8, dst[0].toInt() and 0xFF, "(0+1+16+17)/4 = 8.5 → 8")
        assertEquals(10, dst[4].toInt() and 0xFF, "(2+3+18+19)/4 = 10.5 → 10")
        assertEquals(40, dst[8].toInt() and 0xFF, "(2+3+18+19)/4 = 10.5 → 10 for row 1")
        assertEquals(42, dst[12].toInt() and 0xFF, "(6+7+22+23)/4 = 14.5 → 14 for row 1")
    }

    @Test
    fun thirdTwoThirdsAndThreeEighthsMatchTheHandComputation() {
        // A 1-row 8-px grey ramp 8, 16, 24, 32, 40, 48, 56, 64.
        val ramp = ByteArray(8 * 4) { i ->
            val v = ((i / 4 + 1) * 8).toByte()
            if (i % 4 == 3) 0xFF.toByte() else v
        }
        fun row(values: List<Int>): ByteArray {
            val out = ByteArray(values.size * 4)
            for (i in values.indices) {
                out[i * 4] = values[i].toByte()
                out[i * 4 + 1] = values[i].toByte()
                out[i * 4 + 2] = values[i].toByte()
                out[i * 4 + 3] = 0xFF.toByte()
            }
            return out
        }
        // 1/3: the windows [0,8) [8,16) [16,24) in eighth-units, the pixels span 3:
        // (8·3+16·3+24·2)/8 = 15 · (24+96+120+48)/8 = 36 · (48·2+56·3+64·3)/8 = 57.
        val third = ByteArray(3 * 4)
        Resampler.resampleRgba(ramp, 8, 1, 3, third, 3, 1)
        assertTrue(row(listOf(15, 36, 57)).contentEquals(third), "1/3 hand computation")
        // 2/3: the windows [0,8) [8,16), the pixels span 2 → the block averages
        // (8+16+24+32)/4 = 20 · (40+48+56+64)/4 = 52.
        val twoThirds = ByteArray(2 * 4)
        Resampler.resampleRgba(ramp, 8, 1, 2, twoThirds, 2, 1)
        assertTrue(row(listOf(20, 52)).contentEquals(twoThirds), "2/3 hand computation")
        // 3/8 of an 8-wide row → 3 outputs (the edge window clamps at 8):
        // (8·3+16·3+24·2)/8 = 15 · (24+96+120+48)/8 = 36 · (96+168+192)/8 = 57.
        val threeEighths = ByteArray(3 * 4)
        Resampler.resampleRgba(ramp, 8, 1, 3, threeEighths, 3, 1)
        assertTrue(row(listOf(15, 36, 57)).contentEquals(threeEighths), "3/8 hand computation (the edge-clamped box)")
    }

    // ── identity, upscale, determinism ──────────────────────────────────────

    @Test
    fun identityIsByteExactCopy() {
        val src = grey(4, 4)
        val dst = ByteArray(4 * 4 * 4)
        Resampler.resampleRgba(src, 4, 4, 8, dst, 4, 4)
        assertTrue(src.contentEquals(dst), "the identity scale is a pure copy")
    }

    @Test
    fun upscaleTargetDecodesAtIdentity() {
        // No engine upscales: a 500×500 target over a 100×100 source = the identity.
        assertEquals(8, Resampler.chooseScale(100, 100, 500, 500))
        val grey = ByteArray(100 * 100) { (it % 7).toByte() } // 1 byte per pixel
        val expected = ByteArray(100 * 4 * 100)
        for (i in 0 until 100 * 100) {
            expected[i * 4] = grey[i]
            expected[i * 4 + 1] = grey[i]
            expected[i * 4 + 2] = grey[i]
            expected[i * 4 + 3] = 0xFF.toByte()
        }
        val engine = ResampledEngine(
            PlainEngine(100, 100, grey), ImageSize(500, 500), null,
        )
        assertEquals(100, engine.width, "the target clamps to the encoded size")
        assertEquals(100, engine.height)
        val buffer = ByteArray(100 * 4 * 100)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 400, 100).status)
        assertTrue(expected.contentEquals(buffer), "the identity target is byte-exact")
        // The isolation: the inner engine + the resampler directly (no wrapper).
        val plain = PlainEngine(100, 100, grey)
        val inner = ByteArray(100 * 4 * 100)
        plain.read(0, inner, 0, 400, 100)
        val resampled = ByteArray(100 * 4 * 100)
        Resampler.resampleRgba(inner, 100, 100, 8, resampled, 100, 100)
        assertTrue(expected.contentEquals(resampled), "the direct path is byte-exact too")
        engine.close()
    }

    @Test
    fun twoRunsAreByteIdentical() {
        val src = grey(16, 16)
        val a = ByteArray(8 * 4 * 8)
        val b = ByteArray(8 * 4 * 8)
        Resampler.resampleRgba(src, 16, 16, 4, a, 8, 8)
        Resampler.resampleRgba(src, 16, 16, 4, b, 8, 8)
        assertTrue(a.contentEquals(b), "deterministic: two runs byte-identical")
    }

    // ── the alpha coverage rule ─────────────────────────────────────────────

    @Test
    fun alphaIsCoverageAndColorComesFromTheOpaquePixels() {
        // A 2×2 with 3 opaque red + 1 fully transparent → 1×1: alpha = 191
        // (3/4 coverage), color = red (the alpha-weighted average: no black bleed).
        val src = rgba(
            0xFFFF0000.toInt(), 0xFFFF0000.toInt(),
            0xFFFF0000.toInt(), 0x00000000,
        )
        val dst = ByteArray(4)
        Resampler.resampleRgba(src, 2, 2, 4, dst, 1, 1)
        assertEquals(255, dst[0].toInt() and 0xFF, "the color = the opaque pixels' red")
        assertEquals(0, dst[1].toInt() and 0xFF)
        assertEquals(0, dst[2].toInt() and 0xFF)
        assertEquals(191, dst[3].toInt() and 0xFF, "the alpha = the 3/4 coverage")
    }

    @Test
    fun allTransparentBoxIsFullyTransparent() {
        val src = ByteArray(2 * 4 * 2) // all zeros
        val dst = ByteArray(4)
        Resampler.resampleRgba(src, 2, 2, 4, dst, 1, 1)
        assertEquals(0, dst[3].toInt() and 0xFF, "all-transparent → transparent black")
    }

    // ── the engine wrapper: integration ─────────────────────────────────────

    /** A minimal opaque test engine serving [width]×[height] grey pixels. */
    private class PlainEngine(
        override val width: Int,
        override val height: Int,
        private val pixels: ByteArray,
    ) : ImageEngine {
        override val format: ImageFormat = ImageFormat.BMP
        override val alphaMode: AlphaMode = AlphaMode.OPAQUE
        override val frameCount: Int = 1
        private val cursors = IntArray(1)
        private val latches = arrayOfNulls<EngineStatus>(1)

        override fun read(frame: Int, dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead {
            var written = 0
            while (cursors[0] < height && written < maxRows) {
                for (x in 0 until width) {
                    val v = pixels[cursors[0] * width + x]
                    dst[offset + written * stride + x * 4] = v
                    dst[offset + written * stride + x * 4 + 1] = v
                    dst[offset + written * stride + x * 4 + 2] = v
                    dst[offset + written * stride + x * 4 + 3] = 0xFF.toByte()
                }
                cursors[0]++
                written++
            }
            return if (cursors[0] >= height) {
                latches[0] = EngineStatus.Done
                EngineRead(EngineStatus.Done, written)
            } else {
                EngineRead(EngineStatus.Rows, written)
            }
        }

        override fun restart(frame: Int) {
            cursors[0] = 0
            latches[0] = null
        }

        override fun close() {}
    }

    @Test
    fun wrapperTargetCutsCentred() {
        // A 4×4 source, the target 2×2 (n = 4, the scaled = 2×2, zero cut) — the
        // box halves asserted through the wrapper.
        // The PlainEngine is 1-byte grey; the expected = the RGBA expansion.
        val grey = ByteArray(16) { it.toByte() } // row-major 0..15
        val engine = maybeResampled(PlainEngine(4, 4, grey), ImageSize(2, 2), null) as ResampledEngine
        assertEquals(2, engine.width)
        assertEquals(2, engine.height)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(2, indexAt(buffer, 2, 0, 0), "(0+1+4+5)/4")
        assertEquals(4, indexAt(buffer, 2, 0, 1))
        assertEquals(10, indexAt(buffer, 2, 1, 0))
        assertEquals(12, indexAt(buffer, 2, 1, 1))
        engine.close()
    }

    private fun indexAt(buffer: ByteArray, width: Int, row: Int, x: Int): Int =
        buffer[(row * width + x) * 4].toInt() and 0xFF

    @Test
    fun wrapperIdentityIsByteExact() {
        // The target == the encoded → n = 8 → a pure pass-through.
        val grey = ByteArray(16) { it.toByte() }
        val engine = maybeResampled(PlainEngine(4, 4, grey), ImageSize(4, 4), null) as ResampledEngine
        val buffer = ByteArray(4 * 4 * 4)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 16, 4).status)
        val expected = ByteArray(4 * 4 * 4)
        for (i in 0 until 16) {
            expected[i * 4] = grey[i]
            expected[i * 4 + 1] = grey[i]
            expected[i * 4 + 2] = grey[i]
            expected[i * 4 + 3] = 0xFF.toByte()
        }
        assertTrue(expected.contentEquals(buffer), "the identity wrapper is byte-exact")
        engine.close()
    }

    @Test
    fun wrapperCropComposesInTargetCoordinates() {
        // The target 4×4 (identity) + the crop (1,1)-(3,3) → the 2×2 hand-computed.
        val grey = ByteArray(16) { it.toByte() }
        val src = grey
        val engine = maybeResampled(PlainEngine(4, 4, grey), ImageSize(4, 4), IntRect(1, 1, 3, 3)) as ResampledEngine
        assertEquals(2, engine.width)
        assertEquals(2, engine.height)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(5, indexAt(buffer, 2, 0, 0), "the crop selects the target's (1,1)")
        assertEquals(6, indexAt(buffer, 2, 0, 1))
        assertEquals(9, indexAt(buffer, 2, 1, 0))
        assertEquals(10, indexAt(buffer, 2, 1, 1))
        engine.close()
    }

    @Test
    fun wrapperWithoutTargetCropsEncodedSpace() {
        // No target + a crop = an encoded-space rect (the native-mirrored rule).
        val grey = ByteArray(16) { it.toByte() }
        val src = grey
        val engine = maybeResampled(PlainEngine(4, 4, grey), null, IntRect(2, 2, 4, 4)) as ResampledEngine
        assertEquals(2, engine.width)
        assertEquals(2, engine.height)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(10, indexAt(buffer, 2, 0, 0))
        assertEquals(11, indexAt(buffer, 2, 0, 1))
        assertEquals(15, indexAt(buffer, 2, 1, 1))
        engine.close()
    }

    @Test
    fun gifFrameResampledWithBinaryTransparency() {
        // A 2×2 GIF: 3 opaque red + 1 transparent (the index declared in the GCE) →
        // the 1×1 target: the coverage alpha + the opaque pixels' color (the GIF
        // binary transparency must not invent intermediate alpha).
        val palette = byteArrayOf(
            (255).toByte(), 0, 0, // 0 = red
            0, 0, 0, // 1 = black (the transparent index)
        )
        val frame = GifFrameFixture(0, 0, 2, 2, byteArrayOf(0, 0, 0, 1), transparentIndex = 1)
        val gif = gifFile(2, 2, palette, listOf(frame))
        val inner = gifOpen(gif)
        val engine = maybeResampled(inner, ImageSize(1, 1), null) as ResampledEngine
        assertEquals(AlphaMode.UNPREMULTIPLIED, engine.alphaMode)
        val buffer = ByteArray(4)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 4, 1).status)
        assertEquals(255, buffer[0].toInt() and 0xFF, "the color = the opaque pixels' red (no black bleed)")
        assertEquals(191, buffer[3].toInt() and 0xFF, "the coverage alpha = 3/4")
        engine.close()
    }
}
