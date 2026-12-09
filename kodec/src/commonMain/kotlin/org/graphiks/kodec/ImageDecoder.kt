package org.graphiks.kodec

import kotlinx.io.Buffer
import kotlinx.io.RawSource

/**
 * The decode facade: probe headers, open streaming sessions, or decode a
 * whole first frame.
 */
public object ImageDecoder {

    /**
     * Decodes the first frame into a new [Image]. The [source] is never
     * closed by kodec; its lifecycle stays the caller's.
     */
    public fun decode(source: RawSource, options: DecodeOptions = DecodeOptions()): Image =
        open(source, options).use { session -> session.readFrame(0) }

    /**
     * Decodes the first frame of [bytes] into a new [Image].
     */
    public fun decode(bytes: ByteArray, options: DecodeOptions = DecodeOptions()): Image =
        decode(Buffer().apply { write(bytes, 0, bytes.size) }, options)

    /**
     * Reads the headers alone, as far as the format allows. The [source] is
     * never closed by kodec; it is only consumed up to what the headers
     * required — on a 64 KiB chunking granularity, so a small stream may be
     * drained completely while a large one keeps the bytes past the headers
     * readable. The whole-input formats are the exception, and a probe of
     * those consumes the complete source: the pure-Kotlin engines
     * (GIF/BMP/ICO/WBMP — GIF's frame table and NETSCAPE loop are only known
     * at the trailer), WebP (a whole-file format), and every animated PNG —
     * once the headers name more than one frame, the frame table is
     * end-of-stream-gated (a session never reports a frame list it cannot
     * read yet), so the probe drains to EOF whatever the chunk layout; the
     * second spec layout withholds even the headers until then. Pending a
     * routing ruling, BMP/ICO/WBMP could stream their headers lazily.
     */
    public fun probe(source: RawSource): ImageInfo = platformProbe(source)

    /**
     * Opens a decode session. Reads what the format demands (the headers and,
     * for the whole-session reads, the complete stream; the pure-Kotlin
     * formats GIF/BMP/ICO/WBMP are whole-input and read everything here).
     * The [source] is never closed by kodec.
     */
    public fun open(source: RawSource, options: DecodeOptions = DecodeOptions()): ImageDecodeSession =
        platformOpen(source, options)
}

/** The platform decode entry points; implemented per target (JVM for now). */
internal expect fun platformProbe(source: RawSource): ImageInfo

internal expect fun platformOpen(source: RawSource, options: DecodeOptions): ImageDecodeSession
