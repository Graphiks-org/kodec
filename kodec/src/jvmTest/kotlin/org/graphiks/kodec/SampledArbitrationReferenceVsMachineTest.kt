package org.graphiks.kodec

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.io.Buffer
import org.graphiks.kodec.internal.engines.BmpEngine
import org.graphiks.kodec.internal.engines.EngineOpen
import org.graphiks.kodec.internal.engines.EngineStatus
import org.graphiks.kodec.internal.engines.GifEngine
import org.graphiks.kodec.internal.engines.IcoEngine
import org.graphiks.kodec.internal.engines.ImageEngine
import org.graphiks.kodec.internal.jvm.NativeEmbeddedPngDecoder
import org.graphiks.kodec.internal.engines.Resampler
import org.graphiks.kodec.internal.engines.WbmpEngine
import org.graphiks.kodec.internal.engines.deliverableGatheredRows
import org.graphiks.kodec.internal.engines.gatherRgba
import org.graphiks.kodec.internal.engines.phaseCoord

/**
 * The double-implementation arbitration of the row-skip plan (design §5.4):
 * the machine — the sampled routes this plan built (the native `sample_size`
 * row-skip for PNG/APNG, the engines' own `sampleSize` for BMP/WBMP/ICO/GIF)
 * — against the EXECUTABLE REFERENCE, the v1 definition of the sampled
 * result (the inner decode driven to its terminal verdict, then the Kotlin
 * composition — [gatherRgba] at the phase grid / the nearest picks, the
 * prefix rule [deliverableGatheredRows]). Bit-pour-bit on the pixels, the
 * STATUS class identical, and the DECODED count identical, over:
 *
 *  - the sampled-decode corpus (the fixtures the plan touches — JPEG/WebP
 *    keep their routes and stay under the predecessor-states arbitration),
 *    complete files, every frame;
 *  - the TRUNCATIONS: every fixture cut at every kept-row boundary of a
 *    chosen divisor — before the first kept row, between kept rows, just
 *    after the last one — plus mid-row cuts, top-down AND bottom-up for BMP
 *    (the orientation split, design §4.3), the animated PNG (the fdAT
 *    frames), the multi-entry ICO (DIB + PNG), the animated GIF.
 *
 * The Adam7 truncation parity is pinned NATIVELY (the C suite's
 * `sampled_adam7_settle_matrix` — the Task 1-2 surface); this Kotlin sweep
 * covers the Kotlin machines and the non-interlaced PNG/APNG routes, whose
 * row truth is the raster-order top prefix the closed form answers.
 *
 * The decoded-count convention (design §4.3): a top-prefix source counts its
 * delivered OUTPUT rows (the closed form over the decoded source rows); a
 * bottom-up source (BMP bottom-up, the ICO DIB) keeps the T2 convention —
 * rows wherever they are — and its count is the kept rows of the decoded
 * suffix, exactly what the machine reports.
 */
class SampledArbitrationReferenceVsMachineTest {

    // ── the harness ─────────────────────────────────────────────────────────

    private val dataDir: Path =
        Path.of(requireNotNull(System.getProperty("kodec.test.data")) { "kodec.test.data is not set" })

    private fun fixtureBytes(relative: String): ByteArray =
        Files.readAllBytes(dataDir.resolve(relative))

    private fun bufferOf(bytes: ByteArray): Buffer = Buffer().apply { write(bytes, 0, bytes.size) }

    /** The corpus rows this arbitration sweeps (the formats the plan touches). */
    private val corpus = listOf(
        // BMP: 8/24/32 bpp, bottom-up and top-down.
        "capture-2026-11/inputs/randPixels.bmp",
        "capture-2026-11/inputs/bmp-size-32x32-8bpp.bmp",
        "capture-2026-11/inputs/rgb24prof.bmp",
        "capture-2026-11/inputs/32bpp-topdown-320x240.bmp",
        // WBMP.
        "sampled-decode/inputs/mandrill.wbmp",
        // ICO: the multi-entry container (DIB + PNG entries), and the DIB-only one.
        "images/ico.mixed.ico",
        "capture-2026-11/inputs/color_wheel.ico",
        // GIF: still, animated, transparency, the disposal modes.
        "capture-2026-11/inputs/color_wheel.gif",
        "capture-2026-11/inputs/gif-transparent-index.gif",
        "capture-2026-11/inputs/alphabetAnim.gif",
        "capture-2026-11/inputs/randPixelsAnim2.gif",
        "capture-2026-11/inputs/xOffsetTooBig.gif",
        // PNG: still (truecolor), Adam7 interlaced (the complete-file parity).
        "sampled-decode/inputs/mandrill_512.png",
        "sampled-decode/inputs/baby_tux.png",
        "sampled-decode/inputs/yellow_rose.png",
        "images/png.interlaced.png",
        // APNG: the still twins and the animated (fcTL-before-IDAT) layouts.
        "images/png.anim.stillonly.png",
        "images/png.anim.statictwin.png",
        "images/png.anim.two.png",
        "images/png.anim.three.png",
        "images/png.anim.palette.png",
    )

    /** The truncation-sweep fixtures (small enough for dense cut sweeps). */
    private val truncationCorpus = listOf(
        "sampled-decode/inputs/baby_tux.png",
        // The OPAQUE PNG (colortype 2): the machine's truncated tail rows are
        // the native's opaque prefill (§5.3) — the corner the alpha fixtures
        // cannot expose (their prefill is transparent zeros either way).
        "sampled-decode/inputs/mandrill_512.png",
        "images/png.anim.two.png",
        "images/png.anim.statictwin.png",
        "images/ico.mixed.ico",
        "capture-2026-11/inputs/gif-transparent-index.gif",
        "capture-2026-11/inputs/alphabetAnim.gif",
    )

    /**
     * A synthesized multi-entry ICO whose DIB entry carries a REAL AND mask
     * (8 bpp, so the mask decides per pixel — the 32-bpp entries ignore their
     * masks): the sampled mask application (kept rows/columns only) needs
     * bit-pour-bit coverage the corpus's 32-bpp DIBs cannot give.
     */
    private val maskedIcoTarget = ImageSize(24, 24)

