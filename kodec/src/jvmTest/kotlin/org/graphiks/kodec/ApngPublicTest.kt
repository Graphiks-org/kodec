package org.graphiks.kodec

import kotlinx.io.Buffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kodec.internal.jvm.KodecLibrary

/**
 * The animated PNG (acTL/fcTL/fdAT) through the PUBLIC API — the K3 round:
 * `ImageDecoder.open` reports the animation's header facts (frame count,
 * repetition — the acTL precedes IDAT, a D6 header fact), `frames` carries
 * the native fcTL table mapped to the public [FrameInfo] shapes (the same
 * mapping the animated-WebP path uses), and `readFrame(i)` delivers each
 * frame's RAW rect pixels into the canvas-size image (the compositor is the
 * consumer's job — Phase B).
 *
 * The fixtures are `scripts/gen_apng_fixtures.py`'s hand-assembled chunks
 * (the committed bytes are the pin; the pixel pins come from that
 * generator). The static twin doubles as the static-invariance proof: the
 * SAME image without the animation chunks keeps every static verdict, and
 * the animation's frame 0 is byte-identical to it (which is also the
 * original-oracle `png.animated` golden — the oracle's whole-animation view
 * is kodec's base frame). Repetition: num_plays is the TOTAL play count,
 * and the public value is EXTRA loop iterations (0 → REPEAT_FOREVER,
 * N → N−1) — the WebP sibling's semantics.
 */
class ApngPublicTest {

    private fun dataDir(): String = requireNotNull(System.getProperty("kodec.test.data"))

    private fun fixture(name: String): ByteArray =
        Files.readAllBytes(Path.of(dataDir(), "images", name))

    private fun bufferOf(bytes: ByteArray): Buffer = Buffer().apply { write(bytes, 0, bytes.size) }

    private fun assumeLibrary() {
        org.junit.Assume.assumeTrue(
            "libkodec unavailable: set KODEC_NATIVE_LIB to the built library (kodec-native/build/native)",
            KodecLibrary.isAvailable(),
        )
    }

    @Test
    fun animationCarriesTheNativeFrameTable() {
        assumeLibrary()
        ImageDecoder.open(bufferOf(fixture("png.anim.three.png"))).use { session ->
            assertEquals(3, session.info.frameCount)
            assertEquals(3, session.frames.size)
            assertEquals(1, session.repetitionCount, "num_plays 2 → one EXTRA loop (total plays − 1)")
            val expected = listOf(
                100.milliseconds to IntRect(0, 0, 12, 12) to (Disposal.NONE to Blend.SOURCE),
                10.milliseconds to IntRect(0, 0, 12, 6) to (Disposal.TO_BACKGROUND to Blend.OVER),
                70.milliseconds to IntRect(2, 2, 10, 10) to (Disposal.RESTORE_PREVIOUS to Blend.OVER),
            )
            for ((index, frame) in session.frames.withIndex()) {
                val (durationAndBounds, disposalAndBlend) = expected[index]
                val (duration, bounds) = durationAndBounds
                val (disposal, blend) = disposalAndBlend
                assertEquals(index, frame.index)
                assertEquals(duration, frame.duration, "frame $index duration (delay num/den·1000, den 0 → 100)")
                assertEquals(bounds, frame.bounds, "frame $index bounds")
                assertEquals(disposal, frame.disposal, "frame $index disposal (dispose_op → kdc_disposal)")
                assertEquals(blend, frame.blend, "frame $index blend (blend_op → kdc_blend)")
                assertEquals(null, frame.requiredFrame, "APNG frames are independent")
            }
        }
    }

    @Test
    fun repetitionMapsNumPlays() {
        assumeLibrary()
        // num_plays is the TOTAL play count (the APNG spec); the public
        // repetition is EXTRA loop iterations, the WebP sibling's
        // semantics (the controller ruling): 0 → REPEAT_FOREVER, N → N−1.
        assertEquals(REPEAT_FOREVER, ImageDecoder.open(bufferOf(fixture("png.anim.two.png"))).use { it.repetitionCount },
            "num_plays 0 → REPEAT_FOREVER")
        assertEquals(1, ImageDecoder.open(bufferOf(fixture("png.anim.three.png"))).use { it.repetitionCount },
            "num_plays 2 → one extra loop")
        assertEquals(6, ImageDecoder.open(bufferOf(fixture("png.anim.plays7.png"))).use { it.repetitionCount },
            "num_plays 7 → six extra loops")
    }

