package org.graphiks.kodec.internal.jvm

import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ColorProfile
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageSize
import org.graphiks.kodec.internal.engines.EmbeddedPngDecoder
import org.graphiks.kodec.internal.engines.EngineOpen
import org.graphiks.kodec.internal.engines.EngineRead
import org.graphiks.kodec.internal.engines.EngineStatus
import org.graphiks.kodec.internal.engines.ImageEngine
import org.graphiks.kodec.internal.engines.Resampler
import kotlin.time.Duration

/**
 * The real [EmbeddedPngDecoder]: a PNG-typed ICO entry decodes above the SAME
 * native session route a top-level PNG streams through (KodecSession over
 * libkodec's PNG backend) — the K2 round retiring the inherited decode gap.
 *
 * The entry's window bytes arrive whole (the ICO engine buffers them), so the
 * session runs in its whole-input regime: everything pushed, EOF signalled, the
 * info polled — exactly [PublicSessionAdapter]'s WebP drive. The configured
 * output is the identity (no scale, no crop) with straight alpha
 * (`premultiplied = 0`): the ICO surface delivers unpremultiplied rows and the
 * resampler works from those.
 *
 * Verdict mapping (the K2 pin, native → `EngineStatus`): a truncated stream is
 * NOT a refusal — its Ready engine settles `IncompleteInput` with the decoded
 * rows; `ErrorInInput`/`InvalidInput`/`Corrupt` → `InvalidInput`;
 * `Unsupported`/`Unimplemented` → `Unsupported`; `Limit` → `Limit`;
 * `OutOfMemory` → `OutOfMemory` (transient by contract).
 */
internal object NativeEmbeddedPngDecoder : EmbeddedPngDecoder {

    override fun open(png: ByteArray, target: ImageSize?): EngineOpen {
        val session = try {
            KodecSession.open()
        } catch (error: IllegalStateException) {
            // `KodecSession.open` throws exactly this when `kdc_decoder_new`
            // returned NULL — an allocation refusal, transient by contract
            // (kodec.h): the mapped refusal, the retry frees and re-decodes.
            return EngineOpen.Refused(
                EngineStatus.OutOfMemory,
                "the embedded PNG session refused to start (${error.message})",
            )
        }
        try {
            // The window is whole: one push (any chunking, kodec.h), then the
            // headers. The SAMPLED factor must transmit BEFORE end of stream
            // (the row-skip plan): a PNG session that settles at EOF arms its
            // canvas at the identity, and a changed factor then refuses (the
            // task-2 ruling) — so the drive polls first and signals EOF only
            // when the headers need it, leaving the live session un-armed for
            // the sampled configure whenever the headers settle on their own.
            if (session.push(png) == Status.OutOfMemory) {
                return refused(session, EngineStatus.OutOfMemory, "the session refused the embedded PNG payload")
            }
            var info = session.info()
            var settledAtEof = false
            if (info.status == Status.NeedInput) {
                // The headers never settled on the pushed bytes (a window cut
                // before the IDAT header): end of stream decides (the v1
                // shape — the truncated truth maps below).
                session.eof()
                settledAtEof = true
                info = session.info()
            }
            if (info.status != Status.Success) {
                return refused(
                    session,
                    when (info.status) {
                        Status.IncompleteInput -> EngineStatus.IncompleteInput
                        Status.InvalidInput, Status.ErrorInInput, Status.Corrupt -> EngineStatus.InvalidInput
                        Status.Unsupported, Status.Unimplemented -> EngineStatus.Unsupported
                        Status.Limit -> EngineStatus.Limit
                        Status.OutOfMemory -> EngineStatus.OutOfMemory
                        else -> EngineStatus.Internal
                    },
                    "the embedded PNG payload did not open (${info.status})",
                )
            }
            val kdc = requireNotNull(info.value) { "the embedded PNG opened without a payload" }
            // The sampled intent (the row-skip plan): the divisor from the
            // embedded PNG's OWN IHDR truth — the same walk, transmitted as
            // the native `sample_size` (0/1 = the identity configure).
            val sampleSize = target?.let {
                Resampler.computeSampleSize(kdc.width, kdc.height, it.width, it.height)
            } ?: 0
            if (settledAtEof && sampleSize >= 2) {
                // The canvas armed at the identity while the headers settled:
                // a sampled factor cannot transmit (the task-2 ruling — the
                // truthful unsupported-feature refusal, nothing written).
                return refused(
                    session,
                    EngineStatus.Unsupported,
                    "the embedded PNG payload settles only at end of stream: the sampled factor " +
                        "($sampleSize) cannot transmit over the armed identity",
                )
            }
            val configured = session.configure(Output(premultiplied = 0, sampleSize = sampleSize))
            if (configured != Status.Success) {
                return refused(
                    session,
                    when (configured) {
                        Status.Limit -> EngineStatus.Limit
                        Status.OutOfMemory -> EngineStatus.OutOfMemory
                        Status.Unimplemented, Status.Unsupported -> EngineStatus.Unsupported
                        else -> EngineStatus.Internal
                    },
                    "the embedded PNG payload did not configure ($configured)",
                )
            }
            if (!settledAtEof) {
                // The live session took the factor (the canvas arms at it when
                // end of stream lands); a truncated payload settles its reads
                // with the truthful decoded count, exactly the v1 shape.
                session.eof()
            }
            return EngineOpen.Ready(NativeEmbeddedPngEngine(session, kdc.width, kdc.height, sampleSize))
        } catch (error: Throwable) {
            session.close()
            throw error
        }
    }

