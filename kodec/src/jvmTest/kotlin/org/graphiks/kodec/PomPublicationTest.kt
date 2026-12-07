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
 * `0.1.0-SNAPSHOT`, the notices ride inside the jar (`META-INF/NOTICE.md`) and as
 * classified licence files on the publication — and no predecessor-trace name
 * appears anywhere in the POM or the notices.
 */
class PomPublicationTest {

    private val pomFile: String =
        requireNotNull(System.getProperty("kodec.pom.file")) {
            "kodec.pom.file is not set (wired by the jvmTest task: generatePomFileForJvmPublication)"
        }

    private fun pomText(): String = java.nio.file.Files.readString(java.nio.file.Path.of(pomFile))

    private fun pomDocument() = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(pomFile)

    @Test
    fun pomCarriesTheCoordinatesAndVersion() {
        val document = pomDocument()
        assertEquals("kodec", document.getElementsByTagName("artifactId").item(0).textContent)
        assertEquals("org.graphiks.kodec", document.getElementsByTagName("groupId").item(0).textContent)
        assertEquals("0.1.0-SNAPSHOT", document.getElementsByTagName("version").item(0).textContent)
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
    fun pomAndNoticesCarryNoPredecessorTraceName() {
        val pom = pomText()
        assertFalse(pom.contains("Skia"), "the POM never names the predecessor")
        val notice = requireNotNull(
            javaClass.getResourceAsStream("/META-INF/NOTICE.md"),
        ) { "META-INF/NOTICE.md must ride inside the jar" }.readBytes().decodeToString()
        assertFalse(notice.contains("Skia"), "the notices never name the predecessor")
        // The four libraries are named by their own names, each with its licence file.
        for (library in listOf("libpng", "libjpeg-turbo", "libwebp", "zlib")) {
            assertTrue(notice.contains(library), "the notice names $library")
        }
    }

    @Test
    fun theNoticeRidesInsideTheJar() {
        // The same read path a consumer's classloader uses.
        val text = assertNotNull(javaClass.getResourceAsStream("/META-INF/NOTICE.md"))
            .readBytes().decodeToString()
        assertTrue(text.contains("Notices"), "the jar carries the notices file")
    }
}