    @Test
    fun theMaskedDibEntryArbitratesBitPourBit() {
        val bytes = icoMaskedDib()
        val info = ImageDecoder.probe(bufferOf(bytes))
        assertEquals(3, info.frameCount, "the fixture: one masked DIB + two PNG entries")
        for (frame in 0 until info.frameCount) {
            val inner = requireNotNull(innerTruth(bytes, "maskedICO#$frame", frame)) {
                "maskedICO#$frame: the reference inner decode must open"
            }
            val reference = referenceOf(inner, maskedIcoTarget, info.format)
            val session = ImageDecoder.open(bufferOf(bytes), DecodeOptions(targetSize = maskedIcoTarget))
            try {
                assertEquals(ImageSize(reference.outWidth, reference.outHeight), session.outputSize(frame), "maskedICO#$frame: the decoded size")
                val buffer = ImageBuffer(ImageSize(reference.outWidth, reference.outHeight))
                try {
                    while (true) {
                        when (session.read(buffer, frame)) {
                            is ReadResult.Rows -> continue
                            is ReadResult.Complete -> break
                            is ReadResult.Incomplete -> fail("maskedICO#$frame: the complete file must decode whole")
                        }
                    }
                    assertContentEquals(reference.pixels, buffer.pixels, "maskedICO#$frame: the machine vs the reference")
                } finally {
                    buffer.close()
                }
            } finally {
                session.close()
            }
        }
        println("ARBITRATION MASKED ICO: 3 frames — 0 differing bytes (the AND mask on the sampled grid)")
    }

    /**
     * The ICO bytes: a 48×48 8-bpp masked DIB entry (every 7th mask bit set →
     * fully transparent), a 32×32 PNG entry, a 16×16 masked DIB entry — the
     * frame order is the largest area first (the served policy).
     */
    private fun icoMaskedDib(): ByteArray {
        fun dibEntry(size: Int, mask: Boolean): ByteArray {
            val xorStride = size // 8 bpp
            val maskStride = ((size + 31) / 32) * 4
            val dib = ByteArray(40 + 256 * 4 + xorStride * size + (if (mask) maskStride * size else 0))
            putLe32(dib, 0, 40)
            putLe32(dib, 4, size)
            putLe32(dib, 8, if (mask) size * 2 else size) // the AND rows double the height
            putLe16(dib, 12, 1)
            putLe16(dib, 14, 8)
            putLe32(dib, 16, 0)
            putLe32(dib, 20, xorStride * size)
            for (i in 0 until 256) {
                dib[40 + i * 4] = i.toByte(); dib[41 + i * 4] = i.toByte(); dib[42 + i * 4] = i.toByte(); dib[43 + i * 4] = 0xFF.toByte()
            }
            val xor = 40 + 256 * 4
            for (row in 0 until size) {
                for (x in 0 until size) dib[xor + row * xorStride + x] = ((row * 3 + x * 7) and 0xFF).toByte()
            }
            if (mask) {
                val maskAt = xor + xorStride * size
                for (row in 0 until size) {
                    for (x in 0 until size) {
                        // Every 7th pixel (a pattern the grid's kept columns hit).
                        if ((row * size + x) % 7 == 3) {
                            val at = maskAt + row * maskStride + (x shr 3)
                            dib[at] = (dib[at].toInt() or (1 shl (7 - (x and 7)))).toByte()
                        }
                    }
                }
            }
            return dib
        }
        fun pngEntry(size: Int): ByteArray {
            val buffer = ImageBuffer(ImageSize(size, size))
            for (row in 0 until size) {
                for (x in 0 until size) {
                    val o = row * buffer.rowStride + x * 4
                    buffer.pixels[o] = (x and 0xFF).toByte()
                    buffer.pixels[o + 1] = (row and 0xFF).toByte()
                    buffer.pixels[o + 2] = ((x + row) and 0xFF).toByte()
                    buffer.pixels[o + 3] = 0xFF.toByte()
                }
            }
            return ImageEncoder.encode(buffer.toImage(), ImageFormat.PNG)
        }
        val dib48 = dibEntry(48, mask = true)
        val png32 = pngEntry(32)
        val dib16 = dibEntry(16, mask = true)
        val out = ArrayList<Byte>()
        fun add(vararg v: Int) = v.forEach { out.add(it.toByte()) }
        fun add16(v: Int) { add(v and 0xFF, (v shr 8) and 0xFF) }
        fun add32(v: Int) = add(v and 0xFF, (v shr 8) and 0xFF, (v shr 16) and 0xFF, (v shr 24) and 0xFF)
        add16(0); add16(1); add16(3)
        val entries = listOf(
            Triple(48, dib48, 0), Triple(32, png32, 0), Triple(16, dib16, 0),
        )
        // The offsets: the directory (6 + 16·3), then the payloads in file order.
        var offset = 6 + 16 * 3
        val offsets = mutableListOf<Int>()
        for ((_, payload, _) in entries) {
            offsets.add(offset)
            offset += payload.size
        }
        for ((index, entry) in entries.withIndex()) {
            val (size, payload, _) = entry
            add((size and 0xFF), ((size shr 8) and 0xFF), 0, 0, 1, 0, 8, 0)
            add32(payload.size); add32(offsets[index])
        }
        for ((_, payload, _) in entries) payload.forEach { out.add(it) }
        return out.toByteArray()
    }

    // ── the reference (the v1 executable definition, the in-test port) ──────

    /**
     * The reference's inner truth on [bytes]: the UNSAMPLED decode driven to
     * its terminal verdict — the decoded source pixels, the settled status
     * and the orientation truth (the top-prefix count vs the bottom suffix).
     * The engine formats drive their bare engines with the SPI protocol
     * (exactly [org.graphiks.kodec.internal.engines.SampledEngine]'s stage);
     * PNG/APNG drive the public full decode (the same native session the v1
     * gather drove), a top-prefix source by contract.
     */
    private class InnerTruth(
        val complete: Boolean,
        val truncated: Boolean, // false on a complete decode or a refusal
        val width: Int,
        val height: Int,
        val decodedRows: Int,
        val topRows: Int,
        val pixels: ByteArray,
    )

