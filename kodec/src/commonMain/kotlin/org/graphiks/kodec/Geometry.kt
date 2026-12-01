package org.graphiks.kodec

/** The dimensions of an image, in pixels. */
public data class ImageSize(
    /** The width, in pixels. */
    public val width: Int,

    /** The height, in pixels. */
    public val height: Int,
)

/** An axis-aligned integer rectangle. [right] and [bottom] are exclusive. */
public data class IntRect(
    /** The x coordinate of the left edge, in pixels. */
    public val left: Int,

    /** The y coordinate of the top edge, in pixels. */
    public val top: Int,

    /** The x coordinate of the right edge, exclusive, in pixels. */
    public val right: Int,

    /** The y coordinate of the bottom edge, exclusive, in pixels. */
    public val bottom: Int,
) {
    /** The distance from [left] to [right], in pixels. */
    public val width: Int
        get() = right - left

    /** The distance from [top] to [bottom], in pixels. */
    public val height: Int
        get() = bottom - top
}
