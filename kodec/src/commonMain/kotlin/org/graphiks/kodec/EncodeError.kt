package org.graphiks.kodec

/**
 * The reason an encode failed, as reported by [ImageEncodingException].
 */
public enum class EncodeError {
    /** The requested format has no encoder (kodec encodes PNG, JPEG and
     *  WebP; the other formats have `canEncode = false`). */
    UNSUPPORTED_FORMAT,

    /** The options are invalid for the requested format: an out-of-range
     *  value, or an options class that does not match the format (§6.5:
     *  « les options doivent convenir au format »). */
    INVALID_OPTIONS,

    /** The image itself cannot be encoded as requested (for example a
     *  JPEG encode of an alpha-bearing image under [JpegAlpha.REFUSE], the
     *  image exceeding an encoder's dimension guard, or the native
     *  encoder's sticky out-of-memory latch — that one is reported with an
     *  [OutOfMemoryError] cause). */
    UNSUPPORTED_INPUT,
}

/**
 * An encode failed for the [reason] described by the [EncodeError] value.
 */
public class ImageEncodingException(
    public val reason: EncodeError,
    message: String,
    cause: Throwable? = null,
) : KodecException(message, cause)
