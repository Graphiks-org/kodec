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
     * quality 80). A format without an encoder returns `null`.
     */
    public fun defaultOptions(format: ImageFormat): EncodeOptions? = when (format) {
        ImageFormat.PNG -> EncodeOptions.Png()
        ImageFormat.JPEG -> EncodeOptions.Jpeg()
        ImageFormat.WEBP -> EncodeOptions.Webp()
        else -> null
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
    public fun encode(image: Image, format: ImageFormat, options: EncodeOptions = defaultOptionsFor(format)): ByteArray =
        platformEncodeImage(image, format, options)

    /**
     * Encodes [image] into [format], streaming the encoded bytes into [sink]
     * (kodec never closes the caller's sink).
     *
     * @throws ImageEncodingException as per the [encode] overload above.
     */
    public fun encode(image: Image, format: ImageFormat, sink: RawSink, options: EncodeOptions = defaultOptionsFor(format)) {
        platformEncodeImageToSink(image, format, sink, options)
    }

    /**
     * Encodes the pixel buffer [buffer] into [format], streaming the encoded
     * bytes into [sink].
     *
     * @throws ImageEncodingException as per the [encode] overload above.
     */
    public fun encode(buffer: ImageBuffer, format: ImageFormat, sink: RawSink, options: EncodeOptions = defaultOptionsFor(format)) {
        platformEncodeBufferToSink(buffer, format, sink, options)
    }

    /** The default options for [format] (the overload defaults can't call the sibling). */
    private fun defaultOptionsFor(format: ImageFormat): EncodeOptions =
        defaultOptions(format) ?: throw ImageEncodingException(
            EncodeError.UNSUPPORTED_FORMAT,
            "$format has no encoder",
            null,
        )

    /**
     * The pure-Kotlin validation of an encode request (design §6.5): the
     * options class must match the format, every value must sit in its
     * documented range. Runs before any encode work on every platform.
     */
    internal fun validOptions(format: ImageFormat, options: EncodeOptions): Boolean {
        if (format != ImageFormat.PNG && format != ImageFormat.JPEG && format != ImageFormat.WEBP) return false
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
     * The throwing form of [validOptions]: an invalid request throws
     * [ImageEncodingException] with [EncodeError.INVALID_OPTIONS] (§6.5:
     * « une option hors limites lève ImageEncodingException(INVALID_OPTIONS) »).
     */
    internal fun validate(format: ImageFormat, options: EncodeOptions) {
        if (validOptions(format, options)) return
        val detail = when (options) {
            is EncodeOptions.Png -> "PNG compressionLevel ${options.compressionLevel} out of range 0..9"
            is EncodeOptions.Jpeg -> "JPEG quality ${options.quality} out of range 1..100"
            is EncodeOptions.Webp -> "WebP quality ${options.quality} out of range 0..100"
        }
        throw ImageEncodingException(
            EncodeError.INVALID_OPTIONS,
            "$detail, and the options class must suit $format (§6.5)",
            null,
        )
    }
}

/** The platform encode entry points; implemented per target (JVM native session). */
internal expect fun platformEncodeImage(image: Image, format: ImageFormat, options: EncodeOptions): ByteArray

internal expect fun platformEncodeImageToSink(image: Image, format: ImageFormat, sink: RawSink, options: EncodeOptions)

internal expect fun platformEncodeBufferToSink(buffer: ImageBuffer, format: ImageFormat, sink: RawSink, options: EncodeOptions)
