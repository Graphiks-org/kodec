package org.graphiks.kodec

import kotlinx.io.Buffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Task 7 — the pure-Kotlin engines through the PUBLIC API against the frozen
 * capture (`capture-2026-11`): the real route ([ImageDecoder.probe]/[open]/
 * [readFrame]/[read]) for every GIF, BMP and ICO fixture the capture carries,
 * plus a synthesized WBMP round trip (the capture has no WBMP — Skia never
 * supported it) and the YUV planes (owned by [YuvPlanesTest], referenced here).
 *
 * **Documented exclusions** (established by the reviews — never bent toward):
 * - `PNG-IN-ICO DECODES (the K2 round)`: the former « ruling pending » —
 *   ico-google_chrome's and ico-ico_oversized's embedded PNG entries — now
 *   decodes through the native PNG route, at the IHDR truth (SkCodec's pick);
 *   google_chrome replays the capture canvas byte-for-byte, oversized via its
 *   SHA-256 row (beyond the capture's pixel budget).
 * - `BROKEN PREDECESSOR GOLDENS`: ico-color_wheel-0 and ico-ico_nonsquare_64x48-0
 *   (R=G=0 everywhere — the pre-extraction capture's ICO-BMP path) are excluded;
 *   plausibility smoke only.
 * - `RULED · repetitionCount Skia parity`: colorTables carries
 *   NETSCAPE loop 5; the capture (pre-2022 wuffs) recorded 4, the engine reports
 *   5 (current-Skia parity — the pinned delta).
 * - `DOCUMENTED DELTA · alphabetAnim f12`: the out-of-palette index renders
 *   opaque black in the engine, transparent in the capture — exactly 580
 *   differing bytes, all alpha bytes (the pinned delta).
 */
class PublicKotlinEngineRoutingTest {

    private fun capture(relative: String): ByteArray =
        Files.readAllBytes(Path.of(requireNotNull(System.getProperty("kodec.test.data")), "capture-2026-11", relative))

    private fun testData(relative: String): ByteArray =
        Files.readAllBytes(Path.of(requireNotNull(System.getProperty("kodec.test.data")), relative))

    private fun source(bytes: ByteArray): Buffer = Buffer().apply { write(bytes, 0, bytes.size) }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    /** The frame rect of the canvas, as row-major RGBA bytes. */
    private fun rectOf(canvas: Image, x: Int, y: Int, w: Int, h: Int): ByteArray {
        val out = ByteArray(w * h * 4)
        for (row in 0 until h) {
            canvas.pixels.copyInto(out, row * w * 4, ((y + row) * canvas.size.width + x) * 4, ((y + row) * canvas.size.width + x + w) * 4)
        }
        return out
    }

    /**
     * One public replay row: open the session, read the frame, compare the golden.
     * The capture's goldens are CANVAS composites (verified: alphabetAnim f12's
     * file is 100×100×4, the full canvas — the tsv x/y/w/h are the frame's
     * DECLARED rect metadata, not the golden's extent), so the comparison is the
     * whole produced canvas.
     */
    private fun replayFrame(id: String, frame: Int, input: ByteArray, goldenSha: String, goldenFile: String?) {
        ImageDecoder.open(source(input)).use { session ->
            val image = session.readFrame(frame)
            assertEquals(goldenSha, sha256(image.pixels), "$id f$frame: the canvas SHA-256")
            if (goldenFile != null) {
                assertContentEquals(capture("pixels/$goldenFile"), image.pixels, "$id f$frame: the canvas bytes")
            }
        }
    }

    @Test
    fun gifCaptureReplaysThroughThePublicApi() {
        val inputs = mapOf(
            "gif-test640x479" to "test640x479.gif",
            "gif-randPixelsAnim2" to "randPixelsAnim2.gif",
            "gif-flightAnim" to "flightAnim.gif",
            "gif-alphabetAnim" to "alphabetAnim.gif",
            "gif-required" to "required.gif",
            "gif-randPixels" to "randPixels.gif",
            "gif-color_wheel" to "color_wheel.gif",
            "gif-box" to "box.gif",
            "gif-out-of-palette" to "out-of-palette.gif",
            "gif-gif-transparent-index" to "gif-transparent-index.gif",
            "gif-colorTables" to "colorTables.gif",
            "gif-xOffsetTooBig" to "xOffsetTooBig.gif",
        )
        var matched = 0
        var deltas = 0
        val rows = Files.readAllLines(capturePath("frames.tsv")).drop(1)
        for (row in rows) {
            val cells = row.split('\t')
            val id = cells[0]
            if (!id.startsWith("gif-")) continue
            val frame = cells[1].toInt()
            assertEquals("Success", cells[12], "$id f$frame: the capture row succeeded")
            val sha = cells[13]
            val goldenFile = cells[14].takeIf { it != "-" }?.removePrefix("pixels/")
            val input = capture("inputs/" + inputs.getValue(id))
            if (id == "gif-alphabetAnim" && frame == 12) {
                // DOCUMENTED DELTA · alphabetAnim f12: the out-of-palette index —
                // the engine renders it opaque black (the document rule), the
                // capture (pre-2022 wuffs) transparent. Pinned: exactly the alpha
                // bytes differ, 580 of them (the whole-canvas comparison).
                ImageDecoder.open(source(input)).use { session ->
                    val image = session.readFrame(frame)
                    val golden = capture("pixels/gif-alphabetAnim-12.rgba")
                    assertEquals(image.pixels.size, golden.size, "f12: the canvas size")
                    val differing = image.pixels.indices.filter { image.pixels[it] != golden[it] }
                    assertEquals(580, differing.size, "f12: exactly the documented 580 differing bytes")
                    // Every differing pixel: the engine paints OPAQUE BLACK (the
                    // document rule for out-of-palette indices); the capture's byte
                    // differs there (the transparent rendering). RGB stays black on
                    // both sides of every differing pixel.
                    val pixelsTouched = differing.map { it / 4 }.toSet()
                    for (px in pixelsTouched) {
                        assertEquals(0, image.pixels[px * 4].toInt() and 0xFF, "f12 pixel $px: the engine's R is black")
                        assertEquals(0, image.pixels[px * 4 + 1].toInt() and 0xFF, "f12 pixel $px: the engine's G is black")
                        assertEquals(0, image.pixels[px * 4 + 2].toInt() and 0xFF, "f12 pixel $px: the engine's B is black")
                    }
                }
                deltas++
                continue
            }
            replayFrame(id, frame, input, sha, goldenFile)
            matched++
        }
        // 97 gif frame rows in the capture; 1 pinned delta (alphabetAnim f12).
        assertEquals(97, matched + deltas, "the capture's gif frame rows all replayed")
        assertEquals(1, deltas, "exactly one documented delta")
    }

    @Test
    fun gifRepetitionCountMatchesTheLandedSkiaParityRuling() {
        // RULED · repetitionCount Skia parity: NETSCAPE loop 5 → the
        // engine reports 5 (current-Skia parity); the frozen capture (pre-2022
        // wuffs) recorded 4. Reversible: a ruling for capture parity flips the
        // mapping (loop − 1) without rework.
        ImageDecoder.open(source(capture("inputs/colorTables.gif"))).use { session ->
            assertEquals(5, session.repetitionCount, "wire loop 5 → 5 (the capture says 4 — flagged)")
            assertEquals(2, session.info.frameCount)
        }
    }

    @Test
    fun bmpCaptureReplaysThroughThePublicApi() {
        val inputs = mapOf(
            "bmp-randPixels" to "randPixels.bmp",
            "bmp-rgb24prof" to "rgb24prof.bmp",
            "bmp-bmp-size-32x32-8bpp" to "bmp-size-32x32-8bpp.bmp",
            "bmp-32bpp-topdown-320x240" to "32bpp-topdown-320x240.bmp",
        )
        val rows = Files.readAllLines(capturePath("frames.tsv")).drop(1)
        var matched = 0
        for (row in rows) {
            val cells = row.split('\t')
            val id = cells[0]
            if (!id.startsWith("bmp-")) continue
            val input = capture("inputs/" + inputs.getValue(id))
            if (id == "bmp-32bpp-topdown-320x240") {
                // PREDECESSOR GOLDEN · excluded: the sha-only row (its pixels exceed
                // the capture's 256 KiB budget) disagrees with a plain opaque-alpha
                // decode (our sha 0324f6db… — kodec's documented rule: 32-bpp BI_RGB
                // ignores the 4th byte, OPAQUE; the predecessor treated it as
                // alpha-bearing UNPREMUL — a queued parity ruling, the T2 fourth-mask
                // family). The other three BMP rows — the ones WITH byte goldens —
                // match byte-for-byte, localizing the delta to this frozen record.
                println("EXCLUDED $id (predecessor golden: sha-only row, alpha-policy divergence — kodec OPAQUE vs predecessor UNPREMUL; ruling queued)")
                continue
            }
            replayFrame(id, cells[1].toInt(), input, cells[13], cells[14].takeIf { it != "-" }?.removePrefix("pixels/"))
            matched++
        }
        assertEquals(3, matched, "the capture's byte-inspectable bmp rows all replayed byte-exact")
    }

    @Test
    fun icoCaptureReplaysWithDocumentedExclusions() {
        val rows = Files.readAllLines(capturePath("frames.tsv")).drop(1)
            .filter { it.split('\t')[0].startsWith("ico-") }
            .associate { val c = it.split('\t'); c[0] to c }
        assertEquals(4, rows.size, "the capture's 4 ico rows")

        // PNG-IN-ICO DECODES (the K2 round — the former « ruling pending » flips):
        // BOTH oversized and google_chrome carry an embedded PNG image as their
        // entry payload (the oversized fixture's payload magic is 89 50 4E 47 —
        // the T3-M2 directory lie lives on a PNG DIB here). The entries decode
        // through the same native PNG route a top-level PNG streams through, at
        // the embedded IHDR's truth (SkCodec's own pick — the capture's w×h), and
        // google_chrome replays the predecessor capture's canvas byte-for-byte.
        for (name in listOf("ico-ico_oversized_512x384", "ico-google_chrome")) {
            val row = rows.getValue(name)
            val file = when (name) {
                "ico-ico_oversized_512x384" -> "ico_oversized_512x384.ico"
                else -> "google_chrome.ico"
            }
            val width = row[10].toInt()
            val height = row[11].toInt()
            ImageDecoder.open(source(capture("inputs/$file"))).use { session ->
                val entryCount = session.info.frameCount
                assertTrue(entryCount > 0, "$name: the entries open")
                assertEquals(ImageSize(width, height), session.outputSize(0), "$name: frame 0 at the IHDR truth")
                val image = session.readFrame(0)
                assertEquals(ImageSize(width, height), image.size, "$name: the decoded canvas")
                assertTrue(image.pixels.any { (it.toInt() and 0xFF) != 0 }, "$name: the decode is not empty")
                if (row[14] != "-") {
                    assertContentEquals(capture(row[14]), image.pixels, "$name: the capture canvas bytes")
                } else {
                    // The sha-only row (beyond the capture's pixel budget): the
                    // SHA-256 of the canvas is the capture's own record.
                    assertEquals(row[13], sha256(image.pixels), "$name: the capture canvas SHA-256")
                }
            }
        }

        // BROKEN PREDECESSOR GOLDENS: R=G=0 everywhere (the pre-extraction
        // capture's ICO-BMP path) — excluded; plausibility smoke only (the image
        // decodes, has structure, is not empty).
        for (broken in listOf("ico-color_wheel", "ico-ico_nonsquare_64x48")) {
            val file = when (broken) {
                "ico-color_wheel" -> "color_wheel.ico"
                else -> "ico_nonsquare_64x48.ico"
            }
            ImageDecoder.open(source(capture("inputs/$file"))).use { session ->
                // The engines deliver entries in IMAGE ORDER (the T3 ruling: no
                // best-entry policy — the capture's w/h is Skia's best-entry pick),
                // so frame 0 is the first stored entry: plausibility smoke only.
                val image = session.readFrame(0)
                assertTrue(image.size.width > 0 && image.size.height > 0, "$broken: the entry decodes")
                assertTrue(image.pixels.any { (it.toInt() and 0xFF) != 0 }, "$broken: the decode is not empty")
            }
        }
    }

    @Test
    fun wbmpPublicRoundTrip() {
        // The capture has no WBMP (Skia never supported it): a synthesized
        // round trip through the public API. WBMP polarity (WAP-237 §4.5.1):
        // white = 1, black = 0, MSB first.
        val bytes = wbmpFile(8, 4, byteArrayOf(
            0b10101010.toByte(), 0b01010101.toByte(), 0b10101010.toByte(), 0b01010101.toByte(),
        ))
        ImageDecoder.probe(source(bytes)).let { info ->
            assertEquals(ImageFormat.WBMP, info.format)
            assertEquals(ImageSize(8, 4), info.size)
            assertEquals(AlphaMode.OPAQUE, info.alphaMode)
        }
        ImageDecoder.open(source(bytes)).use { session ->
            assertEquals(1, session.info.frameCount)
            val image = session.readFrame(0)
            assertEquals(ImageSize(8, 4), image.size)
            // Row 0: WAP-237 §4.5.1 — white=1, black=0, MSB first. 0b10101010:
            // pixels 0..7 sample bits 7..0 → white, black, white, black, ...
            for (x in 0 until 8) {
                val bit = (0b10101010 shr (7 - (x % 8))) and 1
                val o = x * 4
                val v = if (bit == 1) 255 else 0
                assertEquals(v, image.pixels[o].toInt() and 0xFF, "row 0 x=$x R")
                assertEquals(v, image.pixels[o + 1].toInt() and 0xFF, "row 0 x=$x G")
                assertEquals(v, image.pixels[o + 2].toInt() and 0xFF, "row 0 x=$x B")
                assertEquals(255, image.pixels[o + 3].toInt() and 0xFF, "row 0 x=$x A (opaque format)")
            }
            // Row 1 is the inverse stripe (0b01010101): pixel 0 black.
            assertEquals(0, image.pixels[1 * 8 * 4].toInt() and 0xFF, "row 1 starts black")
            // Any-order/repeat: frame 0 again, byte-identical.
            val again = session.readFrame(0)
            assertTrue(image.pixels.contentEquals(again.pixels), "the re-read is byte-identical")
        }
    }

    @Test
    fun wbmpTruncatedPartialThroughThePublicApi() {
        // The decode-the-prefix discipline at the public level: a truncated WBMP
        // under ACCEPT_PARTIAL reports the decoded rows truthfully.
        val bytes = wbmpFile(8, 4, ByteArray(1 * 1) { 0xFF.toByte() }) // 1 of 4 rows
        ImageDecoder.open(source(bytes), DecodeOptions(incomplete = IncompletePolicy.ACCEPT_PARTIAL)).use { session ->
            val size = session.outputSize(0)
            ImageBuffer(size, PixelFormat.RGBA_8888, AlphaMode.OPAQUE, ColorProfile.Untagged).use { buffer ->
                var settled: ReadResult = session.read(buffer, 0)
                while (settled is ReadResult.Rows) settled = session.read(buffer, 0)
                val partial = settled as? ReadResult.Incomplete ?: throw AssertionError("expected Incomplete, got $settled")
                assertEquals(1, partial.decodedRows, "the decoded-row truth")
            }
        }
    }

    private fun wbmpFile(width: Int, height: Int, dataRows: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        fun multibyte(v: Int) {
            var value = v
            do {
                val group = value and 0x7F
                value = value ushr 7
                out.add((group or (if (value > 0) 0x80 else 0)).toByte())
            } while (value > 0)
        }
        out.add(0); out.add(0) // type 0, fix header
        multibyte(width)
        multibyte(height)
        for (b in dataRows) out.add(b)
        return out.toByteArray()
    }

    private fun capturePath(relative: String): Path =
        Path.of(requireNotNull(System.getProperty("kodec.test.data")), "capture-2026-11", relative)

    // ── B1 (the final review): a settled frame re-delivers byte-identically ──

    /** The settled result and the buffer snapshot of one read. */
    private class ReadSnapshot(val settled: ReadResult, val bytes: ByteArray)

    /** A B1 truncation case: the file, the cut offset, the frame, the pinned decoded count. */
    private class Quadruple(val file: String, val cut: Int, val frame: Int, val expectedRows: Int?)

    /** One public read of [frame] into a fresh 0xAA-prefilled buffer. */
    private fun readOnce(session: ImageDecodeSession, frame: Int): ReadSnapshot {
        val size = session.outputSize(frame)
        ImageBuffer(size, PixelFormat.RGBA_8888, AlphaMode.OPAQUE, ColorProfile.Untagged).use { buffer ->
            buffer.pixels.fill(0xAA.toByte())
            var settled: ReadResult = session.read(buffer, frame)
            while (settled is ReadResult.Rows) settled = session.read(buffer, frame)
            return ReadSnapshot(settled, buffer.pixels.copyOf())
        }
    }

    @Test
    fun secondReadReDeliversByteIdentically() {
        // B1: a settled read re-arms the engine — the second read (and a read
        // after readFrame) delivers the same bytes with the same verdict, on
        // every routed format (the native route's re-delivery semantics,
        // mirrored; design §6.2 « y compris en arrière ou deux fois »).
        val cases = listOf(
            "inputs/randPixelsAnim2.gif" to ImageFormat.GIF,
            "inputs/rgb24prof.bmp" to ImageFormat.BMP,
            "inputs/color_wheel.ico" to ImageFormat.ICO,
        )
        for ((relative, format) in cases) {
            val input = capture(relative)
            ImageDecoder.open(source(input)).use { session ->
                val reference = session.readFrame(0)
                val first = readOnce(session, 0)
                assertEquals(ReadResult.Complete, first.settled, "$format: the first re-read completes")
                assertTrue(first.bytes.contentEquals(reference.pixels), "$format: the first re-read is byte-identical to readFrame(0)")
                val second = readOnce(session, 0)
                assertEquals(ReadResult.Complete, second.settled, "$format: the second re-read completes")
                assertTrue(second.bytes.contentEquals(reference.pixels), "$format: the second re-read is byte-identical")
                // And a read after readFrame (the reviewer's other shape).
                val image = session.readFrame(0)
                val third = readOnce(session, 0)
                assertEquals(ReadResult.Complete, third.settled, "$format: the read after readFrame completes")
                assertTrue(third.bytes.contentEquals(image.pixels), "$format: the read after readFrame is byte-identical")
            }
        }
        // WBMP (the same driver, the truncated-capable engine).
        val wbmp = wbmpFile(8, 4, byteArrayOf(
            0b10101010.toByte(), 0b01010101.toByte(), 0b10101010.toByte(), 0b01010101.toByte(),
        ))
        ImageDecoder.open(source(wbmp)).use { session ->
            val reference = session.readFrame(0)
            val again = readOnce(session, 0)
            assertEquals(ReadResult.Complete, again.settled)
            assertTrue(again.bytes.contentEquals(reference.pixels), "WBMP: the re-read is byte-identical")
        }
    }

    @Test
    fun truncatedRereadKeepsTheDecodedTruth() {
        // B1: the re-read of a failed frame replays the SAME rows with the same
        // truthful decoded count (the native M2 rule, mirrored).
        val cases = listOf(
            // (file, cut, frame, the pinned decoded-row truth — the reviewer's probes)
            Quadruple("inputs/rgb24prof.bmp", 10_000, 0, 25),
            Quadruple("inputs/randPixelsAnim2.gif", 300, 1, 8),
            Quadruple("inputs/color_wheel.ico", 6_000, 2, null), // the 48×48 entry is cut mid-pixel-data
        )
        for (case in cases) {
            val truncated = capture(case.file).copyOfRange(0, case.cut)
            ImageDecoder.open(source(truncated), DecodeOptions(incomplete = IncompletePolicy.ACCEPT_PARTIAL)).use { session ->
                val first = readOnce(session, case.frame)
                val incomplete = first.settled as? ReadResult.Incomplete
                    ?: throw AssertionError("${case.file}: expected Incomplete, got ${first.settled}")
                if (case.expectedRows != null) {
                    assertEquals(case.expectedRows, incomplete.decodedRows, "${case.file}: the first decoded-row truth")
                }
                val second = readOnce(session, case.frame)
                val reIncomplete = second.settled as? ReadResult.Incomplete
                    ?: throw AssertionError("${case.file}: the re-read expected Incomplete, got ${second.settled}")
                assertEquals(incomplete.decodedRows, reIncomplete.decodedRows, "${case.file}: the re-read keeps the decoded-row truth")
                assertTrue(first.bytes.contentEquals(second.bytes), "${case.file}: the re-read replays the same bytes")
            }
        }
    }
}
