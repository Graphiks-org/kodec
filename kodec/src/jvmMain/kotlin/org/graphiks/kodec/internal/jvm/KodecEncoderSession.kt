package org.graphiks.kodec.internal.jvm

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.io.Buffer
import kotlinx.io.RawSink
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ChromaSubsampling
import org.graphiks.kodec.ColorProfile
import org.graphiks.kodec.EncodeError
import org.graphiks.kodec.EncodeOptions
import org.graphiks.kodec.ImageEncodingException
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.JpegAlpha
import org.graphiks.kodec.KodecException
import org.graphiks.kodec.PixelFormat
import org.graphiks.kodec.PngFilter
import org.graphiks.kodec.internal.jvm.generated.kdc_encoder_finish
import org.graphiks.kodec.internal.jvm.generated.kdc_encoder_free
import org.graphiks.kodec.internal.jvm.generated.kdc_encoder_new
import org.graphiks.kodec.internal.jvm.generated.kdc_encoder_read
import org.graphiks.kodec.internal.jvm.generated.kdc_encoder_write
import org.graphiks.kodec.internal.jvm.generated.kdc_format
import org.graphiks.kodec.internal.jvm.generated.kdc_status

/**
 * Kotlin wrapper over one C encoder session (`kdc_encoder_new` … `kdc_encoder_free`).
 *
 * Lifetime: [KodecEncoderSession.open] allocates a confined [Arena] per encode (the decoder
 * session's discipline); [close] runs `kdc_encoder_free` and closes the arena together.
 * Closing twice is safe — the second close is a no-op; every method after close throws
 * [IllegalStateException]. The native encoder's own teardown (`kdc_encoder_free`) is
 * exception-safe in C (B1/B6: the error managers and pools are destroyed on every path),
 * so a mid-encode throw still releases everything through the `finally` of
 * [KodecEncoder.encode].
 *
 * Profile pass-through (spec §6.6 #12; the native engine implements the chunk writing):
 * [ColorProfile.Icc] bytes go as-is (`profile` non-NULL, `profile_size` = the byte count),
 * [ColorProfile.Srgb] is the (non-NULL, 0) sRGB wire convention (the native signals the
 * format's own sRGB mechanism — a PNG sRGB chunk; no byte is read), [ColorProfile.Untagged]
 * is (NULL, 0) — nothing. kodec never infers a profile.
 *
 * Options projection (mirrors kodec.h's per-format int32 layouts; the facade's pure
 * validation has already range-checked every value before this session is built):
 * - PNG `[compression_level, filter]`: the level as-is; the filter maps
 *   ADAPTIVE→6 (the library's default heuristic, byte-identical to 5 for 8-bit RGB/A),
 *   NONE→0, SUB→1, UP→2, AVERAGE→3, PAETH→4.
 * - JPEG `[quality, chroma, progressive, alpha]`: quality as-is; the chroma subsampling's
 *   declaration order IS the native `kdc_chroma` order (S444→0, S422→1, S420→2, S440→3,
 *   S411→4, S410→5); progressive 0/1; the alpha policy COMPOSITE_ON_BLACK→0, REFUSE→1.
 * - WebP `[lossless, quality]`: 0/1 and the quality as-is.
 *
 * Status space: `kdc_encoder_write` answers `KDC_INFO_READY` when rows are accepted;
 * `kdc_encoder_read` answers READY (bytes pulled), `KDC_NEED_INPUT` (nothing buffered,
 * stream not finished) or `KDC_FRAME_DONE` (finished and drained); `kdc_encoder_finish`
 * answers `KDC_FRAME_DONE`. The failures are sticky (the native latches OOM and the JPEG
 * alpha refusal) and repeat — the first one surfaces through [KodecEncoder.failure].
 */
