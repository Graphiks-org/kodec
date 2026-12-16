package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import kotlinx.io.RawSource
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ColorProfile
import org.graphiks.kodec.ImageFormat
import org.graphiks.kodec.ImageSize

/**
 * The pure-Kotlin ICO engine (design §6.5): the ICONDIR + ICONDIRENTRY directory is
 * parsed at open (D6 — it is the stream's prefix) and every directory entry is one
 * frame ([frameCount] = the entry count, any-order reads, out-of-range →
 * [EngineStatus.InvalidArgument]).
 *
 * **Frame order = the LARGEST area first** (the SkCodec-compatible policy,
 * SkIcoCodec.cpp:202-206 « the largest candidate image by default »): the entries are
 * re-ordered by declared area descending at open, ties keeping the file order. Frame
 * 0 is therefore the largest entry — what SkCodec and Pillow serve as the icon's
 * primary image — and the other entries remain accessible by index in that order.
 * (The original file-order policy served frame 0 = the first, usually 16×16, entry —
 * the canonical Windows icon layout 16…256 regressed to its smallest entry.) Every entry stays decoded by index exactly as stored; only the
 * FRAME ORDER changes, not the pixels.
 *
 * **What is read when.** The native session seeks, so its D6 reads every entry header
 * at open; a pull [RawSource] is forward-only, so this mirror parses the directory at
 * open and then streams the body region into a cache — a read of frame k pulls the
 * body through entry k (decoding and staging every entry it passes; a forward stream
 * cannot revisit bytes) and entry k decodes its OWN `[imageOffset, imageOffset +
 * bytesInRes)` window over that cache — the offsets are the truth, contiguity is not
 * assumed (gaps, reverse storage and duplicate windows all work). Later any-order
 * reads (and [restart] re-arms, design §6.2) re-deliver from the staging.
 *
 * **Embedded BMP entries.** The payload is a bare DIB whose declared height covers the
 * XOR rows plus the 1-bit AND-mask rows; it is decoded through
 * [BmpEngine.openEmbeddedDib] over a random-access sub-view of the cached body that
 * cannot leak outside the entry's window. Each engine owns its own [Buffer] scratch
 * (the single-owner discipline). **Embedded PNG entries** (the K2 round) decode
 * through the injected [EmbeddedPngDecoder] over the entry's buffered window — the
 * same native PNG route a top-level PNG streams through on the JVM adapter; with
 * the hook absent (the pure-Kotlin default) the explicit PNG-typed refusal of the
 * pre-K2 scoping decision stands per entry (`Unsupported`). RLE payloads are still
 * refused per entry (`Unsupported` — see the task-3 report for the scoping decision
 * and its test-data evidence).
 *
 * **AND-mask combination rule** (spec + common practice, verified in the task-3
 * report): a 32-bpp entry carries a real alpha channel and its AND mask is ignored
 * (per the spec such masks are typically all-0; combining them per pixel would let a
 * stale mask clobber declared alpha). For every other pixel format (24/16/8/4/1 bpp)
 * the mask decides per pixel: bit 1 → fully transparent (0, 0, 0, 0), bit 0 → the
 * opaque XOR color. Mask rows are 1 bpp padded to 32 bits, stored in the same row
 * order as the XOR plane (bottom-up here). A mask cut by EOF applies the complete
 * rows it holds (the predecessor's decodeIcoMask parity).
 *
 * **Granularity.** Directory structure (reserved/type/count) fails at open; a single
 * bad entry (window inside the directory, overlapping a decoded window, truncated or
 * corrupt payload, unsupported payload type) fails at THAT frame's read with the
 * truthful per-entry verdict, the other frames untouched. Read protocol: an entry is
 * decoded atomically into staging, then rows stream out with [EngineStatus.Rows]
 * progress and the final [EngineStatus.Done]; `IncompleteInput`/`InvalidInput`
 * settle in one call with the DECODED-row count (the whole frame lifts — a window
 * cut by EOF decodes the cached prefix first), while `Unsupported`/`Limit` refusals
 * write nothing; everything repeats `rows = 0` until [restart].
 */
