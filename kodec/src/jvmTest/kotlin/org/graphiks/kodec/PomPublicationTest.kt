package org.graphiks.kodec

import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The publication POM shape, pinned (design §6.10 + the kffi-harfbuzz carriage
 * pattern): the generated Maven POM carries kodec's MIT plus the four bundled
 * libraries' licence entries, the coordinates are `org.graphiks.kodec:kodec` at
 * `1.0.0-SNAPSHOT`, the notices ride inside the jar (`META-INF/NOTICE.md` +
 * `META-INF/licenses/`) and as classified licence files on the publication —
 * no predecessor-trace name appears in any shipped text, the IJG
 * acknowledgement is present (a licence condition of executable-only
 * distribution), and the two NOTICE copies agree byte-for-byte.
 */
class PomPublicationTest {

    private val pomFile: String =
        requireNotNull(System.getProperty("kodec.pom.file")) {
            "kodec.pom.file is not set (wired by the jvmTest task: generatePomFileForJvmPublication)"
        }

    private fun pomText(): String = java.nio.file.Files.readString(java.nio.file.Path.of(pomFile))

    private fun pomDocument() = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(pomFile)

    private val repoRoot: java.nio.file.Path =
        java.nio.file.Path.of(System.getProperty("kodec.test.data")).parent

    private fun licensesPath(name: String): java.nio.file.Path =
        repoRoot.resolve("kodec-native").resolve("LICENSES").resolve(name)

    /** The classified licence sources (what the publication ships as classified files). */
    private val licenceSourceFiles: Map<String, java.nio.file.Path> = mapOf(
        "zlib-LICENSE.txt" to licensesPath("zlib-LICENSE.txt"),
        "Chromium-BSD.txt" to licensesPath("Chromium-BSD.txt"),
        "libpng-LICENSE.txt" to licensesPath("libpng-LICENSE.txt"),
        "libjpeg-turbo-LICENSE.md" to licensesPath("libjpeg-turbo-LICENSE.md"),
        "libjpeg-turbo-README.ijg" to licensesPath("libjpeg-turbo-README.ijg"),
        "libjpeg-turbo-SIMD.txt" to licensesPath("libjpeg-turbo-SIMD.txt"),
        "libwebp-COPYING.txt" to licensesPath("libwebp-COPYING.txt"),
        "libwebp-PATENTS.txt" to licensesPath("libwebp-PATENTS.txt"),
    )

    private val classifiedNoticePath: java.nio.file.Path = licensesPath("NOTICE.md")

    /** Every SHIPPED text: the POM, the module file, the in-jar NOTICE, the eight
     *  in-jar licence texts and the classified NOTICE + licence sources. */
    private fun shippedTexts(): List<Pair<String, String>> = buildList {
        add("pom" to pomText())
        val module = java.nio.file.Path.of(pomFile).parent.resolveSibling("jvm").resolve("module.json")
        if (java.nio.file.Files.exists(module)) add("module.json" to java.nio.file.Files.readString(module))
        add("META-INF/NOTICE.md" to requireNotNull(
            javaClass.getResourceAsStream("/META-INF/NOTICE.md"),
        ) { "META-INF/NOTICE.md must ride inside the jar" }.readBytes().decodeToString())
        for ((name, _) in licenceSourceFiles) {
            add("META-INF/licenses/$name" to requireNotNull(
                javaClass.getResourceAsStream("/META-INF/licenses/$name"),
            ) { "META-INF/licenses/$name must ride inside the jar" }.readBytes().decodeToString())
        }
        add("LICENSES/NOTICE.md (classified)" to java.nio.file.Files.readString(classifiedNoticePath))
        for ((name, path) in licenceSourceFiles) {
            add("classified $name" to java.nio.file.Files.readString(path))
        }
    }

    @Test
    fun pomCarriesTheCoordinatesAndVersion() {
        val document = pomDocument()
        assertEquals("kodec", document.getElementsByTagName("artifactId").item(0).textContent)
        assertEquals("org.graphiks.kodec", document.getElementsByTagName("groupId").item(0).textContent)
        assertEquals("1.0.0-SNAPSHOT", document.getElementsByTagName("version").item(0).textContent)
    }

