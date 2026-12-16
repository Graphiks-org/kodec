package org.graphiks.kodec

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlinx.io.Buffer
import org.graphiks.kodec.internal.engines.BmpEngine
import org.graphiks.kodec.internal.engines.EngineOpen
import org.graphiks.kodec.internal.engines.EngineStatus
import org.graphiks.kodec.internal.engines.GifEngine
import org.graphiks.kodec.internal.engines.IcoEngine
import org.graphiks.kodec.internal.engines.ImageEngine
import org.graphiks.kodec.internal.engines.WbmpEngine

/**
 * The memory budget of the row-skip plan (design §5.4.3): the sampled decode
 * of a 4096×4096 synthetic image at n = 8 must materialize the PRODUCED
 * pixels — `O(outW·outH)` — never the encoded canvas `O(W·H)`. The harness
 * measures each engine's staged footprint ([ImageEngine] probes: the decoded
 * KEPT rows, the GIF canvas + its RESTORE_PREVIOUS snapshot, the ICO entries'
 * produced planes) against the encoded plane the full decode would hold, on
 * real public decodes.
 *
 * The PNG/APNG route's staging is pinned natively (the C suite constructs the
 * sampled staging at `outW·4·outH` + one scratch row — the Task 1-2 surface,
 * fault-matrix covered); its memory is native, not JVM-measurable here.
 */
class SampledMemoryBudgetTest {

    // ── the harness ─────────────────────────────────────────────────────────

    /** Drives [engine]'s frame 0 to its terminal verdict and returns it. */
    private fun drain(engine: ImageEngine): EngineStatus {
        val produced = engine.producedSize(0)
        val buffer = ByteArray(produced.width * 4 * produced.height)
        var delivered = 0
        while (true) {
            val read = engine.read(
                0, buffer, delivered * produced.width * 4, produced.width * 4,
                (produced.height - delivered).coerceAtLeast(1),
            )
            when (read.status) {
                EngineStatus.Rows -> delivered += read.rows ?: 0
                else -> return read.status
            }
        }
    }

    /** The sampled plane bytes of [W]×[H] at n = 8 (the budget's bound). */
    private fun planeAt8(w: Int, h: Int): Long = (w / 8).toLong() * 4 * (h / 8)

    /** The encoded plane the full decode would hold (`O(W·H)`). */
    private fun fullPlane(w: Int, h: Int): Long = w.toLong() * 4 * h

    // ── BMP: 4096×4096, 8 bpp, bottom-up ────────────────────────────────────

    @Test
    fun bmpSamplesAtTheProducedPlane() {
        val size = 4096
        val bytes = bmp8(size, size)
        assertEquals(fullPlane(size, size) / 4 + headerBytes(size), bytes.size.toLong(), "the fixture's own size")
        val target = ImageSize(size / 8, size / 8)

        when (val opened = BmpEngine.open(bufferOf(bytes), Buffer(), target)) {
            is EngineOpen.Ready -> (opened.engine as BmpEngine).use { engine ->
            assertEquals(ImageSize(size / 8, size / 8), engine.producedSize(0), "the walk's rounded size")
            assertEquals(EngineStatus.Done, drain(engine), "the sampled decode completes")
            assertEquals(
                planeAt8(size, size), engine.stagedBytes,
                "the staging holds exactly the produced plane — never ${fullPlane(size, size)} bytes",
            )
            }
            is EngineOpen.Refused -> fail("the fixture must open: ${opened.detail}")
        }
    }

    /** The identity sanity: the probe tracks the real staging (the full plane). */
    @Test
    fun theProbeTracksTheFullPlaneAtIdentity() {
        val size = 256
        val bytes = bmp8(size, size)
        when (val opened = BmpEngine.open(bufferOf(bytes), Buffer(), null)) {
            is EngineOpen.Ready -> (opened.engine as BmpEngine).use { bare ->
            assertEquals(ImageSize(size, size), bare.producedSize(0), "the identity produces the encoded size")
            assertEquals(EngineStatus.Done, drain(bare), "the full decode completes")
            assertEquals(
                fullPlane(size, size), bare.stagedBytes,
                "the identity's staging IS the encoded plane",
            )
            }
            is EngineOpen.Refused -> fail("the fixture must open: ${opened.detail}")
        }
    }

    // ── WBMP: 4096×4096 ─────────────────────────────────────────────────────

    @Test
    fun wbmpSamplesAtTheProducedPlane() {
        val size = 4096
        val bytes = wbmp(size, size)
        val target = ImageSize(size / 8, size / 8)
        when (val opened = WbmpEngine.open(bufferOf(bytes), Buffer(), target)) {
            is EngineOpen.Ready -> (opened.engine as WbmpEngine).use { engine ->
            assertEquals(ImageSize(size / 8, size / 8), engine.producedSize(0), "the walk's rounded size")
            assertEquals(EngineStatus.Done, drain(engine), "the sampled decode completes")
            assertEquals(
                planeAt8(size, size), engine.stagedBytes,
                "the staging holds exactly the produced plane",
            )
            }
            is EngineOpen.Refused -> fail("the fixture must open: ${opened.detail}")
        }
    }

