package org.graphiks.kodec

import kotlinx.io.RawSource
import org.graphiks.kodec.internal.jvm.PublicSessionAdapter

internal actual fun platformProbe(source: RawSource): ImageInfo = PublicSessionAdapter.probe(source)

internal actual fun platformOpen(source: RawSource, options: DecodeOptions): ImageDecodeSession =
    PublicSessionAdapter.open(source, options)