    private fun innerTruth(bytes: ByteArray, label: String, frame: Int): InnerTruth? {
        val format = try {
            ImageDecoder.probe(bufferOf(bytes)).format
        } catch (error: ImageDecodingException) {
            return null // the headers never opened at this cut
        }
        return when (format) {
            ImageFormat.PNG -> {
                // The public full decode (the native session, no intent) —
                // the driver's decoded count is the source truth (a
                // top-prefix source: the rows deliver in raster order). An
                // open that refuses (a cut animated container whose frame
                // table never completes) leaves the inner unknown: both
                // sides refuse the same bytes, nothing to arbitrate.
                val session = try {
                    ImageDecoder.open(bufferOf(bytes), DecodeOptions(incomplete = IncompletePolicy.ACCEPT_PARTIAL))
                } catch (error: ImageDecodingException) {
                    return null
                }
                session.use {
                    val size = it.outputSize(frame)
                    val buffer = ImageBuffer(size)
                    try {
                        var decoded = 0
                        var complete = false
                        var truncated = false
                        loop@ while (true) {
                            when (val read = it.read(buffer, frame)) {
                                is ReadResult.Rows -> continue@loop
                                is ReadResult.Complete -> {
                                    complete = true
                                    decoded = size.height
                                    break@loop
                                }
                                is ReadResult.Incomplete -> {
                                    truncated = true
                                    decoded = read.decodedRows
                                    break@loop
                                }
                            }
                        }
                        InnerTruth(complete, truncated, size.width, size.height, decoded, decoded, buffer.pixels.copyOf())
                    } finally {
                        buffer.close()
                    }
                }
            }
            else -> {
                // The bare engine, driven per the SPI protocol (B1: ask until
                // a TERMINAL verdict; the engines answer a non-terminal Rows
                // on truncation and settle only on the next call; Done
                // carries the final delivery and the driver credits it).
                val engine = openBareEngine(format, bytes, label) ?: return null
                try {
                    val geometry = engine.frameSize(frame)
                    val buffer = ByteArray(geometry.width * 4 * geometry.height)
                    var delivered = 0
                    var status: EngineStatus
                    var decodedRows: Int
                    var topRows: Int
                    while (true) {
                        val read = engine.read(
                            frame, buffer, delivered * geometry.width * 4, geometry.width * 4,
                            (geometry.height - delivered).coerceAtLeast(1),
                        )
                        val written = read.rows ?: 0
                        when (read.status) {
                            EngineStatus.Rows -> {
                                if (written <= 0) {
                                    // A protocol stall (never produced): the decoded prefix.
                                    status = EngineStatus.IncompleteInput
                                    decodedRows = delivered
                                    topRows = delivered
                                    break
                                }
                                delivered += written
                            }
                            EngineStatus.Done -> {
                                delivered += written
                                status = EngineStatus.Done
                                decodedRows = delivered
                                topRows = delivered
                                break
                            }
                            else -> {
                                status = read.status
                                decodedRows = read.rows ?: delivered
                                topRows = read.topRows ?: decodedRows
                                break
                            }
                        }
                    }
                    InnerTruth(
                        status == EngineStatus.Done,
                        status == EngineStatus.IncompleteInput,
                        geometry.width, geometry.height, decodedRows, topRows, buffer,
                    )
                } finally {
                    engine.close()
                }
            }
        }
    }

    /** The bare engine of [format] over [bytes] (`null` = the open refused). */
    private fun openBareEngine(format: ImageFormat, bytes: ByteArray, label: String): ImageEngine? {
        val opened = when (format) {
            ImageFormat.BMP -> BmpEngine.open(bufferOf(bytes), Buffer())
            ImageFormat.WBMP -> WbmpEngine.open(bufferOf(bytes), Buffer())
            ImageFormat.GIF -> GifEngine.open(bufferOf(bytes), Buffer())
            ImageFormat.ICO -> IcoEngine.open(bufferOf(bytes), Buffer(), NativeEmbeddedPngDecoder)
            else -> fail("$label: the sweep met an unexpected format $format")
        }
        return when (opened) {
            is EngineOpen.Ready -> opened.engine
            is EngineOpen.Refused -> null
        }
    }

    /**
     * The reference's OUTPUT: the v1 composition of the inner truth — the
     * phase/nearest gather, cut per the prefix rule (design §4.3):
     *
     *  - a top prefix of source rows → the output rows FULLY derived from it
     *    ([deliverableGatheredRows]), the prefix bytes of the whole gather;
     *  - a bottom suffix (topRows = 0) → the FULL gather of the lifted image
     *    (the never-decoded rows gather their zero state), the settled count
     *    = the kept rows of the decoded suffix (the T2 convention, rows
     *    wherever they are).
     */
    private class ReferenceOutcome(
        val complete: Boolean,
        val truncated: Boolean,
        val outWidth: Int,
        val outHeight: Int,
        val decodedRows: Int,
        val pixels: ByteArray,
    )

    private fun referenceOf(inner: InnerTruth, target: ImageSize, format: ImageFormat): ReferenceOutcome {
        val nearest = format == ImageFormat.GIF
        val n = Resampler.computeSampleSize(inner.width, inner.height, target.width, target.height)
        val (outW, outH) = Resampler.sampledSize(inner.width, inner.height, n)
        // The §5.3 settle matrix is the specification, and the MACHINE pins its
        // truth: a settled decode lifts the WHOLE produced canvas (the decoded
        // rows at their positions, the never-decoded ones in the engine's own
        // tail fill — transparent zeros, or the native's opaque prefill for an
        // opaque PNG). The reference composes the whole canvas from the inner's
        // lifted buffer — never an empty tail — so the bytes compare over the
        // full frame, exactly what the machine delivers.
        val pixels = ByteArray(outW * outH * 4)
        gatherRgba(inner.pixels, inner.width, inner.height, n, outW, outH, outH, nearest, pixels)
        // The decoded COUNT (design §4.3): a top prefix counts the output rows
        // FULLY derived from the decoded source rows (the closed form — a
        // 0-row prefix counts 0); a bottom suffix keeps the T2 convention —
        // rows wherever they are — counting the kept rows of the decoded
        // suffix through the CLAMPED phase member (the tail row the rounded
        // size indexes past the source resolves at the edge — the machine's
        // own mapping; the unclamped form counted a tail row the machine
        // correctly never decodes).
        val decoded = when {
            inner.complete -> outH
            inner.topRows > 0 -> deliverableGatheredRows(inner.topRows, inner.height, n, outH, nearest)
            else -> {
                // The T2 convention in the sampled space: the kept rows of the
                // decoded suffix (the design §4.3 — the sampled rows actually
                // decoded). The suffix holds the source rows [height − decoded,
                // height); its kept rows are the phase grid members inside.
                val suffixStart = inner.height - inner.decodedRows
                (0 until outH).count { phaseCoord(it, n, inner.height) >= suffixStart }
            }
        }
        return ReferenceOutcome(inner.complete, inner.truncated, outW, outH, decoded, pixels)
    }

    // ── the machine vs the reference ────────────────────────────────────────

    /** The machine's settled outcome on [bytes]: the status class, the count, the pixels. */
    private data class MachineOutcome(
        val complete: Boolean,
        val truncated: Boolean,
        val decodedRows: Int,
        val pixels: ByteArray,
    )