    @Test
    fun oneFrameFirstLayoutCarriesItsDeclaredDuration() {
        assumeLibrary()
        // The C2 fill: the one-frame FIRST layout (the default image declared
        // by its pre-IDAT fcTL — png.anim.defaultimage.png, delay 1/1) reports
        // the DECLARED duration on the public frame, the same value the
        // end-of-stream table serves. Before the fill the streaming session
        // synthesized this frame with 0: the declared 1000 ms never surfaced.
        ImageDecoder.open(bufferOf(fixture("png.anim.defaultimage.png"))).use { session ->
            assertEquals(1, session.info.frameCount)
            assertEquals(1, session.frames.size)
            val frame = session.frames.single()
            assertEquals(0, frame.index)
            assertEquals(1000.milliseconds, frame.duration, "the fcTL's declared delay flows to the default-image frame")
            assertEquals(IntRect(0, 0, 12, 12), frame.bounds, "the default image spans the canvas")
            assertEquals(Disposal.NONE, frame.disposal)
            assertEquals(Blend.SOURCE, frame.blend)
        }
        // The no-declaration guard (the plan's review focus): a fixture
        // WITHOUT a fcTL duration keeps 0 — the static twin (no acTL at all)
        // and stillonly (the same first layout, its fcTL declaring 0/0 → the
        // APNG convention's 100 ms denominator with a 0 numerator = 0 ms).
        ImageDecoder.open(bufferOf(fixture("png.anim.statictwin.png"))).use { session ->
            assertEquals(0.milliseconds, session.frames.single().duration, "no declaration, no duration")
        }
        ImageDecoder.open(bufferOf(fixture("png.anim.stillonly.png"))).use { session ->
            assertEquals(0.milliseconds, session.frames.single().duration, "the declared 0/0 stays 0 ms")
        }
    }

    @Test
    fun framesDeliverTheirRawRectPixels() {
        assumeLibrary()
        ImageDecoder.open(bufferOf(fixture("png.anim.two.png"))).use { session ->
            assertEquals(-1, session.repetitionCount)
            // Frame 0: the base image — byte-identical to the static twin's
            // decode (and to the original-oracle png.animated golden).
            val base = session.readFrame(0)
            assertEquals(ImageSize(12, 12), base.size)
            // The generator pin: the base image's first pixel.
            assertEquals(0x40, base.pixels[0].toInt() and 0xFF)
            assertEquals(0x99, base.pixels[1].toInt() and 0xFF)
            assertEquals(0xb1, base.pixels[2].toInt() and 0xFF)
            ImageDecoder.open(bufferOf(fixture("png.anim.statictwin.png"))).use { twin ->
                assertEquals(1, twin.info.frameCount, "the static twin is not animated")
                assertEquals(0, twin.repetitionCount)
                assertContentEquals(twin.readFrame(0).pixels, base.pixels,
                    "frame 0 == the same image without the animation chunks")
            }
            // Frame 1: its RAW 8×8 rect pixels at (4,4) — everything else
            // stays the zero fill (the compositor applies disposal/blend).
            val frame1 = session.readFrame(1)
            assertEquals(ImageSize(12, 12), frame1.size)
            val pixels = frame1.pixels
            // Generator pin: the rect's first row starts at (4,4).
            val at = { x: Int, y: Int -> Triple(
                pixels[(y * 12 + x) * 4].toInt() and 0xFF,
                pixels[(y * 12 + x) * 4 + 1].toInt() and 0xFF,
                pixels[(y * 12 + x) * 4 + 2].toInt() and 0xFF,
            ) }
            assertEquals(Triple(0x40, 0xf6, 0x84), at(4, 4), "frame 1 (4,4) — the generator's tinted noise")
            assertEquals(Triple(0xd1, 0x27, 0xe5), at(11, 4), "frame 1 (11,4) — the row's last pixel")
            assertEquals(Triple(0x45, 0xe0, 0xb5), at(11, 11), "frame 1 (11,11) — the rect's last pixel")
            // Everything outside the rect: the zero fill.
            for (y in 0 until 4) for (x in 0 until 12) {
                val p = (y * 12 + x) * 4
                assert(pixels[p] == 0.toByte() && pixels[p + 1] == 0.toByte() &&
                    pixels[p + 2] == 0.toByte() && pixels[p + 3] == 0.toByte()) {
                    "row $y must stay the zero fill outside the frame rect"
                }
            }
        }
    }

    @Test
    fun framesReadInAnyOrderOnOneSession() {
        assumeLibrary()
        ImageDecoder.open(bufferOf(fixture("png.anim.three.png"))).use { session ->
            val pixels = (0 until session.info.frameCount).map { session.readFrame(it).pixels }
            for (order in listOf(listOf(2, 0, 1, 2), listOf(1, 2, 0))) {
                for (index in order) {
                    assertContentEquals(pixels[index], session.readFrame(index).pixels,
                        "frame $index in order $order must be a deterministic re-decode")
                }
            }
        }
    }

