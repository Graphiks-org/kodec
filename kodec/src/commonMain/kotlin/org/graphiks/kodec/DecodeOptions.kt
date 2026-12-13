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
    /**
     * The exact target size of the decoded pixels; `null`: the encoded size.
     *
     * The engine produces the target exactly, with its own native scaling
     * and a deterministic output-space cut:
     *  - No engine upscales: a target larger than the encoded size clamps
     *    to it (the output is the encoded image).
     *  - JPEG scales by the libjpeg-turbo N/8 fractions: the native scale
     *    whose output most closely contains the target is chosen (least
     *    excess; ties prefer the coarser scale), and the target is cut out
     *    of the scaled output, centered (floor of half the excess per
     *    axis). A target smaller than the 1/8 output is still exact — the
     *    finest scale is delivered and cropped, never refused. A target
     *    equal to the encoded size requests no scaling at all.
     *  - WebP (static images) scales exactly when the target keeps the
     *    encoded aspect ratio; any other target is cut out of the UNSCALED
     *    output — a 1:1 crop at native resolution, the image cropped rather
     *    than resized. Animated WebP never scales.
     *  - PNG has no engine scale: the target is cut out of the unscaled
     *    output (the same 1:1 crop).
     *  - A format that refuses scaling (lossless JPEG, PNG, animated WebP)
     *    throws [ImageDecodingException] with [DecodeError.UNSUPPORTED_FEATURE]
     *    when the request needs a scale; a full-size target still decodes.
     *
     * The target and the crop are resolved in ENCODED space, before the
     * EXIF transform: under [OrientationPolicy.HONOR] with a swapped
     * orientation (5-8) the final image is the transform of that region and
     * its dimensions come out swapped.
     *
     * [crop] applies within the produced target and must be non-empty.
     *
     * Redundant with [targetSize]: when the sampled intent is set it wins,
     * and this field is ignored (the intent reports its decoded size
     * through [ImageDecodeSession.outputSize]).
     */
    public val outputSize: ImageSize? = null,

    /**
     * The sampled-decode intent: a size the decoded image should not
     * overshoot, served without paying the full-size decode. `null`: no
     * intent (the decode is full-size).
     *
     * kodec computes the integer sample divisor with the shared walk and
     * reports the DECODED size through [ImageDecodeSession.outputSize] —
     * the walk's rounded size `round(encoded/n)`, which is NOT the target
     * in general (a 640×479 PNG asked for 320×240 stays 640×479: the
     * divisor 479/240 truncates to 1, while 320×239 decodes 320×240). A
     * target at or above the encoded size is the identity: the full decode,
     * at the encoded size. [ImageInfo.size] keeps reporting the ENCODED
     * size — the intent never rewrites the header facts.
     *
     * The delivery per format (the walk is shared, the pixels are not):
     *  - JPEG: the native DCT scaled decode (libjpeg-turbo's N/8
     *    fractions — the real frequency-domain scaling): the fraction whose
     *    output most closely contains the walk's decoded size rides
     *    natively, the remainder is the centered cut to the decoded size.
     *  - PNG, BMP, WBMP, ICO (and a single-frame APNG): the full decode
     *    and the point gather at the phase `n/2` — the output pixel (x, y)
     *    is the encoded pixel (x·n + n/2, y·n + n/2), the tail index
     *    clamped to the edge when the rounded size indexes past the source.
     *    The memory-serving native row-skip is a later surface; the v1
     *    gather decodes every row.
     *  - GIF: the walk per frame, with the animation route's
     *    nearest-pixel gather (`ceil((2x+1)·w / (2·outw)) − 1`, the integer
     *    form of the nearest pick the downstream linear stretch expects).
     *  - WebP never samples: the intent is accepted and answered with the
     *    full decode (the identity), at every target.
     *  - An animated PNG refuses the intent at open with
     *    [ImageDecodingException] carrying [DecodeError.UNSUPPORTED_FEATURE]
     *    (the per-frame rect composition on the canvas has no sampled
     *    geometry yet) — decode without the intent.
     *
     * [targetSize] and [crop] are mutually exclusive in this version: the
     * constructor refuses the combination — the sampled decode serves the
     * whole field of view at the decoded size, and the composition of the
     * two is a follow-up. The intent lives in ENCODED space, before the
     * EXIF transform (the same convention as [outputSize]).
     */
    public val targetSize: ImageSize? = null,

    /**
     * The region to keep, in coordinates of the target size; `null`: the
     * whole image.
     *
     * The target is the encoded size when [outputSize] is `null`, otherwise
     * [outputSize] clamped to the encoded size. The rect must lie within
     * that target; the produced image has the rect's size, its pixels being
     * the target's pixels at that position (after the engine's scale and
     * the sizing cut).
     */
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
) {
    init {
        val sampledTarget = targetSize
        if (sampledTarget != null) {
            require(sampledTarget.width > 0 && sampledTarget.height > 0) {
                "the sampled target size must be positive: ${sampledTarget.width}x${sampledTarget.height}"
            }
            require(crop == null) {
                "the sampled intent (targetSize) and crop are mutually exclusive in this version: " +
                    "the sampled decode serves the whole field of view at the walk's decoded size"
            }
        }
    }
}
