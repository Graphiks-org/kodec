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
    fun malformedCaptureVariantsRefuseTruthfully() {
        // xOffsetTooBig: the logical screen is 0×0 → the dimensions must be positive.
        val opened = GifEngine.open(ChunkedSource(capture("xOffsetTooBig.gif")), Buffer())
        assertEquals(EngineStatus.InvalidInput, (opened as EngineOpen.Refused).status, "a 0×0 logical screen refuses")
        // out-of-palette: an index beyond the palette paints opaque black (design §6.5).
        val engine = gifOpen(capture("out-of-palette.gif"))
        assertEquals(1, engine.frameCount)
        val buffer = ByteArray(2 * 4 * 2)
        assertEquals(EngineStatus.Done, engine.read(0, buffer, 0, 8, 2).status)
        assertEquals(255, buffer[3].toInt() and 0xFF, "the out-of-palette pixels stay opaque")
        engine.close()
    }
}
