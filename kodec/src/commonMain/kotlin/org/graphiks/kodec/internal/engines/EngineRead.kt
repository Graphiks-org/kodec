package org.graphiks.kodec.internal.engines

/**
 * One engine read, call-shape-identical to the native session read (`status` +
 * `*rows`, kodec.h:163-207): [EngineStatus.Rows] carries the rows written this call;
 * [EngineStatus.Done] carries the rows of the final delivery; a settled
 * [EngineStatus.IncompleteInput] carries the DECODED-row count (the rows it lifts
 * to their positions, the never-decoded ones zero-filled); a
 * terminal repeat carries `rows = 0`.
 */
internal data class EngineRead(val status: EngineStatus, val rows: Int?)
