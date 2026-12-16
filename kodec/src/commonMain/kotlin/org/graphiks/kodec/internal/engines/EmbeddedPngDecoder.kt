package org.graphiks.kodec.internal.engines

import org.graphiks.kodec.ColorProfile
import org.graphiks.kodec.ImageSize

/**
 * The injected decoder for PNG-typed ICO entries (the K2 round): [IcoEngine]
 * buffers an entry's `[imageOffset, imageOffset + bytesInRes)` window, hands the
 * bytes to [open], and the outcome takes the exact place the BmpEngine product
 * takes for a DIB payload.
 *
 * [open] receives the COMPLETE entry window (the cached bytes — a window cut by
 * end of stream hands its cached prefix, RR2) and the session's sampled intent
 * ([target] — the row-skip plan; the hook computes the divisor from the embedded
 * PNG's own IHDR truth and transmits it as the native `sample_size`, the same
 * route a top-level sampled PNG streams through), and answers:
 *
 *  - [EngineOpen.Ready] — an [ImageEngine] over the embedded PNG, the same row
 *    surface `BmpEngine.openEmbeddedDib`'s product exposes (`width`/`height` =
 *    the embedded image's encoded truth, [org.graphiks.kodec.internal.engines.ImageEngine.producedSize]
 *    the sampled geometry, `read` streaming 32-bit rows, settled verdicts
 *    carrying the decoded-row count, terminal verdicts repeating `rows = 0`
 *    until `restart`).
 *  - [EngineOpen.Refused] — the mapped verdict, the native route's crossing
 *    (design §6.13): a truncated stream → `IncompleteInput` (the truthful rows
 *    ride the Ready path's settled read, never a refusal), a malformed one →
 *    `InvalidInput`, an unsupported feature → `Unsupported`, a geometry envelope
 *    → `Limit`, a transient allocation denial → `OutOfMemory`.
 *
 * The hook is `null` in the pure-Kotlin default ([IcoEngine] then keeps the
 * explicit PNG-typed refusal, the pre-K2 scoping verdict); the JVM adapter
 * injects the real decoder above the same native PNG route a top-level PNG
 * streams through.
 */
internal fun interface EmbeddedPngDecoder {

    /** Opens the embedded PNG payload with the sampled intent; see the class contract. */
    fun open(png: ByteArray, target: ImageSize?): EngineOpen

    /**
     * The entry's colour profile, read from the entry's PRE-IDAT prefix (the
     * bytes through the IDAT header — the B5 fill): the same native route a
     * top-level PNG reports its chunks through, driven to the header verdict,
     * the profile fields polled, the session closed. `null` when the prefix
     * never settles READY (the decode later surfaces its own truthful
     * verdict) — the caller answers `Untagged`, never a guess.
     */
    fun probe(prefix: ByteArray): ColorProfile? = null
}