    private fun machineOf(bytes: ByteArray, target: ImageSize, label: String): MachineOutcome? {
        val session = try {
            ImageDecoder.open(bufferOf(bytes), DecodeOptions(targetSize = target, incomplete = IncompletePolicy.ACCEPT_PARTIAL))
        } catch (error: ImageDecodingException) {
            return null // the headers never opened at this cut
        }
        session.use {
            val size = it.outputSize(0)
            val buffer = ImageBuffer(size)
            try {
                fun drive(): MachineOutcome {
                    while (true) {
                        when (val read = it.read(buffer, 0)) {
                            is ReadResult.Rows -> continue
                            is ReadResult.Complete -> return MachineOutcome(true, false, size.height, buffer.pixels.copyOf())
                            is ReadResult.Incomplete ->
                                return MachineOutcome(false, read.reason == DecodeError.TRUNCATED, read.decodedRows, buffer.pixels.copyOf())
                        }
                    }
                }
                // The first pass drives the frame to its verdict; the second
                // pass re-arms the same session and must land on the SAME
                // verdict, the same decoded count and the same bytes (the
                // engines re-settle truthfully after a restart, T4-B5 — a
                // flip is a false verdict, the row-skip fix round 2's rule).
                val first = drive()
                val firstCopy = buffer.pixels.copyOf()
                buffer.pixels.fill(0)
                val second = drive()
                if (first.truncated != second.truncated || first.complete != second.complete ||
                    first.decodedRows != second.decodedRows || !first.pixels.contentEquals(second.pixels)
                ) {
                    var diff = -1
                    for (i in firstCopy.indices) {
                        if (firstCopy[i] != second.pixels[i]) { diff = i; break }
                    }
                    fail(
                        "$label: the re-read flipped the verdict: truncated " +
                            "${first.truncated}->${second.truncated}, complete " +
                            "${first.complete}->${second.complete}, decodedRows " +
                            "${first.decodedRows}->${second.decodedRows}" +
                            (if (diff >= 0) ", the first differing byte at $diff " +
                                "(row ${diff / size.width}: ${firstCopy[diff]} -> ${second.pixels[diff]})" else ""),
                    )
                }
                return first
            } finally {
                buffer.close()
            }
        }
    }

    /** One arbitration: the machine must reproduce the reference exactly. Returns 1 when a state was arbitrated. */
    private fun arbitrate(bytes: ByteArray, target: ImageSize, label: String): Int {
        val format = try {
            ImageDecoder.probe(bufferOf(bytes)).format
        } catch (error: ImageDecodingException) {
            return 0 // the headers never opened: nothing to arbitrate
        }
        val inner = innerTruth(bytes, label, 0) ?: return 0
        val reference = referenceOf(inner, target, format)
        val where = "$label [${bytes.size}B]"
        val machine = machineOf(bytes, target, where) ?: return 0
        assertEquals(
            reference.complete, machine.complete,
            "$where: the completion verdicts must agree (reference complete=${reference.complete}, machine=${machine.complete})",
        )
        if (reference.truncated || machine.truncated) {
            assertEquals(
                reference.truncated, machine.truncated,
                "$where: the failure class must agree (truncated vs corrupt)",
            )
        }
        assertEquals(
            reference.decodedRows, machine.decodedRows,
            "$where: the decoded count (the sampled space, design §4.3)",
        )
        assertEquals(reference.outWidth * reference.outHeight * 4, machine.pixels.size, "$where: the buffer size")
        assertContentEquals(reference.pixels, machine.pixels, "$where: the machine's bytes vs the reference")
        return 1
    }

    // ── the sweeps ──────────────────────────────────────────────────────────

    /**
     * The complete-file arbitration over the corpus, every frame: the frames
     * ascend on BOTH sides (the animated compose chains advance), the ICO's
     * per-entry frames decode independently, the reference drives the bare
     * engine (or the public full decode, for the native PNG route) at the
     * SAME frame the machine reads.
     */
    @Test
    fun theMachinesReproduceTheReferenceOverTheCorpus() {
        var states = 0
        for (file in corpus) {
            val bytes = fixtureBytes(file)
            val info = ImageDecoder.probe(bufferOf(bytes))
            val target = ImageSize(maxOf(1, info.size.width / 3), maxOf(1, info.size.height / 3))
            val session = ImageDecoder.open(bufferOf(bytes), DecodeOptions(targetSize = target))
            try {
                for (frame in 0 until info.frameCount) {
                    val inner = requireNotNull(innerTruth(bytes, "$file#$frame", frame)) {
                        "$file#$frame: the reference inner decode must open"
                    }
                    val reference = referenceOf(inner, target, info.format)
                    assertEquals(
                        ImageSize(reference.outWidth, reference.outHeight), session.outputSize(frame),
                        "$file#$frame: the decoded size",
                    )
                    val buffer = ImageBuffer(ImageSize(reference.outWidth, reference.outHeight))
                    try {
                        while (true) {
                            when (session.read(buffer, frame)) {
                                is ReadResult.Rows -> continue
                                is ReadResult.Complete -> break
                                is ReadResult.Incomplete -> fail("$file#$frame: the complete file must decode whole")
                            }
                        }
                        assertContentEquals(reference.pixels, buffer.pixels, "$file#$frame: the machine vs the reference")
                        states++
                    } finally {
                        buffer.close()
                    }
                }
            } finally {
                session.close()
            }
        }
        assertTrue(states >= 24, "the corpus sweep must stay whole, got $states")
        println("ARBITRATION CORPUS: $states states — 0 differing bytes")
    }

    /**
     * The truncation sweep at the REAL divisors (2/3/4 — the targets are the
     * exact `(W/n, H/n)` cuts, so the walk lands on the divisor and the row
     * skip actually engages; a `W/n + 1` target walks to the identity and the
     * sweep degenerates to the full decode): every fixture cut at every
     * kept-row boundary of THAT divisor (plus mid-row cuts) must arbitrate
     * identically on both sides.
     */
    @Test
    fun theTruncationsSettleIdenticallyOnBothSides() {
        var states = 0
        val coverage = LinkedHashMap<String, StringBuilder>()

        fun record(format: String, divisor: Int, count: Int) {
            coverage.getOrPut(format) { StringBuilder() }
                .append("n=$divisor:$count  ")
        }

        // BMP bottom-up (the orientation split): the cuts walk the FILE rows.
        states += sweepBmpBoundaries("capture-2026-11/inputs/rgb24prof.bmp", bottomUp = true, ::record)
        // BMP top-down.
        states += sweepBmpBoundaries("capture-2026-11/inputs/32bpp-topdown-320x240.bmp", bottomUp = false, ::record)
        // BMP bottom-up ODD height (33×21): the phase grid's tail member is
        // CLAMPED (10·2+1 = 21 indexes one past the 21-row source) — the
        // corner the even-height fixtures cannot expose.
        states += sweepBmpBoundariesSynthetic(bottomUp = true, ::record)
        // BMP RLE8 (bottom-up, the data-dependent stream: the machine walks
        // every op; the reference resolves the rows the same walk resolved).
        states += sweepRleBoundaries(::record)
        // WBMP (a synthesized 9×7 — exact row cuts: the header is 4 bytes,
        // every row `ceil(9/8)` = 2 bytes).
        states += sweepWbmpBoundaries(::record)
        // The compressed streams (PNG/APNG/ICO/GIF): the cut walks the file
        // in steps — the settle matrix holds at EVERY prefix, subsuming the
        // row boundaries.
        for (file in truncationCorpus) {
            states += sweepStreamCuts(file, ::record)
        }

        assertTrue(states >= 900, "the truncation sweep must stay whole, got $states")
        println("ARBITRATION TRUNCATIONS: $states states — 0 differing bytes, statuses and decoded counts identical")
        for ((format, cells) in coverage) {
            println("  $format: $cells")
        }
    }

