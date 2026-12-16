package org.graphiks.kodec

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.io.Buffer
import kotlinx.io.RawSource
import org.graphiks.kodec.internal.engines.Resampler
import org.graphiks.kodec.internal.engines.nearestPick

/**
 * Task 2 — the sampled-decode intent (`DecodeOptions.targetSize`) and the
 * session contract: `outputSize(frame)` reports the WALK's decoded size (not
 * the target, not the encoded size when the intent samples), `ImageInfo.size`
 * stays the encoded size, the intent and the crop refuse each other at
 * construction, a target at or above the source is the identity, and the
 * per-format routing serves the pixels (JPEG through the native scaled
 * decode, the still formats through the phase gather, GIF through the
 * nearest-pick gather, WebP never sampling).
 *
 * The pixel oracles: the lossless synthesized PNG pins the gather against the
 * ENCODING formula directly; the other formats pin the gathered pixels
 * against the public full decode at the phase coordinates (the format's own
 * pixel mapping stays opaque); the JPEG pins the sampled bytes against the
 * exact-target route (the same native scaled configure — the fraction
 * machinery is shared) and against the full-decode gather (which must
 * DIFFER — the DCT scaled decode actually engages).
 */
class SampledDecodeTest {

    // ── the harness ─────────────────────────────────────────────────────────

    private fun fixtureBytes(relative: String): ByteArray =
        Files.readAllBytes(Path.of(requireNotNull(System.getProperty("kodec.test.data")), relative))

    private fun bufferOf(bytes: ByteArray): Buffer = Buffer().apply { write(bytes, 0, bytes.size) }

    /**
     * The lossless gradient: pixel (x, y) carries `(x, y, x+y, 255)` per byte
     * — the gathered pixels are assertable against the formula alone.
     */
    private fun gradientBytes(width: Int, height: Int): ByteArray {
        val buffer = ImageBuffer(ImageSize(width, height))
        for (y in 0 until height) {
            for (x in 0 until width) {
                val o = y * buffer.rowStride + x * 4
                buffer.pixels[o] = (x and 0xFF).toByte()
                buffer.pixels[o + 1] = (y and 0xFF).toByte()
                buffer.pixels[o + 2] = ((x + y) and 0xFF).toByte()
                buffer.pixels[o + 3] = 0xFF.toByte()
            }
        }
        return ImageEncoder.encode(buffer.toImage(), ImageFormat.PNG)
    }

    /** The gradient's pixel (x, y), four unsigned channel values. */
    private fun gradientPixel(x: Int, y: Int): IntArray =
        intArrayOf(x and 0xFF, y and 0xFF, (x + y) and 0xFF, 255)

    private fun assertGradientPixel(image: Image, x: Int, y: Int, sourceX: Int, sourceY: Int) {
        val o = y * image.rowStride + x * 4
        val expected = gradientPixel(sourceX, sourceY)
        for (c in 0 until 4) {
            assertEquals(
                expected[c],
                image.pixels[o + c].toInt() and 0xFF,
                "pixel ($x,$y) channel $c must gather the encoded pixel ($sourceX,$sourceY)",
            )
        }
    }

    private fun assertContentDiffers(expected: ByteArray, actual: ByteArray, message: String) {
        assertTrue(expected.size == actual.size, "$message: the sizes must match to compare")
        var differing = 0
        for (i in expected.indices) if (expected[i] != actual[i]) differing++
        assertTrue(differing > 0, "$message: the bytes must differ (all ${expected.size} were equal)")
    }

