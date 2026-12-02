package org.graphiks.kodec.internal.engines

/**
 * The internal verdicts a pure-Kotlin engine produces. The vocabulary mirrors the
 * native session statuses the plan-4 driver already maps — the SHARED driver stays the
 * only mapping point to the public [org.graphiks.kodec.DecodeError]; engines produce
 * verdicts, never public exceptions.
 */
internal enum class EngineStatus {
    /** The configured frame is fully delivered (the native FRAME_DONE). */
    Ok,

    /** The stream ended before the frame completed (truncation). */
    IncompleteInput,

    /** The stream is malformed (a header or data value violates the format). */
    InvalidInput,

    /** A defined-but-unsupported feature of the format. */
    Unsupported,

    /** The header's geometry exceeds the engine's internal envelope. */
    Limit,

    /** Transient allocation refusal; reserved for engines that allocate natively. */
    OutOfMemory,

    /** An engine-internal bug or invariant breach. */
    Internal,
}
