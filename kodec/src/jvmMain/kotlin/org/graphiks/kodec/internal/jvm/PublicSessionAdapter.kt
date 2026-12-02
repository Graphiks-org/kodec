package org.graphiks.kodec.internal.jvm

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.Blend
import org.graphiks.kodec.ColorProfile
import org.graphiks.kodec.DecodeError
import org.graphiks.kodec.DecodeOptions
import org.graphiks.kodec.ExifOrientation
import org.graphiks.kodec.ImageDecodeSession
import org.graphiks.kodec.ImageBuffer
import org.graphiks.kodec.ImageDecodingException
import org.graphiks.kodec.ImageSize
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageInfo
import org.graphiks.kodec.IntRect
import org.graphiks.kodec.Disposal
import org.graphiks.kodec.FrameInfo
import org.graphiks.kodec.PixelFormat
import org.graphiks.kodec.ReadResult

/**
 * The JVM bridge between the public decode pipeline and the internal
 * `KodecSession`: reads the caller's [RawSource] in fixed chunks, drives the
 * native session through the design's D6 open phases, and adapts the session
 * outcomes to the public [ImageDecodeSession] results.
 *
 * **Chunking**: 64 KiB fixed chunks read through a scratch
 * [kotlinx.io.Buffer]; the bytes are drained into one reusable array and
 * pushed with offsets — no per-read copy beyond that array. The caller's
 * source is NEVER closed.
 *
 * **D6 open phases**: chunks are pushed and `kdc_info` polled after every
 * push. JPEG settles at SOS and PNG at the first IDAT — both before end of
 * stream; WebP settles only at EOF (everything pushed, then eof). probe()
 * stops as soon as the info is ready, so the caller's source is consumed at
 * most up to a chunk boundary past the headers.
 *
 * **Source errors propagate unwrapped**: an I/O failure of the source
 * surfaces as its own exception — kodec never wraps it.
 */
internal object PublicSessionAdapter {

    private const val CHUNK = 64 * 1024

    internal fun probe(source: RawSource): ImageInfo {
        val session = KodecSession.open()
        try {
            val verdict = pushStream(session, source, consumeAll = false)
            if (verdict != Status.Success) throw openFailure(verdict)
            val native = requireNotNull(session.info().value) { "READY info without a payload" }
            val info = extractInfo(session, native)
            session.close()
            return info
        } catch (error: Throwable) {
            session.close()
            throw error
        }
    }

    internal fun open(source: RawSource, options: DecodeOptions): ImageDecodeSession {
        val session = KodecSession.open()
        try {
            val verdict = pushStream(session, source, consumeAll = true)
            // After EOF the session settles its final verdict (frames are
            // end-of-stream gated, so this poll must precede the frame reads).
            val settled = session.info()
            if (settled.status != Status.Success) throw openFailure(settled.status)
            val native = requireNotNull(settled.value) { "READY info without a payload" }

            // The public limits apply to the encoded dimensions, before any scale.
            if (native.width > options.limits.maxWidth || native.height > options.limits.maxHeight) {
                throw ImageDecodingException(
                    DecodeError.LIMIT_EXCEEDED,
                    "the encoded size ${native.width}x${native.height} exceeds the configured limits " +
                        "${options.limits.maxWidth}x${options.limits.maxHeight}",
                    null,
                )
            }

            val info = extractInfo(session, native)
            val frames = buildList {
                for (index in 0 until native.frameCount) {
                    val frame = session.frame(index)
                    check(frame.status == Status.Success) { "frame $index did not open: ${frame.status}" }
                    val f = requireNotNull(frame.value) { "frame $index opened without a payload" }
                    add(
                        FrameInfo(
                            index = index,
                            duration = f.durationMs.milliseconds,
                            bounds = IntRect(f.x, f.y, f.x + f.width, f.y + f.height),
                            disposal = disposalOf(f.disposal),
                            blend = blendOf(f.blend),
                            requiredFrame = if (f.requiredFrame == -1) null else f.requiredFrame,
                        ),
                    )
                }
            }
            val driver = JvmDecodeDriver(session, info, frames, native.repetition, options)
            return ImageDecodeSession(info, frames, native.repetition, options, driver)
        } catch (error: Throwable) {
            session.close()
            throw error
        }
    }

