package org.graphiks.kodec.internal.jvm

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Assume

/**
 * The plan-2 allocation-fault matrix replayed through the JVM binding, against the
 * TEST-ONLY `libkodec_fault` variant (the same session sources plus the shared fault core,
 * `kodec-native/tests/fault_core.{h,cpp}`): `arm(k)` fails EVERY allocation from the k-th
 * onward ("exhausted from site k"), `disarm()` restores memory, and the probes pin the same
 * contracts the C++ matrix pins — every faulted call maps to [Status.OutOfMemory], session
 * state stays coherent, the recovery converges byte-identically to the unfaulted run, and a
 * still-armed retry keeps answering OutOfMemory (the exhausted-system model, the double-
 * fault restart path of kodec.h).
 *
 * Measurement discipline (the C probes'): the allocation window of ONE call is measured on
 * a session driven to the probe's state — `reset → call → count` — and the same call is
 * then replayed faulted (fresh session, same drive, `arm(k)` around the call only) for
 * every sampled k. The variant is new-tier-only (KODEC_FAULT_DYLIB — a dylib-side malloc
 * override would neither see nor safely interpose the engines' C allocators), so the exact
 * OutOfMemory discipline holds everywhere, like the C++ matrix's sanitizer build; the
 * sweep is a deterministic sample of each window (boundaries + spread) where the C++ matrix
 * sweeps every k.
 *
 * The variant's FIVE `kdc_fault_*` hooks (`arm`, `disarm`, `count`, `reset`,
 * `new_tier_at` — see `include/kodec_fault_hooks.h`) are not in the generated bindings;
 * they are bound by hand through [SymbolLookup.libraryLookup].
 */
