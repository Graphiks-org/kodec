package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer

/** LSB-first bit writer (the GIF LZW packing, mirrored from the decoder). */
internal class LzwBitWriter {
    val bytes = ArrayList<Byte>()
    private var bitPos = 0

    fun write(code: Int, width: Int) {
        for (i in 0 until width) {
            val bit = (code shr i) and 1
            val byteIndex = bitPos shr 3
            while (bytes.size <= byteIndex) bytes.add(0)
            if (bit == 1) bytes[byteIndex] = (bytes[byteIndex].toInt() or (1 shl (bitPos and 7))).toByte()
            bitPos++
        }
    }

    fun toByteArray(): ByteArray = bytes.toByteArray()
}

/**
 * A reference GIF LZW encoder (greedy, standard): emits clear first, grows the code
 * width exactly like the decoder (symmetric next-code bookkeeping), saturates at
 * 4096 by emitting a clear, ends with EOI — the round-trip oracle for the decoder.
 */
/**
 * A reference GIF LZW encoder (greedy, standard): emits clear first, ends with EOI.
 * The encoder's table runs ONE ENTRY AHEAD of the decoder's (it adds the string at
 * emit time; the decoder adds it one code later), so the WIDTH schedule tracks the
 * DECODER's lagging counter: it grows when the decoder's `next` reaches `1 << width`
 * (one emitted code behind the encoder's own counter — using `==` against the
 * encoder's own counter desyncs the streams).
 */
/**
 * A reference GIF LZW encoder (greedy, standard): emits clear first, ends with EOI.
 * The encoder's table runs ONE ENTRY AHEAD of the decoder's (it adds the string at
 * emit time; the decoder adds it one code later), so the WIDTH schedule tracks the
 * DECODER's lagging counter: it grows when the decoder's `next` reaches `1 << width`
 * (one emitted code behind the encoder's own counter — using `==` against the
 * encoder's own counter desyncs the streams). When the table saturates at 4096 the
 * encoder emits a clear (at the current width) and resets both schedules.
 */
internal fun encodeGifLzw(pixels: ByteArray, minCodeSize: Int): ByteArray {
    val clear = 1 shl minCodeSize
    val end = clear + 1
    val bits = LzwBitWriter()
    var next = clear + 2 // the encoder's own table (one ahead of the decoder's)
    var decoderNext = clear + 2 // the decoder's table growth schedule
    var width = minCodeSize + 1
    var codesEmitted = 0 // since the last clear (the decoder's first code adds nothing)
    val table = HashMap<String, Int>()
    for (i in 0 until clear) table.put(i.toString(), i)

    fun resetAfterSaturating() {
        next = clear + 2
        decoderNext = clear + 2
        width = minCodeSize + 1
        codesEmitted = 0
        table.clear()
        for (i in 0 until clear) table.put(i.toString(), i)
    }

    fun writeCode(code: Int) {
        bits.write(code, width)
        codesEmitted++
        if (codesEmitted >= 2) { // the decoder adds an entry at its 2nd+ code
            decoderNext++
            if (decoderNext == (1 shl width) && width < 12) width++
        }
    }

    fun emitWithSaturation(code: Int) {
        writeCode(code)
        if (next >= 4096) { // the table is full: the clear resets both sides
            writeCode(clear)
            resetAfterSaturating()
        }
    }

    writeCode(clear)
    codesEmitted = 0 // the clear is not a data code: the schedule starts at the first data code
    var current = (pixels[0].toInt() and 0xFF).toString()
    for (i in 1 until pixels.size) {
        val candidate = current + "#" + (pixels[i].toInt() and 0xFF)
        if (table.containsKey(candidate)) {
            current = candidate
        } else {
            val code = table[current]
            if (code == null) println("DBGMISS current='$current' missing at i=$i")
            emitWithSaturation(code!!)
            if (next < 4096) table[candidate] = next++
            current = (pixels[i].toInt() and 0xFF).toString()
        }
    }
    val fin = table[current]
    if (fin == null) println("DBGMISS final='$current' missing")
    emitWithSaturation(fin!!)
    writeCode(end)
    return bits.toByteArray()
}


/** A GIF file builder: header, logical screen, optional NETSCAPE, frames, trailer. */
internal class GifFrameFixture(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val pixels: ByteArray,
    val minCodeSize: Int = 2,
    val interlaced: Boolean = false,
    val transparentIndex: Int = -1,
    val disposal: Int = 0,
    val delayHundredths: Long = 0,
)

internal fun gifFile(
    width: Int,
    height: Int,
    globalPalette: ByteArray, // RGB triplets
    frames: List<GifFrameFixture>,
    netscapeLoop: Int? = null,
    version: String = "GIF89a",
    backgroundColorIndex: Int = 0,
): ByteArray {
    val out = ArrayList<Byte>()
    fun b(v: Int) = out.add(v.toByte())
    fun u16(v: Int) { b(v and 0xFF); b((v shr 8) and 0xFF) }
    version.forEach { b(it.code) }
    u16(width)
    u16(height)
    val gctEntries = globalPalette.size / 3
    val sizeBits = when (gctEntries) {
        2 -> 0; 4 -> 1; 8 -> 2; 16 -> 3; 32 -> 4; 64 -> 5; 128 -> 6; else -> 7
    }
    b(0x80 or sizeBits) // global color table present
    b(backgroundColorIndex)
    b(0) // aspect
    globalPalette.forEach { b(it.toInt() and 0xFF) }
    if (netscapeLoop != null) {
        b(0x21); b(0xFF); b(11)
        "NETSCAPE2.0".forEach { b(it.code) }
        b(3); b(1); u16(netscapeLoop)
        b(0)
    }
    for (frame in frames) {
        // Graphic control extension.
        b(0x21); b(0xF9); b(4)
        val tFlag = if (frame.transparentIndex >= 0) 0x02 else 0
        b(((frame.disposal and 0x7) shl 2) or tFlag)
        u16(frame.delayHundredths.toInt())
        b(frame.transparentIndex.let { if (it < 0) 0 else it })
        b(0)
        // Image descriptor.
        b(0x2C)
        u16(frame.left); u16(frame.top); u16(frame.width); u16(frame.height)
        val packed = (if (frame.interlaced) 0x40 else 0)
        b(packed)
        b(frame.minCodeSize)
        val data = encodeGifLzw(frame.pixels, frame.minCodeSize)
        var at = 0
        while (at < data.size) {
            val chunk = minOf(255, data.size - at)
            b(chunk)
            for (i in 0 until chunk) b(data[at + i].toInt() and 0xFF)
            at += chunk
        }
        b(0)
    }
    b(0x3B)
    return out.toByteArray()
}
