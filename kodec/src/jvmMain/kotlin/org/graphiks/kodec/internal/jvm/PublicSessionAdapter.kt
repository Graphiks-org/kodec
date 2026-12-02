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
import org.graphiks.kodec.ImageBuffer
import org.graphiks.kodec.ImageDecodeSession
import org.graphiks.kodec.ImageDecodingException
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageInfo
import org.graphiks.kodec.ImageSize
import org.graphiks.kodec.IntRect
import org.graphiks.kodec.Disposal
import org.graphiks.kodec.FrameInfo
import org.graphiks.kodec.PixelFormat

/**
 * The JVM bridge between the public decode pipeline and the internal
 * `KodecSession`.
 *
 * **Chunking**: 64 KiB chunks read from the caller's [RawSource] through a
 * scratch [kotlinx.io.Buffer] into one reusable array, then pushed with
 * offsets. The source is NEVER closed; its I/O errors propagate unwrapped.
 *
 * **D6 open phases**: chunks are pushed and `kdc_info` polled after every
 * push. JPEG settles at SOS and PNG at the first IDAT — both before end of
 * stream, where [open] STOPS: the session stays un-EOF'd and the remaining
 * stream is pushed lazily by the reads (row streaming per D6). WebP settles
 * only at EOF (everything pushed, then eof) — its reads are whole-input.
 * probe() stops at the first READY info like a JPEG/PNG open, and never
 * signals EOF: signalling it would arm the pixel canvas, which a
 * headers-only call must not do.
 */
internal object PublicSessionAdapter {

    private const val CHUNK = 64 * 1024

    /** The header state after the chunk loop, including the driver's continuation state. */
    private class Headers(
        val ready: Boolean,
        val native: KdcInfo?,
        val status: Status,
        val eofReached: Boolean,
        val chunk: ByteArray,
        val scratch: Buffer,
        val sniffed: Boolean,
    )

    internal fun probe(source: RawSource): ImageInfo {
        val session = KodecSession.open()
        try {
            val headers = driveToHeaders(session, source)
            if (!headers.ready) throw openFailure(headers.status)
            val native = requireNotNull(headers.native) { "READY headers without a payload" }
            val info = extractInfo(session, native)
            session.close()
            return info
        } finally {
            session.close()
        }
    }

    internal fun open(source: RawSource, options: DecodeOptions): ImageDecodeSession {
        val session = KodecSession.open()
        var driver: JvmDecodeDriver? = null
        try {
            val headers = driveToHeaders(session, source)
            if (!headers.ready) throw openFailure(headers.status)
            val native = requireNotNull(headers.native) { "READY headers without a payload" }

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
            // End-of-stream sessions carry their frame layout from the native
            // frame table; a streaming session (JPEG/PNG, EOF not yet
            // signalled) reports frameCount = 1 pre-EOF, and the native
            // synthesizes the identical single frame at EOF
            // (kdc_api.cpp:573-575) — build it here so the surface matches.
            val frames = if (headers.eofReached) {
                nativeFrames(session, native)
            } else {
                listOf(
                    FrameInfo(
                        index = 0,
                        duration = 0.milliseconds,
                        bounds = IntRect(0, 0, native.width, native.height),
                        disposal = Disposal.NONE,
                        blend = Blend.SOURCE,
                        requiredFrame = null,
                    ),
                )
            }
            val streaming = !headers.eofReached
            driver = JvmDecodeDriver(
                session, source, options, streaming, info.format,
                headers.chunk, headers.scratch, headers.sniffed, headers.eofReached,
            )
            return ImageDecodeSession(info, frames, native.repetition, options, driver)
        } finally {
            if (driver == null) session.close()
        }
    }

