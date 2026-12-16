package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageSize
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The pure-Kotlin GIF engine (design §6.2/§6.5): the WHOLE file is consumed at open
 * (the D6 ruling for GIF — the frame table and the loop count are only known at the
 * trailer), so the bytes are cached into memory in bounded, read-driven steps (the
 * ICO discipline: geometric growth ∝ bytes actually read; an EOF-capped cache
 * decodes its prefix truthfully).
 *
 * **Structure** (GIF89a spec, §7-§23): header/version (`GIF87a`/`GIF89a` — both
 * legal), logical screen descriptor (global color table flag/size, background index,
 * aspect), then blocks: application extensions (`NETSCAPE2.0`/`ANIMEXTS1.0` → the
 * loop count), graphic control extensions (disposal, delay, transparency), comment
 * and plain-text extensions (skipped, bounded by EOF), image descriptors (local
 * color table, interlace, LZW minimum code size + data sub-blocks) and the trailer.
 * The frame table is complete at the trailer; a file truncated before it — or at a
 * later frame's broken descriptor — keeps the frames parsed so far (the
 * decode-the-prefix discipline; the walk is LENIENT at the end of data, matching
 * wuffs/Chromium/Firefox: an unknown block is treated as the trailer, not an error).
 *
 * **LZW** (GIF89a spec §22, "LZW Compression"): variable code width from
 * `minCodeSize + 1` up to 12 bits, codes packed LSB-first within each byte (the
 * spec's packing: bit i of the stream = byte i/8, bit i%8), clear = `1 << minCodeSize`,
 * EOI = clear + 1, the dictionary rebuilt on clear, growth when `nextCode` reaches
 * `1 << width`, saturation at 4096 (no growth until a clear). Anti-corruption: an
 * undefined code, a KwKwK with no previous string, or a pixel overflow of the
 * declared rect settles `InvalidInput`; a data-short stream settles
 * `IncompleteInput` (the decoded prefix renders — ACCEPT_PARTIAL).
 *
 * **Canvas bounds** (wuffs/Skia practice): the canvas is the logical screen, except
 * that the FIRST frame's extent expands it (`bounds = max(screen, first frame's
 * bottom-right)` — `xOffsetTooBig.gif`'s 0×0 screen with a 100×90 first frame
 * decodes 100×90). Later frames exceeding the canvas are cropped. The 256 MiB
 * budget applies to the RESULT.
 *
 * **Composition** (design §6.2/§6.5): one canvas; a frame paints its rect:
 * `SOURCE` blend with the declared transparent index as the only per-pixel blend
 * (GIF has no partial blending — the §6.5 `OVER` maps to exactly this). Disposal
 * applies when advancing past a frame: `NONE`/`DO_NOT_DISPOSE` keeps the canvas;
 * `TO_BACKGROUND` fills the frame's rect with TRANSPARENT (unconditionally —
 * wuffs/Skia/Blink/Firefox never honor the background color index);
 * `RESTORE_PREVIOUS` (and the legacy disposal 4, per wuffs/Chromium) restores the
 * canvas as it was before the frame painted — the one canvas-sized snapshot the
 * format inherently requires. Only the DECODED prefix pixels are painted: the
 * undecoded pixels of a truncated frame keep the previous canvas state (design
 * §6.6 #1: what the codec produced is written, the rest stays intact).
 *
 * **Frames** (design §6.2): `frameCount` = the image count (1 if static), any-order
 * reads over the single canvas — requesting an earlier frame REPLAYS the animation
 * from frame 0 (the nearest independent frame; replaying is a time cost) and the
 * delivered bytes are independent of the request order. Out-of-range frames answer
 * [EngineStatus.InvalidArgument]. A frame whose render failed (truncated data)
 * settles `IncompleteInput` EVERY time — `restart` re-delivers the same partial
 * pixels with the same truthful verdict (never a latched `Done`).
 *
 * **alphaMode** (design §6.5): `OPAQUE` when no frame declares a transparent index,
 * `UNPREMULTIPLIED` otherwise (GIF transparency is binary: painted or fully
 * transparent).
 *
 * **repetitionCount** (design §6.5 «nombre de lectures supplémentaires ; -1 :
 * sans fin»): no `NETSCAPE2.0` block → 0 (play once); a NETSCAPE loop of 0 →
 * −1 (endless); a loop of N ≥ 1 → N additional plays — current-Skia/wuffs parity
 * (`SkWuffsCodec.onGetRepetitionCount` returns the wire count, 0 → −1). The frozen
 * capture was produced by a pre-2022 wuffs whose mapping was N−1 (`colorTables`
 * wire 5 → capture 4): the delta is documented and on the T7 ruling list.
 */
internal class GifEngine private constructor(
    override val width: Int,
    override val height: Int,
    private val globalPalette: IntArray?,
    private val frames: List<FrameTable>,
    override val repetitionCount: Int,
    /**
     * The sampled canvas divisor (the row-skip plan; 1 = the full decode).
     * The engine composes DIRECTLY on a sampled canvas `outWidth × outHeight`
     * (the walk's rounded size of the logical screen): the GIF composition is
     * strictly point-to-point (SOURCE blend with binary transparency, the
     * disposal fills, the whole-canvas RESTORE_PREVIOUS snapshot — no spatial
     * filter), so composing only the grid pixels ([nearestPick]) is
     * mathematically bit-pour-bit identical to the full-canvas composition
     * followed by the nearest gather (design §4.1), with `canvas` and
     * `savedCanvas` reduced by `n²`. The LZW stream still decodes in full
     * (the truncation/corruption truth stays the whole frame's). `width`/
     * `height` stay the ENCODED canvas; [producedSize] answers the sampled
     * geometry.
     */
    private val sampleSize: Int = 1,
) : ImageEngine {

    /** The GCE delay (centiseconds × 10 = ms) for each frame. */
    override fun frameDuration(frame: Int): Duration =
        frames.getOrNull(frame)?.duration ?: Duration.ZERO

    /** One parsed image: geometry, palette, GCE facts and the LZW data extent. */
    private class FrameTable(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val interlaced: Boolean,
        val palette: IntArray?,
        val transparentIndex: Int, // -1 = none
        val disposal: Int, // 0/1 keep, 2 background, 3 previous, 4 = previous (wuffs)
        val duration: Duration,
        val minCodeSize: Int,
        val lzwData: ByteArray,
        val oversized: Boolean, // the declared rect exceeds the per-axis envelope
    )

    override val format: ImageFormat = ImageFormat.GIF

    /** OPAQUE when no frame declares a transparent index (design §6.5). */
    override val alphaMode: AlphaMode =
        if (frames.any { it.transparentIndex >= 0 }) AlphaMode.UNPREMULTIPLIED else AlphaMode.OPAQUE

    override val frameCount: Int = frames.size

    /** The sampled geometry: the produced canvas size and the nearest-pick grids. */
    internal val outWidth: Int = Resampler.roundedDimension(width, sampleSize)
    internal val outHeight: Int = Resampler.roundedDimension(height, sampleSize)
    private val pickX = IntArray(outWidth) { nearestPick(it, outWidth, width) }
    private val pickY = IntArray(outHeight) { nearestPick(it, outHeight, height) }

    /** The inverse maps: encoded coordinate → the output index that picks it (`-1` = unpicked). */
    private val pickXInverse = IntArray(width) { -1 }.also { map ->
        for (dx in 0 until outWidth) map[pickX[dx]] = dx
    }
    private val pickYInverse = IntArray(height) { -1 }.also { map ->
        for (dy in 0 until outHeight) map[pickY[dy]] = dy
    }

    /** The produced (sampled) geometry of every frame (the canvas grid). */
    override fun producedSize(frame: Int): ImageSize = ImageSize(outWidth, outHeight)

    /**
     * The ONE canvas (design §6.2): ARGB ints on the SAMPLED grid, reflecting
     * [canvasFrame] when ≥ 0.
     */
    private val canvas = IntArray(outWidth * outHeight)

    /** Which frame's visible image the canvas holds (−1 = the transparent initial state). */
    private var canvasFrame = -1

    /** The deepest frame rendered (the chain-gating pointer; a replay keeps it). */
    private var decodedThrough = -1

    /** The RESTORE_PREVIOUS snapshot (the one inherent extra canvas; see the KDoc). */
    private var savedCanvas: IntArray? = null

    /** The verdict that broke the dependency chain (deeper frames cannot render). */
    private var chainBroken: EngineStatus? = null

    /** The delivery cursors and latched verdicts, per frame. */
    private val cursors = IntArray(frameCount)
    private val latches = arrayOfNulls<EngineStatus>(frameCount)

    /** The per-frame render failures (B5: the re-read re-settles truthfully). */
    private val frameFailures = arrayOfNulls<EngineStatus>(frameCount)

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
                    frameFailures[frame] = failure
                    return settle(frame, dst, offset, stride, failure)
                }
            }
        }
        // Serve the canvas rows with the native protocol shape.
        var written = 0
        while (cursors[frame] < outHeight && written < maxRows) {
            writeCanvasRow(dst, offset + written * stride, cursors[frame])
            cursors[frame]++
            written++
        }
        if (cursors[frame] >= outHeight) {
            val failure = frameFailures[frame]
            if (failure != null) {
                // B5: the frame rendered its prefix only — EVERY complete read of it
                // settles with the truthful verdict (a restart never flips it to Done).
                latches[frame] = failure
                return EngineRead(failure, written)
            }
            latches[frame] = EngineStatus.Done
            return EngineRead(EngineStatus.Done, written) // the final delivery
        }
        return EngineRead(EngineStatus.Rows, written) // progress; call again
    }

    /** Writes one canvas row as RGBA bytes (the engine-wide row order, like BMP/ICO). */
    private fun writeCanvasRow(dst: ByteArray, at: Int, row: Int) {
        for (x in 0 until outWidth) {
            val c = canvas[row * outWidth + x]
            val o = at + x * 4
            dst[o] = ((c shr 16) and 0xFF).toByte()
            dst[o + 1] = ((c shr 8) and 0xFF).toByte()
            dst[o + 2] = (c and 0xFF).toByte()
            dst[o + 3] = ((c shr 24) and 0xFF).toByte()
        }
    }

    /**
     * Renders the next frame after the canvas cursor into the canvas (its disposal
     * is applied lazily, when the NEXT frame renders). Returns the failure verdict —
     * `null` when the frame rendered completely. A failure still advances the state:
     * the frame's decoded prefix is the canvas (ACCEPT_PARTIAL), deeper frames cannot
     * render ([chainBroken]) and the frame itself re-settles truthfully ([frameFailures]).
     */
    private fun renderNext(): EngineStatus? {
        val next = canvasFrame + 1 // the canvas state machine's cursor (a replay resets it)
        val frame = frames[next]
        if (frame.oversized) {
            // The declared rect exceeds the per-axis envelope (wuffs bounds rects at
            // 0xFFFE): Limit, nothing written, the chain cannot continue through it.
            return EngineStatus.Limit
        }
        if (canvasFrame >= 0) {
            when (frames[canvasFrame].disposal) {
                DISPOSAL_TO_BACKGROUND -> fillRect(frames[canvasFrame], TRANSPARENT) // m1: unconditional
                DISPOSAL_RESTORE_PREVIOUS, DISPOSAL_LEGACY_PREVIOUS -> savedCanvas?.copyInto(canvas)
            }
            savedCanvas = null
        }
        if (frame.disposal == DISPOSAL_RESTORE_PREVIOUS || frame.disposal == DISPOSAL_LEGACY_PREVIOUS) {
            savedCanvas = canvas.copyOf()
        }
        // The index→canvas mapping: the LZW emits the frame's rect row-major (or in
        // interlace pass order); only the pixels inside the canvas are painted — the
        // undecoded tail (a truncated frame) keeps the previous canvas state (m2).
        // The sampled grid gates the paint: a pixel composes into the canvas only
        // when BOTH its coordinates are picked (the point-to-point composition —
        // the unpicked pixels the full compose would hold are never read).
        val palette = frame.palette ?: globalPalette
        val transparent = frame.transparentIndex
        val rowMap = if (frame.interlaced) interlaceRowMap(frame.height) else null
        val sink = GifLzwPixelSink { offset, value ->
            val index = value.toInt() and 0xFF
            if (index == transparent) return@GifLzwPixelSink // transparency: keep the canvas
            val rectRow = rowMap?.get((offset / frame.width).toInt()) ?: (offset / frame.width).toInt()
            val x = frame.left + (offset % frame.width).toInt()
            val y = frame.top + rectRow
            if (x in 0 until width && y in 0 until height) {
                val dx = pickXInverse[x]
                val dy = pickYInverse[y]
                if (dx >= 0 && dy >= 0) {
                    canvas[dy * outWidth + dx] = if (palette != null && index < palette.size) {
                        palette[index]
                    } else {
                        0xFF shl 24 // an out-of-palette index: opaque black (wuffs parity)
                    }
                }
            }
        }
        val (end, emitted) = GifLzw.decode(frame.lzwData, frame.minCodeSize, frame.width.toLong() * frame.height, sink)
        decodedThrough = maxOf(decodedThrough, next)
        canvasFrame = next
        return when (end) {
            GifLzw.LzwEnd.COMPLETE -> null // the frame completed (EOI or the exact pixel count)
            GifLzw.LzwEnd.TRUNCATED -> EngineStatus.IncompleteInput // the data ended first
            GifLzw.LzwEnd.EOI_EARLY, GifLzw.LzwEnd.CORRUPT -> EngineStatus.InvalidInput
        }.also { if (it != null) frameFailures[next] = it }
    }

    /** The interlace pass order (GIF89a: starts 0/4/2/1, steps 8/8/4/2): stream row → canvas row. */
    private fun interlaceRowMap(height: Int): IntArray {
        val map = IntArray(height)
        var streamRow = 0
        for ((start, step) in listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2)) {
            var canvasRow = start
            while (canvasRow < height) {
                if (canvasRow < height) map[streamRow] = canvasRow
                streamRow++
                canvasRow += step
            }
        }
        return map
    }

    /**
     * Fills the frame's rect with [color] on the SAMPLED grid: the picks that
     * land inside the rect (`fillRect` is the TO_BACKGROUND disposal — the
     * point-to-point composition fills exactly the picked pixels the full
     * compose would fill).
     */
    private fun fillRect(frame: FrameTable, color: Int) {
        val left = frame.left.coerceIn(0, width)
        val top = frame.top.coerceIn(0, height)
        val right = (frame.left + frame.width).coerceIn(0, width)
        val bottom = (frame.top + frame.height).coerceIn(0, height)
        for (dy in 0 until outHeight) {
            val y = pickY[dy]
            if (y < top || y >= bottom) continue
            for (dx in 0 until outWidth) {
                val x = pickX[dx]
                if (x >= left && x < right) canvas[dy * outWidth + dx] = color
            }
        }
    }

    override fun restart(frame: Int) {
        if (frame < 0 || frame >= frameCount) return // out-of-range: guarded at read
        cursors[frame] = 0
        latches[frame] = null
    }

    /**
     * The settled lift (the ICO/`IncompleteInput` semantics): the whole SAMPLED
     * canvas — a GIF frame is canvas-based, so every produced row lifts (partial
     * pixels included) — latched, repeating `rows = 0` until [restart]. The
     * settled count is the sampled canvas height (the GIF convention, §5.3:
     * `decoded = outH`).
     */
    private fun settle(frame: Int, dst: ByteArray, offset: Int, stride: Int, verdict: EngineStatus): EngineRead {
        if (verdict == EngineStatus.Unsupported || verdict == EngineStatus.Limit) {
            // kodec.h delivery rules: refusals write NOTHING and report rows = 0.
            cursors[frame] = outHeight
            latches[frame] = verdict
            return EngineRead(verdict, 0)
        }
        var placed = 0
        for (row in cursors[frame] until outHeight) {
            writeCanvasRow(dst, offset + placed * stride, row)
            placed++
        }
        cursors[frame] = outHeight
        latches[frame] = verdict
        return EngineRead(verdict, outHeight)
    }

    override fun close() {
        // The cached file and canvas are plain arrays: nothing to release.
    }

    /**
     * The staged footprint in bytes (the row-skip plan's memory-budget probe):
     * the sampled canvas plus the RESTORE_PREVIOUS snapshot — the engine's
     * whole pixel materialization (`~n²` down from `4·width·height`; the
     * cached ENCODED file is the format's own D6 cost, not staging).
     */
    internal val stagedBytes: Long
        get() = canvas.size * 4L + (savedCanvas?.size ?: 0) * 4L

    companion object {

        /** The disposal verbs (GIF89a spec §23; the legacy 4 = previous, wuffs parity). */
        private const val DISPOSAL_TO_BACKGROUND = 2
        private const val DISPOSAL_RESTORE_PREVIOUS = 3
        private const val DISPOSAL_LEGACY_PREVIOUS = 4

        /** The fully transparent ARGB pixel (the initial canvas and mask fill). */
        private const val TRANSPARENT = 0

        /** The decoded-canvas budget (§6.6 #11: products checked in Long → `Limit`). */
        private const val MAX_SCREEN_BYTES = 1L shl 28 // 256 MiB of RGBA

        /** The per-frame rect envelope (wuffs bounds frame rects at 0xFFFE). */
        private const val MAX_RECT_AXIS = 0xFFFE

        fun matches(prefix: ByteArray): Boolean =
            prefix.size >= 6 && prefix[0] == 'G'.code.toByte() && prefix[1] == 'I'.code.toByte() &&
                prefix[2] == 'F'.code.toByte() && prefix[3] == '8'.code.toByte() &&
                (prefix[4] == '7'.code.toByte() || prefix[4] == '9'.code.toByte()) &&
                prefix[5] == 'a'.code.toByte()

        fun open(source: RawSource, scratch: Buffer, target: ImageSize? = null): EngineOpen {
            // D6 for GIF: the WHOLE file is consumed at open (the frame table and the
            // loop count are only known at the trailer). The cache grows geometrically
            // as bytes arrive; an EOF-capped cache decodes its prefix (RR2/RR1
            // discipline from the ICO engine).
            var cache = ByteArray(0)
            var filled = 0
            read@ while (true) {
                if (filled >= cache.size) {
                    cache = cache.copyOf(maxOf(cache.size * 2, filled + 1)) // geometric (m6)
                }
                val n = source.readAtMostTo(scratch, (cache.size - filled).toLong())
                if (n <= 0L) break@read
                var moved = 0
                while (moved < n) {
                    // At most one segment moves per call (kotlinx-io): loop on the
                    // RETURN value — crediting `take` would leave zero gaps.
                    val take = minOf(n.toLong() - moved, scratch.size).toInt()
                    val got = scratch.readAtMostTo(cache, filled, filled + take)
                    if (got <= 0) break@read
                    filled += got
                    moved += got
                }
            }
            val file = cache.copyOf(filled)

            // Header + logical screen descriptor.
            if (file.size < 13) {
                return EngineOpen.Refused(EngineStatus.IncompleteInput, "the GIF header is truncated")
            }
            val version = file.copyOfRange(0, 6).toString(Charsets.US_ASCII)
            if (version != "GIF87a" && version != "GIF89a") {
                return EngineOpen.Refused(EngineStatus.InvalidInput, "the GIF magic is missing ($version)")
            }
            val screenWidth = u16(file, 6)
            val screenHeight = u16(file, 8)
            var backgroundIndex = 0
            val globalPalette: IntArray?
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

            // Block walk: the frame table + the loop count. LENIENT at the end of
            // data (m5): an unknown block is treated as the trailer (wuffs/Chromium/
            // Firefox parity — some real encoders emit trailing garbage), and a
            // later frame's broken descriptor stops the table, keeping the prefix.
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
                                    // GIF89a §23 packed field: bit 0 = transparent color
                                    // flag (bit 1 = user input — NOT transparency).
                                    transparentIndex = if (gce[0].toInt() and 0x01 != 0) gce[3].toInt() and 0xFF else -1,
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
                                    // (current-Skia/wuffs parity; the frozen capture's N−1
                                    // delta is on the T7 ruling list — see the report).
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
                            val table = readPalette(file, pos, entries)
                            if (table == null) break@walk // m5: stop the table, keep the prefix
                            pos += entries * 3
                            table
                        } else {
                            null
                        }
                        if (pos >= file.size) break@walk // truncated before the code size
                        val minCodeSize = file[pos].toInt() and 0xFF
                        if (minCodeSize > 8) break@walk // m5: undecodable → stop the table
                        pos++
                        val start = pos
                        while (pos < file.size) {
                            val size = file[pos].toInt() and 0xFF
                            if (size == 0) { pos++; break }
                            pos += 1 + size
                        }
                        frames.add(
                            FrameTable(
                                left, top, frameWidth, frameHeight,
                                packed and 0x40 != 0,
                                localPalette,
                                pendingGce?.transparentIndex ?: -1,
                                pendingGce?.disposal ?: 0,
                                (pendingGce?.delayHundredths ?: 0L).milliseconds * 10,
                                minCodeSize,
                                extractLzwData(file, start, pos),
                                oversized = frameWidth > MAX_RECT_AXIS || frameHeight > MAX_RECT_AXIS,
                            ),
                        )
                        pendingGce = null
                    }
                    else -> break@walk // m5: an unknown block = the end of data (lenient)
                }
            }
            if (frames.isEmpty()) {
                // m4's split: an explicit trailer with no images = corruption; a file
                // that ends before its first image = truncation.
                return if (sawTrailer) {
                    EngineOpen.Refused(EngineStatus.InvalidInput, "the GIF declares no images")
                } else {
                    EngineOpen.Refused(EngineStatus.IncompleteInput, "the GIF ends before its first image")
                }
            }

            // Canvas bounds (B2, wuffs/Skia): the logical screen, EXPANDED by the
            // first frame's extent (a 0×0 screen with a 100×90 first frame decodes
            // 100×90); later frames exceeding it are cropped. The budget applies to
            // the result.
            val first = frames.first()
            val canvasWidth = maxOf(screenWidth, first.left + first.width)
            val canvasHeight = maxOf(screenHeight, first.top + first.height)
            if (canvasWidth <= 0 || canvasHeight <= 0) {
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the GIF canvas must be positive, got ${canvasWidth}x$canvasHeight",
                )
            }
            if (canvasWidth.toLong() * 4L * canvasHeight > MAX_SCREEN_BYTES) {
                return EngineOpen.Refused(
                    EngineStatus.Limit,
                    "the GIF canvas $canvasWidth×$canvasHeight exceeds the engine's budget (${MAX_SCREEN_BYTES / (1L shl 20)} MiB)",
                )
            }
            // The sampled canvas divisor from the LOGICAL SCREEN (the canvas the
            // frames compose on — the walk per frame reaches the same divisor,
            // the design's animated-GIF route), 1 = the identity.
            val sampleSize = target?.let {
                Resampler.computeSampleSize(canvasWidth, canvasHeight, it.width, it.height)
            } ?: 1
            return EngineOpen.Ready(
                GifEngine(canvasWidth, canvasHeight, globalPalette, frames, repetition, sampleSize),
            )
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
 * The GIF LZW pixel receiver: called once per decoded pixel with its offset within
 * the frame's rect (row-major, or interlace pass order — the caller maps rows).
 */
internal fun interface GifLzwPixelSink {
    fun pixel(offset: Long, value: Byte)
}

/**
 * The GIF LZW decoder (GIF89a spec §22): codes packed LSB-first within the data
 * bytes, variable width `minCodeSize + 1`..12, clear/EOI, dictionary growth with
 * the "code == nextCode" (KwKwK) rule, saturation at 4096. The decoder NEVER
 * allocates past the caller's needs: pixels stream into [sink] (B4 — a declared
 * rect of any size consumes only the bytes that exist). Returns the end kind and
 * the emitted pixel count:
 * - [GifLzw.LzwEnd.COMPLETE]: the pixel count was reached (with EOI or not).
 * - [GifLzw.LzwEnd.TRUNCATED]: the data ended before the pixel count.
 * - [GifLzw.LzwEnd.EOI_EARLY]: an explicit EOI arrived with pixels missing (m4).
 * - [GifLzw.LzwEnd.CORRUPT]: an undefined code, a KwKwK with no previous string,
 *   or a pixel overflow of the declared rect.
 */
private object GifLzw {

    private const val MAX_CODES = 1 shl 12

    internal enum class LzwEnd { COMPLETE, TRUNCATED, EOI_EARLY, CORRUPT }

    internal fun decode(
        data: ByteArray,
        minCodeSize: Int,
        pixelCount: Long,
        sink: GifLzwPixelSink,
    ): Pair<LzwEnd, Long> {
        val clearCode = 1 shl minCodeSize
        val endCode = clearCode + 1
        val prefix = IntArray(MAX_CODES)
        val suffix = ByteArray(MAX_CODES)
        var nextCode = clearCode + 2
        var codeWidth = minCodeSize + 1

        var bitPos = 0L
        var emitted = 0L
        var previous = -1
        val stack = ByteArray(MAX_CODES)

        fun readCode(): Int {
            if (bitPos + codeWidth > data.size.toLong() * 8) return -1
            var value = 0
            for (i in 0 until codeWidth) {
                val bit = (data[(bitPos shr 3).toInt()].toInt() shr ((bitPos and 7).toInt())) and 1
                value = value or (bit shl i) // LSB-first packing (the GIF rule)
                bitPos++
            }
            return value
        }

        while (emitted < pixelCount) {
            val code = readCode()
            if (code == -1) return LzwEnd.TRUNCATED to emitted
            when {
                code == clearCode -> {
                    nextCode = clearCode + 2
                    codeWidth = minCodeSize + 1
                    previous = -1
                    continue
                }
                code == endCode -> return LzwEnd.EOI_EARLY to emitted
                code > nextCode -> return LzwEnd.CORRUPT to emitted
                else -> {
                    // A defined string, or the KwKwK case (code == nextCode: the
                    // entry the encoder just defined = prev string + its first char,
                    // which the decoder appends as one extra pixel). A KwKwK with no
                    // previous string (right after a clear) is corruption (m3).
                    val kwKwK = code == nextCode
                    var cursor = if (kwKwK) previous else code
                    if (kwKwK && previous == -1) return LzwEnd.CORRUPT to emitted
                    var depth = 0
                    while (cursor >= clearCode) {
                        stack[depth++] = suffix[cursor]
                        cursor = prefix[cursor]
                        if (depth > MAX_CODES) return LzwEnd.CORRUPT to emitted
                    }
                    stack[depth++] = cursor.toByte()
                    val firstChar = cursor.toByte()
                    val total = if (kwKwK) depth + 1 else depth
                    if (emitted + total > pixelCount) return LzwEnd.CORRUPT to emitted
                    for (i in depth - 1 downTo 0) {
                        sink.pixel(emitted++, stack[i])
                    }
                    if (kwKwK) sink.pixel(emitted++, firstChar)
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
        return LzwEnd.COMPLETE to emitted
    }
}
