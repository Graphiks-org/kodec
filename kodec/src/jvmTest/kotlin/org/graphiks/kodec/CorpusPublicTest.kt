package org.graphiks.kodec

import kotlinx.io.Buffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume
import org.graphiks.kodec.internal.jvm.KodecLibrary

/**
 * Replays the frozen decode corpus (4168 cases, `decode.tsv`) through the PUBLIC API —
 * [ImageDecoder.probe] for the open verdict, [ImageDecoder.open] + [ImageDecodeSession.read]
 * for the decode verdict and the golden bytes — the same cases and comparisons as the
 * internal `CorpusJvmTest` (which stays the authority and is untouched), with the public
 * verdict mapping: native Success → `Complete`, IncompleteInput → `TRUNCATED`,
 * InvalidInput/ErrorInInput → `CORRUPT`, Unimplemented/Unsupported → `UNSUPPORTED_FEATURE`.
 *
 * Same accounting discipline, hard-gated: 4168 cases, 0 failures, 347 skipped (342 BGRA
 * rows replayed for the OPEN verdict only — their decode is the Kotlin `toPixelFormat`
 * layer, spec §2; 5 capability ids not executed at all; every non-native-format row would
 * surface `UNSUPPORTED_FORMAT` from the public sniff — the corpus carries none today, so
 * the count is asserted at zero and the branch is kept for plan 5), 2645 golden
 * comparisons (2131 rows against their own golden + 514 re-comparisons against the
 * aligned sibling's), 768 Complete decodes (580 replayed as themselves + 188 resolved
 * rows whose sibling decodes completely; every delivered row is byte-compared).
 * Exact-target sizing is not part of the replay: the corpus replays identity-size
 * decodes; the scaled oracles live in the T4 tests.
 *
 * Stride note: the harness captured stride VARIANTS as sibling rows. The WebP backend
 * refuses every caller stride not multiple of 4 BEFORE rendering any row
 * (`webp_backend.cpp:228-230`, Skia-faithful) — those rows record the refusal, their
 * goldens are all-pad, and the verdict is outside the public API's input domain (§6.5
 * buffers are tightly packed: `rowStride = width × bytesPerPixel`, always a multiple of
 * 4). Unaligned-stride rows therefore resolve against their aligned sibling (the
 * harness's own verdict for the feed the public API makes); PNG/JPEG have no such rule
 * and replay as themselves.
 */
class CorpusPublicTest {

    /** The harness's closed capability-skip list (corpus_decode_test.cpp:66). */
    private val capabilitySkips = setOf(
        "common/png.animated",           // APNG is out of scope (KDC_UNSUPPORTED)
        "common/jpeg.cmyk",              // CMYK decoding is out of scope
        "common/png.icc.to-srgb",        // colourimetric conversion to sRGB is out of scope
        "common/jpeg.icc.split.to-srgb",
        "common/webp.icc.to-srgb",
    )

    private data class Case(
        val id: String,
        val file: String,
        val open: String,
        val decode: String,
        val width: Int,
        val height: Int,
        val premul: Int,
        val color: String,
        val rowBytes: Int,
        val pad: Byte,
        val pixels: String,
    )

    /** The TSV's native verdict → the public [DecodeError] the adapter must surface. */
    private fun expectedReason(verdict: String): DecodeError? = when (verdict) {
        "Success" -> null
        "IncompleteInput", "NeedInput" -> DecodeError.TRUNCATED
        "InvalidInput", "ErrorInInput", "Corrupt" -> DecodeError.CORRUPT
        "Unimplemented", "Unsupported" -> DecodeError.UNSUPPORTED_FEATURE
        "Limit" -> DecodeError.LIMIT_EXCEEDED
        "OutOfMemory" -> DecodeError.OUT_OF_MEMORY
        else -> DecodeError.INTERNAL
    }