    /** The kept-row boundaries of [height] at [divisor]: the phase grid members. */
    private fun keptRows(height: Int, divisor: Int): List<Int> =
        (0 until Resampler.roundedDimension(height, divisor))
            .map { (it * divisor + divisor / 2).coerceAtMost(height - 1) }
            .distinct()

    /** The sampled intent target that walks exactly to divisor [n] over [w]×[h]. */
    private fun targetFor(w: Int, h: Int, n: Int): ImageSize = ImageSize(maxOf(1, w / n), maxOf(1, h / n))

    /**
     * The BMP boundary sweep: for every kept image row of EACH real divisor
     * (2/3/4), cut the file exactly at that row's pixel-data end (plus a
     * mid-row cut) and arbitrate.
     */
    private fun sweepBmpBoundaries(file: String, bottomUp: Boolean, record: (String, Int, Int) -> Unit): Int {
        val bytes = fixtureBytes(file)
        val info = ImageDecoder.probe(bufferOf(bytes))
        val width = info.size.width
        val height = info.size.height
        // The file header: "BM" + size + 2 reserved + dataOffset (LE u32 at 10).
        val dataOffset = (bytes[10].toInt() and 0xFF) or
            ((bytes[11].toInt() and 0xFF) shl 8) or
            ((bytes[12].toInt() and 0xFF) shl 16) or
            ((bytes[13].toInt() and 0xFF) shl 24)
        val stride = ((width * 24 + 31) / 32) * 4 // the sweep's fixtures are 24-bpp
        var states = 0
        for (n in listOf(2, 3, 4)) {
            val before = states
            val target = targetFor(width, height, n)
            for (keptImageRow in keptRows(height, n)) {
                // The FILE row the cut lands on: top-down, imageRow == fileRow;
                // bottom-up, file row f holds imageRow height−1−f, so the cut
                // keeps file rows 0..f (the bottom suffix, design §4.3).
                val fileRow = if (bottomUp) height - 1 - keptImageRow else keptImageRow
                states += arbitrate(
                    bytes.copyOfRange(0, minOf(dataOffset + (fileRow + 1) * stride, bytes.size)),
                    target, "$file n$n row$keptImageRow",
                )
                states += arbitrate(
                    bytes.copyOfRange(0, minOf(dataOffset + fileRow * stride + stride / 2, bytes.size)),
                    target, "$file n$n midrow$keptImageRow",
                )
            }
            record("BMP ${if (bottomUp) "bottom-up" else "top-down"}", n, states - before)
        }
        return states
    }

    /** A 24-bpp bottom-up BMP, [w]×[h], gradient rows (the sweep's synthetic fixture). */
    private fun bmp24(w: Int, h: Int): ByteArray {
        val stride = ((w * 24 + 31) / 32) * 4
        val dataOffset = 54
        val out = ByteArray(dataOffset + stride * h)
        out[0] = 'B'.code.toByte(); out[1] = 'M'.code.toByte()
        putLe32(out, 2, out.size)
        putLe32(out, 10, dataOffset)
        putLe32(out, 14, 40)
        putLe32(out, 18, w)
        putLe32(out, 22, h) // positive: bottom-up
        putLe16(out, 26, 1)
        putLe16(out, 28, 24)
        putLe32(out, 30, 0) // BI_RGB
        for (row in 0 until h) {
            val at = dataOffset + row * stride
            for (x in 0 until w) {
                val o = at + x * 3
                out[o] = (x * 5).toByte(); out[o + 1] = (row * 7).toByte(); out[o + 2] = ((x + row) and 0xFF).toByte()
            }
        }
        return out
    }

    /** The synthetic-BMP boundary sweep (the odd-height clamped-member corner). */
    private fun sweepBmpBoundariesSynthetic(bottomUp: Boolean, record: (String, Int, Int) -> Unit): Int {
        val width = 33
        val height = 21
        val bytes = bmp24(width, height)
        val dataOffset = 54
        val stride = ((width * 24 + 31) / 32) * 4
        var states = 0
        for (n in listOf(2, 3, 4)) {
            val before = states
            val target = targetFor(width, height, n)
            for (keptImageRow in keptRows(height, n)) {
                val fileRow = if (bottomUp) height - 1 - keptImageRow else keptImageRow
                states += arbitrate(
                    bytes.copyOfRange(0, minOf(dataOffset + (fileRow + 1) * stride, bytes.size)),
                    target, "bmp33x21 n$n row$keptImageRow",
                )
                states += arbitrate(
                    bytes.copyOfRange(0, minOf(dataOffset + fileRow * stride + stride / 2, bytes.size)),
                    target, "bmp33x21 n$n midrow$keptImageRow",
                )
            }
            record("BMP bottom-up odd 33×21", n, states - before)
        }
        return states
    }

    /**
     * The RLE8 boundary sweep (bottom-up, the data-dependent stream): the
     * fixture paints 3 runs of 8 per row with an explicit EOL (8 bytes per
     * row) and a final EOB; the cuts walk the RLE ops — the complete file and
     * every cut arbitrate (the machine walks every op; the tail ops behind
     * the last kept row must resolve, §5.3).
     */
    private fun sweepRleBoundaries(record: (String, Int, Int) -> Unit): Int {
        val width = 24
        val height = 20
        val bytes = rle8Bmp(width, height)
        val rowBytes = (width / 8) * 2 + 2 // the runs + the EOL
        val dataOffset = 14 + 40 + 256 * 4
        var states = 0
        for (n in listOf(2, 3, 4)) {
            val before = states
            val target = targetFor(width, height, n)
            // The complete file first (the whole-frame parity on the RLE path).
            states += arbitrate(bytes, target, "rle8 n$n complete")
            // The cuts: after each row's ops, and mid-row (inside the second
            // run). The bottom-up mapping: file rows 0..k are the image's
            // bottom rows.
            for (k in 0 until height) {
                states += arbitrate(
                    bytes.copyOfRange(0, minOf(dataOffset + (k + 1) * rowBytes, bytes.size)),
                    target, "rle8 n$n row$k",
                )
                states += arbitrate(
                    bytes.copyOfRange(0, minOf(dataOffset + k * rowBytes + 3, bytes.size)),
                    target, "rle8 n$n midrow$k",
                )
            }
            // The EOB margin: the whole plane minus half the EOB — the machine
            // resolves every row at its EOL and concludes Done without the EOB
            // (the v1 shape); the reference must agree.
            states += arbitrate(bytes.copyOfRange(0, bytes.size - 1), target, "rle8 n$n eob-margin")
            record("BMP RLE8 bottom-up", n, states - before)
        }
        return states
    }

