package org.graphiks.kodec

import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The D7 hard gate (design D7 + Q2). The predecessor's 26 ENCODED streams ARE in the
 * capture (`expected.json` → `encode[].encoded` — see README-encoding-goldens.md): three
 * carry the D7 traces — `png.encode.icc` (an iCCP chunk literally named `Skia`, inflating
 * to the 488-byte Skia-written ICC profile), `jpeg.encode.icc` and `webp.encode.icc` (the
 * same 488-byte blob verbatim in APP2 / ICCP) — and kodec diverges BY DESIGN (the iCCP
 * name is `kodec`; profiles pass through as-is; sRGB is native signalling: a PNG sRGB
 * chunk, a plain JFIF JPEG, nothing for WebP). The rebaseline is the fresh v0.1 golden
 * set documented in README-encoding-goldens.md.
 *
 * The gate, on every pinned golden and on fresh encodes:
 * 1. the ASCII sequence `Skia` must not appear anywhere in the output bytes — it catches
 *    the predecessor's iCCP NAME and stray raw text (a "made with Skia" COM marker); it is
 *    NOT a skcms detector (the blob's texts are UTF-16BE and sit inside a deflated PNG
 *    payload), which is what gate 2 is for;
 * 2. the skcms signature: the two UTF-16BE `mluc` records of the 488-byte blob
 *    ("sRGB Gamut with Linear Transfer", "Google Inc. 2016" — the `SkICC.cpp` writer
 *    constants, byte-extracted from `expected.json`) must not appear in any profile
 *    payload — the PNG iCCP payloads are INFLATED before the scan; JPEG APP2 and WebP
 *    ICCP payloads are raw. The structural rules (no profile chunk at all for
 *    Srgb/Untagged; Icc == the caller's bytes) are the other half of the enforcement;
 * 3. the golden bytes are reproduced exactly, SHA-256-pinned — the pins never move.
 * The negative tests bite three ways: a crafted iCCP named "Skia" (the raw scan), a
 * crafted iCCP named "Acme!" (the name rule alone), and the REAL 488-byte predecessor
 * blob injected under kodec's honest name (the signature rule alone) — plus the real
 * predecessor streams themselves, every traced one caught by the gate.
 */
class SkiaDivergenceGateTest {

    // ── the pinned provenance (kept in sync with README-encoding-goldens.md) ──

    private val goldens: Map<String, String> = mapOf(
        "png.corpus.palette.default.png" to "d881c0557da142b0461a4173663836575034a4059e890186ee8684b997f3cddf",
        "png.mire.default.png" to "f1c52c71658aefcd559acb97ee96c82f5eb1dc71336b21cceb6bcc6c13d8f363",
        "png.mire.srgb.png" to "775de97ac839a2d1731891e82ecdc8bbcebeda352133b948c8ca628b9e782f58",
        "png.mire.icc.png" to "81fc0d2f00f2cffc18d0ca0e39d90d964b30396fe77788de801c655e1f37ef1d",
        "jpeg.corpus.q90.default.jpg" to "7d4bb63e2c67aea38b36e56d532997203261200ff2d852c4ea38fe52563bb611",
        "jpeg.mire.q90.icc.jpg" to "6fe226c2ded41ffba6483f8b26025331157f06125ce3702f211771e888fe2d99",
        "webp.corpus.lossy.q80.webp" to "20897c75b974c432b0f8c14ab1fe3178facd15f2d8b048dd4c1722da9c0a4e8f",
        "webp.corpus.lossless.webp" to "bc88f5bc75f7adda8db4620c512fb9d82dee599243644983365b4f14ff070a7c",
        "webp.mire.lossless.icc.webp" to "978b99b03d550f57e8982adb314ff78b10a1931124a006d3f3fad8e37eab2798",
        "webp.mire.lossless.srgb.webp" to "1abdf2e7f8d9d9a8abedfeeae0905184e66c73df30615068d26c08f89b45e226",
    )

    /** The synthetic ICC profile the Icc goldens embed (32 deterministic bytes). */
    private val iccBlob = ByteArray(32) { (0x40 + it).toByte() }

    // ── the skcms signature, byte-extracted from the capture ────────────────
    // The predecessor's 488-byte ICC profile (expected.json encode[icc], SHA-256
    // cc3b57d60eed346634fd06a2726ab3a090782c42e8508b903c48e9c6694d0dd2) carries its two
    // texts as UTF-16BE `mluc` records — the constants of Skia's ICC writer
    // (SkICC.cpp). No ASCII "Skia" exists in the blob: these records ARE the anchor.
    private val skcmsDescUtf16be = "sRGB Gamut with Linear Transfer".toByteArray(Charsets.UTF_16BE)
    private val skcmsCopyrightUtf16be = "Google Inc. 2016".toByteArray(Charsets.UTF_16BE)

    /** First index of `needle` in `bytes` at or after `from` (-1 when absent). */
    private fun indexOf(bytes: ByteArray, needle: ByteArray, from: Int = 0): Int {
        if (needle.isEmpty() || bytes.size < needle.size) return -1
        for (i in from..bytes.size - needle.size) {
            if (bytes[i] != needle[0]) continue
            var j = 1
            while (j < needle.size && bytes[i + j] == needle[j]) j++
            if (j == needle.size) return i
        }
        return -1
    }

    private fun golden(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/encoding-goldens/$name")) { "missing golden $name" }
            .readBytes()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // ── the 16×16 alpha mire (the same generator the round-trip tests use) ──

    private fun mire(): Image {
        val w = 16
        val h = 16
        val image = Image(
            ImageSize(w, h), PixelFormat.RGBA_8888, AlphaMode.UNPREMULTIPLIED,
            ColorProfile.Untagged, ExifOrientation.NORMAL, isComplete = true,
        )
        var i = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                image.pixels[i] = (x * 255 / (w - 1)).toByte()
                image.pixels[i + 1] = (y * 255 / (h - 1)).toByte()
                image.pixels[i + 2] = ((x + y) * 255 / (w + h - 2)).toByte()
                image.pixels[i + 3] = ((x * h + y) * 255 / (w * h - 1)).toByte()
                i += 4
            }
        }
        return image
    }

    private fun withProfile(base: Image, profile: ColorProfile): Image =
        Image(base.size, base.pixelFormat, base.alphaMode, profile, base.orientation, base.isComplete, base.pixels)

    /** The mire carrying the synthetic Icc blob (the option-variant shapes' input). */
    private fun iccImage(): Image = withProfile(mire(), ColorProfile.Icc(iccBlob))

    // ── the format parsers (structural, no string scanning where a chunk exists) ──

    /** PNG chunk walk: (type, data) pairs after the 8-byte signature. */
    private fun pngChunks(bytes: ByteArray): List<Pair<String, ByteArray>> {
        val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertTrue(bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(signature), "not a PNG stream")
        val chunks = mutableListOf<Pair<String, ByteArray>>()
        var i = 8
        while (i + 12 <= bytes.size) {
            val length = ((bytes[i].toInt() and 0xFF) shl 24) or ((bytes[i + 1].toInt() and 0xFF) shl 16) or
                ((bytes[i + 2].toInt() and 0xFF) shl 8) or (bytes[i + 3].toInt() and 0xFF)
            val type = String(bytes, i + 4, 4, Charsets.US_ASCII)
            assertTrue(i + 12 + length <= bytes.size, "PNG chunk $type runs past the stream")
            chunks.add(type to bytes.copyOfRange(i + 8, i + 8 + length))
            i += 12 + length
        }
        return chunks
    }

    /** The iCCP chunk's profile name + the inflated profile bytes (the name is kodec's). */
    private fun pngIccp(png: ByteArray): Pair<String, ByteArray>? {
        val data = pngChunks(png).firstOrNull { it.first == "iCCP" }?.second ?: return null
        val zero = data.indexOf(0)
        assertTrue(zero > 0, "iCCP without a profile name")
        val name = String(data, 0, zero, Charsets.US_ASCII)
        assertTrue(data[zero + 1] == 0.toByte(), "iCCP compression method must be 0 (zlib)")
        val compressed = java.io.ByteArrayInputStream(data, zero + 2, data.size - zero - 2)
        val profile = InflaterInputStream(compressed).readBytes()
        return name to profile
    }

    private fun pngChunk(png: ByteArray, type: String): ByteArray? =
        pngChunks(png).firstOrNull { it.first == type }?.second

    /** The JPEG's concatenated ICC chain (the APP2 "ICC_PROFILE\0" markers), or null. */
    private fun jpegIccProfile(jpeg: ByteArray): ByteArray? {
        var i = 2 // past the SOI
        val parts = sortedMapOf<Int, ByteArray>()
        var count = 0
        while (i + 4 <= jpeg.size) {
            assertEquals(0xFF, jpeg[i].toInt() and 0xFF, "marker sync lost at $i")
            val marker = jpeg[i + 1].toInt() and 0xFF
            if (marker == 0xD8 || marker in 0xD0..0xD7) {
                i += 2
                continue
            }
            if (marker == 0xDA) break // the start of scan: the headers are done
            val length = ((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF)
            if (marker == 0xE2) {
                val payload = jpeg.copyOfRange(i + 4, i + 2 + length)
                if (payload.size >= 14 &&
                    String(payload, 0, 11, Charsets.US_ASCII) == "ICC_PROFILE" &&
                    payload[11] == 0.toByte()
                ) {
                    parts[payload[12].toInt() and 0xFF] = payload.copyOfRange(14, payload.size)
                    count = payload[13].toInt() and 0xFF
                }
            }
            i += 2 + length
        }
        if (parts.isEmpty()) return null
        assertEquals(parts.size, count, "the ICC chain is incomplete")
        val out = ByteArray(parts.values.sumOf { it.size })
        var o = 0
        for (part in parts.values) {
            part.copyInto(out, o)
            o += part.size
        }
        return out
    }

    /** A RIFF/WebP chunk's payload by four-character code, or null. */
    private fun webpChunk(webp: ByteArray, fourcc: String): ByteArray? {
        assertEquals("RIFF", String(webp, 0, 4, Charsets.US_ASCII))
        assertEquals("WEBP", String(webp, 8, 4, Charsets.US_ASCII))
        var i = 12
        while (i + 8 <= webp.size) {
            val cc = String(webp, i, 4, Charsets.US_ASCII)
            val length = (webp[i + 4].toInt() and 0xFF) or ((webp[i + 5].toInt() and 0xFF) shl 8) or
                ((webp[i + 6].toInt() and 0xFF) shl 16) or ((webp[i + 7].toInt() and 0xFF) shl 24)
            if (cc == fourcc) return webp.copyOfRange(i + 8, i + 8 + length)
            i += 8 + length + (length and 1) // the odd-length pad byte
        }
        return null
    }

    // ── the gate ────────────────────────────────────────────────────────────

    /**
     * Gate (a): the ASCII sequence "Skia" must not appear anywhere in the encoded
     * bytes — it catches the predecessor's iCCP profile NAME (PNG) and any stray raw
     * text (a "made with Skia" COM marker). It is NOT a skcms detector: the blob's
     * texts are UTF-16BE and a PNG iCCP payload is deflated — [assertNoSkcmsSignatures]
     * is the skcms half of the gate.
     */
    private fun assertNoSkiaTrace(bytes: ByteArray, what: String) {
        val needle = "Skia".toByteArray(Charsets.US_ASCII)
        val hit = indexOf(bytes, needle)
        if (hit >= 0) {
            throw AssertionError(
                "D7 gate: the predecessor's trace ('Skia') appears in $what at offset $hit",
            )
        }
    }

    /** Gate (a′): the skcms signature — neither UTF-16BE record of the 488-byte blob
     *  may appear in a profile payload (call with the INFLATED PNG iCCP bytes; the
     *  JPEG APP2 and WebP ICCP payloads are raw). */
    private fun assertNoSkcmsSignatures(payload: ByteArray, what: String) {
        val desc = indexOf(payload, skcmsDescUtf16be)
        if (desc >= 0) throw AssertionError(
            "D7 gate: the skcms profile description (\"sRGB Gamut with Linear Transfer\", UTF-16BE) " +
                "appears in $what at offset $desc",
        )
        val cprt = indexOf(payload, skcmsCopyrightUtf16be)
        if (cprt >= 0) throw AssertionError(
            "D7 gate: the skcms copyright record (\"Google Inc. 2016\", UTF-16BE) appears in $what at offset $cprt",
        )
    }

    /** Every profile payload a stream carries, per format: the INFLATED PNG iCCP bytes
     *  (every iCCP chunk), the JPEG APP2 chain, the WebP ICCP payload. */
    private fun profilePayloads(bytes: ByteArray, format: ImageFormat): List<ByteArray> = when (format) {
        ImageFormat.PNG -> pngChunks(bytes).filter { it.first == "iCCP" }.mapNotNull { (_, data) ->
            val zero = data.indexOf(0)
            if (zero <= 0) return@mapNotNull null
            InflaterInputStream(java.io.ByteArrayInputStream(data, zero + 2, data.size - zero - 2)).readBytes()
        }
        ImageFormat.JPEG -> listOfNotNull(jpegIccProfile(bytes))
        ImageFormat.WEBP -> listOfNotNull(webpChunk(bytes, "ICCP"))
        else -> emptyList()
    }

    /** Gate (b): the profile rules per format (§6.6 #12), structurally, plus gate (a′)
     *  on every profile payload the stream carries. */
    private fun assertProfileRules(name: String, bytes: ByteArray, format: ImageFormat, profile: ColorProfile, icc: ByteArray) {
        // The skcms signature on every profile payload (the PNG payloads are inflated
        // here — inflate-before-scan; JPEG/WebP payloads are raw).
        for (payload in profilePayloads(bytes, format)) {
            assertNoSkcmsSignatures(payload, "$name profile payload")
        }
        when (format) {
            ImageFormat.PNG -> {
                val iccp = pngIccp(bytes)
                val srgb = pngChunk(bytes, "sRGB")
                when (profile) {
                    is ColorProfile.Icc -> {
                        assertNoSkiaTrace(bytes, "$name (iCCP)")
                        val found = assertIs<Pair<String, ByteArray>>(iccp, "the Icc PNG must carry an iCCP chunk")
                        assertEquals("kodec", found.first, "the iCCP name is kodec's own, never a third-party name")
                        assertContentEquals(icc, found.second, "the iCCP profile bytes round-trip as-is")
                        assertNull(srgb, "an ICC-tagged PNG carries no sRGB chunk")
                    }
                    is ColorProfile.Srgb -> {
                        assertNull(iccp, "an sRGB PNG carries no profile blob (the native sRGB chunk instead)")
                        assertTrue(srgb != null, "the sRGB intent must produce a PNG sRGB chunk")
                    }
                    is ColorProfile.Untagged -> {
                        assertNull(iccp, "an untagged PNG carries no profile chunk")
                        assertNull(srgb, "an untagged PNG carries no sRGB chunk")
                    }
                }
            }
            ImageFormat.JPEG -> {
                val chain = jpegIccProfile(bytes)
                if (profile is ColorProfile.Icc) {
                    assertNoSkiaTrace(bytes, "$name (APP2)")
                    assertContentEquals(icc, assertIs(chain, "the Icc JPEG must carry an APP2 ICC chain"), "the APP2 bytes round-trip as-is")
                } else {
                    // Untagged AND Srgb: JPEG's sRGB intent is the plain JFIF stream.
                    assertNull(chain, "$name: JPEG carries no profile for ${profile::class.simpleName}")
                }
            }
            ImageFormat.WEBP -> {
                val iccp = webpChunk(bytes, "ICCP")
                if (profile is ColorProfile.Icc) {
                    assertNoSkiaTrace(bytes, "$name (ICCP)")
                    assertContentEquals(icc, assertIs(iccp, "the Icc WebP must carry an ICCP chunk"), "the ICCP bytes round-trip as-is")
                } else {
                    // Untagged AND Srgb: WebP has no sRGB chunk — sRGB encodes like untagged.
                    assertNull(iccp, "$name: WebP carries no profile for ${profile::class.simpleName}")
                }
            }
            else -> throw AssertionError("unexpected format $format")
        }
    }

    private fun profileFor(name: String, icc: ColorProfile.Icc): ColorProfile = when {
        name.contains(".icc.") -> icc
        name.contains(".srgb.") -> ColorProfile.Srgb
        else -> ColorProfile.Untagged
    }

    // ── the tests ───────────────────────────────────────────────────────────

    @Test
    fun goldensReproduceByteForByteAndShaPinned() {
        val mire = mire()
        for ((name, sha) in goldens) {
            val bytes = golden(name)
            // The SHA pin (the README table's authority): these never move.
            assertEquals(sha, sha256(bytes), "the golden $name is not what the README pins")
            assertNoSkiaTrace(bytes, "golden $name")
            // The mire goldens regenerate from the in-test generator (deterministic).
            if (name.contains(".mire.")) {
                val format = when {
                    name.startsWith("png.") -> ImageFormat.PNG
                    name.startsWith("jpeg.") -> ImageFormat.JPEG
                    else -> ImageFormat.WEBP
                }
                val options = when (format) {
                    ImageFormat.PNG -> EncodeOptions.Png()
                    ImageFormat.JPEG -> EncodeOptions.Jpeg(quality = 90)
                    else -> EncodeOptions.Webp(lossless = true)
                }
                val profile = profileFor(name, ColorProfile.Icc(iccBlob))
                val regenerated = ImageEncoder.encode(withProfile(mire, profile), format, options)
                assertContentEquals(bytes, regenerated, "the mire golden $name regenerates byte-identically")
            }
        }
    }

    @Test
    fun goldensReproduceFromTheirCommittedInputs() {
        val dataDir = testDataDir()
        val palette = ImageDecoder.decode(java.nio.file.Files.readAllBytes(dataDir.resolve("images/png.palette.png")))
        assertContentEquals(
            golden("png.corpus.palette.default.png"),
            ImageEncoder.encode(palette, ImageFormat.PNG, EncodeOptions.Png()),
            "the palette golden regenerates from its committed input",
        )
        val jpegSample = ImageDecoder.decode(java.nio.file.Files.readAllBytes(dataDir.resolve("images/jpeg.20x20.jpeg")))
        assertContentEquals(
            golden("jpeg.corpus.q90.default.jpg"),
            ImageEncoder.encode(jpegSample, ImageFormat.JPEG, EncodeOptions.Jpeg(quality = 90)),
            "the JPEG golden regenerates from its committed input",
        )
        val webpSample = ImageDecoder.decode(java.nio.file.Files.readAllBytes(dataDir.resolve("images/webp.20x20.webp")))
        assertContentEquals(
            golden("webp.corpus.lossy.q80.webp"),
            ImageEncoder.encode(webpSample, ImageFormat.WEBP, EncodeOptions.Webp(lossless = false, quality = 80)),
            "the lossy WebP golden regenerates from its committed input",
        )
        assertContentEquals(
            golden("webp.corpus.lossless.webp"),
            ImageEncoder.encode(webpSample, ImageFormat.WEBP, EncodeOptions.Webp(lossless = true)),
            "the lossless WebP golden regenerates from its committed input",
        )
    }

    private fun testDataDir(): java.nio.file.Path =
        java.nio.file.Path.of(requireNotNull(System.getProperty("kodec.test.data")) { "kodec.test.data is not set" })

    @Test
    fun everyGoldenPassesTheProfileRules() {
        val icc = ColorProfile.Icc(iccBlob)
        for ((name, _) in goldens) {
            val bytes = golden(name)
            val format = when {
                name.endsWith(".png") -> ImageFormat.PNG
                name.endsWith(".jpg") -> ImageFormat.JPEG
                else -> ImageFormat.WEBP
            }
            assertProfileRules(name, bytes, format, profileFor(name, icc), iccBlob)
        }
    }

    @Test
    fun freshEncodesPassTheD7Gate() {
        val mire = mire()
        val icc = ColorProfile.Icc(iccBlob)
        // Every format × profile combination, live: the gate holds on whatever kodec
        // encodes today, not only on the frozen goldens.
        for (format in listOf(ImageFormat.PNG, ImageFormat.JPEG, ImageFormat.WEBP)) {
            for (profile in listOf(ColorProfile.Untagged, ColorProfile.Srgb, icc)) {
                val options = when (format) {
                    ImageFormat.PNG -> EncodeOptions.Png()
                    ImageFormat.JPEG -> EncodeOptions.Jpeg(quality = 90)
                    else -> EncodeOptions.Webp(lossless = true)
                }
                val bytes = ImageEncoder.encode(withProfile(mire, profile), format, options)
                assertNoSkiaTrace(bytes, "a fresh ${format.name} encode")
                assertProfileRules("fresh ${format.name}/${profile::class.simpleName}", bytes, format, profile, iccBlob)
            }
        }
        // The option-variant shapes (M3): the profile emission is option-independent —
        // pinned, not assumed.
        assertProfileRules(
            "png.level0-paeth.icc", ImageEncoder.encode(iccImage(), ImageFormat.PNG,
                EncodeOptions.Png(compressionLevel = 0, filter = PngFilter.PAETH)),
            ImageFormat.PNG, icc, iccBlob,
        )
        assertProfileRules(
            "jpeg.progressive.icc", ImageEncoder.encode(iccImage(), ImageFormat.JPEG,
                EncodeOptions.Jpeg(quality = 90, progressive = true)),
            ImageFormat.JPEG, icc, iccBlob,
        )
        assertProfileRules(
            "webp.lossy.icc", ImageEncoder.encode(iccImage(), ImageFormat.WEBP,
                EncodeOptions.Webp(lossless = false, quality = 80)),
            ImageFormat.WEBP, icc, iccBlob,
        )
        // The WebP sRGB wire rule pinned as data: sRGB encodes like untagged.
        assertContentEquals(
            ImageEncoder.encode(withProfile(mire, ColorProfile.Untagged), ImageFormat.WEBP, EncodeOptions.Webp(lossless = true)),
            golden("webp.mire.lossless.srgb.webp"),
            "WebP has no sRGB chunk: the sRGB intent encodes like untagged",
        )
    }

    // ── the negative test: the gate must bite ───────────────────────────────

    /** A minimal well-formed PNG with one custom chunk (valid CRCs, real structure). */
    private fun craftedPng(chunks: List<Pair<String, ByteArray>>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val crc = CRC32()
        fun chunk(type: String, data: ByteArray) {
            val length = data.size
            out.write(byteArrayOf((length ushr 24).toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte()))
            val typed = type.toByteArray(Charsets.US_ASCII)
            out.write(typed)
            out.write(data)
            crc.reset()
            crc.update(typed)
            crc.update(data)
            val value = crc.value.toInt()
            out.write(byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()))
        }
        // IHDR (13 bytes: 1×1, 8-bit, RGBA, plus the five remaining fields)
        chunk("IHDR", byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0, 0, 0))
        for ((type, data) in chunks) chunk(type, data)
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

 private fun deflated(bytes: ByteArray): ByteArray =
        java.io.ByteArrayOutputStream().also { sink ->
            java.util.zip.DeflaterOutputStream(sink).use { it.write(bytes) }
        }.toByteArray()

    @Test
    fun theGateBitesOnASkiaInjection() {
        val skiaIccp = "Skia".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0) + deflated(iccBlob)
        val crafted = craftedPng(listOf("iCCP" to skiaIccp))
        // Shape 1 — the raw-byte scan bites on the injected iCCP name.
        val scan = assertFailsWith<AssertionError> { assertNoSkiaTrace(crafted, "the injected stream") }
        assertTrue("predecessor's trace" in scan.message!!, "the failure names the trace: ${scan.message}")
        // Shape 2 (M1) — a THIRD-PARTY name without "Skia": the structural NAME rule
        // bites on its own, with no raw scan to trip first.
        val acmeIccp = "Acme!".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0) + deflated(iccBlob)
        val acme = assertFailsWith<AssertionError> {
            assertProfileRules("acme", craftedPng(listOf("iCCP" to acmeIccp)), ImageFormat.PNG, ColorProfile.Icc(iccBlob), iccBlob)
        }
        assertTrue("kodec" in acme.message!!, "the name rule bites alone: ${acme.message}")
        // Shape 3 (B2) — the REAL 488-byte predecessor blob under kodec's HONEST name:
        // the raw scan passes (no ASCII "Skia" in the blob), the skcms signature rule
        // bites on the inflated payload.
        val kodecNamedSkcms = "kodec".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0) + deflated(predecessorSkcmsBlob())
        val honest = craftedPng(listOf("iCCP" to kodecNamedSkcms))
        assertNoSkiaTrace(honest, "the honest-named skcms stream")
        val signature = assertFailsWith<AssertionError> {
            assertNoSkcmsSignatures(profilePayloads(honest, ImageFormat.PNG).single(), "the injected skcms payload")
        }
        assertTrue("skcms" in signature.message!!, "the signature rule bites alone: ${signature.message}")
    }

    // ── the real predecessor streams (expected.json → encode[]) ─────────────

    /** The predecessor's 488-byte ICC profile (byte-extracted from the capture). */
    private fun predecessorSkcmsBlob(): ByteArray {
        val encoded = predecessorStreams().single { it.first == "png.encode.icc" }.second
        return pngIccp(encoded)!!.second.also {
            assertEquals(488, it.size, "the blob size")
            assertEquals("cc3b57d60eed346634fd06a2726ab3a090782c42e8508b903c48e9c6694d0dd2", sha256(it), "the blob identity")
            assertContentEquals(skcmsDescUtf16be, it.copyOfRange(268, 268 + skcmsDescUtf16be.size), "the desc record at 268")
            assertContentEquals(skcmsCopyrightUtf16be, it.copyOfRange(456, 456 + skcmsCopyrightUtf16be.size), "the cprt record at 456")
        }
    }

    /** The 26 predecessor streams: (case id, encoded bytes), parsed from the
     *  inventoried `expected.json` shape (`"encoded":"hex","id":"case"` pairs). */
    private fun predecessorStreams(): List<Pair<String, ByteArray>> {
        val text = String(java.nio.file.Files.readAllBytes(
            testDataDir().resolve("expected.json")), Charsets.UTF_8)
        val quote = "\""
        val s = "\\s*" // the regex \s* piece
        val pattern = quote + "encoded" + quote + s + ":" + s + quote + "([0-9a-f]*)" + quote + s + "," + s + quote + "id" + quote + s + ":" + s + quote + "([a-z0-9.-]+)" + quote
        val regex = Regex(pattern)
        fun hexBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
            ((Character.digit(hex[i * 2], 16) shl 4) or Character.digit(hex[i * 2 + 1], 16)).toByte()
        }
        val found = regex.findAll(text).map { Pair(it.groupValues[2], hexBytes(it.groupValues[1])) }.toList()
        assertEquals(26, found.size, "the expected.json encode[] shape shifted — re-audit before trusting this gate")
        return found
    }

    @Test
    fun theRealPredecessorTracedStreamsAreAllCaught() {
        val traced = listOf("png.encode.icc", "jpeg.encode.icc", "webp.encode.icc")
        for (id in traced) {
            val stream = predecessorStreams().single { it.first == id }.second
            val format = when {
                id.startsWith("png.") -> ImageFormat.PNG
                id.startsWith("jpeg.") -> ImageFormat.JPEG
                else -> ImageFormat.WEBP
            }
            // Gate (a): the raw scan catches the PNG by its "Skia" iCCP name; the
            // JPEG/WebP payload carries no ASCII "Skia" (documented: the scan alone
            // cannot be the skcms detector).
            if (format == ImageFormat.PNG) {
                val scan = assertFailsWith<AssertionError> { assertNoSkiaTrace(stream, id) }
                assertTrue("Skia" in scan.message!!, "$id: the name bites: ${scan.message}")
            } else {
                assertNoSkiaTrace(stream, "$id (no ASCII trace — documented)")
            }
            // Gate (a′): the skcms signature bites on EVERY traced stream — the PNG
            // payload is inflated first, the JPEG/WebP payloads are raw.
            val payloads = profilePayloads(stream, format)
            assertTrue(payloads.isNotEmpty(), "$id carries a profile payload")
            for (payload in payloads) {
                val caught = assertFailsWith<AssertionError> { assertNoSkcmsSignatures(payload, id) }
                assertTrue("skcms" in caught.message!!, "$id: the signature bites: ${caught.message}")
            }
            // Gate (b) — reached only after gate (a′) above: assertProfileRules runs
            // the signature scan on every profile payload FIRST, so this rejection may
            // fire at the signature rule; the structural checks (the name is kodec's
            // for PNG; the payload is the caller's bytes) sit behind it.
            assertFailsWith<AssertionError> {
                assertProfileRules(id, stream, format, ColorProfile.Icc(predecessorSkcmsBlob()), predecessorSkcmsBlob())
            }
        }
    }

    @Test
    fun theRealPredecessorUntaggedStreamsAreStructurallyClean() {
        // The 23 untagged predecessor streams carry no profile chunk — the same rule
        // kodec obeys: the structural rules pass on them as inputs (no trace either).
        val untagged = predecessorStreams().filter { it.first !in
            listOf("png.encode.icc", "jpeg.encode.icc", "webp.encode.icc") }
        assertEquals(23, untagged.size, "the clean-stream census")
        for ((id, stream) in untagged) {
            assertNoSkiaTrace(stream, id)
            assertTrue(profilePayloads(stream, when {
                id.startsWith("png.") -> ImageFormat.PNG
                id.startsWith("jpeg.") -> ImageFormat.JPEG
                else -> ImageFormat.WEBP
            }).isEmpty(), "$id carries no profile payload")
        }
    }

    @Test
    fun kodecDivergesFromThePredecessorExactlyAsDocumented() {
        val blob = predecessorSkcmsBlob()
        val mire = mire()
        val iccImage = withProfile(mire, ColorProfile.Icc(blob))

        // PNG: the SAME profile bytes under a DIFFERENT name — the pass-through is
        // byte-exact, the name is the D7 divergence (the predecessor wrote "Skia").
        val kodecPng = ImageEncoder.encode(iccImage, ImageFormat.PNG, EncodeOptions.Png())
        val (kodecName, kodecInflated) = assertIs<Pair<String, ByteArray>>(pngIccp(kodecPng))
        assertEquals("kodec", kodecName, "the documented divergence: kodec's own iCCP name")
        assertContentEquals(blob, kodecInflated, "the caller's profile passes through byte-exactly")
        val predecessorPng = predecessorStreams().single { it.first == "png.encode.icc" }.second
        assertEquals("Skia", assertIs<Pair<String, ByteArray>>(pngIccp(predecessorPng)).first, "the predecessor named it Skia")
        assertContentEquals(blob, assertIs<Pair<String, ByteArray>>(pngIccp(predecessorPng)).second, "the same inflated profile bytes")

        // JPEG: the blob verbatim in the APP2 chain — kodec's payload == the
        // predecessor's payload (the streams differ, the profile does not).
        val kodecJpeg = ImageEncoder.encode(iccImage, ImageFormat.JPEG, EncodeOptions.Jpeg(quality = 90))
        assertContentEquals(blob, assertIs(jpegIccProfile(kodecJpeg)), "the APP2 chain carries the caller's bytes")
        assertContentEquals(
            jpegIccProfile(kodecJpeg),
            jpegIccProfile(predecessorStreams().single { it.first == "jpeg.encode.icc" }.second),
            "the same profile bytes the predecessor embedded",
        )

        // WebP: the blob verbatim in the ICCP chunk.
        val kodecWebp = ImageEncoder.encode(iccImage, ImageFormat.WEBP, EncodeOptions.Webp(lossless = true))
        assertContentEquals(blob, assertIs(webpChunk(kodecWebp, "ICCP")), "the ICCP chunk carries the caller's bytes")
        assertContentEquals(
            webpChunk(kodecWebp, "ICCP"),
            webpChunk(predecessorStreams().single { it.first == "webp.encode.icc" }.second, "ICCP"),
            "the same profile bytes the predecessor embedded",
        )
    }
}
