package org.graphiks.kodec

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import kotlinx.io.Buffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Assume
import org.graphiks.kodec.ImageSize
import org.graphiks.kodec.internal.jvm.KodecLibrary

/**
 * R7 (task-3 ruling, discharged here): the allocation-fault matrix's ERROR SURFACING
 * through the PUBLIC API. The native discipline (every faulted call maps to
 * `OutOfMemory`, coherent state, byte-identical recovery) stays with the internal
 * `KodecFaultMatrixTest`; these probes prove the public adapter names the faults:
 * a mid-stream native allocation failure under an armed `kdc_fault_arm(k)` surfaces as
 * [ImageDecodingException] with [DecodeError.OUT_OF_MEMORY] — under BOTH incomplete
 * policies. (`Incomplete.reason` is reserved for TRUNCATED/CORRUPT by design §6.5:
 * OOM is transient — the engine is not done, the image is not truncated — so it is
 * documented as a named exception, never a fake partial image.)
 *
 * Runs against the TEST-ONLY `libkodec_fault` variant (the same loading discipline as
 * `KodecFaultMatrixTest`, whose task JVM points KODEC_NATIVE_LIB at it); elsewhere the
 * probes skip with a label naming the missing artifact — never a silent green.
 */
class PublicFaultProbesTest {

    private class FaultHooks private constructor(
        private val arena: Arena,
        private val lookup: SymbolLookup,
    ) : AutoCloseable {
        private fun bind(name: String, descriptor: FunctionDescriptor): MethodHandle =
            Linker.nativeLinker().downcallHandle(
                lookup.find(name).orElseThrow {
                    IllegalStateException("the fault variant is missing its hook '$name'")
                },
                descriptor,
            )

        private val armHandle = bind("kdc_fault_arm", FunctionDescriptor.ofVoid(ValueLayout.JAVA_LONG))
        private val disarmHandle = bind("kdc_fault_disarm", FunctionDescriptor.ofVoid())
        private val countHandle = bind("kdc_fault_count", FunctionDescriptor.of(ValueLayout.JAVA_LONG))
        private val resetHandle = bind("kdc_fault_reset", FunctionDescriptor.ofVoid())

        fun arm(k: Long) {
            armHandle.invokeExact(k)
        }

        fun disarm() {
            disarmHandle.invokeExact()
        }

        fun count(): Long = countHandle.invokeExact() as Long

        fun reset() {
            resetHandle.invokeExact()
        }

        override fun close() {
            arena.close()
        }

        companion object {
            fun open(variantPath: String): FaultHooks {
                val arena = Arena.ofShared()
                val lookup = SymbolLookup.libraryLookup(Path.of(variantPath), arena)
                return FaultHooks(arena, lookup)
            }
        }
    }

    /** The fault variant must be this task's session library, and its FILE must exist;
     * otherwise skip with a label naming the missing artifact — never a silent green. */
    private fun withVariant(block: (FaultHooks) -> Unit) {
        val variantPath = System.getenv("KODEC_NATIVE_LIB")
        Assume.assumeTrue(
            "libkodec_fault variant unavailable: KODEC_NATIVE_LIB must point at the built " +
                "variant file (variantPath=$variantPath; the public probes run in the " +
                "jvmFaultTest task, whose library IS the variant)",
            variantPath != null && Path.of(variantPath).fileName.toString().contains("fault") &&
                Files.isRegularFile(Path.of(variantPath)),
        )
        KodecLibrary.ensureLoaded()
        FaultHooks.open(variantPath).use { hooks -> block(hooks) }
    }

