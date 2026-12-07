package org.graphiks.kodec

import kotlinx.io.RawSink
import org.graphiks.kodec.internal.jvm.KodecEncoder

/**
 * The JVM encode actuals: the pure validation (already the facade's) runs first, then one
 * native encoder session per encode ([KodecEncoder] — the kdc_encoder_* bindings, the same
 * expect/actual pattern as the decode pipeline).
 */
internal actual fun platformEncodeImage(image: Image, format: ImageFormat, options: EncodeOptions): ByteArray {
    ImageEncoder.validate(format, options)
    return KodecEncoder.encode(
        image.pixels, image.size.width, image.size.height,
        image.pixelFormat, image.alphaMode, image.colorProfile, format, options,
    )
}

internal actual fun platformEncodeImageToSink(image: Image, format: ImageFormat, sink: RawSink, options: EncodeOptions) {
    ImageEncoder.validate(format, options)
    KodecEncoder.encode(
        image.pixels, image.size.width, image.size.height,
        image.pixelFormat, image.alphaMode, image.colorProfile, format, options, sink,
    )
}

internal actual fun platformEncodeBufferToSink(buffer: ImageBuffer, format: ImageFormat, sink: RawSink, options: EncodeOptions) {
    ImageEncoder.validate(format, options)
    KodecEncoder.encode(
        buffer.pixels, buffer.size.width, buffer.size.height,
        buffer.pixelFormat, buffer.alphaMode, buffer.colorProfile, format, options, sink,
    )
}
