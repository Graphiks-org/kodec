package org.graphiks.kodec.internal.jvm

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume

/**
 * Replays the frozen decode corpus (4179 cases, `decode.tsv` extracted by
 * `kodec-native/tools/extract_corpus.py`) through [KodecSession] — the same cases, call
 * order and comparisons as the C harness `corpus_decode_test.cpp`, plus its exact
 * accounting gate: 4179 cases, 0 failures, 346 skipped (342 BGRA Kotlin-layer outputs +
 * 3 spec-§2 non-goals + 1 Kotlin-route id), every skip labelled.
 *
 * Replay order per case (mirrors `run_pass`): pushes (512-byte chunks — every case, so the
 * wrapper's offset/length path is exercised everywhere), `eof`, `info` (the open verdict,
 * compared against the TSV's `open` cell), then for a `Success` open: `configure` with the
 * case's premultiplication flag, a `height × row_bytes` buffer filled with the case's pad,
 * one whole-image `read` — decode status compared against the `decode` cell and the
 * delivered bytes compared byte-for-byte against the golden `pixels/<id>.bin`.
 *
 * Differences to the C harness, by design (it already proved the chunking invariants):
 * one feeding mode instead of five, and no per-push pre-EOF READY polling — the corpus
 * replay here pins status + bytes parity through the JVM binding, not the feeding-mode
 * invariants.
 *
 * BGRA cases are replayed for the open verdict only (their decode is the Kotlin
 * `toPixelFormat` layer's, out of the C contract's scope); the three capability ids are
 * not executed at all, exactly like the harness's closed skip list; the Kotlin-route
 * ids (ICO — the pure-Kotlin engines' formats since the T7 flip) assert the routing
 * invariant instead: the session must refuse the file (the harness's own disposition,
 * mirrored), the row's oracle truth arbitrated by the public replay.
 */
class CorpusJvmTest {

    /** The harness's closed capability-skip list (corpus_decode_test.cpp:66). */
    private val capabilitySkips = setOf(
        "common/png.icc.to-srgb",        // colourimetric conversion to sRGB is out of scope
        "common/jpeg.icc.split.to-srgb",
        "common/webp.icc.to-srgb",
    )

