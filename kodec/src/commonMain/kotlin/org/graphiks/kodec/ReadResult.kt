package org.graphiks.kodec

/** The result of one rows read of a decode session. */
public sealed interface ReadResult {

    /** Complete rows written during this call; call again for more. */
    public data class Rows(public val count: Int) : ReadResult

    /** The frame is fully decoded. */
    public data object Complete : ReadResult

    /**
     * The engine failed after writing pixels: [reason] is
     * [DecodeError.TRUNCATED] or [DecodeError.CORRUPT], [decodedRows] counts
     * the complete rows. On an interlaced PNG the buffer carries the partial
     * pixels of the passes in addition. Only with
     * `IncompletePolicy.ACCEPT_PARTIAL`.
     *
     * The count convention (the row-skip plan): [decodedRows] lives in the
     * PRODUCED space of the session's [org.graphiks.kodec.ImageDecodeSession.outputSize] —
     * the rows the engine actually decoded, wherever they sit. For the
     * sampled routes this is the sampled space: a top-prefix source counts
     * the output rows fully derived from the decoded source rows; a
     * bottom-up source keeps the rows-wherever-they-are convention, counting
     * the kept rows of the decoded suffix (the design §4.3 — the machine
     * contract the §5.3 settle matrix pins). A re-read of the same session
     * replays the same verdict and the same count, never a flip.
     */
    public data class Incomplete(public val decodedRows: Int, public val reason: DecodeError) : ReadResult
}
