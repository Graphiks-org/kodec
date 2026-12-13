package org.graphiks.kodec

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.io.Buffer

/**
 * The sampled-decode arbitration: kodec's sampled decode against the frozen
 * captures of the predecessor harness's sampled decode surface (the
 * animation-compositor arbitration — the same states the binding verified
 * 0-byte before its switch). The state table is `sampled-decode/states.tsv`
 * (the composition documented in `sampled-decode/README.md`); the full-frame
 * references are the capture-2026-11 oracles where one exists (the published
 * RGBA bytes, else the row's SHA-256).
 *
 * The predecessor's measured recipe, per format, is implemented HERE (in the
 * test, floats allowed — the no-float discipline binds production, not the
 * reference):
 *
 * - **GIF** (`nearest`): the size walk (the float32 port of the predecessor's
 *   selection — kodec's integer walk is asserted equal to it on every state)
 *   and the nearest pick `ceil((d + 0.5f)·(1f/(dw/ow))) − 1` — the
 *   double-rounded float32 primitive the predecessor served.
 * - **The still formats** (`phase`): the truncated decode grid `dim/n` with
 *   the phase gather `index·n + n/2` (the predecessor's still rule). kodec
 *   serves the walk's ROUNDED size with the edge clamp — the documented
 *   convention split this arbitration measures: where the rounded and
 *   truncated extents coincide the comparison is byte-pour-bit; on the
 *   `rounded-tail` states the SHARED EXTENT must still be byte-identical to
 *   the truncated recipe (the divergence is exactly the tail row/column, never
 *   the content).
 * - **JPEG** (`native-scaled`): the predecessor's mechanism is libjpeg's DCT
 *   scaling (the N/8 fractions); kodec's native route IS that mechanism. The
 *   states pin the route byte-exact against kodec's own exact-target route
 *   (the same native scaled configure) — the binding measured its linear
 *   substitute diverging (mandrill 512→256: 108 202 B, max 32) and kodec
 *   follows the true mechanism instead. There are no frozen predecessor bytes
 *   for JPEG sampled states (the binding measured the class as its own
 *   divergence), so the pin is the mechanism identity.
 * - **WebP** (`identity`): the format never samples; the state asserts the
 *   sampled answer IS the full decode, whose bytes the capture pins — true
 *   predecessor byte parity.
 *
 * The nearest-pick convention split settles here by measurement: the
 * predecessor's float32 pick and kodec's exact rational
 * (`ceil((2·d+1)·src/(2·dst)) − 1`) agree on every `byte` state (asserted
 * byte-pour-bit); on the `integer-pick` states the picks differ at the
 * measured 1–4 texel indices (the TSV's `divergence` column pins the counts,
 * content-independent), always on an exact-integer quotient where the float32
 * lands a few ULPs above and the ceiling jumps one texel right/down. kodec
 * serves the exact rational: the predecessor's shift is a float artifact, the
 * production no-float discipline holds, and the divergence is documented and
 * pinned — never hidden (the README and PROVENANCE carry the class; the
 * `nearestPick` KDoc states the outcome).
 *
 * The golden flow follows IccProfileTest: the committed pixels file (outputs
 * at or under 64 KiB) or the SHA-256 column (larger outputs) must equal the
 * arbitration's bytes; a missing file or an unfilled SHA is produced by the
 * suite's first run, which FAILS so the product is inspected and committed
 * (any later drift fails the suite, not the consumer).
 */
class SampledDecodeArbitrationTest {

    // ── the harness ─────────────────────────────────────────────────────────

    private val dataDir: Path =
        Path.of(requireNotNull(System.getProperty("kodec.test.data")) { "kodec.test.data is not set" })

    private class Fixture(
        val file: String,
        val format: String,
        val width: Int,
        val height: Int,
        val captureId: String?,
        /** The capture row exists but kodec's full decode documents a named delta against it (the F1/m1 32-bpp BMP alpha+mask class). */
        val delta: Boolean = false,
    )

    private class State(
        val id: String,
        val file: String,
        val frame: Int,
        val targetW: Int,
        val targetH: Int,
        val outW: Int,
        val outH: Int,
        val delivery: String,
        val parity: String,
        val divergence: String,
        val golden: String?,
        val sha256: String?,
    )

    private fun readTable(name: String): List<Array<String>> =
        Files.readAllLines(dataDir.resolve("sampled-decode/$name"))
            .filter { it.isNotEmpty() }
            .map { it.split("\t").toTypedArray() }

