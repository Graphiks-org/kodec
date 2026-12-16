package org.graphiks.kodec.internal.jvm

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import org.graphiks.kodec.internal.jvm.generated.kdc_decoder_configure
import org.graphiks.kodec.internal.jvm.generated.kdc_decoder_eof
import org.graphiks.kodec.internal.jvm.generated.kdc_decoder_frame
import org.graphiks.kodec.internal.jvm.generated.kdc_decoder_free
import org.graphiks.kodec.internal.jvm.generated.kdc_decoder_info
import org.graphiks.kodec.internal.jvm.generated.kdc_decoder_new
import org.graphiks.kodec.internal.jvm.generated.kdc_decoder_output_size
import org.graphiks.kodec.internal.jvm.generated.kdc_decoder_planes
import org.graphiks.kodec.internal.jvm.generated.kdc_decoder_profile
import org.graphiks.kodec.internal.jvm.generated.kdc_decoder_push
import org.graphiks.kodec.internal.jvm.generated.kdc_decoder_read
import org.graphiks.kodec.internal.jvm.generated.kdc_decoder_read_planes
import org.graphiks.kodec.internal.jvm.generated.kdc_format
import org.graphiks.kodec.internal.jvm.generated.kdc_frame
import org.graphiks.kodec.internal.jvm.generated.kdc_info
import org.graphiks.kodec.internal.jvm.generated.kdc_output
import org.graphiks.kodec.internal.jvm.generated.kdc_planes
import org.graphiks.kodec.internal.jvm.generated.kdc_status

/**
 * The session's verdict, mirroring the corpus harness's status strings.
 *
 * The five mapped verdicts (`Success`, `IncompleteInput`, `InvalidInput`, `ErrorInInput`,
 * `Unimplemented`) are the only values the frozen corpus ever pins for an open or a decode;
 * the remaining entries are the raw `kdc_status` names without the `KDC_` prefix, as the
 * harness's map functions fall back to. `OutOfMemory` carries plan-2 semantics: a transient
 * allocation failure is NOT sticky, the call may be retried (kodec.h, the streaming adapters).
 */
internal enum class Status {
    Success,
    IncompleteInput,
    InvalidInput,
    ErrorInInput,
    Unimplemented,
    NeedInput,
    InfoReady,
    Rows,
    FrameDone,
    Truncated,
    Corrupt,
    Unsupported,
    InvalidArgument,
    InvalidOptions,
    Limit,
    OutOfMemory,
    Internal,
}

/** Raw `kdc_status` → its harness fallback name (corpus_decode_test.cpp `status_name`). */
internal fun statusOf(raw: kdc_status): Status = when (raw) {
    kdc_status.KDC_NEED_INPUT -> Status.NeedInput
    kdc_status.KDC_INFO_READY -> Status.InfoReady
    kdc_status.KDC_ROWS -> Status.Rows
    kdc_status.KDC_FRAME_DONE -> Status.FrameDone
    kdc_status.KDC_TRUNCATED -> Status.Truncated
    kdc_status.KDC_CORRUPT -> Status.Corrupt
    kdc_status.KDC_UNSUPPORTED -> Status.Unsupported
    kdc_status.KDC_INVALID_ARGUMENT -> Status.InvalidArgument
    kdc_status.KDC_INVALID_OPTIONS -> Status.InvalidOptions
    kdc_status.KDC_LIMIT -> Status.Limit
    kdc_status.KDC_OUT_OF_MEMORY -> Status.OutOfMemory
    kdc_status.KDC_INTERNAL -> Status.Internal
}

/**
 * The harness's open mapping (corpus_decode_test.cpp:96 `map_open`), verbatim:
 * INFO_READY→Success, TRUNCATED→IncompleteInput, CORRUPT→InvalidInput,
 * UNSUPPORTED→Unimplemented, anything else keeps its raw name.
 */
internal fun mapOpen(raw: kdc_status): Status = when (raw) {
    kdc_status.KDC_INFO_READY -> Status.Success
    kdc_status.KDC_TRUNCATED -> Status.IncompleteInput
    kdc_status.KDC_CORRUPT -> Status.InvalidInput
    kdc_status.KDC_UNSUPPORTED -> Status.Unimplemented
    else -> statusOf(raw)
}

