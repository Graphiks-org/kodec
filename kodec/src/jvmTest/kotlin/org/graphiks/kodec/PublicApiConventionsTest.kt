package org.graphiks.kodec

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlin.time.Duration.Companion.milliseconds
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail
import org.graphiks.kodec.internal.jvm.KodecSession
import org.graphiks.kodec.internal.jvm.Output
import org.graphiks.kodec.internal.jvm.Status

/**
 * Task 4 — public conventions: exact sizing, partial renders, orientation
 * honoring, frames.
 *
 * The pixel oracle is the INTERNAL session driven with the SAME native
 * configure the documented rule derives (an independent mirror of the
 * adapter's selection — if the adapter misconfigures, the bytes differ):
 * identical [Output], identical engine, byte-for-byte comparison.
 */
class PublicApiConventionsTest {

    private fun fixtureBytes(relative: String): ByteArray =
        Files.readAllBytes(Path.of(requireNotNull(System.getProperty("kodec.test.data")), relative))

    private fun bufferOf(bytes: ByteArray): Buffer = Buffer().apply { write(bytes, 0, bytes.size) }

    /**
     * The documented rule (DecodeOptions.outputSize KDoc), mirrored
     * independently: upscale clamp, then the native scale whose output most
     * closely contains the target (JPEG N/8 by least excess, ties coarser;
     * WebP static exact-proportional when the aspect is kept; PNG
     * unscaled), then the target cut out of the scaled output, centered
     * (floor of half the excess), then the user crop within the target.
     */
    private fun expectedOutput(format: Int, encoded: ImageSize, target: ImageSize?, crop: IntRect?): Output {
        if (target == null) {
            return Output(0, 0, 0, 0, crop?.left ?: 0, crop?.top ?: 0, crop?.width ?: 0, crop?.height ?: 0)
        }
        val tw = minOf(target.width, encoded.width)
        val th = minOf(target.height, encoded.height)
        var maxWidth = 0
        var maxHeight = 0
        var sw = encoded.width
        var sh = encoded.height
        if (format == 2) { // JPEG
            var bestN = 8
            var bestW = encoded.width
            var bestH = encoded.height
            var bestWaste = Long.MAX_VALUE
            for (n in 8 downTo 1) {
                val w = (encoded.width * n + 7) / 8
                val h = (encoded.height * n + 7) / 8
                if (w >= tw && h >= th) {
                    val waste = w.toLong() * h - tw.toLong() * th
                    if (waste < bestWaste) {
                        bestWaste = waste; bestW = w; bestH = h; bestN = n
                    }
                }
            }
            if (bestN < 8) {
                sw = bestW; sh = bestH; maxWidth = bestW; maxHeight = bestH
            }
        } else if (format == 3) { // WebP static
            val byW = tw < encoded.width
            val byH = th < encoded.height
            if (byW || byH) {
                val fit = if (byW && (!byH || tw.toLong() * encoded.height <= th.toLong() * encoded.width)) {
                    ImageSize(tw, ((encoded.height * tw + encoded.width / 2) / encoded.width))
                } else {
                    ImageSize(((encoded.width * th + encoded.height / 2) / encoded.height), th)
                }
                if (fit.width.coerceIn(1, tw) == tw && fit.height.coerceIn(1, th) == th) {
                    sw = tw; sh = th; maxWidth = tw; maxHeight = th
                }
            }
        } // format 1 (PNG): no engine scale
        val x = (sw - tw) / 2 + (crop?.left ?: 0)
        val y = (sh - th) / 2 + (crop?.top ?: 0)
        val w = crop?.width ?: tw
        val h = crop?.height ?: th
        return Output(0, maxWidth, maxHeight, 0, x, y, w, h)
    }

    /** The internal session's image for the SAME native configure — the oracle. */
    private fun internalDecode(bytes: ByteArray, output: Output): Image {
        val session = KodecSession.open()
        try {
            session.push(bytes, 0, bytes.size)
            session.eof()
            assertEquals(Status.Success, session.info().status)
            assertEquals(Status.Success, session.configure(output))
            val size = session.outputSize()
            assertEquals(Status.Success, size.status)
            val dims = requireNotNull(size.value)
            val buffer = ImageBuffer(ImageSize(dims.width, dims.height))
            while (true) {
                val read = session.read(buffer.pixels, stride = buffer.rowStride, maxRows = dims.height)
                if (read.status == Status.NeedInput || read.status == Status.Rows) continue
                return buffer.toImage()
            }
        } finally {
            session.close()
        }
    }

