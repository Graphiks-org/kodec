package org.graphiks.kodec.internal.engines

/**
 * One engine read, call-shape-identical to the native session read (`status` +
 * `*rows`, kodec.h:163-207): [EngineStatus.Rows] carries the rows written this call;
 * [EngineStatus.Done] carries the rows of the final delivery; a settled
 * [EngineStatus.IncompleteInput] carries the DECODED-row count (the rows it lifts
 * to their positions, the never-decoded ones zero-filled); a
 * terminal repeat carries `rows = 0`.
 *
 * [topRows] — the settled-verdict refinement (the T2 convention counts decoded rows
 * WHEREVER they are, which a bottom-up truncation turns into a bottom SUFFIX): the
 * decoded rows CONTIGUOUS FROM THE TOP of the image. `null` = same as [rows] (the
 * top-prefix sources: WBMP, top-down BMP, GIF's canvas); `0` with `rows > 0` = the
 * decoded rows live at the bottom (a bottom-up BMP / ICO-DIB truncation lifts them
 * at their positions). Engines whose settles lift a top prefix leave the default.
 */
internal data class EngineRead(val status: EngineStatus, val rows: Int?, val topRows: Int? = null)
