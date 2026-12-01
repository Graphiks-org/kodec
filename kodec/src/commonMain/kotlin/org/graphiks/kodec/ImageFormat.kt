package org.graphiks.kodec

/**
 * The format of an encoded image stream, identified by its IANA media type.
 *
 * Capability table (reflects the state of the engines shipped with kodec):
 * - [PNG], [JPEG] and [WEBP] decode natively (the C engines of
 *   `kodec-native`, delivered by the native plan).
 * - [GIF], [BMP], [ICO] and [WBMP] do not decode yet: their pure-Kotlin
 *   engines arrive in the pure-Kotlin engines plan ([canDecode] is `false`
 *   until then).
 * - Nothing encodes yet: the encoding plan adds the encoders ([canEncode] is
 *   `false` for every format until then).
 */
public enum class ImageFormat(public val mimeType: String) {
    PNG("image/png"),
    JPEG("image/jpeg"),
    WEBP("image/webp"),
    GIF("image/gif"),
    BMP("image/bmp"),
    ICO("image/x-icon"),
    WBMP("image/vnd.wap.wbmp");

    /** Whether kodec can decode this format. See the capability table above. */
    public val canDecode: Boolean
        get() = this == PNG || this == JPEG || this == WEBP

    /** Whether kodec can encode this format. See the capability table above. */
    public val canEncode: Boolean
        get() = false

    public companion object {
        private val byMimeType: Map<String, ImageFormat> = entries.associateBy { it.mimeType }

        /**
         * The format advertised by [mimeType], or `null` when no format uses it.
         * The match is exact (case-sensitive); MIME types are compared as written.
         */
        public fun fromMimeType(mimeType: String): ImageFormat? = byMimeType[mimeType]
    }
}
