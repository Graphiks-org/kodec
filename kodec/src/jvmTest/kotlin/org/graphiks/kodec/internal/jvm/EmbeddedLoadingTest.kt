package org.graphiks.kodec.internal.jvm

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.graphiks.kodec.ImageDecoder

/**
 * Task 3 — the live embedded loading of the committed §6.10 binaries: platform
 * resolution (the five supported combos, unknown combos named), the manifest +
 * sidecar double verification, the content-addressed cache (reuse, the pinned
 * refuse-and-retry-once tamper semantic), the POSIX exec bit, the three T2
 * coherence blind spots (a moved root is loud, corrupt manifest JSON is
 * actionable, a self-consistent wrong-arch binary is reported as a platform
 * mismatch), and the dev-platform end-to-end (the embedded path loads the real
 * binary and a decode runs without any override).
 */
class EmbeddedLoadingTest {

    private fun manifestText(): String =
        KodecLibrary::class.java.getResourceAsStream("/org/graphiks/kodec/native/manifest.json")!!
            .readBytes().decodeToString()

    // ── the platform resolution ─────────────────────────────────────────────

    @Test
    fun theFiveSupportedCombosResolveToTheirResources() {
        val combos = listOf(
            Triple("Mac OS X", "aarch64", "/org/graphiks/kodec/native/macos/arm64/libkodec.dylib"),
            Triple("Mac OS X", "x86_64", "/org/graphiks/kodec/native/macos/x64/libkodec.dylib"),
            Triple("Linux", "aarch64", "/org/graphiks/kodec/native/linux/arm64/libkodec.so"),
            Triple("Linux", "amd64", "/org/graphiks/kodec/native/linux/x64/libkodec.so"),
            Triple("Windows 11", "amd64", "/org/graphiks/kodec/native/windows/x64/kodec.dll"),
        )
        for ((osName, osArch, resource) in combos) {
            assertEquals(resource, KodecLibrary.Platform.detect(osName, osArch).resourcePath, "$osName/$osArch")
        }
    }

    @Test
    fun anUnknownPlatformNamesTheSupportedSet() {
        val thrown = assertFailsWith<IllegalStateException> {
            KodecLibrary.Platform.detect("SunOS", "sparc")
        }
        for (supported in listOf("macos/arm64", "macos/x64", "linux/arm64", "linux/x64", "windows/x64")) {
            assertTrue(supported in thrown.message!!, "the message names $supported: ${thrown.message}")
        }
        val unknownArch = assertFailsWith<IllegalStateException> {
            KodecLibrary.Platform.detect("Linux", "riscv64")
        }
        assertTrue("riscv64" in unknownArch.message!!, "the unknown arch is echoed: ${unknownArch.message}")
    }

    // ── the manifest + sidecar double verification ──────────────────────────

    @Test
    fun theRealManifestParsesToTheFiveVerifiedEntries() {
        val manifest = KodecLibrary.parseManifest(manifestText())
        assertEquals(5, manifest.size, "one entry per §6.10 platform")
        // The committed bytes' SHAs (independently recomputed at the T2 placement).
        val committed = mapOf(
            "/org/graphiks/kodec/native/macos/arm64/libkodec.dylib" to
                "b557fd3a4d2ec41eae095b8709473d9edec8f9b9203368e310b3d706a25a6514",
            "/org/graphiks/kodec/native/macos/x64/libkodec.dylib" to
                "3997a0734ef2c51d97058553e3c1b781a230f6da8442e185b365735228f8a243",
            "/org/graphiks/kodec/native/linux/arm64/libkodec.so" to
                "808c5689efb091b05d7699d06f60b4404f434f42e7048441005a3065ceb321a9",
            "/org/graphiks/kodec/native/linux/x64/libkodec.so" to
                "87848162bb004c152f20836f03fcc5e6bcd834577d0c1c861773ffcc09c58f29",
            "/org/graphiks/kodec/native/windows/x64/kodec.dll" to
                "e7c0ca8533ec5667a44c07019ed27ae663296cdc20a6939d94324c950a1bea0c",
        )
        for ((path, sha) in committed) {
            assertEquals(sha, manifest[path], "the manifest entry for $path")
        }
    }

