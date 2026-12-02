package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The pure-Kotlin GIF engine (design §6.2/§6.5): the WHOLE file is consumed at open * (the D6 ruling for GIF — the frame table and the loop count are only known at the
 * trailer), so the bytes are cached into memory in bounded, read-driven steps (the
 * ICO discipline: growth ∝ bytes actually read; an EOF-capped cache decodes its
 * prefix truthfully).
 *
 * **Structure** (GIF89a spec, §7-§23): header/version (`GIF87a`/`GIF89a` — both
 * legal), logical screen descriptor (global color table flag/size, background index,
 * aspect), then blocks: application extensions (`NETSCAPE2.0`/`ANIMEXTS1.0` → the
 * loop count), graphic control extensions (disposal, delay, transparency), comment
 * and plain-text extensions (skipped, bounded by EOF), image descriptors (local
 * color table, interlace, LZW minimum code size + data sub-blocks) and the trailer.
 * The frame table is complete at the trailer; a file truncated before it simply has
 * the frames parsed so far (the decode-the-prefix discipline).
 *
 * **LZW** (GIF89a spec §22, "LZW Compression"): variable code width from
 * `minCodeSize + 1` up to 12 bits, codes packed LSB-first within each byte (the
 * spec's packing: "the code is placed in the byte starting at the least significant
 * bit" — the first code occupies the low bits of the first data byte), clear =
 * `1 << minCodeSize`, EOI = clear + 1, the dictionary rebuilt on clear, growth when
 * `nextCode` reaches `1 << width`, saturation at 4096 (no growth until a clear).
 * Anti-loop: the decoder emits at most the frame's declared pixel count (writing
 * beyond it is corruption, not a clamp), and every code read is bounds-checked.
 *
 * **Composition** (design §6.2/§6.5): one canvas, `width×height` from the logical
 * screen. A frame paints its rect over the canvas: `SOURCE` blend with the declared
 * transparent index as the only per-pixel blend (GIF has no partial blending — the
 * §6.5 `OVER` maps to exactly this; `SOURCE` is the frame overwrite). Disposal
 * applies when advancing past a frame: `NONE`/`DO_NOT_DISPOSE` keeps the canvas;
 * `TO_BACKGROUND` fills the frame's rect with the transparent color when that
 * frame's GCE declares transparency, otherwise with the background color index
 * (the classic subtlety, pinned to common practice — browsers/Wuffs restore to
 * *transparent* under a declared transparency); `RESTORE_PREVIOUS` restores the
 * canvas as it was before the frame painted (the one canvas-sized snapshot the
 * format inherently requires; §6.2's "never memory beyond one canvas" holds for
 * every other case). Frames are crop-composed to the canvas (mainstream practice
 * for rects exceeding the screen); the LZW stream still decodes the full declared
 * rect, so a corrupt stream cannot escape the bounds.
 *
 * **Frames** (design §6.2): `frameCount` = the image count (1 if static), any-order
 * reads over the single canvas — requesting an earlier frame REPLAYS the animation
 * from frame 0 (the nearest independent frame; replaying is a time cost, never
 * memory beyond the one canvas) and the delivered bytes are independent of the
 * request order. Out-of-range frames answer [EngineStatus.InvalidArgument].
 *
 * **repetitionCount** (design §6.5 «nombre de lectures supplémentaires ; -1 :
 * sans fin»): no `NETSCAPE2.0` block → 0 (play once); a NETSCAPE loop of 0 →
 * −1 (endless); a loop of N ≥ 1 → N additional plays (the pinned mapping — the
 * capture constrains absent → 0 and loop 0 → −1; see the task-4 report for the
 * flagged N ≥ 1 ambiguity).
 *
 * **Truncation/corruption** (the ICO decode-the-prefix discipline): a truncated
 * file opens and every fully-present frame renders byte-complete; a frame whose
 * LZW data ends early renders its decoded prefix and settles `IncompleteInput`
 * with the full canvas lift; an undefined LZW code or a pixel overflow settles
 * `InvalidInput` (corruption). Once the chain is broken, deeper frames cannot
 * render and settle with the same verdict.
 */
