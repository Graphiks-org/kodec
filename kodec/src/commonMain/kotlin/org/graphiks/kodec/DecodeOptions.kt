package org.graphiks.kodec

/**
 * What happens when an image turns out to be incomplete (truncated stream, or
 * corrupted after some pixels were already delivered).
 */
public enum class IncompletePolicy {
    /** An incomplete image: kodec throws [ImageDecodingException] with the [DecodeError] reason. */
    FAIL,

    /** An incomplete image: the decoded pixels are rendered, the rest is transparent black. */
    ACCEPT_PARTIAL,
}

/** Whether the decoded pixels carry the encoded orientation or the upright one. */
public enum class OrientationPolicy {
    /** The encoded pixels, as stored in the file. */
    RAW,

    /** The oriented image: the EXIF transform applied to the encoded pixels. */
    HONOR,
}

/**
 * Limits applied to the ENCODED dimensions — the ones the file declares —
 * before any scaling. An image whose declared dimensions exceed the limits
 * fails with [DecodeError.LIMIT_EXCEEDED] even when a smaller output size was
 * requested: the limits guard the decode surface, while the caller bounds the
 * output through [DecodeOptions.outputSize].
 *
 * Beyond the configured limits, kodec also enforces its own per-engine
 * geometry guards (libjpeg's maximum dimension, the WebP canvas limit, the
 * PNG staging envelope); those apply regardless of the configured values.
 */
public class DecodeLimits(
    /** The largest encoded width kodec accepts, in pixels. Must be positive. */
    public val maxWidth: Int,

    /** The largest encoded height kodec accepts, in pixels. Must be positive. */
    public val maxHeight: Int,
) {
    init {
        require(maxWidth > 0 && maxHeight > 0) {
            "decode limits must be positive: ${maxWidth}x${maxHeight}"
        }
    }
    public companion object {
        /**
         * The library default: 16384 x 16384 encoded pixels.
         *
         * The value bounds the decode surface at 16384 x 16384 — one gigabyte
         * of RGBA staging at most — while staying below the PNG staging
         * envelope and covering every WebP image the format allows (the WebP
         * canvas limit is 16383). JPEG's own engine guard (65500) is larger,
         * so an oversized JPEG still fails with [DecodeError.LIMIT_EXCEEDED]
         * under the default. Pass [DecodeLimits](`Int.MAX_VALUE`,
         * `Int.MAX_VALUE`) to defer entirely to the native guards.
         */
        public val DEFAULT: DecodeLimits = DecodeLimits(16384, 16384)
    }
}

/** The options of one decode. */
public class DecodeOptions public constructor(
    /** The exact target size of the decoded pixels; `null`: the encoded size. */
    public val outputSize: ImageSize? = null,

    /** The region to keep, in coordinates of the target size; `null`: the whole image. */
    public val crop: IntRect? = null,

    /** The pixel layout of the decoded pixels. */
    public val pixelFormat: PixelFormat = PixelFormat.RGBA_8888,

    /** `null`: the image's natural mode (OPAQUE, otherwise UNPREMULTIPLIED). */
    public val alphaMode: AlphaMode? = null,

    /** Which pixels the decode delivers: the encoded ones or the oriented image. */
    public val orientation: OrientationPolicy = OrientationPolicy.RAW,

    /** What happens when the image is incomplete. */
    public val incomplete: IncompletePolicy = IncompletePolicy.FAIL,

    /** The limits applied to the encoded dimensions. */
    public val limits: DecodeLimits = DecodeLimits.DEFAULT,
)