internal class KodecEncoderSession private constructor(
    private val arena: Arena,
    private val encoder: MemorySegment,
) : AutoCloseable {

    /** Free-once guard, safe under concurrent [close] callers (the decoder session's guard). */
    private val closed = AtomicBoolean(false)

    /** The sum of every arena allocation this session made (the bounded-footprint probe). */
    private var allocatedBytes: Long = 0L

    /** One shared pull staging segment: a read never allocates (bounded pull discipline). */
    private val readStaging: MemorySegment = arena.allocate(READ_CHUNK_BYTES.toLong()).also {
        allocatedBytes += READ_CHUNK_BYTES
    }

    /** The `size_t* written` out-parameter of `kdc_encoder_read`. */
    private val writtenPtr: MemorySegment = arena.allocate(ValueLayout.JAVA_LONG).also {
        allocatedBytes += ValueLayout.JAVA_LONG.byteSize()
    }

    /** One reusable push staging segment, lazily sized to the largest block so far:
     *  the native footprint of the whole encode is O(block), never O(image). */
    private var writeStaging: MemorySegment? = null

    private var writeStagingSize: Long = 0L

    /** The total arena bytes this session has allocated (the structural bound assertion). */
    internal fun arenaAllocatedBytes(): Long = allocatedBytes

    private fun checkOpen() {
        check(!closed.get()) { "kodec encoder session is closed" }
    }

    private fun checkBounds(array: ByteArray, offset: Int, length: Int) {
        require(offset >= 0) { "offset ($offset) must be >= 0" }
        require(length >= 0) { "length ($length) must be >= 0" }
        require(length <= array.size - offset) {
            "offset ($offset) + length ($length) exceed the array size (${array.size})"
        }
    }

    /**
     * Pushes one block of whole RGBA rows (kodec.h: row r starts at `rgba + r*stride` and
     * needs `width*4` bytes; `size` must be `(rows-1)*stride + width*4` — exactly what the
     * caller passes, and the native re-checks it). `KDC_INFO_READY` means accepted.
     */
    fun writeRows(rgba: ByteArray, offset: Int, byteCount: Int, stride: Int, rows: Int): Status {
        checkOpen()
        require(stride > 0) { "stride ($stride) must be > 0" }
        require(rows > 0) { "rows ($rows) must be > 0" }
        require(byteCount >= (rows - 1) * stride + 4) {
            "byteCount ($byteCount) is short of the declared rows × stride geometry"
        }
        checkBounds(rgba, offset, byteCount)
        // The reused staging: the first push sizes it (the driver's first block is the
        // largest — later blocks are the same size or the remainder), a bigger block
        // grows it (the old segment stays in the confined arena until close — rare by
        // construction). Steady state: no allocation, one JVM copy into the same segment.
        val staging = writeStaging
        val segment = if (staging != null && byteCount.toLong() <= writeStagingSize) {
            staging
        } else {
            arena.allocate(byteCount.toLong()).also {
                allocatedBytes += byteCount
                writeStaging = it
                writeStagingSize = byteCount.toLong()
            }
        }
        MemorySegment.copy(rgba, offset, segment, ValueLayout.JAVA_BYTE, 0, byteCount)
        return statusOf(kdc_encoder_write(encoder, segment, byteCount.toLong(), stride.toLong(), rows))
    }

    /**
     * Pulls up to `capacity` encoded bytes into `dst[offset…]`; the value is the total byte
     * count pulled (0 only for a NEED_INPUT/FRAME_DONE verdict). Any capacity is safe: the
     * native is asked at most [READ_CHUNK_BYTES] per call (the staging segment's exact size
     * — it can never be over-read), and the caller's buffer fills through repeated bounded
     * pulls until it is full or the stream answers NEED_INPUT (nothing buffered) or
     * FRAME_DONE (finished and drained). A READY ask always makes progress (the native
     * guarantees ≥ 1 byte), so the loop terminates.
     */
    fun read(dst: ByteArray, offset: Int = 0, capacity: Int = dst.size - offset): Statused<Int> {
        checkOpen()
        checkBounds(dst, offset, capacity)
        require(capacity > 0) { "capacity ($capacity) must be > 0" }
        var total = 0
        while (total < capacity) {
            val ask = minOf(capacity - total, READ_CHUNK_BYTES)
            val raw = statusOf(kdc_encoder_read(encoder, readStaging, ask.toLong(), writtenPtr))
            val written = writtenPtr.get(ValueLayout.JAVA_LONG, 0L)
            require(written in 0L..ask.toLong()) {
                "kdc_encoder_read wrote $written bytes into a $ask-byte window (contract violation)"
            }
            if (raw == Status.InfoReady && written > 0L) {
                MemorySegment.copy(readStaging, ValueLayout.JAVA_BYTE, 0L, dst, offset + total, written.toInt())
                total += written.toInt()
            } else {
                // NEED_INPUT (nothing buffered) or FRAME_DONE (drained): the pull verdict.
                return Statused(raw, total)
            }
        }
        return Statused(Status.InfoReady, total)
    }

    /** Completes the stream; `KDC_FRAME_DONE` means complete (the buffered bytes stay pullable). */
    fun finish(): Status {
        checkOpen()
        return statusOf(kdc_encoder_finish(encoder))
    }

    /**
     * Frees the encoder and the arena together. Idempotent: the second close is a no-op
     * (the free-once guard is atomic); methods after close throw.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            kdc_encoder_free(MemorySegment.ofAddress(encoder.address()))
        } finally {
            arena.close()
        }
    }

    internal companion object {
        /** The sessions opened since process start — the ordering tests' "no session was
         *  created" observable (an invalid request must leave this counter untouched). */
        internal val sessionsOpened = java.util.concurrent.atomic.AtomicInteger(0)

        /** The drain/chunk staging size (64 KiB — one JVM-side copy per chunk). */
        const val READ_CHUNK_BYTES: Int = 64 * 1024

        /** The row-block staging target (256 KiB of pixels per push — one native call per block). */
        const val WRITE_BLOCK_BYTES: Int = 256 * 1024

        /**
         * Loads [KodecLibrary] (once per process), then builds the native session.
         * `kdc_encoder_new` returning NULL is the C contract's allocation failure: it
         * surfaces as [ImageEncodingException] with [EncodeError.INTERNAL] naming the
         * failure (the arena is closed, nothing leaks). A contract refusal is never
         * NULL — the session's first write/finish answers the mapped status.
         */
        fun open(
            format: ImageFormat,
            width: Int,
            height: Int,
            hasAlpha: Boolean,
            profile: ColorProfile,
            options: EncodeOptions,
        ): KodecEncoderSession {
            KodecLibrary.ensureLoaded()
            val arena = Arena.ofConfined()
            try {
                val formatCode = when (format) {
                    ImageFormat.PNG -> kdc_format.KDC_FORMAT_PNG.value.toInt()
                    ImageFormat.JPEG -> kdc_format.KDC_FORMAT_JPEG.value.toInt()
                    ImageFormat.WEBP -> kdc_format.KDC_FORMAT_WEBP.value.toInt()
                    else -> throw ImageEncodingException(
                        EncodeError.UNSUPPORTED_FORMAT,
                        "$format has no encoder",
                        null,
                    )
                }
                // The §6.6 #12 pass-through (see the class KDoc). Srgb allocates one byte
                // it never hands over: a NON-NULL pointer with size 0 is the wire
                // convention; the native reads nothing.
                var profileSize = 0L
                val profileSegment = when (profile) {
                    is ColorProfile.Icc -> {
                        val bytes = profile.bytes()
                        profileSize = bytes.size.toLong()
                        val segment = if (bytes.isEmpty()) arena.allocate(1L) else arena.allocate(profileSize)
                        if (!bytes.isEmpty()) {
                            MemorySegment.copy(bytes, 0, segment, ValueLayout.JAVA_BYTE, 0, bytes.size)
                        }
                        segment
                    }
                    is ColorProfile.Srgb -> arena.allocate(1L)
                    is ColorProfile.Untagged -> MemorySegment.NULL
                }
                val projected = projectOptions(format, options)
                val optionsSegment = arena.allocate((projected.size * 4).toLong())
                projected.forEachIndexed { index, value ->
                    optionsSegment.set(ValueLayout.JAVA_INT, (index * 4).toLong(), value)
                }
                val encoder = kdc_encoder_new(
                    formatCode,
                    width,
                    height,
                    if (hasAlpha) 1 else 0,
                    profileSegment,
                    profileSize,
                    optionsSegment,
                    projected.size,
                )
                sessionsOpened.incrementAndGet()
                if (encoder.address() == 0L) {
                    newReturnedNull(format, width, height, hasAlpha, profileSize)
                }
                return KodecEncoderSession(arena, encoder)
            } catch (t: Throwable) {
                arena.close()
                throw t
            }
        }

        /** The per-format options projection (see the class KDoc for the tables). */
        internal fun projectOptions(format: ImageFormat, options: EncodeOptions): IntArray {
            if ((format == ImageFormat.PNG) != (options is EncodeOptions.Png) ||
                (format == ImageFormat.JPEG) != (options is EncodeOptions.Jpeg) ||
                (format == ImageFormat.WEBP) != (options is EncodeOptions.Webp)
            ) {
                throw KodecException(
                    "kodec encoder contract violation (please report): $format paired with ${options::class.simpleName} " +
                        "options (the facade's validation must run first)",
                )
            }
            return when (format) {
                ImageFormat.PNG -> intArrayOf(
                    (options as EncodeOptions.Png).compressionLevel,
                    options.filter.nativeCode(),
                )
                ImageFormat.JPEG -> intArrayOf(
                    (options as EncodeOptions.Jpeg).quality,
                    options.chromaSubsampling.nativeCode(),
                    if (options.progressive) 1 else 0,
                    options.alpha.nativeCode(),
                )
                else -> {
                    val webp = options as EncodeOptions.Webp
                    intArrayOf(if (webp.lossless) 1 else 0, webp.quality)
                }
            }
        }

        /**
         * The C contract's NULL from `kdc_encoder_new`: the session allocation failed
         * (the §6.5 amendment — an unexpected internal condition, INTERNAL, the message
         * naming the request state; the arena is closed by [open]'s catch before this
         * surfaces). Extracted so the mapping is unit-pinnable — unreachable in
         * practice (an allocation failure only).
         */
        internal fun newReturnedNull(
            format: ImageFormat,
            width: Int,
            height: Int,
            hasAlpha: Boolean,
            profileSize: Long,
        ): Nothing = throw ImageEncodingException(
            EncodeError.INTERNAL,
            "kdc_encoder_new returned NULL for $format ${width}x${height} " +
                "has_alpha=${if (hasAlpha) 1 else 0} profile=$profileSize bytes: " +
                "the session allocation failed (the arena is closed, nothing leaks)",
            null,
        )

        private fun PngFilter.nativeCode(): Int = when (this) {
            PngFilter.ADAPTIVE -> 6
            PngFilter.NONE -> 0
            PngFilter.SUB -> 1
            PngFilter.UP -> 2
            PngFilter.AVERAGE -> 3
            PngFilter.PAETH -> 4
        }

        /** The declaration order happens to be the wire order today; the explicit
         *  mapping keeps a reordered source enum from silently flipping 422/440. */
        private fun ChromaSubsampling.nativeCode(): Int = when (this) {
            ChromaSubsampling.S444 -> 0
            ChromaSubsampling.S422 -> 1
            ChromaSubsampling.S420 -> 2
            ChromaSubsampling.S440 -> 3
            ChromaSubsampling.S411 -> 4
            ChromaSubsampling.S410 -> 5
        }

        private fun JpegAlpha.nativeCode(): Int = when (this) {
            JpegAlpha.COMPOSITE_ON_BLACK -> 0
            JpegAlpha.REFUSE -> 1
        }
    }
}