    // ── GIF: the 4096×4096 canvas, sampled (+ the RESTORE_PREVIOUS snapshot) ─

    @Test
    fun gifComposesOnTheSampledCanvas() {
        val size = 4096
        val target = ImageSize(size / 8, size / 8)
        when (val opened = GifEngine.open(bufferOf(gif(size, restorePrevious = false)), Buffer(), target)) {
            is EngineOpen.Ready -> (opened.engine as GifEngine).use { engine ->
            assertEquals(ImageSize(size / 8, size / 8), engine.producedSize(0), "the walk's rounded size")
            assertEquals(EngineStatus.Done, drain(engine), "the sampled decode completes")
            assertEquals(
                planeAt8(size, size), engine.stagedBytes,
                "the sampled canvas only — never the ${fullPlane(size, size)}-byte canvas",
            )
            }
            is EngineOpen.Refused -> fail("the fixture must open: ${opened.detail}")
        }
        when (val opened = GifEngine.open(bufferOf(gif(size, restorePrevious = true)), Buffer(), target)) {
            is EngineOpen.Ready -> (opened.engine as GifEngine).use { engine ->
            assertEquals(EngineStatus.Done, drain(engine), "the sampled decode completes")
            assertEquals(
                planeAt8(size, size) * 2, engine.stagedBytes,
                "the RESTORE_PREVIOUS snapshot is sampled too (the n² reduction on both canvases)",
            )
            }
            is EngineOpen.Refused -> fail("the fixture must open: ${opened.detail}")
        }
    }

    // ── ICO: the DIB entry at 4096×4096 (8 bpp + the AND mask) ──────────────

    @Test
    fun icoSamplesTheEntryPlane() {
        val size = 4096
        val target = ImageSize(size / 8, size / 8)
        when (val opened = IcoEngine.open(bufferOf(icoDib(size)), Buffer(), null, target)) {
            is EngineOpen.Ready -> (opened.engine as IcoEngine).use { engine ->
            assertEquals(ImageSize(size / 8, size / 8), engine.producedSize(0), "the walk's rounded size")
            assertEquals(EngineStatus.Done, drain(engine), "the sampled decode completes")
            assertEquals(
                planeAt8(size, size), engine.stagedBytes,
                "the entry's produced plane only",
            )
            }
            is EngineOpen.Refused -> fail("the fixture must open: ${opened.detail}")
        }
    }

    // ── the public route: the budget rides the session ──────────────────────

    @Test
    fun thePublicRouteServesTheSampledBudget() {
        val size = 4096
        val bytes = bmp8(size, size)
        ImageDecoder.open(bufferOf(bytes), DecodeOptions(targetSize = ImageSize(size / 8, size / 8))).use { session ->
            assertEquals(ImageSize(size / 8, size / 8), session.outputSize(0), "the session reports the produced size")
            val image = session.readFrame(0)
            assertEquals(ImageSize(size / 8, size / 8), image.size, "the pixels are the produced grid")
        }
    }

    // ── the fixture builders ────────────────────────────────────────────────

    private fun bufferOf(bytes: ByteArray): Buffer = Buffer().apply { write(bytes, 0, bytes.size) }

    private fun headerBytes(size: Int): Int = 14 + 40 + (1 shl 8) * 4

    /** An 8-bpp bottom-up BMP, [w]×[h], a 256-entry palette, flat index rows. */
    private fun bmp8(w: Int, h: Int): ByteArray {
        val stride = (w + 3) / 4 * 4
        val dataOffset = 14 + 40 + 256 * 4
        val out = ByteArray(dataOffset + stride * h)
        // The file header.
        out[0] = 'B'.code.toByte(); out[1] = 'M'.code.toByte()
        putLe32(out, 2, out.size)
        putLe32(out, 10, dataOffset)
        // BITMAPINFOHEADER.
        putLe32(out, 14, 40)
        putLe32(out, 18, w)
        putLe32(out, 22, h) // positive: bottom-up
        putLe16(out, 26, 1)
        putLe16(out, 28, 8)
        putLe32(out, 30, 0) // BI_RGB
        putLe32(out, 34, stride * h)
        // The palette (opaque grays).
        for (i in 0 until 256) {
            val o = 54 + i * 4
            out[o] = i.toByte(); out[o + 1] = i.toByte(); out[o + 2] = i.toByte(); out[o + 3] = 0xFF.toByte()
        }
        // The pixel rows (bottom-up: the file's first row is the image's bottom).
        for (row in 0 until h) {
            val at = dataOffset + row * stride
            for (x in 0 until w) out[at + x] = ((row + x) and 0xFF).toByte()
        }
        return out
    }

