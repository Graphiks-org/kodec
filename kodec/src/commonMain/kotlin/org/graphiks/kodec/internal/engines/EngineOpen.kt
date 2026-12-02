package org.graphiks.kodec.internal.engines

import org.graphiks.kodec.AlphaMode
import org.graphiks.kodec.ImageFormat

/** The outcome of opening a stream with a pure-Kotlin engine. */
internal sealed interface EngineOpen {

    /** Headers parsed; rows stream lazily from the engine's retained source. */
    data class Ready(val engine: ImageEngine) : EngineOpen

    /**
     * The headers refused the stream. `status` uses the same verdict vocabulary as the
     * native session — the shared driver maps it exactly like a native refusal
     * (Limit → the public limit error, InvalidInput/IncompleteInput → the corrupt/
     * truncated errors, Unsupported → the unsupported-feature error).
     */
    data class Refused(val status: EngineStatus, val detail: String) : EngineOpen
}