    @Test
    fun replayWholeCorpusThroughThePublicApi() {
        // Explicit, visible skip when the library cannot be resolved — never a silent green.
        Assume.assumeTrue(
            "libkodec unavailable: set KODEC_NATIVE_LIB to the built library (kodec-native/build/native)",
            KodecLibrary.isAvailable(),
        )
        val corpusDir = System.getProperty("kodec.corpus.dir")
            ?: error("kodec.corpus.dir is not set (wired by the Gradle jvmTest task)")
        val dataDir = requireNotNull(System.getProperty("kodec.test.data")) {
            "kodec.test.data is not set (wired by the Gradle jvmTest task)"
        }
        val cases = readCases(Path.of(corpusDir, "decode.tsv"))
        // The harness captured stride variants as sibling rows. The WebP backend
        // refuses any caller stride with `stride % 4 != 0` before rendering a row
        // (webp_backend.cpp:228-230, categorical and Skia-faithful), so an unaligned
        // row's verdict — and its all-pad golden — record the refusal, not a decode.
        // The aligned sibling of the same file carries the verdict for the feed the
        // public API makes (§6.5 buffers are tightly packed; there is no stride knob).
        val alignedSibling = HashMap<String, Case>().also { index ->
            for (case in cases) {
                if (case.color == "BGRA") continue // BGRA-output rows: the Kotlin layer, not a pixel truth
                val key = "${case.file}|${case.premul}"
                val existing = index[key]
                if (existing == null || (case.rowBytes % 4 == 0 && existing.rowBytes % 4 != 0)) index[key] = case
            }
        }
        val failures = mutableListOf<String>()
        var bgraSkipped = 0
        var capabilitySkipped = 0
        var nonNativeAsserted = 0
        var comparedGoldens = 0
        var completeDecodes = 0
        var strideResolved = 0
        var ownGoldens = 0
        var siblingGoldens = 0
        var openVerdictsAsserted = 0
        var failedOpenProbes = 0
        val capabilitySeen = mutableMapOf<String, Int>()
        val startedAt = System.currentTimeMillis()

        for (case in cases) {
            when {
                case.color == "BGRA" -> {
                    println("SKIPPED ${case.id} (BGRA output: spec §2 non-goal, Kotlin toPixelFormat layer — public open verdict only)")
                    val failedOpen = replayOpen(case, dataDir, failures)
                    openVerdictsAsserted++
                    if (failedOpen) failedOpenProbes++
                    bgraSkipped++
                }
                case.id in capabilitySkips -> {
                    println("SKIPPED ${case.id} (spec §2 non-goal: APNG / CMYK / colour conversion)")
                    capabilitySeen.merge(case.id, 1, Int::plus)
                    capabilitySkipped++
                }
                isNonNative(case.file) -> {
                    // The public sniff routes these to UNSUPPORTED_FORMAT — that IS the
                    // expected public verdict until the pure-Kotlin engines arrive.
                    val bytes = Files.readAllBytes(Path.of(dataDir, case.file))
                    val thrown = assertFails(case) { ImageDecoder.probe(bufferOf(bytes)) }
                    if (thrown?.reason != DecodeError.UNSUPPORTED_FORMAT) {
                        failures.add("FAIL ${case.id}: expected UNSUPPORTED_FORMAT for a non-native format, got $thrown")
                    }
                    println("SKIPPED ${case.id} (not yet decodable: pure-Kotlin engines arrive in plan 5 — public UNSUPPORTED_FORMAT asserted)")
                    nonNativeAsserted++
                    openVerdictsAsserted++
                    if (thrown != null) failedOpenProbes++
                }
                else -> {
                    var effective = case
                    if (case.rowBytes % 4 != 0) {
                        alignedSibling["${case.file}|${case.premul}"]?.let { sibling ->
                            if (sibling.id != case.id && sibling.rowBytes % 4 == 0) {
                                effective = sibling
                                strideResolved++
                            }
                        }
                    }
                    val (goldens, completes, failedOpen) = replay(effective, case, dataDir, corpusDir, failures)
                    comparedGoldens += goldens
                    completeDecodes += completes
                    if (effective.id != case.id) siblingGoldens += goldens else ownGoldens += goldens
                    openVerdictsAsserted++
                    if (failedOpen) failedOpenProbes++
                }
            }
        }
        for (id in capabilitySkips) {
            assertEquals(1, capabilitySeen[id] ?: 0, "capability id $id must match one TSV row")
        }

        if (failures.isNotEmpty()) {
            println("first public failures (of ${failures.size}):")
            failures.take(12).forEach { println("  $it") }
        }
        val elapsed = (System.currentTimeMillis() - startedAt) / 1000.0
        val skipped = bgraSkipped + capabilitySkipped + nonNativeAsserted
        println(
            "public corpus: ${cases.size} cases, ${failures.size} failures, $skipped skipped " +
                "(BGRA open-only: $bgraSkipped, capability not executed: $capabilitySkipped, " +
                "non-native UNSUPPORTED_FORMAT asserted: $nonNativeAsserted) in ${elapsed}s; " +
                "goldens compared byte-for-byte: $comparedGoldens (unique goldens: $ownGoldens; " +
                "sibling re-comparisons: $siblingGoldens); " +
                "Complete decodes (every row byte-compared): $completeDecodes; " +
                "unaligned-stride (stride % 4) rows resolved against their aligned sibling: $strideResolved; " +
                "open verdicts asserted: $openVerdictsAsserted (failed-open probes: $failedOpenProbes)",
        )
        // The stride-artifact class is a property of the frozen capture: gate it.
        assertEquals(514, strideResolved, "unaligned-stride sibling-resolved count drifted")
        // The frozen-corpus gates — any drift is an unexamined change.
        assertEquals(4168, cases.size, "case count drifted")
        assertEquals(342, bgraSkipped, "BGRA skip count drifted")
        assertEquals(5, capabilitySkipped, "capability skip count drifted")
        assertEquals(0, nonNativeAsserted, "non-native count drifted (plan 5 must revisit this gate)")
        assertEquals(347, bgraSkipped + capabilitySkipped + nonNativeAsserted, "total skip count drifted")
        assertEquals(2645, comparedGoldens, "compared-golden count drifted")
        // 2131 rows against their own golden + 514 re-comparisons against the
        // aligned sibling's (the unaligned rows' own goldens are all-pad refusal
        // records, not pixel truth).
        assertEquals(2131, ownGoldens, "own-golden count drifted")
        assertEquals(514, siblingGoldens, "sibling-golden count drifted")
        // 580 rows replayed as themselves + 188 unaligned-stride rows whose
        // aligned sibling decodes completely (the public verdict for the class).
        assertEquals(768, completeDecodes, "Complete-decode count drifted")
        // 3821 replayed rows + 342 BGRA rows (+ any non-native row): every case's
        // open verdict goes through the public mapping exactly once.
        assertEquals(4163, openVerdictsAsserted, "open-verdict count drifted")
        assertEquals(1200, failedOpenProbes, "failed-open probe count drifted")
        val dashRows = cases.count { it.decode == "-" }
        val failedOpens = cases.count { it.open != "Success" }
        println(
            "decode \"-\": $dashRows rows, identical to the failed opens: $failedOpens " +
                "(truncated-open ${cases.count { it.open == "IncompleteInput" }}, " +
                "corrupt-open ${cases.count { it.open == "InvalidInput" }}, " +
                "unsupported-open ${cases.count { it.open == "Unimplemented" }})",
        )
        assertEquals(failedOpens, dashRows, "the \"-\" decode column must be exactly the failed opens")
        assertTrue(failures.isEmpty(), "${failures.size} public corpus failures; first:\n${failures.take(20).joinToString("\n")}")
    }