    /** The harness's closed Kotlin-route list (corpus_decode_test.cpp): the formats
     *  whose decode is the pure-Kotlin engines' — the native session must refuse. */
    private val kotlinRouteSkips = setOf(
        "common/ico.mixed",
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

    @Test
    fun replayWholeCorpus() {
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
        val failures = mutableListOf<String>()
        var bgraSkipped = 0
        var capabilitySkipped = 0
        var kotlinSkipped = 0
        var comparedGoldens = 0
        var successDecodes = 0
        val capabilitySeen = mutableMapOf<String, Int>()
        val kotlinSeen = mutableMapOf<String, Int>()
        val startedAt = System.currentTimeMillis()

        for (case in cases) {
            when {
                case.color == "BGRA" -> {
                    println("SKIPPED ${case.id} (BGRA output: spec §2 non-goal, Kotlin toPixelFormat layer)")
                    val (goldens, successes) = replay(case, dataDir, corpusDir, failures, compareOutput = false)
                    comparedGoldens += goldens
                    successDecodes += successes
                    bgraSkipped++
                }
                case.id in capabilitySkips -> {
                    println("SKIPPED ${case.id} (spec §2 non-goal: colour conversion)")
                    capabilitySeen.merge(case.id, 1, Int::plus)
                    capabilitySkipped++
                }
                case.id in kotlinRouteSkips -> {
                    // The Kotlin engines' format: the session must refuse the file
                    // (the routing invariant; the row's oracle truth is arbitrated
                    // by the public replay).
                    println("SKIPPED ${case.id} (Kotlin-engine format: the native session refuses it — asserted)")
                    val bytes = Files.readAllBytes(Path.of(dataDir, case.file))
                    KodecSession.open().use { session ->
                        var offset = 0
                        while (offset < bytes.size) {
                            val chunk = minOf(512, bytes.size - offset)
                            session.push(bytes, offset, chunk)
                            offset += chunk
                        }
                        session.eof()
                        val verdict = session.info()
                        assertEquals(Status.Unimplemented, verdict.status, "${case.id}: the native session must refuse a Kotlin-route format")
                    }
                    kotlinSeen.merge(case.id, 1, Int::plus)
                    kotlinSkipped++
                }
                else -> {
                    val (goldens, successes) = replay(case, dataDir, corpusDir, failures, compareOutput = true)
                    comparedGoldens += goldens
                    successDecodes += successes
                }
            }
        }
        // The capability list must actually match the TSV: each id exactly once
        // (corpus_decode_test.cpp:813 — a list that no longer matches would mask failures).
        for (id in capabilitySkips) {
            assertEquals(1, capabilitySeen[id] ?: 0, "capability id $id must match one TSV row")
        }
        for (id in kotlinRouteSkips) {
            assertEquals(1, kotlinSeen[id] ?: 0, "kotlin-route id $id must match one TSV row")
        }

        val elapsed = (System.currentTimeMillis() - startedAt) / 1000.0
        val skipped = bgraSkipped + capabilitySkipped + kotlinSkipped
        println(
            "corpus: ${cases.size} cases, ${failures.size} failures, $skipped skipped " +
                "(BGRA skipped: $bgraSkipped, capability skipped: $capabilitySkipped, " +
                "kotlin-route skipped: $kotlinSkipped) in ${elapsed}s; " +
                "goldens compared byte-for-byte: $comparedGoldens; " +
                "Success decodes with rows == height asserted: $successDecodes",
        )
        // The corpus is a frozen capture: any drift is an unexamined change.
        assertEquals(4179, cases.size, "case count drifted")
        assertEquals(342, bgraSkipped, "BGRA skip count drifted")
        assertEquals(3, capabilitySkipped, "capability skip count drifted")
        assertEquals(1, kotlinSkipped, "kotlin-route skip count drifted")
        assertEquals(346, bgraSkipped + capabilitySkipped + kotlinSkipped, "total skip count drifted")
        // The compared-golden arithmetic: 2977 Success opens − 318 BGRA-Success rows
        // (never decoded) − 3 capability-Success rows (never executed) = 2655 — the
        // honest count of byte comparisons, NOT the 2977 golden files the TSV carries.
        // (The K3 round: png.animated replays since then — its oracle golden is
        // kodec's frame 0 byte-for-byte — plus the four kodec-pinned png.anim.*
        // Success rows.)
        assertEquals(2655, comparedGoldens, "compared-golden count drifted")
        assertEquals(589, successDecodes, "Success-decode count drifted")
        // The "-" decode column is EXACTLY the failed opens (frozen-corpus shape):
        // 1200 rows = 1104 truncated-open + 95 corrupt-open + 1 unsupported-open
        // (24 of them BGRA rows); every Success open carries a decode verdict.
        val dashRows = cases.count { it.decode == "-" }
        val failedOpens = cases.count { it.open != "Success" }
        println(
            "decode \"-\": $dashRows rows, identical to the failed opens: $failedOpens " +
                "(truncated-open ${cases.count { it.open == "IncompleteInput" }}, " +
                "corrupt-open ${cases.count { it.open == "InvalidInput" }}, " +
                "unsupported-open ${cases.count { it.open == "Unimplemented" }})",
        )
        assertEquals(failedOpens, dashRows, "the \"-\" decode column must be exactly the failed opens")
        assertTrue(failures.isEmpty(), "${failures.size} corpus failures; first:\n${failures.take(20).joinToString("\n")}")
    }

    /** Parses `decode.tsv` (12 tab-separated columns; header line first). */
    private fun readCases(table: Path): List<Case> {
        val lines = Files.readAllLines(table)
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

    /**
     * One case through the wrapper: chunked pushes (512 bytes — every case), `eof`, `info`
     * (the open verdict, `mapOpen`'s output compared against the TSV cell), then — for a
     * `Success` open with [compareOutput] — `configure`, the pad-filled buffer and the
     * byte-for-byte golden comparison. A push answering anything but `NeedInput` is the
     * harness's "KDC_INVALID_ARGUMENT(push)" anomaly. Returns the pair (goldens compared,
     * Success decodes with `rows == height` asserted).
     */
    private fun replay(
        case: Case,
        dataDir: String,
        corpusDir: String,
        failures: MutableList<String>,
        compareOutput: Boolean,
    ): Pair<Int, Int> {
        val fail: (String) -> Unit = { detail -> failures.add("FAIL ${case.id}: $detail") }
        var goldens = 0
        var successes = 0
        val bytes = try {
            Files.readAllBytes(Path.of(dataDir, case.file))
        } catch (error: java.io.IOException) {
            fail("unreadable image: ${case.file} (${error.message})")
            return Pair(goldens, successes)
        }
        try {
            KodecSession.open().use { session ->
                var offset = 0
                while (offset < bytes.size) {
                    val chunk = minOf(512, bytes.size - offset)
                    if (session.push(bytes, offset, chunk) != Status.NeedInput) {
                        fail("push anomaly at offset $offset (the harness answers NEED_INPUT only)")
                        return Pair(goldens, successes)
                    }
                    offset += chunk
                }
                session.eof()
                val verdict = session.info()
                if (verdict.status.name != case.open) {
                    fail("open: expected ${case.open}, got ${verdict.status.name}")
                    return Pair(goldens, successes)
                }
                if (verdict.status != Status.Success || !compareOutput) return Pair(goldens, successes)
                val info = requireNotNull(verdict.value)
                if (info.width != case.width) fail("width: expected ${case.width}, got ${info.width}")
                if (info.height != case.height) fail("height: expected ${case.height}, got ${info.height}")

                session.configure(Output(premultiplied = case.premul))
                val size = case.height * case.rowBytes
                val buffer = ByteArray(size) { case.pad }
                val read = session.read(buffer, stride = case.rowBytes, maxRows = case.height)
                if (read.status.name != case.decode) {
                    fail("decode: expected ${case.decode}, got ${read.status.name}")
                    return Pair(goldens, successes)
                }
                // FRAME_DONE means the frame is complete and fully delivered: the row
                // count is pinned, never discarded (rider 4).
                if (read.status == Status.Success) {
                    successes++
                    assertEquals(case.height, read.value, "FRAME_DONE must deliver every row")
                }
                if (case.pixels == "-") return Pair(goldens, successes)
                val goldenPath = Path.of(case.pixels).let { path ->
                    if (path.isAbsolute) path else Path.of(corpusDir).resolve(path)
                }
                val golden = try {
                    Files.readAllBytes(goldenPath)
                } catch (error: java.io.IOException) {
                    fail("unreadable golden: ${case.pixels} (${error.message})")
                    return Pair(goldens, successes)
                }
                if (golden.size != size) {
                    fail("pixels: golden of ${golden.size} bytes, buffer of $size")
                    return Pair(goldens, successes)
                }
                goldens++
                val mismatch = golden.indices.firstOrNull { golden[it] != buffer[it] }
                if (mismatch != null) fail("pixels: first differing offset $mismatch (of $size)")
            }
        } catch (error: IllegalStateException) {
            // Session-lifecycle guards must never fire mid-replay; surface as a failure, not a crash.
            fail("unexpected session failure: ${error.message}")
        }
        return Pair(goldens, successes)
    }
}
