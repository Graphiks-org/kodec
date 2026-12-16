package org.graphiks.kodec.internal.engines

import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ColorProfile
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageSize
import kotlin.time.Duration

/**
 * The pure-Kotlin engine SPI (design §6.7): an engine owns its [RawSource] — reading
 * only headers/entries at open (the D6 discipline) and keeping the source open so
 * `read` streams rows lazily, exactly like the shared driver feeds the native session.
 * Engines produce [EngineStatus] verdicts; the shared driver stays the only mapping
 * point to the public [org.graphiks.kodec.DecodeError].
 *
 * The header facts the public API builds `ImageInfo`/`ImageBuffer` from are declared
 * here: [alphaMode] (design §6.5: `OPAQUE` when the format declares no alpha),
 * geometry and the frame axis.
 */
internal interface ImageEngine : AutoCloseable {
    /** The decoded format. */
    val format: ImageFormat

    /** The declared alpha mode (design §6.5) — `OPAQUE` for formats without alpha. */
    val alphaMode: AlphaMode

    /** The encoded pixel width (no scaling at this layer; the resampler arrives later). */
    val width: Int

    /** The encoded pixel height. */
    val height: Int

    /** The D6 frame count (single-frame engines: 1). */
    val frameCount: Int
        get() = 1

    /**
     * The animation repetition count (design §6.5): the ADDITIONAL plays after
     * the first play-through, −1 for endless; 0 when the format carries no
     * repetition concept (single-frame engines).
     */
    val repetitionCount: Int
        get() = 0

    /**
     * The colour profile the container declares for the served image, read the
     * same way the native top-level route reports it (a PNG's sRGB/iCCP chunks
     * → `Srgb`/`Icc`): `Untagged` when the format carries no chunk profile
     * (GIF/BMP/WBMP) or the container's served image declares none. The
     * embedded route fills this from the served entry's own chunks (B5), the
     * same feature the top-level route has always had.
     */
    val colorProfile: ColorProfile
        get() = ColorProfile.Untagged

    /** The per-frame display duration (design §6.5). Zero when the format
     * carries no per-frame timing (single-frame engines, or the native
     * engine's v0.1 limitation for JPEG/PNG/WebP). */
    fun frameDuration(frame: Int): Duration = Duration.ZERO

    /**
     * Whether a settled failure lifts the whole frame into the caller's buffer
     * (the decoded rows at their positions, the never-decoded ones zero-filled).
     * Engines answering `false` write only their decoded/staged rows; the driver
     * limits its post-delivery work (the BGRA swap) to the written rows.
     */
    val zeroFillsTailOnSettle: Boolean
        get() = true

    /**
     * The declared geometry of [frame] — the size its pixels are produced at
     * (design §6.5 `outputSize(frame)`). The SPI default: the engine's canvas
     * (the single-canvas engines, design §6.2); engines with per-frame
     * geometries (ICO's per-entry DIBs) override.
     *
     * This stays the ENCODED geometry even on a sampled engine (the row-skip
     * plan): the encoded facts feed the public `FrameInfo.bounds` (encoded
     * coordinates by contract) and the open-time limits/budgets. The sampled
     * engine's delivery geometry is [producedSize].
     */
    fun frameSize(frame: Int): ImageSize = ImageSize(width, height)

    /**
     * The PRODUCED geometry of [frame] — the rows `read` delivers (the
     * session's `outputSize(frame)`, the buffer the caller sizes). The SPI
     * default: [frameSize] (the engines without the sampled intent produce at
     * their declared geometry). A sampled engine (the row-skip plan's
     * `sampleSize`) produces the walk's rounded size of its own geometry —
     * the pixels are the phase grid ([phaseCoord]) or the nearest picks
     * ([nearestPick]).
     */
    fun producedSize(frame: Int): ImageSize = frameSize(frame)

    /**
     * Delivers up to [maxRows] rows of [frame] starting at the engine's row cursor,
     * written into [dst] at [offset] with the given [stride] (32-bit pixels,
     * [stride] bytes per row). The verdicts follow the native read contract:
     * [EngineStatus.Rows] while progress is made, [EngineStatus.Done] when the frame
     * completes, a settled verdict lifting the decoded rows to their positions (the
     * never-decoded ones zero-filled) once the stream can
     * make no more progress, and terminal verdicts repeating with `rows = 0` until
     * [restart]. Out-of-range frames answer [EngineStatus.InvalidArgument].
     */
    fun read(frame: Int, dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead

    /**
     * Re-arms [frame] (design §6.2: any frame, in any order, twice): the delivery
     * cursor returns to row 0 and a latched terminal verdict is cleared; already
     * decoded rows are re-delivered from the engine's retained staging.
     */
    fun restart(frame: Int)

    /** Releases the engine's scratch state (the caller's source is never closed). */
    override fun close()
}
