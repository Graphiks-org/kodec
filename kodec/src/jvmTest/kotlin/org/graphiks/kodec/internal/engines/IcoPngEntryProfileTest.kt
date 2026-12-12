package org.graphiks.kodec.internal.engines

import kotlinx.io.Buffer
import org.graphiks.kodec.ImageSize
import org.graphiks.kodec.ColorProfile
import org.graphiks.kodec.internal.jvm.NativeEmbeddedPngDecoder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The embedded PNG entry's colour truth through the REAL native route (the B5
 * fill): an ICO whose served entry is a PNG answers the entry's own chunk
 * declaration — `Srgb` for an sRGB chunk, `Icc` for an iCCP payload — the same
 * semantics the top-level PNG route reports the same chunks with. The pre-IDAT
 * walk is bounded at the IDAT header (the pixel payload is not pulled at plan
 * time) and the BMP-payload route keeps answering `Untagged`.
 *
 * The fixtures are synthetic (the shared [icoPngEntryBytes] kit): the colour
 * chunks sit between the IHDR and the IDAT, exactly where a real writer puts
 * them; the iCCP payload is name + NUL + compression method 0 + a stored zlib
 * block, the layout the native `raw_icc` parses.
 */
class IcoPngEntryProfileTest {

    private fun icoWithDecoder(bytes: ByteArray): IcoEngine =
        when (val opened = IcoEngine.open(ChunkedSource(bytes), Buffer(), NativeEmbeddedPngDecoder)) {
            is EngineOpen.Ready -> opened.engine as IcoEngine
            is EngineOpen.Refused -> throw IllegalStateException("unexpected refusal: ${opened.status} ${opened.detail}")
        }

    @Test
    fun srgbChunkEntryAnswersSrgb() {
        // The served (sole, largest) PNG entry carries an sRGB chunk: the
        // session's colour profile answers Srgb — the top-level route's answer
        // for the same chunk, now on the embedded route too.
        val entry = icoPngEntryBytes(16, 16, preIdat = listOf("sRGB" to byteArrayOf(0)))
        val engine = icoWithDecoder(icoFile(listOf(IcoEntry(16, 16, entry))))
        try {
            assertEquals(ColorProfile.Srgb, engine.colorProfile, "the sRGB chunk is the entry's declaration")
            // The probe is metadata only: the decode still serves its rows.
            val row = ByteArray(16 * 4)
            assertEquals(EngineStatus.Rows, engine.read(0, row, 0, 16 * 4, 1).status, "the probe pulled no pixel payload")
        } finally {
            engine.close()
        }
    }

    @Test
    fun iccpChunkEntryAnswersIccWithTheEntryBytes() {
        // The served PNG entry carries an iCCP: the profile answers Icc over the
        // INFLATED payload — the exact bytes handed to the compressor, the same
        // read `kdc_decoder_profile` serves a top-level PNG's iCCP with.
        val profile = ByteArray(40) { (it * 11 + 7).toByte() }
        val entry = icoPngEntryBytes(16, 16, preIdat = listOf("iCCP" to iccpPayload("icc", profile)))
        val engine = icoWithDecoder(icoFile(listOf(IcoEntry(16, 16, entry))))
        try {
            assertTrue(engine.colorProfile is ColorProfile.Icc, "the iCCP chunk is the entry's declaration, got ${engine.colorProfile}")
            assertTrue(
                (engine.colorProfile as ColorProfile.Icc).bytes().contentEquals(profile),
                "the Icc bytes are the entry's inflated iCCP payload",
            )
        } finally {
            engine.close()
        }
    }

    @Test
    fun plainPngEntryAnswersUntagged() {
        // A PNG entry without colour chunks declares nothing: Untagged — the
        // truth, not a gap (the top-level route answers the same).
        val entry = icoPngEntryBytes(16, 16)
        val engine = icoWithDecoder(icoFile(listOf(IcoEntry(16, 16, entry))))
        try {
            assertEquals(ColorProfile.Untagged, engine.colorProfile, "no chunk, no declaration")
        } finally {
            engine.close()
        }
    }

    @Test
    fun bmpServedEntryKeepsUntagged() {
        // The review focus: the BMP-payload route is untouched. The LARGEST
        // entry is the DIB (the served frame 0); the smaller PNG carries an
        // sRGB chunk that belongs to its own frame, not the session's canvas —
        // the labels stay largest-first and the profile stays Untagged.
        val dib = icoBmpEntry(32, 32, 32, xor = ByteArray(32 * 32 * 4) { 0x3C.toByte() })
        val png = icoPngEntryBytes(8, 8, preIdat = listOf("sRGB" to byteArrayOf(0)))
        val engine = icoWithDecoder(icoFile(listOf(IcoEntry(32, 32, dib), IcoEntry(8, 8, png))))
        try {
            assertEquals(ColorProfile.Untagged, engine.colorProfile, "the DIB declares no profile")
            assertEquals(ImageSize(32, 32), engine.frameSize(0), "the labels stay largest-first")
        } finally {
            engine.close()
        }
    }

    @Test
    fun pngWithoutIdatInsideTheWindowAnswersUntagged() {
        // A PNG-typed window cut before its IDAT header declares nothing
        // probeable: Untagged here, the decode's own truthful verdict later —
        // never a guess from an incomplete prefix.
        val entry = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        ) + pngChunk("IHDR", ByteArray(13))
        val engine = icoWithDecoder(icoFile(listOf(IcoEntry(16, 16, entry))))
        try {
            assertEquals(ColorProfile.Untagged, engine.colorProfile, "the prefix never settles READY")
        } finally {
            engine.close()
        }
    }

    @Test
    fun theCommittedMixedFixtureStaysUntaggedOnItsPngEntriesWithoutColourChunks() {
        // The committed mixed container's PNG payloads carry no colour chunks
        // (the Pillow writer): the largest-first labels and the Untagged truth
        // are unchanged by the B5 fill.
        val bytes = Files.readAllBytes(Path.of(System.getProperty("kodec.test.data"), "images", "ico.mixed.ico"))
        val engine = icoWithDecoder(bytes)
        try {
            assertEquals(ColorProfile.Untagged, engine.colorProfile, "the committed payloads declare no colour")
        } finally {
            engine.close()
        }
    }
}
