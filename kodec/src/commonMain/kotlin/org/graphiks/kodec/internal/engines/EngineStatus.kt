package org.graphiks.kodec.internal.engines

/**
 * The internal verdicts a pure-Kotlin engine produces — the same vocabulary the native
 * session statuses use, so the shared driver stays the only mapping point to the public
 * [org.graphiks.kodec.DecodeError]. Per-call semantics follow the native read contract
 * (kodec.h:163-207): [Rows] reports progress (more rows may follow), [Done] is the
 * terminal full-delivery verdict, [IncompleteInput]/[InvalidInput] are settled
 * failures, and terminal verdicts repeat with `rows = 0` until a re-arm.
 */
internal enum class EngineStatus {

    /** Progress: `rows` were written this call and more may follow (call again). */
    Rows,

    /** The configured frame is fully delivered (the native FRAME_DONE); terminal. */
    Done,

    /** The stream ended before the frame completed (truncation); settled, terminal. */
    IncompleteInput,

    /** The stream is malformed (a header or data value violates the format); terminal. */
    InvalidInput,

    /** A defined-but-unsupported feature of the format; terminal. */
    Unsupported,

    /** The header's geometry exceeds an envelope; terminal. */
    Limit,

    /** A caller argument was rejected (design §6.2: out-of-range frames). */
    InvalidArgument,

    /** Transient allocation refusal; reserved for engines that allocate natively. */
    OutOfMemory,

    /** An engine-internal bug or invariant breach. */
    Internal,
}
