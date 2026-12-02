package org.graphiks.kodec

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Task 6 — the experimental raw YUV planes of JPEG (design §6.2 «Plans bruts»,
 * §6.5 «Plans YUV bruts du JPEG (expérimental)»).
 *
 * The plane-byte oracle is the capture (`capture-2026-11/planes.tsv`, frozen
 * Skia-harness outputs): the 3 committed rows (K420 + two K444, one progressive)
 * are compared byte-for-byte against the committed plane files under
test-data/capture-2026-11/planes (dot-y, dot-u, dot-v). The other four
 * subsamplings do not exist in the capture or the corpus — they are SYNTHESIZED
 * (libjpeg-turbo `cjpeg -sample`, odd 33×17 dimensions) into
 * `test-data/synthesized-yuv/` and verified geometrically (subsampling detection,
 * chroma dimensions per the divisor formula, strides, determinism) — flagged as
 * synthesized: no Skia golden exists for them.
 */
@OptIn(ExperimentalKodecApi::class)
class YuvPlanesTest {

    private fun testData(relative: String): Path =
        Path.of(requireNotNull(System.getProperty("kodec.test.data")), relative)

    private fun bytes(relative: String): ByteArray = Files.readAllBytes(testData(relative))

    private fun source(bytes: ByteArray): RawSource = Buffer().apply { write(bytes, 0, bytes.size) }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    // ── the capture oracle: plane bytes vs the frozen goldens ───────────────

    @Test
    fun captureOraclePlaneBytes() {
        val rows = Files.readAllLines(testData("capture-2026-11/planes.tsv"))
        assertTrue(rows.size >= 3, "the capture carries the 3 JPEG plane rows")
        for (row in rows) {
            val cols = row.split('\t')
            val id = cols[0]
            val expectedSub = when (cols[1]) {
                "K444" -> ChromaSubsampling.S444
                "K420" -> ChromaSubsampling.S420
                else -> fail("unexpected capture subsampling ${cols[1]}")
            }
            val rowBytesY = cols[2].toInt(); val rowBytesU = cols[3].toInt(); val rowBytesV = cols[4].toInt()
            val chromaW = cols[5].toInt(); val chromaH = cols[6].toInt()
            assertEquals("Success", cols[7], "$id: the capture row succeeded")
            val shaY = cols[8]; val shaU = cols[9]; val shaV = cols[10]

            val input = bytes("capture-2026-11/inputs/${id.removePrefix("jpeg-")}.jpg")
            ImageDecoder.open(source(input)).use { session ->
                assertEquals(ImageFormat.JPEG, session.info.format)
                val planes = assertNotNull(session.readRawPlanes(0), "$id: the planes decode")
                assertEquals(expectedSub, planes.subsampling, "$id: the subsampling")
                assertEquals(rowBytesY, planes.strideY, "$id: the Y stride")
                assertEquals(rowBytesU, planes.strideU, "$id: the U stride")
                assertEquals(rowBytesV, planes.strideV, "$id: the V stride")
                // The plane geometry matches the capture's chroma layout; the arrays
                // are rows × stride (F1: the native IDCT slop writes to the full
                // stride even on the last row). The capture inputs are multiples of
                // 8, so rows × stride == the tight minimum and the whole array is
                // meaningful data.
                assertEquals(sha256(planes.y), shaY, "$id: the Y plane bytes")
                assertEquals(sha256(planes.u), shaU, "$id: the U plane bytes")
                assertEquals(sha256(planes.v), shaV, "$id: the V plane bytes")
                // And byte-for-byte against the committed plane files.
                assertContentEquals(bytes("capture-2026-11/planes/$id.y"), planes.y, "$id: Y vs the oracle file")
                assertContentEquals(bytes("capture-2026-11/planes/$id.u"), planes.u, "$id: U vs the oracle file")
                assertContentEquals(bytes("capture-2026-11/planes/$id.v"), planes.v, "$id: V vs the oracle file")
                val h = session.info.size.height
                assertEquals(h * planes.strideY, planes.y.size, "$id: the Y plane size")
                assertEquals(chromaH * planes.strideU, planes.u.size, "$id: the U plane size")
                assertEquals(chromaH * planes.strideV, planes.v.size, "$id: the V plane size")
            }
        }
    }

