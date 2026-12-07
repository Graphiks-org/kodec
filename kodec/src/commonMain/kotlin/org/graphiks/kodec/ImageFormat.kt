package org.graphiks.kodec

/**
 * The format of an encoded image stream, identified by its IANA media type.
 *
 * Capability table (what kodec supports today):
 * - [PNG], [JPEG] and [WEBP] decode through the native engine and encode
 *   through the native encoders.
 * - [GIF], [BMP], [ICO] and [WBMP] decode through the pure-Kotlin engines
 *   (ICO entries carrying an embedded PNG image refuse as
 *   [DecodeError.UNSUPPORTED_FEATURE]: kodec has no Kotlin PNG decoder — a
 *   documented, reversible gap). Encoding is not offered for them
 *   ([canEncode] is `false`).
 */
public enum class ImageFormat(
    /** The IANA media type of the format. */
    public val mimeType: String,
) {
    PNG("image/png"),
    JPEG("image/jpeg"),
    WEBP("image/webp"),
    GIF("image/gif"),
    BMP("image/bmp"),
    ICO("image/x-icon"),
    WBMP("image/vnd.wap.wbmp");

    /** Whether kodec can decode this format. See the capability table above. */
    public val canDecode: Boolean
        get() = true

    /** Whether kodec can encode this format. See the capability table above. */
    public val canEncode: Boolean
        get() = this == PNG || this == JPEG || this == WEBP

    public companion object {
        private val byMimeType: Map<String, ImageFormat> = entries.associateBy { it.mimeType }

        /**
         * The format advertised by [mimeType], or `null` when no format uses it.
         * The match is exact (case-sensitive); MIME types are compared as written.
         */
        public fun fromMimeType(mimeType: String): ImageFormat? = byMimeType[mimeType]
    }
}
