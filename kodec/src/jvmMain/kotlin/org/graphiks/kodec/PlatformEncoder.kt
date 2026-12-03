package org.graphiks.kodec

import kotlinx.io.RawSink

internal actual fun platformEncodeImage(image: Image, format: ImageFormat, options: EncodeOptions): ByteArray {
    // Task 5 wires the native encoder session (the JVM adapter over
    // kdc_encoder_*). The surface, the validation and the capability checks
    // of this task are complete; the byte production lands there.
    ImageEncoder.validate(format, options)
    throw ImageEncodingException(
        EncodeError.UNSUPPORTED_FORMAT,
        "the ${format.name} encode wiring lands in the next task (the session adapter)",
        null,
    )
}

internal actual fun platformEncodeImageToSink(image: Image, format: ImageFormat, sink: RawSink, options: EncodeOptions) {
    ImageEncoder.validate(format, options)
    throw ImageEncodingException(
        EncodeError.UNSUPPORTED_FORMAT,
        "the ${format.name} encode wiring lands in the next task (the session adapter)",
        null,
    )
}

internal actual fun platformEncodeBufferToSink(buffer: ImageBuffer, format: ImageFormat, sink: RawSink, options: EncodeOptions) {
    ImageEncoder.validate(format, options)
    throw ImageEncodingException(
        EncodeError.UNSUPPORTED_FORMAT,
        "the ${format.name} encode wiring lands in the next task (the session adapter)",
        null,
    )
}
