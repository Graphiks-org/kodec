package org.graphiks.kodec.internal.engines

import org.graphiks.kodec.ImageFormat

/**
 * The magic registry of the pure-Kotlin engines (design §6.7): decides, from a stream
 * prefix, which format the Kotlin layer would decode. The decision mirrors the shared
 * sniff's precedence (design §6.2 D6: the ICO container shares WBMP's leading `00 00`,
 * so ICO's complete magic — type 1 icon or type 2 cursor — wins first).
 */
internal object EngineSniffer {

    /** The pure-Kotlin engine format for [prefix], or `null` when none matches. */
    fun detect(prefix: ByteArray): ImageFormat? = when {
        GifEngine.matches(prefix) -> ImageFormat.GIF
        IcoEngine.matches(prefix) -> ImageFormat.ICO
        BmpEngine.matches(prefix) -> ImageFormat.BMP
        WbmpEngine.matches(prefix) -> ImageFormat.WBMP
        else -> null
    }
}
