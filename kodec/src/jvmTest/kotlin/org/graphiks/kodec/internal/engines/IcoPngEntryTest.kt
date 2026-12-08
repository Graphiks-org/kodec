package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import org.graphiks.kodec.ImageSize
import org.graphiks.kodec.internal.jvm.NativeEmbeddedPngDecoder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The PNG-typed ICO entries through the REAL native route (the K2 injection:
 * [IcoEngine.open] + [NativeEmbeddedPngDecoder]) over the committed fixtures of
 * `scripts/gen_ico_fixtures.py` — the mixed container (two BMP entries + two
 * Pillow-written PNG payloads), the truncated window (the directory's bytesInRes
 * extends past end of stream) and the lying entry (the directory declares 32×32
 * over an embedded IHDR of 64×64 whose data fails mid-inflate).
 *
 * The fixture patterns are deterministic (the generator documents them): every
 * PNG frame renders R = x·255/(w−1), G = y·255/(h−1), B = the frame's size,
 * A = 255 with a 4×4 transparent corner at the top-left; the 16-bpp BMP entry is
 * a 16/240 checkerboard, the 32-bpp BMP a blue-32 gradient with full alpha.
 */
class IcoPngEntryTest {

    private fun fixture(name: String): ByteArray =
        Files.readAllBytes(Path.of(System.getProperty("kodec.test.data"), "images", name))

    private fun ico(bytes: ByteArray): IcoEngine =
        when (val opened = IcoEngine.open(ChunkedSource(bytes), Buffer(), NativeEmbeddedPngDecoder)) {
            is EngineOpen.Ready -> opened.engine as IcoEngine
            is EngineOpen.Refused -> throw IllegalStateException("unexpected refusal: ${opened.status} ${opened.detail}")
        }

    private fun channels(buffer: ByteArray, width: Int, row: Int, x: Int): List<Int> {
        val o = (row * width + x) * 4
        return listOf(buffer[o], buffer[o + 1], buffer[o + 2], buffer[o + 3]).map { it.toInt() and 0xFF }
    }

    private fun expectedPngPixel(size: Int, x: Int, y: Int): List<Int> =
        if (x < 4 && y < 4) listOf(0, 0, 0, 0)
        else listOf((x * 255) / (size - 1), (y * 255) / (size - 1), size and 0xFF, 255)

    @Test
    fun mixedIcoDecodesBmpAndPngEntriesLargestFirst() {
        val engine = ico(fixture("ico.mixed.ico"))
        assertEquals(4, engine.frameCount)
        // The frame order = the largest area first (the SkCodec policy): the PNG
        // 128 entry serves frame 0, then the PNG 64, then the BMP 32, the BMP 16.
        assertEquals(ImageSize(128, 128), engine.frameSize(0), "frame 0 = the 128×128 PNG (the IHDR truth)")
        assertEquals(ImageSize(64, 64), engine.frameSize(1), "frame 1 = the 64×64 PNG")
        assertEquals(ImageSize(32, 32), engine.frameSize(2), "frame 2 = the 32×32 BMP")
        assertEquals(ImageSize(16, 16), engine.frameSize(3), "frame 3 = the 16×16 BMP")
        assertEquals(128, engine.width, "the SPI canvas = the first entry's declaration")

        // Frame 0: the PNG route (the native PNG session) — exact fixture pixels.
        val png = ByteArray(128 * 4 * 128)
        assertEquals(EngineStatus.Done, engine.read(0, png, 0, 128 * 4, 128).status)
        assertEquals(expectedPngPixel(128, 0, 0), channels(png, 128, 0, 0), "the transparent corner")
        assertEquals(expectedPngPixel(128, 4, 4), channels(png, 128, 4, 4), "the gradient inside the corner")
        assertEquals(expectedPngPixel(128, 127, 127), channels(png, 128, 127, 127), "the far corner (B = 128)")
        assertEquals(expectedPngPixel(128, 64, 32), channels(png, 128, 32, 64), "mid-gradient")

        // Frame 1: the smaller PNG — same route, its own size byte.
        val png64 = ByteArray(64 * 4 * 64)
        assertEquals(EngineStatus.Done, engine.read(1, png64, 0, 64 * 4, 64).status)
        assertEquals(expectedPngPixel(64, 63, 63), channels(png64, 64, 63, 63), "the 64 frame (B = 64)")
        assertEquals(expectedPngPixel(64, 2, 2), channels(png64, 64, 2, 2), "the 64 frame's transparent corner")

        // Frame 2: the 32-bpp BMP entry — the alpha gradient (B = 32), no AND mask.
        val bmp32 = ByteArray(32 * 4 * 32)
        assertEquals(EngineStatus.Done, engine.read(2, bmp32, 0, 32 * 4, 32).status)
        assertEquals(listOf(0, 0, 32, 255), channels(bmp32, 32, 0, 0), "the 32-bpp entry's blue channel")
        assertEquals(listOf(255, 255, 32, 255), channels(bmp32, 32, 31, 31), "the far-corner gradient + alpha")

        // Frame 3: the 8-bpp checkerboard (palette 16/240).
        val bmp16 = ByteArray(16 * 4 * 16)
        assertEquals(EngineStatus.Done, engine.read(3, bmp16, 0, 16 * 4, 16).status)
        assertEquals(listOf(16, 16, 16, 255), channels(bmp16, 16, 0, 0), "the checker's dark color")
        assertEquals(listOf(240, 240, 240, 255), channels(bmp16, 16, 0, 1), "the checker's light color")

        // The settled frame re-delivers byte-identically after a restart
        // (the T4-B5 rule: a terminal verdict latches until restart).
        engine.restart(0)
        val again = ByteArray(128 * 4 * 128)
        assertEquals(EngineStatus.Done, engine.read(0, again, 0, 128 * 4, 128).status)
        assertTrue(png.contentEquals(again), "the re-read is byte-identical")
        engine.close()
    }

