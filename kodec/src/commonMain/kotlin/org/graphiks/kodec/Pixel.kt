package org.graphiks.kodec

/**
 * The layout of one pixel in a decoded or encoded image.
 *
 * kodec decodes into [RGBA_8888] by default; [BGRA_8888] is the byte-swapped
 * variant some renderers ask for.
 */
public enum class PixelFormat(
    /** The number of bytes one pixel occupies. */
    public val bytesPerPixel: Int,
) {
    /** Four bytes per pixel: red, green, blue, alpha — in this order. */
    RGBA_8888(4),

    /** Four bytes per pixel: blue, green, red, alpha — in this order. */
    BGRA_8888(4),
}

/**
 * How alpha is represented in the pixels.
 *
 * Images that declare no alpha read as [OPAQUE]; everything else reads as
 * [UNPREMULTIPLIED] unless explicitly asked for premultiplied output.
 */
public enum class AlphaMode {
    /** The pixels carry no usable alpha channel (fully opaque). */
    OPAQUE,

    /** Red, green and blue are premultiplied by alpha. */
    PREMULTIPLIED,

    /** Red, green and blue are straight (not premultiplied by alpha). */
    UNPREMULTIPLIED,
}
