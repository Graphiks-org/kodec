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
     *  JPEG encode of an alpha-bearing image under [JpegAlpha.REFUSE], or
     *  the image exceeding an encoder's dimension guard). */
    UNSUPPORTED_INPUT,

    /** The system could not allocate for this encode (the native
     *  encoder's sticky out-of-memory latch, or the session allocation
     *  itself). The failure is reported with an [OutOfMemoryError] cause;
     *  re-encoding may succeed. */
    OUT_OF_MEMORY,

    /** An unexpected internal condition in the encoder (for example the
     *  session allocation returning NULL). Please report. */
    INTERNAL,
}

/**
 * An encode failed for the [reason] described by the [EncodeError] value.
 */
public class ImageEncodingException(
    public val reason: EncodeError,
    message: String,
    cause: Throwable? = null,
) : KodecException(message, cause)