    /** Closes the session behind a refusal (the engine owns it only on Ready). */
    private fun refused(session: KodecSession, status: EngineStatus, detail: String): EngineOpen {
        session.close()
        return EngineOpen.Refused(status, detail)
    }

    /**
     * The entry's colour truth ([EmbeddedPngDecoder.probe]): [prefix] is the
     * entry's bytes through the IDAT header — the drive settles the header
     * verdict exactly there (the D6 point; the iCCP/sRGB chunks are complete
     * pre-IDAT), so no EOF is signalled and no pixel machinery arms. The
     * profile fields are the top-level route's own: `profileKind` 1 → `Srgb`,
     * 2 → `Icc` over `kdc_decoder_profile`'s bytes. Anything else — a verdict
     * that never settles READY, a transient allocation refusal, an absent
     * profile — answers `null` and the session answers `Untagged`; the decode
     * later surfaces its own truthful verdict regardless.
     */
    override fun probe(prefix: ByteArray): ColorProfile? {
        val session = try {
            KodecSession.open()
        } catch (error: IllegalStateException) {
            return null // the transient decoder allocation refusal: nothing declared
        }
        try {
            if (session.push(prefix) == Status.OutOfMemory) return null
            var info = session.info()
            var polls = 0
            while (info.status == Status.NeedInput && polls++ < 4) {
                info = session.info() // the poll drives the walk to the settled verdict
            }
            if (info.status != Status.Success) return null
            val kdc = info.value ?: return null
            return when (kdc.profileKind) {
                1 -> ColorProfile.Srgb
                2 -> {
                    val dst = ByteArray(kdc.profileSize)
                    val profile = session.profile(dst, capacity = kdc.profileSize)
                    if (profile.status != Status.Success) return null
                    val written = (profile.value ?: 0L).toInt()
                    if (written <= 0) return null
                    ColorProfile.Icc(dst.copyOf(written))
                }
                else -> null
            }
        } catch (_: Throwable) {
            return null // a probe never influences the decode's own verdict
        } finally {
            session.close()
        }
    }
}