internal class IcoEngine private constructor(
    private val source: RawSource,
    private val scratch: Buffer,
    private val entries: List<Entry>,
    private val pngDecoder: EmbeddedPngDecoder?,
    /**
     * The sampled intent (the row-skip plan; `null` = the full decode): each
     * entry samples at its OWN divisor — the walk of the entry's DIB/IHDR
     * geometry against this target (design §4.1; the directory's declared
     * size is informational, the parsed header truth drives the walk). The
     * divisor propagates into `BmpEngine.openEmbeddedDib` (the DIB entries:
     * the stride/row skip, the RLE materialization skip, the mask skip) and
     * through the [EmbeddedPngDecoder] hook (the PNG entries: the native
     * `sample_size` row-skip). `frameSize` keeps answering the entry's
     * ENCODED truth; [producedSize] answers the sampled per-entry geometry.
     */
    private val target: ImageSize? = null,
) : ImageEngine {

    /** One ICONDIRENTRY: the declared canvas and the payload's extent. */
    private class Entry(val width: Int, val height: Int, val bytesInRes: Long, val imageOffset: Long)

    /** A decoded entry: the authoritative DIB geometry and the RGBA canvas. */
    private class Frame(val width: Int, val height: Int, val pixels: ByteArray)

    override val format: ImageFormat = ImageFormat.ICO

    /**
     * ICO frames carry per-pixel transparency (32-bpp alpha or the AND mask) as
     * straight (un-premultiplied) alpha (design §6.5).
     */
    override val alphaMode: AlphaMode = AlphaMode.UNPREMULTIPLIED

    /** The first entry's declared canvas (the SPI's single-canvas facts; design §6.2). */
    override val width: Int = entries[0].width
    override val height: Int = entries[0].height

    override val frameCount: Int = entries.size

    /**
     * The served entry's colour truth (the B5 fill): the session's `ImageInfo`
     * carries the profile of the frame-0 entry — the largest, the primary image
     * the SPI canvas describes — exactly when that entry is a PNG declaring
     * colour chunks. The probe walks the entry's PRE-IDAT prefix (the iCCP/sRGB
     * chunks precede the IDAT — a D6 header fact, the pull stays bounded there,
     * never into the pixel payload) and reads it through the injected decoder —
     * the same native route a top-level PNG reports its chunks through. A DIB
     * entry, a PNG without colour chunks, a prefix that never settles READY, or
     * a missing decoder answers `Untagged`. Computed once, on first access.
     */
    override val colorProfile: ColorProfile by lazy {
        probeServedEntryProfile() ?: ColorProfile.Untagged
    }

    /** The one-time probe of frame 0's pre-IDAT prefix; `null` = nothing declared. */
    private fun probeServedEntryProfile(): ColorProfile? {
        val decoder = pngDecoder ?: return null
        val entry = entries[0] // the served entry (largest first)
        if (startsInsideDirectory(entry)) return null
        val prefix = pngPrefixThroughIdatHeader(entry) ?: return null
        return decoder.probe(prefix)
    }

    /**
     * The entry window's bytes through the IDAT chunk HEADER (the signature, the
     * IHDR, every complete chunk between, the IDAT's length+type — the byte prefix
     * the streaming session settles its header verdict at): `null` when the window
     * is not a PNG, carries no IDAT header within its bounds, or lies malformed.
     * The pull grows the body cache exactly this far (the D6 plan-time profile:
     * the pixel payload is not pulled).
     */
    private fun pngPrefixThroughIdatHeader(entry: Entry): ByteArray? {
        val windowEnd = entry.imageOffset + entry.bytesInRes
        if (!ensureBodyThrough(minOf(entry.imageOffset + 8L, windowEnd))) return null
        var off = (entry.imageOffset - bodyStart).toInt()
        if (!isPngSignature(off)) return null
        var at = entry.imageOffset + 8L
        var chunks = 0
        while (true) {
            if (at + 8L > windowEnd) return null // no IDAT header within the window
            if (!ensureBodyThrough(at + 8L)) return null // the stream ends first
            off = (at - bodyStart).toInt()
            val length = be32At(off)
            if (length < 0 || at + 12L + length > windowEnd) return null // malformed or oversized
            if (isChunk(off + 4, "IDAT")) {
                val end = (at + 8L - bodyStart).toInt()
                return bodyCache.copyOfRange((entry.imageOffset - bodyStart).toInt(), end)
            }
            if (!ensureBodyThrough(at + 12L + length)) return null // the chunk must be complete
            at += 12L + length
            if (++chunks > 64) return null // a PNG's pre-IDAT run is short; a spam guard
        }
    }

    private fun isPngSignature(off: Int): Boolean =
        bodyCache[off] == 0x89.toByte() && bodyCache[off + 1] == 0x50.toByte() &&
            bodyCache[off + 2] == 0x4E.toByte() && bodyCache[off + 3] == 0x47.toByte() &&
            bodyCache[off + 4] == 0x0D.toByte() && bodyCache[off + 5] == 0x0A.toByte() &&
            bodyCache[off + 6] == 0x1A.toByte() && bodyCache[off + 7] == 0x0A.toByte()

    private fun be32At(off: Int): Int =
        ((bodyCache[off].toInt() and 0xFF) shl 24) or ((bodyCache[off + 1].toInt() and 0xFF) shl 16) or
            ((bodyCache[off + 2].toInt() and 0xFF) shl 8) or (bodyCache[off + 3].toInt() and 0xFF)

    private fun isChunk(off: Int, kind: String): Boolean {
        for (i in kind.indices) {
            if (bodyCache[off + i] != kind[i].code.toByte()) return false
        }
        return true
    }

    /**
     * The PRODUCED geometry of [frame]: the entry's DIB header — the directory's
     * declared size is informational and KNOWN to lie (the T3-M2 record: ico_oversized
     * declares 256×256 over a 512×384 image), and the frames are produced at the DIB's
     * geometry (`decodeEntry` builds every `Frame` from the embedded engine's
     * width/height). The header is parsed through `openEmbeddedDib` itself — the same
     * dispatch, validation and refusal logic the decode will run — and cached per
     * frame: the parse happens LAZILY, on the first `frameSize` call for that frame
     * (never for every frame at once), and it READS the source forward (the body
     * cache grows through the entry's header — a read side-effect, bounded at
     * 124 bytes for a DIB and 24 for a PNG's IHDR dimensions; the pixel payload is
     * not pulled). A PNG-typed entry answers the IHDR's truth the same way (the
     * embedded header wins; [EmbeddedPngDecoder] is not consulted — the dimensions
     * are plain bytes 16..24). When the header cannot be parsed (a truncated
     * header) or is refused, the decode fails
     * truthfully with nothing written — a failed entry settles with the zero-filled
     * lift of the declared size — so the directory declaration is a safe fallback
     * for the caller's sizing.
     */
    override fun frameSize(frame: Int): ImageSize {
        if (frame < 0 || frame >= entries.size) return ImageSize(width, height)
        return frameGeometry[frame] ?: computeFrameSize(frame).also { frameGeometry[frame] = it }
    }

    /**
     * The PRODUCED geometry of [frame]: the entry's encoded truth walked
     * against the target at its OWN divisor (the design §4.1 per-entry
     * sampling — the ICO entries are images of their own, each at its own
     * walk). `frameSize`'s lazy parse feeds it; without the intent this is
     * `frameSize` itself.
     */
    override fun producedSize(frame: Int): ImageSize {
        val intent = target ?: return frameSize(frame)
        val geometry = frameSize(frame)
        val divisor = Resampler.computeSampleSize(geometry.width, geometry.height, intent.width, intent.height)
        val (outWidth, outHeight) = Resampler.sampledSize(geometry.width, geometry.height, divisor)
        return ImageSize(outWidth, outHeight)
    }

    /** The per-frame produced sizes (F2: the DIB truth, computed on demand). */
    private val frameGeometry = arrayOfNulls<ImageSize>(entries.size)

    private fun computeFrameSize(frame: Int): ImageSize {
        val entry = entries[frame]
        val declared = ImageSize(entry.width, entry.height)
        // The same directory-level guard `decodeEntry` applies first: an offset
        // inside the directory is refused `InvalidInput` by the decode — the
        // fallback here keeps `frameSize` exception-free (the wrapped path then
        // settles the identical refusal, the lift sized by the same `declared`).
        if (startsInsideDirectory(entry)) return declared
        // G2: the HEADER BLOCK is all frameSize needs — for a PNG payload the
        // 24 bytes through the IHDR dimensions; for a DIB payload the header
        // (12/40/108/124) plus its BITFIELDS masks (12, the INFO layout only)
        // plus its palette (the entries the header declares — an 8-bpp entry's
        // 1 024-byte palette is part of the header block the decode parses).
        // The pixel payload is not pulled at plan time (the D6 read profile).
        ensureBodyThrough(entry.imageOffset + 124L) // EOF caps the cache (the
        // dispatch bound: the IHDR's 24 bytes, a DIB header's fields, the
        // palette size's own fields — the DIB header block below may grow it)
        val available = bodyFilled + bodyStart - entry.imageOffset
        if (available <= 0L) return declared
        val off = (entry.imageOffset - bodyStart).toInt()
        if (available >= 24L && bodyCache[off] == 0x89.toByte() && bodyCache[off + 1] == 0x50.toByte()) {
            // A PNG-typed entry: the produced geometry is the IHDR's truth (the
            // embedded header wins, the directory declaration is informational —
            // the same rule the DIB path follows). The dimensions sit 16 bytes in:
            // signature (8) + length (4) + "IHDR" (4).
            fun be32(i: Int): Long =
                (bodyCache[off + i].toLong() and 0xFF) shl 24 or
                    ((bodyCache[off + i + 1].toLong() and 0xFF) shl 16) or
                    ((bodyCache[off + i + 2].toLong() and 0xFF) shl 8) or
                    (bodyCache[off + i + 3].toLong() and 0xFF)
            val width = be32(16)
            val height = be32(20)
            if (width in 1..Int.MAX_VALUE.toLong() && height in 1..Int.MAX_VALUE.toLong()) {
                return ImageSize(width.toInt(), height.toInt())
            }
            return declared // a malformed IHDR: the decode settles the truthful verdict
        }
        // The DIB header block's extent (the values the cache holds; a field
        // the short prefix cannot reach falls back to the palette-cap default).
        fun u16At(i: Int): Long =
            (bodyCache[off + i].toLong() and 0xFF) or ((bodyCache[off + i + 1].toLong() and 0xFF) shl 8)
        fun u32At(i: Int): Long =
            u16At(i).toLong() or ((bodyCache[off + i + 2].toLong() and 0xFF) shl 16) or
                ((bodyCache[off + i + 3].toLong() and 0xFF) shl 24)
        val headerSize = if (available >= 4L) u32At(0) else 0L
        val headerBlock = when (headerSize) {
            12L -> { // CORE: width u16@4, height u16@6, bpp u16@10; the palette has no clrUsed
                val bpp = if (available >= 12L) u16At(10).toInt() else 8
                12L + 3L * (1L shl bpp.coerceIn(0, 8))
            }
            40L, 108L, 124L -> {
                // The bare DIB's payload-relative field offsets (the ICO
                // entry's payload has NO file header): biBitCount @14,
                // biCompression @16, biClrUsed @32 — the standalone-BMP file
                // offsets (30/46) sit 14 bytes higher and read the wrong
                // fields (the trap-palette trap).
                val bpp = if (available >= 16L) u16At(14).toInt() else 8
                val clrUsed = if (available >= 36L) u32At(32) else 0L
                val compression = if (available >= 20L) u32At(16) else 0L
                val masks = if (compression == 3L && headerSize == 40L) 12L else 0L
                val entries = if (bpp > 8) 0L else {
                    val maxEntries = 1L shl bpp.coerceIn(0, 8)
                    if (clrUsed > 0) clrUsed.coerceAtMost(maxEntries) else maxEntries
                }
                headerSize + masks + entries * 4L
            }
            else -> 124L // an unparseable header: the decode refuses, `declared` stays the fallback
        }
        ensureBodyThrough(entry.imageOffset + headerBlock) // EOF caps the cache
        val bounded = WindowSource(
            (entry.imageOffset - bodyStart),
            minOf(entry.bytesInRes, bodyFilled + bodyStart - entry.imageOffset),
        )
        return when (val opened = BmpEngine.openEmbeddedDib(bounded, Buffer())) {
            is EngineOpen.Ready -> {
                val engine = opened.engine as BmpEngine
                val size = ImageSize(engine.width, engine.height)
                engine.close()
                size
            }
            is EngineOpen.Refused -> declared
        }
    }

    /** Pulls the directory (open); the body cache fills through it afterwards. */
    private val reader = PullReader(source, scratch)

    /**
     * The entry windows live wherever the directory points, so the body region
     * (everything after the directory) is cached as it streams past — icons are
     * small, and a cached body gives every entry random access to its OWN
     * `[imageOffset, imageOffset + bytesInRes)` window (B1: offsets are the truth;
     * contiguity is not assumed). `bodyFilled` bytes of `bodyCache` are valid; EOF
     * caps it (deeper entries then settle `IncompleteInput`).
     */
    private val bodyStart = 6L + 16L * entries.size

    /**
     * The directory-level entry guard (the single source both callers apply):
     * an entry window pointing INSIDE the directory is refused `InvalidInput`
     * (B1: the offsets are the truth — but not the layout's).
     */
    private fun startsInsideDirectory(entry: Entry): Boolean = entry.imageOffset < bodyStart

    private var bodyCache = ByteArray(0)
    private var bodyFilled = 0L

    /** The windows of the entries already decoded (overlap = truthful refusal). */
    private val decodedWindows = ArrayList<LongArray>()

    /** The next entry the sequential pass stages. */
    private var pulledThrough = -1

    /** Decoded frames (staged; re-delivered on any-order reads and re-arms). */
    private val frames = arrayOfNulls<Frame>(entries.size)

    /** Per-entry failure verdicts (a failed frame settles with the inner's verdict). */
    private val entryVerdicts = arrayOfNulls<EngineStatus>(entries.size)

    /** The decoded-row counts of the failed entries (the settled lift's truth). */
    private val entryDecoded = IntArray(entries.size)

    /** The decoded TOP-prefix counts of the failed entries (0 for bottom-up DIBs). */
    private val entryTop = IntArray(entries.size)

    /** The truthful refusal details (the read verdicts carry only statuses). */
    private val entryDetails = arrayOfNulls<String>(entries.size)

    /** The delivery cursors and latched verdicts, per frame. */
    private val cursors = IntArray(entries.size)
    private val latches = arrayOfNulls<EngineStatus>(entries.size)

    override fun read(frame: Int, dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead {
        if (frame < 0 || frame >= entries.size) {
            return EngineRead(EngineStatus.InvalidArgument, 0)
        }
        if (maxRows < 1) return EngineRead(EngineStatus.InvalidArgument, 0)
        latches[frame]?.let { return EngineRead(it, 0) } // terminal repeat: rows = 0
        // The pass stages EVERY entry it moves across (a forward-only source cannot
        // revisit a payload), so any-order reads work after the first, deepest one.
        while (pulledThrough < frame) {
            val next = pulledThrough + 1
            val verdict = decodeEntry(next) // the decode advances pulledThrough
            if (verdict === EntryOutcome.TransientOom) {
                // The transient allocation refusal crossed mid-pass: the pass is
                // rolled back to this entry, nothing is written or latched — the
                // driver throws the named OOM and a disarmed retry re-decodes.
                return EngineRead(EngineStatus.OutOfMemory, 0)
            }
            if (verdict is EntryOutcome.Failed && next == frame) {
                // The requested entry itself failed: settle it now (one call, the
                // inner's verdict, the DECODED-row count).
                return settle(frame, dst, offset, stride, verdict.status, verdict.decoded, verdict.top)
            }
            // An intermediate entry's failure must not block deeper frames: its
            // payload rest is consumed, the pass moves on, and its own read settles
            // with the recorded verdict when that frame is requested.
        }
        val failure = entryVerdicts[frame]
        if (failure != null) {
            return settle(frame, dst, offset, stride, failure, entryDecoded[frame], entryTop[frame])
        }
        val decoded = frames[frame]
        if (decoded == null) {
            // The pass could not reach this entry (EOF mid-payload earlier).
            return settle(frame, dst, offset, stride, EngineStatus.IncompleteInput, 0, 0)
        }
        var written = 0
        while (cursors[frame] < decoded.height && written < maxRows) {
            val rowStart = cursors[frame] * decoded.width * 4
            decoded.pixels.copyInto(dst, offset + written * stride, rowStart, rowStart + decoded.width * 4)
            cursors[frame]++
            written++
        }
        if (cursors[frame] >= decoded.height) {
            latches[frame] = EngineStatus.Done
            return EngineRead(EngineStatus.Done, written) // the final delivery
        }
        return EngineRead(EngineStatus.Rows, written) // progress; call again
    }

    /**
     * The outcome of one entry decode: `null` = staged for delivery, [Failed] = the
     * entry settled with a truthful terminal verdict (its pixels staged — the lift
     * zero-fills the gaps), [TransientOom] = a transient allocation refusal — NOTHING
     * is latched or staged, the sequential pass rolls back to this entry so the next
     * read re-decodes it (the top-level route's in-place recovery semantics).
     */
    private sealed interface EntryOutcome {

        /** The entry failed terminally: `(status, decodedRows, topRows)`. */
        data class Failed(val status: EngineStatus, val decoded: Int, val top: Int) : EntryOutcome

        /** The transient allocation refusal: never a terminal verdict. */
        data object TransientOom : EntryOutcome
    }

    /**
     * Rolls entry [index]'s partial decode state back (the pass marker, the verdict
     * bookkeeping, any staging) and answers [EntryOutcome.TransientOom]. The caller
     * answers `OutOfMemory` WITHOUT settle — nothing latches — so a disarmed
     * same-session retry re-decodes the entry in place, byte-identically (the
     * top-level PNG route's transient-OOM disposition, mirrored).
     */
    private fun transientOom(index: Int): EntryOutcome {
        pulledThrough = index - 1
        entryVerdicts[index] = null
        entryDetails[index] = null
        entryDecoded[index] = 0
        entryTop[index] = 0
        frames[index] = null
        latches[index] = null
        cursors[index] = 0
        return EntryOutcome.TransientOom
    }

    /**
     * Decodes entry [index]: seeks the cached body to the entry's OWN window
     * (`[imageOffset, imageOffset + bytesInRes)` — B1: the offsets are the truth),
     * checks the explicit PNG-type magic, and decodes through the embedded BMP
     * engine. Returns [EntryOutcome.Failed] when the entry itself failed, or
     * `null` on success.
     */
    private fun decodeEntry(index: Int): EntryOutcome? {
        pulledThrough = index // staged or verdicted by the end of this call
        val entry = entries[index]
        if (startsInsideDirectory(entry)) {
            entryVerdicts[index] = EngineStatus.InvalidInput
            entryDetails[index] =
                "the entry imageOffset (${entry.imageOffset}) lies inside the directory (ends at $bodyStart)"
            return EntryOutcome.Failed(EngineStatus.InvalidInput, 0, 0)
        }
        ensureBodyThrough(entry.imageOffset + entry.bytesInRes) // EOF caps the cache (RR2: grows on read)
        val available = bodyFilled + bodyStart - entry.imageOffset
        if (available <= 0L) {
            // The window STARTS past the cached body (an offset beyond EOF).
            entryVerdicts[index] = EngineStatus.IncompleteInput
            entryDetails[index] = "the stream ends before the entry window"
            entryDecoded[index] = 0
            return EntryOutcome.Failed(EngineStatus.IncompleteInput, 0, 0)
        }
        if (overlapsADecodedWindow(entry)) {
            entryVerdicts[index] = EngineStatus.InvalidInput
            entryDetails[index] =
                "the entry window [${entry.imageOffset}, ${entry.imageOffset + entry.bytesInRes}) overlaps an already-decoded entry"
            return EntryOutcome.Failed(EngineStatus.InvalidInput, 0, 0)
        }
        val off = (entry.imageOffset - bodyStart).toInt()
        val isPngPayload = available >= 8 &&
            bodyCache[off] == 0x89.toByte() && bodyCache[off + 1] == 0x50.toByte() &&
            bodyCache[off + 2] == 0x4E.toByte() && bodyCache[off + 3] == 0x47.toByte() &&
            bodyCache[off + 4] == 0x0D.toByte() && bodyCache[off + 5] == 0x0A.toByte() &&
            bodyCache[off + 6] == 0x1A.toByte() && bodyCache[off + 7] == 0x0A.toByte()
        if (isPngPayload) {
            val decoder = pngDecoder
                ?: return refusePngPayloadWithoutDecoder(index)
            return decodePngEntry(index, entry, off, available, decoder)
        }
        // RR1: a window cut by EOF decodes the CACHED PREFIX — the inner engine
        // settles IncompleteInput with the truthful decoded-row count. The
        // sampled intent rides along: the inner engine samples at its own
        // divisor (the design §4.1 propagation).
        val bounded = WindowSource(off.toLong(), minOf(entry.bytesInRes, available))
        val inner = when (val opened = BmpEngine.openEmbeddedDib(bounded, Buffer(), target)) {
            is EngineOpen.Ready -> opened.engine as BmpEngine // openEmbeddedDib only builds BmpEngines
            is EngineOpen.Refused -> {
                entryVerdicts[index] = opened.status
                entryDetails[index] = opened.detail
                entryDecoded[index] = 0
                return EntryOutcome.Failed(opened.status, 0, 0)
            }
        }
        // The PRODUCED geometry (the sampled per-entry size — the inner engine
        // stages the kept rows only): the plane and the delivery follow it.
        val produced = inner.producedSize(0)
        val width = produced.width
        val height = produced.height
        // M1: the produced geometry can still be large (the encoded envelope
        // bounds each axis) — check the Long product BEFORE allocating (no
        // Int overflow crash). The budget guards the ALLOCATION: the sampled
        // plane, not the encoded canvas the grid never materializes.
        val planeBytes = width.toLong() * 4L * height
        if (frameBudgetExceeded(width, height)) {
            inner.close()
            entryVerdicts[index] = EngineStatus.Limit
            entryDetails[index] =
                "the decoded canvas $width×$height (${planeBytes / (1L shl 20)} MiB) exceeds the frame budget (${MAX_FRAME_BYTES / (1L shl 20)} MiB)"
            entryDecoded[index] = 0
            return EntryOutcome.Failed(EngineStatus.Limit, 0, 0)
        }
        val plane = ByteArray(planeBytes.toInt())
        val innerRead = inner.read(0, plane, 0, width * 4, height)
        inner.close()
        decodedWindows.add(longArrayOf(entry.imageOffset, entry.imageOffset + entry.bytesInRes))
        if (innerRead.status != EngineStatus.Done) {
            frames[index] = Frame(width, height, plane) // the inner lift zero-filled the gaps
            entryVerdicts[index] = innerRead.status
            entryDecoded[index] = innerRead.rows ?: 0
            entryTop[index] = innerRead.topRows ?: entryDecoded[index]
            return EntryOutcome.Failed(innerRead.status, entryDecoded[index], entryTop[index])
        }
        // The inner embedded engine already applied the AND-mask combination rule.
        frames[index] = Frame(width, height, plane)
        return null
    }

    /** The decoded-canvas budget per entry (M1: products checked in Long → `Limit`). */
    private fun frameBudgetExceeded(width: Int, height: Int): Boolean =
        width.toLong() * 4L * height > MAX_FRAME_BYTES

    /**
     * The pre-K2 scoping verdict, kept for the pure-Kotlin default (the hook is
     * null): the PNG magic at the entry offset is RECOGNIZED (a truthful refusal,
     * not a nonsense DIB-size message); M5: the refusal writes nothing.
     */
    private fun refusePngPayloadWithoutDecoder(index: Int): EntryOutcome {
        entryVerdicts[index] = EngineStatus.Unsupported
        entryDetails[index] =
            "a PNG-typed ICO entry needs a PNG decoder (the scoping decision in the task-3 report)"
        entryDecoded[index] = 0
        return EntryOutcome.Failed(EngineStatus.Unsupported, 0, 0)
    }

    /**
     * Decodes a PNG-typed entry through the injected [EmbeddedPngDecoder] (the K2
     * round): the entry's window is buffered (`[imageOffset, imageOffset +
     * bytesInRes)`, bounded by the cached body and the [MAX_FRAME_BYTES] budget),
     * handed to the hook, and the outcome takes the exact place the BmpEngine
     * product takes for a DIB payload — the same staging, budget guard,
     * overlap registration and truthful settled verdicts. Returns
     * [EntryOutcome.Failed] when the entry itself failed, `null` on success, and
     * [EntryOutcome.TransientOom] — with the pass rolled back — when an
     * allocation refusal crossed (nothing latched, the retry re-decodes).
     */
    private fun decodePngEntry(
        index: Int,
        entry: Entry,
        off: Int,
        available: Long,
        decoder: EmbeddedPngDecoder,
    ): EntryOutcome? {
        val windowBytes = minOf(entry.bytesInRes, available)
        if (windowBytes > MAX_FRAME_BYTES) {
            entryVerdicts[index] = EngineStatus.Limit
            entryDetails[index] =
                "the PNG payload window ($windowBytes bytes) exceeds the frame budget " +
                    "(${MAX_FRAME_BYTES / (1L shl 20)} MiB)"
            entryDecoded[index] = 0
            return EntryOutcome.Failed(EngineStatus.Limit, 0, 0)
        }
        val png = bodyCache.copyOfRange(off, (off + windowBytes).toInt())
        // The sampled intent rides the hook (the row-skip plan): the hook
        // computes the divisor from the embedded PNG's own IHDR truth and
        // transmits it as the native `sample_size` — the same row-skip route
        // a top-level sampled PNG streams through.
        val inner = when (val opened = decoder.open(png, target)) {
            is EngineOpen.Ready -> opened.engine
            is EngineOpen.Refused -> {
                // A transient allocation refusal is NOT a verdict: roll the pass
                // back (the hook closed its session behind the refusal).
                if (opened.status == EngineStatus.OutOfMemory) return transientOom(index)
                entryVerdicts[index] = opened.status
                entryDetails[index] = opened.detail
                entryDecoded[index] = 0
                return EntryOutcome.Failed(opened.status, 0, 0)
            }
        }
        // The PRODUCED geometry (the sampled IHDR truth) sizes the plane and
        // the delivery; the M1 budget guards the allocation (the sampled
        // plane), checked in Long BEFORE it happens.
        val produced = inner.producedSize(0)
        val width = produced.width
        val height = produced.height
        val planeBytes = width.toLong() * 4L * height
        if (frameBudgetExceeded(width, height)) {
            inner.close()
            entryVerdicts[index] = EngineStatus.Limit
            entryDetails[index] =
                "the decoded canvas $width×$height (${planeBytes / (1L shl 20)} MiB) exceeds the frame budget " +
                    "(${MAX_FRAME_BYTES / (1L shl 20)} MiB)"
            entryDecoded[index] = 0
            return EntryOutcome.Failed(EngineStatus.Limit, 0, 0)
        }
        val plane = ByteArray(planeBytes.toInt())
        // The inner engine streams rows (a top-down source: the decoded rows are a
        // TOP prefix — the settled topRows refinement stays the default `rows`).
        // A settled verdict's `rows` is the frame's DECODED count (the BMP inner's
        // single-call contract, mirrored across the loop).
        var delivered = 0
        var outcome = inner.read(0, plane, 0, width * 4, height)
        while (outcome.status == EngineStatus.Rows) {
            val rows = outcome.rows ?: 0
            if (rows <= 0) { // protocol stall guard: never produced
                outcome = EngineRead(EngineStatus.Internal, delivered, delivered)
                break
            }
            delivered += rows
            outcome = inner.read(0, plane, delivered * width * 4, width * 4, height - delivered)
            if (outcome.status != EngineStatus.Rows) {
                outcome = outcome.copy(rows = delivered + (outcome.rows ?: 0), topRows = null)
            }
        }
        if (outcome.status == EngineStatus.Done) outcome = outcome.copy(rows = delivered + (outcome.rows ?: 0))
        inner.close()
        if (outcome.status == EngineStatus.OutOfMemory) {
            // The transient leaf: the driver throws the named OOM with NOTHING
            // written or latched — the disarmed same-session retry re-decodes the
            // entry in place (the top-level PNG route's disposition, mirrored).
            return transientOom(index)
        }
        // The window is spent either way (the BMP path registers after its read
        // too): a later overlapping entry refuses `InvalidInput` against it.
        decodedWindows.add(longArrayOf(entry.imageOffset, entry.imageOffset + entry.bytesInRes))
        if (outcome.status != EngineStatus.Done) {
            frames[index] = Frame(width, height, plane) // the lift zero-fills the gaps
            entryVerdicts[index] = outcome.status
            entryDecoded[index] = outcome.rows ?: 0
            entryTop[index] = outcome.topRows ?: entryDecoded[index]
            return EntryOutcome.Failed(outcome.status, entryDecoded[index], entryTop[index])
        }
        // PNG entries carry no AND mask — their own alpha channel is the truth.
        frames[index] = Frame(width, height, plane)
        return null
    }

    /**
     * Caches the body region through absolute [end]; `false` when the stream ends
     * first (the cache then holds exactly what exists). The cache grows IN BOUNDED
     * STEPS AS BYTES ARRIVE — never to the declared window end (RR2: a 32-byte file
     * citing a 1 GiB window stays O(bytes actually read), no pre-allocation).
     */
    private fun ensureBodyThrough(end: Long): Boolean {
        val need = end - bodyStart
        if (need <= bodyFilled) return true
        while (bodyFilled < need) {
            if (bodyFilled >= bodyCache.size.toLong()) {
                val step = minOf(need - bodyFilled, 65536L)
                bodyCache = bodyCache.copyOf((bodyFilled + step).toInt())
            }
            val b = reader.byte() ?: return false // EOF: the cache holds what exists
            bodyCache[bodyFilled.toInt()] = b
            bodyFilled++
        }
        return true
    }

    /**
     * `true` when [entry]'s declared window PARTIALLY overlaps an already-decoded
     * window. Byte-identical duplicate windows are ALLOWED (the ruling: the
     * predecessor decodes both; the cache makes the re-decode cheap).
     */
    private fun overlapsADecodedWindow(entry: Entry): Boolean {
        val start = entry.imageOffset
        val end = entry.imageOffset + entry.bytesInRes
        return decodedWindows.any { candidate ->
            start < candidate[1] && candidate[0] < end && !(start == candidate[0] && end == candidate[1])
        }
    }

    /**
     * The settled lift for a failed frame. kodec.h delivery rules: `IncompleteInput`
     * and `InvalidInput` deliver the whole frame (the decoded rows at their
     * positions, the never-decoded ones zero-filled) with `rows` = the DECODED
     * count; `Unsupported` and `Limit` refusals write NOTHING and report
     * `rows = 0` (M5). The verdict latches either way.
     */
    private fun settle(
        frame: Int,
        dst: ByteArray,
        offset: Int,
        stride: Int,
        verdict: EngineStatus,
        decodedRows: Int,
        topRows: Int,
    ): EngineRead {
        if (verdict == EngineStatus.Unsupported || verdict == EngineStatus.Limit) {
            cursors[frame] = frames[frame]?.height ?: entries[frame].height
            latches[frame] = verdict
            return EngineRead(verdict, 0) // refusals write nothing (kodec.h)
        }
        val decoded = frames[frame]
        // The lift geometry: the decoded frame's own (the sampled per-entry
        // size when the intent is on); the never-decoded fallback is the
        // buffer's own geometry — the produced canvas the session sized, zero
        // filled (the sampled intent lifts the produced canvas; without the
        // intent the v1 declared fallback stands).
        val fallback = if (target == null) {
            ImageSize(entries[frame].width, entries[frame].height)
        } else {
            producedSize(frame)
        }
        val height = decoded?.height ?: fallback.height
        val width = decoded?.width ?: fallback.width
        var placed = 0
        for (idx in cursors[frame] until height) {
            val start = offset + placed * stride
            if (decoded != null) {
                val rowStart = idx * width * 4
                decoded.pixels.copyInto(dst, start, rowStart, rowStart + width * 4)
            } else {
                for (i in 0 until width * 4) dst[start + i] = 0
            }
            placed++
        }
        cursors[frame] = height
        latches[frame] = verdict
        return EngineRead(verdict, decodedRows, topRows)
    }

    override fun restart(frame: Int) {
        if (frame < 0 || frame >= entries.size) return // out-of-range: guarded at read
        cursors[frame] = 0
        latches[frame] = null
    }

    /** The truthful refusal detail of [frame] (the read verdicts carry statuses only). */
    internal fun refusalDetail(frame: Int): String? = entryDetails[frame]

    override fun close() {
        scratch.clear()
    }

    /**
     * The staged footprint in bytes (the row-skip plan's memory-budget probe):
     * the decoded entries' PRODUCED planes — sampled per entry when the intent
     * is on (`~n²` down from `4·width·height` per entry; the body cache is the
     * container's own D6 cost, not staging).
     */
    internal val stagedBytes: Long
        get() {
            var total = 0L
            for (frame in frames) frame?.let { total += it.pixels.size.toLong() }
            return total
        }

    /**
     * A random-access sub-view over the cached body region: serves at most [limit]
     * bytes starting at the cache-relative [start] offset (the entry's window). The
     * inner engine keeps its own scratch (the single-owner discipline); this view
     * holds none — the bytes live in [bodyCache], already streamed.
     */
    private inner class WindowSource(private val start: Long, private val limit: Long) : RawSource {
        private var pos = 0L

        override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
            if (pos >= limit) return -1L
            val want = minOf(byteCount, limit - pos)
            var n = 0L
            while (n < want) {
                sink.writeByte(bodyCache[(start + pos).toInt()])
                pos++
                n++
            }
            return n
        }

        override fun close() {}
    }

    companion object {

        /** The decoded-canvas budget per entry (M1: products checked in Long → `Limit`). */
        private const val MAX_FRAME_BYTES = 1L shl 28 // 256 MiB of RGBA

        /** The complete ICO magic: reserved 0, type 1 (icon) — or 2 (cursor). */
        fun matches(prefix: ByteArray): Boolean =
            prefix.size >= 4 && prefix[0] == 0.toByte() && prefix[1] == 0.toByte() && prefix[3] == 0.toByte() &&
                (prefix[2] == 1.toByte() || prefix[2] == 2.toByte())

        fun open(
            source: RawSource,
            scratch: Buffer,
            pngDecoder: EmbeddedPngDecoder? = null,
            target: ImageSize? = null,
        ): EngineOpen {
            val reader = PullReader(source, scratch)

            // ICONDIR: reserved u16 (= 0), type u16 (1 = icon, 2 = cursor), count u16.
            val reserved = reader.u16le()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the ICO directory header is truncated")
            if (reserved != 0) {
                return EngineOpen.Refused(EngineStatus.InvalidInput, "the ICO reserved field must be 0, got $reserved")
            }
            val type = reader.u16le()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the ICO directory header is truncated")
            if (type != 1 && type != 2) {
                return EngineOpen.Refused(
                    EngineStatus.InvalidInput,
                    "the ICO type must be 1 (icon) or 2 (cursor), got $type",
                )
            }
            val count = reader.u16le()
                ?: return EngineOpen.Refused(EngineStatus.IncompleteInput, "the ICO directory header is truncated")
            if (count == 0) {
                return EngineOpen.Refused(EngineStatus.InvalidInput, "the ICO directory declares no images")
            }

            // ICONDIRENTRY × count: width/height bytes (0 = 256), colorCount, reserved,
            // planes, bitCount, bytesInRes, imageOffset. Structural corruption fails at
            // open; a bad ENTRY fails when its frame is read (per-entry granularity).
            val entries = ArrayList<Entry>(count)
            repeat(count) { index ->
                val raw = reader.pullBytes(16) ?: return EngineOpen.Refused(
                    EngineStatus.IncompleteInput,
                    "the ICO directory is truncated (entry $index)",
                )
                fun at(i: Int): Int = raw[i].toInt() and 0xFF
                val width = at(0).let { if (it == 0) 256 else it }
                val height = at(1).let { if (it == 0) 256 else it }
                val bytesInRes = (at(8)) or (at(9) shl 8) or (at(10) shl 16) or (at(11) shl 24)
                val imageOffset = (at(12)) or (at(13) shl 8) or (at(14) shl 16) or (at(15) shl 24)
                entries.add(Entry(width, height, bytesInRes.toLong() and 0xFFFFFFFFL, imageOffset.toLong() and 0xFFFFFFFFL))
            }
            // Frame order = the largest area first (the SkCodec-compatible policy —
            // SkIcoCodec serves the largest candidate by default; the predecessor
            // parity contract), ties keeping the file order (sortByDescending is
            // stable). The per-entry decode is untouched: only the frame indexing
            // changes.
            entries.sortByDescending { it.width.toLong() * it.height }
            return EngineOpen.Ready(IcoEngine(source, scratch, entries, pngDecoder, target))
        }
    }
}
