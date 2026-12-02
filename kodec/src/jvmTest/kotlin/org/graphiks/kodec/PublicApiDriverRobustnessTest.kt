package org.graphiks.kodec

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import org.graphiks.kodec.internal.jvm.KodecSession
import org.graphiks.kodec.internal.jvm.Output
import org.graphiks.kodec.internal.jvm.Status

/**
 * T4 fix round — the driver under real-sized inputs and drained regions:
 * B1 (multi-segment source reads), B2 (regions that leave rows below the
 * cut), M1 (fresh rewrite after a partial read), M2 (the re-read replays
 * the decoded-row truth), M3 (degenerate crops rejected).
 *
 * The pixel oracle is the internal session at the same configure.
 */
class PublicApiDriverRobustnessTest {

    private fun fixtureBytes(relative: String): ByteArray =
        Files.readAllBytes(Path.of(requireNotNull(System.getProperty("kodec.test.data")), relative))

    private fun bufferOf(bytes: ByteArray): Buffer = Buffer().apply { write(bytes, 0, bytes.size) }

    /** A RawSource serving at most [maxChunk] bytes per read. */
    private class ChunkedSource(private val data: ByteArray, private val maxChunk: Int) : RawSource {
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

    /** The internal WHOLE-image read (default configure) — the byte oracle. */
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

