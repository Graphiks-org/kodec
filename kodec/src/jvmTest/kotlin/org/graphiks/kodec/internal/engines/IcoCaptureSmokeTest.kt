package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import org.graphiks.kodec.ImageFormat
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A SMOKE pass over the capture's real ICO files — deliberately NOT a golden replay:
 * the oracle flag O1 (task-3 review) found the capture's BMP-in-ICO goldens broken
 * (R = G = 0 on every pixel), so this suite asserts plausibility only — dimensions,
 * verdicts, alpha ranges, non-degenerate pixels — and documents the engine's
 * behavior on the four real files (including the PNG-typed scoping refusals).
 */
class IcoCaptureSmokeTest {

    private fun capture(name: String): ByteArray =
        Files.readAllBytes(Path.of(System.getProperty("kodec.test.data"), "capture-2026-11", "inputs", name))

    private fun ico(bytes: ByteArray): IcoEngine =
        when (val opened = IcoEngine.open(ChunkedSource(bytes), Buffer())) {
            is EngineOpen.Ready -> opened.engine as IcoEngine
            is EngineOpen.Refused -> throw IllegalStateException("unexpected refusal: ${opened.status} ${opened.detail}")
        }

    @Test
    fun colorWheelEntriesDecodePlausibly() {
        val engine = ico(capture("color_wheel.ico"))
        assertEquals(ImageFormat.ICO, engine.format)
        assertEquals(5, engine.frameCount)
        // The frame order = the largest area first (the SkCodec-compatible policy):
        // color_wheel.ico declares 16/32/48/64/128 — frame 0 = the 128×128 entry
        // (what codec/, SkCodec and Pillow serve as the icon's primary image).
        assertEquals(128, engine.width, "frame 0 = the LARGEST entry (128×128)")
        assertEquals(128, engine.height)
        val buffer = ByteArray(128 * 4 * 128) // big enough for any entry
        for (frame in 0 until 5) {
            val read = engine.read(frame, buffer, 0, 512, 128)
            assertEquals(EngineStatus.Done, read.status, "frame $frame")
        }
        // Plausibility: frame 0 (the 128×128 entry) is a 32-bpp anti-aliased entry —
        // a real alpha RANGE, non-degenerate pixels.
        val frame0 = ByteArray(128 * 4 * 128)
        engine.restart(0)
        assertEquals(EngineStatus.Done, engine.read(0, frame0, 0, 512, 128).status)
        val alphas = frame0.filterIndexed { i, _ -> i % 4 == 3 }.map { it.toInt() and 0xFF }
        assertTrue(alphas.max() == 255 && alphas.min() < 255, "a real (anti-aliased) alpha range: ${alphas.distinct()}")
        assertTrue(frame0.any { it != 0.toByte() }, "non-degenerate pixels")
        engine.close()
    }

    @Test
    fun nonSquareEntryMatchesItsDirectoryCanvas() {
        val engine = ico(capture("ico_nonsquare_64x48.ico"))
        assertEquals(1, engine.frameCount)
        assertEquals(64, engine.width)
        assertEquals(48, engine.height)
        val buffer = ByteArray(64 * 4 * 48)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 256, 48).status)
        val alphas = buffer.filterIndexed { i, _ -> i % 4 == 3 }.map { it.toInt() and 0xFF }
        assertTrue(alphas.all { it == 0 || it == 255 }, "mask transparency is binary")
        assertTrue(buffer.any { it != 0.toByte() }, "non-degenerate pixels")
        engine.close()
    }

    @Test
    fun chromePngFrameRefusesAndTheBmpFramesDecode() {
        val engine = ico(capture("google_chrome.ico"))
        assertEquals(9, engine.frameCount)
        assertEquals(256, engine.width, "frame 0's directory entry (the PNG-typed 256×256)")
        val refused = engine.read(0, ByteArray(256 * 4 * 256), 0, 1024, 256)
        assertEquals(EngineStatus.Unsupported, refused.status, "the PNG-typed frame refuses (the scoping decision)")
        assertEquals(0, refused.rows)
        // Frame 1: a 128×128 32-bpp BMP entry with real alpha.
        val buffer = ByteArray(128 * 4 * 128)
        assertEquals(EngineStatus.Done, engine.read(1, buffer, 0, 512, 128).status)
        val alphas = buffer.filterIndexed { i, _ -> i % 4 == 3 }.map { it.toInt() and 0xFF }
        assertTrue(alphas.max() > 0, "real alpha bytes present")
        assertTrue(buffer.any { it != 0.toByte() }, "non-degenerate pixels")
        engine.close()
    }

    @Test
    fun thePngOnlyFileRefusesItsOnlyFrame() {
        val engine = ico(capture("ico_oversized_512x384.ico"))
        assertEquals(1, engine.frameCount)
        val refused = engine.read(0, ByteArray(512 * 4 * 384), 0, 2048, 384)
        assertEquals(EngineStatus.Unsupported, refused.status)
        assertTrue(engine.refusalDetail(0)!!.contains("PNG decoder"))
        engine.close()
    }
}