    /** The internal WHOLE-image read for the same bytes (default configure). */
    private fun internalWhole(bytes: ByteArray): ByteArray {
        val session = KodecSession.open()
        try {
            session.push(bytes, 0, bytes.size)
            session.eof()
            assertEquals(Status.Success, session.info().status)
            assertEquals(Status.Success, session.configure())
            val size = session.outputSize()
            assertEquals(Status.Success, size.status)
            val dims = requireNotNull(size.value)
            val buffer = ImageBuffer(ImageSize(dims.width, dims.height))
            while (true) {
                val read = session.read(buffer.pixels, stride = buffer.rowStride, maxRows = dims.height)
                if (read.status == Status.NeedInput || read.status == Status.Rows) continue
                return buffer.pixels
            }
        } finally {
            session.close()
        }
    }

    private fun assertExactTarget(relative: String, format: Int, target: ImageSize, crop: IntRect? = null) {
        val bytes = fixtureBytes(relative)
        val encoded = ImageDecoder.probe(bufferOf(bytes)).size
        val expected = expectedOutput(format, encoded, target, crop)
        val options = DecodeOptions(outputSize = target, crop = crop)
        val session = ImageDecoder.open(bufferOf(bytes), options)
        try {
            val produced = session.outputSize(0)
            val expectedSize = ImageSize(expected.cropWidth, expected.cropHeight)
            assertEquals(expectedSize, produced, "$relative target $target crop $crop: outputSize(frame)")
            val image = session.readFrame(0)
            assertEquals(expectedSize, image.size, "$relative target $target crop $crop: pixel size")
            val oracle = internalDecode(bytes, expected)
            assertContentEquals(oracle.pixels, image.pixels, "$relative target $target crop $crop: pixels")
        } finally {
            session.close()
        }
    }

    // ── Step 1: exact sizing ────────────────────────────────────────────────

    @Test
    fun jpegExactTargetsAreProducedExactly() {
        // 6×2 encoded. 3×1: the 1/2 fraction exactly (no waste). 2×1: 1/2
        // output cut. 5×2: 6/8 output cut. 6×2 and larger: identity (no
        // scaling requested, no upscale).
        for (target in listOf(
            ImageSize(3, 1),
            ImageSize(2, 1),
            ImageSize(5, 2),
            ImageSize(6, 2),
            ImageSize(12, 12), // clamp: upscale requests yield the encoded size
        )) {
            assertExactTarget("images/jpeg.rgb.jpeg", format = 2, target = target)
        }
    }

    @Test
    fun jpegExactTargetsBelowTheFinestScaleAreCropped() {
        // 17×33: 8×8 rides the 4/8 output (9×17, cut at (0,4)); 2×2 rides
        // the 1/8 output (3×5, cut at (0,1)) — below-finest stays exact.
        for (target in listOf(ImageSize(8, 8), ImageSize(2, 2), ImageSize(16, 32))) {
            assertExactTarget("jpeg-task6/tall-cut-1282.jpg", format = 2, target = target)
        }
    }