    /** A source that hands out at most [maxChunk] bytes per read (the chunking independence). */
    private class CountingSource(private val data: ByteArray, private val maxChunk: Int) : RawSource {
        var consumed = 0
            private set
        override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
            val n = minOf(byteCount, maxChunk.toLong(), (data.size - consumed).toLong())
            if (n <= 0L) return -1L
            sink.write(data, consumed, consumed + n.toInt())
            consumed += n.toInt()
            return n
        }
        override fun close() {}
    }

    // ── the session contract ────────────────────────────────────────────────

    @Test
    fun sampledDecodeReportsTheDecodedSizeViaOutputSize() {
        // A 640×479 PNG: the target 320×240 walks to the IDENTITY (the divisor
        // 479/240 truncates to 1) — the decoded size is 640×479, NOT the
        // target, and NOT what the exact-size route would serve. The target
        // 320×239 walks to n = 2 — the decoded size is the ROUNDED 320×240,
        // still not the target. `ImageInfo.size` stays the encoded size.
        val bytes = gradientBytes(640, 479)
        ImageDecoder.open(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(320, 240))).use { session ->
            assertEquals(ImageSize(640, 479), session.info.size, "ImageInfo.size stays the ENCODED size")
            assertEquals(ImageSize(640, 479), session.outputSize(0), "the identity walk decodes at the encoded size")
        }
        ImageDecoder.open(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(320, 239))).use { session ->
            assertEquals(ImageSize(640, 479), session.info.size, "ImageInfo.size stays the ENCODED size")
            assertEquals(ImageSize(320, 240), session.outputSize(0), "the walk's ROUNDED size, not the target")
            val image = session.readFrame(0)
            assertEquals(ImageSize(320, 240), image.size, "the pixels have the reported decoded size")
        }
        // The decode entry point serves the same contract.
        val image = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(320, 239)))
        assertEquals(ImageSize(320, 240), image.size)
    }

    @Test
    fun sampledAndCropTogetherRefuse() {
        val thrown = assertFailsWith<IllegalArgumentException> {
            DecodeOptions(targetSize = ImageSize(100, 100), crop = IntRect(0, 0, 50, 50))
        }
        assertTrue(
            thrown.message!!.contains("mutually exclusive"),
            "the refusal must name the exclusion: ${thrown.message}",
        )
    }

    @Test
    fun theSampledTargetMustBePositive() {
        for (bad in listOf(ImageSize(0, 10), ImageSize(10, 0), ImageSize(-4, 10), ImageSize(0, 0))) {
            val thrown = assertFailsWith<IllegalArgumentException> {
                DecodeOptions(targetSize = bad)
            }
            assertTrue(
                thrown.message!!.contains("must be positive"),
                "the refusal must name the positivity rule: ${thrown.message}",
            )
        }
    }

    @Test
    fun targetLargerThanSourceIsIdentity() {
        // The full decode at the encoded size, byte-identical to the default
        // decode — on the gather route (PNG) and the native scaled route (JPEG).
        val png = gradientBytes(320, 200)
        val plain = ImageDecoder.decode(bufferOf(png))
        val identity = ImageDecoder.decode(bufferOf(png), DecodeOptions(targetSize = ImageSize(400, 300)))
        assertEquals(ImageSize(320, 200), identity.size)
        assertContentEquals(plain.pixels, identity.pixels, "a target above the source is the full decode")

        val jpeg = fixtureBytes("capture-2026-11/inputs/mandrill_h1v1.jpg")
        val plainJpeg = ImageDecoder.decode(bufferOf(jpeg))
        assertEquals(ImageSize(512, 512), plainJpeg.size)
        val identityJpeg = ImageDecoder.decode(bufferOf(jpeg), DecodeOptions(targetSize = ImageSize(1024, 1024)))
        assertEquals(ImageSize(512, 512), identityJpeg.size, "the identity serves the encoded size")
        assertContentEquals(plainJpeg.pixels, identityJpeg.pixels, "the identity is a true identity on JPEG")
    }

    @Test
    fun theIntentWinsOverExplicitOutputSize() {
        // Both set: the sampled intent wins, outputSize is ignored (the
        // documented redundancy — never a silent composition).
        val bytes = gradientBytes(640, 479)
        val session = ImageDecoder.open(
            bufferOf(bytes),
            DecodeOptions(targetSize = ImageSize(320, 239), outputSize = ImageSize(100, 100)),
        )
        session.use {
            assertEquals(ImageSize(320, 240), it.outputSize(0), "the intent's decoded size, not the exact target")
        }
    }

    // ── JPEG: the native DCT scaled route ───────────────────────────────────

    @Test
    fun jpegSampledGoesThroughTheNativeScaledRoute() {
        val bytes = fixtureBytes("capture-2026-11/inputs/mandrill_h1v1.jpg")

        // The exact landing: the walk 512→256 is n = 2, decoded 256×256; the
        // native 4/8 fraction lands exactly on it (no cut). The sampled bytes
        // equal the exact-target route's — the same native scaled configure,
        // the fraction machinery is shared (the review-focus pin: the sampled
        // selection must pick the fraction the native scaled decode serves).
        val sampled = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(256, 256)))
        assertEquals(ImageSize(256, 256), sampled.size)
        val exact = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(outputSize = ImageSize(256, 256)))
        assertEquals(ImageSize(256, 256), exact.size)
        assertContentEquals(exact.pixels, sampled.pixels, "the exact landing rides the same native scaled decode")

        // The cut case: the walk 512→130 stops at n = 3 (the decoded size is
        // the rounded 171×171), the 3/8 fraction produces 192×192, and the
        // centered cut reaches 171×171. The sampled bytes again equal the
        // exact-target route at the DECODED size — and differ from the full
        // decode's phase gather (the DCT scaled decode actually engaged).
        val sampledCut = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(130, 130)))
        assertEquals(ImageSize(171, 171), sampledCut.size, "the walk's rounded decoded size (round(512/3))")
        val exactCut = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(outputSize = ImageSize(171, 171)))
        assertEquals(ImageSize(171, 171), exactCut.size)
        assertContentEquals(exactCut.pixels, sampledCut.pixels, "the cut rides the same native scaled decode")

        // The DCT scaled decode ≠ point sampling: gather the FULL decode at
        // the walk's grid and require a difference (the native route engaged;
        // a box-filter or point-sample substitute would land elsewhere).
        val full = ImageDecoder.decode(bufferOf(bytes))
        assertEquals(ImageSize(512, 512), full.size)
        val gathered = ByteArray(256 * 256 * 4)
        for (y in 0 until 256) {
            for (x in 0 until 256) {
                val s = ((y * 2 + 1) * 512 + (x * 2 + 1)) * 4
                val d = (y * 256 + x) * 4
                for (c in 0 until 4) gathered[d + c] = full.pixels[s + c]
            }
        }
        assertContentDiffers(gathered, sampled.pixels, "the native scaled decode must differ from the phase gather")
    }

    // ── PNG (still): the phase gather through the native session ────────────

    @Test
    fun pngSampledGathersAtThePhase() {
        // 640×479 toward 320×239: n = 2, decoded 320×240 — the phase grid
        // (x·n + n/2, y·n + n/2); the rounded height indexes 479 on the last
        // row and clamps to the edge (478).
        val bytes = gradientBytes(640, 479)
        val image = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(320, 239)))
        assertEquals(ImageSize(320, 240), image.size)
        for (y in listOf(0, 1, 5, 120, 238, 239)) {
            val sourceY = minOf(y * 2 + 1, 478)
            for (x in listOf(0, 1, 7, 319)) {
                assertGradientPixel(image, x, y, minOf(x * 2 + 1, 639), sourceY)
            }
        }
        // The BGRA buffer request: the same gather, channel-swapped on
        // delivery (the swap covers the gathered rows).
        val bgra = ImageDecoder.decode(
            bufferOf(bytes),
            DecodeOptions(targetSize = ImageSize(320, 239), pixelFormat = PixelFormat.BGRA_8888),
        )
        assertEquals(ImageSize(320, 240), bgra.size)
        val o = bgra.rowStride + 4 // pixel (1, 1)
        val expected = gradientPixel(3, 3)
        assertEquals(expected[2], bgra.pixels[o].toInt() and 0xFF, "BGRA byte 0 is the source blue")
        assertEquals(expected[1], bgra.pixels[o + 1].toInt() and 0xFF, "BGRA byte 1 is the source green")
        assertEquals(expected[0], bgra.pixels[o + 2].toInt() and 0xFF, "BGRA byte 2 is the source red")
        assertEquals(expected[3], bgra.pixels[o + 3].toInt() and 0xFF, "BGRA byte 3 is the source alpha")

        // The re-delivery: a second readFrame replays byte-identically.
        ImageDecoder.open(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(320, 239))).use { session ->
            val first = session.readFrame(0)
            val second = session.readFrame(0)
            assertContentEquals(first.pixels, second.pixels, "the re-read replays the gathered rows byte-identically")
        }
        // The chunking independence: a source that hands out one byte at a
        // time decodes to the same gathered bytes.
        val whole = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(320, 239)))
        val byteAtATime = ImageDecoder.decode(CountingSource(bytes, 1), DecodeOptions(targetSize = ImageSize(320, 239)))
        assertEquals(ImageSize(320, 240), byteAtATime.size)
        assertContentEquals(whole.pixels, byteAtATime.pixels, "the gather is chunking-independent")
    }

    @Test
    fun truncatedPngSettlesWithTheGatheredTruth() {
        // The decoded prefix delivers the gathered rows FULLY derived from it
        // (the prefix rule): the partial image's rows are a prefix of the full
        // decode's gathered rows, byte-for-byte.
        val bytes = gradientBytes(640, 479)
        val full = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(320, 239)))
        val cut = bytes.copyOfRange(0, bytes.size / 2)
        val session = ImageDecoder.open(
            bufferOf(cut),
            DecodeOptions(targetSize = ImageSize(320, 239), incomplete = IncompletePolicy.ACCEPT_PARTIAL),
        )
        session.use {
            val size = it.outputSize(0)
            assertEquals(ImageSize(320, 240), size)
            val buffer = ImageBuffer(size)
            var incomplete: ReadResult.Incomplete? = null
            while (true) {
                when (val read = it.read(buffer, 0)) {
                    is ReadResult.Rows -> continue
                    is ReadResult.Complete -> break
                    is ReadResult.Incomplete -> {
                        incomplete = read
                        break
                    }
                }
            }
            val partial = requireNotNull(incomplete) { "the truncated decode must settle incomplete" }
            assertTrue(partial.decodedRows in 1 until 240, "the gathered prefix is non-empty: ${partial.decodedRows}")
            assertEquals(
                DecodeError.TRUNCATED,
                partial.reason,
                "the settle reports the stream truth",
            )
            // The delivered prefix equals the full gather's prefix (the rows
            // fully derived from the decoded source rows).
            val rowBytes = partial.decodedRows * size.width * 4
            assertContentEquals(
                full.pixels.copyOf(rowBytes),
                buffer.pixels.copyOf(rowBytes),
                "the gathered prefix is a byte prefix of the whole gather",
            )
        }
    }

    // ── GIF: the walk per frame, the nearest-pick gather ────────────────────

    @Test
    fun gifSampledWalksPerFrame() {
        // flightAnim 320×240 toward 27×19: the walk lands n = 12 and decodes
        // 27×20 (the Task-1 pin, through the session). The frames share the
        // canvas, so the walk runs per frame to the same size.
        val bytes = fixtureBytes("capture-2026-11/inputs/flightAnim.gif")
        ImageDecoder.open(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(27, 19))).use { session ->
            assertEquals(ImageSize(27, 20), session.outputSize(0), "frame 0: the walk's decoded size")
            assertEquals(ImageSize(27, 20), session.outputSize(1), "frame 1: the walk per frame")
            val image = session.readFrame(0)
            assertEquals(ImageSize(27, 20), image.size)
            // The nearest-pick gather (the animation route): the pixel (x, y)
            // is the full decode's pixel at ceil((2x+1)·320/54)−1, ceil((2y+1)·240/40)−1.
            val full = ImageDecoder.decode(bufferOf(bytes))
            assertEquals(ImageSize(320, 240), full.size)
            for (y in listOf(0, 3, 10, 19)) {
                val sourceY = nearestPick(y, 20, 240)
                for (x in listOf(0, 1, 13, 26)) {
                    val sourceX = nearestPick(x, 27, 320)
                    val s = (sourceY * 320 + sourceX) * 4
                    val d = (y * 27 + x) * 4
                    for (c in 0 until 4) {
                        assertEquals(
                            full.pixels[s + c],
                            image.pixels[d + c],
                            "frame pixel ($x,$y) channel $c must pick the encoded pixel ($sourceX,$sourceY)",
                        )
                    }
                }
            }
        }
    }

    // ── BMP/WBMP/ICO: the phase gather through the engines ──────────────────

    @Test
    fun bmpSampledGathersAtThePhase() {
        // randPixels 8×8 toward 3×3: the walk lands n = 3 exactly (round(8/3) = 3).
        val bytes = fixtureBytes("capture-2026-11/inputs/randPixels.bmp")
        val full = ImageDecoder.decode(bufferOf(bytes))
        assertEquals(ImageSize(8, 8), full.size)
        val sampled = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(3, 3)))
        assertEquals(ImageSize(3, 3), sampled.size)
        for (y in 0 until 3) {
            for (x in 0 until 3) {
                val s = ((y * 3 + 1) * 8 + (x * 3 + 1)) * 4
                val d = (y * 3 + x) * 4
                for (c in 0 until 4) {
                    assertEquals(
                        full.pixels[s + c],
                        sampled.pixels[d + c],
                        "BMP pixel ($x,$y) channel $c must gather the encoded pixel (${x * 3 + 1},${y * 3 + 1})",
                    )
                }
            }
        }
    }

    @Test
    fun wbmpSampledGathersAtThePhaseWithTheEdgeClamp() {
        // A synthesized 9×7 WBMP toward 3×3: the walk stops at n = 2 (the
        // divisor 3 drops the rounded height 7/3 = 2 UNDER the target — the
        // walk never goes under), so the decoded size is the rounded 5×4.
        // The phase grid then clamps on BOTH axes: the last column indexes 9
        // of a 9-wide source and the last row indexes 7 of a 7-row source.
        val width = 9
        val height = 7
        val data = ByteArray(((width + 7) / 8) * height) { (it * 37 + 11).toByte() }
        val bytes = wbmpBytes(width, height, data)
        val full = ImageDecoder.decode(bufferOf(bytes))
        assertEquals(ImageSize(width, height), full.size)
        val sampled = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(3, 3)))
        assertEquals(ImageSize(5, 4), sampled.size, "the walk's rounded size (round(9/2)×round(7/2))")
        for (y in 0 until 4) {
            val sourceY = minOf(y * 2 + 1, height - 1)
            for (x in 0 until 5) {
                val sourceX = minOf(x * 2 + 1, width - 1)
                val s = (sourceY * width + sourceX) * 4
                val d = (y * 5 + x) * 4
                for (c in 0 until 4) {
                    assertEquals(
                        full.pixels[s + c],
                        sampled.pixels[d + c],
                        "WBMP pixel ($x,$y) channel $c must gather the clamped pixel ($sourceX,$sourceY)",
                    )
                }
            }
        }
    }

    @Test
    fun icoSampledGathersTheServedEntry() {
        // The ICO's served entry walks and gathers at the phase like any
        // still format (the per-entry geometry drives the walk).
        val bytes = fixtureBytes("images/ico.mixed.ico")
        val encoded = ImageDecoder.probe(bufferOf(bytes)).size
        val target = ImageSize(encoded.width / 4 + 1, encoded.height / 4 + 1)
        val n = Resampler.computeSampleSize(encoded.width, encoded.height, target.width, target.height)
        val (outW, outH) = Resampler.sampledSize(encoded.width, encoded.height, n)
        val full = ImageDecoder.decode(bufferOf(bytes))
        assertEquals(encoded, full.size)
        val sampled = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(targetSize = target))
        assertEquals(ImageSize(outW, outH), sampled.size, "the walk's decoded size through the session")
        for (y in 0 until outH) {
            val sourceY = minOf(y * n + n / 2, encoded.height - 1)
            for (x in 0 until outW) {
                val sourceX = minOf(x * n + n / 2, encoded.width - 1)
                val s = (sourceY * encoded.width + sourceX) * 4
                val d = (y * outW + x) * 4
                for (c in 0 until 4) {
                    assertEquals(
                        full.pixels[s + c],
                        sampled.pixels[d + c],
                        "ICO pixel ($x,$y) channel $c must gather the phase pixel ($sourceX,$sourceY)",
                    )
                }
            }
        }
    }

    // ── WebP: the format never samples ──────────────────────────────────────

    @Test
    fun webpNeverSamples() {
        // The intent is accepted and answered with the full decode: the
        // identity at every target (static and animated).
        val bytes = fixtureBytes("images/webp.lossy.webp")
        val plain = ImageDecoder.decode(bufferOf(bytes))
        assertEquals(ImageSize(6, 2), plain.size)
        val sampled = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(3, 1)))
        assertEquals(ImageSize(6, 2), sampled.size, "WebP answers the intent with the full decode")
        assertContentEquals(plain.pixels, sampled.pixels, "the WebP answer is the identity")

        val animated = fixtureBytes("images/webp.animated.webp")
        ImageDecoder.open(bufferOf(animated), DecodeOptions(targetSize = ImageSize(3, 1))).use { session ->
            assertEquals(ImageSize(6, 2), session.outputSize(0), "frame 0 stays full-size")
            assertEquals(ImageSize(6, 2), session.outputSize(1), "frame 1 stays full-size")
        }
    }

    // ── APNG: the animated native row-skip route ────────────────────────────

    @Test
    fun animatedPngRidesTheNativeSampledRoute() {
        // png.anim.two.png is a 12×12 canvas with a full-frame default image
        // and an 8×8 rect at (4, 4). The target 5×5 walks to n = 2 (the
        // rounded 6×6); the target 8×8 would be the walk's identity (a 12×12
        // canvas cannot serve 8×8: the divisor 1 answers 12×12 ≥ 8×8).
        val bytes = fixtureBytes("images/png.anim.two.png")
        val full = ImageDecoder.decode(bufferOf(bytes))
        assertEquals(ImageSize(12, 12), full.size)
        ImageDecoder.open(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(5, 5))).use { session ->
            assertEquals(ImageSize(12, 12), session.info.size, "ImageInfo.size stays the ENCODED canvas")
            assertEquals(2, session.info.frameCount)
            assertEquals(ImageSize(6, 6), session.outputSize(0), "frame 0: the sampled canvas")
            assertEquals(ImageSize(6, 6), session.outputSize(1), "frame 1: the same sampled canvas")
            val buffer = ImageBuffer(ImageSize(6, 6))
            session.read(buffer, 0)
            // Frame 0's sampled pixels are the phase grid of the full frame:
            // pixel (x, y) is the canvas pixel (2x+1, 2y+1) (the tail clamps).
            for (y in listOf(0, 3, 5)) {
                val sourceY = minOf(y * 2 + 1, 11)
                for (x in listOf(0, 2, 5)) {
                    val sourceX = minOf(x * 2 + 1, 11)
                    val s = (sourceY * 12 + sourceX) * 4
                    val d = (y * 6 + x) * 4
                    for (c in 0 until 4) {
                        assertEquals(
                            full.pixels[s + c],
                            buffer.pixels[d + c],
                            "frame 0 pixel ($x,$y) channel $c must gather the canvas pixel ($sourceX,$sourceY)",
                        )
                    }
                }
            }
        }
    }

    // ── the nearest pick: the integer form vs the recipe's float32 ──────────

    /**
     * The GIF route's nearest pick is the EXACT rational
     * `ceil((2·index+1)·source / (2·dst)) − 1` (the nearest texel, the
     * left/above one on an exact hit). The recipe it ports computed the
     * quotient in float32 with a double rounding (`1f / (dw/ow)` first), and
     * the sweep below MEASURES where that rounding crosses a ceiling: the
     * float32 lands a few ULPs ABOVE an exact integer on 118 of the 357 208
     * indices of this domain (0.033 % — first: source 22, divisor 3, dst 7,
     * index 3: exact 11.0, float32 11.000004, ceil jumps, the pick moves one
     * texel). kodec keeps the exact rational (the no-float discipline binds
     * the production gather); the byte-level arbitration against the
     * predecessor captures is the sampled plan's dedicated task, which
     * re-anchors the pins wherever this measured divergence touches them.
     * The asserted count is the pin: a silent drift of either form fails.
     */
    @Test
    fun theNearestPickMatchesTheFloat32RecipeOverTheDecodedDomain() {
        fun pickFloat(index: Int, dst: Int, source: Int): Int =
            kotlin.math.ceil((index + 0.5f) * (1f / (dst.toFloat() / source.toFloat()))).toInt() - 1

        var requests = 0L
        var mismatches = 0
        var first: String? = null
        for (source in 1..512) {
            for (n in 1..8) {
                val dst = maxOf(1, Math.round(source.toFloat() / n))
                for (index in 0 until dst) {
                    requests++
                    val expected = pickFloat(index, dst, source)
                    val actual = nearestPick(index, dst, source)
                    if (expected != actual && first == null) {
                        first = "source $source divisor $n dst $dst index $index: float32 $expected vs integer $actual"
                    }
                    if (expected != actual) mismatches++
                }
            }
        }
        println("NEAREST-PICK SWEEP: $requests requests, $mismatches mismatches" + (first?.let { " — FIRST: $it" } ?: ""))
        assertEquals(357_208L, requests, "the sweep domain must stay whole")
        assertEquals(118, mismatches, "the measured float32 divergence (the exact rational is kodec's pick)")
    }

    // ── the WBMP byte builder (the spec layout, SkWbmpCodec) ────────────────

    private fun multibyte(v: Int): ByteArray {        val groups = mutableListOf<Int>()
        var value = v
        do {
            groups.add(value and 0x7F)
            value = value ushr 7
        } while (value > 0)
        val out = mutableListOf<Byte>()
        for (i in groups.indices.reversed()) {
            var group = groups[i]
            if (i > 0) group = group or 0x80
            out.add(group.toByte())
        }
        return out.toByteArray()
    }

    private fun wbmpBytes(width: Int, height: Int, data: ByteArray): ByteArray =
        byteArrayOf(0x00, 0x00) + multibyte(width) + multibyte(height) + data
}