    /**
     * Pushes chunks until a definitive verdict settles (any info status other
     * than `NeedInput`; `OutOfMemory` is transient and keeps the loop alive
     * per kodec.h) — the first READY info, or a settled failure at end of
     * stream. A short read from the source is legal and the magic sniff
     * accumulates across pushes, so a source that hands out 1 byte at a time
     * is identified exactly like a whole-file one. A stream that ends before
     * any recognizable format is handed to the native session, whose verdict
     * (truncated or corrupt) names the failure.
     *
     * Signals EOF only when the source drained; a READY stop leaves the
     * session un-EOF'd for streaming reads (and keeps the pixel canvas
     * unarmed on the probe path).
     */
    private fun driveToHeaders(session: KodecSession, source: RawSource): Headers {
        val chunk = ByteArray(CHUNK)
        val scratch = Buffer()
        var sniffed = false
        var eof = false
        var verdict = Status.NeedInput
        var native: KdcInfo? = null
        while (!eof) {
            val read = source.readAtMostTo(scratch, CHUNK.toLong())
            if (read <= 0L) {
                eof = true
                break
            }
            val count = read.toInt()
            scratch.readAtMostTo(chunk, 0, count)
            if (!sniffed) {
                // The sniff runs as soon as bytes are available; a short read
                // is fine — not-yet-decodable formats are identified by their
                // complete magic, anything else (native or unrecognized) is
                // handed to the native session, whose verdict names the
                // failure truthfully.
                sniffed = true
                val label = nonNativeLabel(chunk, count)
                if (label != null) {
                    throw ImageDecodingException(DecodeError.UNSUPPORTED_FORMAT, "$label; not yet decodable", null)
                }
            }
            val pushed = session.push(chunk, 0, count)
            if (pushed == Status.OutOfMemory) {
                throw ImageDecodingException(
                    DecodeError.OUT_OF_MEMORY,
                    "the session refused the next chunk; the attempt may be retried",
                    null,
                )
            }
            if (pushed != Status.NeedInput) {
                verdict = pushed
                break // a definitive verdict surfaced through the push
            }
            val polled = session.info()
            verdict = polled.status
            if (verdict == Status.Success) native = polled.value
            if (verdict != Status.NeedInput && verdict != Status.OutOfMemory) break // settled
        }
        if (verdict == Status.NeedInput && eof) {
            session.eof()
            val polled = session.info()
            verdict = polled.status
            if (verdict == Status.Success) native = polled.value
        }
        return Headers(
            ready = verdict == Status.Success,
            native = native,
            status = verdict,
            eofReached = eof,
            chunk = chunk,
            scratch = scratch,
            sniffed = sniffed,
        )
    }

    /** The not-yet-decodable formats, identified by their complete magic. */
    private fun nonNativeLabel(chunk: ByteArray, count: Int): String? = when {
        count >= 3 && chunk[0] == 'G'.code.toByte() && chunk[1] == 'I'.code.toByte() && chunk[2] == 'F'.code.toByte() ->
            "GIF is not decodable yet"
        count >= 2 && chunk[0] == 'B'.code.toByte() && chunk[1] == 'M'.code.toByte() ->
            "BMP is not decodable yet"
        count >= 4 && chunk[0] == 0.toByte() && chunk[1] == 0.toByte() &&
            chunk[2] == 1.toByte() && chunk[3] == 0.toByte() -> "ICO is not decodable yet"
        count >= 2 && chunk[0] == 0.toByte() && chunk[1] == 0.toByte() -> "WBMP is not decodable yet"
        else -> null
    }