/**
 * The harness's decode mapping (corpus_decode_test.cpp:106 `map_decode`), verbatim:
 * FRAME_DONE→Success, TRUNCATED→IncompleteInput, CORRUPT→ErrorInInput for a PNG and
 * InvalidInput otherwise, INVALID_ARGUMENT→InvalidInput, anything else keeps its raw name.
 */
internal fun mapDecode(raw: kdc_status, png: Boolean): Status = when (raw) {
    kdc_status.KDC_FRAME_DONE -> Status.Success
    kdc_status.KDC_TRUNCATED -> Status.IncompleteInput
    kdc_status.KDC_CORRUPT -> if (png) Status.ErrorInInput else Status.InvalidInput
    kdc_status.KDC_INVALID_ARGUMENT -> Status.InvalidInput
    else -> statusOf(raw)
}

/** `kdc_info`, decoded (the C field values, the enum as its raw int). */
internal data class KdcInfo(
    val format: Int,
    val width: Int,
    val height: Int,
    val hasAlpha: Int,
    val orientation: Int,
    val profileKind: Int,
    val profileSize: Int,
    val frameCount: Int,
    val repetition: Int,
)

/** `kdc_frame`, decoded. */
internal data class KdcFrame(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val durationMs: Int,
    val disposal: Int,
    val blend: Int,
    val requiredFrame: Int,
)

/** `kdc_planes`, decoded (8-bit Y/U/V planes of a JPEG). */
internal data class KdcPlanes(
    val chroma: Int,
    val chromaWidth: Int,
    val chromaHeight: Int,
    val strideY: Int,
    val strideU: Int,
    val strideV: Int,
)

/** The geometry `output_size` reports, decoded. */
internal data class KdcSize(val width: Int, val height: Int)

/**
 * The `kdc_output` configuration. Every zero field means "unset" in the C contract:
 * 0/0 scaling is "no scaling", 0/0 crop is "the whole output", `premultiplied = 1` asks
 * for natively premultiplied alpha when the codec provides it, `sampleSize` 0/1 is
 * "no sampling".
 */
internal data class Output(
    val frame: Int = 0,
    val maxWidth: Int = 0,
    val maxHeight: Int = 0,
    val premultiplied: Int = 0,
    val cropX: Int = 0,
    val cropY: Int = 0,
    val cropWidth: Int = 0,
    val cropHeight: Int = 0,

    /**
     * The sampled row-skip factor (kodec.h `kdc_output.sample_size`; the
     * row-skip plan): 0/1 = the exact unsampled behavior, n ≥ 2 = the phase
     * grid over the rounded size. PNG/APNG only — a JPEG/WebP session refuses
     * it (`KDC_UNSUPPORTED`), and it is mutually exclusive with the scale and
     * the region (`KDC_INVALID_ARGUMENT`). Mutually exclusive BY ROUTING with
     * the other geometry fields: the sampled intent resolves alone.
     */
    val sampleSize: Int = 0,
)

/** A status together with the call's optional payload (null unless the status carries one). */
internal data class Statused<out T>(val status: Status, val value: T?)

/**
 * Kotlin wrapper over one C decoder session (`kdc_decoder_new` … `kdc_decoder_free`).
 *
 * Lifetime: [open] allocates a confined [Arena]; [close] runs `kdc_decoder_free` and closes
 * the arena together. Closing twice is safe — the second close is a no-op. Every other method
 * throws [IllegalStateException] once the session is closed. The confined arena pins the
 * session to its creating thread, the same confinement as the C decoder's own state.
 *
 * Buffer copies are bounded by construction: each call allocates a segment of exactly the
 * caller's view (`offset`/`length` of the [ByteArray]) and copies back the same bounds, so a
 * native write can never escape the segment's byteSize.
 *
 * Status mapping mirrors the corpus harness: the struct-filling calls (`info`, `profile`,
 * `frame`, `planes`, `configure`, `outputSize`) report through [mapOpen] — the C success code
 * for all of them is `KDC_INFO_READY`, which map_open turns into `Success` — and the decode
 * calls (`read`, `readPlanes`) through [mapDecode] (PNG decided by the session's own format
 * verdict, equivalent to the harness's file-magic test on every corpus input); `push` reports
 * the raw status, exactly the status space the harness's fallbacks cover.
 */
