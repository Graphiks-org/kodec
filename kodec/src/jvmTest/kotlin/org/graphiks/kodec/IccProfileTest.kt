package org.graphiks.kodec

import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The owned ICC profile compiler (task K4): the pinned API surface, the
 * construction refusals, the byte-level layout (header, tag table, tag
 * payloads), the pinned primary values, and the end-to-end round trip through
 * the PNG encoder. The lcms2 oracle (kodec-native, TEST-only) validates the
 * same golden files through an independent C++ implementation; the Pillow
 * cross-check (scripts/icc_pillow_check.py, a manual developer script) is the
 * third reader.
 */
class IccProfileTest {

    // ── the golden flow: the JVM suite produces the files, the native lcms2 ──
    // ── gate reads them, the inventory pins their bytes ──────────────────────

    private val dataDir: Path = Path.of(requireNotNull(System.getProperty("kodec.test.data")) {
        "kodec.test.data is not set (wired by the Gradle jvmTest task)"
    })

    /**
     * The committed golden must equal the compiler's output (drift fails this
     * suite, not the consumer); the regenerate-write then keeps the file the
     * literal product of the compiler, so any future drift shows in git diff
     * and re-amends inventory.sha256 by hand.
     */
    private fun goldenMatchesAndRegenerates(name: String, produced: ByteArray) {
        val path = dataDir.resolve("icc-golden/$name.icc")
        if (!Files.exists(path)) {
            Files.createDirectories(path.parent)
            Files.write(path, produced)
            fail("golden icc-golden/$name.icc was missing and has been generated — inspect and commit it")
        }
        assertContentEquals(produced, Files.readAllBytes(path), "committed golden icc-golden/$name.icc")
        Files.write(path, produced)
    }

    // ── Step 2: the structural refusals and the determinism pin ─────────────

    @Test
    fun srgbBytesAreStable() {
        // Same space → byte-identical output: two INDEPENDENT forSpace
        // compilations must agree byte-for-byte (determinism of the
        // compiler, not of a cached singleton), and the constants with them.
        val built = IccProfile.forSpace(
            Xy(0.640, 0.330), Xy(0.300, 0.600), Xy(0.150, 0.060), Xy(0.3127, 0.3290),
            Parametric(g = 2.4, a = 1.0 / 1.055, b = 0.055 / 1.055, c = 1.0 / 12.92, d = 0.04045),
        )
        val builtAgain = IccProfile.forSpace(
            Xy(0.640, 0.330), Xy(0.300, 0.600), Xy(0.150, 0.060), Xy(0.3127, 0.3290),
            Parametric(g = 2.4, a = 1.0 / 1.055, b = 0.055 / 1.055, c = 1.0 / 12.92, d = 0.04045),
        )
        assertContentEquals(built.bytes(), builtAgain.bytes(), "independent compilations are byte-identical")
        assertContentEquals(built.bytes(), IccProfile.srgb.bytes(), "the srgb constant is this compilation")
        for (profile in listOf(IccProfile.srgb, IccProfile.displayP3, IccProfile.adobeRgb)) {
            val first = profile.bytes()
            val second = profile.bytes()
            assertContentEquals(first, second, "deterministic bytes")
            assertTrue(first.size >= 132, "at least the 128-byte header plus the tag count")
            first[0] = 0x7f
            assertContentEquals(second, profile.bytes(), "bytes() returns a copy")
        }
    }

    @Test
    fun invalidPrimariesRefused() {
        // The bound is named in the message: x and y live in the OPEN (0, 1).
        val valid = arrayOf(Xy(0.640, 0.330), Xy(0.300, 0.600), Xy(0.150, 0.060), Xy(0.3127, 0.3290))
        val white = valid[3]
        val badX = listOf(-0.1, 0.0, 1.0, 1.5)
        for (x in badX) {
            val error = assertFailsWith<IllegalArgumentException>("x=$x") {
                IccProfile.forSpace(Xy(x, 0.33), valid[1], valid[2], white, IccTest.transfer())
            }
            assertTrue(error.message!!.contains("(0, 1)"), "message names the bound: ${error.message}")
        }
        val badY = listOf(0.0, -0.05, 1.0, 1.2)
        for (y in badY) {
            val error = assertFailsWith<IllegalArgumentException>("y=$y") {
                IccProfile.forSpace(valid[0], Xy(0.3, y), valid[2], white, IccTest.transfer())
            }
            assertTrue(error.message!!.contains("(0, 1)"), "message names the bound: ${error.message}")
        }
        // The white point is a chromaticity like any other: same bound.
        for (wy in listOf(0.0, 1.0)) {
            val error = assertFailsWith<IllegalArgumentException>("white y=$wy") {
                IccProfile.forSpace(valid[0], valid[1], valid[2], Xy(0.3127, wy), IccTest.transfer())
            }
            assertTrue(error.message!!.contains("(0, 1)"), "message names the bound: ${error.message}")
        }
    }