    /** The open failure of a settled, non-READY header state, as a named exception. */
    private fun openFailure(status: Status): ImageDecodingException {
        val reason = when (status) {
            Status.IncompleteInput, Status.NeedInput -> DecodeError.TRUNCATED
            Status.InvalidInput, Status.ErrorInInput, Status.Corrupt -> DecodeError.CORRUPT
            Status.Unimplemented, Status.Unsupported -> DecodeError.UNSUPPORTED_FEATURE
            Status.Limit -> DecodeError.LIMIT_EXCEEDED
            Status.OutOfMemory -> DecodeError.OUT_OF_MEMORY
            else -> DecodeError.INTERNAL
        }
        return ImageDecodingException(reason, "the headers did not open (reason: $reason)", null)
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

    /** The native frame table (end-of-stream sessions). */
    private fun nativeFrames(session: KodecSession, native: KdcInfo): List<FrameInfo> = buildList {
        for (index in 0 until native.frameCount) {
            val frame = session.frame(index)
            check(frame.status == Status.Success) { "frame $index did not open (reason: ${frame.status})" }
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

    private fun disposalOf(value: Int): Disposal = when (value) {
        1 -> Disposal.TO_BACKGROUND
        2 -> Disposal.RESTORE_PREVIOUS
        else -> Disposal.NONE
    }

    private fun blendOf(value: Int): Blend = when (value) {
        1 -> Blend.OVER
        else -> Blend.SOURCE
    }
}

/**
 * The [ImageDecodeSession.SessionDriver] over the internal JVM session.
 *
 * **Streaming** (JPEG/PNG, EOF not yet signalled): reads drive the native
 * decoder and push more of the source on demand — `kdc_read` answers
 * `KDC_NEED_INPUT` when the engine needs input, the driver pushes the next
 * 64 KiB chunk (or signals EOF once the source drained) and reads again,
 * passing `offset = delivered * rowStride` and
 * `maxRows = height - delivered` so the native writes this call's rows at
 * the delivered position. **Whole-input** (WebP, or any session whose
 * verdict settled at end of stream): the source is fully consumed at open
 * and one read settles the frame.
 */
internal class JvmDecodeDriver internal constructor(
    private val session: KodecSession,
    private val source: RawSource,
    private val options: DecodeOptions,
    /** `true` when the source drained and EOF was signalled at open (WebP). */
    private val streaming: Boolean,
    private val format: ImageFormat,
    private var chunk: ByteArray,
    private var scratch: Buffer,
    private var sniffed: Boolean,
    private var eofReached: Boolean,
) : ImageDecodeSession.SessionDriver {

    private companion object {
        const val CHUNK = 64 * 1024
    }

    private var configuredFrame: Int? = null

    /** Rows already written into the caller's buffer for the configured frame. */
    private var delivered = 0

    override fun outputSize(frame: Int): ImageSize {
        configureFor(frame)
        val size = session.outputSize()
        check(size.status == Status.Success) { "outputSize failed (reason: ${size.status})" }
        val dims = requireNotNull(size.value) { "outputSize succeeded without a payload" }
        return ImageSize(dims.width, dims.height)
    }

    override fun readRows(buffer: ImageBuffer, frame: Int): ImageDecodeSession.DriverOutcome {
        configureFor(frame)
        val total = buffer.size.height
        while (true) {
            val read = session.read(
                buffer.pixels,
                offset = delivered * buffer.rowStride,
                stride = buffer.rowStride,
                maxRows = total - delivered,
            )
            when (read.status) {
                Status.NeedInput -> {
                    // The engine consumed everything buffered: push the next
                    // chunk, or signal EOF once the source drained (the next
                    // read settles the frame).
                    feed()
                }
                Status.Rows -> {
                    // Rows delivered and the input exhausted: hand the result
                    // back to the caller, who drives the next read (and the
                    // next chunk push) — the D6 interleave.
                    delivered += read.value ?: 0
                    swapDelivered(buffer, delivered)
                    return ImageDecodeSession.DriverOutcome.Rows(read.value ?: 0)
                }
                Status.Success -> {
                    delivered += read.value ?: 0
                    swapDelivered(buffer, delivered)
                    delivered = 0
                    return ImageDecodeSession.DriverOutcome.Complete
                }
                Status.IncompleteInput -> {
                    delivered += read.value ?: 0
                    swapDelivered(buffer, delivered)
                    val partial = delivered
                    delivered = 0
                    return ImageDecodeSession.DriverOutcome.Partial(partial, DecodeError.TRUNCATED)
                }
                Status.ErrorInInput, Status.InvalidInput -> {
                    delivered += read.value ?: 0
                    swapDelivered(buffer, delivered)
                    val partial = delivered
                    delivered = 0
                    return ImageDecodeSession.DriverOutcome.Partial(partial, DecodeError.CORRUPT)
                }
                Status.Unsupported -> throw ImageDecodingException(
                    DecodeError.UNSUPPORTED_FEATURE,
                    "the image uses a feature kodec does not support (for example CMYK)",
                    null,
                )
                Status.Limit -> throw ImageDecodingException(
                    DecodeError.LIMIT_EXCEEDED,
                    "the encoded dimensions exceed the engine's geometry guard",
                    null,
                )
                Status.OutOfMemory -> throw ImageDecodingException(
                    DecodeError.OUT_OF_MEMORY,
                    "the decode ran out of memory; the attempt may be retried",
                    null,
                )
                Status.Internal -> throw ImageDecodingException(
                    DecodeError.INTERNAL,
                    "the native session reported an internal failure",
                    null,
                )
                else -> throw IllegalStateException("unexpected session status during read: ${read.status}")
            }
        }
    }

    override fun close() {
        session.close()
    }

    /**
     * Pushes the next chunk of the source, signalling EOF once it drained.
     * Returns `false` when nothing more can be pushed. An `OutOfMemory`
     * refusal throws the named exception; any definitive verdict that
     * surfaces through the push is left for the next read to report.
     */
    private fun feed(): Boolean {
        if (eofReached) return false
        val read = source.readAtMostTo(scratch, CHUNK.toLong())
        if (read <= 0L) {
            eofReached = true
            session.eof()
            return false
        }
        val count = read.toInt()
        scratch.readAtMostTo(chunk, 0, count)
        val pushed = session.push(chunk, 0, count)
        if (pushed == Status.OutOfMemory) {
            throw ImageDecodingException(
                DecodeError.OUT_OF_MEMORY,
                "the session refused the next chunk; the attempt may be retried",
                null,
            )
        }
        return true
    }

    /**
     * Channel-swaps the bytes the native wrote, in place, when the target is
     * BGRA. On a settled failure PNG and JPEG write the WHOLE frame (partial
     * rows and zero fill), so the swap covers the whole buffer; WebP delivers
     * only its own completed rows, so the swap covers exactly [rows] rows.
     */
    private fun swapDelivered(buffer: ImageBuffer, deliveredRows: Int) {
        if (buffer.pixelFormat != PixelFormat.BGRA_8888) return
        val bytes = when (format) {
            ImageFormat.WEBP -> deliveredRows * buffer.rowStride
            else -> buffer.pixels.size
        }
        var i = 0
        while (i + 2 < bytes) {
            val red = buffer.pixels[i]
            buffer.pixels[i] = buffer.pixels[i + 2]
            buffer.pixels[i + 2] = red
            i += 4
        }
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
        if (status == Status.Success) {
            configuredFrame = frame
            delivered = 0
            return
        }
        throw when (status) {
            Status.InvalidArgument ->
                IllegalArgumentException("the decode options were rejected by the session (reason: invalid argument)")
            Status.Unimplemented, Status.Unsupported -> ImageDecodingException(
                DecodeError.UNSUPPORTED_FEATURE,
                "the format does not support the requested options (reason: unsupported feature)",
                null,
            )
            Status.Limit -> ImageDecodingException(
                DecodeError.LIMIT_EXCEEDED,
                "the requested options exceed a limit (reason: limit exceeded)",
                null,
            )
            Status.OutOfMemory -> ImageDecodingException(
                DecodeError.OUT_OF_MEMORY,
                "configuring the decode ran out of memory; the attempt may be retried",
                null,
            )
            Status.Internal -> ImageDecodingException(
                DecodeError.INTERNAL,
                "configuring the decode hit an internal failure",
                null,
            )
            else -> ImageDecodingException(
                DecodeError.CORRUPT,
                "configuring the decode failed (reason: corrupt input)",
                null,
            )
        }
    }
}
