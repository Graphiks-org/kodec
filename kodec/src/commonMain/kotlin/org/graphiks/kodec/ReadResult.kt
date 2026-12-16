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
     * contract the §5.3 settle matrix pins).
     *
     * The re-read convention: a re-read of the same session never flips a
     * TRUNCATED verdict to Complete, and replays the same count — the
     * truncation truth is stable. A CORRUPT verdict is stable only when the
     * corruption was met by the engine's END-OF-DATA walk (a corrupt tail
     * re-reads CORRUPT — the corrupt state persists through restart); a
     * corruption met DURING the decode (before the last decoded row) re-reads
     * TRUNCATED at the same count — the staged prefix re-delivered, the
     * corrupt walk collapsed to cannot-progress. That corrupt-to-truncated
     * re-read is the v1 behaviour, documented here rather than hidden.
     */
    public data class Incomplete(public val decodedRows: Int, public val reason: DecodeError) : ReadResult
}