    /** Smallest Success/Success corpus image per format, non-premultiplied, non-BGRA. */
    private fun pickImage(dataDir: String, corpusDir: String, extension: String): ByteArray {
        val best = Files.readAllLines(Path.of(corpusDir, "decode.tsv")).drop(1)
            .mapNotNull { line ->
                val cells = line.split("\t")
                if (cells.size != 12) return@mapNotNull null
                val file = cells[1]
                if (cells[2] != "Success" || cells[3] != "Success") return@mapNotNull null
                if (cells[8] == "BGRA" || cells[7] != "0") return@mapNotNull null
                if (!file.endsWith(".$extension") || cells[11] == "-") return@mapNotNull null
                val path = Path.of(dataDir, file)
                if (!Files.isRegularFile(path)) return@mapNotNull null
                Pair(path, Files.size(path))
            }
            .minByOrNull { it.second }
            ?: error("no Success/Success corpus image for .$extension")
        return Files.readAllBytes(best.first)
    }

    private fun bufferOf(bytes: ByteArray): Buffer = Buffer().apply { write(bytes, 0, bytes.size) }

    /** Arms the exhausted-from-k injection around [probe], disarming even on failure. */
    private inline fun <T> FaultHooks.withArmed(k: Long, probe: () -> T): T {
        arm(k)
        try {
            return probe()
        } finally {
            disarm()
        }
    }

    /**
     * One public mid-stream scenario: the headers decode unfaulted (the session is open
     * and configured), then the window of the FIRST streaming read is measured on an
     * unarmed twin and the same read is replayed faulted at every sampled k — the read
     * drives the lazy pushes and the engine's staging, so the failure lands mid-stream.
     */
    private fun midStreamProbe(hooks: FaultHooks, bytes: ByteArray, label: String) {
        for (policy in listOf(IncompletePolicy.FAIL, IncompletePolicy.ACCEPT_PARTIAL)) {
            val options = DecodeOptions(incomplete = policy)
            // The measurement twin: same drive, unarmed.
            val measureSession = ImageDecoder.open(bufferOf(bytes), options)
            val buffer = ImageBuffer(measureSession.outputSize(0), options.pixelFormat)
            hooks.reset()
            measureSession.read(buffer, 0)
            val total = hooks.count()
            measureSession.close()
            assertTrue(total > 0, "$label/$policy: the public read path must allocate natively")
            val ks = if (total <= 8) (1L..total).toList() else listOf(1L, 2L, total / 2, total)
            for (k in ks.filter { it in 1..total }) {
                val session = ImageDecoder.open(bufferOf(bytes), options)
                try {
                    session.outputSize(0)
                    val readBuffer = ImageBuffer(session.outputSize(0), options.pixelFormat)
                    val thrown = hooks.withArmed(k) {
                        assertFailsWith<ImageDecodingException> { session.read(readBuffer, 0) }
                    }
                    assertEquals(
                        DecodeError.OUT_OF_MEMORY,
                        thrown.reason,
                        "$label/$policy k=$k: the public surface must name the allocation failure",
                    )
                } finally {
                    session.close()
                }
            }
        }
    }

    @Test
    fun jpegMidStreamOomSurfacesOutOfMemory() = withVariant { hooks ->
        val bytes = pickImage(
            System.getProperty("kodec.test.data")!!,
            System.getProperty("kodec.corpus.dir")!!,
            "jpg",
        )
        midStreamProbe(hooks, bytes, "jpeg")
    }

    @Test
    fun pngMidStreamOomSurfacesOutOfMemory() = withVariant { hooks ->
        val bytes = pickImage(
            System.getProperty("kodec.test.data")!!,
            System.getProperty("kodec.corpus.dir")!!,
            "png",
        )
        midStreamProbe(hooks, bytes, "png")
    }