/**
 * The single-frame engine over the embedded PNG's session — the same row surface
 * `BmpEngine.openEmbeddedDib`'s product exposes (the ICO engine consumes both
 * identically): `width`/`height` = the embedded image's truth, `read` streaming
 * 32-bit straight-alpha rows with [EngineStatus.Rows] progress and the final
 * [EngineStatus.Done], settled verdicts carrying the DECODED-row count, terminal
 * verdicts repeating `rows = 0` until [restart] (a successful configure re-arms
 * the native read, kodec.h).
 */
internal class NativeEmbeddedPngEngine(
    private val session: KodecSession,
    width: Int,
    height: Int,
    /**
     * The transmitted `sample_size` (the row-skip plan; 0/1 = the identity):
     * the engine's rows are the native sampled grid, `producedSize` answers
     * the walk's rounded size of the encoded truth — the ICO engine consumes
     * the produced geometry exactly like a sampled DIB entry's.
     */
    private val sampleSize: Int = 0,
) : ImageEngine {

    override val format: ImageFormat = ImageFormat.PNG
    override val alphaMode: AlphaMode = AlphaMode.UNPREMULTIPLIED
    override val width: Int = width
    override val height: Int = height

    override fun producedSize(frame: Int): ImageSize =
        Resampler.sampledSize(width, height, maxOf(sampleSize, 1)).let { ImageSize(it.first, it.second) }

    private var cursor = 0
    private var latch: EngineStatus? = null

    override fun read(frame: Int, dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead {
        latch?.let { return EngineRead(it, 0) } // terminal repeat: rows = 0
        if (frame != 0) return EngineRead(EngineStatus.InvalidArgument, 0)
        if (maxRows < 1) return EngineRead(EngineStatus.InvalidArgument, 0)
        val read = session.read(dst, offset = offset + cursor * stride, stride = stride, maxRows = maxRows)
        return when (read.status) {
            // The wrapper's decode mapping (KodecSession.mapDecode, the corpus's
            // own): FRAME_DONE arrives as Success, TRUNCATED as IncompleteInput,
            // CORRUPT as ErrorInInput (PNG) / InvalidInput.
            Status.Success -> {
                val n = read.value ?: 0
                cursor += n
                latch = EngineStatus.Done
                EngineRead(EngineStatus.Done, n)
            }
            Status.Rows -> {
                val n = read.value ?: 0
                cursor += n
                EngineRead(EngineStatus.Rows, n)
            }
            Status.IncompleteInput -> {
                val n = read.value ?: 0
                cursor += n
                latch = EngineStatus.IncompleteInput
                EngineRead(EngineStatus.IncompleteInput, n) // a top-down source: the rows are a top prefix
            }
            Status.InvalidInput, Status.ErrorInInput, Status.Corrupt -> {
                latch = EngineStatus.InvalidInput
                EngineRead(EngineStatus.InvalidInput, read.value ?: 0)
            }
            Status.Limit -> {
                latch = EngineStatus.Limit
                EngineRead(EngineStatus.Limit, 0)
            }
            Status.OutOfMemory -> EngineRead(EngineStatus.OutOfMemory, 0)
            Status.NeedInput -> throw IllegalStateException("the embedded PNG session asks for input after end of stream")
            else -> {
                latch = EngineStatus.Internal
                EngineRead(EngineStatus.Internal, 0)
            }
        }
    }

    override fun restart(frame: Int) {
        // A fresh read sequence re-arms the native read (the configure re-arm of
        // kodec.h): the delivery cursor returns to row 0, a latched verdict clears.
        // The transmitted sample_size rides along (the same geometry re-arms).
        val status = session.configure(Output(premultiplied = 0, sampleSize = sampleSize))
        check(status == Status.Success) { "the embedded PNG session did not re-arm ($status)" }
        cursor = 0
        latch = null
    }

    override fun frameSize(frame: Int): ImageSize = ImageSize(width, height)

    override fun frameDuration(frame: Int): Duration = Duration.ZERO

    override fun close() {
        session.close()
    }
}
