package org.graphiks.kodec.internal.jvm

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Assume
import org.graphiks.kodec.internal.jvm.generated.kdc_status

/**
 * Library loading and session-wrapper behaviour against the real `libkodec`.
 *
 * The native tests need a loadable library. Where a built library exists the Gradle
 * wiring sets `KODEC_NATIVE_LIB` and the tests run against it; on a fresh checkout the
 * committed §6.10 embedded binaries resolve through the classpath and the tests run
 * against those. The mapping tests are pure and always run.
 */
class KodecLibraryTest {

    private fun withLibrary(block: () -> Unit) {
        // Explicit JUnit4 assumption: without the library the test reports as SKIPPED in the
        // results, never as a silent green pass.
        Assume.assumeTrue(
            "libkodec unavailable: set ${KodecLibrary.LIB_ENV_VAR} to the built library",
            KodecLibrary.isAvailable(),
        )
        block()
    }

    // ── Mapping tables — the corpus harness's authority, no library needed ──

    @Test
    fun mapOpenMirrorsTheHarnessTable() {
        assertEquals(Status.Success, mapOpen(kdc_status.KDC_INFO_READY))
        assertEquals(Status.IncompleteInput, mapOpen(kdc_status.KDC_TRUNCATED))
        assertEquals(Status.InvalidInput, mapOpen(kdc_status.KDC_CORRUPT))
        assertEquals(Status.Unimplemented, mapOpen(kdc_status.KDC_UNSUPPORTED))
        assertEquals(Status.NeedInput, mapOpen(kdc_status.KDC_NEED_INPUT))
        assertEquals(Status.OutOfMemory, mapOpen(kdc_status.KDC_OUT_OF_MEMORY))
        assertEquals(Status.InvalidArgument, mapOpen(kdc_status.KDC_INVALID_ARGUMENT))
    }

    @Test
    fun mapDecodeMirrorsTheHarnessTable() {
        assertEquals(Status.Success, mapDecode(kdc_status.KDC_FRAME_DONE, png = true))
        assertEquals(Status.Success, mapDecode(kdc_status.KDC_FRAME_DONE, png = false))
        assertEquals(Status.IncompleteInput, mapDecode(kdc_status.KDC_TRUNCATED, png = false))
        assertEquals(Status.ErrorInInput, mapDecode(kdc_status.KDC_CORRUPT, png = true))
        assertEquals(Status.InvalidInput, mapDecode(kdc_status.KDC_CORRUPT, png = false))
        assertEquals(Status.InvalidInput, mapDecode(kdc_status.KDC_INVALID_ARGUMENT, png = false))
        assertEquals(Status.Rows, mapDecode(kdc_status.KDC_ROWS, png = false))
        assertEquals(Status.OutOfMemory, mapDecode(kdc_status.KDC_OUT_OF_MEMORY, png = true))
    }

    // ── Library loading ──

    @Test
    fun loadIsIdempotent() = withLibrary {
        val first = KodecLibrary.ensureLoaded()
        val second = KodecLibrary.ensureLoaded()
        assertEquals(first, second)
        assertTrue(Files.isRegularFile(Path.of(first)), "loaded path must be a real file: $first")
    }

    @Test
    fun concurrentEnsureLoadedCallsShareOneLoad() = withLibrary {
        val paths = ConcurrentLinkedQueue<String>()
        val threads = (1..8).map { Thread { paths.add(KodecLibrary.ensureLoaded()) } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertTrue(paths.toSet().size == 1, "every concurrent load resolved the same path: $paths")
    }

    // ── Session lifecycle ──

    @Test
    fun doubleCloseIsANoopAndUseAfterCloseThrows() = withLibrary {
        val session = KodecSession.open()
        session.close()
        session.close() // must not throw, must not free twice
        assertFailsWith<IllegalStateException> { session.push(byteArrayOf(1)) }
        assertFailsWith<IllegalStateException> { session.info() }
    }

    @Test
    fun eightSequentialSessionsRunClean() = withLibrary {
        repeat(8) {
            KodecSession.open().use { session ->
                assertEquals(
                    Status.NeedInput,
                    session.read(ByteArray(64), stride = 64, maxRows = 1).status,
                )
            }
        }
    }

    @Test
    fun sessionsLiveConcurrentlyWithoutInterference() = withLibrary {
        val bytes = byteArrayOf(1, 2, 3) // matches no format signature
        val sessions = List(3) { KodecSession.open() }
        try {
            val pushes = sessions.map { it.push(bytes) }
            assertTrue(pushes.all { it == pushes.first() }, "pushes must agree: $pushes")
            sessions.forEach { it.eof() }
            val verdicts = sessions.map { it.info().status }
            assertTrue(verdicts.all { it == verdicts.first() }, "verdicts must agree: $verdicts")
        } finally {
            sessions.forEach { it.close() }
        }
    }

    // ── Wrong input surfaces as mapped Status, not exceptions ──

    @Test
    fun readOnAFreshSessionSurfacesNeedInput() = withLibrary {
        KodecSession.open().use { session ->
            // kodec.h: a read whose info is not yet READY returns kdc_status.KDC_NEED_INPUT.
            assertEquals(Status.NeedInput, session.read(ByteArray(64), stride = 16, maxRows = 1).status)
        }
    }

    @Test
    fun emptyPushIsTheContractTickAndOutOfRangeViewsAreProgrammerErrors() = withLibrary {
        KodecSession.open().use { session ->
            // The zero-byte push is the contract's re-sniff tick (the corpus harness's
            // recovery idiom); on a fresh session it answers NeedInput.
            assertEquals(Status.NeedInput, session.push(ByteArray(0)))
            assertFailsWith<IllegalArgumentException> { session.push(ByteArray(4), offset = 2, length = 8) }
            assertFailsWith<IllegalArgumentException> { session.push(ByteArray(4), offset = -1) }
        }
    }

    // ── End-to-end decode of a real image through the wrapper ──

    @Test
    fun smokeDecodeRealPng() {
        val dataDir = System.getProperty("kodec.test.data")
        Assume.assumeTrue("kodec.test.data is not set (wired by the Gradle jvmTest task)", dataDir != null)
        val bytes = Files.readAllBytes(Path.of(dataDir, "images", "png.gray.png"))
        withLibrary {
            KodecSession.open().use { session ->
                // The whole file in one push; PNG reaches READY before EOF (decision D6).
                assertEquals(Status.NeedInput, session.push(bytes))
                session.eof()
                val verdict = session.info()
                assertEquals(Status.Success, verdict.status)
                val info = requireNotNull(verdict.value)
                assertTrue(info.width > 0 && info.height > 0, "dimensions: ${info.width}x${info.height}")
                assertEquals(1, info.frameCount)

                assertEquals(Status.Success, session.configure())
                val size = session.outputSize()
                assertEquals(Status.Success, size.status)
                assertEquals(info.width, requireNotNull(size.value).width)

                val stride = info.width * 4
                val pad = 0x5a.toByte()
                val buffer = ByteArray(stride * info.height) { pad }
                val read = session.read(buffer, stride = stride, maxRows = info.height)
                assertEquals(Status.Success, read.status)
                assertEquals(info.height, read.value)
                assertTrue(buffer.any { it != pad }, "the read must deliver pixels")
            }
        }
    }
}
