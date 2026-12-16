package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat

/**
 * The shared ICO test fixtures: an ICO file is built from an ICONDIR type and a list
 * of entry payloads (each with its declared width/height directory bytes). Payloads
 * are laid out sequentially after the directory — the natural writer layout.
 */
internal class IcoEntry(
    val dirWidth: Int,
    val dirHeight: Int,
    val payload: ByteArray,
    val offset: Long? = null,
    val declaredSize: Long? = null, // the directory's bytesInRes override (RR2 probes)
)

internal fun u16le(v: Int): ByteArray = byteArrayOf(v.toByte(), (v shr 8).toByte())

internal fun u32le(v: Int): ByteArray = byteArrayOf(
    v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte(),
)

internal fun i32le(v: Int): ByteArray = u32le(v)

/** A grey-scale palette: entry [i] renders (i, i, i, opaque). */
internal fun greyPalette(entries: Int): ByteArray {
    val out = ByteArray(entries * 4)
    for (i in 0 until entries) {
        out[i * 4] = i.toByte()
        out[i * 4 + 1] = i.toByte()
        out[i * 4 + 2] = i.toByte()
    }
    return out
}

/**
 * An embedded BMP payload: a bare BITMAPINFOHEADER whose height covers the XOR rows
 * plus the AND-mask rows, the palette, the XOR plane (bottom-up, 4-byte stride) and
 * the AND mask (1 bpp, 32-bit-padded rows) — or an all-0 mask when omitted.
 */
internal fun icoBmpEntry(
    width: Int,
    height: Int,
    bpp: Int,
    xor: ByteArray,
    and: ByteArray? = null,
    compression: Int = 0,
    palette: ByteArray = greyPalette(if (bpp <= 8) 1 shl bpp else 0),
): ByteArray {
    val clrUsed = palette.size / 4
    val header = u32le(40) + i32le(width) + i32le(height * 2) + u16le(1) + u16le(bpp) +
        u32le(compression) + u32le(0) + i32le(0) + i32le(0) + u32le(clrUsed) + u32le(0)
    val maskRows = and ?: ByteArray(((width + 31) / 32 * 4) * height)
    return header + palette + xor + maskRows
}

/** An entry payload that is NOT a DIB (the PNG-typed entries; the magic is verbatim). */
internal fun icoPngEntry(): ByteArray = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, // the PNG signature
) + ByteArray(16)

// ── embedded PNG entries with real structure (the K2 fake-injected tests) ──

/** The CRC-32 of [data] (the PNG chunk checksum). */
internal fun pngCrc32(data: ByteArray): Int {
    var crc = -1
    for (b in data) {
        var c = crc xor (b.toInt() and 0xFF)
        repeat(8) { c = (c ushr 1) xor (-0x12477CE0 and (-(c and 1))) }
        crc = c
    }
    return crc.inv()
}

internal fun pngChunk(kind: String, payload: ByteArray): ByteArray {
    fun be32(v: Int): ByteArray = byteArrayOf(
        (v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte(),
    )
    val body = kind.encodeToByteArray() + payload
    return be32(payload.size) + body + be32(pngCrc32(body))
}

/**
 * A zlib stream of stored (uncompressed, BTYPE=00) deflate blocks over [raw]:
 * the 2-byte zlib header, one final block per ≤65535 bytes, the adler32 tail.
 * Byte-identical output for a given input (the fixtures' determinism).
 */
internal fun zlibStored(raw: ByteArray): ByteArray {
    val blocks = maxOf(1, (raw.size + 65534) / 65535)
    val out = ByteArray(2 + raw.size + 4 + 5 * blocks)
    out[0] = 0x78; out[1] = 0x01
    var at = 2
    var from = 0
    while (from < raw.size || raw.isEmpty() && from == 0) {
        val len = minOf(65535, raw.size - from)
        out[at] = if (from + len >= raw.size) 1.toByte() else 0.toByte()
        out[at + 1] = len.toByte(); out[at + 2] = (len shr 8).toByte()
        out[at + 3] = len.inv().toByte(); out[at + 4] = (len.inv() shr 8).toByte()
        raw.copyInto(out, at + 5, from, from + len)
        at += 5 + len
        from += len
        if (len == 0) break
    }
    // adler32 of raw
    var a = 1L
    var b = 0L
    for (byte in raw) {
        a = (a + (byte.toLong() and 0xFF)) % 65521
        b = (b + a) % 65521
    }
    val adler = ((b shl 16) or a).toInt()
    out[at] = (adler shr 24).toByte(); out[at + 1] = (adler shr 16).toByte()
    out[at + 2] = (adler shr 8).toByte(); out[at + 3] = adler.toByte()
    return out.copyOf(at + 4)
}

/** An iCCP chunk payload: the profile name, the NUL, the compression method 0
 *  (zlib), the zlib-compressed profile — the layout `raw_icc` parses. */
internal fun iccpPayload(name: String, profile: ByteArray): ByteArray =
    name.encodeToByteArray() + byteArrayOf(0, 0) + zlibStored(profile)

/**
 * A minimal valid-structure PNG entry: the signature, an IHDR declaring
 * [width]×[height] (8-bit RGBA), the [preIdat] colour chunks (each built by
 * [pngChunk]) between the IHDR and the IDAT, an IDAT of stored (uncompressed)
 * zlib blocks carrying [rows] filter-0 scanlines of the given pixel pattern,
 * and IEND. The pattern generator [pixel] answers (r, g, b, a) for (x, y). A
 * fake decoder only needs the header to parse; the bytes are still a
 * structurally complete PNG.
 */
internal fun icoPngEntryBytes(
    width: Int,
    height: Int,
    rows: Int = height,
    pixel: (x: Int, y: Int) -> IntArray = { _, _ -> intArrayOf(0, 0, 0, 255) },
    preIdat: List<Pair<String, ByteArray>> = emptyList(),
): ByteArray {
    val signature = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )
    val ihdr = ByteArray(13)
    ihdr[0] = (width shr 24).toByte(); ihdr[1] = (width shr 16).toByte()
    ihdr[2] = (width shr 8).toByte(); ihdr[3] = width.toByte()
    ihdr[4] = (height shr 24).toByte(); ihdr[5] = (height shr 16).toByte()
    ihdr[6] = (height shr 8).toByte(); ihdr[7] = height.toByte()
    ihdr[8] = 8 // bit depth
    ihdr[9] = 6 // color type RGBA
    val raw = ByteArray(rows * (width * 4 + 1))
    var at = 0
    for (y in 0 until rows) {
        raw[at++] = 0 // filter None
        for (x in 0 until width) {
            val rgba = pixel(x, y)
            raw[at++] = rgba[0].toByte(); raw[at++] = rgba[1].toByte()
            raw[at++] = rgba[2].toByte(); raw[at++] = rgba[3].toByte()
        }
    }
    val idat = zlibStored(raw)
    val colourChunks = preIdat.fold(ByteArray(0)) { acc, (kind, payload) ->
        acc + pngChunk(kind, payload)
    }
    return signature +
        pngChunk("IHDR", ihdr) +
        colourChunks +
        pngChunk("IDAT", idat) +
        pngChunk("IEND", ByteArray(0))
}

