package org.graphiks.kodec

import kotlinx.io.Buffer
import org.graphiks.kodec.internal.engines.IcoEntry
import org.graphiks.kodec.internal.engines.iccpPayload
import org.graphiks.kodec.internal.engines.icoFile
import org.graphiks.kodec.internal.engines.icoPngEntryBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The embedded route's colour truth at the PUBLIC surface (the B5 fill): an ICO
 * whose served entry is a PNG carrying colour chunks answers the entry's own
 * declaration — the same answer the TOP-LEVEL PNG route gives the same chunks.
 * The two legs of the carried pin, kodec-side:
 *
 *  - leg (i), already true since the ICC round: a top-level PNG with an sRGB
 *    chunk answers `Srgb`, an iCCP answers `Icc(bytes)`;
 *  - leg (ii), the carried gap closed here: the same chunks inside an ICO's
 *    PNG entry answered `Untagged` whatever they declared — the session now
 *    carries the entry's truth (`Srgb`/`Icc(bytes)`), read the same way.
 *
 * The container is synthetic (the shared entry kit): one PNG entry whose
 * colour chunks sit between the IHDR and the IDAT, served as frame 0 (the
 * largest, the primary image the `info` canvas describes).
 */
class IcoEmbeddedProfileTest {

    /** An ICO file whose sole entry is a PNG carrying [preIdat] colour chunks. */
    private fun ico(vararg preIdat: Pair<String, ByteArray>): ByteArray =
        icoFile(listOf(IcoEntry(16, 16, icoPngEntryBytes(16, 16, preIdat = preIdat.toList()))))

    private fun open(bytes: ByteArray): ImageDecodeSession =
        ImageDecoder.open(Buffer().apply { write(bytes, 0, bytes.size) })

    @Test
    fun topLevelPngStillAnswersItsChunks() {
        // Leg (i), the standing truth the embedded legs are measured against:
        // the same structurally complete PNG bytes decoded as a TOP-LEVEL PNG.
        val entry = icoPngEntryBytes(16, 16, preIdat = listOf("sRGB" to byteArrayOf(0)))
        open(entry).use { session ->
            assertEquals(ImageFormat.PNG, session.info.format)
            assertEquals(ColorProfile.Srgb, session.info.colorProfile, "leg (i): the top-level sRGB chunk")
        }
    }

    @Test
    fun embeddedSrgbEntryAnswersSrgb() {
        // Leg (ii), the carried gap: the same sRGB chunk inside the ICO's PNG
        // entry — `Srgb`, the entry's truth, no longer `Untagged`.
        open(ico("sRGB" to byteArrayOf(0))).use { session ->
            assertEquals(ImageFormat.ICO, session.info.format)
            assertEquals(1, session.info.frameCount)
            assertEquals(ColorProfile.Srgb, session.info.colorProfile, "leg (ii): the embedded sRGB chunk")
        }
    }

    @Test
    fun embeddedIccpEntryAnswersIcc() {
        // The embedded iCCP: `Icc` over the inflated payload, byte-for-byte the
        // entry's profile — the same read a top-level iCCP gets.
        val profile = ByteArray(64) { (it * 5 + 1).toByte() }
        open(ico("iCCP" to iccpPayload("icc", profile))).use { session ->
            assertEquals(ImageFormat.ICO, session.info.format)
            val icc = assertIs<ColorProfile.Icc>(session.info.colorProfile, "the embedded iCCP carries the profile")
            assertTrue(profile.contentEquals(icc.bytes()), "the Icc bytes are the entry's inflated payload")
        }
    }
}
