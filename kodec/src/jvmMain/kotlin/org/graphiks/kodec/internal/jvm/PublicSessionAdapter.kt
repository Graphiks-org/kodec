package org.graphiks.kodec.internal.jvm

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlinx.io.readByteArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.Blend
import org.graphiks.kodec.ChromaSubsampling
import org.graphiks.kodec.ExperimentalKodecApi
import org.graphiks.kodec.YuvPlanes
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
import org.graphiks.kodec.internal.engines.BmpEngine
import org.graphiks.kodec.internal.engines.EngineOpen
import org.graphiks.kodec.internal.engines.EngineSessionDriver
import org.graphiks.kodec.internal.engines.EngineStatus
import org.graphiks.kodec.internal.engines.GifEngine
import org.graphiks.kodec.internal.engines.IcoEngine
import org.graphiks.kodec.internal.engines.SampledDelivery
import org.graphiks.kodec.internal.engines.SampledRoute
import org.graphiks.kodec.internal.engines.WbmpEngine
import org.graphiks.kodec.internal.engines.maybeResampled
import org.graphiks.kodec.internal.engines.maybeSampled

/**
 * Moves exactly [count] bytes from [scratch] into [chunk] and returns how
 * many moved (less only when the scratch drained early). kotlinx-io moves
 * AT MOST ONE SEGMENT (8 192 bytes) per `readAtMostTo` call and silently
 * returns — the caller MUST loop on the return value; pushing the requested
 * count instead of the moved one pushes stale bytes and strands the rest of
 * the stream in the scratch (T4 review B1).
 */
private fun drainScratch(scratch: Buffer, chunk: ByteArray, count: Int): Int {
    var moved = 0
    while (moved < count) {
        val n = scratch.readAtMostTo(chunk, moved, count) // startIndex=moved, endIndex=count
        if (n <= 0L) break
        moved += n.toInt()
    }
    return moved
}

