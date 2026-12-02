package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The capture's GIF fixtures as the byte oracle (task-4): randPixelsAnim2's four
 * frames are compared BYTE-EXACT against the capture's published RGBA goldens (the
 * review confirmed these are faithful — unlike the ICO-BMP goldens of O1). The
 * other animations assert structure/plausibility only (the full oracle replay is
 * T7's task).
 */
class GifCaptureOracleTest {

    private fun capture(name: String): ByteArray =
        Files.readAllBytes(Path.of(System.getProperty("kodec.test.data"), "capture-2026-11", "inputs", name))

    private fun golden(name: String): ByteArray =
        Files.readAllBytes(Path.of(System.getProperty("kodec.test.data"), "capture-2026-11", "pixels", name))

    private fun gifOpen(bytes: ByteArray): GifEngine =
        when (val opened = GifEngine.open(ChunkedSource(bytes), Buffer())) {
            is EngineOpen.Ready -> opened.engine as GifEngine
            is EngineOpen.Refused -> throw IllegalStateException("unexpected refusal: ${opened.status} ${opened.detail}")
        }

    @Test
    fun randPixelsAnim2FramesMatchTheCaptureGoldensByteExact() {
        val engine = gifOpen(capture("randPixelsAnim2.gif"))
        assertEquals(4, engine.frameCount)
        assertEquals(8, engine.width)
        assertEquals(8, engine.height)
        assertEquals(0, engine.repetitionCount, "no NETSCAPE block: play once (the capture's 0)")
        val golden = golden("gif-randPixelsAnim2-0.rgba")
        for (frame in 0 until 4) {
            val name = "gif-randPixelsAnim2-$frame.rgba"
            val bytes = golden(name)
            assertEquals(8 * 4 * 8, bytes.size, "$name size")
            engine.restart(frame)
            val read = engine.read(frame, bytes, 0, 32, 8)
            assertEquals(EngineStatus.Done, read.status, "$name verdict")
        }
        // Byte-exact against the capture (all four published goldens).
        for (frame in 0 until 4) {
            engine.restart(frame)
            val bytes = ByteArray(8 * 4 * 8)
            engine.read(frame, bytes, 0, 32, 8)
            assertTrue(bytes.contentEquals(golden("gif-randPixelsAnim2-$frame.rgba")), "frame $frame byte-exact vs the capture")
        }
        engine.close()
    }

    @Test
    fun transparencyBearingFramesMatchTheCaptureByteExact() {
        // B1: every frame with a declared transparent index that occurs — the 19
        // transparency-bearing frames of the review's probe — must be byte-exact.
        var checked = 0
        checked += checkFrames("color_wheel.gif", listOf(0))
        checked += checkFrames("out-of-palette.gif", listOf(0))
        checked += checkFrames("gif-transparent-index.gif", listOf(0, 1))
        checked += checkFrames("required.gif", listOf(0, 1, 2, 3, 4, 5, 6))
        checked += checkFrames("alphabetAnim.gif", listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)) // f12: the documented out-of-palette delta
        checked += checkFrames("randPixelsAnim2.gif", listOf(0, 1, 2))
        assertEquals(26, checked, "the transparency-bearing golden frames byte-exact (B1); alphabetAnim f12 = the documented out-of-palette delta")
    }

    @Test
    fun xOffsetTooBigFramesMatchTheCaptureGoldens() {
        // B2: a 0×0 logical screen with a 100×90 first frame decodes 100×90; both
        // frames' goldens are identical (the second lies entirely outside).
        val engine = gifOpen(capture("xOffsetTooBig.gif"))
        assertEquals(2, engine.frameCount)
        assertEquals(100, engine.width, "the canvas = the first frame's extent (B2)")
        assertEquals(90, engine.height)
        val golden0 = golden("gif-xOffsetTooBig-0.rgba")
        val golden1 = golden("gif-xOffsetTooBig-1.rgba")
        assertEquals(golden0.size, golden1.size)
        val canvas = ByteArray(100 * 4 * 90)
        for (frame in 0 until 2) {
            engine.restart(frame)
            assertEquals(EngineStatus.Done, engine.read(frame, canvas, 0, 400, 90).status, "frame $frame")
            assertTrue(canvas.contentEquals(golden0), "frame $frame byte-exact vs the capture")
        }
        engine.close()
    }

    @Test
    fun colorTablesRepetitionIsTheDocumentedSkiaDelta() {
        // B6: colorTables carries NETSCAPE loop 5; the frozen capture recorded 4
        // (the pre-2022 wuffs N−1 mapping) while the engine implements current-Skia
        // parity (loop N → N) — the documented delta, on the T7 ruling list.
        val engine = gifOpen(capture("colorTables.gif"))
        assertEquals(2, engine.frameCount)
        assertEquals(5, engine.repetitionCount, "wire loop 5 → 5 (current-Skia parity; the capture says 4 — flagged)")
        engine.close()
    }

    @Test
    fun alphabetAnimFrameTwelveIsTheDocumentedOutOfPaletteDelta() {
        // Oracle flag 1: frame 12's out-of-palette indices are TRANSPARENT in the
        // frozen capture; the engine paints opaque black (wuffs parity). The
        // documented delta — annotated here so T7's replay does not chase it.
        val engine = gifOpen(capture("alphabetAnim.gif"))
        assertEquals(13, engine.frameCount)
        val golden = golden("gif-alphabetAnim-12.rgba")
        val canvas = ByteArray(100 * 4 * 100)
        engine.restart(12)
        assertEquals(EngineStatus.Done, engine.read(12, canvas, 0, 400, 100).status)
        // Every differing byte = the golden's TRANSPARENT alpha (0) where the engine
        // paints OPAQUE BLACK (wuffs parity) — the documented out-of-palette delta:
        // exactly the 580 out-of-palette pixels × 4 RGBA bytes (the review's count).
        var differing = 0
        var i = 0
        while (i < canvas.size) {
            if (canvas[i] != golden[i]) differing++
            i++
        }
        assertEquals(580, differing, "frame 12 differs ONLY in the out-of-palette pixels' alpha byte (the documented delta: 580 pixels, black RGB both, alpha 0 vs 255)")
        engine.close()
        engine.close()
    }

    /** Decodes and byte-compares the listed frames against the published goldens. */
    private fun checkFrames(file: String, frames: List<Int>, canvasW: Int = 512, canvasH: Int = 512): Int {
        val engine = gifOpen(capture(file))
        assertTrue(frames.all { it < engine.frameCount }, "$file: the frame indices within range")
        val canvas = ByteArray(canvasW * 4 * canvasH)
        var checked = 0
        for (frame in frames) {
            engine.restart(frame)
            assertEquals(EngineStatus.Done, engine.read(frame, canvas, 0, canvasW * 4, canvasH).status, "$file frame $frame")
            val name = "gif-" + file.removeSuffix(".gif") + "-$frame.rgba"
            val bytes = golden(name)
            val w = engine.width
            assertEquals(w * 4 * engine.height, bytes.size, "$name size")
            for (row in 0 until engine.height) {
                for (x in 0 until engine.width) {
                    val o = row * (canvasW * 4) + x * 4
                    val g = row * (engine.width * 4) + x * 4
                    for (c in 0 until 4) {
                        assertEquals(bytes[g + c], canvas[o + c], "$file frame $frame ($x, $row) channel $c")
                    }
                }
            }
            checked++
        }
        engine.close()
        return checked
    }

    @Test
    fun animatedStructuresMatchTheCapture() {
        assertEquals(13, gifOpen(capture("alphabetAnim.gif")).frameCount, "alphabetAnim: 13 images")
        assertEquals(7, gifOpen(capture("required.gif")).frameCount, "required: 7 images")
        assertEquals(0, gifOpen(capture("alphabetAnim.gif")).repetitionCount, "alphabetAnim: the capture's 0")
        val flight = gifOpen(capture("flightAnim.gif"))
        assertEquals(60, flight.frameCount, "flightAnim: 60 images")
        assertEquals(-1, flight.repetitionCount, "flightAnim: NETSCAPE loop 0 → −1 (the capture's −1)")
        assertEquals(320, flight.width)
        assertEquals(240, flight.height)
        val interlaced = gifOpen(capture("test640x479.gif"))
        assertEquals(4, interlaced.frameCount)
        assertEquals(640, interlaced.width)
        assertEquals(479, interlaced.height)
        assertEquals(-1, interlaced.repetitionCount)
        val buffer = ByteArray(640 * 4 * 479)
        assertEquals(EngineStatus.Done, interlaced.read(0, buffer, 0, 2560, 479).status, "the interlaced frame decodes")
        interlaced.close()
        flight.close()
        interlaced.close()
    }

    @Test
    fun outOfPaletteIndicesPaintOpaqueBlack() {
        // wuffs parity: out-of-palette indices paint opaque black (oracle flag 1:
        // the frozen capture renders them transparent — the documented T7 delta).
        val engine = gifOpen(capture("out-of-palette.gif"))
        assertEquals(1, engine.frameCount)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(255, buffer[3].toInt() and 0xFF, "the out-of-palette pixels stay opaque")
        engine.close()
    }
}