    @Test
    fun aCorruptManifestJsonFailsActionably() {
        for (broken in listOf("not json at all", "{\"platforms\": []}", "", "{\"platforms\": [{")) {
            val thrown = assertFailsWith<IllegalStateException> { KodecLibrary.parseManifest(broken) }
            val message = thrown.message!!
            assertTrue(
                "manifest" in message && "refus" in message.lowercase(),
                "actionable refusal: $message",
            )
        }
    }

    @Test
    fun aManifestShaMismatchRefusesNamingTheManifest() {
        val resource = "/org/graphiks/kodec/native/macos/arm64/libkodec.dylib"
        val manifest = KodecLibrary.parseManifest(manifestText())
        val bytes = ByteArray(64) { 0x5A } // anything but the committed binary
        val thrown = assertFailsWith<IllegalStateException> {
            KodecLibrary.verifyEmbedded(resource, bytes, manifest, sidecar = "5a".repeat(64))
        }
        assertTrue("manifest.json" in thrown.message!!, "the refusal names the manifest: ${thrown.message}")
    }

    @Test
    fun aSidecarMismatchRefusesNamingTheSidecar() {
        val resource = "/org/graphiks/kodec/native/macos/arm64/libkodec.dylib"
        val manifest = KodecLibrary.parseManifest(manifestText())
        val bytes = KodecLibrary::class.java
            .getResourceAsStream(resource)!!.readBytes() // the TRUE bytes: the manifest agrees
        val thrown = assertFailsWith<IllegalStateException> {
            KodecLibrary.verifyEmbedded(resource, bytes, manifest, sidecar = "5a".repeat(64))
        }
        assertTrue(".sha256 sidecar" in thrown.message!!, "the refusal names the sidecar: ${thrown.message}")
    }

    @Test
    fun aResourceRootRenameIsLoudAtTheExactPath() {
        val thrown = assertFailsWith<IllegalStateException> {
            KodecLibrary.verifyEmbedded(
                "/org/graphiks/kodec/native/renamed-root/libkodec.dylib",
                ByteArray(8), emptyMap(), "",
            )
        }
        // The refusal names the exact (missing) path — a moved root is visible there.
        assertTrue(
            "/org/graphiks/kodec/native/renamed-root/libkodec.dylib" in thrown.message!!,
            "the message names the exact resource path",
        )
    }

    // ── the dev-platform chain: extraction, cache, tamper, exec bit, load ───

    private val platform = KodecLibrary.platform
    private val devIsCommitted = KodecLibrary.isAvailable()

    @Test
    fun theEmbeddedChainMaterializesAndLoadsTheCommittedBinary() {
        if (!devIsCommitted) return // the dev platform is not one of the committed ones
        // The corpus suites may already have loaded through the env override (jvmTest
        // wires it) — clear the remembered load so THIS test exercises the embedded chain.
        KodecLibrary.resetLoadedPathForTests()
        val loaded = KodecLibrary.ensureLoadedEmbedded()
        assertTrue(
            loaded.startsWith(Paths.get(System.getProperty("java.io.tmpdir"), "kodec-native").toString()),
            "the embedded load comes from the content-addressed cache: $loaded",
        )
        // A decode smoke: NOTE — if another suite loaded the override library first, the
        // FFM symbol handles bind to THAT copy and serve this decode; the assertion above
        // (the cache path System.load-ed) is the embedded claim this test owns.
        val png = java.nio.file.Files.readAllBytes(
            Paths.get(System.getProperty("kodec.test.data"), "images/png.palette.png"),
        )
        val decoded = ImageDecoder.decode(png)
        assertEquals(6, decoded.size.width, "the embedded-library decode works")
        assertEquals(2, decoded.size.height)
    }

    @Test
    fun theCacheIsReusedAcrossLoads() {
        if (!devIsCommitted) return // the dev platform is not one of the committed ones
        val first = KodecLibrary.ensureLoadedEmbedded()
        val before = Files.getLastModifiedTime(Paths.get(first), LinkOption.NOFOLLOW_LINKS)
        val second = KodecLibrary.ensureLoadedEmbedded()
        val after = Files.getLastModifiedTime(Paths.get(second), LinkOption.NOFOLLOW_LINKS)
        assertEquals(first, second, "the same content-addressed cache path")
        assertEquals(before, after, "no re-extraction on the second load (the mtime is untouched)")
    }