    /** The WBMP boundary sweep (exact row cuts over the flat row layout, each real divisor). */
    private fun sweepWbmpBoundaries(record: (String, Int, Int) -> Unit): Int {
        val width = 9
        val height = 7
        val data = ByteArray(((width + 7) / 8) * height) { (it * 37 + 11).toByte() }
        val bytes = wbmpBytes(width, height, data)
        val rowBytes = (width + 7) / 8
        val header = 2 + multibyte(width).size + multibyte(height).size
        var states = 0
        for (n in listOf(2, 3, 4)) {
            val before = states
            val target = targetFor(width, height, n)
            for (keptRow in keptRows(height, n)) {
                states += arbitrate(bytes.copyOfRange(0, header + (keptRow + 1) * rowBytes), target, "wbmp n$n row$keptRow")
                states += arbitrate(bytes.copyOfRange(0, header + keptRow * rowBytes + 1), target, "wbmp n$n midrow$keptRow")
            }
            record("WBMP", n, states - before)
        }
        return states
    }

    /**
     * The compressed-stream sweep (PNG/APNG/ICO/GIF): the row boundaries are
     * not byte-addressable, so the cut walks the file in steps and every cut
     * must arbitrate identically (the settle matrix holds at EVERY prefix).
     */
    private fun sweepStreamCuts(file: String, record: (String, Int, Int) -> Unit): Int {
        val bytes = fixtureBytes(file)
        val info = ImageDecoder.probe(bufferOf(bytes))
        var states = 0
        val step = maxOf(1, bytes.size / 24)
        for (n in listOf(2, 3, 4)) {
            val before = states
            val target = targetFor(info.size.width, info.size.height, n)
            var cut = 8
            while (cut < bytes.size) {
                states += arbitrate(bytes.copyOfRange(0, cut), target, "$file n$n cut$cut")
                cut += step
            }
            record(info.format.name, n, states - before)
        }
        return states
    }

    // ── the §5.3 tail truth: the JVM pins (the mutation anchors) ────────────

