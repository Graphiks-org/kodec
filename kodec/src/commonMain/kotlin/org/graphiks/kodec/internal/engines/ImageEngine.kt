package org.graphiks.kodec.internal.engines

import org.graphiks.kodec.ImageFormat

/**
 * The pure-Kotlin engine SPI (design §6.7): an engine owns its [RawSource] — reading
 * only headers/entries at open (the D6 discipline) and keeping the source open so
 * `read` streams rows lazily, exactly like the plan-4 driver feeds the native session.
 * Engines produce [EngineStatus] verdicts; the shared driver stays the only mapping
 * point to the public [org.graphiks.kodec.DecodeError].
 */
internal interface ImageEngine : AutoCloseable {
    /** The decoded format. */
    val format: ImageFormat

    /** The encoded pixel width (no scaling at this layer; the resampler arrives later). */
    val width: Int

    /** The encoded pixel height. */
    val height: Int

    /** The D6 frame count (single-frame engines: 1). */
    val frameCount: Int
        get() = 1

    /**
     * Delivers up to [maxRows] rows starting at the engine's row cursor, written into
     * [dst] at [offset] with the given [stride] (RGBA/BGRA 32-bit pixels, `stride`
     * bytes per row). Repeated calls continue at the delivered position; a settled
     * failure lifts the whole remainder (the native's settled lift) exactly once.
     */
    fun read(dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead

    /** Releases the engine's scratch state (the caller's source is never closed). */
    override fun close()
}
