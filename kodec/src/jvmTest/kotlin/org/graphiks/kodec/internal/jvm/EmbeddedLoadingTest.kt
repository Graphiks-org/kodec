package org.graphiks.kodec.internal.jvm

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Assume
import org.graphiks.kodec.ImageDecoder

/**
 * Task 3 — the live embedded loading of the committed §6.10 binaries: platform
 * resolution (the five supported combos, unknown combos named), the manifest +
 * sidecar double verification, the content-addressed cache (reuse, the pinned
 * refuse-and-retry-once tamper semantic, the read-only-directory wrap), the POSIX
 * exec bit, the three T2 coherence blind spots (a moved root is loud, corrupt
 * manifest JSON is actionable, a self-consistent wrong-arch binary is reported as a
 * platform mismatch), the dev-platform end-to-end (the embedded path loads the real
 * binary and a decode runs without any override), the strict-JSON grammar of the
 * manifest parser (escapes and numbers), and the honest M2 gate: every chain test
 * assumes its prerequisite with a VISIBLE label (the embedded classpath resources,
 * never KODEC_NATIVE_LIB).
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
        assertTrue(
            manifest.all { it.resourcePath.startsWith("/org/graphiks/kodec/native/") && it.bytes > 500_000L },
            "every entry carries its loader resource path and a real size",
        )
        // The committed bytes' SHAs (independently recomputed at the placement —
        // the run 48324161448 re-placement of this PR).
        val committed = mapOf(
            "/org/graphiks/kodec/native/macos/arm64/libkodec.dylib" to
                "0f66e5acd73b0c30590d8655ad1a436f1e6b40497a675b5c5a67b027b8d14b7b",
            "/org/graphiks/kodec/native/macos/x64/libkodec.dylib" to
                "d0e11f95f2197a7da2336a4a1ed273ea740e3c7a60acd93c6e4b0b82ceef3e15",
            "/org/graphiks/kodec/native/linux/arm64/libkodec.so" to
                "a7f1df740aaf2f477b611365d81932ba1925abe8c3386741b51afe8a2ee30360",
            "/org/graphiks/kodec/native/linux/x64/libkodec.so" to
                "a317b089afc7e845e5a0366545b8e068cf4920760c0909e8a84fdecd78491b0d",
            "/org/graphiks/kodec/native/windows/x64/kodec.dll" to
                "6f6075819d0a1b49fb86b47a0ae5082b4415616d05ea62bd92662fbbfd365a2b",
        )
        for ((path, sha) in committed) {
            assertEquals(sha, manifest.single { it.resourcePath == path }.sha256, "the manifest entry for $path")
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

    /** Every committed entry verifies against its own real bytes (5/5). */
    @Test
    fun everyManifestEntryVerifiesAgainstItsRealBytes() {
        val manifest = KodecLibrary.parseManifest(manifestText())
        for (entry in manifest) {
            val bytes = KodecLibrary::class.java.getResourceAsStream(entry.resourcePath)!!.readBytes()
            assertEquals(
                entry.sha256,
                KodecLibrary.verifyEmbedded(entry.resourcePath, bytes, manifest, sidecar = entry.sha256),
                "${entry.platform}: the real bytes verify",
            )
        }
    }

    // ── the dev-platform chain: extraction, cache, tamper, exec bit, load ───

    private val platform = KodecLibrary.platform

    /**
     * M2 — the chain prerequisite, computed from the EMBEDDED classpath resources
     * (the committed binary, its sidecar and the manifest), NEVER from
     * `KODEC_NATIVE_LIB`: `KodecLibrary.isAvailable()` answers about the override
     * whenever it is set (jvmTest always sets it), which says nothing about the
     * embedded chain. The committed resources ride in the repo, so the chain runs
     * everywhere the tests run — the fast track included — and the assumption below
     * is a VISIBLE skip (label + skipped count) only where the jar was genuinely
     * built without the native resources.
     */
    private val devPlatformIsCommitted: Boolean by lazy {
        val resource = KodecLibrary.platform.resourcePath
        fun onClasspath(name: String) = KodecLibrary::class.java.getResourceAsStream(name) != null
        onClasspath(resource) && onClasspath("$resource.sha256") &&
            onClasspath("${KodecLibrary.RESOURCE_ROOT}/manifest.json")
    }

    /** The honest gate: an assumption with a visible label naming the missing
     *  prerequisite — never a silent `return` (a silent return reports "ok" at
     *  0.0 s in CI-like state, exercising nothing). */
    private fun assumeDevPlatformCommitted() {
        Assume.assumeTrue(
            "SKIP: the dev platform's committed binary is not on the classpath " +
                "(the embedded native resources ${KodecLibrary.platform.resourcePath}, " +
                "its .sha256 sidecar and manifest.json are absent — a jar built without " +
                "the native binaries cannot exercise the materialize → verify → load chain)",
            devPlatformIsCommitted,
        )
    }

    @Test
    fun theEmbeddedChainMaterializesAndLoadsTheCommittedBinary() {
        assumeDevPlatformCommitted()
        // A built library (the deep track, a dev machine) may already have loaded
        // through the env override — clear the remembered load so THIS test exercises
        // the embedded chain. On a fresh checkout no override exists and the corpus
        // suites load the committed binaries through the same embedded chain.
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
        assumeDevPlatformCommitted()
        val first = KodecLibrary.ensureLoadedEmbedded()
        val before = Files.getLastModifiedTime(Paths.get(first), LinkOption.NOFOLLOW_LINKS)
        val second = KodecLibrary.ensureLoadedEmbedded()
        val after = Files.getLastModifiedTime(Paths.get(second), LinkOption.NOFOLLOW_LINKS)
        assertEquals(first, second, "the same content-addressed cache path")
        assertEquals(before, after, "no re-extraction on the second load (the mtime is untouched)")
    }

    @Test
    fun aTamperedCacheIsReExtractedExactlyOnce() {
        assumeDevPlatformCommitted()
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
        assumeDevPlatformCommitted()
        // Assert OUR materialization output (not whichever path loaded first): the
        // manifest's entry is the dev platform's own committed binary.
        val manifest = KodecLibrary.parseManifest(manifestText())
        val resource = "/org/graphiks/kodec/native/${platform.os}/${platform.arch}/${platform.fileName}"
        val bytes = KodecLibrary::class.java.getResourceAsStream(resource)!!.readBytes()
        val loaded = KodecLibrary.materializeVerified(
            bytes,
            requireNotNull(manifest.singleOrNull { it.resourcePath == resource }) {
                "the manifest lacks the dev platform entry"
            }.sha256,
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
            else -> {
                Assume.assumeTrue(
                    "SKIP: the dev platform ${platform.os}/${platform.arch} is not darwin — " +
                        "the self-consistent wrong-arch pair this test pins is the macos " +
                        "arm64/x64 pair, committed only there",
                    false,
                )
                return
            }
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


    // ── B3: the manifest parser's 20-shape table (a parser, not a scraper) ──

    private data class Shape(val name: String, val json: String, val expect: String, val entries: Int = 0)

    private fun realManifest(): String =
        KodecLibrary::class.java.getResourceAsStream("/org/graphiks/kodec/native/manifest.json")!!
            .readBytes().decodeToString()

    @Test
    fun theManifestParserHandlesTheTwentyShapes() {
        // S14's resource uses the escaped-slash spelling of the same path.
        val escapedResource = "{\"platforms\": [{\"platform\": \"x\", \"resource\": \"\\/org\\/graphiks\\/kodec\\/native\\/macos\\/arm64\\/libkodec.dylib\", \"sha256\": \"${"a".repeat(64)}\", \"bytes\": 1}]}"
        val row = { r: String, s: String ->
            "{\"platform\": \"p\", \"resource\": \"$r\", \"sha256\": \"$s\", \"bytes\": 1}"
        }
        val shapes = listOf(
            // (name, json, expect: "accept" | "refuse", entries when accepted)
            Shape("S1 the real manifest", realManifest(), "accept", 5),
            Shape("S2 BOM prefix", "\uFEFF" + realManifest(), "refuse"),
            Shape("S3 truncated inside a digest", realManifest().replaceRange(realManifest().length - 40, realManifest().length, ""), "refuse"),
            Shape("S4 truncated right after [", "{\"platforms\": [", "refuse"),
            Shape("S5 platforms as a string", "{\"platforms\": \"nope\"}", "refuse"),
            Shape("S6 platforms as an object", "{\"platforms\": {\"a\": 1}}", "refuse"),
            Shape("S7 a numeric sha256", "{\"platforms\": [" + row("/x/y", "12345") + "]}", "refuse"),
            Shape("S8 a numeric resource", "{\"platforms\": [{\"platform\": \"p\", \"resource\": 12345, \"sha256\": \"${"a".repeat(64)}\", \"bytes\": 1}]}", "refuse"),
            Shape("S9 a double comma", "{\"schema\": 1,, \"platforms\": []}", "refuse"),
            Shape("S10 trailing garbage", realManifest() + " garbage", "refuse"),
            Shape("S11 a comment prefix", "// comment\n" + realManifest(), "refuse"),
            Shape("S12 valid keys reordered", realManifest().reorderJsonKeys(), "accept", 5),
            Shape("S13 a 63-hex digest", "{\"platforms\": [" + row("/x", "a".repeat(63)) + "]}", "refuse"),
            Shape("S14 escaped slashes", escapedResource + "", "accept", 1),
            Shape("S15 duplicate rows", "{\"platforms\": [" + row("/x", "a".repeat(64)) + ", " + row("/x", "b".repeat(64)) + "]}", "refuse"),
            Shape("S16 a root array", "[1, 2]", "refuse"),
            Shape("S17 an empty object", "{}", "refuse"),
            Shape("S18 a nested look-alike", "{\"meta\": {\"platform\": \"p\", \"resource\": \"/r\", \"sha256\": \"${"c".repeat(64)}\", \"bytes\": 1}, \"platforms\": [" + row("/real", "d".repeat(64)) + "]}", "accept", 1),
            Shape("S19 upper-case hex", "{\"platforms\": [" + row("/x", "A".repeat(64)) + "]}", "refuse"),
            Shape("S20 a string in the array", "{\"platforms\": [\"just a string\"]}", "refuse"),
        )
        for (shape in shapes) {
            when (shape.expect) {
                "accept" -> {
                    val entries = KodecLibrary.parseManifest(shape.json)
                    assertEquals(shape.entries, entries.size, "${shape.name}: accepted with the right entry count")
                }
                else -> {
                    val thrown = assertFailsWith<IllegalStateException> { KodecLibrary.parseManifest(shape.json) }
                    assertTrue(
                        "manifest" in thrown.message!!,
                        "${shape.name}: the refusal names the manifest: ${thrown.message}",
                    )
                }
            }
        }
    }

    /** S12's helper: reorder each manifest row's keys (still valid JSON, a parser
     *  accepts it; the T3 scraper refused it). */
    private fun String.reorderJsonKeys(): String {
        val platformsStart = indexOf("\"platforms\": [")
        val head = substring(0, platformsStart)
        val tail = substring(platformsStart)
        return head + tail.replace(
            Regex("\\{\"platform\": (\"[a-z0-9-]+\"), \"resource\": (\"[^\"]+\"), \"sha256\": (\"[0-9a-f]+\"), \"bytes\": (\\d+)}"),
            "{\"bytes\": $4, \"sha256\": $3, \"platform\": $1, \"resource\": $2}",
        )
    }

    @Test
    fun aResourceRootRenameIsLoudFromTheLoaderRead() {
        // The LOADER's own read, THROUGH the real root: this read resolves today, and a
        // renamed or moved root breaks it first (the mutation proof in the report).
        val real = KodecLibrary.readResource(KodecLibrary.RESOURCE_ROOT + "/manifest.json")
        assertTrue("\"platforms\"" in real, "the real root serves the manifest")
        // And a miss inside the root is loud: the exact missing path + the root + the override.
        val thrown = assertFailsWith<IllegalStateException> {
            KodecLibrary.readResource(KodecLibrary.RESOURCE_ROOT + "/renamed-root/libkodec.dylib")
        }
        val message = thrown.message!!
        assertTrue(
            KodecLibrary.RESOURCE_ROOT + "/renamed-root/libkodec.dylib" in message,
            "the message names the exact missing path: $message",
        )
        assertTrue(KodecLibrary.RESOURCE_ROOT in message, "the message names the resource root")
        assertTrue("KODEC_NATIVE_LIB" in message, "the message names the override")
    }

    /** M8: a cache whose content never matches its content address refuses after the
     *  single clean retry — the still-broken arm of the pinned semantic. */
    @Test
    fun aCacheWhoseContentCannotMatchRefusesActionably() {
        assumeDevPlatformCommitted()
        val resource = "/org/graphiks/kodec/native/${platform.os}/${platform.arch}/${platform.fileName}"
        val manifest = KodecLibrary.parseManifest(manifestText())
        val sha = requireNotNull(manifest.singleOrNull { it.resourcePath == resource }) {
            "the manifest lacks the dev platform entry"
        }.sha256
        val wrongBytes = ByteArray(128) { 0x77 } // nothing like the committed binary
        // Cold path: a warm cache would be reused as-is (it already holds the right
        // bytes — the correct fast-path behaviour). Delete it so the write happens.
        val cacheDir = Paths.get(System.getProperty("java.io.tmpdir"), "kodec-native", sha)
        if (Files.exists(cacheDir)) {
            Files.walk(cacheDir).sorted(java.util.Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
        val thrown = assertFailsWith<IllegalStateException> {
            KodecLibrary.materializeVerified(wrongBytes, sha)
        }
        assertTrue(
            "failed its SHA-256 verification" in thrown.message!! && "re-extraction" in thrown.message!!,
            "the refusal names the verification and the retry: ${thrown.message}",
        )
    }

    @Test
    fun anOverrideThatIsNotAFileFailsActionably() {
        val thrown = assertFailsWith<IllegalStateException> {
            KodecLibrary.loadOnce(override = "/nonexistent/kodec-native/libkodec.dylib")
        }
        assertTrue("KODEC_NATIVE_LIB" in thrown.message!!, "the message names the override: ${thrown.message}")
    }

    // ── strict JSON: the escape and number shapes (the grammar is strict JSON) ──

    @Test
    fun theParserRefusesTheMalformedEscapeShapesAtTheirOffset() {
        // The RE-REVIEW 2 P1 shapes: `"\u00e` and `"\uZZZZ"` leaked a raw
        // NumberFormatException (no offset) and `"\u+041"` was ACCEPTED as 'A' by the
        // sign-tolerant `toInt(16)`. All three refuse now at the escape's offset —
        // through the JSON layer as a SyntaxError, through the loader as the manifest
        // refusal — and the valid four-hex form still decodes.
        val broken = listOf(
            "short \\u00e" to "\\u00e",
            "non-hex \\uZZZZ" to "\\uZZZZ",
            "signed \\u+041 (accepted before)" to "\\u+041",
        )
        for ((name, escape) in broken) {
            val document = "{\"platform\": \"$escape\"}"
            val syntax = assertFailsWith<KodecLibrary.Json.SyntaxError> {
                KodecLibrary.Json.parse(document)
            }
            assertEquals(
                document.indexOf('\\'),
                syntax.offset,
                "$name: the error carries the escape's offset: ${syntax.message}",
            )
            assertTrue(
                "hex digits" in syntax.message!! || "unterminated" in syntax.message!!,
                "$name: the error names the escape: ${syntax.message}",
            )
            val manifest = "{\"platforms\": [{\"platform\": \"$escape\", \"resource\": \"/r\", " +
                "\"sha256\": \"${"a".repeat(64)}\", \"bytes\": 1}]}"
            val refused = assertFailsWith<IllegalStateException> { KodecLibrary.parseManifest(manifest) }
            assertTrue(
                "manifest" in refused.message!! && "not valid JSON" in refused.message!!,
                "$name: the manifest refusal wraps the JSON refusal: ${refused.message}",
            )
            println("strict \\uXXXX: $name -> refused at offset ${syntax.offset} (${syntax.message})")
        }
        // A document ending mid-escape refuses too (the substring never runs past the end).
        val truncated = assertFailsWith<KodecLibrary.Json.SyntaxError> {
            KodecLibrary.Json.parse("{\"platform\": \"\\u00")
        }
        assertTrue("unterminated" in truncated.message!!, "ends mid-escape: ${truncated.message}")
        println("strict \\uXXXX: truncated \\u00 at end of text -> refused (${truncated.message})")
        // The flip's other side: the valid form still decodes.
        val decoded = KodecLibrary.parseManifest(
            "{\"platforms\": [{\"platform\": \"\\u0070\", \"resource\": \"/r\", " +
                "\"sha256\": \"${"a".repeat(64)}\", \"bytes\": 1}]}",
        )
        assertEquals("p", decoded.single().platform, "a valid \\uXXXX escape still decodes (\\u0070 -> p)")
        println("strict \\uXXXX: valid \\u0070 -> decoded to 'p', manifest accepted")
    }

    @Test
    fun theParserRefusesTheNonJsonNumberShapesAtTheirOffset() {
        // The RE-REVIEW 2 P2 shapes: `+1`, `01`, `1d`, `.5`, `1.`, `NaN`, `Infinity` all
        // parsed through `toLongOrNull`/`toDoubleOrNull`. The manifest's grammar is
        // strict JSON: each refuses at the token's offset — through the JSON layer as a
        // SyntaxError, through the loader as the manifest refusal.
        val nonNumbers = listOf("+1", "01", "1d", ".5", "1.", "NaN", "Infinity")
        for (token in nonNumbers) {
            val manifest = "{\"platforms\": [{\"platform\": \"p\", \"resource\": \"/r\", " +
                "\"sha256\": \"${"a".repeat(64)}\", \"bytes\": $token}]}"
            val refused = assertFailsWith<IllegalStateException> { KodecLibrary.parseManifest(manifest) }
            val message = refused.message!!
            assertTrue(
                "manifest" in message && "invalid JSON number" in message,
                "$token: the manifest refusal names the grammar violation: $message",
            )
            val document = "{\"bytes\": $token}"
            val syntax = assertFailsWith<KodecLibrary.Json.SyntaxError> {
                KodecLibrary.Json.parse(document)
            }
            assertEquals(
                document.indexOf(token),
                syntax.offset,
                "$token: the error carries the token's offset: ${syntax.message}",
            )
            println("strict number: $token -> refused at offset ${syntax.offset} (${syntax.message})")
        }
        // The flip's other side: valid JSON numbers still parse.
        for (value in listOf("0", "-0", "1329792", "-1", "1.5", "1e10", "-1.25e-3")) {
            val parsed = KodecLibrary.Json.parse("{\"bytes\": $value}")
            assertTrue(parsed != null, "$value: a valid JSON number still parses")
            println("strict number: $value -> parsed")
        }
    }

    /** M6: the repair's clean-slate delete is guarded — a tampered cache file in a
     *  READ-ONLY directory refuses with the wrapped, actionable loader error (what was
     *  attempted, the path, the permission state, both escape hatches), never a raw
     *  AccessDeniedException. */
    @Test
    fun aTamperedCacheInAReadOnlyDirectoryRefusesActionably() {
        val sha = "de".repeat(32) // a synthetic cache address, never a manifest entry
        val cacheDir = Paths.get(System.getProperty("java.io.tmpdir"), "kodec-native", sha)
        Files.createDirectories(cacheDir)
        val posix = try {
            Files.getPosixFilePermissions(cacheDir)
        } catch (_: UnsupportedOperationException) {
            null
        } catch (_: java.nio.file.FileSystemException) {
            null
        }
        Assume.assumeTrue(
            "SKIP: no POSIX permission view on this filesystem — the read-only shape " +
                "cannot be staged here",
            posix != null,
        )
        val cache = cacheDir.resolve(platform.fileName)
        Files.write(cache, ByteArray(64) { 0x5A }) // the tampered copy: wrong bytes at the address
        try {
            val readOnly = posix!!.toMutableSet().apply { remove(PosixFilePermission.OWNER_WRITE) }
            Files.setPosixFilePermissions(cacheDir, readOnly) // the directory goes read-only
            val thrown = assertFailsWith<IllegalStateException> {
                KodecLibrary.materializeVerified(ByteArray(64) { 0x11 }, sha)
            }
            val message = thrown.message!!
            println("M6 read-only tamper -> ${thrown::class.simpleName}: $message")
            assertTrue(cache.toString() in message, "the refusal names the cache path: $message")
            assertTrue(
                "could not be deleted" in message && "read-only" in message,
                "the refusal names the attempt and the permission state: $message",
            )
            assertTrue("KODEC_NATIVE_LIB" in message, "the refusal names the override hatch: $message")
            assertTrue("-Djava.io.tmpdir" in message, "the refusal names the tmpdir hatch: $message")
            var denied: Throwable? = thrown.cause
            while (denied != null && denied !is java.nio.file.AccessDeniedException) denied = denied.cause
            assertTrue(
                denied != null,
                "the cause chain carries the AccessDeniedException (wrapped, not raw): $message",
            )
        } finally {
            // Restore writability or nothing below can be deleted.
            Files.setPosixFilePermissions(cacheDir, posix!!.toMutableSet() + PosixFilePermission.OWNER_WRITE)
            Files.walk(cacheDir).sorted(java.util.Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}