    /** A WBMP type 0, [w]×[h], patterned packed rows. */
    private fun wbmp(w: Int, h: Int): ByteArray {
        val rowBytes = (w + 7) / 8
        val data = ByteArray(rowBytes * h) { (it * 37 + 11).toByte() }
        return byteArrayOf(0x00, 0x00) + multibyte(w) + multibyte(h) + data
    }

    /**
     * A GIF whose logical screen is [size]² with a 2×2 frame at (0, 0) — the
     * canvas materializes at the screen size (the memory point), the frame's
     * LZW stream is four literal pixels (minCodeSize 2). With
     * [restorePrevious] the GCE declares disposal 3: the render takes the
     * canvas snapshot.
     */
    private fun gif(size: Int, restorePrevious: Boolean): ByteArray {
        val bytes = ArrayList<Byte>()
        fun add(vararg v: Int) = v.forEach { bytes.add(it.toByte()) }
        fun add16(v: Int) { add(v and 0xFF, (v shr 8) and 0xFF) }
        // The header + the logical screen descriptor (a 2-entry global table).
        "GIF89a".forEach { bytes.add(it.code.toByte()) }
        add16(size); add16(size); add(0x80, 0, 0)
        add(0, 0, 0, 0xFF.toByte().toInt(), 0xFF.toByte().toInt(), 0xFF.toByte().toInt())
        if (restorePrevious) {
            // The GCE: disposal 3 (RESTORE_PREVIOUS), no transparency —
            // packed, the 2 delay bytes, the transparent index, terminator.
            add(0x21, 0xF9, 0x04, (3 shl 2), 0, 0, 0x00, 0x00)
        }
        // The image descriptor: a 2×2 rect at (0, 0).
        add(0x2C); add16(0); add16(0); add16(2); add16(2); add(0x00)
        // The LZW: minCodeSize 2, clear + four literal index-0 codes.
        add(2)
        add(2, 0x01, 0x00, 0x00) // the sub-block: 2 bytes — clear(100) + 0×4 in 3-bit codes
        add(0x00)                // the sub-block terminator
        add(0x3B)                // the trailer
        return bytes.toByteArray()
    }

    /** An ICO with one 8-bpp DIB entry whose canvas is [size]² (+ the AND mask rows). */
    private fun icoDib(size: Int): ByteArray {
        val xorStride = size // 8 bpp, 4-aligned
        val maskStride = ((size + 31) / 32) * 4
        val dibHeight = size * 2 // the XOR rows + the AND-mask rows
        val dataOffset = 6 + 16
        val dibSize = 40 + 256 * 4 + xorStride * size + maskStride * size
        val out = ByteArray(dataOffset + dibSize)
        // The ICONDIR.
        putLe16(out, 0, 0)
        putLe16(out, 2, 1) // icon
        putLe16(out, 4, 1)
        // The ICONDIRENTRY: the declared byte cannot hold 4096 (0 = 256, a
        // declaration the DIB truth overrides — the ICO engine's rule).
        out[6] = 0; out[7] = 0; out[8] = 0; out[9] = 0
        putLe16(out, 10, 1)
        putLe16(out, 12, 8) // 8 bpp
        putLe32(out, 14, dibSize)
        putLe32(out, 18, dataOffset)
        // The bare DIB.
        val dib = dataOffset
        putLe32(out, dib, 40)
        putLe32(out, dib + 4, size)
        putLe32(out, dib + 8, dibHeight)
        putLe16(out, dib + 12, 1)
        putLe16(out, dib + 14, 8)
        putLe32(out, dib + 16, 0) // BI_RGB
        putLe32(out, dib + 20, xorStride * size) // the XOR plane's size
        for (i in 0 until 256) {
            val o = dib + 40 + i * 4
            out[o] = i.toByte(); out[o + 1] = i.toByte(); out[o + 2] = i.toByte(); out[o + 3] = 0xFF.toByte()
        }
        val xor = dib + 40 + 256 * 4
        for (row in 0 until size) {
            val at = xor + row * xorStride
            for (x in 0 until size) out[at + x] = ((row + x) and 0xFF).toByte()
        }
        // The AND mask rows (all zero = opaque).
        return out
    }

    private fun putLe32(out: ByteArray, at: Int, v: Int) {
        out[at] = v.toByte(); out[at + 1] = (v shr 8).toByte(); out[at + 2] = (v shr 16).toByte(); out[at + 3] = (v shr 24).toByte()
    }

    private fun putLe16(out: ByteArray, at: Int, v: Int) {
        out[at] = v.toByte(); out[at + 1] = (v shr 8).toByte()
    }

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
}