    /** The internal session at an explicit configure — the byte oracle. */
    private fun internalAt(bytes: ByteArray, output: Output): ByteArray {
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
                return buffer.pixels
            }
        } finally {
            session.close()
        }
    }

    /** The documented JPEG selection, mirrored (least excess, ties coarser). */
    private fun jpegOutput(encoded: ImageSize, target: ImageSize, crop: IntRect? = null): Output {
        val tw = minOf(target.width, encoded.width)
        val th = minOf(target.height, encoded.height)
        var maxWidth = 0
        var maxHeight = 0
        var sw = encoded.width
        var sh = encoded.height
        var bestWaste = Long.MAX_VALUE
        var bestN = 8
        for (n in 8 downTo 1) {
            val w = (encoded.width * n + 7) / 8
            val h = (encoded.height * n + 7) / 8
            if (w >= tw && h >= th) {
                val waste = w.toLong() * h - tw.toLong() * th
                if (waste < bestWaste) {
                    bestWaste = waste; sw = w; sh = h
                    if (n < 8) { maxWidth = w; maxHeight = h }
                }
            }
        }
        val x = (sw - tw) / 2 + (crop?.left ?: 0)
        val y = (sh - th) / 2 + (crop?.top ?: 0)
        val w = crop?.width ?: tw
        val h = crop?.height ?: th
        return Output(0, maxWidth, maxHeight, 0, x, y, w, h)
    }

    // ── B1: large images, normal sources ────────────────────────────────────

    @Test
    fun largeJpegDecodesThroughEveryEntryPoint() {
        // 88 253 B — 8.7 kotlinx-io segments; a normal source delivers
        // 64 KiB reads (8 segments per move). Before the fix every entry
        // point failed (TRUNCATED); the public output must be byte-identical
        // to the internal session through each of them. (The T5 rider: one
        // > 64 KiB case per format — JPEG here from the capture corpus.)
        val bytes = fixtureBytes("capture-2026-11/inputs/mandrill_h1v1.jpg")
        assertTrue(bytes.size > 64 * 1024, "the fixture must cross chunk boundaries")
        val oracle = internalWhole(bytes)
        assertEquals(512, ImageDecoder.probe(bufferOf(bytes)).size.width)
        for ((label, source) in listOf(
            "decode(bytes)" to null,
            "decode(Buffer)" to bufferOf(bytes),
            "decode(64KiB source)" to ChunkedSource(bytes, 64 * 1024),
            "decode(8193B source)" to ChunkedSource(bytes, 8193),
        )) {
            val image = when (source) {
                null -> ImageDecoder.decode(bytes)
                else -> ImageDecoder.decode(source)
            }
            assertEquals(ImageSize(512, 512), image.size, label)
            assertTrue(image.isComplete, "$label must be complete")
            assertContentEquals(oracle, image.pixels, label)
        }
        // open + row reads.
        val session = ImageDecoder.open(ChunkedSource(bytes, 64 * 1024))
        try {
            val buffer = ImageBuffer(session.outputSize(0))
            var complete = false
            while (!complete) {
                when (session.read(buffer, 0)) {
                    is ReadResult.Rows -> {}
                    ReadResult.Complete -> complete = true
                    is ReadResult.Incomplete -> fail("the large image must complete")
                }
            }
            assertContentEquals(oracle, buffer.pixels, "open+read")
        } finally {
            session.close()
        }
    }

    @Test
    fun veryLargeJpegAcrossMultipleSourceReads() {
        // 155 023 B — two 64 KiB source reads and a multi-segment move.
        val bytes = fixtureBytes("capture-2026-11/inputs/brickwork-texture.jpg")
        val image = ImageDecoder.decode(bytes)
        assertEquals(ImageSize(512, 512), image.size)
        assertTrue(image.isComplete)
        assertContentEquals(internalWhole(bytes), image.pixels, "brickwork")
    }

    /** A deterministic noise PNG (220×220 RGBA) — beyond one segment AND beyond 64 KiB. */
    private fun noisePng(): ByteArray {
        val side = 220
        val image = java.awt.image.BufferedImage(side, side, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        var x = 0x9E3779B9.toInt()
        for (y in 0 until side) {
            for (col in 0 until side) {
                x = (x * 1103515245 + 12345).toInt()
                image.setRGB(col, y, x)
            }
        }
        val out = java.io.ByteArrayOutputStream()
        ImageIO.write(image, "png", out)
        val bytes = out.toByteArray()
        assertTrue(bytes.size > 64 * 1024, "the generated PNG must exceed 64 KiB: ${bytes.size}")
        return bytes
    }

    @Test
    fun largePngDecodesThroughNormalSources() {
        val bytes = noisePng()
        val oracle = internalWhole(bytes)
        for ((label, source) in listOf(
            "decode(bytes)" to null,
            "decode(8193B source)" to ChunkedSource(bytes, 8193),
        )) {
            val image = when (source) {
                null -> ImageDecoder.decode(bytes)
                else -> ImageDecoder.decode(source)
            }
            assertTrue(image.isComplete, label)
            assertContentEquals(oracle, image.pixels, label)
        }
    }

    /**
     * The committed WebP fixtures are all under one segment, which is
     * exactly why the silent-corruption case (B1: wrong pixels,
     * `isComplete = true`) survived: this builds a > 16 KiB VALID WebP by
     * reframing `webp.lossy.webp` into a VP8X container with a large ICCP
     * chunk, and asserts the public pixels against the internal session on
     * the SAME bytes.
     */
    @Test
    fun largeWebpIsNotSilentlyCorrupted() {
        val original = fixtureBytes("images/webp.lossy.webp")
        val bytes = withIccPadding(original, 66 * 1024)
        assertTrue(bytes.size > 64 * 1024, "the framed WebP must exceed 64 KiB: ${bytes.size}")
        val oracle = internalWhole(bytes)
        for ((label, source) in listOf(
            "decode(bytes)" to null,
            "decode(Buffer)" to bufferOf(bytes),
            "decode(8193B source)" to ChunkedSource(bytes, 8193),
        )) {
            val image = when (source) {
                null -> ImageDecoder.decode(bytes)
                else -> ImageDecoder.decode(source)
            }
            assertEquals(ImageSize(6, 2), image.size, label)
            assertTrue(image.isComplete, "$label must report completeness truthfully")
            assertContentEquals(oracle, image.pixels, "$label (silent-corruption guard)")
        }
    }

    /** Reframes a simple WebP into VP8X + a junk ICCP chunk of [pad] bytes. */
    private fun withIccPadding(bytes: ByteArray, pad: Int): ByteArray {
        fun u32le(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())
        fun u24le(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte())
        require(bytes.size >= 20 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF")
        var off = 12
        var vp8: ByteArray? = null
        var width = 0
        var height = 0
        while (off + 8 <= bytes.size) {
            val id = String(bytes, off, 4, Charsets.US_ASCII)
            val size = (bytes[off + 4].toInt() and 0xFF) or
                ((bytes[off + 5].toInt() and 0xFF) shl 8) or
                ((bytes[off + 6].toInt() and 0xFF) shl 16) or
                ((bytes[off + 7].toInt() and 0xFF) shl 24)
            val data = bytes.copyOfRange(off + 8, off + 8 + size)
            if (id == "VP8 ") {
                vp8 = data
                // VP8 bitstream: frame tag (3 bytes), then start code, then
                // the 14-bit widths at fixed offsets (lossy keyframe).
                width = ((data[6].toInt() and 0xFF) or ((data[7].toInt() and 0xFF) shl 8)) and 0x3FFF
                height = ((data[8].toInt() and 0xFF) or ((data[9].toInt() and 0xFF) shl 8)) and 0x3FFF
            }
            off += 8 + size + (size and 1)
        }
        val payload = requireNotNull(vp8) { "the source WebP carries no VP8 chunk" }
        val icc = ByteArray(pad)
        var x = 0x9E3779B9.toInt()
        for (i in icc.indices) {
            x = x * 1103515245 + 12345
            icc[i] = (x ushr 16).toByte()
        }
        val vp8x = byteArrayOf(0x20, 0, 0, 0) + u24le(width - 1) + u24le(height - 1) // ICC flag + canvas
        val out = java.io.ByteArrayOutputStream()
        fun chunk(id: String, data: ByteArray) {
            out.write(id.toByteArray(Charsets.US_ASCII))
            out.write(u32le(data.size))
            out.write(data)
            if (data.size and 1 == 1) out.write(0)
        }
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        val body = 4 + (8 + vp8x.size) + (8 + icc.size + (icc.size and 1)) + (8 + payload.size + (payload.size and 1)) + 8
        out.write(u32le(body))
        out.write("WEBP".toByteArray(Charsets.US_ASCII))
        chunk("VP8X", vp8x)
        chunk("ICCP", icc)
        chunk("VP8 ", payload)
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun ByteArray.sliceArrayOf(from: Int, toInclusive: Int): ByteArray =
        copyOfRange(from, toInclusive + 1)

    // ── B2: regions that leave rows below the cut ───────────────────────────

    @Test
    fun regionsBelowTheCutNeverCrashTheReadLoop() {
        // The review's table: crops that drain before the frame completes
        // used to hit `maxRows = 0` → IllegalArgumentException. Every case
        // decodes to the exact crop, byte-identical to the engine.
        val cases = listOf(
            Triple("jpeg-task6/tall-cut-1282.jpg", ImageSize(8, 8), null),
            Triple(
                "jpeg-task6/tall-cut-1282.jpg",
                ImageSize(8, 8),
                IntRect(left = 2, top = 2, right = 6, bottom = 6),
            ),
            Triple("jpeg-task6/tall-cut-1282.jpg", ImageSize(16, 32), null), // control: reaches the last row
            Triple("images/png.rgba.png", ImageSize(6, 1), null),
            Triple("png-task5/suffix-on-icc.png", ImageSize(3, 1), null),
        )
        for ((relative, target, crop) in cases) {
            val bytes = fixtureBytes(relative)
            val encoded = ImageDecoder.probe(bufferOf(bytes)).size
            val format = when {
                relative.endsWith(".jpg") -> 2
                else -> 1
            }
            val expected = expectedOutput(format, encoded, target, crop)
            val expectedSize = ImageSize(expected.cropWidth, expected.cropHeight)
            for (throttle in listOf(Int.MAX_VALUE, 100, 7, 1)) {
                val source = if (throttle == Int.MAX_VALUE) bufferOf(bytes) else ChunkedSource(bytes, throttle)
                val session = ImageDecoder.open(source, DecodeOptions(outputSize = target, crop = crop))
                try {
                    assertEquals(expectedSize, session.outputSize(0), "$relative $target@$throttle")
                    val image = session.readFrame(0)
                    assertEquals(expectedSize, image.size, "$relative $target@$throttle")
                    assertTrue(image.isComplete, "$relative $target@$throttle must complete")
                    assertContentEquals(internalAt(bytes, expected), image.pixels, "$relative $target@$throttle")
                } catch (e: IllegalArgumentException) {
                    fail("$relative $target@$throttle crashed the read loop: ${e.message}")
                } finally {
                    session.close()
                }
            }
        }
    }

    /** The documented rule, mirrored: JPEG rides its containing scale; PNG cuts unscaled. */
    private fun expectedOutput(format: Int, encoded: ImageSize, target: ImageSize, crop: IntRect?): Output {
        val tw = minOf(target.width, encoded.width)
        val th = minOf(target.height, encoded.height)
        if (format == 2) return jpegOutput(encoded, target, crop)
        val x = (encoded.width - tw) / 2 + (crop?.left ?: 0)
        val y = (encoded.height - th) / 2 + (crop?.top ?: 0)
        val w = crop?.width ?: tw
        val h = crop?.height ?: th
        return Output(0, 0, 0, 0, x, y, w, h)
    }

    @Test
    fun bigImageTargetSweepAcrossTheImage() {
        // 24 targets over a 512×512 photograph — every shape class,
        // including regions far above the bottom row. Exact sizes, exact
        // crops, no IllegalArgumentException.
        val bytes = fixtureBytes("capture-2026-11/inputs/brickwork-texture.jpg")
        val encoded = ImageSize(512, 512)
        val targets = listOf(
            ImageSize(1, 1), ImageSize(2, 2), ImageSize(16, 16), ImageSize(33, 33),
            ImageSize(63, 63), ImageSize(64, 48), ImageSize(97, 65), ImageSize(100, 75),
            ImageSize(125, 100), ImageSize(128, 96), ImageSize(128, 128), ImageSize(200, 150),
            ImageSize(250, 200), ImageSize(256, 192), ImageSize(300, 200), ImageSize(375, 250),
            ImageSize(400, 100), ImageSize(100, 400), ImageSize(511, 511), ImageSize(512, 1),
            ImageSize(1, 512), ImageSize(512, 512), ImageSize(513, 513), ImageSize(4000, 5000),
        )
        for (target in targets) {
            val expected = jpegOutput(encoded, target, null)
            val expectedSize = ImageSize(expected.cropWidth, expected.cropHeight)
            val session = ImageDecoder.open(bufferOf(bytes), DecodeOptions(outputSize = target))
            try {
                assertEquals(expectedSize, session.outputSize(0), "target $target")
                val image = session.readFrame(0)
                assertEquals(expectedSize, image.size, "target $target")
                assertTrue(image.isComplete, "target $target")
                assertContentEquals(internalAt(bytes, expected), image.pixels, "target $target")
            } finally {
                session.close()
            }
        }
    }

    // ── M1: a fresh rewrite after a partial read ────────────────────────────

    @Test
    fun readFrameAfterAPartialReadRewritesFromRow0() {
        val bytes = fixtureBytes("jpeg-task6/tall-cut-1282.jpg")
        val session = ImageDecoder.open(ChunkedSource(bytes, 7))
        try {
            // Start a read sequence and stop mid-frame.
            val buffer = ImageBuffer(session.outputSize(0))
            var sawRows = false
            while (!sawRows) {
                when (val result = session.read(buffer, 0)) {
                    is ReadResult.Rows -> if (result.count > 0) sawRows = true
                    ReadResult.Complete -> fail("the partial sequence must not complete first")
                    is ReadResult.Incomplete -> fail("unexpected Incomplete: $result")
                }
            }
            val partial = buffer.pixels.copyOf()
            // readFrame must NOT continue at the partial cursor.
            val image = session.readFrame(0)
            assertEquals(ImageSize(17, 33), image.size)
            assertTrue(image.isComplete)
            assertContentEquals(internalWhole(bytes), image.pixels, "readFrame after a partial read")
            // And the partial buffer itself keeps the rows it got.
            assertFalse(partial.contentEquals(image.pixels), "the partial buffer is not the full image")
        } finally {
            session.close()
        }
    }

    // ── M2: the re-read replays the decoded-row truth ───────────────────────

    @Test
    fun rereadingATruncatedFrameReplaysTheDecodedRows() {
        val bytes = fixtureBytes("jpeg-task6/tall-cut-1000.jpg")
        val session = ImageDecoder.open(
            ChunkedSource(bytes, 100),
            DecodeOptions(incomplete = IncompletePolicy.ACCEPT_PARTIAL),
        )
        try {
            val buffer = ImageBuffer(session.outputSize(0))
            val verdicts = mutableListOf<ReadResult.Incomplete>()
            val renders = mutableListOf<ByteArray>()
            for (round in 0 until 3) {
                var settled: ReadResult.Incomplete? = null
                while (settled == null) {
                    when (val result = session.read(buffer, 0)) {
                        is ReadResult.Rows -> {}
                        ReadResult.Complete -> fail("truncated frame must not complete")
                        is ReadResult.Incomplete -> settled = result
                    }
                }
                verdicts += settled
                renders += buffer.pixels.copyOf()
            }
            for (round in 1 until 3) {
                assertEquals(verdicts[0].decodedRows, verdicts[round].decodedRows, "round $round decodedRows")
                assertEquals(verdicts[0].reason, verdicts[round].reason, "round $round reason")
                assertContentEquals(renders[0], renders[round], "round $round pixels")
            }
            assertEquals(14, verdicts[0].decodedRows, "the first read keeps the T3 truth")
        } finally {
            session.close()
        }
    }

    // ── M3: degenerate crops are rejected ───────────────────────────────────

    @Test
    fun degenerateCropsAndTargetsAreRejected() {
        val bytes = fixtureBytes("images/png.rgba.png")
        for ((label, options) in listOf(
            "empty crop at the origin" to DecodeOptions(crop = IntRect(0, 0, 0, 0)),
            "zero-size crop" to DecodeOptions(crop = IntRect(2, 2, 2, 2)),
            "empty crop within a target" to DecodeOptions(
                outputSize = ImageSize(4, 2),
                crop = IntRect(1, 0, 1, 0),
            ),
            "zero target" to DecodeOptions(outputSize = ImageSize(0, 2)),
        )) {
            val thrown = assertFailsWith<IllegalArgumentException> {
                ImageDecoder.decode(bufferOf(bytes), options)
            }
            assertTrue(
                thrown.message.orEmpty().contains("must not be empty") ||
                    thrown.message.orEmpty().contains("must be positive"),
                "$label: unexpected message: ${thrown.message}",
            )
        }
    }

}
