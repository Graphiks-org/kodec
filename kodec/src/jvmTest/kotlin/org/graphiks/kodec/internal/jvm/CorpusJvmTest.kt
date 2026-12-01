package org.graphiks.kodec.internal.jvm

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume

/**
 * Replays the frozen decode corpus (4168 cases, `decode.tsv` extracted by
 * `kodec-native/tools/extract_corpus.py`) through [KodecSession] — the same cases, call
 * order and comparisons as the C harness `corpus_decode_test.cpp`, plus its exact
 * accounting gate: 4168 cases, 0 failures, 347 skipped (342 BGRA Kotlin-layer outputs +
 * 5 spec-§2 non-goals), every skip labelled.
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
 * `toPixelFormat` layer's, out of the C contract's scope); the five capability ids are
 * not executed at all, exactly like the harness's closed skip list.
 */
class CorpusJvmTest {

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

    @Test
    fun replayWholeCorpus() {
        // Explicit, visible skip when the library cannot be resolved — never a silent green.
        Assume.assumeTrue(KodecLibrary.isAvailable())
        val corpusDir = System.getProperty("kodec.corpus.dir")
            ?: error("kodec.corpus.dir is not set (wired by the Gradle jvmTest task)")
        val dataDir = requireNotNull(System.getProperty("kodec.test.data")) {
            "kodec.test.data is not set (wired by the Gradle jvmTest task)"
        }
        val cases = readCases(Path.of(corpusDir, "decode.tsv"))
        val failures = mutableListOf<String>()
        var bgraSkipped = 0
        var capabilitySkipped = 0
        val capabilitySeen = mutableMapOf<String, Int>()
        val startedAt = System.currentTimeMillis()

        for (case in cases) {
            when {
                case.color == "BGRA" -> {
                    replay(case, dataDir, corpusDir, failures, compareOutput = false)
                    bgraSkipped++
                }
                case.id in capabilitySkips -> {
                    capabilitySeen.merge(case.id, 1, Int::plus)
                    capabilitySkipped++
                }
                else -> replay(case, dataDir, corpusDir, failures, compareOutput = true)
            }
        }
        // The capability list must actually match the TSV: each id exactly once
        // (corpus_decode_test.cpp:813 — a list that no longer matches would mask failures).
        for (id in capabilitySkips) {
            assertEquals(1, capabilitySeen[id] ?: 0, "capability id $id must match one TSV row")
        }

        val elapsed = (System.currentTimeMillis() - startedAt) / 1000.0
        val skipped = bgraSkipped + capabilitySkipped
        println(
            "corpus: ${cases.size} cases, ${failures.size} failures, $skipped skipped " +
                "(BGRA skipped: $bgraSkipped, capability skipped: $capabilitySkipped) in ${elapsed}s",
        )
        // The corpus is a frozen capture: any drift is an unexamined change.
        assertEquals(4168, cases.size, "case count drifted")
        assertEquals(342, bgraSkipped, "BGRA skip count drifted")
        assertEquals(5, capabilitySkipped, "capability skip count drifted")
        assertEquals(347, bgraSkipped + capabilitySkipped, "total skip count drifted")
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
     * harness's "KDC_INVALID_ARGUMENT(push)" anomaly.
     */
    private fun replay(
        case: Case,
        dataDir: String,
        corpusDir: String,
        failures: MutableList<String>,
        compareOutput: Boolean,
    ) {
        val fail: (String) -> Unit = { detail -> failures.add("FAIL ${case.id}: $detail") }
        val bytes = try {
            Files.readAllBytes(Path.of(dataDir, case.file))
        } catch (error: java.io.IOException) {
            fail("unreadable image: ${case.file} (${error.message})")
            return
        }
        try {
            KodecSession.open().use { session ->
                var offset = 0
                while (offset < bytes.size) {
                    val chunk = minOf(512, bytes.size - offset)
                    if (session.push(bytes, offset, chunk) != Status.NeedInput) {
                        fail("push anomaly at offset $offset (the harness answers NEED_INPUT only)")
                        return
                    }
                    offset += chunk
                }
                session.eof()
                val verdict = session.info()
                if (verdict.status.name != case.open) {
                    fail("open: expected ${case.open}, got ${verdict.status.name}")
                    return
                }
                if (verdict.status != Status.Success || !compareOutput) return
                val info = requireNotNull(verdict.value)
                if (info.width != case.width) fail("width: expected ${case.width}, got ${info.width}")
                if (info.height != case.height) fail("height: expected ${case.height}, got ${info.height}")

                session.configure(Output(premultiplied = case.premul))
                val size = case.height * case.rowBytes
                val buffer = ByteArray(size) { case.pad }
                val read = session.read(buffer, stride = case.rowBytes, maxRows = case.height)
                if (read.status.name != case.decode) {
                    fail("decode: expected ${case.decode}, got ${read.status.name}")
                    return
                }
                if (case.pixels == "-") return
                val goldenPath = Path.of(case.pixels).let { path ->
                    if (path.isAbsolute) path else Path.of(corpusDir).resolve(path)
                }
                val golden = try {
                    Files.readAllBytes(goldenPath)
                } catch (error: java.io.IOException) {
                    fail("unreadable golden: ${case.pixels} (${error.message})")
                    return
                }
                if (golden.size != size) {
                    fail("pixels: golden of ${golden.size} bytes, buffer of $size")
                    return
                }
                val mismatch = golden.indices.firstOrNull { golden[it] != buffer[it] }
                if (mismatch != null) fail("pixels: first differing offset $mismatch (of $size)")
            }
        } catch (error: IllegalStateException) {
            // Session-lifecycle guards must never fire mid-replay; surface as a failure, not a crash.
            fail("unexpected session failure: ${error.message}")
        }
    }
}