    @Test
    fun truncatedPngWindowSettlesIncompleteWithTheTruthfulRows() {
        // The directory's bytesInRes extends past EOF: the window holds the cached
        // prefix, the native route settles TRUNCATED over it, and the entry
        // settles IncompleteInput with the DECODED-row count (22 of 64 — the
        // probe-pinned count), the decoded rows at their positions.
        val engine = ico(fixture("ico.png.truncated.ico"))
        assertEquals(1, engine.frameCount)
        assertEquals(ImageSize(64, 64), engine.frameSize(0), "the IHDR truth (the header parsed before the cut)")
        val buffer = ByteArray(64 * 4 * 64)
        val read = engine.read(0, buffer, 0, 64 * 4, 64)
        assertEquals(EngineStatus.IncompleteInput, read.status)
        assertEquals(22, read.rows, "the truthful decoded-row count of the cut payload")
        // The decoded rows carry the fixture pattern; the rows below it zero-fill.
        assertEquals(listOf(0, 0, 0, 0), channels(buffer, 64, 0, 0), "the transparent corner (decoded)")
        assertEquals(listOf(255, 85, 64, 255), channels(buffer, 64, 21, 63), "the last decoded row (B = 64)")
        assertTrue(
            (0 until 64 * 4).all { buffer[63 * 64 * 4 + it] == 0.toByte() },
            "the never-decoded rows zero-fill",
        )
        // The latch repeat: the terminal verdict repeats with rows = 0 and no writes.
        val again = ByteArray(64 * 4 * 64) { 0x5A.toByte() }
        val repeated = engine.read(0, again, 0, 64 * 4, 64)
        assertEquals(EngineStatus.IncompleteInput, repeated.status)
        assertEquals(0, repeated.rows, "the terminal repeat carries rows = 0")
        assertTrue(again.all { it == 0x5A.toByte() }, "the repeat writes nothing")
        engine.close()
    }

    @Test
    fun lyingPngEntrySettlesInvalidInputTruthfully() {
        // The directory declares 32×32; the embedded IHDR declares 64×64 and its
        // data fails mid-inflate: the native verdict (CORRUPT) crosses verbatim —
        // InvalidInput — with the decoded-row count, the geometry at the IHDR
        // truth (the embedded header wins; the directory declaration is
        // informational).
        val engine = ico(fixture("ico.png.lying.ico"))
        assertEquals(1, engine.frameCount)
        assertEquals(32, engine.width, "the SPI canvas = the directory's declaration")
        assertEquals(32, engine.height)
        assertEquals(ImageSize(64, 64), engine.frameSize(0), "the IHDR truth is the produced geometry")
        val buffer = ByteArray(64 * 4 * 64)
        val read = engine.read(0, buffer, 0, 64 * 4, 64)
        assertEquals(EngineStatus.InvalidInput, read.status, "the mapped verdict (native CORRUPT → InvalidInput)")
        assertEquals(1, read.rows, "the decoded-row truth of the mid-inflate failure")
        // The settled (non-refusal) failure carries no refusal detail — the same
        // convention as the DIB path's settled verdicts; the counts are the truth.
        engine.close()
    }

    @Test
    fun pngEntryBeyondTheNativeEnvelopeRefusesLimit() {
        // The Limit crossing: an embedded IHDR outside the native open envelope
        // (30000×60000 — the M1 probe dimensions) refuses through the hook as
        // `Limit`, nothing allocated, nothing written.
        val huge = icoPngEntryBytes(30000, 60000, rows = 1)
        val engine = when (val opened = IcoEngine.open(ChunkedSource(icoFile(listOf(IcoEntry(256, 256, huge)))), Buffer(), NativeEmbeddedPngDecoder)) {
            is EngineOpen.Ready -> opened.engine as IcoEngine
            is EngineOpen.Refused -> throw IllegalStateException("unexpected refusal: ${opened.status}")
        }
        val buffer = ByteArray(16) { 0x5A.toByte() }
        val refused = engine.read(0, buffer, 0, 16, 1)
        assertEquals(EngineStatus.Limit, refused.status, "the envelope refuses Limit")
        assertEquals(0, refused.rows, "a refusal writes nothing")
        assertTrue(buffer.all { it == 0x5A.toByte() })
        engine.close()
    }
}