internal class GifEngine private constructor(
    override val width: Int,
    override val height: Int,
    private val globalPalette: IntArray?,
    private val backgroundColorIndex: Int,
    private val frames: List<FrameTable>,
    internal val repetitionCount: Int,
) : ImageEngine {

    /** One parsed image: geometry, palette, GCE facts and the LZW data extent. */
    private class FrameTable(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val interlaced: Boolean,
        val palette: IntArray?,
        val transparentIndex: Int, // -1 = none
        val disposal: Int, // 0/1/2/3 per the spec
        val duration: Duration,
        val minCodeSize: Int,
        val lzwData: ByteArray,
    )

    override val format: ImageFormat = ImageFormat.GIF

    /** GIF frames declare transparency (the AND of mask and palette entries). */
    override val alphaMode: AlphaMode = AlphaMode.UNPREMULTIPLIED

    override val frameCount: Int = frames.size

    /** The ONE canvas (design §6.2): ARGB ints, reflecting [canvasFrame] when ≥ 0. */
    private val canvas = IntArray(width * height)

    /** Which frame's visible image the canvas holds (−1 = the transparent initial state). */
    private var canvasFrame = -1

    /** The last frame rendered (the decode pointer; a backward read replays from 0). */
    private var decodedThrough = -1

    /** The RESTORE_PREVIOUS snapshot (the one inherent extra canvas; see the KDoc). */
    private var savedCanvas: IntArray? = null

    /** The verdict that broke the dependency chain (deeper frames cannot render). */
    private var chainBroken: EngineStatus? = null

    /** The delivery cursors and latched verdicts, per frame. */
    private val cursors = IntArray(frameCount)
    private val latches = arrayOfNulls<EngineStatus>(frameCount)

    override fun read(frame: Int, dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead {
        if (frame < 0 || frame >= frameCount) {
            return EngineRead(EngineStatus.InvalidArgument, 0)
        }
        if (maxRows < 1) return EngineRead(EngineStatus.InvalidArgument, 0)
        latches[frame]?.let { return EngineRead(it, 0) } // terminal repeat: rows = 0
        if (chainBroken != null && frame > decodedThrough) {
            // The dependency chain broke before this frame: it cannot render.
            latches[frame] = chainBroken
            return settle(frame, dst, offset, stride, chainBroken!!)
        }
        if (canvasFrame != frame) {
            if (canvasFrame > frame || canvasFrame == -1) {
                // Replay from frame 0 (the nearest independent frame; §6.2).
                canvas.fill(0)
                canvasFrame = -1
                savedCanvas = null
            }
            while (canvasFrame < frame) {
                val failure = renderNext()
                if (failure != null) {
                    chainBroken = failure
                    latches[frame] = failure
                    return settle(frame, dst, offset, stride, failure)
                }
            }
        }
        // Serve the canvas rows with the native protocol shape.
        var written = 0
        while (cursors[frame] < height && written < maxRows) {
            writeCanvasRow(dst, offset + written * stride, cursors[frame])
            cursors[frame]++
            written++
        }
        if (cursors[frame] >= height) {
            latches[frame] = EngineStatus.Done
            return EngineRead(EngineStatus.Done, written) // the final delivery
        }
        return EngineRead(EngineStatus.Rows, written) // progress; call again
    }

    /** Writes one canvas row as RGBA bytes (the engine-wide row order, like BMP/ICO). */
    private fun writeCanvasRow(dst: ByteArray, at: Int, row: Int) {
        for (x in 0 until width) {
            val c = canvas[row * width + x]
            val o = at + x * 4
            dst[o] = ((c shr 16) and 0xFF).toByte()
            dst[o + 1] = ((c shr 8) and 0xFF).toByte()
            dst[o + 2] = (c and 0xFF).toByte()
            dst[o + 3] = ((c shr 24) and 0xFF).toByte()
        }
    }

    /**
     * Renders the next frame after [decodedThrough] into the canvas (its disposal is
     * applied lazily, when the NEXT frame renders). Returns the failure verdict —
     * `null` when the frame rendered completely. A failure still advances the state:
     * the frame's decoded prefix is the canvas (ACCEPT_PARTIAL), deeper frames cannot
     * render ([chainBroken]).
     */
    private fun renderNext(): EngineStatus? {
        val next = canvasFrame + 1 // the canvas state machine's cursor (a replay resets it)
        val frame = frames[next]
        if (canvasFrame >= 0) {
            when (frames[canvasFrame].disposal) {
                DISPOSAL_TO_BACKGROUND ->
                    if (frames[canvasFrame].transparentIndex >= 0) {
                        fillRect(frames[canvasFrame], TRANSPARENT)
                    } else {
                        fillRect(frames[canvasFrame], backgroundColor())
                    }
                DISPOSAL_RESTORE_PREVIOUS -> savedCanvas?.copyInto(canvas)
            }
            savedCanvas = null
        }
        if (frame.disposal == DISPOSAL_RESTORE_PREVIOUS) {
            savedCanvas = canvas.copyOf()
        }
        val indices = ByteArray(frame.width * frame.height)
        val decoded = GifLzw.decode(frame.lzwData, frame.minCodeSize, indices)
        val ordered = if (frame.interlaced) deInterlace(indices, frame.width, frame.height) else indices
        paint(frame, ordered, frame.transparentIndex)
        decodedThrough = maxOf(decodedThrough, next)
        canvasFrame = next
        return when (decoded) {
            true -> null // the frame completed (EOI or the exact pixel count)
            false -> EngineStatus.IncompleteInput // the data ended first: truthful partial
            null -> EngineStatus.InvalidInput // an undefined code / pixel overflow: corruption
        }
    }

    /**
     * The GIF interlace passes (GIF89a spec: rows 8/8/4/2/1 apart per pass starting
     * at 0/4/2/1): the stream stores rows in pass order — re-lay them sequentially.
     */
    private fun deInterlace(indices: ByteArray, width: Int, height: Int): ByteArray {
        val fixed = ByteArray(indices.size)
        var streamRow = 0
        for ((start, step) in listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2)) {
            var canvasRow = start
            while (canvasRow < height) {
                indices.copyInto(fixed, canvasRow * width, streamRow * width, streamRow * width + width)
                streamRow++
                canvasRow += step
            }
        }
        return fixed
    }

    private fun backgroundColor(): Int {
        val palette = globalPalette ?: return TRANSPARENT
        return if (backgroundColorIndex in palette.indices) palette[backgroundColorIndex] else TRANSPARENT
    }

    private fun fillRect(frame: FrameTable, color: Int) {
        val left = frame.left.coerceIn(0, width)
        val top = frame.top.coerceIn(0, height)
        val right = (frame.left + frame.width).coerceIn(0, width)
        val bottom = (frame.top + frame.height).coerceIn(0, height)
        for (y in top until bottom) {
            for (x in left until right) {
                canvas[y * width + x] = color
            }
        }
    }

    /** Paints the frame's pixels (SOURCE blend; the transparent index keeps canvas). */
    private fun paint(frame: FrameTable, indices: ByteArray, transparentIndex: Int) {
        val palette = frame.palette ?: globalPalette ?: return
        for (y in 0 until frame.height) {
            val canvasY = frame.top + y
            if (canvasY < 0 || canvasY >= height) continue
            for (x in 0 until frame.width) {
                val canvasX = frame.left + x
                if (canvasX < 0 || canvasX >= width) continue
                val index = indices[y * frame.width + x].toInt() and 0xFF
                if (index == transparentIndex) continue // transparency: keep the canvas
                canvas[canvasY * width + canvasX] = if (index < palette.size) {
                    palette[index]
                } else {
                    0xFF shl 24 // an out-of-palette index: opaque black (design §6.5)
                }
            }
        }
    }

    override fun restart(frame: Int) {
        if (frame < 0 || frame >= frameCount) return // out-of-range: guarded at read
        cursors[frame] = 0
        latches[frame] = null
    }

    /**
     * The settled lift (the ICO/`IncompleteInput` semantics): the whole canvas —
     * a GIF frame is canvas-based, so every row lifts (partial pixels included) —
     * latched, repeating `rows = 0` until [restart].
     */
    private fun settle(frame: Int, dst: ByteArray, offset: Int, stride: Int, verdict: EngineStatus): EngineRead {
        var placed = 0
        for (row in cursors[frame] until height) {
            writeCanvasRow(dst, offset + placed * stride, row)
            placed++
        }
        cursors[frame] = height
        latches[frame] = verdict
        return EngineRead(verdict, height)
    }

    override fun close() {
        // The cached file and canvas are plain arrays: nothing to release.
    }

    companion object {

        /** The disposal verbs (GIF89a spec §23). */
        private const val DISPOSAL_NONE = 0
        private const val DISPOSAL_TO_BACKGROUND = 2
        private const val DISPOSAL_RESTORE_PREVIOUS = 3

        /** The fully transparent ARGB pixel (the initial canvas and mask fill). */
        private const val TRANSPARENT = 0

        /** The decoded-canvas budget (§6.6 #11: products checked in Long → `Limit`). */
        private const val MAX_SCREEN_BYTES = 1L shl 28 // 256 MiB of RGBA

        fun matches(prefix: ByteArray): Boolean = prefix.size >= 6 && (
            prefix.copyOfRange(0, 6).contentEquals("GIF87a".toByteArray(Charsets.US_ASCII)) ||
                prefix.copyOfRange(0, 6).contentEquals("GIF89a".toByteArray(Charsets.US_ASCII))
            )

        fun open(source: RawSource, scratch: Buffer): EngineOpen {
            // D6 for GIF: the WHOLE file is consumed at open (the frame table and the
            // loop count are only known at the trailer). The cache grows in bounded
            // steps as bytes arrive; an EOF-capped cache decodes its prefix (RR2/RR1
            // discipline from the ICO engine).
            var cache = ByteArray(0)
            var filled = 0L
            read@ while (true) {
                if (filled >= cache.size) cache = cache.copyOf((filled + 65536L).toInt())
                val n = source.readAtMostTo(scratch, cache.size.toLong() - filled)
                if (n <= 0L) break@read
                var moved = 0L
                while (moved < n) {
                    // At most one segment moves per call (kotlinx-io): loop on the
                    // RETURN value — crediting `take` would leave zero gaps.
                    val take = minOf(n - moved, scratch.size).toInt()
                    val got = scratch.readAtMostTo(cache, filled.toInt(), filled.toInt() + take)
                    if (got <= 0) break@read
                    filled += got
                    moved += got
                }
            }
            val file = cache.copyOf(filled.toInt())

            // Header + logical screen descriptor.
            if (file.size < 13) {
                return EngineOpen.Refused(EngineStatus.IncompleteInput, "the GIF header is truncated")
            }
            val version = file.copyOfRange(0, 6).toString(Charsets.US_ASCII)
            if (version != "GIF87a" && version != "GIF89a") {
                return EngineOpen.Refused(EngineStatus.InvalidInput, "the GIF magic is missing ($version)")
            }
            val width = u16(file, 6)
            val height = u16(file, 8)
            if (width <= 0 || height <= 0) {
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the GIF logical screen must be positive, got ${width}x$height",
                )
            }
            if (width.toLong() * 4L * height > MAX_SCREEN_BYTES) {
                return EngineOpen.Refused(
                    EngineStatus.Limit,
                    "the GIF canvas $width×$height exceeds the engine's budget (${MAX_SCREEN_BYTES / (1L shl 20)} MiB)",
                )
            }
            val globalPalette: IntArray?
            var backgroundIndex = 0
            var pos = 13
            if (file[10].toInt() and 0x80 != 0) {
                val entries = 2 shl (file[10].toInt() and 7)
                globalPalette = readPalette(file, pos, entries)
                    ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the GIF global color table is truncated")
                backgroundIndex = file[11].toInt() and 0xFF
                pos += entries * 3
            } else {
                globalPalette = null
            }

            // Block walk: the frame table + the loop count.
            val frames = ArrayList<FrameTable>()
            var pendingGce: Gce? = null
            var repetition = 0 // no NETSCAPE block: play once (design §6.5)
            var sawTrailer = false
            walk@ while (pos < file.size) {
                when (file[pos].toInt() and 0xFF) {
                    0x3B -> { sawTrailer = true; break@walk }
                    0x21 -> {
                        if (pos + 2 > file.size) break@walk // truncated mid-extension
                        val label = file[pos + 1].toInt() and 0xFF
                        var p = pos + 2
                        val chunks = ArrayList<ByteArray>()
                        while (p < file.size) {
                            val size = file[p].toInt() and 0xFF
                            if (size == 0) { p++; break }
                            if (p + 1 + size > file.size) { p = file.size; break }
                            chunks.add(file.copyOfRange(p + 1, p + 1 + size))
                            p += 1 + size
                        }
                        when (label) {
                            0xF9 -> if (chunks.isNotEmpty() && chunks[0].size >= 4) {
                                val gce = chunks[0]
                                pendingGce = Gce(
                                    disposal = (gce[0].toInt() shr 2) and 0x7,
                                    transparentIndex = if (gce[0].toInt() and 0x2 != 0) gce[3].toInt() and 0xFF else -1,
                                    delayHundredths = u16(gce, 1).toLong(),
                                )
                            }
                            0xFF -> if (chunks.isNotEmpty() && chunks[0].size >= 11 &&
                                (chunks[0].copyOfRange(0, 11).contentEquals("NETSCAPE2.0".toByteArray(Charsets.US_ASCII)) ||
                                    chunks[0].copyOfRange(0, 11).contentEquals("ANIMEXTS1.0".toByteArray(Charsets.US_ASCII)))
                            ) {
                                val app = chunks.getOrNull(1)
                                if (app != null && app.size >= 3 && app[0].toInt() == 1) {
                                    val loop = u16(app, 1)
                                    // The pinned mapping (the capture constrains loop 0 → −1
                                    // and absent → 0): a loop of N ≥ 1 = N additional plays
                                    // (Skia parity), flagged as ambiguous in the report.
                                    repetition = if (loop == 0) -1 else loop
                                }
                            }
                            else -> {} // comment (0xFE) / plain text (0x01): skipped, EOF-bounded
                        }
                        pos = p
                    }
                    0x2C -> {
                        if (pos + 10 > file.size) break@walk // truncated mid-descriptor
                        val left = u16(file, pos + 1)
                        val top = u16(file, pos + 3)
                        val frameWidth = u16(file, pos + 5)
                        val frameHeight = u16(file, pos + 7)
                        val packed = file[pos + 9].toInt() and 0xFF
                        pos += 10
                        val localPalette = if (packed and 0x80 != 0) {
                            val entries = 2 shl (packed and 7)
                            val table = readPalette(file, pos, entries) ?: return EngineOpen.Refused(
                                EngineStatus.IncompleteInput, "the GIF local color table is truncated",
                            )
                            pos += entries * 3
                            table
                        } else {
                            null
                        }
                        if (pos >= file.size) break@walk // truncated before the code size
                        val minCodeSize = file[pos].toInt() and 0xFF
                        if (minCodeSize < 2 || minCodeSize > 8) {
                            return EngineOpen.Refused(
                                EngineStatus.InvalidInput,
                                "the GIF LZW minimum code size must be 2..8, got $minCodeSize",
                            )
                        }
                        pos++
                        val start = pos
                        while (pos < file.size) {
                            val size = file[pos].toInt() and 0xFF
                            if (size == 0) { pos++; break }
                            pos += 1 + size
                        }
                        // The data extent is pos > start; the sub-block size bytes are
                        // hopped at decode time (the LZW data is one logical stream).
                        frames.add(
                            FrameTable(
                                left, top, frameWidth, frameHeight,
                                packed and 0x40 != 0,
                                localPalette,
                                pendingGce?.transparentIndex ?: -1,
                                pendingGce?.disposal ?: DISPOSAL_NONE,
                                (pendingGce?.delayHundredths ?: 0L).milliseconds * 10,
                                minCodeSize,
                                extractLzwData(file, start, pos),
                            ),
                        )
                        pendingGce = null
                    }
                    else -> return EngineOpen.Refused(
                        EngineStatus.InvalidInput,
                        "an unknown GIF block 0x${(file[pos].toInt() and 0xFF).toString(16)} at $pos",
                    )
                }
            }
            if (frames.isEmpty()) {
                return EngineOpen.Refused(EngineStatus.InvalidInput, "the GIF declares no images")
            }
            return EngineOpen.Ready(GifEngine(width, height, globalPalette, backgroundIndex, frames, repetition))
        }

        /** The GCE facts (the transparent index is −1 when the flag is absent). */
        private class Gce(val disposal: Int, val transparentIndex: Int, val delayHundredths: Long)

        private fun u16(file: ByteArray, at: Int): Int =
            (file[at].toInt() and 0xFF) or ((file[at + 1].toInt() and 0xFF) shl 8)

        /** The color table entries as ARGB ints (the spec's R, G, B triplets). */
        private fun readPalette(file: ByteArray, at: Int, entries: Int): IntArray? {
            if (at + entries * 3 > file.size) return null
            val palette = IntArray(entries)
            for (i in 0 until entries) {
                val o = at + i * 3
                palette[i] = (0xFF shl 24) or
                    ((file[o].toInt() and 0xFF) shl 16) or
                    ((file[o + 1].toInt() and 0xFF) shl 8) or
                    (file[o + 2].toInt() and 0xFF)
            }
            return palette
        }

        /** Concatenates the data sub-blocks between [start] and [end] (skipping sizes;
         *  clamped to the file — a truncated tail yields a short LZW stream). */
        private fun extractLzwData(file: ByteArray, start: Int, end: Int): ByteArray {
            val safeEnd = minOf(end, file.size)
            val out = ByteArray(safeEnd - start) // an upper bound; the sub-block sizes are hopped
            var read = start
            var written = 0
            while (read < safeEnd) {
                val size = file[read].toInt() and 0xFF
                if (size == 0) break
                val take = minOf(size, safeEnd - (read + 1))
                for (i in 0 until take) out[written++] = file[read + 1 + i]
                read += 1 + size
            }
            return out.copyOf(written)
        }
    }
}

