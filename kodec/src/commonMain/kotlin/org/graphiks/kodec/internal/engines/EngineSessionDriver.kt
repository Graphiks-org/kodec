package org.graphiks.kodec.internal.engines

import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ExperimentalKodecApi
import org.graphiks.kodec.DecodeError
import org.graphiks.kodec.DecodeOptions
import org.graphiks.kodec.ImageBuffer
import org.graphiks.kodec.ImageDecodeSession
import org.graphiks.kodec.ImageDecodingException
import org.graphiks.kodec.ImageSize
import org.graphiks.kodec.PixelFormat

/**
 * The [ImageDecodeSession.SessionDriver] over a pure-Kotlin engine (design §6.7's
 * routing: the same public surface the native session serves, delivered by the
 * engine + resampler instead of libkodec).
 *
 * The engine handed in is the RESAMPLED view ([maybeResampled]) when the options
 * carry a target or a crop: `frameSize(frame)` then answers the produced size per
 * frame (the ICO per-entry geometries scale at their own N/8 fraction), and the
 * reads deliver the option's geometry — the exact-sizing discipline of the native
 * path, mirrored.
 *
 * Delivery: the engine's SPI read protocol is followed exactly (rows while
 * progress, the final call answering `Done` with its last rows, a settled
 * verdict lifting the decoded rows to their positions). BGRA buffers are
 * channel-swapped over exactly the range this call wrote (the R↔B swap is an
 * involution, same as the native driver's staging swap).
 *
 * Partial frames (`IncompletePolicy.ACCEPT_PARTIAL`): a truncated or corrupt
 * frame settles `Partial(decodedRows, TRUNCATED/CORRUPT)` with the rows the
 * engine reports as decoded truth. Unlike the native path, the Kotlin engines
 * do NOT zero-fill the undelivered tail of the caller's buffer — only the rows
 * the engine actually derived are written (the tail keeps the caller's bytes),
 * except ICO's per-entry lift, which zero-fills its own remainder.
 */
@OptIn(ExperimentalKodecApi::class)
internal class EngineSessionDriver(
    private val engine: ImageEngine,
    private val options: DecodeOptions,
) : ImageDecodeSession.SessionDriver {

    private var delivered = 0
    private var configuredFrame = -1

    override fun outputSize(frame: Int): ImageSize {
        configuredFrame = frame
        delivered = 0
        return engine.frameSize(frame)
    }

    override fun readRows(buffer: ImageBuffer, frame: Int): ImageDecodeSession.DriverOutcome {
        if (frame != configuredFrame) {
            configuredFrame = frame
            delivered = 0
        }
        val total = buffer.size.height
        val stride = buffer.rowStride
        while (true) {
            val before = delivered
            // The engines answer `Done` with their final delivery, so maxRows
            // stays positive until the frame settles; a 0-row Rows answer would
            // be a protocol stall (never produced).
            val read = engine.read(frame, buffer.pixels, before * stride, stride, total - before)
            val written = read.rows ?: 0
            when (read.status) {
                EngineStatus.Rows -> {
                    if (written <= 0) {
                        throw IllegalStateException("the engine stalled: Rows with $written row(s) written")
                    }
                    delivered += written
                    swapRange(buffer, before, delivered)
                    return ImageDecodeSession.DriverOutcome.Rows(written)
                }
                EngineStatus.Done -> {
                    swapRange(buffer, before, before + written)
                    delivered += written
                    return ImageDecodeSession.DriverOutcome.Complete
                }
                EngineStatus.IncompleteInput -> {
                    swapRange(buffer, before, total)
                    return ImageDecodeSession.DriverOutcome.Partial(written.coerceIn(0, total), DecodeError.TRUNCATED)
                }
                EngineStatus.InvalidInput -> {
                    swapRange(buffer, before, total)
                    return ImageDecodeSession.DriverOutcome.Partial(written.coerceIn(0, total), DecodeError.CORRUPT)
                }
                EngineStatus.Unsupported -> throw ImageDecodingException(
                    DecodeError.UNSUPPORTED_FEATURE,
                    "the image uses a feature kodec does not support (for example an ICO entry " +
                        "carrying an embedded PNG image)",
                    null,
                )
                EngineStatus.Limit -> throw ImageDecodingException(
                    DecodeError.LIMIT_EXCEEDED,
                    "the encoded dimensions exceed the engine's geometry guard",
                    null,
                )
                EngineStatus.OutOfMemory -> throw ImageDecodingException(
                    DecodeError.OUT_OF_MEMORY,
                    "the decode ran out of memory; the attempt may be retried",
                    null,
                )
                else -> throw IllegalStateException("unexpected engine status during read: ${read.status}")
            }
        }
    }

    override fun restart(frame: Int) {
        if (frame == configuredFrame) {
            delivered = 0
        }
        engine.restart(frame)
    }

    /**
     * Unreachable through the public session: `readRawPlanes` gates on the JPEG
     * format before the driver is consulted, and the pure-Kotlin formats carry
     * no raw YUV planes.
     */
    override fun readRawPlanes(frame: Int): org.graphiks.kodec.YuvPlanes =
        throw IllegalStateException("the raw YUV planes are a JPEG-only surface")

    override fun close() {
        engine.close()
    }

    /** The BGRA channel swap over the delivered range (R↔B, an involution). */
    private fun swapRange(buffer: ImageBuffer, fromRow: Int, untilRow: Int) {
        if (buffer.pixelFormat != PixelFormat.BGRA_8888) return
        var i = fromRow * buffer.rowStride
        val end = untilRow * buffer.rowStride
        while (i + 2 < end) {
            val red = buffer.pixels[i]
            buffer.pixels[i] = buffer.pixels[i + 2]
            buffer.pixels[i + 2] = red
            i += 4
        }
    }
}