internal class KodecSession private constructor(
    private val arena: Arena,
    private val decoder: MemorySegment,
) : AutoCloseable {

    /** Free-once guard, safe under concurrent [close] callers. */
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The last `kdc_info` format seen READY (`KDC_FORMAT_NONE` until then). */
    private var knownFormat: Int = kdc_format.KDC_FORMAT_NONE.value.toInt()

    private fun checkOpen() {
        check(!closed.get()) { "kodec session is closed" }
    }

    private fun checkBounds(array: ByteArray, offset: Int, length: Int) {
        require(offset >= 0) { "offset ($offset) must be >= 0" }
        require(length >= 0) { "length ($length) must be >= 0" }
        require(length <= array.size - offset) {
            "offset ($offset) + length ($length) exceed the array size (${array.size})"
        }
    }

    /**
     * Pushes bitstream bytes — any chunking (kodec.h), the adapters resume where they stopped.
     * A zero-length view (`length == 0`) is the C contract's zero-byte re-sniff tick: the
     * corpus harness's recovery idiom after a refused push — it re-arms the sniff windows
     * over whatever the ring retained and allocates nothing.
     */
    fun push(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Status {
        checkOpen()
        checkBounds(bytes, offset, length)
        if (length == 0) return statusOf(kdc_decoder_push(decoder, MemorySegment.NULL, 0L))
        val segment = arena.allocate(length.toLong())
        MemorySegment.copy(bytes, offset, segment, ValueLayout.JAVA_BYTE, 0L, length)
        return statusOf(kdc_decoder_push(decoder, segment, length.toLong()))
    }

    /** Signals end of stream; idempotent like the C call. */
    fun eof() {
        checkOpen()
        kdc_decoder_eof(decoder)
    }

    /** Polls the info; the payload is present exactly when the verdict is `Success` (READY). */
    fun info(): Statused<KdcInfo> {
        checkOpen()
        val segment = kdc_info.allocate(arena)
        val ops = kdc_info()
        val raw = kdc_decoder_info(decoder, segment)
        if (raw != kdc_status.KDC_INFO_READY) return Statused(mapOpen(raw), null)
        knownFormat = ops.format(segment)
        return Statused(
            mapOpen(raw),
            KdcInfo(
                format = knownFormat,
                width = ops.width(segment),
                height = ops.height(segment),
                hasAlpha = ops.has_alpha(segment),
                orientation = ops.orientation(segment),
                profileKind = ops.profile_kind(segment),
                profileSize = ops.profile_size(segment),
                frameCount = ops.frame_count(segment),
                repetition = ops.repetition(segment),
            ),
        )
    }

    /**
     * Copies the ICC profile (at most `capacity` bytes) into `dst`; the value is the FULL
     * profile size (`*written` of the C call — the size to retry with when the status is
     * `InvalidArgument`). Returns the bytes copied into `dst`.
     *
     * Copy-back note (documented divergence from the C call's in-place semantics): the C
     * call leaves the caller's buffer untouched where it writes nothing, while this wrapper
     * stages the call in a zero-initialized segment and copies `min(written, capacity)`
     * bytes back — so on `InvalidArgument` (native writes nothing, `*written` = required
     * size) the caller's view ends up zeroed, and on success the bytes beyond `written`
     * are zeroed too. The profile bytes themselves are exactly what native delivered.
     */
    fun profile(dst: ByteArray, offset: Int = 0, capacity: Int = dst.size - offset): Statused<Long> {
        checkOpen()
        checkBounds(dst, offset, capacity)
        val segment = arena.allocate(capacity.toLong())
        val written = arena.allocate(ValueLayout.JAVA_LONG)
        val raw = kdc_decoder_profile(decoder, segment, capacity.toLong(), written)
        val full = written.get(ValueLayout.JAVA_LONG, 0L)
        val copied = minOf(full, capacity.toLong())
        if (copied > 0) MemorySegment.copy(segment, ValueLayout.JAVA_BYTE, 0L, dst, offset, copied.toInt())
        return Statused(mapOpen(raw), full)
    }

    /** Reads the frame layout at `index` (end-of-stream gated for the animated formats). */
    fun frame(index: Int): Statused<KdcFrame> {
        checkOpen()
        val segment = kdc_frame.allocate(arena)
        val ops = kdc_frame()
        val raw = kdc_decoder_frame(decoder, index, segment)
        if (raw != kdc_status.KDC_INFO_READY) return Statused(mapOpen(raw), null)
        return Statused(
            mapOpen(raw),
            KdcFrame(
                x = ops.x(segment),
                y = ops.y(segment),
                width = ops.width(segment),
                height = ops.height(segment),
                durationMs = ops.duration_ms(segment),
                disposal = ops.disposal(segment),
                blend = ops.blend(segment),
                requiredFrame = ops.required_frame(segment),
            ),
        )
    }

    /** Reads the raw YUV plane layout of a JPEG (end-of-stream gated). */
    fun planes(): Statused<KdcPlanes> {
        checkOpen()
        val segment = kdc_planes.allocate(arena)
        val ops = kdc_planes()
        val raw = kdc_decoder_planes(decoder, segment)
        if (raw != kdc_status.KDC_INFO_READY) return Statused(mapOpen(raw), null)
        return Statused(
            mapOpen(raw),
            KdcPlanes(
                chroma = ops.chroma(segment),
                chromaWidth = ops.chroma_width(segment),
                chromaHeight = ops.chroma_height(segment),
                strideY = ops.stride_y(segment),
                strideU = ops.stride_u(segment),
                strideV = ops.stride_v(segment),
            ),
        )
    }

    /** Configures the session geometry; `Success` means configured (the C `kdc_status.KDC_INFO_READY`). */
    fun configure(output: Output = Output()): Status {
        checkOpen()
        val segment = kdc_output.allocate(arena)
        val ops = kdc_output()
        ops.frame(segment, output.frame)
        ops.max_width(segment, output.maxWidth)
        ops.max_height(segment, output.maxHeight)
        ops.premultiplied(segment, output.premultiplied)
        ops.crop_x(segment, output.cropX)
        ops.crop_y(segment, output.cropY)
        ops.crop_width(segment, output.cropWidth)
        ops.crop_height(segment, output.cropHeight)
        // The sampled row-skip factor (the row-skip plan's Task 1-2 surface):
        // 0/1 writes the exact unsampled behavior; the PNG/APNG sampled route
        // transmits the walk's divisor here (the routing resolves it alone —
        // the native refuses a factor together with a scale or a region).
        ops.sample_size(segment, output.sampleSize)
        return mapOpen(kdc_decoder_configure(decoder, segment))
    }

    /** The geometry a successful read would deliver right now. */
    fun outputSize(): Statused<KdcSize> {
        checkOpen()
        val width = arena.allocate(ValueLayout.JAVA_INT)
        val height = arena.allocate(ValueLayout.JAVA_INT)
        val raw = kdc_decoder_output_size(decoder, width, height)
        if (raw != kdc_status.KDC_INFO_READY) return Statused(mapOpen(raw), null)
        return Statused(
            mapOpen(raw),
            KdcSize(
                width = width.get(ValueLayout.JAVA_INT, 0L),
                height = height.get(ValueLayout.JAVA_INT, 0L),
            ),
        )
    }

    /**
     * Streaming RGBA read into `dst` (a `stride`-strided window of at most `maxRows` rows
     * starting at `dst[offset]`): at most one call's worth of rows per call, resuming where
     * the previous call stopped. The whole view is copied back after the call, byte-for-byte
     * with the C harness's buffer semantics (undelivered rows keep their fill).
     *
     * Status note: the CORRUPT branch of [mapDecode] splits ErrorInInput (PNG) from
     * InvalidInput using the format of the last READY `info()`; before any READY info the
     * flag defaults to non-PNG — irrelevant in practice, because a session whose info never
     * reached READY answers `NeedInput` here and cannot reach a CORRUPT verdict.
     */
    fun read(dst: ByteArray, stride: Int, maxRows: Int, offset: Int = 0): Statused<Int> {
        checkOpen()
        require(stride > 0) { "stride ($stride) must be > 0" }
        require(maxRows > 0) { "maxRows ($maxRows) must be > 0" }
        val size = dst.size - offset
        checkBounds(dst, offset, size)
        val segment = arena.allocate(size.toLong())
        MemorySegment.copy(dst, offset, segment, ValueLayout.JAVA_BYTE, 0L, size)
        val rows = arena.allocate(ValueLayout.JAVA_INT)
        val raw = kdc_decoder_read(decoder, segment, size.toLong(), stride.toLong(), maxRows, rows)
        val written = rows.get(ValueLayout.JAVA_INT, 0L)
        MemorySegment.copy(segment, ValueLayout.JAVA_BYTE, 0L, dst, offset, size)
        return Statused(mapDecode(raw, png = knownFormat == kdc_format.KDC_FORMAT_PNG.value.toInt()), written)
    }

    /** Raw YUV read of a JPEG: `y`/`u`/`v` are sized per [planes] (end-of-stream gated). */
    fun readPlanes(y: ByteArray, u: ByteArray, v: ByteArray): Status {
        checkOpen()
        val ySeg = arena.allocate(y.size.toLong())
        val uSeg = arena.allocate(u.size.toLong())
        val vSeg = arena.allocate(v.size.toLong())
        MemorySegment.copy(y, 0, ySeg, ValueLayout.JAVA_BYTE, 0L, y.size)
        MemorySegment.copy(u, 0, uSeg, ValueLayout.JAVA_BYTE, 0L, u.size)
        MemorySegment.copy(v, 0, vSeg, ValueLayout.JAVA_BYTE, 0L, v.size)
        val raw = kdc_decoder_read_planes(
            decoder, ySeg, y.size.toLong(), uSeg, u.size.toLong(), vSeg, v.size.toLong(),
        )
        MemorySegment.copy(ySeg, ValueLayout.JAVA_BYTE, 0L, y, 0, y.size)
        MemorySegment.copy(uSeg, ValueLayout.JAVA_BYTE, 0L, u, 0, u.size)
        MemorySegment.copy(vSeg, ValueLayout.JAVA_BYTE, 0L, v, 0, v.size)
        return mapDecode(raw, png = knownFormat == kdc_format.KDC_FORMAT_PNG.value.toInt())
    }

    /**
     * Frees the decoder and the arena together. Idempotent: the second close is a no-op
     * (the free-once guard is atomic, so concurrent [close] callers free exactly once;
     * methods after close throw).
     *
     * Thread affinity: the arena is confined to its creating thread. The decoder itself is
     * freed through an unrestricted address segment, so the NATIVE decoder is released
     * whatever thread calls close; a foreign-thread close then throws
     * [WrongThreadException] from the confined arena's close — and the WHOLE confined
     * arena (not just a staging segment) is left to the FFM cleaner, while the owner's
     * later close() is a silent no-op that never closes that arena eagerly. Only a close
     * on the creating thread closes the arena eagerly; session methods belong on the
     * creating thread.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            kdc_decoder_free(MemorySegment.ofAddress(decoder.address()))
        } finally {
            arena.close()
        }
    }

    internal companion object {
        /**
         * Loads [KodecLibrary] (once per process), then allocates the native decoder.
         * `kdc_decoder_new` returning NULL is the C contract's allocation failure: it surfaces
         * as [IllegalStateException] naming the failure (the arena is closed, nothing leaks).
         */
        fun open(): KodecSession {
            KodecLibrary.ensureLoaded()
            val arena = Arena.ofConfined()
            val decoder = kdc_decoder_new()
            if (decoder.address() == 0L) {
                arena.close()
                throw IllegalStateException("kdc_decoder_new returned NULL: decoder allocation failed")
            }
            return KodecSession(arena, decoder)
        }
    }
}