    @Test
    fun degenerateChromaticityRefused() {
        // x + y > 1 means a negative z: no colour, and the compiler must
        // never emit such a profile. (x + y == 1 is the spectral locus,
        // where the Display P3 red primary sits — accepted.)
        val error = assertFailsWith<IllegalArgumentException> {
            IccProfile.forSpace(Xy(0.99, 0.02), Xy(0.3, 0.6), Xy(0.15, 0.06), Xy(0.3127, 0.3290), IccTest.transfer())
        }
        assertTrue(error.message!!.contains("x + y"), "message names the bound: ${error.message}")
    }

    @Test
    fun invalidGammaAndTableRefused() {
        // g <= 0 is refused, naming the bound.
        for (g in listOf(0.0, -2.4)) {
            val error = assertFailsWith<IllegalArgumentException>("g=$g") {
                IccProfile.forSpace(
                    Xy(0.640, 0.330), Xy(0.300, 0.600), Xy(0.150, 0.060), Xy(0.3127, 0.3290),
                    Parametric(g = g),
                )
            }
            assertTrue(error.message!!.contains("> 0"), "message names the bound: ${error.message}")
        }
        // Every parameter (g through f, the brief's full pin) refuses NaN
        // and the two infinities, naming the parameter.
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            for (parameter in listOf("g", "a", "b", "c", "d", "e", "f")) {
                val transfer = when (parameter) {
                    "g" -> Parametric(g = value)
                    "a" -> Parametric(g = 2.4, a = value)
                    "b" -> Parametric(g = 2.4, b = value)
                    "c" -> Parametric(g = 2.4, c = value)
                    "d" -> Parametric(g = 2.4, d = value)
                    "e" -> Parametric(g = 2.4, e = value)
                    else -> Parametric(g = 2.4, f = value)
                }
                val error = assertFailsWith<IllegalArgumentException>("$parameter=$value") {
                    IccProfile.forSpace(
                        Xy(0.640, 0.330), Xy(0.300, 0.600), Xy(0.150, 0.060), Xy(0.3127, 0.3290),
                        transfer,
                    )
                }
                assertTrue(error.message!!.contains("parametric $parameter"), "message names the parameter: ${error.message}")
            }
        }
        // Magnitudes beyond the s15Fixed16 range refuse (never saturate or wrap).
        for (value in listOf(32768.0, -32768.0, 40000.0, Double.MAX_VALUE)) {
            val error = assertFailsWith<IllegalArgumentException>("a=$value") {
                IccProfile.forSpace(
                    Xy(0.640, 0.330), Xy(0.300, 0.600), Xy(0.150, 0.060), Xy(0.3127, 0.3290),
                    Parametric(g = 2.4, a = value),
                )
            }
            assertTrue(error.message!!.contains("s15Fixed16"), "message names the bound: ${error.message}")
        }
        // A table shorter than two points cannot interpolate: refused, naming the bound.
        for (size in listOf(0, 1)) {
            val error = assertFailsWith<IllegalArgumentException>("size=$size") {
                IccProfile.forSpace(
                    Xy(0.640, 0.330), Xy(0.300, 0.600), Xy(0.150, 0.060), Xy(0.3127, 0.3290),
                    Table(DoubleArray(size)),
                )
            }
            assertTrue(error.message!!.contains("2"), "message names the bound: ${error.message}")
        }
        // The stored table is a copy: mutating the caller's array must not
        // change the compiled bytes, and the accessor hands out copies too.
        val samples = doubleArrayOf(0.0, 0.5, 1.0)
        val profile = IccProfile.forSpace(
            Xy(0.640, 0.330), Xy(0.300, 0.600), Xy(0.150, 0.060), Xy(0.3127, 0.3290), Table(samples),
        )
        val before = profile.bytes()
        samples[1] = 0.9
        assertContentEquals(before, profile.bytes(), "the constructor copied the samples")
        val table = Table(doubleArrayOf(0.0, 1.0))
        table.samples[0] = 0.7
        assertEquals(0.0, table.samples[0], "the accessor returns a copy")
        // The saturation contract: an out-of-range sample saturates into the
        // u16 range deterministically (never refuses, never wraps).
        val clamped = IccProfile.forSpace(
            Xy(0.640, 0.330), Xy(0.300, 0.600), Xy(0.150, 0.060), Xy(0.3127, 0.3290),
            Table(doubleArrayOf(-4.0, 0.5, 7.0)),
        )
        val curv = tagOffset(clamped.bytes(), "rTRC")
        assertEquals(0, readU16(clamped.bytes(), curv + 12), "-4 saturates to 0")
        assertEquals(65535, readU16(clamped.bytes(), curv + 12 + 2 * 2), "7 saturates to 65535")
    }

    // ── Step 3: the byte-level layout ────────────────────────────────────────

    @Test
    fun bytesStartWithIccHeader() {
        val bytes = IccProfile.srgb.bytes()
        assertEquals('m'.code, bytes[12].toInt(), "device class mntr")
        assertEquals('n'.code, bytes[13].toInt())
        assertEquals('t'.code, bytes[14].toInt())
        assertEquals('r'.code, bytes[15].toInt())
        assertEquals("RGB ", readSignature(bytes, 16), "colour space")
        assertEquals("XYZ ", readSignature(bytes, 20), "PCS")
        assertEquals(0x02, bytes[8].toInt() and 0xff, "profile version major 2")
        assertEquals("acsp", readSignature(bytes, 36))
        // The pinned PCS illuminant: D50 in s15Fixed16, the ICC canonical bytes.
        assertEquals(0x0000f6d6, readS15(bytes, 68), "PCS illuminant X")
        assertEquals(0x00010000, readS15(bytes, 72), "PCS illuminant Y")
        assertEquals(0x0000d32d, readS15(bytes, 76), "PCS illuminant Z")
        // The declared size (offset 0) equals the actual length, and the whole
        // file is 4-byte structured.
        val declared = readU32(bytes, 0)
        assertEquals(declared.toLong(), bytes.size.toLong(), "the header size field equals the file length")
        assertEquals(0, bytes.size % 4, "4-byte structured")
    }

    @Test
    fun tagTableIsCompleteAndSorted() {
        val bytes = IccProfile.srgb.bytes()
        val count = readU32(bytes, 128)
        assertEquals(9, count, "desc + wtpt + rXYZ/gXYZ/bXYZ + rTRC/gTRC/bTRC + cprt")
        val signatures = (0 until count).map { readSignature(bytes, 132 + 12 * it) }
        assertEquals(
            listOf("bTRC", "bXYZ", "cprt", "desc", "gTRC", "gXYZ", "rTRC", "rXYZ", "wtpt"),
            signatures,
            "alphabetical: deterministic and the lcms2 tag order",
        )
        // Every tag offset/size lies inside the file; payloads carry their own
        // type signature.
        for (i in 0 until count) {
            val base = 132 + 12 * i
            val offset = readU32(bytes, base + 4)
            val size = readU32(bytes, base + 8)
            assertTrue(offset >= 132 + 12 * count && offset + size <= bytes.size, "tag in bounds: $signatures")
            assertTrue(offset % 4 == 0, "4-byte aligned: $signatures")
            when (signatures[i]) {
                "bXYZ", "desc", "cprt", "gXYZ", "rXYZ", "wtpt" -> assertEquals(
                    expectedTagType(signatures[i]),
                    readSignature(bytes, offset.toInt()),
                )
                "rTRC", "gTRC", "bTRC" -> assertEquals("para", readSignature(bytes, offset.toInt()))
            }
        }
    }

    private fun expectedTagType(tag: String): String = if (tag == "desc" || tag == "cprt") "desc" else "XYZ "

    @Test
    fun srgbPrimaryValuesArePinned() {
        // The exact s15Fixed16 words (the Bradford-adapted gamut matrix), the
        // compiler's byte contract. Computed once and pinned here: any change
        // to the math changes these words, fails this test, and is a conscious
        // golden amendment — not an accident.
        val bytes = IccProfile.srgb.bytes()
        val expected = mapOf(
            "rXYZ" to intArrayOf(0x00006fa0, 0x000038f5, 0x00000390),
            "gXYZ" to intArrayOf(0x00006297, 0x0000b787, 0x000018d9),
            "bXYZ" to intArrayOf(0x0000249f, 0x00000f84, 0x0000b6c3),
            "wtpt" to intArrayOf(0x0000f6d6, 0x00010000, 0x0000d32d),
        )
        for ((tag, words) in expected) {
            val offset = tagOffset(bytes, tag)
            for (k in 0..2) assertEquals(words[k], readS15(bytes, offset + 8 + 4 * k), "$tag component $k")
        }
    }

    @Test
    fun displayP3AndAdobeRgbPrimariesArePinned() {
        val expected = mapOf(
            "displayP3" to listOf(
                intArrayOf(0x000083df, 0x00003dbf, -69), // -69 = 0xffffffbb: the signed s15Fixed16 word
                intArrayOf(0x00004abf, 0x0000b137, 0x00000ab9),
                intArrayOf(0x00002838, 0x0000110b, 0x0000c8b9),
            ),
            "adobeRgb" to listOf(
                intArrayOf(0x00009c18, 0x00004fa5, 0x000004fc),
                intArrayOf(0x0000348d, 0x0000a02c, 0x00000f95),
                intArrayOf(0x00002631, 0x0000102f, 0x0000be9b),
            ),
        )
        for ((profile, words) in expected) {
            val bytes = when (profile) {
                "displayP3" -> IccProfile.displayP3.bytes()
                else -> IccProfile.adobeRgb.bytes()
            }
            for ((index, tag) in listOf("rXYZ", "gXYZ", "bXYZ").withIndex()) {
                val offset = tagOffset(bytes, tag)
                for (k in 0..2) {
                    assertEquals(words[index][k], readS15(bytes, offset + 8 + 4 * k), "$profile $tag component $k")
                }
            }
        }
    }

    @Test
    fun srgbAndDisplayP3TrcIsThePiecewiseParametric() {
        // The pinned sRGB piecewise response, in the ICC type 4 spelling:
        // SEVEN parameters (g, a, b, c, d, e, f) — a type 4 tag that stops
        // after e is structurally malformed (40 bytes declared payload, not
        // 36; the seventh word is f, here 0). g/a/b/c/d land on the frozen
        // v4 sRGB profile's own words.
        val bytes = IccProfile.srgb.bytes()
        for (tag in listOf("rTRC", "gTRC", "bTRC")) {
            val offset = tagOffset(bytes, tag)
            assertEquals("para", readSignature(bytes, offset))
            assertEquals(40, tagSize(bytes, tag), "the declared type 4 payload size")
            assertEquals(4, readU32(bytes, offset + 8) shr 16, "function type 4")
            assertEquals(0x00026666, readS15(bytes, offset + 12), "g = 2.4")
            assertEquals(0x0000f2a7, readS15(bytes, offset + 16), "a = 1/1.055")
            assertEquals(0x00000d59, readS15(bytes, offset + 20), "b = 0.055/1.055")
            assertEquals(0x000013d0, readS15(bytes, offset + 24), "c = 1/12.92")
            assertEquals(0x00000a5b, readS15(bytes, offset + 28), "d = 0.04045")
            assertEquals(0, readS15(bytes, offset + 32), "e = 0")
            assertEquals(0, readS15(bytes, offset + 36), "f = 0 (the seventh word)")
            // The three channels share one curve (offset equality), the way
            // minimal matrix/TRC profiles have always been written.
            assertEquals(tagOffset(bytes, "rTRC"), tagOffset(bytes, tag), "shared TRC tag offset")
        }
        assertContentEquals(
            bytes.sliceArray(tagOffset(bytes, "rTRC") until tagOffset(bytes, "rTRC") + 40),
            IccProfile.displayP3.bytes().sliceArray(
                tagOffset(IccProfile.displayP3.bytes(), "rTRC") until
                    tagOffset(IccProfile.displayP3.bytes(), "rTRC") + 40),
            "displayP3 carries the same piecewise curve as srgb",
        )
    }

    @Test
    fun adobeRgbTrcIsPureGammaTypeZero() {
        // Adobe RGB 98's exact gamma 563/256 compiles as the neutral curve —
        // function type 0, one parameter, a 16-byte payload.
        val bytes = IccProfile.adobeRgb.bytes()
        val offset = tagOffset(bytes, "rTRC")
        assertEquals("para", readSignature(bytes, offset))
        assertEquals(16, tagSize(bytes, "rTRC"), "the declared type 0 payload size")
        assertEquals(0, readU32(bytes, offset + 8) shr 16, "function type 0")
        assertEquals(0x00023300, readS15(bytes, offset + 12), "g = 563/256 = 2.19921875")
        for (tag in listOf("gTRC", "bTRC")) assertEquals(tagOffset(bytes, "rTRC"), tagOffset(bytes, tag))
    }

    @Test
    fun briefPinnedCallCompilesWithFSpelled() {
        // The brief pins the FULL constructor: Parametric(g, a, b, c, d, e, f).
        // Compiling it with f spelled must produce exactly the srgb constant's
        // bytes (the constant calls the same parameters, f defaulted).
        val pinned = IccProfile.forSpace(
            Xy(0.640, 0.330), Xy(0.300, 0.600), Xy(0.150, 0.060), Xy(0.3127, 0.3290),
            Parametric(g = 2.4, a = 1.0 / 1.055, b = 0.055 / 1.055, c = 1.0 / 12.92, d = 0.04045, e = 0.0, f = 0.0),
        )
        assertContentEquals(IccProfile.srgb.bytes(), pinned.bytes(), "the brief's pinned call equals the srgb constant")
    }

    @Test
    fun belowToeEvaluatesLinearThroughTheCompiledTag() {
        // The below-toe segment (c, d) has no other committed guard: the
        // lcms gate's probes sit above d, so toe (c,d) mutations pass there.
        // Decode the seven s15Fixed16 words back out of the compiled srgb
        // rTRC tag, evaluate the ICC type 4 formula AT those decoded words,
        // and pin the outputs against the independently computed piecewise:
        // below d the response must be the linear toe c·X, above d the power
        // segment. The tolerances cover the s15 decode quantization only —
        // a c-word mutation moves the toe by 1.25e-3 against the 1e-6
        // tolerance and fails; d itself is additionally pinned by the exact
        // word test in srgbAndDisplayP3TrcIsThePiecewiseParametric (the
        // piecewise is continuous at d, so d-only flips shift the toe
        // probes by ~3.6e-7, under tolerance — stated honestly).
        val bytes = IccProfile.srgb.bytes()
        val offset = tagOffset(bytes, "rTRC")
        fun word(k: Int): Double = readS15(bytes, offset + 12 + 4 * k) / 65536.0
        val g = word(0); val a = word(1); val b = word(2); val c = word(3); val d = word(4)
        val e = word(5); val f = word(6)
        assertEquals(0.0, e, "e decodes to 0")
        assertEquals(0.0, f, "f decodes to 0")
        fun type4(x: Double): Double =
            if (x >= d) (a * x + b).pow(g) + e else c * x + f
        val cases = listOf(
            0.02 to 0.02 / 12.92,                                     // below d: the linear toe
            0.04 to 0.04 / 12.92,                                     // just below d' = 0.0404510..: still the toe
            0.10 to ((0.10 + 0.055) / 1.055).pow(2.4),                // above d: the power segment
        )
        for ((x, ideal) in cases) {
            val got = type4(x)
            val tolerance = if (x < 0.1) 1e-6 else 1e-5
            assertTrue(
                abs(got - ideal) <= tolerance,
                "type 4 at X=$x: decoded-tag evaluation $got vs ideal $ideal (tolerance $tolerance)",
            )
        }
    }

    @Test
    fun descriptiveTagsAreNeutral() {
        // De-identification discipline: the descriptive text carries the
        // project name, never private artifact names.
        val bytes = IccProfile.srgb.bytes()
        assertEquals("kodec RGB", readTextDescription(bytes, tagOffset(bytes, "desc")))
        assertEquals("kodec contributors", readTextDescription(bytes, tagOffset(bytes, "cprt")))
    }

    @Test
    fun tableTransferProducesCurvTag() {
        val samples = DoubleArray(256) { it / 255.0 }
        val profile = IccProfile.forSpace(
            Xy(0.640, 0.330), Xy(0.300, 0.600), Xy(0.150, 0.060), Xy(0.3127, 0.3290), Table(samples),
        )
        val bytes = profile.bytes()
        val offset = tagOffset(bytes, "rTRC")
        assertEquals("curv", readSignature(bytes, offset))
        assertEquals(256, readU32(bytes, offset + 8), "the point count")
        assertEquals(0, readU16(bytes, offset + 12), "sample 0")
        assertEquals(32896, readU16(bytes, offset + 12 + 2 * 128), "sample 128: 128/255 · 65535 = 32896")
        assertEquals(65535, readU16(bytes, offset + 12 + 2 * 255), "sample 255")
    }

    // ── Step 4/5: the golden files and the round trip ────────────────────────

    @Test
    fun goldenFilesMatchCompilerOutput() {
        goldenMatchesAndRegenerates("srgb", IccProfile.srgb.bytes())
        goldenMatchesAndRegenerates("display-p3", IccProfile.displayP3.bytes())
        goldenMatchesAndRegenerates("adobe-rgb", IccProfile.adobeRgb.bytes())
    }

    @Test
    fun encodeWithDisplayP3ProfileRoundTrips() {
        // The encode side consumes the bytes as-is (ColorProfile.Icc): a PNG
        // written with the compiler's display-P3 profile must read back with
        // the very same bytes.
        val image = Image(
            ImageSize(2, 2), PixelFormat.RGBA_8888, AlphaMode.OPAQUE,
            ColorProfile.Icc(IccProfile.displayP3.bytes()), ExifOrientation.NORMAL, true,
            ByteArray(2 * 2 * 4) { (0x40 + it).toByte() },
        )
        val encoded = ImageEncoder.encode(image, ImageFormat.PNG)
        val decoded = ImageDecoder.decode(encoded)
        val roundTripped = assertIs<ColorProfile.Icc>(decoded.colorProfile, "the iCCP chunk survives")
        assertContentEquals(IccProfile.displayP3.bytes(), roundTripped.bytes())
    }

    // ── byte-reading helpers (big-endian, the ICC convention) ────────────────

    private fun readU32(bytes: ByteArray, offset: Int): Int {
        var value = 0
        for (k in 0..3) value = (value shl 8) or (bytes[offset + k].toInt() and 0xff)
        return value
    }

    private fun readU16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) shl 8 or (bytes[offset + 1].toInt() and 0xff)

    private fun readS15(bytes: ByteArray, offset: Int): Int = readU32(bytes, offset)

    private fun readSignature(bytes: ByteArray, offset: Int): String =
        String(bytes, offset, 4, Charsets.US_ASCII)

    private fun tagOffset(bytes: ByteArray, signature: String): Int {
        val count = readU32(bytes, 128)
        for (i in 0 until count) {
            val base = 132 + 12 * i
            if (readSignature(bytes, base) == signature) return readU32(bytes, base + 4)
        }
        fail("tag $signature not found")
    }

    private fun tagSize(bytes: ByteArray, signature: String): Int {
        val count = readU32(bytes, 128)
        for (i in 0 until count) {
            val base = 132 + 12 * i
            if (readSignature(bytes, base) == signature) return readU32(bytes, base + 8)
        }
        fail("tag $signature not found")
    }

    /** Reads the v2 textDescriptionType ('desc' layout) ASCII payload. */
    private fun readTextDescription(bytes: ByteArray, offset: Int): String {
        assertEquals("desc", readSignature(bytes, offset))
        val length = readU32(bytes, offset + 8)
        assertTrue(length >= 1, "the ASCII count includes the terminating null")
        return String(bytes, offset + 12, length - 1, Charsets.US_ASCII)
    }
}

/** A neutral parametric transfer for the refusal tests. */
private object IccTest {
    fun transfer(): TransferFunction = Parametric(g = 2.2)
}