    private fun loadFixtures(): Map<String, Fixture> = readTable("fixtures.tsv").drop(1).associate { cells ->
        val reference = cells[6]
        val captureId = if (reference == "capture-2026-11") captureIdOf(cells[1], cells[2]) else null
        cells[1] to Fixture(cells[1], cells[2], cells[3].toInt(), cells[4].toInt(), captureId, reference == "kodec-delta")
    }

    /** The capture's row id: `<format>-<name without extension>` (the capture README; the decoder format, not the extension). */
    private fun captureIdOf(file: String, format: String): String {
        val name = file.substringAfterLast('/').substringBeforeLast('.')
        return "${format.lowercase()}-$name"
    }

    private fun loadStates(): List<State> = readTable("states.tsv").drop(1).map { cells ->
        State(
            id = cells[0], file = cells[1],
            frame = cells[3].toInt(), targetW = cells[4].toInt(), targetH = cells[5].toInt(),
            outW = cells[6].toInt(), outH = cells[7].toInt(),
            delivery = cells[8], parity = cells[10], divergence = cells[11],
            golden = cells[12].takeIf { it != "-" },
            sha256 = cells[13].takeIf { it != "-" },
        )
    }

    /** The capture's frames.tsv row: `id frame … result sha256 pixels` (15 columns, no header). */
    private fun loadCaptureFrames(): Map<Pair<String, Int>, Pair<String, String?>> =
        Files.readAllLines(dataDir.resolve("capture-2026-11/frames.tsv"))
            .filter { it.isNotEmpty() }
            .associate { line ->
                val cells = line.split("\t")
                require(cells.size == 15) { "capture frames row has ${cells.size} columns: ${cells.first()}" }
                (cells[0] to cells[1].toInt()) to (cells[13] to cells[14].takeIf { it != "-" })
            }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun bufferOf(bytes: ByteArray): Buffer = Buffer().apply { write(bytes, 0, bytes.size) }

    private val fixtureCache = HashMap<String, ByteArray>()
    private fun fixtureBytes(file: String): ByteArray =
        fixtureCache.getOrPut(file) { Files.readAllBytes(dataDir.resolve(file)) }

    private val captureFrames by lazy { loadCaptureFrames() }

    /** The collected capture-oracle mismatches (one pass reports every affected fixture). */
    private val captureMismatches = LinkedHashMap<String, String>()

    /**
     * The full-frame reference: kodec's full decode (the default options — the
     * natural RGBA the capture froze), byte-pinned to the capture oracle where
     * one exists (the published RGBA bytes, else the row's SHA-256). The
     * sessions stay open per file and the states within a group visit frames
     * in ascending order, so the animated compose chains advance instead of
     * replaying (the GIF engine's canvas semantics).
     */
    private val fullFrameCache = HashMap<Pair<String, Int>, ByteArray>()
    private val fullFrameSessions = HashMap<String, ImageDecodeSession>()

    private fun fullFrame(file: String, frame: Int, fixture: Fixture): ByteArray {
        val key = file to frame
        fullFrameCache[key]?.let { return it }
        val session = fullFrameSessions.getOrPut(file) {
            ImageDecoder.open(bufferOf(fixtureBytes(file)))
        }
        val image = session.readFrame(frame)
        val pixels = image.pixels.copyOf()
        if (fixture.captureId != null || fixture.delta) {
            val captureId = fixture.captureId ?: captureIdOf(fixture.file, fixture.format)
            val (sha, stored) = requireNotNull(captureFrames[captureId to frame]) {
                "no capture row for $captureId frame $frame"
            }
            if (fixture.delta) {
                // The named kodec-delta bucket (the binding parity suite's
                // 32-bpp BMP/ICO alpha+mask class): kodec's full decode
                // deliberately differs from the capture's bytes — the capture
                // froze the predecessor codec/'s alpha+mask behavior; kodec's
                // is the corrected truth. The delta must exist and the recipe
                // applies to kodec's bytes.
                if (stored != null) {
                    val frozen = Files.readAllBytes(dataDir.resolve("capture-2026-11/$stored"))
                    assertTrue(
                        !frozen.contentEquals(pixels),
                        "full frame $captureId#$frame: the documented kodec-delta must exist",
                    )
                }
            } else {
                // The capture oracle: byte-exact where the bytes are published,
                // the row's SHA-256 beyond. A mismatch is collected (not
                // thrown) so one pass reports every affected fixture; the test
                // fails on the summary and the fixture moves to the named
                // kodec-delta bucket after investigation.
                var mismatch = false
                if (stored != null) {
                    val golden = Files.readAllBytes(dataDir.resolve("capture-2026-11/$stored"))
                    if (!golden.contentEquals(pixels)) mismatch = true
                }
                val digest = sha256(pixels)
                if (digest != sha) mismatch = true
                if (mismatch) captureMismatches["$captureId#$frame"] = "$sha -> $digest"
            }
        }
        fullFrameCache[key] = pixels
        return pixels
    }