/**
 * The encode driver behind the JVM actuals: one [KodecEncoderSession] per encode (the
 * confined arena dies with it), the pixels pushed in bounded row blocks, the stream
 * finished, then drained through the session's shared staging — never a signal, never a
 * half-closed session (the `finally` frees the native state whatever the outcome).
 *
 * The pixels are pushed AS-IS: straight (UNPREMULTIPLIED) alpha is the assumed semantics,
 * BGRA rows are swapped to RGBA here, and a [AlphaMode.PREMULTIPLIED] image is the
 * caller's conversion duty (documented on the facade). [AlphaMode.OPAQUE] encodes
 * has_alpha = 0 (the native builds RGB and ignores the fourth byte); any other mode
 * encodes has_alpha = 1.
 */
internal object KodecEncoder {

    /**
     * The native encoder statuses → the public [EncodeError] surface (the mapping table,
     * per the §6.5 amendment): INVALID_OPTIONS → INVALID_OPTIONS (defense in depth — the
     * facade validates first); UNSUPPORTED (the JPEG alpha refusal latch) and LIMIT (a
     * dimension guard) → UNSUPPORTED_INPUT; the sticky OUT_OF_MEMORY latch →
     * OUT_OF_MEMORY with an [OutOfMemoryError] cause; every other status is unreachable
     * through a correct facade and surfaces as a plain [KodecException] "please report".
     * The NULL-from-`kdc_encoder_new` path is [newReturnedNull] → INTERNAL.
     */
    internal fun failure(status: Status, detail: String): Nothing = when (status) {
        Status.InvalidOptions -> throw ImageEncodingException(
            EncodeError.INVALID_OPTIONS,
            "the native encoder rejected the options (the facade validates first — defense in depth): $detail",
            null,
        )
        Status.Unsupported -> throw ImageEncodingException(
            EncodeError.UNSUPPORTED_INPUT,
            "the image cannot be encoded as requested (refused by the native encoder): $detail",
            null,
        )
        Status.Limit -> throw ImageEncodingException(
            EncodeError.UNSUPPORTED_INPUT,
            "the image exceeds the encoder's dimension guard: $detail",
            null,
        )
        Status.OutOfMemory -> throw ImageEncodingException(
            EncodeError.OUT_OF_MEMORY,
            "the native encoder ran out of memory (KDC_OUT_OF_MEMORY — sticky for this session; re-encoding may succeed)",
            OutOfMemoryError("KDC_OUT_OF_MEMORY (kodec native encoder)"),
        )
        else -> throw KodecException(
            "kodec encoder contract violation (please report): status $status: $detail",
        )
    }