/**
 * The GIF LZW decoder (GIF89a spec §22): codes packed LSB-first within the data
 * bytes, variable width `minCodeSize + 1`..12, clear/EOI, dictionary growth with
 * the "code == nextCode" (KwKwK) rule, saturation at 4096. `decode` writes exactly
 * at most [pixelCount] indices; it returns `true` when the frame data completed
 * (EOI or the pixel count reached), `null` on corruption (an undefined code, a
 * pixel overflow) — a short stream (data ended first) returns `false` (truncated).
 */
private object GifLzw {

    private const val MAX_CODES = 1 shl 12

    fun decode(data: ByteArray, minCodeSize: Int, indices: ByteArray): Boolean? {
        val clearCode = 1 shl minCodeSize
        val endCode = clearCode + 1
        val prefix = IntArray(MAX_CODES)
        val suffix = ByteArray(MAX_CODES)
        var nextCode = 0
        var codeWidth = 0

        fun reset() {
            nextCode = clearCode + 2
            codeWidth = minCodeSize + 1
        }
        reset()

        var bitPos = 0L
        var emitted = 0
        var previous = -1
        val stack = ByteArray(MAX_CODES)

        fun readCode(): Int {
            if (bitPos + codeWidth > data.size.toLong() * 8) return -1
            var value = 0
            for (i in 0 until codeWidth) {
                val bit = (data[(bitPos shr 3).toInt()].toInt() shr (bitPos and 7).toInt()) and 1
                value = value or (bit shl i) // LSB-first packing (the GIF rule)
                bitPos++
            }
            return value
        }

        while (emitted < indices.size) {
            val code = readCode()
            if (code == -1) return false // the data ended first: truthful truncation
            when {
                code == clearCode -> {
                    reset()
                    previous = -1
                    continue
                }
                code == endCode -> return false // EOI before the frame is full: partial
                code > nextCode -> return null // an undefined code: corruption
                else -> {
                    // A defined string, or the KwKwK case (code == nextCode: the
                    // entry the encoder just defined = prev string + its first char,
                    // which the decoder appends as one extra pixel).
                    val kwKwK = code == nextCode
                    var cursor = if (kwKwK) previous else code
                    var depth = 0
                    while (cursor >= clearCode) {
                        stack[depth++] = suffix[cursor]
                        cursor = prefix[cursor]
                        if (depth > MAX_CODES) return null // anti-loop
                    }
                    stack[depth++] = cursor.toByte()
                    val firstChar = cursor.toByte()
                    val total = if (kwKwK) depth + 1 else depth
                    if (emitted + total > indices.size) return null // the pixel overflow: corruption
                    for (i in depth - 1 downTo 0) indices[emitted++] = stack[i]
                    if (kwKwK) indices[emitted++] = firstChar
                    if (previous != -1 && nextCode < MAX_CODES) {
                        prefix[nextCode] = previous
                        suffix[nextCode] = firstChar
                        nextCode++
                        if (nextCode == (1 shl codeWidth) && codeWidth < 12) codeWidth++
                    }
                    previous = if (kwKwK) nextCode - 1 else code
                }
            }
        }
        return true
    }
}