/** An [EmbeddedPngDecoder] fake over one pre-built [ImageEngine]. */
internal fun fakePngDecoder(engine: ImageEngine): EmbeddedPngDecoder = EmbeddedPngDecoder { _, _ ->
    EngineOpen.Ready(engine)
}

/**
 * The fake embedded-PNG engine: [width]×[height] RGBA rows from [rowFill] (called
 * per row index with the row's slice to write), delivered in batches of
 * [batchRows] per read; when [settledRows] is below [height] the read past it
 * settles `IncompleteInput` with the decoded count (the truncation fake). The
 * single-frame surface of `BmpEngine.openEmbeddedDib`'s product, mirrored.
 */
internal class FakePngEngine(
    frameWidth: Int,
    frameHeight: Int,
    private val rowFill: (y: Int) -> ByteArray,
    private val batchRows: Int = frameHeight,
    private val settledRows: Int = frameHeight,
) : ImageEngine {
    override val format = ImageFormat.PNG
    override val alphaMode = AlphaMode.UNPREMULTIPLIED
    override val width = frameWidth
    override val height = frameHeight

    private var cursor = 0
    private var latch: EngineStatus? = null

    override fun read(frame: Int, dst: ByteArray, offset: Int, stride: Int, maxRows: Int): EngineRead {
        latch?.let { return EngineRead(it, 0) }
        if (maxRows < 1) return EngineRead(EngineStatus.InvalidArgument, 0)
        var written = 0
        while (cursor < height && cursor < settledRows && written < maxRows && written < batchRows) {
            rowFill(cursor).copyInto(dst, offset + written * stride, 0, width * 4)
            cursor++
            written++
        }
        return when {
            cursor >= height -> {
                latch = EngineStatus.Done
                EngineRead(EngineStatus.Done, written)
            }
            cursor >= settledRows -> {
                latch = EngineStatus.IncompleteInput
                EngineRead(EngineStatus.IncompleteInput, written)
            }
            else -> EngineRead(EngineStatus.Rows, written)
        }
    }

    override fun restart(frame: Int) {
        cursor = 0
        latch = null
    }

    override fun close() {}
}

/**
 * Builds the ICO: the directory cites each entry's [IcoEntry.offset] when explicit
 * (B1: the offsets are the truth — gaps, reverse order), otherwise the payloads are
 * laid out sequentially after the directory. [body] replaces the payload region
 * entirely (gaps, exotic layouts).
 */
internal fun icoFile(entries: List<IcoEntry>, type: Int = 1, body: ByteArray? = null): ByteArray {
    val out = ArrayList<Byte>()
    fun b(v: Int) = out.add(v.toByte())
    fun u16(v: Int) { b(v); b(v shr 8) }
    fun u32(v: Int) { u16(v); u16(v shr 16) }
    u16(0) // reserved
    u16(type)
    u16(entries.size)
    var next = 6 + 16 * entries.size
    for (entry in entries) {
        val at = entry.offset ?: next.toLong()
        b(entry.dirWidth.let { if (it == 256) 0 else it })
        b(entry.dirHeight.let { if (it == 256) 0 else it })
        b(0) // colorCount
        b(0) // reserved
        u16(1) // planes
        u16(32) // bitCount (metadata only)
        u32((entry.declaredSize ?: entry.payload.size.toLong()).toInt())
        u32(at.toInt())
        next = (at + entry.payload.size).toInt()
    }
    if (body != null) {
        body.forEach { out.add(it) }
    } else {
        for (entry in entries) entry.payload.forEach { out.add(it) }
    }
    return out.toByteArray()
}

internal fun icoOpen(bytes: ByteArray): IcoEngine =
    when (val opened = IcoEngine.open(ChunkedSource(bytes), Buffer())) {
        is EngineOpen.Ready -> opened.engine as IcoEngine
        is EngineOpen.Refused -> throw IllegalStateException("unexpected refusal: ${opened.status} ${opened.detail}")
    }