    /**
     * Pushes the source into the session in [CHUNK]-sized chunks and returns
     * the session's settled verdict: chunks are pushed until the source is
     * exhausted, then EOF is signalled, then the info is polled once — the
     * result is [Status.Success] (info payload available through
     * `session.info()`) or the mapped open failure. With [consumeAll] false
     * the loop stops at the first READY info (the probe path); the EOF
     * signal and the final poll run regardless, which is harmless for a
     * session about to be closed.
     *
     * Throws [ImageDecodingException] with [DecodeError.UNSUPPORTED_FORMAT]
     * when the leading bytes are a format kodec does not decode yet.
     */
    private fun pushStream(session: KodecSession, source: RawSource, consumeAll: Boolean): Status {
        val chunk = ByteArray(CHUNK)
        val scratch = Buffer()
        var sniffed = false
        var eof = false
        var verdict = Status.NeedInput
        while (!eof) {
            val read = source.readAtMostTo(scratch, CHUNK.toLong())
            if (read <= 0L) {
                eof = true
                break
            }
            val count = read.toInt()
            scratch.readAtMostTo(chunk, 0, count)
            if (!sniffed) {
                sniffed = true
                val label = describeMagic(chunk, count)
                if (label != null) {
                    throw ImageDecodingException(DecodeError.UNSUPPORTED_FORMAT, "$label; not yet decodable", null)
                }
            }
            val pushed = session.push(chunk, 0, count)
            if (pushed != Status.NeedInput) {
                verdict = pushed
                break // a definitive verdict surfaced through the push
            }
            verdict = session.info().status
            if (verdict == Status.Success && !consumeAll) break // the probe path: headers settled
        }
        // EOF is signalled unconditionally once the source is drained (or the
        // probe stopped at the headers): the frame layout and the settled
        // verdict are end-of-stream gated — kodec.h. The signal is idempotent.
        session.eof()
        return if (verdict == Status.Success) verdict else session.info().status
    }

    /** The open failure of a settled, non-SUCCESS verdict, as a named exception. */
    private fun openFailure(status: Status): ImageDecodingException {
        val reason = when (status) {
            Status.IncompleteInput, Status.NeedInput -> DecodeError.TRUNCATED
            Status.InvalidInput, Status.ErrorInInput, Status.Corrupt -> DecodeError.CORRUPT
            Status.Unimplemented, Status.Unsupported -> DecodeError.UNSUPPORTED_FEATURE
            Status.Limit -> DecodeError.LIMIT_EXCEEDED
            Status.OutOfMemory -> DecodeError.OUT_OF_MEMORY
            else -> DecodeError.INTERNAL
        }
        return ImageDecodingException(reason, "the headers did not open: $status", null)
    }

    private fun extractInfo(session: KodecSession, native: KdcInfo): ImageInfo {
        val format = when (native.format) {
            1 -> ImageFormat.PNG
            2 -> ImageFormat.JPEG
            3 -> ImageFormat.WEBP
            else -> throw IllegalStateException("the native session reported an unknown format: ${native.format}")
        }
        val alphaMode = if (native.hasAlpha != 0) AlphaMode.UNPREMULTIPLIED else AlphaMode.OPAQUE
        val colorProfile = when (native.profileKind) {
            1 -> ColorProfile.Srgb
            2 -> ColorProfile.Icc(readIcc(session, native.profileSize))
            else -> ColorProfile.Untagged
        }
        val orientation = ExifOrientation.entries.firstOrNull { it.id == native.orientation }
            ?: ExifOrientation.NORMAL
        return ImageInfo(
            format = format,
            size = ImageSize(native.width, native.height),
            alphaMode = alphaMode,
            colorProfile = colorProfile,
            orientation = orientation,
            frameCount = native.frameCount,
        )
    }

    private fun readIcc(session: KodecSession, capacity: Int): ByteArray {
        if (capacity <= 0) return ByteArray(0)
        val dst = ByteArray(capacity)
        val profile = session.profile(dst, capacity = capacity)
        check(profile.status == Status.Success) { "the ICC profile read failed: ${profile.status}" }
        val written = (profile.value ?: 0L).toInt()
        return dst.copyOf(written.coerceAtMost(capacity))
    }

    private fun disposalOf(value: Int): Disposal = when (value) {
        1 -> Disposal.TO_BACKGROUND
        2 -> Disposal.RESTORE_PREVIOUS
        else -> Disposal.NONE
    }

    private fun blendOf(value: Int): Blend = when (value) {
        1 -> Blend.OVER
        else -> Blend.SOURCE
    }

