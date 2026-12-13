package org.graphiks.kodec

import kotlin.concurrent.Volatile

/**
 * One opened image. A single thread at a time; close after use. Any frame can
 * be read in any order.
 *
 * Constructed by [ImageDecoder.open]; the constructor is internal so sessions
 * always come from a real decode path.
 */
public class ImageDecodeSession internal constructor(
    /** What the headers describe, without any scaling applied. */
    public val info: ImageInfo,

    /** One entry per frame; a single entry when the image is not animated. */
    public val frames: List<FrameInfo>,

    /**
     * How many ADDITIONAL times the animation repeats after its first
     * play-through; [REPEAT_FOREVER] (`-1`) repeats forever.
     */
    public val repetitionCount: Int,

    private val options: DecodeOptions,

    private val driver: SessionDriver,
) : AutoCloseable {

    @Volatile
    private var closed = false

    /** Throws once the session is closed. */
    private fun checkOpen() {
        check(!closed) { "the image decode session is closed" }
    }

    private fun requireFrame(frame: Int) {
        require(frame in 0 until info.frameCount) {
            "frame index $frame out of range (the image carries ${info.frameCount} frame(s))"
        }
    }

    /**
     * The pixel size the options produce for [frame] — the size the read
     * buffer must have, in ENCODED space: resolved before the EXIF
     * transform, so under [OrientationPolicy.HONOR] with a swapped
     * orientation (5-8) [readFrame]'s image is the transform of this region
     * and its dimensions come out swapped.
     *
     * With [DecodeOptions.outputSize] set this is the EXACT target (clamped
     * to the encoded size; [DecodeOptions.crop] shrinks it further): the
     * engine reaches it with its own native scale (JPEG N/8 fractions — the
     * one whose output most closely contains the target; WebP static
     * proportional exact) plus a centered output-space cut, so the reported
     * size always equals the produced pixels. With the sampled intent
     * ([DecodeOptions.targetSize]) it is the WALK's decoded size —
     * `round(encoded/n)`, which is neither the target nor necessarily the
     * encoded size. Without either it is the encoded size (or the crop
     * rect's size).
     */
    public fun outputSize(frame: Int = 0): ImageSize {
        checkOpen()
        requireFrame(frame)
        return driver.outputSize(frame)
    }

    /**
     * Writes the next rows of [frame] into [buffer], which must have the
     * output size ([outputSize]) and the options' pixel format. Returns
     * [ReadResult.Rows] while rows were written (call again),
     * [ReadResult.Complete] at the end of the frame, or — with
     * `IncompletePolicy.ACCEPT_PARTIAL` — [ReadResult.Incomplete] when the
     * engine fails (under `IncompletePolicy.FAIL` the failure throws
     * [ImageDecodingException]). The rows are delivered in ENCODED space:
     * `OrientationPolicy.HONOR` applies to [readFrame] and
     * [ImageDecoder.decode], not here.
     */
    public fun read(buffer: ImageBuffer, frame: Int = 0): ReadResult {
        checkOpen()
        requireFrame(frame)
        val expected = driver.outputSize(frame)
        require(buffer.size == expected) {
            "the buffer must have the output size ${expected.width}x${expected.height}, " +
                "got ${buffer.size.width}x${buffer.size.height}"
        }
        require(buffer.pixelFormat == options.pixelFormat) {
            "the buffer must use the options' pixel format (${options.pixelFormat})"
        }
        return when (val outcome = driver.readRows(buffer, frame)) {
            is DriverOutcome.Rows -> ReadResult.Rows(outcome.count)
            DriverOutcome.Complete -> ReadResult.Complete
            is DriverOutcome.Partial -> when (options.incomplete) {
                IncompletePolicy.FAIL -> throw ImageDecodingException(
                    outcome.reason,
                    "the decode failed after ${outcome.decodedRows} complete row(s): ${outcome.reason}",
                    null,
                )
                IncompletePolicy.ACCEPT_PARTIAL -> ReadResult.Incomplete(outcome.decodedRows, outcome.reason)
            }
        }
    }

    /**
     * Decodes [frame] entirely into a new [Image]. With
     * `OrientationPolicy.HONOR` the image carries the EXIF transform applied
     * (the result is upright and its orientation is NORMAL); with
     * `OrientationPolicy.RAW` the image keeps the encoded pixels and the
     * session's [info] orientation stamp. An image accepted under
     * `IncompletePolicy.ACCEPT_PARTIAL` reports [Image.isComplete] = `false`.
     */
    public fun readFrame(frame: Int = 0): Image {
        checkOpen()
        requireFrame(frame)
        driver.restart(frame)
        val out = driver.outputSize(frame)
        val alpha = options.alphaMode ?: info.alphaMode
        val buffer = ImageBuffer(out, options.pixelFormat, alpha, info.colorProfile)
        var complete = false
        try {
            while (true) {
                when (read(buffer, frame)) {
                    is ReadResult.Rows -> continue
                    ReadResult.Complete -> {
                        complete = true
                        break
                    }
                    is ReadResult.Incomplete -> break
                }
            }
            val image = buffer.toImage(
                isComplete = complete,
                orientation = if (options.orientation == OrientationPolicy.RAW) info.orientation else ExifOrientation.NORMAL,
            )
            if (options.orientation == OrientationPolicy.HONOR && info.orientation != ExifOrientation.NORMAL) {
                return image.oriented(info.orientation)
            }
            return image
        } finally {
            buffer.close()
        }
    }

    /**
     * Reads the raw 8-bit Y/U/V planes of a JPEG frame, INSTEAD of the RGBA
     * rows (experimental — opt-in with [ExperimentalKodecApi]; design §6.2
     * «Plans bruts»).
     *
     * The planes are the ENCODED-domain data: they cover the whole encoded
     * image regardless of the options — [DecodeOptions.outputSize],
     * [DecodeOptions.crop] and [DecodeOptions.pixelFormat] do NOT apply
     * (kodec.h `kdc_read_planes` is full-frame by contract). The plane
     * geometry (strides, chroma dimensions) derives from the JPEG's own
     * subsampling; see [YuvPlanes].
     *
     * libjpeg does not mix the two delivery modes on one decode: the call
     * requires a frame that no read of THIS session has touched yet — after
     * any [read] or [readFrame] on this frame (even one that settled with zero
     * delivered rows) it throws [IllegalArgumentException] (the
     * argument-rejection convention of the session, the public
     * INVALID_ARGUMENT refusal). The same guard works the other way: once this
     * frame's planes were read, its RGBA reads throw too. The guard is
     * enforced Kotlin-side and is sticky for the session's lifetime; the
     * native layer itself would silently re-decode (belt and suspenders — the
     * refusal here is deterministic). Repeated `readRawPlanes` calls on the
     * same frame are allowed and re-decode byte-identically. An [outputSize]
     * call is not a read and keeps the frame eligible.
     *
     * Returns `null` when the session is not a JPEG — no other format carries
     * raw YUV planes (GIF/BMP/ICO/WBMP route to the pure-Kotlin engines and
     * answer null here too). A JPEG that has no raw planes — grayscale, CMYK, an exotic
     * sampling, or possibly a lossless JPEG (the corpus fixture refuses; the
     * native check is not an explicit rule) — throws
     * [ImageDecodingException] with [DecodeError.UNSUPPORTED_FEATURE]; a
     * truncated or corrupt stream throws with [DecodeError.TRUNCATED] /
     * [DecodeError.CORRUPT]. The planes are served at end of stream: the
     * call drains the remainder of the source (the session's later reads
     * would be refused by the mixing guard anyway).
     *
     * @throws IllegalArgumentException if [frame] is out of range or the
     * frame's rows were already read (or its planes were read and the rows
     * are requested afterwards — on the RGBA side of the guard).
     */
    @ExperimentalKodecApi
    public fun readRawPlanes(frame: Int = 0): YuvPlanes? {
        checkOpen()
        requireFrame(frame)
        if (info.format != ImageFormat.JPEG) return null
        return driver.readRawPlanes(frame)
    }

    /**
     * Closes the session and the native decoder behind it. Idempotent: the
     * second close is a no-op. After close, every method throws
     * [IllegalStateException]. The source handed to [ImageDecoder.open] is
     * NOT closed by the session — its lifecycle stays the caller's.
     */
    override fun close() {
        if (!closed) {
            closed = true
            driver.close()
        }
    }

    /** The platform hook the session delegates to (JVM adapter for now). */
    internal interface SessionDriver {
        /** The output size the options produce for [frame], after configure. */
        fun outputSize(frame: Int): ImageSize

        /** Reads the next rows of [frame] into [buffer]; never mutates the input. */
        fun readRows(buffer: ImageBuffer, frame: Int): DriverOutcome

        /**
         * Reads the raw YUV planes of a JPEG [frame] (the format gate and the
         * mixing guard live in the session/driver pair). Throws the public
         * argument rejection when the frame's rows were already read.
         */
        @OptIn(ExperimentalKodecApi::class)
        fun readRawPlanes(frame: Int): YuvPlanes

        /** Drops any partial delivery of [frame] so the next read rewrites it from row 0. */
        fun restart(frame: Int)

        /** Releases the native decoder. Called exactly once. */
        fun close()
    }

    /** The driver's per-read outcome, before the incomplete policy is applied. */
    internal sealed interface DriverOutcome {

        /** [count] complete rows were written; more may follow. */
        data class Rows(val count: Int) : DriverOutcome

        /** The frame is complete. */
        data object Complete : DriverOutcome

        /** The engine failed after [decodedRows] complete rows. */
        data class Partial(val decodedRows: Int, val reason: DecodeError) : DriverOutcome
    }
}