    /** The encoded bytes of one image (the ByteArray overload's accumulation). */
    internal fun encode(
        pixels: ByteArray,
        width: Int,
        height: Int,
        pixelFormat: PixelFormat,
        alphaMode: AlphaMode,
        profile: ColorProfile,
        format: ImageFormat,
        options: EncodeOptions,
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        encode(pixels, width, height, pixelFormat, alphaMode, profile, format, options) { bytes, count ->
            out.write(bytes, 0, count)
        }
        return out.toByteArray()
    }

    /** One image streamed into [sink] (written per chunk, flushed at the end; never closed). */
    internal fun encode(
        pixels: ByteArray,
        width: Int,
        height: Int,
        pixelFormat: PixelFormat,
        alphaMode: AlphaMode,
        profile: ColorProfile,
        format: ImageFormat,
        options: EncodeOptions,
        sink: RawSink,
    ) {
        encode(pixels, width, height, pixelFormat, alphaMode, profile, format, options) { bytes, count ->
            val buffer = Buffer()
            buffer.write(bytes, 0, count)
            sink.write(buffer, count.toLong())
        }
        // The §6.5 flush contract: written, then flushed — never closed. A
        // flush failure is the caller's sink error and propagates unwrapped.
        sink.flush()
    }

    /** The shared pipeline; [emit] receives every drained chunk. */
    private inline fun encode(
        pixels: ByteArray,
        width: Int,
        height: Int,
        pixelFormat: PixelFormat,
        alphaMode: AlphaMode,
        profile: ColorProfile,
        format: ImageFormat,
        options: EncodeOptions,
        emit: (bytes: ByteArray, count: Int) -> Unit,
    ) {
        // An empty Icc profile is a caller bug (hand construction only — a decode never
        // yields one): passing it would silently become the sRGB wire convention. Pinned:
        // refuse, never reinterpret (see the task report).
        if (profile is ColorProfile.Icc && profile.bytes().isEmpty()) {
            throw ImageEncodingException(
                EncodeError.UNSUPPORTED_INPUT,
                "the ICC profile carries no bytes (an empty profile cannot be embedded)",
                null,
            )
        }
        val stride = width * pixelFormat.bytesPerPixel
        val session = KodecEncoderSession.open(
            format, width, height,
            hasAlpha = alphaMode != AlphaMode.OPAQUE,
            profile = profile,
            options = options,
        )
        try {
            // Push the rows in bounded blocks (one staging ByteArray reused JVM-side).
            val rowsPerBlock = maxOf(1, KodecEncoderSession.WRITE_BLOCK_BYTES / stride)
            val block = ByteArray(rowsPerBlock * stride)
            val swap = pixelFormat == PixelFormat.BGRA_8888
            var row = 0
            while (row < height) {
                val rows = minOf(rowsPerBlock, height - row)
                fillBlock(block, pixels, swap, row, rows, stride)
                val status = session.writeRows(block, 0, rows * stride, stride, rows)
                if (status != Status.InfoReady) {
                    failure(status, "while pushing rows $row..${row + rows}")
                }
                row += rows
            }
            // Finish: the whole-frame encoders (WebP, JPEG) commit their bytes here.
            val finished = session.finish()
            if (finished != Status.FrameDone) {
                failure(finished, "while finishing the stream")
            }
            // Drain: successive pulls concatenate the exact encoded stream. A read may
            // answer FRAME_DONE with the final bytes in hand (the stream drained inside
            // the read loop) — emit whatever arrived, then honor the verdict.
            // NEED_INPUT after a successful finish is a contract violation (post-finish
            // reads answer READY or FRAME_DONE only).
            val chunk = ByteArray(KodecEncoderSession.READ_CHUNK_BYTES)
            while (true) {
                val pulled = session.read(chunk)
                val count = requireNotNull(pulled.value)
                if (count > 0) emit(chunk, count)
                when (pulled.status) {
                    Status.InfoReady -> continue
                    Status.FrameDone -> return
                    Status.NeedInput -> throw KodecException(
                        "kodec encoder contract violation (please report): NEED_INPUT after a successful finish",
                    )
                    else -> failure(pulled.status, "while pulling the encoded bytes")
                }
            }
        } finally {
            session.close()
        }
    }

    /** Fills one row block: a direct copy for RGBA rows, an R/B swap for BGRA rows. */
    private fun fillBlock(block: ByteArray, pixels: ByteArray, swap: Boolean, startRow: Int, rows: Int, stride: Int) {
        val srcStart = startRow * stride
        val byteCount = rows * stride
        if (!swap) {
            System.arraycopy(pixels, srcStart, block, 0, byteCount)
            return
        }
        var src = srcStart
        var dst = 0
        for (r in 0 until rows) {
            for (x in 0 until stride step 4) {
                block[dst] = pixels[src + 2] // red
                block[dst + 1] = pixels[src + 1] // green
                block[dst + 2] = pixels[src] // blue
                block[dst + 3] = pixels[src + 3] // alpha
                src += 4
                dst += 4
            }
        }
    }
}