    /**
     * The K2 route's fault probe: a PNG-typed ICO entry decodes through the
     * injected [org.graphiks.kodec.internal.jvm.NativeEmbeddedPngDecoder] — the
     * entry window buffers, a SECOND native session opens mid-read, and the
     * embedded route's native allocations (the pushed payload's ring growth, the
     * PNG staging canvas) all sit in the measured window. At every sampled k the
     * armed read must surface the named transient [DecodeError.OUT_OF_MEMORY],
     * write nothing, and — once disarmed — RECOVER ON THE SAME SESSION: the
     * transient leaf never latches, so the retry re-decodes the frame in place,
     * byte-identically to the unfaulted run (the top-level PNG route's
     * disposition, mirrored). The window buffer's own copy is JVM-side: no native
     * hook exists for it — the sweep covers every native allocation the route makes.
     */
    @Test
    fun embeddedPngWindowOomSurfacesOutOfMemory() = withVariant { hooks ->
        val bytes = Files.readAllBytes(
            Path.of(System.getProperty("kodec.test.data"), "images", "ico.mixed.ico"),
        )
        // Two scenarios: the identity decode, and a TARGET decode (the wrapper's
        // stage() path — the N-1 round: the wrapper must roll back like the
        // engine does). Each: the named transient OOM at every sampled k, nothing
        // written, and the disarmed same-session retry recovering byte-identically.
        sweepEmbeddedPngWindow(
            hooks, bytes, "identity",
            DecodeOptions(incomplete = IncompletePolicy.FAIL),
        )
        sweepEmbeddedPngWindow(
            hooks, bytes, "target",
            DecodeOptions(incomplete = IncompletePolicy.FAIL, outputSize = ImageSize(64, 64)),
        )
    }

    /** One scenario sweep: measure the window unarmed, then per sampled k — the
     *  named reason, nothing written, the same-session disarmed retry recovered. */
    private fun sweepEmbeddedPngWindow(hooks: FaultHooks, bytes: ByteArray, label: String, options: DecodeOptions) {
        // The measurement twin: the whole public frame read, unarmed.
        val measureSession = ImageDecoder.open(bufferOf(bytes), options)
        val reference = ImageBuffer(measureSession.outputSize(0), options.pixelFormat)
        hooks.reset()
        measureSession.read(reference, 0)
        val total = hooks.count()
        measureSession.close()
        assertTrue(total > 0, "$label: the embedded PNG route must allocate natively")
        val ks = if (total <= 8) (1L..total).toList() else listOf(1L, 2L, total / 2, total)
        var retried = 0
        for (k in ks.filter { it in 1..total }) {
            val session = ImageDecoder.open(bufferOf(bytes), options)
            try {
                val buffer = ImageBuffer(session.outputSize(0), options.pixelFormat)
                // The armed read: the named transient OOM, nothing written.
                buffer.pixels.fill(0x5A)
                val thrown = hooks.withArmed(k) {
                    assertFailsWith<ImageDecodingException> { session.read(buffer, 0) }
                }
                assertEquals(
                    DecodeError.OUT_OF_MEMORY,
                    thrown.reason,
                    "ico embedded PNG $label k=$k: the public surface must name the allocation failure",
                )
                assertTrue(
                    buffer.pixels.all { it == 0x5A.toByte() },
                    "ico embedded PNG $label k=$k: the faulted read writes nothing",
                )
                // The same-session disarmed retry: nothing latched, the frame
                // re-decodes in place and converges byte-identically.
                buffer.pixels.fill(0x5A)
                var settled: ReadResult? = null
                while (settled == null) {
                    when (val result = session.read(buffer, 0)) {
                        is ReadResult.Rows -> {}
                        else -> settled = result
                    }
                }
                assertEquals(
                    ReadResult.Complete,
                    settled,
                    "ico embedded PNG $label k=$k: the disarmed same-session retry must recover",
                )
                assertTrue(
                    reference.pixels.contentEquals(buffer.pixels),
                    "ico embedded PNG $label k=$k: the retry re-decodes byte-identically",
                )
                retried++
            } finally {
                session.close()
            }
        }
        assertEquals(ks.size, retried, "$label: every sampled k retried on its own session")
        // The cross-session recovery: a fresh decode converges byte-identically too.
        val recovered = ImageDecoder.open(bufferOf(bytes), options)
        val after = ImageBuffer(recovered.outputSize(0), options.pixelFormat)
        recovered.read(after, 0)
        assertTrue(
            reference.pixels.contentEquals(after.pixels),
            "$label: the disarmed re-decode converges byte-identically to the unfaulted run",
        )
        recovered.close()
    }
}