    /** The public open verdict only (the BGRA rows' disposition). Returns `true` when the open failed. */
    private fun replayOpen(case: Case, dataDir: String, failures: MutableList<String>): Boolean {
        val bytes = try {
            Files.readAllBytes(Path.of(dataDir, case.file))
        } catch (error: java.io.IOException) {
            failures.add("FAIL ${case.id}: unreadable image: ${case.file} (${error.message})")
            return false
        }
        val thrown = assertFails(case) { ImageDecoder.probe(bufferOf(bytes)) }
        val expected = expectedReason(case.open)
        when {
            expected == null && thrown != null ->
                failures.add("FAIL ${case.id}: open ${case.open} must succeed through probe, got $thrown")
            expected != null && (thrown == null || thrown.reason != expected) ->
                failures.add("FAIL ${case.id}: open expected $expected, got $thrown")
        }
        return thrown != null
    }

    /**
     * One case through the public path: [ImageDecoder.probe] (the open verdict, compared
     * against the TSV's `open` cell through the public mapping), then — for a Success open —
     * [ImageDecoder.open], the pad-filled buffer and the read loop until the frame settles,
     * the settled verdict compared against the `decode` cell and the bytes against the
     * golden. Returns (goldens compared, Complete decodes, open failed).
     */
    private fun replay(
        case: Case,
        requested: Case,
        dataDir: String,
        corpusDir: String,
        failures: MutableList<String>,
    ): Triple<Int, Int, Boolean> {
        val fail: (String) -> Unit = { detail -> failures.add("FAIL ${requested.id}: $detail") }
        var goldens = 0
        var completes = 0
        val bytes = try {
            Files.readAllBytes(Path.of(dataDir, case.file))
        } catch (error: java.io.IOException) {
            fail("unreadable image: ${case.file} (${error.message})")
            return Triple(goldens, completes, false)
        }
        // The open verdict.
        val openThrown = assertFails(case) { ImageDecoder.probe(bufferOf(bytes)) }
        val expectedOpen = expectedReason(case.open)
        when {
            expectedOpen == null && openThrown != null -> {
                fail("open must succeed, got $openThrown")
                return Triple(goldens, completes, false)
            }
            expectedOpen != null && (openThrown == null || openThrown.reason != expectedOpen) -> {
                fail("open: expected $expectedOpen, got $openThrown")
                return Triple(goldens, completes, false)
            }
            expectedOpen != null -> return Triple(goldens, completes, true) // a failed open: done
        }
        // The decode.
        val options = DecodeOptions(
            alphaMode = if (case.premul == 1) AlphaMode.PREMULTIPLIED else AlphaMode.UNPREMULTIPLIED,
            incomplete = IncompletePolicy.ACCEPT_PARTIAL,
        )
        val session = try {
            ImageDecoder.open(bufferOf(bytes), options)
        } catch (error: ImageDecodingException) {
            fail("open succeeded at probe but threw at open: $error")
            return Triple(goldens, completes, false)
        }
        try {
            val produced = session.outputSize(0)
            if (produced != ImageSize(case.width, case.height)) {
                fail("outputSize: expected ${case.width}x${case.height}, got ${produced.width}x${produced.height}")
                return Triple(goldens, completes, false)
            }
            val buffer = ImageBuffer(
                produced,
                options.pixelFormat,
                options.alphaMode ?: session.info.alphaMode,
                session.info.colorProfile,
            )
            try {
                buffer.pixels.fill(case.pad)
                var settled: ReadResult? = null
                var thrownReason: DecodeError? = null
                while (settled == null && thrownReason == null) {
                    try {
                        when (val result = session.read(buffer, 0)) {
                            is ReadResult.Rows -> {}
                            else -> settled = result
                        }
                    } catch (expected: ImageDecodingException) {
                        // A thrown public verdict (unsupported feature, limit, OOM):
                        // named, and compared through the same mapping.
                        thrownReason = expected.reason
                    }
                }
                val matched = when {
                    settled is ReadResult.Complete -> case.decode == "Success"
                    settled is ReadResult.Incomplete -> when (settled.reason) {
                        DecodeError.TRUNCATED -> case.decode == "IncompleteInput"
                        // The public CORRUPT covers both native corrupt verdicts.
                        DecodeError.CORRUPT -> case.decode == "InvalidInput" || case.decode == "ErrorInInput"
                        else -> false
                    }
                    else -> thrownReason != null && expectedReason(case.decode) == thrownReason
                }
                if (!matched) {
                    fail("decode: expected ${case.decode}, got ${settled ?: "throw $thrownReason"}")
                    return Triple(goldens, completes, false)
                }
                if (settled is ReadResult.Complete) {
                    completes++
                }
                if (case.pixels == "-") return Triple(goldens, completes, false)
                val goldenPath = Path.of(case.pixels).let { path ->
                    if (path.isAbsolute) path else Path.of(corpusDir).resolve(path)
                }
                val golden = try {
                    Files.readAllBytes(goldenPath)
                } catch (error: java.io.IOException) {
                    fail("unreadable golden: ${case.pixels} (${error.message})")
                    return Triple(goldens, completes, false)
                }
                val size = case.height * case.rowBytes
                if (golden.size != size) {
                    fail("pixels: golden of ${golden.size} bytes, buffer of $size")
                    return Triple(goldens, completes, false)
                }
                goldens++
                // The harness layout: each row is width*4 pixel bytes followed by
                // `row_bytes - width*4` bytes of the case's pad fill. The public
                // buffer is tightly packed by design (§6.5 — no stride knob), so
                // the comparison reconstructs the harness rows: the public row
                // pixels, then the pad.
                val pixelWidth = produced.width * 4
                val rowPad = case.rowBytes - pixelWidth
                if (rowPad < 0) {
                    fail("pixels: row_bytes ${case.rowBytes} below the pixel width $pixelWidth")
                    return Triple(goldens, completes, false)
                }
                var mismatch: Int? = null
                var offset = 0
                for (row in 0 until case.height) {
                    if (mismatch == null) {
                        for (i in 0 until pixelWidth) {
                            if (golden[offset + i] != buffer.pixels[row * pixelWidth + i]) {
                                mismatch = offset + i
                                break
                            }
                        }
                    }
                    if (mismatch == null) {
                        for (p in 0 until rowPad) {
                            if (golden[offset + pixelWidth + p] != case.pad) {
                                mismatch = offset + pixelWidth + p
                                break
                            }
                        }
                    }
                    offset += case.rowBytes
                }
                if (mismatch != null) fail("pixels: first differing offset $mismatch (of $size)")
            } finally {
                buffer.close()
            }
        } finally {
            session.close()
        }
        return Triple(goldens, completes, false)
    }

