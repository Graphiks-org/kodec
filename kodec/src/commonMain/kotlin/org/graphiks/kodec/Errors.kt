package org.graphiks.kodec

import kotlinx.io.RawSource

/**
 * The reason a decode failed, as reported by [ImageDecodingException] and the
 * partial-read results of a decode session.
 */
public enum class DecodeError {
    /** The stream is not a recognized image format, or kodec does not support it. */
    UNSUPPORTED_FORMAT,

    /** The format is recognized, but the stream uses a feature kodec does not handle (for example an explicit to-sRGB colour conversion). */
    UNSUPPORTED_FEATURE,

    /** The stream is malformed. */
    CORRUPT,

    /** The stream ended before the image was complete, under [IncompletePolicy.FAIL]. */
    TRUNCATED,

    /** The encoded dimensions exceed the configured decode limits. */
    LIMIT_EXCEEDED,

    /** An allocation failed; the failure is transient and the operation may be retried. */
    OUT_OF_MEMORY,

    /** An internal invariant of kodec was violated. Please report. */
    INTERNAL,
}

/** The base class of the exceptions kodec throws. */
public open class KodecException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * A decode failed for the [reason] described by the [DecodeError] value.
 *
 * Errors of the [RawSource] being decoded (an unreadable or failing input
 * stream) propagate unwrapped: kodec never wraps them in this exception.
 */
public class ImageDecodingException(
    public val reason: DecodeError,
    message: String,
    cause: Throwable? = null,
) : KodecException(message, cause)
