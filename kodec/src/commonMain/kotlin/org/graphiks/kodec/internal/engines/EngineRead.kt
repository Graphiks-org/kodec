package org.graphiks.kodec.internal.engines

/**
 * One engine read: the settled/in-progress verdict and the number of rows actually
 * written into the caller's buffer by THIS call. The shape mirrors the native session
 * read (`status` + `*rows`) so the plan-4 driver's slot-in is mechanical: settled
 * failures deliver their whole remainder (decoded rows, zero fill beyond — the
 * native's settled lift) with `rows` = the full remainder, while in-progress calls
 * report exactly the rows written.
 */
internal data class EngineRead(val status: EngineStatus, val rows: Int?)