    // ── the synthesized subsampling coverage (422/440/411/410) ──────────────

    @Test
    fun synthesizedSubsamplingCoverage() {
        // SYNTHESIZED fixtures (libjpeg-turbo cjpeg -sample, committed under
        // test-data/synthesized-yuv/): the capture only froze K420 and K444.
        // 33×17 odd dimensions exercise the chroma ceil on every divisor.
        val w = 33; val h = 17
        val cases = mapOf(
            "syn-422.jpg" to (ChromaSubsampling.S422 to (2 to 1)),
            "syn-440.jpg" to (ChromaSubsampling.S440 to (1 to 2)),
            "syn-411.jpg" to (ChromaSubsampling.S411 to (4 to 1)),
            "syn-410.jpg" to (ChromaSubsampling.S410 to (4 to 2)),
        )
        for ((name, spec) in cases) {
            val (sub, divisors) = spec
            val (hx, vy) = divisors
            val chromaW = (w + hx - 1) / hx
            val chromaH = (h + vy - 1) / vy
            val input = bytes("synthesized-yuv/$name")
            ImageDecoder.open(source(input)).use { session ->
                assertEquals(ImageFormat.JPEG, session.info.format)
                assertEquals(ImageSize(w, h), session.info.size, "$name: the encoded size")
                val planes = assertNotNull(session.readRawPlanes(0), "$name: the planes decode")
                assertEquals(sub, planes.subsampling, "$name: the subsampling detection")
                assertTrue(planes.strideY >= w, "$name: the Y stride covers the width")
                assertTrue(planes.strideU >= 1 && planes.strideV >= 1, "$name: the chroma strides are positive")
                assertEquals(h * planes.strideY, planes.y.size, "$name: the Y plane size (rows × stride)")
                // The chroma planes are subsampled: smaller than the luma plane
                // for every subsampling but 444.
                assertTrue(planes.u.size < planes.y.size, "$name: U is subsampled vs Y")
                assertTrue(planes.v.size < planes.y.size, "$name: V is subsampled vs Y")
                // The gradient content: the luma plane is not constant, U ≠ V.
                assertTrue(planes.y.distinct().size > 1, "$name: the luma plane carries the gradient")
                assertNotEquals(planes.u, planes.v, "$name: the chroma planes differ")
                // Determinism: a second full read re-decodes byte-identically.
                ImageDecoder.open(source(input)).use { again ->
                    val second = assertNotNull(again.readRawPlanes(0), "$name: the re-read")
                    assertTrue(planes.y.contentEquals(second.y), "$name: deterministic Y")
                    assertTrue(planes.u.contentEquals(second.u), "$name: deterministic U")
                    assertTrue(planes.v.contentEquals(second.v), "$name: deterministic V")
                }
            }
        }
    }

    @Test
    fun synthesizedChromaDimensionsMatchTheDivisorFormula() {
        // The chroma plane size = (chromaH−1)·stride + chromaW with chromaW/H per
        // the subsampling divisors over the odd 33×17 canvas.
        val expected = mapOf(
            "syn-422.jpg" to (17 to 17), // (33+1)/2 × 17
            "syn-440.jpg" to (33 to 9), // 33 × (17+1)/2
            "syn-411.jpg" to (9 to 17), // (33+3)/4 × 17
            "syn-410.jpg" to (9 to 9), // (33+3)/4 × (17+1)/2
        )
        for ((name, dims) in expected) {
            val (cw, ch) = dims
            val input = bytes("synthesized-yuv/$name")
            ImageDecoder.open(source(input)).use { session ->
                val planes = assertNotNull(session.readRawPlanes(0), name)
                // F1: the arrays are rows × stride; the chroma strides are the
                // MCU-aligned pitches of the line width (cw ≤ stride ≤ cw + 7),
                // which pins the divisor-derived line width to within 8.
                assertEquals(ch * planes.strideU, planes.u.size, "$name: the U plane is chromaHeight × strideU")
                assertEquals(ch * planes.strideV, planes.v.size, "$name: the V plane is chromaHeight × strideV")
                assertTrue(planes.strideU >= cw && planes.strideU <= cw + 7, "$name: the U stride window")
                assertTrue(planes.strideV >= cw && planes.strideV <= cw + 7, "$name: the V stride window")
            }
        }
    }

