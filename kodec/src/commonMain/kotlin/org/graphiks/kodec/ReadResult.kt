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
     */
    public data class Incomplete(public val decodedRows: Int, public val reason: DecodeError) : ReadResult
}