    /** `null` when the leading bytes are a format kodec decodes; a reason otherwise. */
    private fun describeMagic(chunk: ByteArray, count: Int): String? {
        if (count >= 8 &&
            chunk[0] == 0x89.toByte() && chunk[1] == 0x50.toByte() && chunk[2] == 0x4E.toByte() &&
            chunk[3] == 0x47.toByte() && chunk[4] == 0x0D.toByte() && chunk[5] == 0x0A.toByte() &&
            chunk[6] == 0x1A.toByte() && chunk[7] == 0x0A.toByte()
        ) {
            return null // PNG
        }
        if (count >= 3 && chunk[0] == 0xFF.toByte() && chunk[1] == 0xD8.toByte() && chunk[2] == 0xFF.toByte()) {
            return null // JPEG
        }
        if (count >= 12 && chunk[0] == 'R'.code.toByte() && chunk[1] == 'I'.code.toByte() &&
            chunk[2] == 'F'.code.toByte() && chunk[3] == 'F'.code.toByte() &&
            chunk[8] == 'W'.code.toByte() && chunk[9] == 'E'.code.toByte() &&
            chunk[10] == 'B'.code.toByte() && chunk[11] == 'P'.code.toByte()
        ) {
            return null // WebP
        }
        return when {
            count >= 3 && chunk[0] == 'G'.code.toByte() && chunk[1] == 'I'.code.toByte() && chunk[2] == 'F'.code.toByte() ->
                "GIF is not decodable yet"
            count >= 2 && chunk[0] == 'B'.code.toByte() && chunk[1] == 'M'.code.toByte() ->
                "BMP is not decodable yet"
            count >= 4 && chunk[0] == 0.toByte() && chunk[1] == 0.toByte() &&
                chunk[2] == 1.toByte() && chunk[3] == 0.toByte() -> "ICO is not decodable yet"
            count >= 1 && chunk[0] == 0.toByte() -> "WBMP is not decodable yet"
            else -> "the stream is not a recognized image format"
        }
    }
}

/**
 * The [SessionDriver] over the internal JVM session: configures per frame
 * (scale bounds, crop, premultiplication), drives the RGBA reads into the
 * buffer, and maps the session's statuses to the driver outcomes.
 */
internal class JvmDecodeDriver internal constructor(
    private val session: KodecSession,
    internal val publicInfo: ImageInfo,
    internal val publicFrames: List<FrameInfo>,
    internal val repetitionCount: Int,
    private val options: DecodeOptions,
) : ImageDecodeSession.SessionDriver {

    private var configuredFrame: Int? = null

    override fun outputSize(frame: Int): ImageSize {
        configureFor(frame)
        val size = session.outputSize()
        check(size.status == Status.Success) { "outputSize failed: ${size.status}" }
        val dims = requireNotNull(size.value) { "outputSize succeeded without a payload" }
        return ImageSize(dims.width, dims.height)
    }

    override fun readRows(buffer: ImageBuffer, frame: Int): ImageDecodeSession.DriverOutcome {
        configureFor(frame)
        val read = session.read(buffer.pixels, stride = buffer.rowStride, maxRows = buffer.size.height)
        val outcome = when (read.status) {
            Status.Success -> ImageDecodeSession.DriverOutcome.Complete
            Status.Rows -> ImageDecodeSession.DriverOutcome.Rows(requireNotNull(read.value) { "Rows without a count" })
            Status.IncompleteInput -> ImageDecodeSession.DriverOutcome.Partial(
                read.value ?: 0, DecodeError.TRUNCATED,
            )
            Status.ErrorInInput, Status.InvalidInput -> ImageDecodeSession.DriverOutcome.Partial(
                read.value ?: 0, DecodeError.CORRUPT,
            )
            Status.Limit -> throw ImageDecodingException(
                DecodeError.LIMIT_EXCEEDED, "the encoded dimensions exceed the engine's geometry guard", null,
            )
            Status.OutOfMemory -> throw ImageDecodingException(
                DecodeError.OUT_OF_MEMORY, "the decode ran out of memory; the attempt may be retried", null,
            )
            Status.Internal -> throw ImageDecodingException(
                DecodeError.INTERNAL, "the native session reported an internal failure", null,
            )
            else -> throw IllegalStateException("unexpected session status during read: ${read.status}")
        }
        // The native read delivers RGBA rows; swap into BGRA when asked. The
        // swap covers exactly the delivered bytes.
        if (buffer.pixelFormat == PixelFormat.BGRA_8888) {
            val delivered = when (outcome) {
                is ImageDecodeSession.DriverOutcome.Rows -> outcome.count * buffer.rowStride
                ImageDecodeSession.DriverOutcome.Complete -> buffer.pixels.size
                is ImageDecodeSession.DriverOutcome.Partial -> outcome.decodedRows * buffer.rowStride
            }
            var i = 0
            while (i + 2 < delivered) {
                val red = buffer.pixels[i]
                buffer.pixels[i] = buffer.pixels[i + 2]
                buffer.pixels[i + 2] = red
                i += 4
            }
        }
        return outcome
    }

    override fun close() {
        session.close()
    }

    private fun configureFor(frame: Int) {
        if (configuredFrame == frame) return
        val crop = options.crop
        val status = session.configure(
            Output(
                frame = frame,
                maxWidth = options.outputSize?.width ?: 0,
                maxHeight = options.outputSize?.height ?: 0,
                premultiplied = if (options.alphaMode == AlphaMode.PREMULTIPLIED) 1 else 0,
                cropX = crop?.left ?: 0,
                cropY = crop?.top ?: 0,
                cropWidth = crop?.width ?: 0,
                cropHeight = crop?.height ?: 0,
            ),
        )
        configuredFrame = frame
        if (status != Status.Success) {
            throw IllegalArgumentException("the decode options were rejected by the session: $status")
        }
    }
}
