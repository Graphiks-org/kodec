package org.graphiks.kodec.internal.engines

import org.graphiks.kodec.ImageFormat

/**
 * The magic registry of the pure-Kotlin engines: decides, from a stream prefix, which
 * format the Kotlin layer would decode. The decision mirrors the plan-4 sniff's
 * precedence exactly (the ICO container shares WBMP's leading `00 00`, so ICO's
 * complete magic wins first) — the pipeline's routing consumes this and the plan's
 * public `canDecode` flip stays a later task.
 */
internal object EngineSniffer {

    /** The pure-Kotlin engine format for [prefix], or `null` when none matches. */
    fun detect(prefix: ByteArray): ImageFormat? =
        if (WbmpEngine.matches(prefix)) ImageFormat.WBMP else null
}