    // ── the predecessor's measured recipe (the test-side reference) ─────────

    /**
     * The predecessor's size walk — the float32 port of the compositor's
     * sampled route. Returns (divisor, decodedW, decodedH); the divisor is 1
     * for the identity.
     */
    private fun referenceWalk(sw: Int, sh: Int, tw: Int, th: Int): Triple<Int, Int, Int> {
        fun sampled(k: Int): Pair<Int, Int> =
            Pair(maxOf(1, Math.round(sw.toFloat() / k)), maxOf(1, Math.round(sh.toFloat() / k)))
        if (tw >= sw && th >= sh) return Triple(1, sw, sh) // no engine upscales
        var k = maxOf(1, minOf(sw / maxOf(tw, 1), sh / maxOf(th, 1)))
        var computed = sampled(k)
        val desired = tw to th
        fun smallerThan(a: Pair<Int, Int>, b: Pair<Int, Int>) = a.first < b.first || a.second < b.second
        fun strictlyBigger(a: Pair<Int, Int>, b: Pair<Int, Int>) = a.first > b.first && a.second > b.second
        if (computed == desired) return Triple(k, computed.first, computed.second) // the exact fit
        if (computed == (sw to sh) || k == 1) return Triple(1, sw, sh) // the identity
        if (strictlyBigger(computed, desired)) {
            // Continue while the next size is NOT smaller than the request on
            // an axis (the one-equal tail does not stop the walk).
            while (true) {
                val smaller = sampled(k + 1)
                if (smaller == desired) return Triple(k + 1, smaller.first, smaller.second)
                if (smaller == computed || smallerThan(smaller, desired)) {
                    return Triple(k, computed.first, computed.second)
                }
                k += 1
                computed = smaller
            }
        }
        if (!smallerThan(computed, desired)) return Triple(k, computed.first, computed.second)
        while (k > 2) { // the descent
            val bigger = sampled(k - 1)
            if (bigger == desired || !smallerThan(bigger, desired)) {
                return Triple(k - 1, bigger.first, bigger.second)
            }
            k -= 1
        }
        return Triple(1, sw, sh)
    }

    /** The predecessor's nearest pick: ceil((d + 0.5f)·(1f/(dw/ow))) − 1 (float32, double-rounded). */
    private fun pickFloat32(index: Int, dst: Int, source: Int): Int =
        ceil((index + 0.5f) * (1f / (dst.toFloat() / source.toFloat()))).toInt() - 1

    /** kodec's exact rational: ceil((2·index+1)·source / (2·dst)) − 1 (the documented production pick). */
    private fun pickExact(index: Int, dst: Int, source: Int): Int =
        ((2 * index + 1) * source + 2 * dst - 1) / (2 * dst) - 1

    /** A gather by arbitrary coordinate maps (the reference's shared shape). */
    private fun gather(
        src: ByteArray, srcW: Int, outW: Int, outH: Int,
        pickX: (Int) -> Int, pickY: (Int) -> Int,
    ): ByteArray {
        val out = ByteArray(outW * outH * 4)
        for (y in 0 until outH) {
            val srcRow = pickY(y) * srcW * 4
            val dstRow = y * outW * 4
            for (x in 0 until outW) {
                val s = srcRow + pickX(x) * 4
                val d = dstRow + x * 4
                out[d] = src[s]
                out[d + 1] = src[s + 1]
                out[d + 2] = src[s + 2]
                out[d + 3] = src[s + 3]
            }
        }
        return out
    }

    // ── the arbitration ─────────────────────────────────────────────────────