    @Test
    fun decodeEntryPointProducesTheExactTargetToo() {
        val bytes = fixtureBytes("images/jpeg.rgb.jpeg")
        val image = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(outputSize = ImageSize(2, 1)))
        assertEquals(ImageSize(2, 1), image.size)
    }

    @Test
    fun webpExactTargetsUseScalingWhenProportionalAndCropOtherwise() {
        // 6×2 lossy: 3×1 keeps the aspect → use_scaling exact; 3×2
        // (aspect-mismatch, clamped from 3×3) → unscaled centered cut.
        for (target in listOf(ImageSize(3, 1), ImageSize(3, 2))) {
            assertExactTarget("images/webp.lossy.webp", format = 3, target = target)
        }
    }

    @Test
    fun pngExactTargetsCutFromTheUnscaledOutput() {
        // PNG never scales: 4×2 of the 6×2 image is a centered cut.
        assertExactTarget("images/png.rgba.png", format = 1, target = ImageSize(4, 2))
    }

    @Test
    fun webpAspectMismatchIsAnUnscaledOneToOneCrop() {
        // M5 pip (native-faithful ruling): an aspect-mismatching WebP target
        // is a 1:1 crop of the encoded pixels at native resolution — the
        // image is cropped, not resized. Compared against a manual crop of
        // the PUBLIC full decode (no engine oracle: the semantics themselves).
        val bytes = fixtureBytes("images/webp.lossy.webp")
        val full = ImageDecoder.decode(bufferOf(bytes))
        assertEquals(ImageSize(6, 2), full.size)
        val image = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(outputSize = ImageSize(3, 2)))
        assertEquals(ImageSize(3, 2), image.size)
        val x = (6 - 3) / 2
        for (row in 0 until 2) {
            for (col in 0 until 3) {
                for (channel in 0 until 4) {
                    val from = (row * 6 + col + x) * 4 + channel
                    val to = (row * 3 + col) * 4 + channel
                    assertEquals(full.pixels[from], image.pixels[to], "pixel ($col,$row) channel $channel is the native-resolution source pixel")
                }
            }
        }
    }

    @Test
    fun userCropSelectsWithinTheExactTarget() {
        // 17×33 → target 8×8, crop {2,2,4,4} OF the target: the final image
        // is 4×4 — the combined rect in the 9×17 scaled output.
        assertExactTarget(
            "jpeg-task6/tall-cut-1282.jpg",
            format = 2,
            target = ImageSize(8, 8),
            crop = IntRect(left = 2, top = 2, right = 6, bottom = 6),
        )
    }

    @Test
    fun losslessJpegRefusesScalePubliclyButDecodesAtIdentity() {
        val bytes = fixtureBytes("images/jpeg.lossless.jpeg")
        val thrown = assertFailsWith<ImageDecodingException> {
            ImageDecoder.decode(bufferOf(bytes), DecodeOptions(outputSize = ImageSize(10, 10)))
        }
        assertEquals(DecodeError.UNSUPPORTED_FEATURE, thrown.reason)
        // A full-size target requests no scaling: the lossless decode works
        // and is byte-identical to the default decode.
        val identity = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(outputSize = ImageSize(20, 20)))
        assertEquals(ImageSize(20, 20), identity.size)
        val plain = ImageDecoder.decode(bufferOf(bytes))
        assertContentEquals(plain.pixels, identity.pixels, "the identity target is a true identity")
    }

    // ── Step 2: partial renders + HONOR ─────────────────────────────────────

    @Test
    fun partialPixelsMatchTheInternalRender() {
        // Truncated and corrupt-after-pixels cases: the public ACCEPT_PARTIAL
        // image renders byte-identically to the internal session's buffer
        // (decoded rows, partial interlace passes, zero fill beyond).
        val cases = listOf(
            "png-task5/interlace-truncate-93.png" to DecodeError.TRUNCATED,
            "jpeg-task6/tall-cut-1000.jpg" to DecodeError.TRUNCATED,
            "webp-task7/mode1-cut-32.webp" to DecodeError.CORRUPT,
        )
        for ((relative, reason) in cases) {
            val bytes = fixtureBytes(relative)
            val image = ImageDecoder.decode(
                CountingSource(bytes, 100),
                DecodeOptions(incomplete = IncompletePolicy.ACCEPT_PARTIAL),
            )
            assertTrue(!image.isComplete, "$relative must be incomplete")
            val internal = internalWhole(bytes)
            assertEquals(internal.size, image.pixels.size, "$relative buffer size")
            assertContentEquals(internal, image.pixels, "$relative partial render")
            // And the FAIL policy throws with the same reason.
            val thrown = assertFailsWith<ImageDecodingException> {
                ImageDecoder.decode(CountingSource(bytes, 100), DecodeOptions(incomplete = IncompletePolicy.FAIL))
            }
            assertEquals(reason, thrown.reason, "$relative FAIL reason")
        }
    }

    @Test
    fun honorAppliesTheExifTransform() {
        // orient=6 (ROTATE_90): dims swap; orient=3 (ROTATE_180): same dims.
        for ((relative, orientation, swaps) in listOf(
            Triple("jpeg-task6/exif-be.jpg", ExifOrientation.ROTATE_90, true),
            Triple("jpeg-task6/exif-root-priority.jpg", ExifOrientation.ROTATE_180, false),
            Triple("webp-task7/exif-surviving.webp", ExifOrientation.ROTATE_90, true),
        )) {
            val bytes = fixtureBytes(relative)
            val raw = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(orientation = OrientationPolicy.RAW))
            assertEquals(orientation, raw.orientation, "$relative RAW keeps the encoded stamp")
            val honored = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(orientation = OrientationPolicy.HONOR))
            assertEquals(ExifOrientation.NORMAL, honored.orientation, "$relative HONOR is upright")
            if (swaps) {
                assertEquals(ImageSize(raw.size.height, raw.size.width), honored.size, "$relative dims swap")
            } else {
                assertEquals(raw.size, honored.size, "$relative dims stay")
            }
            // HONOR is exactly the task-2 transform applied to the RAW output.
            val manual = raw.oriented(raw.orientation)
            assertEquals(honored.size, manual.size, "$relative transform size")
            assertContentEquals(manual.pixels, honored.pixels, "$relative transform pixels")
        }
    }

    @Test
    fun readFrameUnderHonorMatchesDecodeUnderHonor() {
        val bytes = fixtureBytes("jpeg-task6/exif-be.jpg")
        val session = ImageDecoder.open(bufferOf(bytes), DecodeOptions(orientation = OrientationPolicy.HONOR))
        try {
            val image = session.readFrame(0)
            assertEquals(ExifOrientation.NORMAL, image.orientation)
            assertEquals(ImageSize(2, 6), image.size)
            val decoded = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(orientation = OrientationPolicy.HONOR))
            assertContentEquals(decoded.pixels, image.pixels)
        } finally {
            session.close()
        }
    }

    @Test
    fun honorTargetInteractionMatchesTheKDoc() {
        // M4: the target and the crop resolve in ENCODED space, before the
        // EXIF transform — under HONOR the image is the transform of that
        // region (dims swapped for orientation 6).
        val bytes = fixtureBytes("jpeg-task6/exif-be.jpg")
        val options = DecodeOptions(
            outputSize = ImageSize(4, 2),
            orientation = OrientationPolicy.HONOR,
        )
        val session = ImageDecoder.open(bufferOf(bytes), options)
        try {
            assertEquals(ImageSize(4, 2), session.outputSize(0), "outputSize(frame) is encoded-space")
            val image = session.readFrame(0)
            assertEquals(ImageSize(2, 4), image.size, "HONOR swaps the region's dims (orient 6)")
            val raw = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(outputSize = ImageSize(4, 2)))
            val manual = raw.oriented(raw.orientation)
            assertEquals(ImageSize(2, 4), manual.size)
            assertContentEquals(manual.pixels, image.pixels, "HONOR(target) == RAW(target).oriented()")
        } finally {
            session.close()
        }
    }

    // ── Step 3: frames ──────────────────────────────────────────────────────

    @Test
    fun animatedWebpCarriesTheNativeFrameTable() {
        val session = ImageDecoder.open(bufferOf(fixtureBytes("images/webp.animated.webp")))
        try {
            assertEquals(2, session.frames.size, "two frames")
            assertEquals(-1, session.repetitionCount, "-1: without end")
            for ((index, frame) in session.frames.withIndex()) {
                assertEquals(index, frame.index)
                assertEquals(100.milliseconds, frame.duration, "frame $index duration")
                assertEquals(IntRect(0, 0, 6, 2), frame.bounds, "frame $index bounds")
                assertEquals(Disposal.NONE, frame.disposal, "frame $index disposal")
                assertEquals(Blend.SOURCE, frame.blend, "frame $index blend")
                assertEquals(null, frame.requiredFrame, "frame $index required")
            }
        } finally {
            session.close()
        }
    }

    @Test
    fun staticImagesCarryOneFrameAndZeroRepetitions() {
        for (relative in listOf("images/jpeg.rgb.jpeg", "images/png.rgba.png", "images/webp.lossy.webp")) {
            val session = ImageDecoder.open(bufferOf(fixtureBytes(relative)))
            try {
                assertEquals(1, session.frames.size, "$relative: one frame")
                assertEquals(0, session.frames[0].index)
                assertEquals(0, session.repetitionCount, "$relative: no repetition")
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun framesReadInAnyOrderMatchTheSkiaGoldens() {
        // M6 rework: the old fixture's two frames were pixel-identical (a
        // stale canvas passed). `required.webp` carries SEVEN distinct
        // frames — sub-rect fragments with disposal and requiredFrame
        // chains — and the Skia capture holds per-frame RGBA goldens
        // (capture-2026-11/pixels/webp-required-N.rgba). Every read order
        // on ONE session must reproduce the golden of the frame asked for.
        val bytes = fixtureBytes("capture-2026-11/inputs/required.webp")
        val pixelsDir = Path.of(requireNotNull(System.getProperty("kodec.test.data")), "capture-2026-11", "pixels")
        val session = ImageDecoder.open(bufferOf(bytes))
        try {
            // The frame table: index, duration, disposal, blend, bounds,
            // requiredFrame — the capture's frame list, independently.
            val expectedFrames = listOf<Triple<kotlin.time.Duration, IntRect, Int?>>(
                Triple(100.milliseconds, IntRect(0, 0, 100, 100), null),
                Triple(100.milliseconds, IntRect(0, 0, 75, 75), 0),
                Triple(100.milliseconds, IntRect(0, 0, 50, 50), 0),
                Triple(100.milliseconds, IntRect(0, 0, 60, 60), 0),
                Triple(100.milliseconds, IntRect(0, 0, 100, 100), null),
                Triple(100.milliseconds, IntRect(0, 0, 50, 50), 4),
                Triple(100.milliseconds, IntRect(0, 0, 75, 75), 4),
            )
            assertEquals(7, session.frames.size)
            assertEquals(0, session.repetitionCount, "the capture's loop count")
            for ((index, frame) in session.frames.withIndex()) {
                val (duration, bounds, required) = expectedFrames[index]
                assertEquals(duration, frame.duration, "frame $index duration")
                assertEquals(bounds, frame.bounds, "frame $index bounds")
                assertEquals(required, frame.requiredFrame, "frame $index requiredFrame")
            }
            // Forward, reverse, and scattered orders on the same session.
            val orders = listOf(
                listOf(0, 1, 2, 3, 4, 5, 6),
                listOf(6, 5, 4, 3, 2, 1, 0),
                listOf(3, 0, 6, 1, 4, 1),
            )
            for (order in orders) {
                for (index in order) {
                    val image = session.readFrame(index)
                    val golden = Files.readAllBytes(pixelsDir.resolve("webp-required-$index.rgba"))
                    // The goldens are the frame COMPOSITED on the 100×100
                    // canvas (that is what a read delivers); the bounds metas
                    // above carry the fragment rects.
                    assertEquals(100, image.size.width, "frame $index width")
                    assertEquals(100, image.size.height, "frame $index height")
                    assertContentEquals(golden, image.pixels, "frame $index in order $order must equal the Skia golden")
                }
            }
        } finally {
            session.close()
        }
    }

    @Test
    fun bufferReadsServeEveryFrameInTheExactSize() {
        val bytes = fixtureBytes("images/webp.animated.webp")
        val session = ImageDecoder.open(bufferOf(bytes))
        try {
            for (index in listOf(1, 0, 1)) { // reverse order, then repeat
                val size = session.outputSize(index)
                assertEquals(ImageSize(6, 2), size, "frame $index output size")
                val buffer = ImageBuffer(size)
                var complete = false
                while (!complete) {
                    when (session.read(buffer, index)) {
                        is ReadResult.Rows -> {}
                        ReadResult.Complete -> complete = true
                        is ReadResult.Incomplete -> fail("frame $index must complete")
                    }
                }
                val oracle = internalDecode(bytes, Output(index, 0, 0, 0, 0, 0, 6, 2))
                assertContentEquals(oracle.pixels, buffer.pixels, "frame $index buffer pixels")
            }
        } finally {
            session.close()
        }
    }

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
}