    @Test
    fun pomCarriesMitAndTheFourBundledLibraryLicences() {
        val licences = pomDocument().getElementsByTagName("license")
        // MIT (kodec) + zlib + libpng + libjpeg-turbo + libwebp.
        assertEquals(5, licences.length, "MIT + the four bundled libraries' licences")
        val names = (0 until licences.length).map { licences.item(it).textContent.trim() }
        assertTrue(names.any { it.contains("MIT") }, "kodec's MIT licence entry: $names")
        assertTrue(names.any { it.contains("zlib") }, "the zlib entry: $names")
        assertTrue(names.any { it.contains("libpng") }, "the libpng entry: $names")
        assertTrue(names.any { it.contains("libjpeg-turbo") }, "the libjpeg-turbo entry: $names")
        assertTrue(names.any { it.contains("libwebp") }, "the libwebp entry: $names")
    }

    @Test
    fun noShippedTextCarriesAPredecessorTraceName() {
        // Case-insensitive, over EVERY shipped text (the review's P4b/P4c mutations
        // both bite: a lowercase "skia" and a licence-file mention are caught).
        for ((name, text) in shippedTexts()) {
            assertFalse(
                text.contains("Skia", ignoreCase = true),
                "$name never names the predecessor (case-insensitive)",
            )
        }
        // The four libraries are named by their own names in the in-jar notice.
        val jarNotice = requireNotNull(
            javaClass.getResourceAsStream("/META-INF/NOTICE.md"),
        ).readBytes().decodeToString()
        for (library in listOf("libpng", "libjpeg-turbo", "libwebp", "zlib")) {
            assertTrue(jarNotice.contains(library), "the notice names $library")
        }
    }

    @Test
    fun theShippedNoticeCarriesTheIjgAcknowledgement() {
        // B1: the IJG licence makes this acknowledgement a condition of
        // executable-only distribution — it must appear VERBATIM in the shipped
        // notice (removing the sentence fails this test). Whitespace-normalized:
        // the sentence wraps across two lines in the notice source.
        fun normalized(s: String) = s.lowercase().replace(Regex("\\s+"), " ")
        val acknowledgement = "this software is based in part on the work of the " +
            "independent jpeg group"
        val jarNotice = requireNotNull(
            javaClass.getResourceAsStream("/META-INF/NOTICE.md"),
        ).readBytes().decodeToString()
        assertTrue(
            acknowledgement in normalized(jarNotice),
            "the shipped notice carries the IJG acknowledgement verbatim",
        )
        val classifiedNotice = java.nio.file.Files.readString(classifiedNoticePath)
        assertTrue(
            acknowledgement in normalized(classifiedNotice),
            "the classified NOTICE copy carries it too",
        )
    }

    @Test
    fun theTwoNoticeCopiesAgreeByteForByte() {
        val jarNotice = requireNotNull(
            javaClass.getResourceAsStream("/META-INF/NOTICE.md"),
        ).readBytes()
        val classifiedNotice = java.nio.file.Files.readString(classifiedNoticePath).encodeToByteArray()
        assertTrue(
            jarNotice.contentEquals(classifiedNotice),
            "the in-jar and classified NOTICE copies are byte-identical",
        )
    }

    @Test
    fun theLicenceTextsRideInsideTheJar() {
        // The kffi parity (M1): classified artifacts are NOT fetched by Gradle on
        // normal resolution — the texts must also travel inside the jar.
        for ((name, _) in licenceSourceFiles) {
            val text = requireNotNull(
                javaClass.getResourceAsStream("/META-INF/licenses/$name"),
            ) { "META-INF/licenses/$name must ride inside the jar" }.readBytes().decodeToString()
            val source = java.nio.file.Files.readString(licenceSourceFiles[name]!!)
            assertEquals(source, text, "$name's jar copy is byte-identical to the LICENSES source")
        }
    }
}
