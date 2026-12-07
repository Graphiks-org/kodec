package org.graphiks.kodec

import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The committed native binaries ↔ their manifest coherence (the publication
 * plan, Task 2): `manifest.json`'s SHA-256/size rows are recomputed against the
 * committed bytes, read through the SAME resource paths the JVM loader uses
 * (`KodecLibrary`'s `/org/graphiks/kodec/native/<os>/<arch>/<fileName>`), and
 * every loader-expected platform directory must exist. A silent binary/manifest
 * drift fails the build on every CI run.
 */
class NativeArtifactsCoherenceTest {

    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream(name)) { "missing resource $name" }.readBytes()

    private fun manifestText(): String =
        resource("/org/graphiks/kodec/native/manifest.json").decodeToString()

    /** The manifest's (platform, resource, sha256, bytes) rows, in file order. */
    private fun manifestRows(): List<List<String>> {
        val text = manifestText()
        val row = Regex(
            "\\{\\s*\"platform\":\\s*\"([a-z0-9-]+)\",\\s*\"resource\":\\s*\"([^\"]+)\",\\s*" +
                "\"sha256\":\\s*\"([0-9a-f]{64})\",\\s*\"bytes\":\\s*(\\d+),",
        )
        return row.findAll(text).map { m ->
            listOf(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
        }.toList()
    }

    @Test
    fun manifestIsCompleteAndWellShaped() {
        val text = manifestText()
        assertTrue("\"schema\": 1" in text, "the manifest schema version is pinned")
        assertTrue("\"built-from-run\": 47737470827" in text, "the provenance run is pinned")
        assertTrue("cd705aca8421fdaeca2b46436caa6af22a9fefc2" in text, "the built-at revision is pinned")
        // The five §6.10 platforms, no fewer and no more.
        val platforms = manifestRows().map { it[0] }
        assertEquals(
            listOf("darwin-aarch64", "darwin-x86-64", "linux-aarch64", "linux-x86-64", "win32-x86-64"),
            platforms,
            "the five platforms in manifest order",
        )
    }

    @Test
    fun everyLoaderExpectedPlatformDirectoryExists() {
        // The loader's own layout expectations (KodecLibrary.Platform.detect():
        // os ∈ {macos, linux, windows}, arch ∈ {x64, arm64}, the per-os file name).
        val expected = listOf(
            "/org/graphiks/kodec/native/macos/arm64/libkodec.dylib",
            "/org/graphiks/kodec/native/macos/x64/libkodec.dylib",
            "/org/graphiks/kodec/native/linux/arm64/libkodec.so",
            "/org/graphiks/kodec/native/linux/x64/libkodec.so",
            "/org/graphiks/kodec/native/windows/x64/kodec.dll",
        )
        for (path in expected) {
            val bytes = resource(path)
            assertTrue(bytes.size > 500_000, "$path carries a real binary (${bytes.size} B)")
            // The sidecar the loader's documented pattern verifies against.
            val sidecar = resource("$path.sha256").decodeToString().trim()
            assertEquals(
                MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
                sidecar,
                "the $path sidecar matches the committed bytes",
            )
        }
    }

    @Test
    fun manifestShaAndSizeMatchTheCommittedBytes() {
        for ((platform, path, sha, size) in manifestRows()) {
            val bytes = resource(path)
            assertEquals(size.toInt(), bytes.size, "$platform: the committed binary's size")
            assertEquals(
                sha,
                MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
                "$platform: the manifest's SHA-256 is the committed bytes",
            )
        }
    }

    @Test
    fun theManifestRowsPointAtTheLoaderExpectedPaths() {
        // The manifest's resource paths must equal the loader's own resolution
        // (a drift here would strand the loader on a missing resource).
        val rows = manifestRows().associate { it[0] to it[1] }
        assertEquals("/org/graphiks/kodec/native/macos/arm64/libkodec.dylib", rows["darwin-aarch64"])
        assertEquals("/org/graphiks/kodec/native/macos/x64/libkodec.dylib", rows["darwin-x86-64"])
        assertEquals("/org/graphiks/kodec/native/linux/arm64/libkodec.so", rows["linux-aarch64"])
        assertEquals("/org/graphiks/kodec/native/linux/x64/libkodec.so", rows["linux-x86-64"])
        assertEquals("/org/graphiks/kodec/native/windows/x64/kodec.dll", rows["win32-x86-64"])
        assertNotNull(rows)
    }
}
