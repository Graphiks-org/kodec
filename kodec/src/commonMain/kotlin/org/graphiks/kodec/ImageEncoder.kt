package org.graphiks.kodec

import kotlinx.io.RawSink

/**
 * The encode facade (design §6.5 « Encodage »): capability queries, the
 * per-format defaults, and the encode entry points over an [Image] or an
 * [ImageBuffer].
 *
 * The pure-Kotlin validation (options ranges, the options-class pairing, the
 * format capability) runs on every platform before any encode work; the
 * encode itself is the platform hook (the JVM native session — mirroring the
 * decode pipeline's expect/actual pattern).
 */
public object ImageEncoder {

    /** Whether kodec can encode [format] (see [ImageFormat.canEncode]). */
    public fun canEncode(format: ImageFormat): Boolean = format.canEncode

    /**
     * The default options for encoding [format] (design §6.5):
     * [EncodeOptions.Png] (compressionLevel 6, [PngFilter.ADAPTIVE]),
     * [EncodeOptions.Jpeg] (quality 90, S420, baseline,
     * [JpegAlpha.COMPOSITE_ON_BLACK]) or [EncodeOptions.Webp] (lossy,
     * quality 80).
     *
     * @throws ImageEncodingException with [EncodeError.UNSUPPORTED_FORMAT]
     * for a format without an encoder.
     */
    public fun defaultOptions(format: ImageFormat): EncodeOptions = when (format) {
        ImageFormat.PNG -> EncodeOptions.Png()
        ImageFormat.JPEG -> EncodeOptions.Jpeg()
        ImageFormat.WEBP -> EncodeOptions.Webp()
        else -> throw ImageEncodingException(
            EncodeError.UNSUPPORTED_FORMAT,
            "$format has no encoder",
            null,
        )
    }

    /**
     * Encodes [image] into the requested [format] and returns the encoded
     * bytes.
     *
     * @throws ImageEncodingException with [EncodeError.INVALID_OPTIONS] when
     * the options are out of range or do not match [format],
     * [EncodeError.UNSUPPORTED_FORMAT] for a format without an encoder,
     * [EncodeError.UNSUPPORTED_INPUT] when the image
     * itself cannot be encoded as requested (for example a JPEG encode of an
     * alpha-bearing image under [JpegAlpha.REFUSE]).
     */
    public fun encode(image: Image, format: ImageFormat, options: EncodeOptions = defaultOptions(format)): ByteArray =
        platformEncodeImage(image, format, options)

    /**
     * Encodes [image] into [format], writing the encoded bytes into [sink]
     * and flushing it (kodec never closes the caller's sink).
     *
     * @throws ImageEncodingException as per the [encode] overload above.
     */
    public fun encode(image: Image, format: ImageFormat, sink: RawSink, options: EncodeOptions = defaultOptions(format)) {
        platformEncodeImageToSink(image, format, sink, options)
    }

    /**
     * Encodes the pixel buffer [buffer] into [format], writing the encoded
     * bytes into [sink] and then flushing it (kodec never closes the
     * caller's sink).
     *
     * @throws ImageEncodingException as per the [encode] overload above.
     */
    public fun encode(buffer: ImageBuffer, format: ImageFormat, sink: RawSink, options: EncodeOptions = defaultOptions(format)) {
        platformEncodeBufferToSink(buffer, format, sink, options)
    }

    /**
     * The pure-Kotlin checks of an encode request (design §6.5): the format
     * must be encodable, the options class must suit the format, and every
     * value must sit in its documented range. Runs before any encode work
     * on every platform; [validate] is the throwing form.
     */
    internal fun validOptions(format: ImageFormat, options: EncodeOptions): Boolean {
        if (!format.canEncode) return false
        if ((format == ImageFormat.PNG) != (options is EncodeOptions.Png)) return false
        if ((format == ImageFormat.JPEG) != (options is EncodeOptions.Jpeg)) return false
        if ((format == ImageFormat.WEBP) != (options is EncodeOptions.Webp)) return false
        return when (options) {
            is EncodeOptions.Png -> options.compressionLevel in 0..9
            is EncodeOptions.Jpeg -> options.quality in 1..100
            is EncodeOptions.Webp -> options.quality in 0..100
        }
    }

    /**
     * The throwing form of the checks: a format without an encoder throws
     * [ImageEncodingException] with [EncodeError.UNSUPPORTED_FORMAT]; an
     * out-of-range value or a wrong options class throws with
     * [EncodeError.INVALID_OPTIONS] (§6.5: « une option hors limites lève
     * ImageEncodingException(INVALID_OPTIONS) »).
     */
    internal fun validate(format: ImageFormat, options: EncodeOptions) {
        // Capability first: a format without an encoder is a capability
        // answer, not an options defect (the same reason the default-options
        // path reports).
        if (!format.canEncode) {
            throw ImageEncodingException(
                EncodeError.UNSUPPORTED_FORMAT,
                "$format has no encoder",
                null,
            )
        }
        if ((format == ImageFormat.PNG) != (options is EncodeOptions.Png) ||
            (format == ImageFormat.JPEG) != (options is EncodeOptions.Jpeg) ||
            (format == ImageFormat.WEBP) != (options is EncodeOptions.Webp)
        ) {
            throw ImageEncodingException(
                EncodeError.INVALID_OPTIONS,
                "options of type ${options.typeName()} do not apply to $format (the options must suit the format)",
                null,
            )
        }
        when (options) {
            is EncodeOptions.Png ->
                if (options.compressionLevel !in 0..9) {
                    throw ImageEncodingException(
                        EncodeError.INVALID_OPTIONS,
                        "PNG compressionLevel ${options.compressionLevel} out of range 0..9",
                        null,
                    )
                }
            is EncodeOptions.Jpeg ->
                if (options.quality !in 1..100) {
                    throw ImageEncodingException(
                        EncodeError.INVALID_OPTIONS,
                        "JPEG quality ${options.quality} out of range 1..100",
                        null,
                    )
                }
            is EncodeOptions.Webp ->
                if (options.quality !in 0..100) {
                    throw ImageEncodingException(
                        EncodeError.INVALID_OPTIONS,
                        "WebP quality ${options.quality} out of range 0..100",
                        null,
                    )
                }
        }
    }

    /** The options type's name, for the pairing message (no reflection in commonMain). */
    private fun EncodeOptions.typeName(): String = when (this) {
        is EncodeOptions.Png -> "Png"
        is EncodeOptions.Jpeg -> "Jpeg"
        is EncodeOptions.Webp -> "Webp"
    }
}

/** The platform encode entry points; implemented per target (JVM native session). */
internal expect fun platformEncodeImage(image: Image, format: ImageFormat, options: EncodeOptions): ByteArray

internal expect fun platformEncodeImageToSink(image: Image, format: ImageFormat, sink: RawSink, options: EncodeOptions)

internal expect fun platformEncodeBufferToSink(buffer: ImageBuffer, format: ImageFormat, sink: RawSink, options: EncodeOptions)