    private fun assertFails(case: Case, block: () -> Unit): ImageDecodingException? {
        try {
            block()
        } catch (expected: ImageDecodingException) {
            return expected
        } catch (error: RuntimeException) {
            // A caller-error or session guard must never stand in for a verdict.
            throw IllegalStateException("${case.id}: unexpected ${error.javaClass.simpleName}: ${error.message}", error)
        }
        return null
    }

    private fun isNonNative(file: String): Boolean =
        listOf(".gif", ".bmp", ".ico", ".wbmp").any { file.lowercase().endsWith(it) }

    private fun bufferOf(bytes: ByteArray): Buffer = Buffer().apply { write(bytes, 0, bytes.size) }

    /** Parses `decode.tsv` (12 tab-separated columns; header line first). */
    private fun readCases(table: Path): List<Case> {
        val lines = Files.readAllLines(table)
        assertTrue(lines.isNotEmpty(), "the corpus TSV is empty: $table")
        assertTrue(lines.first().startsWith("id\tfile\topen\tdecode\twidth"), "unexpected TSV header")
        return lines.drop(1).filter { it.isNotEmpty() }.map { line ->
            val cells = line.split("\t")
            require(cells.size == 12) { "corpus row has ${cells.size} columns instead of 12: ${cells.first()}" }
            Case(
                id = cells[0],
                file = cells[1],
                open = cells[2],
                decode = cells[3],
                width = cells[4].toInt(),
                height = cells[5].toInt(),
                premul = cells[7].toInt(),
                color = cells[8],
                rowBytes = cells[9].toInt(),
                pad = cells[10].removePrefix("0x").toInt(16).toByte(),
                pixels = cells[11],
            )
        }
    }
}
