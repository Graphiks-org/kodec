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

    private fun putLe32(out: ByteArray, at: Int, v: Int) {
        out[at] = v.toByte(); out[at + 1] = (v shr 8).toByte(); out[at + 2] = (v shr 16).toByte(); out[at + 3] = (v shr 24).toByte()
    }

    private fun putLe16(out: ByteArray, at: Int, v: Int) {
        out[at] = v.toByte(); out[at + 1] = (v shr 8).toByte()
    }

    /** The divisor the truncation sweeps walk (dense boundaries, real skips). */
    private val divisor = 2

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
        val pixels = ByteArray(outW * outH * 4)
        // A complete decode delivers the WHOLE produced canvas (the tail row
        // clamps to the edge); a failed TOP PREFIX delivers the rows FULLY
        // derived from it (the closed form — no clamp enters mid-decode); a
        // bottom suffix lifts the whole canvas at its positions (the T2
        // convention).
        val rows = when {
            inner.complete -> outH
            inner.topRows > 0 -> deliverableGatheredRows(inner.topRows, inner.height, n, outH, nearest)
            else -> outH
        }
        gatherRgba(inner.pixels, inner.width, inner.height, n, outW, outH, rows, nearest, pixels)
        val decoded = when {
            inner.complete -> outH
            inner.topRows > 0 -> rows
            else -> {
            // The T2 convention in the sampled space: the kept rows of the
            // decoded suffix (the design §4.3 — the sampled rows actually
            // decoded). The suffix holds the source rows [height − decoded,
            // height); its kept rows are the phase grid members inside.
                val suffixStart = inner.height - inner.decodedRows
                (0 until outH).count { phaseCoordMember(it, n, inner.height) >= suffixStart }
            }
        }
        return ReferenceOutcome(inner.complete, inner.truncated, outW, outH, decoded, pixels)
    }

    /** The source row the output [index] gathers at (the phase grid, no clamp during a prefix decode). */
    private fun phaseCoordMember(index: Int, n: Int, sourceExtent: Int): Int = index * n + n / 2

    // ── the machine vs the reference ────────────────────────────────────────

    /** The machine's settled outcome on [bytes]: the status class, the count, the pixels. */
    private class MachineOutcome(
        val complete: Boolean,
        val truncated: Boolean,
        val decodedRows: Int,
        val pixels: ByteArray,
    )

    private fun machineOf(bytes: ByteArray, target: ImageSize): MachineOutcome? {
        val session = try {
            ImageDecoder.open(bufferOf(bytes), DecodeOptions(targetSize = target, incomplete = IncompletePolicy.ACCEPT_PARTIAL))
        } catch (error: ImageDecodingException) {
            return null // the headers never opened at this cut
        }
        session.use {
            val size = it.outputSize(0)
            val buffer = ImageBuffer(size)
            try {
                while (true) {
                    when (val read = it.read(buffer, 0)) {
                        is ReadResult.Rows -> continue
                        is ReadResult.Complete -> return MachineOutcome(true, false, size.height, buffer.pixels.copyOf())
                        is ReadResult.Incomplete ->
                            return MachineOutcome(false, read.reason == DecodeError.TRUNCATED, read.decodedRows, buffer.pixels.copyOf())
                    }
                }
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
        val machine = machineOf(bytes, target) ?: return 0
        val where = "$label [${bytes.size}B]"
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
     * The truncation sweep: every fixture cut at every kept-row boundary
     * (plus mid-row cuts) must arbitrate identically on both sides.
     */
    @Test
    fun theTruncationsSettleIdenticallyOnBothSides() {
        var states = 0

        // BMP bottom-up (the orientation split): the cuts walk the FILE rows.
        states += sweepBmpBoundaries("capture-2026-11/inputs/rgb24prof.bmp", bottomUp = true)
        // BMP top-down.
        states += sweepBmpBoundaries("capture-2026-11/inputs/32bpp-topdown-320x240.bmp", bottomUp = false)
        // WBMP (a synthesized 9×7 — exact row cuts: the header is 4 bytes,
        // every row `ceil(9/8)` = 2 bytes).
        states += sweepWbmpBoundaries()
        // The compressed streams (PNG/APNG/ICO/GIF): the cut walks the file
        // in steps — the settle matrix holds at EVERY prefix, subsuming the
        // row boundaries.
        for (file in truncationCorpus) {
            states += sweepStreamCuts(file)
        }

        assertTrue(states >= 200, "the truncation sweep must stay whole, got $states")
        println("ARBITRATION TRUNCATIONS: $states states — 0 differing bytes, statuses and decoded counts identical")
    }

    /** The kept-row boundaries of [height] at [divisor]: the phase grid members. */
    private fun keptRows(height: Int, divisor: Int): List<Int> =
        (0 until Resampler.roundedDimension(height, divisor))
            .map { (it * divisor + divisor / 2).coerceAtMost(height - 1) }
            .distinct()

    /**
     * The BMP boundary sweep: for every kept image row, cut the file exactly
     * at that row's pixel-data end (plus a mid-row cut) and arbitrate.
     */
    private fun sweepBmpBoundaries(file: String, bottomUp: Boolean): Int {
        val bytes = fixtureBytes(file)
        val info = ImageDecoder.probe(bufferOf(bytes))
        val width = info.size.width
        val height = info.size.height
        val target = ImageSize(maxOf(1, width / divisor + 1), maxOf(1, height / divisor + 1))
        // The file header: "BM" + size + 2 reserved + dataOffset (LE u32 at 10).
        val dataOffset = (bytes[10].toInt() and 0xFF) or
            ((bytes[11].toInt() and 0xFF) shl 8) or
            ((bytes[12].toInt() and 0xFF) shl 16) or
            ((bytes[13].toInt() and 0xFF) shl 24)
        val stride = ((width * 24 + 31) / 32) * 4 // the sweep's fixtures are 24-bpp
        var states = 0
        for (keptImageRow in keptRows(height, divisor)) {
            // The FILE row the cut lands on: top-down, imageRow == fileRow;
            // bottom-up, file row f holds imageRow height−1−f, so the cut
            // keeps file rows 0..f (the bottom suffix, design §4.3).
            val fileRow = if (bottomUp) height - 1 - keptImageRow else keptImageRow
            states += arbitrate(
                bytes.copyOfRange(0, minOf(dataOffset + (fileRow + 1) * stride, bytes.size)),
                target, "$file row$keptImageRow",
            )
            states += arbitrate(
                bytes.copyOfRange(0, minOf(dataOffset + fileRow * stride + stride / 2, bytes.size)),
                target, "$file midrow$keptImageRow",
            )
        }
        return states
    }

    /** The WBMP boundary sweep (exact row cuts over the flat row layout). */
    private fun sweepWbmpBoundaries(): Int {
        val width = 9
        val height = 7
        val data = ByteArray(((width + 7) / 8) * height) { (it * 37 + 11).toByte() }
        val bytes = wbmpBytes(width, height, data)
        val target = ImageSize(3, 3)
        val rowBytes = (width + 7) / 8
        val header = 2 + multibyte(width).size + multibyte(height).size
        var states = 0
        for (keptRow in keptRows(height, divisor)) {
            states += arbitrate(bytes.copyOfRange(0, header + (keptRow + 1) * rowBytes), target, "wbmp row$keptRow")
            states += arbitrate(bytes.copyOfRange(0, header + keptRow * rowBytes + 1), target, "wbmp midrow$keptRow")
        }
        return states
    }

    /**
     * The compressed-stream sweep (PNG/APNG/ICO/GIF): the row boundaries are
     * not byte-addressable, so the cut walks the file in steps and every cut
     * must arbitrate identically (the settle matrix holds at EVERY prefix).
     */
    private fun sweepStreamCuts(file: String): Int {
        val bytes = fixtureBytes(file)
        val info = ImageDecoder.probe(bufferOf(bytes))
        val target = ImageSize(maxOf(1, info.size.width / divisor + 1), maxOf(1, info.size.height / divisor + 1))
        var states = 0
        val step = maxOf(1, bytes.size / 48)
        var cut = 8
        while (cut < bytes.size) {
            arbitrate(bytes.copyOfRange(0, cut), target, "$file cut$cut")
            states++
            cut += step
        }
        return states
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