/**
 * The JVM bridge between the public decode pipeline and the internal
 * `KodecSession` — or, since the T7 flip, the pure-Kotlin engines: the magic
 * sniff routes GIF/BMP/ICO/WBMP to the engine path (whole-input) and every
 * other stream to the native session below.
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

    /**
     * The bytes the format sniff accumulates before the verdict: the longest
     * magic any format identifies by (WebP: `RIFF` size `WEBP` spans 12).
     */
    private const val SNIFF_BYTES = 12

    /** The in-memory open budget for a routed image (the engine route reads whole). */
    private const val MAX_ENGINE_OPEN_BYTES = 1L shl 30

    /** The decoded-canvas budget at open, mirroring GIF/ICO's 256 MiB plane guard. */
    private const val MAX_ENGINE_PLANE_BYTES = 256L * 1024 * 1024

    /** The header state after the chunk loop, including the driver's continuation state. */
    private class Headers(
        val ready: Boolean,
        val native: KdcInfo?,
        val status: Status,
        val eofReached: Boolean,
        val chunk: ByteArray,
        val scratch: Buffer,
    )

    internal fun probe(source: RawSource): ImageInfo {
        val head = Buffer()
        val engine = engineRoute(source, head)
        if (engine != null) {
            val (format, engineSource) = engine
            when (val opened = openEngine(format, engineSource)) {
                is EngineOpen.Ready -> opened.engine.use { it ->
                    return ImageInfo(
                        format = format,
                        size = ImageSize(it.width, it.height),
                        alphaMode = it.alphaMode,
                        colorProfile = ColorProfile.Untagged,
                        orientation = ExifOrientation.NORMAL,
                        frameCount = it.frameCount,
                    )
                }
                is EngineOpen.Refused -> throw engineOpenFailure(opened.status, opened.detail)
            }
        }
        val session = KodecSession.open()
        try {
            val headers = driveToHeaders(session, source, head)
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
        val head = Buffer()
        val engine = engineRoute(source, head)
        if (engine != null) {
            val (format, engineSource) = engine
            return openEngineSession(format, engineSource, options)
        }
        val session = KodecSession.open()
        var driver: JvmDecodeDriver? = null
        try {
            val headers = driveToHeaders(session, source, head)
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
                // The streaming session's single frame. The native frame table
                // is end-of-stream-gated — with ONE headers-known exception
                // (the C2 fill): an animated PNG whose default image is frame
                // 0 answers its pre-IDAT fcTL at the headers, the declared
                // duration included. A static image has no table row (the
                // poll answers NEED_INPUT) and keeps the synthesized 0 — no
                // declaration, no duration.
                val declared = session.frame(0).takeIf { it.status == Status.Success }?.value
                listOf(
                    FrameInfo(
                        index = 0,
                        duration = (declared?.durationMs ?: 0).milliseconds,
                        bounds = IntRect(0, 0, native.width, native.height),
                        disposal = Disposal.NONE,
                        blend = Blend.SOURCE,
                        requiredFrame = null,
                    ),
                )
            }
            val streaming = !headers.eofReached
            // The sampled intent resolves per format at open: the animated PNG
            // refuses here (the sampled composition has no geometry yet), WebP
            // answers null (the full decode — the format never samples), and
            // the JPEG/PNG routes carry the walk's decoded size and delivery.
            val sampled = options.targetSize?.let {
                SampledRoute.resolve(info.format, native.frameCount, info.size.width, info.size.height, it)
            }
            driver = JvmDecodeDriver(
                session, source, options, streaming,
                info.format, info.size, native.frameCount > 1,
                headers.chunk, headers.scratch, headers.eofReached,
                sampled,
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
    private fun driveToHeaders(session: KodecSession, source: RawSource, head: Buffer): Headers {
        val chunk = ByteArray(CHUNK)
        // The head already carries the sniff prefix (consumed before the route
        // decision); the native drive pushes it first and continues from the source.
        val scratch = head
        var eof = false
        var verdict = Status.NeedInput
        var native: KdcInfo? = null
        while (true) {
            // Before the FIRST move, accumulate at least SNIFF_BYTES — the
            // longest magic any format identifies by (WebP: RIFF size WEBP) —
            // or end of stream, so the format verdict never depends on how
            // the source chunks: a stream that hands out 1 byte per read is
            // identified exactly like a whole-file one.
            if (scratch.size == 0L) {
                // Refill for the next push.
                if (source.readAtMostTo(scratch, CHUNK.toLong()) <= 0L) {
                    eof = true
                    break
                }
            }
            val count = drainScratch(scratch, chunk, minOf(scratch.size, CHUNK.toLong()).toInt())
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
            if (verdict != Status.NeedInput && verdict != Status.OutOfMemory) {
                // An animated container (frameCount > 1 at the headers — the
                // acTL precedes IDAT, a D6 header fact) settles at END OF
                // STREAM: the frame layout is end-of-stream-gated (kodec.h),
                // and the public session's frames list reads the native
                // frame table. Draining here puts the animated PNG on the
                // whole-input path — exactly the animated-WebP regime — so
                // a session never reports a frame list it cannot read yet.
                if (verdict == Status.Success && native?.frameCount?.compareTo(1) == 1 && !eof) continue
                break
            }
        }
        if (verdict == Status.NeedInput && eof) {
            session.eof()
            val polled = session.info()
            verdict = polled.status
            if (verdict == Status.Success) native = polled.value
        } else if (eof && verdict == Status.Success) {
            // The animated drain above exhausted the source: signal EOF and
            // re-poll so `native` is the end-of-stream info (same fields —
            // D6 — but the frame table is now complete behind it).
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
        )
    }

    /**
     * The pure-Kotlin route: identifies the stream by its magic (GIF/BMP/ICO/
     * WBMP) and, on a match, consumes the COMPLETE source (the engines are
     * whole-input: GIF's frame table and NETSCAPE loop are only known at the
     * trailer, ICO's entries can lie anywhere in the body — design D6's
     * read-profile note) into one byte array handed to the engine. Returns null
     * for the native formats, leaving the sniffed prefix in [head] for the
     * native drive to replay.
     */
    private fun engineRoute(source: RawSource, head: Buffer): Pair<ImageFormat, Buffer>? {
        while (head.size < SNIFF_BYTES) {
            if (source.readAtMostTo(head, SNIFF_BYTES - head.size) <= 0L) break
        }
        val prefix = head.peek().readByteArray()
        val format = when {
            prefix.size >= 3 && prefix[0] == 'G'.code.toByte() && prefix[1] == 'I'.code.toByte() && prefix[2] == 'F'.code.toByte() -> ImageFormat.GIF
            prefix.size >= 2 && prefix[0] == 'B'.code.toByte() && prefix[1] == 'M'.code.toByte() -> ImageFormat.BMP
            prefix.size >= 4 && prefix[0] == 0.toByte() && prefix[1] == 0.toByte() &&
                prefix[2] == 1.toByte() && prefix[3] == 0.toByte() -> ImageFormat.ICO
            prefix.size >= 2 && prefix[0] == 0.toByte() && prefix[1] == 0.toByte() -> ImageFormat.WBMP
            else -> return null
        }
        // The whole stream, into the head buffer (n9: bounded BEFORE the copy the
        // engines make of it — never a raw OOM from a lying container).
        while (true) {
            if (head.size > MAX_ENGINE_OPEN_BYTES) {
                throw ImageDecodingException(DecodeError.LIMIT_EXCEEDED, "the image exceeds the in-memory open budget", null)
            }
            if (source.readAtMostTo(head, CHUNK.toLong()) <= 0L) break
        }
        if (head.size > MAX_ENGINE_OPEN_BYTES) {
            throw ImageDecodingException(DecodeError.LIMIT_EXCEEDED, "the image exceeds the in-memory open budget", null)
        }
        return format to head
    }

    /** Opens the pure-Kotlin engine for [bytes], mapping a refusal truthfully. */
    private fun openEngine(format: ImageFormat, source: RawSource): EngineOpen = when (format) {
        ImageFormat.GIF -> GifEngine.open(source, Buffer())
        ImageFormat.BMP -> BmpEngine.open(source, Buffer())
        // The K2 injection: PNG-typed ICO entries decode above the same native PNG
        // route a top-level PNG streams through (NativeEmbeddedPngDecoder).
        ImageFormat.ICO -> IcoEngine.open(source, Buffer(), NativeEmbeddedPngDecoder)
        ImageFormat.WBMP -> WbmpEngine.open(source, Buffer())
        else -> throw IllegalStateException("the engine route matched an unknown format: $format")
    }

    /** The engine refusal of an open, as a named public exception (the T3 mapping). */
    private fun engineOpenFailure(status: EngineStatus, detail: String): ImageDecodingException {
        val reason = when (status) {
            EngineStatus.IncompleteInput -> DecodeError.TRUNCATED
            EngineStatus.InvalidInput -> DecodeError.CORRUPT
            EngineStatus.Unsupported -> DecodeError.UNSUPPORTED_FEATURE
            EngineStatus.Limit -> DecodeError.LIMIT_EXCEEDED
            EngineStatus.OutOfMemory -> DecodeError.OUT_OF_MEMORY
            else -> DecodeError.INTERNAL
        }
        return ImageDecodingException(reason, "the headers did not open (reason: $reason): $detail", null)
    }

    /** The pure-Kotlin engine session: info/frames from the engine, the driver over the resampled view. */
    private fun openEngineSession(format: ImageFormat, source: RawSource, options: DecodeOptions): ImageDecodeSession {
        val opened = openEngine(format, source)
        val engine = when (opened) {
            is EngineOpen.Ready -> opened.engine
            is EngineOpen.Refused -> throw engineOpenFailure(opened.status, opened.detail)
        }
        try {
            // The public limits apply to the encoded dimensions, before any scale.
            if (engine.width > options.limits.maxWidth || engine.height > options.limits.maxHeight) {
                throw ImageDecodingException(
                    DecodeError.LIMIT_EXCEEDED,
                    "the encoded size ${engine.width}x${engine.height} exceeds the configured limits " +
                        "${options.limits.maxWidth}x${options.limits.maxHeight}",
                    null,
                )
            }
            // The open-time canvas budget, uniform across the engines (m6: BMP/WBMP
            // had only the per-axis 65 536 envelope — a huge declared canvas opened
            // and died at the caller's allocation; GIF/ICO refuse at open).
            val planeBytes = engine.width.toLong() * engine.height * 4L
            if (planeBytes > MAX_ENGINE_PLANE_BYTES) {
                throw ImageDecodingException(
                    DecodeError.LIMIT_EXCEEDED,
                    "the decoded canvas ${engine.width}x${engine.height} exceeds the open budget " +
                        "(MAX_ENGINE_PLANE_BYTES = ${MAX_ENGINE_PLANE_BYTES / (1L shl 20)} MiB)",
                    null,
                )
            }
            val info = ImageInfo(
                format = format,
                size = ImageSize(engine.width, engine.height),
                alphaMode = engine.alphaMode,
                // The engine's colour truth (the B5 fill): the embedded PNG
                // route carries the served entry's own chunks — the same
                // semantics the top-level route reports them with; the other
                // engines keep the `Untagged` default.
                colorProfile = engine.colorProfile,
                orientation = ExifOrientation.NORMAL,
                frameCount = engine.frameCount,
            )
            val frames = (0 until engine.frameCount).map { index ->
                val size = engine.frameSize(index)
                FrameInfo(
                    index = index,
                    duration = engine.frameDuration(index),
                    bounds = IntRect(0, 0, size.width, size.height),
                    disposal = Disposal.NONE,
                    blend = Blend.SOURCE,
                    requiredFrame = null,
                )
            }
            val repetition = (engine as? GifEngine)?.repetitionCount ?: 0
            // The sampled intent wins over an explicit outputSize (documented
            // redundancy); crop was refused with it at construction.
            val engineView = options.targetSize?.let { maybeSampled(engine, it) }
                ?: maybeResampled(engine, options.outputSize, options.crop)
            val driver = EngineSessionDriver(
                engineView,
                options,
            )
            return ImageDecodeSession(info, frames, repetition, options, driver)
        } catch (error: Throwable) {
            engine.close()
            throw error
        }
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

    /** The native frame table (end-of-stream sessions). A table the session
     *  cannot fully read (a truncated animation whose acTL declares more
     *  frames than the container delivered — the layout is end-of-stream
     *  gated) surfaces as the truthful TRUNCATED open failure, never a
     *  synthetic frame and never a crash. */
    private fun nativeFrames(session: KodecSession, native: KdcInfo): List<FrameInfo> = buildList {
        for (index in 0 until native.frameCount) {
            val frame = session.frame(index)
            if (frame.status != Status.Success) {
                throw ImageDecodingException(
                    DecodeError.TRUNCATED,
                    "the frame table is incomplete (frame $index: ${frame.status}) — " +
                        "the container ended before every frame's declaration arrived",
                    null,
                )
            }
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
@OptIn(ExperimentalKodecApi::class)
internal class JvmDecodeDriver internal constructor(
    private val session: KodecSession,
    private val source: RawSource,
    private val options: DecodeOptions,
    /** `true` when the source was NOT drained at open (JPEG/PNG): the driver keeps the source and feeds reads lazily. `false` (WebP): the whole input and the EOF were in at open. */
    private val streaming: Boolean,
    private val format: ImageFormat,
    private val encoded: ImageSize,
    private val animated: Boolean,
    private var chunk: ByteArray,
    private var scratch: Buffer,
    private var eofReached: Boolean,
    /**
     * The resolved sampled intent (the walk's divisor, the decoded size, the
     * delivery) — `null` without the intent, and for WebP (the format never
     * samples: the intent is answered with the full decode). The animated
     * PNG never reaches this driver with an intent: [SampledRoute.resolve]
     * refused it at open.
     */
    private val sampled: SampledRoute?,
) : ImageDecodeSession.SessionDriver {

    private companion object {
        const val CHUNK = 64 * 1024
    }

    private var configuredFrame: Int? = null

    /** Rows already written into the caller's buffer for the configured frame. */
    private var delivered = 0

    /** Complete rows the engine decoded for the configured frame (the truth `Incomplete` reports). */
    private var decodedRows = 0

    /** The frame of the last settled verdict and its decoded-row truth (M2's replay memory). */
    private var settledFrame = -1
    private var settledRows = 0

    /** Whether `session.eof()` was signalled on the read path. */
    private var eofSignaled = false

    /** The frames whose raw YUV planes were read (the mixing guard, planes side). */
    private val planesFrames = mutableSetOf<Int>()

    /** The frames whose RGBA rows were delivered (the mixing guard, rows side). */
    private val rowFrames = mutableSetOf<Int>()

    override fun readRawPlanes(frame: Int): YuvPlanes {
        if (frame in rowFrames) {
            throw IllegalArgumentException(
                "the raw YUV planes of frame $frame are not available: RGBA rows were already " +
                    "read for this frame, and libjpeg does not mix the two modes on one decode (design §6.2)",
            )
        }
        // The raw planes are served at end of stream (kodec.h): drain the source
        // remainder and signal EOF before asking.
        while (feed()) { /* drain */ }
        if (!eofSignaled) {
            eofSignaled = true
            session.eof()
        }
        val layout = session.planes()
        val planes = when (layout.status) {
            Status.Success -> requireNotNull(layout.value) { "the plane layout answered without a payload" }
            Status.Unimplemented, Status.Unsupported -> throw ImageDecodingException(
                DecodeError.UNSUPPORTED_FEATURE,
                "the JPEG has no raw YUV planes (grayscale, CMYK, an exotic sampling, or possibly a lossless JPEG)",
                null,
            )
            Status.NeedInput -> throw IllegalStateException("the raw planes need input after end of stream")
            Status.IncompleteInput -> throw ImageDecodingException(
                DecodeError.TRUNCATED, "the stream ended before the raw YUV planes could be served", null,
            )
            Status.InvalidInput, Status.ErrorInInput -> throw ImageDecodingException(
                DecodeError.CORRUPT, "the stream is too malformed for the raw YUV planes", null,
            )
            Status.Limit -> throw ImageDecodingException(
                DecodeError.LIMIT_EXCEEDED, "the image exceeds the raw-plane geometry guard", null,
            )
            Status.OutOfMemory -> throw ImageDecodingException(
                DecodeError.OUT_OF_MEMORY, "the raw YUV planes ran out of memory; the attempt may be retried", null,
            )
            else -> throw ImageDecodingException(
                DecodeError.INTERNAL, "the native session reported ${layout.status} for the plane layout", null,
            )
        }
        // The native chroma constant maps 1:1 onto the public enum (kodec.h kdc_chroma).
        // A value outside 0..5 cannot arrive (the native refuses such JPEGs with
        // KDC_UNSUPPORTED above — grayscale, CMYK, exotic samplings, lossless): the
        // truthful mapping for everything outside the enum is that refusal, never a
        // made-up value.
        val subsampling = when (planes.chroma) {
            0 -> ChromaSubsampling.S444
            1 -> ChromaSubsampling.S422
            2 -> ChromaSubsampling.S420
            3 -> ChromaSubsampling.S440
            4 -> ChromaSubsampling.S411
            5 -> ChromaSubsampling.S410
            else -> throw ImageDecodingException(
                DecodeError.INTERNAL,
                "the native session reported an unknown chroma layout ${planes.chroma}",
                null,
            )
        }
        // F1 (the review): the planes are staged rows × stride — the native's
        // minimum IS rows × stride: libjpeg IDCTs the full 8-wide block of
        // width_in_blocks on EVERY produced row, the last valid one included,
        // so each written row occupies the whole stride and the block padding
        // right of the last line lives inside the strides (the backend's
        // scratch row only shields rows BELOW the image; the native refused
        // buffers below the rows × stride minimum since the plan-5 §12
        // obligation landed). The caller's meaningful data stays the lineWidth
        // prefix of each row (the YuvPlanes KDoc).
        val sizeY = encoded.height * planes.strideY
        val sizeU = planes.chromaHeight * planes.strideU
        val sizeV = planes.chromaHeight * planes.strideV
        val y = ByteArray(sizeY)
        val u = ByteArray(sizeU)
        val v = ByteArray(sizeV)
        when (session.readPlanes(y, u, v)) {
            Status.Success -> {}
            Status.IncompleteInput -> throw ImageDecodingException(
                DecodeError.TRUNCATED, "the stream ended before the raw YUV planes completed", null,
            )
            Status.InvalidInput, Status.ErrorInInput -> throw ImageDecodingException(
                DecodeError.CORRUPT, "the stream is too malformed for the raw YUV planes", null,
            )
            Status.Unsupported, Status.Unimplemented -> throw ImageDecodingException(
                DecodeError.UNSUPPORTED_FEATURE, "the JPEG has no raw YUV planes for this feature set", null,
            )
            Status.Limit -> throw ImageDecodingException(
                DecodeError.LIMIT_EXCEEDED, "the image exceeds the raw-plane geometry guard", null,
            )
            Status.OutOfMemory -> throw ImageDecodingException(
                DecodeError.OUT_OF_MEMORY, "the raw YUV planes ran out of memory; the attempt may be retried", null,
            )
            else -> throw ImageDecodingException(
                DecodeError.INTERNAL, "the native session reported an unexpected raw-plane verdict", null,
            )
        }
        planesFrames.add(frame)
        return YuvPlanes(subsampling, y, planes.strideY, u, planes.strideU, v, planes.strideV)
    }

    override fun outputSize(frame: Int): ImageSize {
        val route = sampled
        if (route != null && route.delivery == SampledDelivery.PhaseGather) {
            // The gather's size is the walk's own computation (the full
            // decode is configured lazily by the reads): no configure, no
            // native consult.
            return ImageSize(route.width, route.height)
        }
        configureFor(frame)
        val size = session.outputSize()
        check(size.status == Status.Success) { "outputSize failed (reason: ${size.status})" }
        val dims = requireNotNull(size.value) { "outputSize succeeded without a payload" }
        return ImageSize(dims.width, dims.height)
    }

    override fun readRows(buffer: ImageBuffer, frame: Int): ImageDecodeSession.DriverOutcome {
        // §6.2 no-mixing guard (the RGBA side): the frame's raw planes were read —
        // libjpeg does not mix the two modes on one decode. The native layer would
        // silently re-decode fresh rows; the Kotlin-side refusal is deterministic.
        if (frame in planesFrames) {
            throw IllegalArgumentException(
                "the RGBA rows of frame $frame are not available: its raw YUV planes were already " +
                    "read, and libjpeg does not mix the two modes on one decode (design §6.2)",
            )
        }
        if (sampled?.delivery == SampledDelivery.PhaseGather) return readGatheredRows(buffer, frame)
        configureFor(frame)
        val total = buffer.size.height
        while (true) {
            val before = delivered
            // B2: once the region is drained, the frame may still be
            // completing below the cut — the native answers KDC_NEED_INPUT
            // (and, at the end, the verdict) while writing nothing. NEVER
            // call the wrapper with maxRows = 0; poll with a one-row scratch.
            val read = if (before < total) {
                session.read(
                    buffer.pixels,
                    offset = before * buffer.rowStride,
                    stride = buffer.rowStride,
                    maxRows = total - before,
                )
            } else {
                pollVerdict(buffer)
            }
            when (read.status) {
                Status.NeedInput -> {
                    // The engine consumed everything buffered: push the next
                    // chunk. When the source has drained, read once BEFORE
                    // signalling EOF — that read delivers exactly the rows
                    // the engine decoded, with their true count (kdc_api's
                    // non-settled cap) — then signal EOF; the next read
                    // settles the frame with the zero-filled remainder.
                    if (feed()) continue
                    if (!eofSignaled) {
                        eofSignaled = true
                        val pre = if (before < total) {
                            session.read(
                                buffer.pixels,
                                offset = before * buffer.rowStride,
                                stride = buffer.rowStride,
                                maxRows = total - before,
                            )
                        } else {
                            pollVerdict(buffer)
                        }
                        when (pre.status) {
                            Status.Success -> {
                                val n = pre.value ?: 0
                                swapRange(buffer, before, before + n)
                                delivered = 0
                                decodedRows = 0
                                configuredFrame = null
                                rowFrames.add(frame)
                                return ImageDecodeSession.DriverOutcome.Complete
                            }
                            Status.Rows -> {
                                val n = pre.value ?: 0
                                if (n == 0) { session.eof(); continue } // nothing staged
                                delivered += n
                                decodedRows += n
                                swapRange(buffer, before, delivered)
                                rowFrames.add(frame)
                                return ImageDecodeSession.DriverOutcome.Rows(n)
                            }
                            Status.IncompleteInput, Status.ErrorInInput, Status.InvalidInput ->
                                // The whole-input regime settles on this very
                                // read (the input and the EOF were already in
                                // at open): handle it like any settled verdict.
                                return settled(frame, buffer, before, total, pre.status, pre.value ?: 0)
                            else -> session.eof()
                        }
                        continue
                    }
                    throw IllegalStateException(
                        "the session still asks for input after end of stream",
                    )
                }
                Status.Rows -> {
                    val n = read.value ?: 0
                    if (n == 0) continue // a poll or a capped call: nothing written
                    delivered += n
                    decodedRows += n
                    swapRange(buffer, before, delivered)
                    rowFrames.add(frame)
                    return ImageDecodeSession.DriverOutcome.Rows(n)
                }
                Status.Success -> {
                    val n = read.value ?: 0
                    swapRange(buffer, before, before + n)
                    delivered = 0
                    // Terminal: the next read of ANY frame re-configures —
                    // a successful configure re-arms the native read (kodec.h),
                    // so the same frame can be read twice (design §6.2).
                    configuredFrame = null
                    rowFrames.add(frame)
                    return ImageDecodeSession.DriverOutcome.Complete
                }
                Status.IncompleteInput, Status.ErrorInInput, Status.InvalidInput ->
                    return settled(frame, buffer, before, total, read.status, read.value ?: 0)
                Status.Unsupported -> throw ImageDecodingException(
                    DecodeError.UNSUPPORTED_FEATURE,
                    "the image uses a feature kodec does not support (for example an explicit to-sRGB colour conversion)",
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

    /**
     * The settled end of a frame (`IncompleteInput` = truncated,
     * `ErrorInInput`/`InvalidInput` = corrupt).
     *
     * The DECODED count: in the streaming regime (JPEG/PNG) it is the
     * counter the pre-EOF read built — the settled `*rows` there is the
     * zero-filled remainder, not the decoded count. In the whole-input
     * regime (WebP, EOF signalled at open) the settled read is the engine's
     * single verdict and its `*rows` IS the count of rows actually written
     * (kdc_api's `region_delivered`); `decodedRows` is taken along in case
     * rows were delivered before the verdict. §6.6 #1: the semantics are
     * the rows actually written, so a WebP cut past its last row reports
     * the full height.
     *
     * The staging swap: PNG/JPEG zero-fill the whole remainder, so it
     * covers [before, total) — for the streaming regimes AND for a settled
     * truncation in whole-input (the native zero-fills the whole frame
     * there). A whole-input WebP bitstream error writes ONLY its completed
     * rows (`complete_buffer` false): the swap bounds to the written rows,
     * keeping the caller's untouched tail intact.
     */
    private fun settled(
        frame: Int,
        buffer: ImageBuffer,
        before: Int,
        total: Int,
        status: Status,
        rows: Int,
    ): ImageDecodeSession.DriverOutcome {
        rowFrames.add(frame)
        val truncated = status == Status.IncompleteInput
        if (streaming || truncated) swapRange(buffer, before, total) else swapRange(buffer, before, before + rows)
        var decoded = if (streaming) decodedRows else maxOf(decodedRows, rows)
        // M2: the re-armed read of an already-settled truncated frame gets
        // the repeated terminal verdict with *rows = 0 — the counter never
        // advances. The re-read replays the SAME rows, so the report keeps
        // the frame's settled truth.
        if (streaming && decoded == 0 && frame == settledFrame && settledRows > 0) decoded = settledRows
        settledFrame = frame
        settledRows = decoded
        delivered = 0
        decodedRows = 0
        configuredFrame = null
        return ImageDecodeSession.DriverOutcome.Partial(
            // Defensive clamp: never report a negative or absurd row count.
            decoded.coerceIn(0, total),
            if (truncated) DecodeError.TRUNCATED else DecodeError.CORRUPT,
        )
    }

    /**
     * B2: the verdict poll of a drained region — `kdc_read` writes nothing
     * (its `take` is 0) and answers KDC_NEED_INPUT while the frame below
     * the cut decodes, then the terminal verdict.
     */
    private fun pollVerdict(buffer: ImageBuffer): Statused<Int> =
        session.read(ByteArray(buffer.rowStride), stride = buffer.rowStride, maxRows = 1)

    // ── the sampled gather (PhaseGather routes: the full decode, the phase grid) ──

    /** The next output row to gather, and the source rows pulled so far. */
    private var gatherRow = 0
    private var gatherSourceRows = 0

    /**
     * The sampled gather of a [SampledDelivery.PhaseGather] route: the
     * session decodes FULL (no native scale, no cut — the geometry is the
     * identity configure) and this loop pulls the source rows one at a time
     * (the memory-serving native row-skip is a later surface), gathering
     * each output row as soon as its phase row has been decoded. The phase
     * coordinate is `y·n + n/2` (the GetStartCoord grid), clamped to the
     * edge — the walk's rounded size can index one past the source.
     *
     * The verdicts follow the native read contract: a whole gathered image
     * drains the source rows its grid never needed before the completion
     * settles (the frame's verdict latches only once every row is
     * delivered — a corrupt or truncated tail below the grid must still
     * surface); a settled failure reports the rows actually GATHERED as the
     * decoded truth (every delivered row had its phase row pulled — the
     * wrapper's prefix rule, in the OUTPUT space; the native's settled
     * `*rows` is the zero-filled remainder, not the decoded count). The
     * buffer tail beyond the gathered rows is left untouched.
     *
     * One call drives the whole frame (the pulls feed the source lazily and
     * answer Complete/Partial when the verdict settles); the re-delivery
     * discipline mirrors the native path (M1/M2): every terminal disarms the
     * configure, the next read re-configures and replays byte-identically.
     */
    private fun readGatheredRows(buffer: ImageBuffer, frame: Int): ImageDecodeSession.DriverOutcome {
        val route = requireNotNull(sampled)
        check(streaming) { "the sampled gather serves the streaming formats" }
        val reconfigured = configuredFrame != frame
        configureFor(frame)
        if (reconfigured) {
            // A fresh configure re-armed the native decode: the gather replays
            // from row 0 (every re-read is byte-identical).
            gatherRow = 0
            gatherSourceRows = 0
        }
        val total = buffer.size.height
        val phase = route.sampleSize / 2
        val scratch = ByteArray(encoded.width * 4)
        val before = gatherRow
        while (gatherRow < total) {
            // The source row this output row gathers at — clamped to the
            // edge when the rounded size indexes past the source.
            val needed = minOf(gatherRow * route.sampleSize + phase, encoded.height - 1)
            while (gatherSourceRows <= needed) {
                when (val pull = pullSourceRow(scratch)) {
                    is Pull.SourceRow -> gatherSourceRows++
                    is Pull.Complete -> return completeGather(buffer, before)
                    is Pull.Failed -> return settleGather(buffer, before, pull.status)
                }
            }
            // The phase row sits in the scratch (one row): gather its columns.
            val dstRow = gatherRow * buffer.rowStride
            for (x in 0 until buffer.size.width) {
                val srcX = minOf(x * route.sampleSize + phase, encoded.width - 1)
                val s = srcX * 4
                val d = dstRow + x * 4
                buffer.pixels[d] = scratch[s]
                buffer.pixels[d + 1] = scratch[s + 1]
                buffer.pixels[d + 2] = scratch[s + 2]
                buffer.pixels[d + 3] = scratch[s + 3]
            }
            gatherRow++
        }
        // The gathered image is whole: drain the source rows the grid never
        // needed so the completion settles on the full decode.
        while (true) {
            when (val pull = pullSourceRow(scratch)) {
                is Pull.SourceRow -> continue
                is Pull.Complete -> return completeGather(buffer, before)
                is Pull.Failed -> return settleGather(buffer, before, pull.status)
            }
        }
    }

    private fun completeGather(buffer: ImageBuffer, before: Int): ImageDecodeSession.DriverOutcome {
        swapRange(buffer, before, gatherRow)
        // Terminal: the next read of ANY frame re-configures — a successful
        // configure re-arms the native read (kodec.h).
        configuredFrame = null
        return ImageDecodeSession.DriverOutcome.Complete
    }

    private fun settleGather(
        buffer: ImageBuffer,
        before: Int,
        status: Status,
    ): ImageDecodeSession.DriverOutcome {
        // The decoded truth is the driver's own counter; the report is the
        // gathered count (the OUTPUT-space prefix rule). The swap covers the
        // gathered rows only — the tail beyond them was never written.
        swapRange(buffer, before, gatherRow)
        val decoded = gatherRow
        configuredFrame = null
        return ImageDecodeSession.DriverOutcome.Partial(
            decoded.coerceIn(0, buffer.size.height),
            if (status == Status.IncompleteInput) DecodeError.TRUNCATED else DecodeError.CORRUPT,
        )
    }

    /** One pull of the native decode: at most one source row into [scratch]. */
    private sealed interface Pull {
        /** A source row was decoded into the scratch (possibly the frame's last, completing it). */
        data object SourceRow : Pull

        /** The frame completed and was fully delivered (a poll with nothing written). */
        data object Complete : Pull

        /** The frame settled with a failure (truncated or corrupt). */
        data class Failed(val status: Status) : Pull
    }

    private fun pullSourceRow(scratch: ByteArray): Pull {
        while (true) {
            val read = session.read(scratch, stride = scratch.size, maxRows = 1)
            when (read.status) {
                Status.NeedInput -> {
                    if (feed()) continue
                    if (!eofSignaled) {
                        eofSignaled = true
                        session.eof()
                        continue
                    }
                    throw IllegalStateException("the session still asks for input after end of stream")
                }
                Status.Rows -> {
                    val n = read.value ?: 0
                    if (n == 0) continue // a capped call: nothing written
                    check(n == 1) { "the one-row pull received $n row(s)" }
                    return Pull.SourceRow
                }
                Status.Success -> {
                    // The frame completed; the verdict latches once every row
                    // is delivered, so this call may have written the last one.
                    if ((read.value ?: 0) == 1) return Pull.SourceRow
                    return Pull.Complete
                }
                Status.IncompleteInput, Status.ErrorInInput, Status.InvalidInput ->
                    return Pull.Failed(read.status)
                Status.Unsupported -> throw ImageDecodingException(
                    DecodeError.UNSUPPORTED_FEATURE,
                    "the image uses a feature kodec does not support (for example an explicit to-sRGB colour conversion)",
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

    override fun restart(frame: Int) {
        // M1: a fresh read sequence over a frame whose delivery already
        // started must rewrite from row 0 — re-arm (the native re-delivers
        // after a configure) and drop the partial cursor. The settled-truth
        // memory (M2) survives: it belongs to this frame's verdict. The
        // sampled gather's cursors follow the configure (a re-armed frame
        // replays from row 0).
        if (configuredFrame == frame) {
            configuredFrame = null
            delivered = 0
            decodedRows = 0
            gatherRow = 0
            gatherSourceRows = 0
        }
    }

    override fun close() {
        session.close()
    }

    /**
     * Pushes the next chunk of the source. Returns `false` when the source
     * drained (EOF is then signalled by the read loop, after its pre-EOF
     * read) or was drained earlier. An `OutOfMemory` refusal throws the
     * named exception; any definitive verdict that surfaces through the
     * push is left for the next read to report.
     */
    private fun feed(): Boolean {
        if (eofReached) return false
        val read = source.readAtMostTo(scratch, CHUNK.toLong())
        if (read <= 0L) {
            eofReached = true
            return false
        }
        val count = drainScratch(scratch, chunk, read.toInt())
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
     * Channel-swaps the rows [fromRow] until [untilRow] of the caller's
     * buffer, in place, when the target is BGRA. Each swap covers EXACTLY
     * the range this call wrote: the R↔B swap is an involution, so a range
     * swapped twice would come out corrupted. On a settled failure PNG and
     * JPEG write the whole remainder of the frame (partial rows and zero
     * fill) — the swap covers that whole range; WebP writes only its own
     * rows, and the untouched zero tail is unaffected by a swap.
     */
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

    /**
     * The native configure for [frame]: the options' exact target resolved
     * against the encoded size, as the engine defines it (kodec.h
     * `kdc_output`; the scale formulas mirror `choose_scale` in
     * kodec_api.cpp — the facade's numbers ARE the engine's).
     *
     * The sampled intent ([SampledRoute]) resolves before this: a
     * [SampledDelivery.PhaseGather] route configures the identity (the full
     * decode — the Kotlin gather owns the geometry), a
     * [SampledDelivery.NativeScaled] route (JPEG) feeds the walk's decoded
     * size through the exact-target machinery below. Crop and the intent
     * were refused together at construction; an explicit `outputSize` loses
     * to the intent.
     *
     *  - No explicit target: the output is the encoded image; a user crop
     *    is an encoded-space rect.
     *  - An explicit target clamps to the encoded size first — no engine
     *    upscales — and a user crop then selects a rect OF the (clamped)
     *    target, applied after the sizing cut.
     *  - JPEG: the N/8 fraction (jdiv_round_up formula, identical to
     *    `choose_scale`) whose output most closely contains the clamped
     *    target — least scaled-excess, ties prefer the FINER scale (larger N decimates less); the
     *    target is cut out of the scaled output, centered (floor of half
     *    the excess per axis). A target smaller than the 1/8 output is
     *    still exact — the finest scale is delivered and cropped, never
     *    refused. Identity targets (target == encoded) request no scaling
     *    at all, so a lossless JPEG decodes at 1/1.
     *  - WebP static: `use_scaling` is exact-proportional; it serves the
     *    target only when `choose_scale`'s proportional fit for the target
     *    bounds equals the target (aspect preserved). Any other target is
     *    cut out of the unscaled output. Animated WebP never scales.
     *  - PNG has no engine scale: the target is cut out of the encoded
     *    output.
     *
     * Scaling a format that refuses it (PNG, animated WebP, lossless JPEG
     * — surfaced when the selection requests a scale) throws the named
     * [ImageDecodingException] of `configureFor`.
     */
    private fun geometry(frame: Int): Output {
        val premultiplied = if (options.alphaMode == AlphaMode.PREMULTIPLIED) 1 else 0
        val route = sampled
        if (route != null) {
            // The sampled intent: crop was refused with it at construction and
            // the intent wins over an explicit outputSize (the documented
            // redundancy) — the route's decoded size is the only geometry.
            if (route.delivery == SampledDelivery.PhaseGather) {
                // The full decode: the Kotlin gather owns the geometry (no
                // scaling bounds, the whole output — kodec.h's identity
                // configure).
                return Output(frame, 0, 0, premultiplied, 0, 0, 0, 0)
            }
            // NativeScaled (JPEG): the walk's decoded size IS the target —
            // the scaled-geometry machinery below picks the N/8 fraction
            // whose output most closely contains it and cuts centered to it.
            // A decoded size at the encoded size (the walk's identity, a
            // target ≥ source) requests no scaling at all.
            return geometryFor(frame, ImageSize(route.width, route.height), null, premultiplied)
        }
        return geometryFor(frame, options.outputSize, options.crop, premultiplied)
    }

    private fun geometryFor(frame: Int, target: ImageSize?, userCrop: IntRect?, premultiplied: Int): Output {
        if (target != null) {
            // M3: a degenerate target would silently decode the whole image.
            require(target.width > 0 && target.height > 0) {
                "the target size must be positive: ${target.width}x${target.height}"
            }
        }
        if (target == null) {
            val crop = userCrop
            if (crop != null) {
                require(crop.width > 0 && crop.height > 0) {
                    "the crop must not be empty: ${crop.width}x${crop.height}"
                }
                require(crop.left >= 0 && crop.top >= 0 && crop.right <= encoded.width && crop.bottom <= encoded.height) {
                    "the crop ${crop.width}x${crop.height} at (${crop.left},${crop.top}) " +
                        "exceeds the encoded image ${encoded.width}x${encoded.height}"
                }
            }
            return Output(
                frame = frame,
                maxWidth = 0,
                maxHeight = 0,
                premultiplied = premultiplied,
                cropX = crop?.left ?: 0,
                cropY = crop?.top ?: 0,
                cropWidth = crop?.width ?: 0,
                cropHeight = crop?.height ?: 0,
            )
        }
        // No engine upscales: the produced target is the request clamped to
        // the encoded size; the user crop selects within it.
        val tw = target.width.coerceAtMost(encoded.width)
        val th = target.height.coerceAtMost(encoded.height)
        if (userCrop != null) {
            require(userCrop.width > 0 && userCrop.height > 0) {
                "the crop must not be empty: ${userCrop.width}x${userCrop.height}"
            }
            require(userCrop.left >= 0 && userCrop.top >= 0 && userCrop.right <= tw && userCrop.bottom <= th) {
                "the crop ${userCrop.width}x${userCrop.height} at (${userCrop.left},${userCrop.top}) " +
                    "exceeds the target ${tw}x${th}"
            }
        }
        // The native scale: the scaled output must CONTAIN the target for
        // the sizing cut to reach it exactly.
        var maxWidth = 0
        var maxHeight = 0
        var scaledW = encoded.width
        var scaledH = encoded.height
        when (format) {
            ImageFormat.JPEG -> {
                // The N/8 fraction whose output most closely CONTAINS the
                // target: least scaled-excess, ties prefer the coarser
                // scale — so a full-size target stays the unscaled identity.
                var bestN = 8
                var bestW = encoded.width
                var bestH = encoded.height
                var bestWaste = Long.MAX_VALUE
                var n = 8
                while (n >= 1) {
                    val w = (encoded.width * n + 7) / 8
                    val h = (encoded.height * n + 7) / 8
                    if (w >= tw && h >= th) {
                        val waste = w.toLong() * h - tw.toLong() * th
                        if (waste < bestWaste) {
                            bestWaste = waste
                            bestW = w
                            bestH = h
                            bestN = n
                        }
                    }
                    n--
                }
                if (bestN < 8) {
                    scaledW = bestW
                    scaledH = bestH
                    // choose_scale re-derives exactly this scale from these
                    // bounds: the largest fitting fraction's output is this
                    // output (any larger fraction's exceeds a bound).
                    maxWidth = scaledW
                    maxHeight = scaledH
                }
            }
            ImageFormat.WEBP -> if (!animated) {
                val byW = tw < encoded.width
                val byH = th < encoded.height
                if (byW || byH) {
                    // choose_scale's exact proportional fit, cross-multiplied.
                    val proportional: ImageSize =
                        if (byW && (!byH || tw.toLong() * encoded.height <= th.toLong() * encoded.width)) {
                            ImageSize(
                                tw,
                                ((encoded.height * tw.toLong() + encoded.width / 2L) / encoded.width).toInt(),
                            )
                        } else {
                            ImageSize(
                                ((encoded.width * th.toLong() + encoded.height / 2L) / encoded.height).toInt(),
                                th,
                            )
                        }
                    val fit = ImageSize(
                        proportional.width.coerceIn(1, tw),
                        proportional.height.coerceIn(1, th),
                    )
                    if (fit.width == tw && fit.height == th) {
                        scaledW = tw
                        scaledH = th
                        maxWidth = tw
                        maxHeight = th
                    }
                }
            }
            else -> {} // PNG (and any scale-refusing engine): unscaled.
        }
        // The final rect in the scaled output: the sizing cut (centered
        // excess), then the user crop within the target.
        val x = (scaledW - tw) / 2 + (userCrop?.left ?: 0)
        val y = (scaledH - th) / 2 + (userCrop?.top ?: 0)
        val w = userCrop?.width ?: tw
        val h = userCrop?.height ?: th
        return Output(
            frame = frame,
            maxWidth = maxWidth,
            maxHeight = maxHeight,
            premultiplied = premultiplied,
            cropX = x,
            cropY = y,
            cropWidth = w,
            cropHeight = h,
        )
    }

    private fun configureFor(frame: Int) {
        if (configuredFrame == frame) return
        if (settledFrame != frame) {
            settledFrame = -1
            settledRows = 0
        }
        val status = session.configure(geometry(frame))
        if (status == Status.Success) {
            configuredFrame = frame
            delivered = 0
            decodedRows = 0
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