    @Test
    fun truncatedContainerDeliversTheTruthfulPartialFrame() {
        assumeLibrary()
        ImageDecoder.open(
            bufferOf(fixture("png.anim.truncated.png")),
            DecodeOptions(incomplete = IncompletePolicy.ACCEPT_PARTIAL),
        ).use { session ->
            assertEquals(2, session.info.frameCount, "the acTL's declared count (a header fact)")
            val base = session.readFrame(0)
            assertEquals(true, base.isComplete, "the base frame's datastream is complete")
            val partial = session.readFrame(1)
            assertEquals(false, partial.isComplete, "the container ended inside frame 1's datastream")
            // Truthful rows: exactly the 3 rows the partial stream inflates.
            val pixels = partial.pixels
            assertEquals(Triple(0x40, 0xf6, 0x84), Triple(
                pixels[(4 * 12 + 4) * 4].toInt() and 0xFF,
                pixels[(4 * 12 + 4) * 4 + 1].toInt() and 0xFF,
                pixels[(4 * 12 + 4) * 4 + 2].toInt() and 0xFF,
            ), "the first decoded rect row")
            assertEquals(Triple(0xb9, 0xb1, 0xfa), Triple(
                pixels[(6 * 12 + 4) * 4].toInt() and 0xFF,
                pixels[(6 * 12 + 4) * 4 + 1].toInt() and 0xFF,
                pixels[(6 * 12 + 4) * 4 + 2].toInt() and 0xFF,
            ), "the third decoded rect row")
            assertEquals(0, pixels[(8 * 12 + 4) * 4].toInt(), "beyond the delivered rows: the zero fill")
        }
    }

    @Test
    fun malformedShapesRefuseWithCorrupt() {
        assumeLibrary()
        // These refuse through the probe (which drives to end of stream for
        // a shape whose verdict only settles there — the session-level
        // discipline: an acTL whose declared frame never arrived is
        // legally indeterminate pre-EOF and CORRUPT at the settled check):
        // a count above the spec's unsigned-int range, a sequence gap, an
        // acTL lying in a direction provable from the chunks themselves,
        // and Review Focus 3's first shape (an acTL, no fcTL anywhere).
        for (name in listOf(
            "png.anim.hugeframes.png",  // num_frames 2^32-1: outside the spec's range
            "png.anim.nofctl.png",      // an acTL, no fcTL anywhere
            "png.anim.seqgap.png",      // the fdAT sequence gap
            "png.anim.lying.more.png",  // num_frames 2, three fcTLs
            "png.anim.lying.fewer.png", // num_frames 3, two fcTLs, complete file
        )) {
            try {
                ImageDecoder.probe(bufferOf(fixture(name)))
                throw IllegalStateException("$name: probe must refuse a malformed animation")
            } catch (expected: ImageDecodingException) {
                assertEquals(DecodeError.CORRUPT, expected.reason, "$name must refuse as corrupt")
            }
        }
    }

    @Test
    fun layout2Frame0ReadsIdenticallyOnEveryCall() {
        assumeLibrary()
        // png.anim.staticnotframe.png (the spec's second layout): the sole
        // frame is an fdAT frame — NEVER the default image. Every
        // readFrame(0) call — first, second, after other frames — delivers
        // the frame's own pixels, identical (the N-1 pin).
        ImageDecoder.open(bufferOf(fixture("png.anim.staticnotframe.png"))).use { session ->
            assertEquals(1, session.info.frameCount)
            val first = session.readFrame(0)
            assertEquals(ImageSize(12, 12), first.size)
            // The generator pin: the frame's tinted first row (never the
            // default image's 4099b1ff…).
            assertEquals(0x9a, first.pixels[0].toInt() and 0xFF)
            assertEquals(0x2f, first.pixels[1].toInt() and 0xFF)
            assertEquals(0xcf, first.pixels[2].toInt() and 0xFF)
            assertEquals(0, first.pixels[6 * 12 * 4], "row 6 is outside the frame rect: the zero fill")
            for (pass in 0 until 3) {
                val again = session.readFrame(0)
                assertContentEquals(first.pixels, again.pixels, "readFrame(0) call ${pass + 2} must be identical")
            }
        }
    }

    @Test
    fun interlacedAnimationRefusesAsUnsupported() {
        assumeLibrary()
        try {
            ImageDecoder.probe(bufferOf(fixture("png.anim.interlaced.png")))
            throw IllegalStateException("probe must refuse an interlaced animation")
        } catch (expected: ImageDecodingException) {
            assertEquals(DecodeError.UNSUPPORTED_FEATURE, expected.reason,
                "a valid animation over an interlaced base is the unmanaged-feature verdict")
        }
    }

    @Test
    fun outputSizeServesEveryFrameOfAnAnimatedPng() {
        assumeLibrary()
        // The animated PNG takes the whole-input path publicly (the frame
        // table is end-of-stream gated): every frame's output size is the
        // encoded canvas, requestable in any order.
        ImageDecoder.open(bufferOf(fixture("png.anim.three.png"))).use { session ->
            for (frame in listOf(2, 0, 1, 0)) {
                assertEquals(ImageSize(12, 12), session.outputSize(frame), "frame $frame output size")
            }
        }
    }
}