    /**
     * The tail verification's truth, pinned per engine (the settle matrix
     * §5.3): a file cut in its TAIL margin — after the last kept row, before
     * the plane's end — settles TRUNCATED with the truthful kept count and
     * delivers the kept rows it decoded (never zeroed, never a false Done);
     * the RE-READ of the same session re-verifies and settles truncated
     * again. Deleting either engine's tail verification turns these pins red
     * (the mutation evidence lives in the task-3 report, fix round 1).
     */
    @Test
    fun theTailTruthPinsHold() {
        // ── the WBMP pins (a synthesized 9×7 at n = 3 → 3×2; the kept source
        // rows are {1, 4}): the settled truth on EVERY read (1, 2, 3 — the
        // reviewer's round-0 rows reproduce exactly when the source cursor
        // advances past a failing skip: a later re-verification then passes
        // and a read concludes a false Done).
        val wbmp = wbmpBytes(9, 7, ByteArray(((9 + 7) / 8) * 7) { (it * 37 + 11).toByte() })
        val wbmpFull = ImageDecoder.decode(bufferOf(wbmp), DecodeOptions(targetSize = ImageSize(3, 2)))
        val rowBytes3 = 3 * 4

        // (a) The TAIL MARGIN cut (14 bytes: the kept rows decoded, the margin
        // rows gone) — truncated with the truthful kept count, the FULL grid
        // delivered, on every read.
        run {
            val session = ImageDecoder.open(
                bufferOf(wbmp.copyOf(14)),
                DecodeOptions(targetSize = ImageSize(3, 2), incomplete = IncompletePolicy.ACCEPT_PARTIAL),
            )
            session.use {
                assertEquals(ImageSize(3, 2), it.outputSize(0), "the sampled size")
                val buffer = ImageBuffer(ImageSize(3, 2))
                try {
                    for (read in 1..3) {
                        val incomplete = settleOf(it, buffer, 0, "wbmp margin read$read")
                        assertEquals(2, incomplete.decodedRows, "wbmp margin read$read: the kept rows decoded")
                        assertEquals(DecodeError.TRUNCATED, incomplete.reason, "wbmp margin read$read: the stream truth")
                        assertContentEquals(wbmpFull.pixels, buffer.pixels, "wbmp margin read$read: the kept rows delivered, never zeroed")
                    }
                } finally {
                    buffer.close()
                }
            }
        }

        // (b) The cut INSIDE THE LAST KEPT ROW (13 bytes: row 4's bytes cut
        // mid-row) — the last kept row never decodes: truncated with the
        // earlier kept row's count, the decoded row delivered, the rest of
        // the lift zero, on every read.
        run {
            val session = ImageDecoder.open(
                bufferOf(wbmp.copyOf(13)),
                DecodeOptions(targetSize = ImageSize(3, 2), incomplete = IncompletePolicy.ACCEPT_PARTIAL),
            )
            session.use {
                val buffer = ImageBuffer(ImageSize(3, 2))
                try {
                    for (read in 1..3) {
                        val incomplete = settleOf(it, buffer, 0, "wbmp lastkept read$read")
                        assertEquals(1, incomplete.decodedRows, "wbmp lastkept read$read: the truthful kept count")
                        assertEquals(DecodeError.TRUNCATED, incomplete.reason, "wbmp lastkept read$read: the stream truth")
                        assertContentEquals(
                            wbmpFull.pixels.copyOfRange(0, rowBytes3),
                            buffer.pixels.copyOfRange(0, rowBytes3),
                            "wbmp lastkept read$read: the decoded row delivered",
                        )
                        for (i in rowBytes3 until buffer.pixels.size) {
                            assertEquals(0, buffer.pixels[i].toInt(), "wbmp lastkept read$read: the lift stays zero")
                        }
                    }
                } finally {
                    buffer.close()
                }
            }
        }

        // ── the BMP pin (rgb24prof, 127×64 bottom-up at n = 3 → 42×21): the
        // tail margin cut after the last kept FILE row — exactly one kept row
        // decodes (dy = 20), the settled lift delivers it at its position
        // with the zero fill beyond, truncated on every read.
        run {
            val bmp = fixtureBytes("capture-2026-11/inputs/rgb24prof.bmp")
            val dataOffset = (bmp[10].toInt() and 0xFF) or ((bmp[11].toInt() and 0xFF) shl 8) or
                ((bmp[12].toInt() and 0xFF) shl 16) or ((bmp[13].toInt() and 0xFF) shl 24)
            val stride = ((127 * 24 + 31) / 32) * 4
            val lastKeptImageRow = 20 * 3 + 1 // 61 — the sampled bottom row
            val lastKeptFileRow = 64 - 1 - lastKeptImageRow // 2 (the bottom-up mapping)
            val full = ImageDecoder.decode(bufferOf(bmp), DecodeOptions(targetSize = ImageSize(42, 21)))
            val rowBytes = 42 * 4
            val session = ImageDecoder.open(
                bufferOf(bmp.copyOfRange(0, dataOffset + (lastKeptFileRow + 1) * stride + 2)),
                DecodeOptions(targetSize = ImageSize(42, 21), incomplete = IncompletePolicy.ACCEPT_PARTIAL),
            )
            session.use {
                assertEquals(ImageSize(42, 21), it.outputSize(0), "the sampled size (the walk's rounded 42×21)")
                val buffer = ImageBuffer(ImageSize(42, 21))
                try {
                    for (read in 1..3) {
                        val incomplete = settleOf(it, buffer, 0, "bmp bottom-up read$read")
                        assertEquals(DecodeError.TRUNCATED, incomplete.reason, "bmp bottom-up read$read: the stream truth")
                        assertEquals(1, incomplete.decodedRows, "bmp bottom-up read$read: the truthful kept count")
                        assertContentEquals(
                            full.pixels.copyOfRange(20 * rowBytes, 21 * rowBytes),
                            buffer.pixels.copyOfRange(20 * rowBytes, 21 * rowBytes),
                            "bmp bottom-up read$read: the decoded kept row at its position",
                        )
                        for (r in 0 until 20) {
                            for (i in 0 until rowBytes) {
                                assertEquals(0, buffer.pixels[r * rowBytes + i].toInt(), "bmp bottom-up read$read: row $r stays zero")
                            }
                        }
                    }
                } finally {
                    buffer.close()
                }
            }
        }

        // ── the corrupt RLE tail (a synthesized BI_RLE8 whose last row holds a
        // delta running past the width): the corruption lands STRICTLY in the
        // tail walk — TAIL-CONFINED: the file is TOP-DOWN 24×20 and the cut is
        // n = 4 (the kept rows [2, 6, 10, 14, 18] — the last kept row 18, its
        // EOL completes the decode), so the corrupt delta in row 19 is walked
        // ONLY by the end-of-data verification, never by the decode. The
        // corrupt tail settles CORRUPT on every read; a mutant that swallows
        // corruption in the tail walk concludes a false Done on read 1 (the
        // mutation evidence in the fix round 3 below).
        run {
            val bytes = rle8Bmp(width = 24, height = 20, corruptTail = true)
            val target = ImageSize(6, 5)
            val full = ImageDecoder.decode(bufferOf(bytes), DecodeOptions(targetSize = target, incomplete = IncompletePolicy.ACCEPT_PARTIAL))
            assertTrue(!full.isComplete, "the fixture's own corruption surfaces as an incomplete decode")
            val session = ImageDecoder.open(
                bufferOf(bytes),
                DecodeOptions(targetSize = target, incomplete = IncompletePolicy.ACCEPT_PARTIAL),
            )
            session.use {
                val buffer = ImageBuffer(target)
                try {
                    for (read in 1..3) {
                        val incomplete = settleOf(it, buffer, 0, "rle corrupt read$read")
                        assertEquals(DecodeError.CORRUPT, incomplete.reason, "rle corrupt read$read: the corruption persists through restart")
                        assertEquals(target.height, incomplete.decodedRows, "rle corrupt read$read: the staged rows lift (the RLE convention)")
                        assertContentEquals(full.pixels, buffer.pixels, "rle corrupt read$read: the re-read replays byte-identically")
                    }
                } finally {
                    buffer.close()
                }
            }
        }
    }

    /** Drives one settled read of [frame] into [buffer] (through [Incomplete]). */
    private fun settleOf(session: ImageDecodeSession, buffer: ImageBuffer, frame: Int, label: String): ReadResult.Incomplete {
        while (true) {
            when (val read = session.read(buffer, frame)) {
                is ReadResult.Rows -> continue
                is ReadResult.Complete -> fail("$label: must not conclude Done")
                is ReadResult.Incomplete -> return read
            }
        }
    }

