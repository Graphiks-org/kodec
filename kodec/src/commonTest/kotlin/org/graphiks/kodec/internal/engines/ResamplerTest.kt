package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageSize
import org.graphiks.kodec.IntRect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The fixed-point resampler over hand-computed fixtures: the N/8 selection mirrors
 * the native-mirrored JPEG discipline (least scaled-excess, ties coarser), the box
 * filter is exact integer arithmetic (the hand computations below), the identity
 * is a byte-exact copy, the alpha rule is the coverage-weighted premultiplied
 * average, and the composition is scale → centred cut → user crop.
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

    /** A grey RGBA image: pixel (x, y) = 16·y + x. */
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
        // (13·13 − 25 = 144 < 2/8's 600) → 1.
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
        // (0+1+16+17)/4 = 8.5 → 8 · (2+3+18+19)/4 = 10.5 → 10
        // (32+33+48+49)/4 = 40.5 → 40 · (34+35+50+51)/4 = 42.5 → 42
        assertEquals(8, dst[0].toInt() and 0xFF)
        assertEquals(10, dst[4].toInt() and 0xFF)
        assertEquals(40, dst[8].toInt() and 0xFF)
        assertEquals(42, dst[12].toInt() and 0xFF)
    }

    @Test
    fun threeEighthsAndQuarterRunsMatchTheHandComputation() {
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
        // 3/8: the windows [0,8) [8,16) [16,24) in eighth-units, the pixels span 3:
        // (8·3+16·3+24·2)/8 = 15 · (24+96+120+48)/8 = 36 · (96+168+192)/8 = 57.
        val threeEighths = ByteArray(3 * 4)
        Resampler.resampleRgba(ramp, 8, 1, 3, threeEighths, 3, 1)
        assertTrue(row(listOf(15, 36, 57)).contentEquals(threeEighths), "3/8 hand computation")
        // 1/4: the windows [0,8) [8,16), the pixels span 2 → the block averages
        // (8+16+24+32)/4 = 20 · (40+48+56+64)/4 = 52.
        val quarter = ByteArray(2 * 4)
        Resampler.resampleRgba(ramp, 8, 1, 2, quarter, 2, 1)
        assertTrue(row(listOf(20, 52)).contentEquals(quarter), "1/4 hand computation")
    }

    @Test
    fun horizontalTruncatedWindowStaysOpaque() {
        // A 3×1 ramp 0, 100, 200, the target 2×1 (N = 4): the second window
        // extends past the image — the in-image part only (the divisor clamps),
        // the edge pixel is not blended, stays opaque 200.
        val ramp = ByteArray(3 * 4)
        for (x in 0 until 3) {
            ramp[x * 4] = listOf(0, 100, 200)[x].toByte()
            ramp[x * 4 + 3] = 0xFF.toByte()
        }
        val dst = ByteArray(2 * 4)
        Resampler.resampleRgba(ramp, 3, 1, 4, dst, 2, 1)
        assertEquals(50, dst[0].toInt() and 0xFF, "out0 = (0+100)/2")
        assertEquals(200, dst[4].toInt() and 0xFF, "out1 = the truncated edge window: 200 opaque")
        assertEquals(255, dst[7].toInt() and 0xFF, "the edge stays opaque (the in-image divisor)")
    }

    // ── identity, upscale, determinism ──────────────────────────────────────

    @Test
    fun identityIsByteExactCopy() {
        val src = grey(4, 4)
        val dst = ByteArray(4 * 4 * 4)
        Resampler.resampleRgba(src, 4, 4, 8, dst, 4, 4)
        assertTrue(src.contentEquals(dst), "the identity scale is a pure copy")
    }

    /** A minimal opaque test engine serving [width]×[height] RGBA pixels. */
    private class PlainEngine(
        override val width: Int,
        override val height: Int,
        private val rgba: ByteArray,
    ) : ImageEngine {
        override val format: ImageFormat = ImageFormat.BMP
        override val alphaMode: AlphaMode = AlphaMode.OPAQUE
        override val frameCount: Int = 1
        private val cursors = IntArray(1)
        private val latches = arrayOfNulls<EngineStatus>(1)

        override fun read(frame: Int, dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead {
            var written = 0
            while (cursors[0] < height && written < maxRows) {
                rgba.copyInto(dst, offset + written * stride, cursors[0] * width * 4, (cursors[0] + 1) * width * 4)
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
    fun upscaleTargetDecodesAtIdentity() {
        // No engine upscales: a 500×500 target over a 100×100 source = the identity.
        assertEquals(8, Resampler.chooseScale(100, 100, 500, 500))
        val src = grey(100, 100)
        val engine = maybeResampled(PlainEngine(100, 100, src), ImageSize(500, 500), null)
        assertEquals(100, engine.width, "the target clamps to the encoded size")
        assertEquals(100, engine.height)
        val buffer = ByteArray(100 * 4 * 100)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 400, 100).status)
        assertTrue(src.contentEquals(buffer), "the identity target is byte-exact")
        // The isolation: the inner engine + the resampler directly (no wrapper).
        val plain = PlainEngine(100, 100, src)
        val inner = ByteArray(100 * 4 * 100)
        plain.read(0, inner, 0, 400, 100)
        val resampled = ByteArray(100 * 4 * 100)
        Resampler.resampleRgba(inner, 100, 100, 8, resampled, 100, 100)
        assertTrue(src.contentEquals(resampled), "the direct path is byte-exact too")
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

    @Test
    fun wrapperTargetCutsCentred() {
        // A 4×4 source, the target 2×2 (n = 4, the scaled = 2×2, zero cut) — the
        // box halves asserted through the wrapper.
        val src = grey(4, 4)
        val engine = maybeResampled(PlainEngine(4, 4, src), ImageSize(2, 2), null)
        assertEquals(2, engine.width)
        assertEquals(2, engine.height)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(8, indexAt(buffer, 2, 0, 0), "(0+1+16+17)/4")
        assertEquals(10, indexAt(buffer, 2, 0, 1))
        assertEquals(40, indexAt(buffer, 2, 1, 0))
        assertEquals(42, indexAt(buffer, 2, 1, 1))
    }

    private fun indexAt(buffer: ByteArray, width: Int, row: Int, x: Int): Int =
        buffer[(row * width + x) * 4].toInt() and 0xFF

    @Test
    fun wrapperIdentityIsByteExact() {
        // The target == the encoded → n = 8 → a pure pass-through.
        val grey = grey(4, 4)
        val expected = grey
        val engine = ResampledEngine(PlainEngine(4, 4, grey), ImageSize(4, 4), null)
        val buffer = ByteArray(4 * 4 * 4)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 16, 4).status)
        assertTrue(expected.contentEquals(buffer), "the identity wrapper is byte-exact")
        engine.close()
    }

    @Test
    fun wrapperCropComposesInTargetCoordinates() {
        // The target 4×4 (identity) + the crop (1,1)-(3,3) → the 2×2 hand-computed.
        val src = grey(4, 4)
        val engine = maybeResampled(PlainEngine(4, 4, src), ImageSize(4, 4), IntRect(1, 1, 3, 3))
        assertEquals(2, engine.width)
        assertEquals(2, engine.height)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(17, indexAt(buffer, 2, 0, 0), "the crop selects the target's (1,1)")
        assertEquals(18, indexAt(buffer, 2, 0, 1))
        assertEquals(33, indexAt(buffer, 2, 1, 0))
        assertEquals(34, indexAt(buffer, 2, 1, 1))
        engine.close()
    }

    @Test
    fun wrapperWithoutTargetCropsEncodedSpace() {
        // No target + a crop = an encoded-space rect (the native-mirrored rule).
        val src = grey(4, 4)
        val engine = maybeResampled(PlainEngine(4, 4, src), null, IntRect(2, 2, 4, 4))
        assertEquals(2, engine.width)
        assertEquals(2, engine.height)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(34, indexAt(buffer, 2, 0, 0))
        assertEquals(35, indexAt(buffer, 2, 0, 1))
        assertEquals(51, indexAt(buffer, 2, 1, 1))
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

    // ── B1/B2/B3: the wrapper over the real engines (the review probes) ────

    /** The byte array from Int literals (the pixel fixtures). */
    private fun px(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    /** A minimal 24-bpp BMP (the BGR pixels, row-padded). */
    private fun bmp24File(width: Int, height: Int, topDown: Boolean, pixels: ByteArray): ByteArray {
        val rowSize = (width * 3 + 3) / 4 * 4
        val pixelBytes = rowSize * height
        val out = ArrayList<Byte>()
        fun b(v: Int) = out.add(v.toByte())
        fun u16(v: Int) { b(v and 0xFF); b((v shr 8) and 0xFF) }
        fun u32(v: Int) { u16(v and 0xFFFF); u16((v shr 16) and 0xFFFF) }
        b(0x42); b(0x4D) // BM
        u32(54 + pixelBytes)
        u16(0); u16(0)
        u32(54)
        u32(40)
        u32(width)
        if (topDown) u32(-height) else u32(height)
        u16(1); u16(24); u32(0); u32(pixelBytes); u32(0); u32(0); u32(0); u32(0)
        for (i in pixels.indices) b(pixels[i].toInt() and 0xFF)
        return out.toByteArray()
    }

    /** A minimal WBMP (the type 0 header + [rows] 1-bpp rows of [pattern]). */
    private fun wbmpFile(width: Int, height: Int, rows: Int, pattern: Byte): ByteArray {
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
        for (r in 0 until rows) out.add(pattern)
        return out.toByteArray()
    }

    private fun bmpOpen(bytes: ByteArray): ImageEngine =
        assertIs<EngineOpen.Ready>(BmpEngine.open(ChunkedSource(bytes), Buffer())).engine

    private fun wbmpOpen(bytes: ByteArray): ImageEngine =
        assertIs<EngineOpen.Ready>(WbmpEngine.open(ChunkedSource(bytes), Buffer())).engine

    @Test
    fun truncatedBmpThroughWrapperSettlesIncompleteTruthfully() {
        // B1: the top-down 24-bpp BMP cut after 2 rows: the inner answers Rows(2)
        // then settles IncompleteInput(2) — the wrapper must follow the protocol.
        val bgr = ByteArray(4 * 12) { (it * 10).toByte() }
        val file = bmp24File(4, 4, topDown = true, pixels = bgr)
        val cut = file.copyOfRange(0, 14 + 40 + 24) // 2 of 4 pixel rows
        val engine = maybeResampled(bmpOpen(cut), ImageSize(4, 4), null) as ResampledEngine
        assertEquals(4, engine.width, "the BMP top-down facts")
        assertEquals(4, engine.height)
        val canvas = ByteArray(engine.width * 4 * engine.height)
        val first = engine.read(0, canvas, 0, engine.width * 4, engine.height)
        assertEquals(EngineStatus.IncompleteInput, first.status)
        assertEquals(2, first.rows, "the decoded-row truth through the wrapper")
        val repeat = engine.read(0, canvas, 0, engine.width * 4, engine.height)
        assertEquals(EngineStatus.IncompleteInput, repeat.status, "the settled repeat")
        assertEquals(0, repeat.rows)
        val afterRestart = ByteArray(engine.width * 4 * engine.height)
        engine.restart(0)
        val reRead = engine.read(0, afterRestart, 0, engine.width * 4, engine.height)
        assertEquals(EngineStatus.IncompleteInput, reRead.status, "the restart re-settles truthfully")
        assertTrue(canvas.contentEquals(afterRestart), "the identical bytes")
        engine.close()
    }

    @Test
    fun truncatedWbmpThroughWrapperSettlesIncompleteTruthfully() {
        // B1: the WBMP 4×5 cut after 2 rows, the target 2×3 (the identity scale).
        val file = wbmpFile(4, 5, rows = 2, pattern = 0xFF.toByte())
        val engine = maybeResampled(wbmpOpen(file), ImageSize(2, 3), null) as ResampledEngine
        val canvas = ByteArray(engine.width * 4 * engine.height)
        val first = engine.read(0, canvas, 0, engine.width * 4, engine.height)
        assertEquals(EngineStatus.IncompleteInput, first.status, "the WBMP truncation settles truthfully")
        assertEquals(1, first.rows, "the resampled rows fully derived from the decoded 2 source rows (floor(2·4/8))")
        val repeat = engine.read(0, canvas, 0, engine.width * 4, engine.height)
        assertEquals(EngineStatus.IncompleteInput, repeat.status)
        assertEquals(0, repeat.rows)
        engine.close()
    }

    @Test
    fun refusingIcoEntryWritesNothingThroughWrapper() {
        // B1: the PNG-typed entry refuses Unsupported — kodec.h: writes NOTHING,
        // rows = 0 (the sentinel buffer untouched through the wrapper).
        val bmp = icoBmpEntry(2, 2, 32, px(1, 0, 0, 255, 1, 0, 0, 255, 1, 0, 0, 255, 1, 0, 0, 255))
        val bytes = icoFile(listOf(IcoEntry(2, 2, bmp), IcoEntry(2, 2, icoPngEntry())))
        val engine = maybeResampled(icoOpenShared(bytes), ImageSize(1, 1), null) as ResampledEngine
        engine.read(0, ByteArray(2 * 4 * 2), 0, 8, 2) // the BMP entry decodes (scratch)
        val buffer = ByteArray(2 * 4 * 2) { 0x5A.toByte() }
        val refused = engine.read(1, buffer, 0, 8, 2)
        assertEquals(EngineStatus.Unsupported, refused.status)
        assertEquals(0, refused.rows)
        assertTrue(buffer.all { it == 0x5A.toByte() }, "the refusal wrote nothing through the wrapper")
        engine.close()
    }

    private fun icoOpenShared(bytes: ByteArray): ImageEngine =
        assertIs<EngineOpen.Ready>(IcoEngine.open(ChunkedSource(bytes), Buffer())).engine

    @Test
    fun gifAnyOrderThroughWrapperByteIdentical() {
        // B3: 0 → 1 → restart(0) → 0 byte-identical through the wrapper (the GIF's
        // canvas replay + the wrapper's re-arm compose correctly), plus a longer
        // any-order sequence.
        val palette = byteArrayOf(
            (255).toByte(), 0, 0, // 0 = red
            0, 0, (255).toByte(), // 1 = blue
        )
        val frames = listOf(
            GifFrameFixture(0, 0, 2, 2, byteArrayOf(0, 0, 0, 0)),
            GifFrameFixture(0, 0, 2, 2, byteArrayOf(1, 1, 1, 1)),
        )
        val engine = maybeResampled(gifOpen(gifFile(2, 2, palette, frames)), ImageSize(2, 2), null) as ResampledEngine
        val reference = Array(2) { ByteArray(2 * 4 * 2) }
        for (f in 0 until 2) {
            engine.restart(f)
            assertEquals(EngineStatus.Done, engine.read(f, reference[f], 0, 8, 2).status)
        }
        for (attempt in 0 until 2) {
            for (f in listOf(0, 1, 0, 1, 1, 0)) {
                engine.restart(f)
                val buffer = ByteArray(2 * 4 * 2)
                assertEquals(EngineStatus.Done, engine.read(f, buffer, 0, 8, 2).status, "frame $f attempt $attempt")
                assertTrue(buffer.contentEquals(reference[f]), "frame $f attempt $attempt: identical bytes")
            }
        }
        // The ICO equivalent: 0 → 1 → restart(0) → 0.
        val bmp = icoBmpEntry(2, 2, 32, px(1, 0, 0, 255, 1, 0, 0, 255, 1, 0, 0, 255, 1, 0, 0, 255))
        val ico = icoFile(listOf(IcoEntry(2, 2, bmp), IcoEntry(2, 2, icoBmpEntry(2, 2, 32, px(2, 0, 0, 255, 2, 0, 0, 255, 2, 0, 0, 255, 2, 0, 0, 255)))))
        val icoEngine = maybeResampled(icoOpenShared(ico), ImageSize(2, 2), null) as ResampledEngine
        val icoReference = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, icoEngine.read(0, icoReference, 0, 8, 2).status)
        assertEquals(EngineStatus.Done, icoEngine.read(1, ByteArray(2 * 4 * 2), 0, 8, 2).status)
        icoEngine.restart(0)
        val again = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, icoEngine.read(0, again, 0, 8, 2).status)
        assertTrue(icoReference.contentEquals(again), "the ICO re-read after another frame is byte-identical")
        icoEngine.close()
        engine.close()
    }

    @Test
    fun mixedSizesIcoPerFrameGeometry() {
        // B2: the per-frame scale selection — the entries of different sizes decode
        // at their own windows, no padding resampled, no AIOOBE, either order.
        val small = IcoEntry(2, 2, icoBmpEntry(2, 2, 32, px(1, 1, 1, 255, 1, 1, 1, 255, 1, 1, 1, 255, 1, 1, 1, 255)))
        val wide = IcoEntry(4, 2, icoBmpEntry(4, 2, 32, px(2, 2, 2, 255, 2, 2, 2, 255, 2, 2, 2, 255, 2, 2, 2, 255, 2, 2, 2, 255, 2, 2, 2, 255, 2, 2, 2, 255, 2, 2, 2, 255)))
        val engine = maybeResampled(icoOpenShared(icoFile(listOf(small, wide))), ImageSize(1, 1), null) as ResampledEngine
        val tiny = ByteArray(4)
        assertEquals(EngineStatus.Done, engine.read(1, tiny, 0, 4, 1).status, "the larger entry through the wrapper")
        assertEquals(2, tiny[0].toInt() and 0xFF, "the larger entry's own bytes (no AIOOBE)")
        val canvas = ByteArray(engine.width * 4 * engine.height)
        assertEquals(EngineStatus.Done, engine.read(0, canvas, 0, engine.width * 4, engine.height).status)
        // The reverse fixture: the larger entry FIRST, the smaller second.
        val engine2 = maybeResampled(icoOpenShared(icoFile(listOf(wide, small))), ImageSize(1, 1), null) as ResampledEngine
        val tiny2 = ByteArray(4)
        assertEquals(EngineStatus.Done, engine2.read(1, tiny2, 0, 4, 1).status, "the smaller entry through the wrapper")
        assertEquals(1, tiny2[0].toInt() and 0xFF, "the smaller entry's own bytes (no invented padding)")
        engine.close()
        engine2.close()
    }

    @Test
    fun producedSizesPerFrameWithTarget() {
        // B2/§6.5: outputSize(frame) per frame — 16×16 clamps (no upscale), 32×32
        // scales exactly at 6/8 → 24×24.
        val p16 = IcoEntry(16, 16, icoBmpEntry(16, 16, 32, ByteArray(16 * 16 * 4)))
        val p32 = IcoEntry(32, 32, icoBmpEntry(32, 32, 32, ByteArray(32 * 32 * 4)))
        val engine = maybeResampled(icoOpenShared(icoFile(listOf(p16, p32))), ImageSize(24, 24), null) as ResampledEngine
        assertEquals(ImageSize(16, 16), engine.frameSize(0), "16×16 clamps (no upscale)")
        assertEquals(ImageSize(24, 24), engine.frameSize(1), "32×32 scales exactly at 6/8")
        val canvas = ByteArray(24 * 4 * 24)
        assertEquals(EngineStatus.Done, engine.read(1, canvas, 0, 96, 24).status, "the 24×24 frame decodes")
        engine.close()
    }

    // ── m2: the labels, the stale comments, the missing coverage ────────────

    @Test
    fun nonZeroCentredCutExactBytes() {
        // The target 3×3 over an 8×4: n = 5 (the scaled 5×3; 4/8 fails the height,
        // 6/8's excess 9 vs 5/8's 6), the centred cut x = (5−3)/2 = 1, y = 0.
        // Hand computation (the unrounded horizontal sums, one /64):
        // row0: 7, 9, 11 · row1: 31, 33, 35 · row2: 49, 51, 53.
        val engine = maybeResampled(PlainEngine(8, 4, grey(8, 4)), ImageSize(3, 3), null)
        assertEquals(3, engine.width)
        assertEquals(3, engine.height)
        val buffer = ByteArray(3 * 4 * 3)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 12, 3).status)
        val expected = intArrayOf(7, 9, 11, 31, 33, 35, 49, 51, 53)
        for (i in expected.indices) {
            assertEquals(expected[i], indexAt(buffer, 3, i / 3, i % 3), "the centred-cut pixel " + (i % 3) + "," + (i / 3))
        }
        engine.close()
    }

    @Test
    fun subEighthTargetEndToEndExactBytes() {
        // The 5×5 target over a 100×100 (N = 1, the centred cut 4): the scaled
        // pixel (x, y) = the 8×8 block average = (16⌊x/8⌋, 16⌊y/8⌋) per the
        // review's H3 fixture — the end-to-end bytes.
        val src = ByteArray(100 * 4 * 100)
        for (y in 0 until 100) for (x in 0 until 100) {
            val o = (y * 100 + x) * 4
            src[o] = (16 * (x / 8)).toByte()
            src[o + 1] = (16 * (y / 8)).toByte()
            src[o + 2] = 0
            src[o + 3] = 0xFF.toByte()
        }
        val engine = maybeResampled(PlainEngine(100, 100, src), ImageSize(5, 5), null)
        assertEquals(5, engine.width)
        assertEquals(5, engine.height)
        val buffer = ByteArray(5 * 4 * 5)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 20, 5).status)
        for (j in 0 until 5) for (i in 0 until 5) {
            val o = (j * 5 + i) * 4
            assertEquals(64 + 16 * i, buffer[o].toInt() and 0xFF, "sub-1/8 pixel ($i, $j) R")
            assertEquals(64 + 16 * j, buffer[o + 1].toInt() and 0xFF, "sub-1/8 pixel ($i, $j) G")
            assertEquals(255, buffer[o + 3].toInt() and 0xFF)
        }
        engine.close()
    }

    @Test
    fun trueThirdAndTwoThirdsTargetsHandComputed() {
        // m2: a TRUE 1/3 target (9→3) — the grid lands it EXACT at n = 2
        // (ceil(9·2/8) = 3), each output = a 4-px block average; the last window
        // clamps at the edge (the in-image divisor).
        assertEquals(2, Resampler.chooseScale(9, 1, 3, 1))
        val ramp = ByteArray(9 * 4)
        for (x in 0 until 9) {
            for (c in 0 until 3) ramp[x * 4 + c] = x.toByte()
            ramp[x * 4 + 3] = 0xFF.toByte()
        }
        val third = ByteArray(3 * 4)
        Resampler.resampleRgba(ramp, 9, 1, 2, third, 3, 1)
        assertTrue(row(listOf(1, 5, 8)).contentEquals(third), "true 1/3: (0+1+2+3)/4 = 1 · (4+..+7)/4 = 5 · the edge window = 8")
        // A TRUE 2/3 target (9→6) — exact at n = 5 (ceil(9·5/8) = 6):
        assertEquals(5, Resampler.chooseScale(9, 1, 6, 1))
        val twoThirds = ByteArray(6 * 4)
        Resampler.resampleRgba(ramp, 9, 1, 5, twoThirds, 6, 1)
        assertTrue(row(listOf(0, 1, 3, 5, 6, 8)).contentEquals(twoThirds), "true 2/3 hand computation")
    }

    private fun row(values: List<Int>): ByteArray {
        val out = ByteArray(values.size * 4)
        for (i in values.indices) {
            out[i * 4] = values[i].toByte()
            out[i * 4 + 1] = values[i].toByte()
            out[i * 4 + 2] = values[i].toByte()
            out[i * 4 + 3] = 0xFF.toByte()
        }
        return out
    }

    // ── m3: a real fixture of each format through the wrapper ──────────────

    @Test
    fun fourFormatsThroughWrapperExactSizes() {
        // m3: a real fixture of each Kotlin format through the wrapper, the exact
        // produced sizes.
        val bmp = bmp24File(4, 4, topDown = false, pixels = ByteArray(4 * 12))
        val bmpTarget = maybeResampled(bmpOpen(bmp), ImageSize(2, 2), null)
        assertEquals(2, bmpTarget.width)
        assertEquals(2, bmpTarget.height)
        assertEquals(EngineStatus.Done, bmpTarget.read(0, ByteArray(2 * 4 * 2), 0, 8, 2).status)
        bmpTarget.close()

        val wbmpTarget = maybeResampled(wbmpOpen(wbmpFile(4, 5, rows = 5, pattern = 0xFF.toByte())), ImageSize(2, 3), null)
        assertEquals(2, wbmpTarget.width)
        assertEquals(3, wbmpTarget.height)
        assertEquals(EngineStatus.Done, wbmpTarget.read(0, ByteArray(2 * 4 * 3), 0, 8, 3).status)
        wbmpTarget.close()

        val ico = icoFile(listOf(IcoEntry(4, 4, icoBmpEntry(4, 4, 32, ByteArray(4 * 4 * 4)))))
        val icoTarget = maybeResampled(icoOpenShared(ico), ImageSize(2, 2), null)
        assertEquals(2, icoTarget.width)
        assertEquals(2, icoTarget.height)
        assertEquals(EngineStatus.Done, icoTarget.read(0, ByteArray(2 * 4 * 2), 0, 8, 2).status)
        icoTarget.close()

        val gif = gifFile(4, 4, ByteArray(2 * 3) { 0 }, listOf(GifFrameFixture(0, 0, 4, 4, ByteArray(16) { 0 })))
        val gifTarget = maybeResampled(gifOpen(gif), ImageSize(2, 2), null)
        assertEquals(2, gifTarget.width)
        assertEquals(2, gifTarget.height)
        assertEquals(EngineStatus.Done, gifTarget.read(0, ByteArray(2 * 4 * 2), 0, 8, 2).status)
        gifTarget.close()
    }
}