    @Test
    fun theSampledDecodeArbitratesAgainstThePredecessorCaptures() {
        val fixtures = loadFixtures()
        val states = loadStates()
        assertTrue(states.isNotEmpty(), "the state table must not be empty")

        // The states group by (file, target): within a group the frames are
        // visited in ascending order so the animated compose chains advance
        // instead of replaying (the GIF engine's canvas semantics).
        val groups = states.groupBy { Triple(it.file, it.targetW, it.targetH) }
            .map { (_, group) -> group.sortedBy { it.frame } }

        var byteParity = 0
        var integerPick = 0
        var roundedTail = 0
        var nativeMechanism = 0
        var goldens = 0
        val produced = mutableListOf<String>()

        for (group in groups) {
            for (state in group) {
                val fixture = requireNotNull(fixtures[state.file]) { "no fixture for ${state.file}" }
                val message = "${state.id} (${state.parity})"

                // The decoded size: the TSV == the reference walk (the float32
                // port) for every sampling delivery — the walk arbitration.
                val (refN, refW, refH) = referenceWalk(fixture.width, fixture.height, state.targetW, state.targetH)
                if (state.delivery != "identity") {
                    assertEquals(
                        Pair(refW, refH), Pair(state.outW, state.outH),
                        "$message: the TSV's decoded size vs the reference walk",
                    )
                }
                val full = fullFrame(state.file, state.frame, fixture)

                // kodec's sampled decode through the public API.
                val session = ImageDecoder.open(
                    bufferOf(fixtureBytes(state.file)),
                    DecodeOptions(targetSize = ImageSize(state.targetW, state.targetH)),
                )
                val actual: ByteArray
                try {
                    assertEquals(
                        ImageSize(state.outW, state.outH), session.outputSize(state.frame),
                        "$message: kodec's decoded size",
                    )
                    val buffer = ImageBuffer(ImageSize(state.outW, state.outH))
                    try {
                        while (true) {
                            when (val read = session.read(buffer, state.frame)) {
                                is ReadResult.Rows -> continue
                                is ReadResult.Complete -> break
                                is ReadResult.Incomplete -> fail("$message: the state must decode completely, got $read")
                            }
                        }
                        actual = buffer.pixels.copyOf()
                    } finally {
                        buffer.close()
                    }
                } finally {
                    session.close()
                }

                // The reference expectation, per delivery.
                val expected: ByteArray = when (state.delivery) {
                    "nearest" -> {
                        val byFloat = gather(full, fixture.width, state.outW, state.outH,
                            { x -> pickFloat32(x, state.outW, fixture.width) },
                            { y -> pickFloat32(y, state.outH, fixture.height) })
                        val byExact = gather(full, fixture.width, state.outW, state.outH,
                            { x -> pickExact(x, state.outW, fixture.width) },
                            { y -> pickExact(y, state.outH, fixture.height) })
                        when (state.parity) {
                            "byte" -> {
                                assertContentEquals(byFloat, byExact, "$message: the picks must agree on a byte state")
                                byteParity++
                                byFloat
                            }
                            "integer-pick" -> {
                                // The measured divergence, pinned content-independent: the
                                // TSV's pick-index counts must be exactly the ones
                                // recomputed here, and kodec serves the exact rational.
                                val parts = state.divergence.split(" ")
                                    .filter { "=" in it }
                                    .associate { cell ->
                                        val (name, value) = cell.split("="); name to value.toInt()
                                    }
                                val dx = (0 until state.outW).count { x -> pickFloat32(x, state.outW, fixture.width) != pickExact(x, state.outW, fixture.width) }
                                val dy = (0 until state.outH).count { y -> pickFloat32(y, state.outH, fixture.height) != pickExact(y, state.outH, fixture.height) }
                                assertEquals(parts["dx"], dx, "$message: the measured float32-pick divergence (columns)")
                                assertEquals(parts["dy"], dy, "$message: the measured float32-pick divergence (rows)")
                                assertTrue(dx + dy > 0, "$message: an integer-pick state must diverge")
                                integerPick++
                                byExact
                            }
                            else -> fail("$message: unknown parity ${state.parity}")
                        }
                    }
                    "phase" -> {
                        val n = refN
                        val fw = fixture.width / n
                        val fh = fixture.height / n
                        val truncated = gather(full, fixture.width, fw, fh,
                            { x -> x * n + n / 2 }, { y -> y * n + n / 2 })
                        when (state.parity) {
                            "byte" -> {
                                assertEquals(Pair(fw, fh), Pair(state.outW, state.outH), "$message: a byte state must be extent-identical")
                                byteParity++
                                truncated
                            }
                            "rounded-tail" -> {
                                // kodec's rounded canvas: the shared extent is the
                                // predecessor's truncated gather; the tail is the clamp.
                                val tailW = state.outW - fw
                                val tailH = state.outH - fh
                                assertEquals(
                                    state.divergence,
                                    "rounded-tail " + (if (tailW == 1) "+1w" else "") + (if (tailH == 1) "+1h" else ""),
                                    "$message: the measured tail",
                                )
                                val rounded = gather(full, fixture.width, state.outW, state.outH,
                                    { x -> minOf(x * n + n / 2, fixture.width - 1) },
                                    { y -> minOf(y * n + n / 2, fixture.height - 1) })
                                // The shared extent equals the truncated recipe, byte for byte.
                                for (y in 0 until fh) {
                                    assertContentEquals(
                                        truncated.copyOfRange(y * fw * 4, (y + 1) * fw * 4),
                                        rounded.copyOfRange(y * state.outW * 4, y * state.outW * 4 + fw * 4),
                                        "$message: the shared extent row $y must be the predecessor's bytes",
                                    )
                                }
                                roundedTail++
                                rounded
                            }
                            else -> fail("$message: unknown parity ${state.parity}")
                        }
                    }
                    "native-scaled" -> {
                        // The predecessor's mechanism IS libjpeg's DCT scaling; kodec's
                        // native route is that mechanism. The pin: byte-exact against
                        // the exact-target route (the same native scaled configure).
                        val exact = ImageDecoder.decode(
                            bufferOf(fixtureBytes(state.file)),
                            DecodeOptions(outputSize = ImageSize(state.outW, state.outH)),
                        )
                        assertEquals(ImageSize(state.outW, state.outH), exact.size, "$message: the exact-target size")
                        assertContentEquals(exact.pixels, actual, "$message: the sampled route rides the native scaled decode")
                        nativeMechanism++
                        actual
                    }
                    "identity" -> {
                        // WebP never samples: the answer IS the full decode, whose
                        // bytes the capture pins — true predecessor byte parity.
                        assertContentEquals(full, actual, "$message: the identity is the full decode")
                        byteParity++
                        full
                    }
                    else -> fail("$message: unknown delivery ${state.delivery}")
                }

                assertContentEquals(expected, actual, "$message: kodec's sampled bytes vs the recipe")

                // The golden discipline (IccProfileTest's flow): the frozen file
                // or the frozen SHA must equal the arbitration's bytes; the
                // first run produces the missing ones and fails, for inspection
                // and commit.
                if (state.golden != null) {
                    val path = dataDir.resolve(state.golden)
                    if (!Files.exists(path)) {
                        Files.createDirectories(path.parent)
                        Files.write(path, actual)
                        produced.add("generated ${state.golden}")
                    } else {
                        goldens++
                        val frozen = Files.readAllBytes(path)
                        if (!frozen.contentEquals(actual)) {
                            Files.write(path, actual)
                            produced.add("regenerated (drift) ${state.golden}")
                        }
                    }
                } else if (state.sha256 == null) {
                    recordSha(state.id, sha256(actual))
                    produced.add("recorded the SHA-256 of ${state.id}")
                } else {
                    assertEquals(state.sha256, sha256(actual), "$message: the frozen SHA-256")
                }
            }
        }

        fullFrameSessions.values.forEach { it.close() }

        if (captureMismatches.isNotEmpty()) {
            fail(
                "kodec's full decodes differ from the capture for " + captureMismatches.size +
                    " referenced frames (each fixture moves to the named kodec-delta bucket after investigation):\n" +
                    captureMismatches.entries.joinToString("\n") { "  ${it.key}: ${it.value}" },
            )
        }
        if (produced.isNotEmpty()) {
            fail(
                "the first arbitration run produced ${produced.size} frozen products — inspect and commit them:\n" +
                    produced.take(20).joinToString("\n"),
            )
        }

        // The corpus gates — any drift is an unexamined change.
        assertEquals(2780, states.size, "the state count drifted")
        val byParity = states.groupingBy { it.parity }.eachCount()
        assertEquals(2341, byParity["byte"], "the byte-parity state count drifted")
        assertEquals(404, byParity["integer-pick"], "the integer-pick state count drifted")
        assertEquals(22, byParity["rounded-tail"], "the rounded-tail state count drifted")
        assertEquals(13, byParity["native-mechanism"], "the native-mechanism state count drifted")
        println(
            "SAMPLED ARBITRATION: ${states.size} states — byte-parity $byteParity, " +
                "integer-pick $integerPick (the measured float32 divergence, pinned per state), " +
                "rounded-tail $roundedTail, native-mechanism $nativeMechanism; frozen goldens verified: $goldens",
        )
    }

    /** Fills an unfilled SHA-256 cell of states.tsv (the first-run flow; the file is then inspected and committed). */
    private fun recordSha(stateId: String, sha: String) {
        val path = dataDir.resolve("sampled-decode/states.tsv")
        val lines = Files.readAllLines(path)
        val updated = lines.mapIndexed { index, line ->
            if (index == 0 || line.isEmpty()) line
            else {
                val cells = line.split("\t").toMutableList()
                if (cells[0] == stateId && cells[13] == "-") cells[13] = sha
                cells.joinToString("\t")
            }
        }
        Files.write(path, (updated.joinToString("\n") + "\n").toByteArray())
    }
}