    /**
     * The G2 header-block parse pins the trap palette — PALETTE-ESSENTIAL:
     * an 8-bpp DIB entry with a full 256-entry palette (the header block =
     * 40 + 1024, well past the plan-time minimum of 124) whose biClrUsed
     * (the payload offset 32) is 0 (the full table), with a TRAP planted
     * after the palette fill at the standalone-BMP FILE offset (46) — the
     * trap lives in the palette bytes 6..9, so it CHANGES the decoded colors
     * (the fixture is palette-essential: bpp ≤ 8, the entries define the
     * colors). The file-offset read saw a SHORT count, bounded the plan-time
     * cache at it, and the parse over-pulled the 256-entry palette past that
     * bound: refused, and the frame size fell back to the directory
     * declaration (256×256). The DIB-offset read bounds the cache through the
     * whole header block and parses the truth (8×8), the pixels from the
     * fixture's own (trap-overlapped) palette.
     */
    @Test
    fun theTrapPaletteEntryParsesTheHeaderBlock() {
        val size = 8
        val xorStride = size // 8 bpp
        val maskStride = ((size + 31) / 32) * 4
        val paletteEntries = 256
        val dibSize = 40 + paletteEntries * 4 + xorStride * size + maskStride * size
        val dataOffset = 6 + 16
        val out = ByteArray(dataOffset + dibSize)
        putLe16(out, 0, 0); putLe16(out, 2, 1); putLe16(out, 4, 1)
        out[6] = 0; out[7] = 0; out[8] = 0; out[9] = 0 // the declared 0 → 256: a lie the truth overrides
        putLe16(out, 10, 1); putLe16(out, 12, 8) // 8 bpp
        putLe32(out, 14, dibSize); putLe32(out, 18, dataOffset)
        val dib = dataOffset
        putLe32(out, dib, 40)
        putLe32(out, dib + 4, size)
        putLe32(out, dib + 8, size * 2) // the XOR rows + the AND rows
        putLe16(out, dib + 12, 1)
        putLe16(out, dib + 14, 8) // 8 bpp
        putLe32(out, dib + 16, 0) // BI_RGB (the payload offset 16)
        putLe32(out, dib + 32, 0) // biClrUsed (the payload offset 32): the FULL 256-entry table
        for (i in 0 until paletteEntries) {
            val o = dib + 40 + i * 4
            out[o] = (i * 7).toByte(); out[o + 1] = (i * 13).toByte(); out[o + 2] = (i * 29).toByte(); out[o + 3] = 0xFF.toByte()
        }
        // The TRAP, planted AFTER the palette fill (it lives in the palette
        // bytes 6..9 — the file-offset read's biClrUsed position): a SHORT
        // count — the plan-time cache bounds at the trap, the parse pulls the
        // real 256-entry palette past it and refuses: the declared fallback.
        putLe32(out, dib + 46, 1)
        val xor = dib + 40 + paletteEntries * 4
        for (row in 0 until size) {
            for (x in 0 until size) out[xor + row * xorStride + x] = ((row + x) and 0xFF).toByte()
        }
        when (val opened = IcoEngine.open(bufferOf(out), Buffer(), null, null)) {
            is EngineOpen.Ready -> (opened.engine as IcoEngine).use { engine ->
                assertEquals(
                    ImageSize(size, size), engine.frameSize(0),
                    "the DIB truth (the palette parsed through its own offsets — the file-offset read bounded " +
                        "the plan-time cache at the trap and fell back to the declared 256×256)",
                )
                // PALETTE-ESSENTIAL: the decoded pixels come from the fixture's
                // own (trap-overlapped) palette — the bottom-up delivery row 7
                // reads file row 0, whose byte at column 1 is the XOR index 1:
                // palette entry 1's red byte IS the trap (payload 46 = 1, the
                // fill would have written 29) — the colors change with the
                // trap, so the pin bites on the colors, not just the geometry.
                val produced = engine.producedSize(0)
                val plane = ByteArray(produced.width * 4 * produced.height)
                assertEquals(EngineStatus.Done, engine.read(0, plane, 0, produced.width * 4, produced.height).status, "the entry decodes")
                val at = 7 * produced.width * 4 + 1 * 4 // delivery row 7, column 1 → the XOR index 1
                assertEquals(1, plane[at].toInt() and 0xFF, "the R channel — the TRAP byte itself (payload 46; the fill would write 29)")
                assertEquals(13, plane[at + 1].toInt() and 0xFF, "the G channel from the fixture's palette entry 1")
                assertEquals(7, plane[at + 2].toInt() and 0xFF, "the B channel from the fixture's palette entry 1")
                assertEquals(255, plane[at + 3].toInt() and 0xFF, "the palette alpha")
            }
            is EngineOpen.Refused -> fail("the trap fixture must open: ${opened.detail}")
        }
    }

    // ── the fixture builders ────────────────────────────────────────────────

    private fun putLe32(out: ByteArray, at: Int, v: Int) {
        out[at] = v.toByte(); out[at + 1] = (v shr 8).toByte(); out[at + 2] = (v shr 16).toByte(); out[at + 3] = (v shr 24).toByte()
    }

    private fun putLe16(out: ByteArray, at: Int, v: Int) {
        out[at] = v.toByte(); out[at + 1] = (v shr 8).toByte()
    }

    /**
     * An 8-bpp BI_RLE8 BMP: [width]/8 encoded runs per row (distinct indices
     * per row/column), an explicit EOL after each row, a final EOB — the RLE
     * machine's row resolutions are byte-addressable for the sweep. With
     * [corruptTail] the file is TOP-DOWN and the LAST row's ops hold a delta
     * running past the width: the decode stops at the last KEPT row (n's
     * grid), so the corruption lands in the tail ONLY the verification walks
     * (the bottom-up order would walk it during the decode — dy 0 needs the
     * file's last row — and the persistence would be the decode's own
     * rleCorrupt check, not the tail state the fix pins).
     */
    private fun rle8Bmp(width: Int, height: Int, corruptTail: Boolean = false): ByteArray {
        val dataOffset = 14 + 40 + 256 * 4
        val runsPerRow = width / 8
        val rowBytes = runsPerRow * 2 + 2 // the runs + the EOL
        val rleSize = if (corruptTail) rowBytes * (height - 1) + runsPerRow * 2 + 4 else rowBytes * height + 2
        val out = ByteArray(dataOffset + rleSize)
        out[0] = 'B'.code.toByte(); out[1] = 'M'.code.toByte()
        putLe32(out, 2, out.size)
        putLe32(out, 10, dataOffset)
        putLe32(out, 14, 40)
        putLe32(out, 18, width)
        putLe32(out, 22, if (corruptTail) -height else height) // negative: TOP-DOWN for the corrupt tail
        putLe16(out, 26, 1)
        putLe16(out, 28, 8)
        putLe32(out, 30, 1) // BI_RLE8
        putLe32(out, 34, rleSize)
        for (i in 0 until 256) {
            val o = 54 + i * 4
            out[o] = i.toByte(); out[o + 1] = i.toByte(); out[o + 2] = i.toByte(); out[o + 3] = 0xFF.toByte()
        }
        var at = dataOffset
        for (row in 0 until height) {
            if (corruptTail && row == height - 1) {
                // The corrupt tail: one run, then a delta (00 02 dx dy) whose
                // dx runs the cursor past the width — the machine corruption.
                out[at++] = 8
                out[at++] = ((row * 11) and 0xFF).toByte()
                out[at++] = 0; out[at++] = 2
                out[at++] = 0x64; out[at++] = 0
                break
            }
            for (r in 0 until runsPerRow) {
                out[at++] = 8
                out[at++] = ((row * 11 + r * 8) and 0xFF).toByte()
            }
            out[at++] = 0; out[at++] = 0 // the EOL
        }
        if (!corruptTail) {
            out[at++] = 0; out[at++] = 1 // the EOB
        }
        return out
    }

    // ── the WBMP byte builder (the spec layout, SkWbmpCodec) ────────────────

    private fun multibyte(v: Int): ByteArray {
        val groups = mutableListOf<Int>()
        var value = v
        do {
            groups.add(value and 0x7F)
            value = value ushr 7
        } while (value > 0)
        val out = mutableListOf<Byte>()
        for (i in groups.indices.reversed()) {
            var group = groups[i]
            if (i > 0) group = group or 0x80
            out.add(group.toByte())
        }
        return out.toByteArray()
    }

    private fun wbmpBytes(width: Int, height: Int, data: ByteArray): ByteArray =
        byteArrayOf(0x00, 0x00) + multibyte(width) + multibyte(height) + data
}