    @Test
    fun aTamperedCacheIsReExtractedExactlyOnce() {
        if (!devIsCommitted) return // the dev platform is not one of the committed ones
        KodecLibrary.resetLoadedPathForTests()
        val loaded = KodecLibrary.ensureLoadedEmbedded()
        // The tamper may only ever touch the embedded cache — never the override
        // path (a regression here corrupted the dev build tree once; this guard is
        // the lesson, stated in the test).
        assertTrue(
            loaded.startsWith(Paths.get(System.getProperty("java.io.tmpdir"), "kodec-native").toString()),
            "the tamper test only touches the content-addressed cache: $loaded",
        )
        val cached = Paths.get(loaded)
        val original = Files.readAllBytes(cached)
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(original)
            .joinToString("") { "%02x".format(it) }
        // The simulated tamper: the cache file no longer matches its content address.
        Files.write(cached, ByteArray(original.size) { 0x11 })
        // The pinned semantic: refuse-and-retry-once — the next materialize repairs it.
        val repaired = KodecLibrary.materializeVerified(original, sha)
        assertEquals(loaded, repaired.toString(), "the repaired cache path is the same")
        assertTrue(original.contentEquals(Files.readAllBytes(cached)), "the cache bytes are restored")
    }

    @Test
    fun theMaterializedFileCarriesTheExecutableBitOnPosix() {
        if (!devIsCommitted) return // the dev platform is not one of the committed ones
        // Assert OUR materialization output (not whichever path loaded first): the
        // manifest's entry is the dev platform's own committed binary.
        val manifest = KodecLibrary.parseManifest(manifestText())
        val resource = "/org/graphiks/kodec/native/${platform.os}/${platform.arch}/${platform.fileName}"
        val bytes = KodecLibrary::class.java.getResourceAsStream(resource)!!.readBytes()
        val loaded = KodecLibrary.materializeVerified(
            bytes,
            requireNotNull(manifest[resource]) { "the manifest lacks the dev platform entry" },
        )
        try {
            val permissions = Files.getPosixFilePermissions(loaded)
            assertTrue(
                PosixFilePermission.OWNER_EXECUTE in permissions,
                "the materialized library is executable: $permissions",
            )
        } catch (_: java.nio.file.FileSystemException) {
            // Not a POSIX filesystem (Windows): the loader needs no exec bit there.
        } catch (_: UnsupportedOperationException) {
            // Some filesystems expose no POSIX view at all.
        }
    }

    @Test
    fun aWrongArchBinaryThatIsSelfConsistentReportsAPlatformMismatch() {
        // The dev platform must be one of the committed ones (both darwin arches run
        // this suite; the wrong-arch counterpart is the other darwin binary — a
        // SELF-CONSISTENT file: its own manifest SHA matches, yet the load cannot).
        val wrongArchResource = when (platform.arch) {
            "arm64" -> "/org/graphiks/kodec/native/macos/x64/libkodec.dylib"
            "x64" -> "/org/graphiks/kodec/native/macos/arm64/libkodec.dylib"
            else -> return // a non-darwin dev platform: the darwin pair is not self-consistent here
        }
        val bytes = KodecLibrary::class.java.getResourceAsStream(wrongArchResource)!!.readBytes()
        val manifest = KodecLibrary.parseManifest(manifestText())
        val sidecar = KodecLibrary::class.java
            .getResourceAsStream("$wrongArchResource.sha256")!!.readBytes().decodeToString().trim()
        // Self-consistent: both sources agree (this is exactly the F3 blind spot).
        val trusted = KodecLibrary.verifyEmbedded(wrongArchResource, bytes, manifest, sidecar)
        val staged = KodecLibrary.materializeVerified(bytes, trusted)
        try {
            val thrown = assertFailsWith<UnsatisfiedLinkError> { KodecLibrary.loadFile(staged) }
            assertTrue(
                platform.arch in thrown.message!! && platform.os in thrown.message!!,
                "the failure names the running platform: ${thrown.message}",
            )
            assertTrue(
                "architecture" in thrown.message!! || "matching" in thrown.message!!,
                "the message carries the architecture guidance: ${thrown.message}",
            )
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    @Test
    fun anOverrideThatIsNotAFileFailsActionably() {
        val thrown = assertFailsWith<IllegalStateException> {
            KodecLibrary.loadOnce(override = "/nonexistent/kodec-native/libkodec.dylib")
        }
        assertTrue("KODEC_NATIVE_LIB" in thrown.message!!, "the message names the override: ${thrown.message}")
    }
}
