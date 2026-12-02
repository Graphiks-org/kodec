package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer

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
