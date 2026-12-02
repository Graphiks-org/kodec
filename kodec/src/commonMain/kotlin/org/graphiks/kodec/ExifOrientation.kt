package org.graphiks.kodec

/**
 * The EXIF orientation of an image: values 1 to 8 of the standard.
 *
 * The orientation describes the transform that maps the encoded pixels to the
 * upright image. Values 5 to 8 swap the width and height of the encoded size.
 */
public enum class ExifOrientation(
    /** The EXIF orientation value, 1 to 8. */
    public val id: Int,
) {
    /** 1: the image is stored upright. */
    NORMAL(1),

    /** 2: mirrored horizontally. */
    FLIP_HORIZONTAL(2),

    /** 3: rotated by 180 degrees. */
    ROTATE_180(3),

    /** 4: mirrored vertically. */
    FLIP_VERTICAL(4),

    /** 5: mirrored horizontally, then rotated by 90 degrees counter-clockwise. */
    TRANSPOSE(5),

    /** 6: rotated by 90 degrees clockwise. */
    ROTATE_90(6),

    /** 7: mirrored horizontally, then rotated by 90 degrees clockwise. */
    TRANSVERSE(7),

    /** 8: rotated by 270 degrees clockwise. */
    ROTATE_270(8);

    /**
     * Whether applying this orientation to the encoded pixels swaps the
     * encoded width and height (`true` for the transposing values 5 to 8).
     */
    public val swapsDimensions: Boolean
        get() = this == TRANSPOSE || this == ROTATE_90 || this == TRANSVERSE || this == ROTATE_270
}