    // ── the truthful refusals: no raw planes for gray / CMYK ────────────────

    @Test
    fun grayAndCmykJpegsRefuseUnsupported() {
        // compute_yuva refuses non-YCbCr JPEGs (grayscale: 1 component; CMYK: 4) —
        // the native answers KDC_UNSUPPORTED at the layout query, never a made-up
        // subsampling.
        for (name in listOf("jpeg.gray.jpeg", "jpeg.cmyk.jpeg")) {
            val input = bytes("images/$name")
            ImageDecoder.open(source(input)).use { session ->
                assertEquals(ImageFormat.JPEG, session.info.format, "$name")
                val failure = assertFailsWith<ImageDecodingException>("$name: the planes refuse") {
                    session.readRawPlanes(0)
                }
                assertEquals(DecodeError.UNSUPPORTED_FEATURE, failure.reason, "$name")
            }
        }
    }

    // ── the §6.2 no-mixing guard, both directions ───────────────────────────

    @Test
    fun noMixingGuardBothDirections() {
        val input = bytes("capture-2026-11/inputs/mandrill_h1v1.jpg")
        // Rows first → the planes refuse.
        ImageDecoder.open(source(input)).use { session ->
            assertNotNull(session.readFrame(0), "the RGBA decode")
            val failure = assertFailsWith<IllegalArgumentException>("rows-then-planes refuses") {
                session.readRawPlanes(0)
            }
            assertTrue(failure.message!!.contains("libjpeg does not mix"), failure.message)
        }
        // One row is enough: the guard keys on any delivered row.
        ImageDecoder.open(source(input)).use { session ->
            val size = session.outputSize(0)
            ImageBuffer(size, PixelFormat.RGBA_8888, AlphaMode.OPAQUE, ColorProfile.Untagged).use { buffer ->
                assertTrue(session.read(buffer, 0) is ReadResult.Rows, "a first row delivered")
                assertFailsWith<IllegalArgumentException>("one row poisons the frame") {
                    session.readRawPlanes(0)
                }
            }
        }
        // Planes first → the RGBA reads refuse (readFrame and read alike).
        ImageDecoder.open(source(input)).use { session ->
            assertNotNull(session.readRawPlanes(0), "the planes decode")
            assertFailsWith<IllegalArgumentException>("planes-then-readFrame refuses") {
                session.readFrame(0)
            }
            val size = session.outputSize(0)
            ImageBuffer(size, PixelFormat.RGBA_8888, AlphaMode.OPAQUE, ColorProfile.Untagged).use { buffer ->
                assertFailsWith<IllegalArgumentException>("planes-then-read refuses") {
                    session.read(buffer, 0)
                }
            }
        }
        // An outputSize call is NOT a row read: the frame stays eligible.
        ImageDecoder.open(source(input)).use { session ->
            session.outputSize(0)
            assertNotNull(session.readRawPlanes(0), "the planes after a mere outputSize")
        }
        // The frame index is validated like any other call.
        ImageDecoder.open(source(input)).use { session ->
            assertFailsWith<IllegalArgumentException>("the frame range") {
                session.readRawPlanes(1)
            }
        }
    }

    // ── null for the non-JPEG formats ────────────────────────────────────────

    @Test
    fun nonJpegFormatsReturnNull() {
        ImageDecoder.open(source(bytes("images/png.gray.png"))).use { session ->
            assertEquals(ImageFormat.PNG, session.info.format)
            assertEquals(null, session.readRawPlanes(0), "PNG carries no raw YUV planes")
        }
        ImageDecoder.open(source(bytes("capture-2026-11/inputs/required.webp"))).use { session ->
            assertEquals(ImageFormat.WEBP, session.info.format)
            assertEquals(null, session.readRawPlanes(0), "WebP carries no raw YUV planes")
        }
    }

    // ── the options do not apply to the planes (full-frame by contract) ─────

