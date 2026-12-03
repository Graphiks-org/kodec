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
 * The D7 hard gate (design D7 + Q2): the predecessor left its trace in encoded bytes —
 * "Skia" as the iCCP profile NAME and the skcms-serialized sRGB profile as the blob —
 * and kodec diverges BY DESIGN (the capture holds no predecessor-encoded bytes, so the
 * rebaseline is the fresh v0.1 golden set documented in README-encoding-goldens.md).
 *
 * The gate, on every pinned golden and on fresh encodes:
 * 1. the ASCII sequence `Skia` must not appear anywhere in the output bytes (the
 *    predecessor's iCCP name and any skcms-written profile description both carry it —
 *    the raw-byte scan IS the skcms-blob signature in the absence of predecessor bytes);
 * 2. the structural profile rules per format (PNG iCCP named `kodec` / sRGB chunk /
 *    nothing; JPEG APP2 ICC chain / plain JFIF; WebP ICCP / none);
 * 3. the golden bytes are reproduced exactly, SHA-256-pinned — the pins never move.
 * The negative test injects a crafted iCCP chunk named "Skia" and proves the gate bites.
 */
class D7EncodeGateTest {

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
     * bytes — the predecessor's iCCP profile name, and any skcms-serialized profile
     * description (both carry the trace; the capture holds no predecessor bytes, so
     * the ASCII marker IS the skcms signature's anchor).
     */
    private fun assertNoSkiaTrace(bytes: ByteArray, what: String) {
        val needle = "Skia".toByteArray(Charsets.US_ASCII)
        var hit = bytes.indexOfFirst { it == needle[0] }
        while (hit >= 0 && hit + needle.size <= bytes.size) {
            if (bytes.copyOfRange(hit, hit + needle.size).contentEquals(needle)) {
                throw AssertionError(
                    "D7 gate: the predecessor's trace ('Skia') appears in $what at offset $hit",
                )
            }
            hit = bytes.indices.drop(hit + 1).firstOrNull { bytes[it] == needle[0] } ?: -1
        }
    }

    /** Gate (b): the profile rules per format (§6.6 #12), structurally. */
    private fun assertProfileRules(name: String, bytes: ByteArray, format: ImageFormat, profile: ColorProfile, icc: ByteArray) {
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
        val dataDir = Path_of_testData()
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

    private fun Path_of_testData(): java.nio.file.Path =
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

    @Test
    fun theGateBitesOnASkiaInjection() {
        val skiaIccp = "Skia".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0) +
            java.util.zip.Deflater().let { deflater ->
                java.io.ByteArrayOutputStream().also { sink ->
                    java.util.zip.DeflaterOutputStream(sink, deflater).use { it.write(iccBlob) }
                }.toByteArray()
            }
        val crafted = craftedPng(listOf("iCCP" to skiaIccp))
        // The raw-byte scan bites on the injected iCCP name.
        val scan = assertFailsWith<AssertionError> { assertNoSkiaTrace(crafted, "the injected stream") }
        assertTrue("predecessor's trace" in scan.message!!, "the failure names the trace: ${scan.message}")
        // And the structural check bites on the same chunk (the raw scan trips first —
        // either gate failure proves the bite).
        val structural = assertFailsWith<AssertionError> { assertProfileRules("injected", crafted, ImageFormat.PNG, ColorProfile.Icc(iccBlob), iccBlob) }
        assertTrue("D7 gate" in structural.message!!, "the structural gate fires: ${structural.message}")
        // The same crafted stream renamed to kodec's name passes the structural check.
        val kodecIccp = "kodec".toByteArray(Charsets.US_ASCII) + skiaIccp.copyOfRange(4, skiaIccp.size)
        assertProfileRules("honest", craftedPng(listOf("iCCP" to kodecIccp)), ImageFormat.PNG, ColorProfile.Icc(iccBlob), iccBlob)
    }
}
