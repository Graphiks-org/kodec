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
 * carry a target or a crop, or a SAMPLED engine (the row-skip plan's engines
 * carry `sampleSize` themselves): `producedSize(frame)` answers the produced
 * size per frame (the ICO per-entry geometries scale at their own divisor), and
 * the reads deliver the produced geometry — the exact-sizing discipline of the
 * native path, mirrored.
 *
 * Delivery: the engine's SPI read protocol is followed exactly (rows while
 * progress, the final call answering `Done` with its last rows, a settled
 * verdict lifting the decoded rows to their positions). BGRA buffers are
 * channel-swapped over exactly the range this call wrote (the R↔B swap is an
 * involution, same as the native driver's staging swap).
 *
 * Partial frames (`IncompletePolicy.ACCEPT_PARTIAL`): a truncated or corrupt
 * frame settles `Partial(decodedRows, TRUNCATED/CORRUPT)` with the rows the
 * engine reports as decoded truth. The tail bytes beyond the reported decoded
 * rows are NOT part of the contract: engines that zero-fill their lift write
 * them as transparent zeros; WBMP and the resampled wrapper leave the caller's
 * bytes in place. The BGRA channel swap covers the written rows only.
 *
 * **Re-delivery** (design §6.2 « y compris en arrière ou deux fois », the
 * native driver's M1/M2 semantics mirrored): every terminal outcome disarms the
 * frame; the next `readRows` of that frame re-arms it (`engine.restart` — the
 * engines re-deliver byte-identically and re-settle truthfully after a
 * restart, T4-B5, so a failed frame's decoded count comes back without a
 * separate memory). `restart(frame)` re-arms directly.
 */
@OptIn(ExperimentalKodecApi::class)
internal class EngineSessionDriver(
    private val engine: ImageEngine,
    private val options: DecodeOptions,
) : ImageDecodeSession.SessionDriver {

    private var delivered = 0
    private var configuredFrame = -1

    /** The current frame is re-armed and mid-delivery (B1: disarmed by every terminal). */
    private var armed = false

    override fun outputSize(frame: Int): ImageSize = engine.producedSize(frame)

    override fun readRows(buffer: ImageBuffer, frame: Int): ImageDecodeSession.DriverOutcome {
        if (frame != configuredFrame) {
            configuredFrame = frame
            delivered = 0
            armed = false
        }
        if (!armed) {
            // B1: a terminal verdict latched the engine (Done/IncompleteInput
            // repeat with rows = 0 until restart) — re-arm so every read of the
            // frame re-delivers byte-identically, and a failed frame re-settles
            // with its truthful decoded count (the engines re-settle after a
            // restart, T4-B5).
            engine.restart(frame)
            delivered = 0
            armed = true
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
                    armed = false // B1: the next read of this frame re-arms and re-delivers
                    return ImageDecodeSession.DriverOutcome.Complete
                }
                EngineStatus.IncompleteInput -> {
                    swapRange(buffer, before, swapBound(buffer, before, written))
                    armed = false // the re-read re-settles with the truthful decoded count
                    return ImageDecodeSession.DriverOutcome.Partial(written.coerceIn(0, total), DecodeError.TRUNCATED)
                }
                EngineStatus.InvalidInput -> {
                    swapRange(buffer, before, swapBound(buffer, before, written))
                    armed = false
                    return ImageDecodeSession.DriverOutcome.Partial(written.coerceIn(0, total), DecodeError.CORRUPT)
                }
                EngineStatus.Unsupported -> throw ImageDecodingException(
                    DecodeError.UNSUPPORTED_FEATURE,
                    "the image uses a feature kodec does not support (for example an ICO entry " +
                        "carrying an RLE-compressed DIB)",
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
        engine.restart(frame)
        if (frame == configuredFrame) {
            delivered = 0
            armed = true // the restart re-armed the engine: the next read delivers from row 0
        }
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

    /**
     * The swap bound for a settled frame: engines that zero-fill their whole
     * lift wrote every remaining row (swap to `total`); WBMP and the resampled
     * wrapper leave the tail untouched (swap only the rows this call wrote —
     * reported as the decoded count for a lift, the staged rows for the
     * wrapper's prefix rule).
     */
    private fun swapBound(buffer: ImageBuffer, before: Int, reportedRows: Int): Int =
        if (engine.zeroFillsTailOnSettle) buffer.size.height else (before + reportedRows).coerceAtMost(buffer.size.height)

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