    @Test
    fun optionsDoNotApplyToThePlanes() {
        val input = bytes("capture-2026-11/inputs/mandrill_h1v1.jpg")
        val plain = ImageDecoder.open(source(input)).use { session -> assertNotNull(session.readRawPlanes(0)) }
        val options = DecodeOptions(
            outputSize = ImageSize(64, 64),
            crop = IntRect(0, 0, 32, 32),
            pixelFormat = PixelFormat.BGRA_8888,
        )
        val configured = ImageDecoder.open(source(input), options).use { session -> assertNotNull(session.readRawPlanes(0)) }
        // The planes ignore the configured scale, region and pixel format: the same
        // full-frame geometry and the same bytes.
        assertEquals(plain.subsampling, configured.subsampling)
        assertEquals(plain.strideY, configured.strideY)
        assertEquals(plain.strideU, configured.strideU)
        assertEquals(plain.strideV, configured.strideV)
        assertTrue(plain.y.contentEquals(configured.y), "the Y plane is full-frame")
        assertTrue(plain.u.contentEquals(configured.u), "the U plane is full-frame")
        assertTrue(plain.v.contentEquals(configured.v), "the V plane is full-frame")
        // ...while the RGBA side of the SAME session honors them.
        ImageDecoder.open(source(input), options).use { session ->
            assertEquals(ImageSize(32, 32), session.outputSize(0), "the options still govern the RGBA reads")
        }
    }

    // ── the opt-in annotation is a real RequiresOptIn(ERROR) ────────────────

    @Test
    fun theAbiDumpCarriesTheExperimentalSurface() {
        // The ABI dump (kodec/api/kodec.api, refreshed by updateKotlinAbi) carries
        // the whole experimental surface: the opt-in annotation, the 2 types, the
        // session function — the compilation-level opt-in gate is the compiler's
        // RequiresOptIn(ERROR) on the annotation itself.
        val root = Path.of(requireNotNull(System.getProperty("kodec.test.data"))).parent
        val dump = Files.readAllLines(root.resolve("kodec/api/kodec.api"))
        val text = dump.joinToString("\n")
        assertTrue(text.contains("org/graphiks/kodec/ExperimentalKodecApi"), "the annotation in the dump")
        assertTrue(text.contains("org/graphiks/kodec/ChromaSubsampling"), "the enum in the dump")
        assertTrue(text.contains("org/graphiks/kodec/YuvPlanes"), "the plane type in the dump")
        assertTrue(text.contains("readRawPlanes"), "the session function in the dump")
    }

    @Test
    fun nonMultipleOfEightPlanesAreStrideSizedAndStable() {
        // F1: the native IDCTs the full 8-wide block of width_in_blocks on every
        // produced row, the LAST valid row included — each written row occupies
        // the whole stride, so the exact-minimum staging ((rows−1)·stride +
        // lineWidth) was overwritten by up to 7 bytes past its end (reviewer
        // probe: 33×17 → +7/+7/+7; 6×2 → 8 bytes into a 3-byte plane). The
        // staging is rows × stride now: no crash, the arrays cover the stride,
        // and the delivered bytes (meaningful prefix AND trailing IDCT slop) are
        // deterministic across reads. The pad bytes are never asserted as data.
        val w = 33; val h = 17
        for (name in listOf("syn-422.jpg", "syn-440.jpg", "syn-411.jpg", "syn-410.jpg")) {
            val input = bytes("synthesized-yuv/$name")
            ImageDecoder.open(source(input)).use { session ->
                val planes = assertNotNull(session.readRawPlanes(0), name)
                assertEquals(h * planes.strideY, planes.y.size, "$name: Y rows × stride")
                assertTrue(planes.strideY > w, "$name: the Y stride carries pad (33 not a multiple of 8)")
                assertTrue(planes.u.size % planes.strideU == 0, "$name: U is whole rows")
                assertTrue(planes.v.size % planes.strideV == 0, "$name: V is whole rows")
            }
            ImageDecoder.open(source(input)).use { again ->
                val second = assertNotNull(again.readRawPlanes(0), "$name: the re-read")
                ImageDecoder.open(source(input)).use { third ->
                    val reference = assertNotNull(third.readRawPlanes(0), "$name: the reference read")
                    assertTrue(second.y.contentEquals(reference.y), "$name: the Y bytes (prefix and pad) are deterministic")
                    assertTrue(second.u.contentEquals(reference.u), "$name: the U bytes deterministic")
                    assertTrue(second.v.contentEquals(reference.v), "$name: the V bytes deterministic")
                }
            }
        }
    }
}
