package org.graphiks.kodec

/**
 * What the headers of an image describe, without decoding a single pixel.
 *
 * Constructed by kodec (probe, sessions); the constructor is internal so the
 * values always come from a real decode path.
 */
public class ImageInfo internal constructor(
    /** The format the image was recognized as. */
    public val format: ImageFormat,

    /** The encoded size, before any orientation is applied. */
    public val size: ImageSize,

    /**
     * The alpha mode the headers imply: [AlphaMode.OPAQUE] when the image
     * declares no alpha, [AlphaMode.UNPREMULTIPLIED] otherwise.
     */
    public val alphaMode: AlphaMode,

    /**
     * The colour space the image declares.
     *
     * The value is the declaration of the image the session serves: for a
     * multi-entry ICO that is the SERVED entry (the largest — the same
     * single-canvas convention `size` follows), so its chunks label the
     * session while the other entries keep their own pixels; a top-level
     * PNG/JPEG/WebP answers its own chunks.
     */
    public val colorProfile: ColorProfile,

    /** The EXIF orientation declared by the image, if any. */
    public val orientation: ExifOrientation,

    /** The number of frames: 1 when the image is not animated. */
    public val frameCount: Int,
) {
    /** Whether the image carries more than one frame. */
    public val isAnimated: Boolean
        get() = frameCount > 1
}
