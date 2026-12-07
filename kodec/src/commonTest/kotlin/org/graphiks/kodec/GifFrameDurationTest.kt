package org.graphiks.kodec

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kodec.internal.engines.GifFrameFixture
import org.graphiks.kodec.internal.engines.gifFile
import org.graphiks.kodec.internal.engines.gifOpen

/** The GIF frame durations flow from the engine (GCE delays) to the public
 *  `ImageDecodeSession.frames[].duration` (wired via the adapter's
 *  `engine.frameDuration(index)` call, replacing the hard-coded `0.ms`). */
class GifFrameDurationTest {
    private val palette = byteArrayOf(0, 0, 0, 255.toByte(), 0, 0, 0, 255.toByte(), 0, 0, 0, 255.toByte())
    private val frame0 = GifFrameFixture(0, 0, 4, 2, byteArrayOf(1, 1, 2, 2, 1, 1, 2, 2),
        disposal = 2, transparentIndex = 0, delayHundredths = 100L)
    private val frame1 = GifFrameFixture(1, 0, 2, 1, byteArrayOf(3, 0),
        disposal = 3, transparentIndex = 0, delayHundredths = 100L)

    /** The engine test: the GIF engine exposes the GCE delays as kotlin.time.Duration. */
    @Test
    fun gifEngineExposesTheGceDelays() {
        val engine = gifOpen(gifFile(4, 2, palette, listOf(frame0, frame1)))
        assertEquals(1000L.milliseconds, engine.frameDuration(0),
            "frame 0 duration: the GCE delay (100 centiseconds × 10 = 1000 ms)")
        assertEquals(1000L.milliseconds, engine.frameDuration(1),
            "frame 1 duration: the GCE delay")
        assertEquals(2, engine.frameCount)
    }
}