class KodecFaultMatrixTest {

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
        private val newTierHandle = bind(
            "kdc_fault_new_tier_at",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG),
        )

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

        fun newTierAt(nth: Long): Int = newTierHandle.invokeExact(nth) as Int

        override fun close() {
            arena.close()
        }

        companion object {
            /** Binds the hooks to the variant the process already loaded via [KodecLibrary]. */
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
        val variantPath = System.getenv(KodecLibrary.LIB_ENV_VAR)
        Assume.assumeTrue(
            "libkodec_fault variant unavailable: KODEC_NATIVE_LIB must point at the built " +
                "variant file (variantPath=$variantPath; build it with " +
                "python3 kodec-native/tools/prepare_native.py --build)",
            variantPath != null && Path.of(variantPath).fileName.toString().contains("fault") &&
                Files.isRegularFile(Path.of(variantPath)),
        )
        KodecLibrary.ensureLoaded()
        FaultHooks.open(variantPath).use { hooks -> block(hooks) }
    }

    private data class Reference(val width: Int, val height: Int, val rows: Int, val pixels: ByteArray)

    /** The unfaulted oracle: one fresh session, whole file, full read (the C `decode_file`). */
    private fun referenceDecode(bytes: ByteArray): Reference {
        KodecSession.open().use { session ->
            assertEquals(Status.NeedInput, session.push(bytes))
            session.eof()
            val verdict = session.info()
            assertEquals(Status.Success, verdict.status)
            val info = requireNotNull(verdict.value)
            assertEquals(Status.Success, session.configure())
            val stride = info.width * 4
            val pixels = ByteArray(stride * info.height)
            val read = session.read(pixels, stride = stride, maxRows = info.height)
            assertEquals(Status.Success, read.status)
            return Reference(info.width, info.height, requireNotNull(read.value), pixels)
        }
    }

    /** Configure + full read of an already-open session — the recovery oracle. */
    private fun settledRead(session: KodecSession): Pair<Int, ByteArray> {
        assertEquals(Status.Success, session.configure())
        val size = session.outputSize()
        assertEquals(Status.Success, size.status)
        val dims = requireNotNull(size.value)
        val stride = dims.width * 4
        val pixels = ByteArray(stride * dims.height)
        val read = session.read(pixels, stride = stride, maxRows = dims.height)
        assertEquals(Status.Success, read.status)
        return Pair(requireNotNull(read.value), pixels)
    }

    /** Deterministic sample of a measured allocation window (boundaries + spread). */
    private fun sampledKs(total: Long): List<Long> {
        if (total <= 0) return emptyList()
        if (total <= 16) return (1L..total).toList()
        return sortedSetOf(
            1L, 2L, 3L, 4L,
            total / 8, total / 4, total / 2, (3L * total) / 4,
            total - 1, total,
        ).filter { it in 1..total }
    }

    /** Measures the allocation window of [probe] (the C `reset → call → count`). */
    private fun measureWindow(hooks: FaultHooks, probe: () -> Unit): Long {
        hooks.reset()
        probe()
        return hooks.count()
    }

    /** Arms the exhausted-from-k injection around [probe], disarming even on failure —
     * a red probe must never leave the allocator armed for the rest of the JVM. */
    private inline fun <T> FaultHooks.withArmed(k: Long, probe: () -> T): T {
        arm(k)
        try {
            return probe()
        } finally {
            disarm()
        }
    }

    /** Smallest Success/Success corpus image per format, non-premultiplied, non-BGRA. */
    private fun pickImage(dataDir: String, corpusDir: String, extension: String): ByteArray {
        val best = Files.readAllLines(Path.of(corpusDir, "decode.tsv")).drop(1)
            .mapNotNull { line ->
                val cells = line.split("\t")
                if (cells.size != 12) return@mapNotNull null
                val file = cells[1]
                val open = cells[2]
                val decode = cells[3]
                val premul = cells[7]
                val color = cells[8]
                val pixels = cells[11]
                if (open != "Success" || decode != "Success") return@mapNotNull null
                if (color == "BGRA" || premul != "0") return@mapNotNull null
                if (!file.endsWith(".$extension") || pixels == "-") return@mapNotNull null
                val path = Path.of(dataDir, file)
                if (!Files.isRegularFile(path)) return@mapNotNull null
                Pair(path, Files.size(path))
            }
            .minByOrNull { it.second }
            ?: error("no Success/Success corpus image for .$extension")
        return Files.readAllBytes(best.first)
    }

    // ── Family 1: session allocation failures (C++ `session_creation_survives_allocator_denial`) ──

    @Test
    fun sessionCreationSurvivesAllocatorDenial() = withVariant { hooks ->
        // k = 1: the decoder object itself is denied — NULL by contract, no crash.
        val denied = hooks.withArmed(1) { assertFailsWith<IllegalStateException> { KodecSession.open() } }
        assertTrue(denied.message!!.contains("NULL"), "the wrapper names the allocation failure")
        // k = 2: beyond the path — no failure, clean object, freeable.
        val session = hooks.withArmed(2) { KodecSession.open() }
        session.close()
    }

    // ── Family 1: push denial (C++ `push_denial_keeps_input_consistent`) ──

    @Test
    fun pushDenialKeepsInputConsistent() = withVariant { hooks ->
        val bytes = pickImage(
            System.getProperty("kodec.test.data")!!,
            System.getProperty("kodec.corpus.dir")!!,
            "jpg",
        )
        val reference = referenceDecode(bytes)
        // Measure ONLY the push (a held-open session around the window).
        val measureSession = KodecSession.open()
        val total = measureWindow(hooks) {
            assertEquals(Status.NeedInput, measureSession.push(bytes))
        }
        measureSession.close()
        assertTrue(total > 0, "the push path must allocate")
        for (k in sampledKs(total)) {
            val faultedSession = KodecSession.open()
            faultedSession.use { session ->
                val faulted = hooks.withArmed(k) { session.push(bytes) }
                assertEquals(Status.OutOfMemory, faulted, "k=$k")
                // The C probe's re-sniff tick over whatever the ring retained.
                assertEquals(Status.NeedInput, session.push(ByteArray(0)), "k=$k")
                if (session.info().status != Status.Success) {
                    // The append itself was refused (the ring holds nothing): re-push repairs.
                    assertEquals(Status.NeedInput, session.push(bytes), "k=$k")
                }
                session.eof()
                val (rows, pixels) = settledRead(session)
                assertEquals(reference.rows, rows, "k=$k")
                assertTrue(pixels.contentEquals(reference.pixels), "k=$k: recovery must be byte-identical")
            }
        }
    }

    // ── Families 2 & 3: the streaming adapters under denial (C++ `jpeg_header_stream_denial_is_transient`
    //    and `png_stream_denial_is_transient`) ──

    private fun streamDenialIsTransient(hooks: FaultHooks, extension: String) {
        val bytes = pickImage(
            System.getProperty("kodec.test.data")!!,
            System.getProperty("kodec.corpus.dir")!!,
            extension,
        )
        val reference = referenceDecode(bytes)
        // Measure ONLY the info() on a driven session (the C probe's measurement pass).
        val measureSession = KodecSession.open()
        assertEquals(Status.NeedInput, measureSession.push(bytes))
        val total = measureWindow(hooks) {
            assertEquals(Status.Success, measureSession.info().status)
        }
        measureSession.close()
        assertTrue(total > 0, "the stream path must allocate")
        for (k in sampledKs(total)) {
            val session = KodecSession.open()
            session.use {
                assertEquals(Status.NeedInput, it.push(bytes))
                val faulted = hooks.withArmed(k) { it.info().status }
                // New-tier-only variant: the exact OutOfMemory everywhere.
                assertEquals(Status.OutOfMemory, faulted, "k=$k")
                assertEquals(1, hooks.newTierAt(k), "k=$k must be a new-tier allocation")
                // Transient by contract: the very next call settles.
                assertEquals(Status.Success, it.info().status)
                it.eof()
                val (rows, pixels) = settledRead(it)
                assertEquals(reference.rows, rows, "k=$k")
                assertTrue(pixels.contentEquals(reference.pixels), "k=$k: recovery must be byte-identical")
            }
        }
    }

    @Test
    fun jpegHeaderStreamDenialIsTransient() = withVariant { hooks -> streamDenialIsTransient(hooks, "jpg") }

    @Test
    fun pngStreamDenialIsTransient() = withVariant { hooks -> streamDenialIsTransient(hooks, "png") }

    // ── Family 5: the end-of-stream open under denial (C++ `eof_open_denial_is_sticky`) ──

    @Test
    fun eofOpenDenialIsSticky() = withVariant { hooks ->
        val bytes = pickImage(
            System.getProperty("kodec.test.data")!!,
            System.getProperty("kodec.corpus.dir")!!,
            "webp",
        )
        val reference = referenceDecode(bytes)
        // Measure ONLY the at-EOF info() on a driven session.
        val measureSession = KodecSession.open()
        assertEquals(Status.NeedInput, measureSession.push(bytes))
        measureSession.eof()
        val total = measureWindow(hooks) {
            assertEquals(Status.Success, measureSession.info().status)
        }
        measureSession.close()
        assertTrue(total > 0, "the open path must allocate")
        for (k in sampledKs(total)) {
            val session = KodecSession.open()
            session.use {
                assertEquals(Status.NeedInput, it.push(bytes))
                it.eof()
                val faulted = hooks.withArmed(k) { it.info().status }
                assertEquals(Status.OutOfMemory, faulted, "k=$k")
                // Sticky by contract: info, configure and read repeat the mapped status.
                assertEquals(faulted, it.info().status)
                assertEquals(faulted, it.configure())
                assertEquals(faulted, it.read(ByteArray(16), stride = 16, maxRows = 1).status)
            }
            // A fresh session on the same input decodes byte-identically.
            val fresh = referenceDecode(bytes)
            assertTrue(fresh.pixels.contentEquals(reference.pixels), "k=$k: fresh session converges")
        }
    }

    // ── Family 1 (again): read-path staging denial (C++ `read_staging_denial_writes_nothing`) ──

    @Test
    fun readStagingDenialWritesNothing() = withVariant { hooks ->
        val bytes = pickImage(
            System.getProperty("kodec.test.data")!!,
            System.getProperty("kodec.corpus.dir")!!,
            "png",
        )
        val reference = referenceDecode(bytes)
        val stride = reference.width * 4
        val size = stride * reference.height
        // Measure ONLY the read on a configured session.
        val measureSession = KodecSession.open()
        assertEquals(Status.NeedInput, measureSession.push(bytes))
        measureSession.eof()
        assertEquals(Status.Success, measureSession.configure())
        val total = measureWindow(hooks) {
            assertEquals(
                Status.Success,
                measureSession.read(ByteArray(size), stride = stride, maxRows = reference.height).status,
            )
        }
        measureSession.close()
        assertTrue(total > 0, "the read path must allocate")
        for (k in sampledKs(total)) {
            val session = KodecSession.open()
            session.use {
                assertEquals(Status.NeedInput, it.push(bytes))
                it.eof()
                assertEquals(Status.Success, it.configure())
                val buffer = ByteArray(size) { 0x5a }
                val intact = buffer.copyOf()
                val faulted = hooks.withArmed(k) {
                    it.read(buffer, stride = stride, maxRows = reference.height)
                }
                // kodec's own staging precedes any engine output: exact OOM, nothing written.
                assertEquals(Status.OutOfMemory, faulted.status, "k=$k")
                assertEquals(0, faulted.value, "k=$k: *rows must be 0")
                assertTrue(buffer.contentEquals(intact), "k=$k: the buffer must stay untouched")
                // Re-arm on the SAME session and recover byte-identically.
                assertEquals(Status.Success, it.configure())
                val recovered = ByteArray(size)
                val again = it.read(recovered, stride = stride, maxRows = reference.height)
                assertEquals(Status.Success, again.status, "k=$k")
                assertEquals(reference.rows, again.value, "k=$k")
                assertTrue(recovered.contentEquals(reference.pixels), "k=$k: recovery must be byte-identical")
            }
        }
    }

    // ── The exhausted-system model: a still-armed retry keeps answering OutOfMemory ──

    @Test
    fun stillArmedRetriesKeepReturningOutOfMemory() = withVariant { hooks ->
        val bytes = pickImage(
            System.getProperty("kodec.test.data")!!,
            System.getProperty("kodec.corpus.dir")!!,
            "jpg",
        )
        val reference = referenceDecode(bytes)
        val stride = reference.width * 4
        val size = stride * reference.height
        KodecSession.open().use { session ->
            assertEquals(Status.NeedInput, session.push(bytes))
            session.eof()
            assertEquals(Status.Success, session.configure())
            hooks.arm(1)
            try {
                repeat(3) { attempt ->
                    val buffer = ByteArray(size)
                    val faulted = session.read(buffer, stride = stride, maxRows = reference.height)
                    assertEquals(Status.OutOfMemory, faulted.status, "attempt $attempt")
                    assertEquals(0, faulted.value, "attempt $attempt: *rows must be 0")
                }
            } finally {
                hooks.disarm()
            }
            // Disarmed: the terminal read re-arms through a fresh configure.
            assertEquals(Status.Success, session.configure())
            val pixels = ByteArray(size)
            val recovered = session.read(pixels, stride = stride, maxRows = reference.height)
            assertEquals(Status.Success, recovered.status)
            assertEquals(reference.height, recovered.value)
            assertTrue(pixels.contentEquals(reference.pixels), "recovery must be byte-identical")
        }
    }

    // ── The double-fault restart path (C++ `streaming_settle_denial_is_transient`, regime B) ──

    @Test
    fun streamingSettleDenialIsTransient() = withVariant { hooks ->
        val bytes = pickImage(
            System.getProperty("kodec.test.data")!!,
            System.getProperty("kodec.corpus.dir")!!,
            "jpg",
        )
        val reference = referenceDecode(bytes)
        val stride = reference.width * 4
        val size = stride * reference.height
        // Regime B: byte-wise pushes, the decode entered before end of stream (one
        // suspended read), everything pushed, the whole frame rendered at the
        // end-of-stream read.
        fun buildRegimeB(): KodecSession {
            val session = KodecSession.open()
            var offset = 0
            var ready = false
            while (offset < bytes.size) {
                assertEquals(Status.NeedInput, session.push(bytes, offset, 1))
                offset++
                if (!ready) {
                    val verdict = session.info()
                    if (verdict.status == Status.Success) {
                        ready = true
                        assertEquals(Status.Success, session.configure())
                        val row = ByteArray(256)
                        val suspended = session.read(row, stride = stride, maxRows = 1)
                        assertEquals(Status.NeedInput, suspended.status)
                        assertEquals(0, suspended.value)
                    }
                }
            }
            session.eof()
            return session
        }
        // Measure ONLY the at-EOF read (the settle) on a built regime-B session.
        val measureSession = buildRegimeB()
        val total = measureWindow(hooks) {
            assertEquals(
                Status.Success,
                measureSession.read(ByteArray(size), stride = stride, maxRows = reference.height).status,
            )
        }
        measureSession.close()
        assertTrue(total > 0, "the settle path must allocate")
        for (k in sampledKs(total)) {
            val session = buildRegimeB()
            session.use {
                val buffer = ByteArray(size) { 0x5a }
                val intact = buffer.copyOf()
                val faulted = hooks.withArmed(k) {
                    it.read(buffer, stride = stride, maxRows = reference.height)
                }
                assertEquals(Status.OutOfMemory, faulted.status, "k=$k")
                assertEquals(0, faulted.value, "k=$k: *rows must be 0")
                assertTrue(buffer.contentEquals(intact), "k=$k: nothing written")
                // The very next read re-settles over the intact ring and drains the
                // complete frame byte-identically (the faulted attempt never settled).
                val recovered = ByteArray(size)
                val settled = it.read(recovered, stride = stride, maxRows = reference.height)
                assertEquals(Status.Success, settled.status, "k=$k")
                assertEquals(reference.height, settled.value, "k=$k")
                assertTrue(recovered.contentEquals(reference.pixels), "k=$k: recovery must be byte-identical")
            }
        }
    }

    // ── Wrapper-level probes: use-after-close, closed-arena guard, wrong-thread close ──

    @Test
    fun useAfterCloseSurfacesIllegalStateWithoutCrash() = withVariant { _ ->
        val session = KodecSession.open()
        session.close()
        assertFailsWith<IllegalStateException> { session.push(ByteArray(1)) }
        assertFailsWith<IllegalStateException> { session.info() }
        session.close() // idempotent: the second close is a no-op
    }

    /**
     * Asserts the WrongThreadException contract of a foreign-thread close and that the
     * process stays healthy afterwards. It does NOT directly observe the decoder's
     * release: [KodecSession.close] frees the decoder through the unrestricted-address
     * path before the confined arena throws — that release is verified independently by
     * the native-side leak probe (task-4 review, section C), not from here.
     */
    @Test
    fun wrongThreadCloseThrowsWrongThreadException() = withVariant { _ ->
        val session = KodecSession.open()
        var thrown: Throwable? = null
        val closer = Thread { thrown = runCatching { session.close() }.exceptionOrNull() }
        closer.start()
        closer.join()
        assertTrue(thrown is WrongThreadException, "expected WrongThreadException, got $thrown")
        // The freed decoder left the process healthy: a fresh session still decodes.
        val bytes = pickImage(
            System.getProperty("kodec.test.data")!!,
            System.getProperty("kodec.corpus.dir")!!,
            "png",
        )
        KodecSession.open().use { fresh ->
            assertEquals(Status.NeedInput, fresh.push(bytes))
            fresh.eof()
            assertEquals(Status.Success, fresh.info().status)
        }
    }
}
