package org.graphiks.kodec.internal.jvm

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import kotlin.io.path.readBytes

/**
 * Loads `libkodec` — the native core built from `kodec-native/` — into the process,
 * exactly once, before the first generated `kdc_*` call.
 *
 * The generated bindings resolve every symbol through [java.lang.foreign.SymbolLookup.loaderLookup],
 * so the library MUST be loaded with [System.load] (or `System.loadLibrary`) from the same
 * class loader before any binding runs; a premature call fails with `NoSuchElementException`
 * and is retryable. [ensureLoaded] is the single gate for that.
 *
 * Resolution order (the loading contract):
 * 1. **`KODEC_NATIVE_LIB` environment variable** — absolute path of a locally built library
 *    (`kodec-native/build/native/libkodec.dylib` / `libkodec.so` / `kodec.dll`). The
 *    developer/CI override; the Gradle wiring sets it for `jvmTest`. No SHA-256 check: the
 *    file is the operator's own build, verified by the native tests.
 * 2. **The embedded jar resource** (the default when the override is absent) —
 *    `/org/graphiks/kodec/native/<os>/<arch>/<fileName>`, one of the five committed §6.10
 *    binaries. The bytes are verified TWICE before use: against the platform's
 *    `manifest.json` entry and against the `<fileName>.sha256` sidecar (two sources, one
 *    truth — either disagreement refuses the load). The verified bytes materialize into a
 *    content-addressed cache (`<tmpdir>/kodec-native/<sha256>/<fileName>`): a cached copy
    *    whose SHA-256 still matches is reused as-is; a tampered copy is deleted and
 *    re-extracted exactly once; a still-broken cache refuses actionably. On POSIX the
 *    materialized file carries the owner-execute bit (Windows needs none). [System.load]
 *    then loads the absolute cache path; a [LinkageError] there is reported with the
 *    platform and the architecture-mismatch guidance.
 *
 * Load failures are not cached: a failed [ensureLoaded] may be retried (matching kffi's loader
 * semantics), while a successful load is remembered for the process lifetime.
 * [ensureLoadedEmbedded] is the forced-embedded variant (the tests and the publishing path):
 * it skips resolution (1) so the embedded chain is exercised even where the override is set.
 */
internal object KodecLibrary {

    /** Environment variable pointing at the built `libkodec` (absolute path). */
    const val LIB_ENV_VAR: String = "KODEC_NATIVE_LIB"

    /** Classpath root of the embedded per-platform binaries and their manifest. */
    const val RESOURCE_ROOT: String = "/org/graphiks/kodec/native"

    /** The cache root of the materialized binaries (content-addressed by SHA-256). */
    private val cacheRoot: Path = Path.of(System.getProperty("java.io.tmpdir"), "kodec-native")

    /** The platform the JVM runs on, normalized for resource lookup. */
    internal data class Platform(
        val os: String,
        val arch: String,
        val fileName: String,
    ) {
        val resourcePath: String get() = "$RESOURCE_ROOT/$os/$arch/$fileName"

        internal companion object {
            private val supported: String =
                "supported platforms: macos/arm64, macos/x64, linux/arm64, linux/x64, windows/x64"

            fun detect(osName: String = System.getProperty("os.name"), osArch: String = System.getProperty("os.arch")): Platform {
                val os = when {
                    osName.startsWith("Mac", ignoreCase = true) -> "macos"
                    osName.startsWith("Linux", ignoreCase = true) -> "linux"
                    osName.startsWith("Windows", ignoreCase = true) -> "windows"
                    else -> throw IllegalStateException(
                        "kodec has no native library for os.name='$osName'. $supported.",
                    )
                }
                val arch = when (osArch.lowercase()) {
                    "amd64", "x86_64" -> "x64"
                    "aarch64", "arm64" -> "arm64"
                    else -> throw IllegalStateException(
                        "kodec has no native library for os.arch='$osArch' on $os. $supported.",
                    )
                }
                if (os == "windows" && arch != "x64") {
                    // The shipped set is windows/x64 only (design §6.10): a Windows
                    // ARM64 build exists nowhere to embed.
                    throw IllegalStateException(
                        "kodec has no native library for windows/$arch. $supported.",
                    )
                }
                val fileName = when (os) {
                    "macos" -> "libkodec.dylib"
                    "linux" -> "libkodec.so"
                    else -> "kodec.dll"
                }
                return Platform(os, arch, fileName)
            }
        }
    }

    val platform: Platform = Platform.detect()

    @Volatile
    private var loadedPath: String? = null
    private val lock = Any()

    /**
     * True when a library can be resolved right now — the env override exists on disk, or the
     * embedded resource, its sidecar and its manifest entry are on the classpath. Does not
     * load anything.
     */
    fun isAvailable(): Boolean {
        val override = System.getenv(LIB_ENV_VAR)
        if (override != null) return Files.isRegularFile(Path.of(override))
        val resource = KodecLibrary::class.java.getResourceAsStream(platform.resourcePath)
        val sidecar = KodecLibrary::class.java.getResourceAsStream(platform.resourcePath + ".sha256")
        val manifest = KodecLibrary::class.java.getResourceAsStream("$RESOURCE_ROOT/manifest.json")
        return resource != null && sidecar != null && manifest != null
    }

    /**
     * Loads the library on first use and returns the absolute path it was loaded from.
     * Thread-safe and idempotent: subsequent calls return the same path without re-loading.
     *
     * @throws IllegalStateException when the library cannot be located, the manifest or the
     *   sidecar is missing or corrupt, the embedded bytes fail their SHA-256 verification,
     *   or the materialized cache cannot be repaired after one re-extraction — every message
     *   names the env var and/or the exact resource path.
     * @throws UnsatisfiedLinkError wrapping the original [LinkageError] when [System.load]
     *   rejects the file; the message carries the attempted path, the platform and the
     *   architecture-mismatch guidance.
     */
    fun ensureLoaded(): String {
        loadedPath?.let { return it }
        return synchronized(lock) {
            loadedPath ?: loadOnce().also { loadedPath = it }
        }
    }

    /** The forced-embedded chain: skips the env override so the embedded path is exercised
     *  even where the override is set (the tests, the publishing path). Same cache + same
     *  idempotence as [ensureLoaded]. */
    fun ensureLoadedEmbedded(): String {
        loadedPath?.let { return it }
        return synchronized(lock) {
            loadedPath ?: loadEmbedded().also { loadedPath = it }
        }
    }

    /** TEST-ONLY: clears the remembered load (jvmTest's env override loads the build-tree
     *  library through the corpus suites before the embedded tests run). Never call from
     *  product code. */
    internal fun resetLoadedPathForTests() {
        synchronized(lock) { loadedPath = null }
    }

    private fun loadOnce(): String = loadOnce(System.getenv(LIB_ENV_VAR))

    internal fun loadOnce(override: String?): String {
        if (override != null) {
            val path = Path.of(override)
            if (!Files.isRegularFile(path)) {
                throw IllegalStateException(
                    "$LIB_ENV_VAR points at '$override', which is not a file. Build the native " +
                        "core first: python3 kodec-native/tools/prepare_native.py --build",
                )
            }
            return loadFile(path)
        }
        return loadEmbedded()
    }

    internal fun loadFile(path: Path): String {
        val absolute = path.toAbsolutePath().toString()
        try {
            System.load(absolute)
        } catch (error: LinkageError) {
            throw UnsatisfiedLinkError(
                "Failed to load libkodec at '$absolute' for ${platform.os}/${platform.arch}: " +
                    "${error.message}. If the file was built for another architecture, the " +
                    "platform's own binary is what kodec embeds — set $LIB_ENV_VAR only to a " +
                    "library matching ${platform.os}/${platform.arch}.",
            ).initCause(error) as UnsatisfiedLinkError
        }
        return absolute
    }

    private fun loadEmbedded(): String {
        val resource = platform.resourcePath
        val bytes = KodecLibrary::class.java.getResourceAsStream(resource)?.use { it.readBytes() }
            ?: throw IllegalStateException(
                "The embedded native resource '$resource' is not on the classpath (the resource " +
                    "root is '$RESOURCE_ROOT'). Either the jar was built without the native " +
                    "binaries, or the resource root moved — set $LIB_ENV_VAR to the absolute " +
                    "path of a built library to continue.",
            )
        val sidecar = readResource("$resource.sha256").trim()
        val manifest = parseManifest(readResource("$RESOURCE_ROOT/manifest.json"))
        val trusted = verifyEmbedded(resource, bytes, manifest, sidecar)
        return loadFile(materializeVerified(bytes, trusted))
    }

    /** The double-source verification: the bytes must match the manifest entry AND the
     *  sidecar (two sources, one truth — either disagreement refuses, naming which source
     *  disagreed). Returns the trusted SHA-256 (the cache address). */
    internal fun verifyEmbedded(
        resource: String,
        bytes: ByteArray,
        manifest: Map<String, String>,
        sidecar: String,
    ): String {
        val manifestEntry = manifest[resource]
            ?: throw IllegalStateException(
                "The embedded manifest has no entry for '$resource' — the jar's native " +
                    "resources and manifest.json are out of sync; refusing to load.",
            )
        val actual = bytes.sha256Hex()
        if (actual != manifestEntry) {
            throw IllegalStateException(
                "The embedded libkodec resource '$resource' does not match its manifest.json " +
                    "SHA-256: expected $manifestEntry, got $actual. Refusing to load.",
            )
        }
        if (actual != sidecar) {
            throw IllegalStateException(
                "The embedded libkodec resource '$resource' does not match its .sha256 sidecar: " +
                    "expected $sidecar, got $actual. Refusing to load.",
            )
        }
        return actual
    }

    /** Reads an embedded resource; a miss names the full path and the resource root, so a
     *  renamed or moved root is loud at the exact missing path. */
    internal fun readResource(name: String): String {
        val stream = KodecLibrary::class.java.getResourceAsStream(name)
            ?: throw IllegalStateException(
                "The embedded native resource '$name' is not on the classpath (the resource " +
                    "root is '$RESOURCE_ROOT'). Either the jar was built without the native " +
                    "binaries, or the resource root moved — set $LIB_ENV_VAR to the absolute " +
                    "path of a built library to continue.",
            )
        return stream.use { String(it.readBytes(), Charsets.UTF_8) }
    }

    /**
     * The manifest's resource-path → SHA-256 table. A structurally broken manifest (not
     * JSON, no platforms array, zero usable entries) is refused with the offending state —
     * never silently treated as empty.
     */
    internal fun parseManifest(text: String): Map<String, String> {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{") || !trimmed.contains("\"platforms\"")) {
            throw IllegalStateException(
                "The embedded native manifest is not valid JSON (expected an object with a " +
                    "\"platforms\" array, found \"${trimmed.take(60)}\"). " +
                    "Refusing to load an unverifiable binary.",
            )
        }
        val row = Regex(
            "\\{\\s*\"platform\":\\s*\"[a-z0-9-]+\",\\s*\"resource\":\\s*\"([^\"]+)\",\\s*" +
                "\"sha256\":\\s*\"([0-9a-f]{64})\"",
        )
        val entries = row.findAll(trimmed).associate { it.groupValues[1] to it.groupValues[2] }
        if (entries.isEmpty()) {
            throw IllegalStateException(
                "The embedded native manifest parsed to zero usable platform entries — " +
                    "refusing to load an unverifiable binary.",
            )
        }
        return entries
    }

    /**
     * The content-addressed cache: `<tmpdir>/kodec-native/<sha256>/<fileName>`. A cached
     * copy whose SHA-256 still matches is reused untouched (no re-extraction); a tampered
     * copy is deleted and re-extracted exactly once; a still-broken cache refuses
     * actionably (the pinned semantic: refuse-and-retry-once — the resource itself is
     * manifest-verified above, so a persistent mismatch means a broken jar, not a stale
     * cache). The unwritable-directory refusal is reachable: `java.io.tmpdir` pointing at
     * a read-only or hardened-sandbox location fails `createDirectories` on both attempts
     * and surfaces the actionable message (name the cache path; the override remains the
     * escape hatch).
     */
    internal fun materializeVerified(bytes: ByteArray, sha256: String): Path {
        val cache = cacheRoot.resolve(sha256).resolve(platform.fileName)
        if (Files.isRegularFile(cache) && cache.readBytes().sha256Hex() == sha256) return cache
        try {
            Files.createDirectories(cache.parent)
            val staging = Files.createTempFile(cache.parent, ".materialize-", ".tmp")
            Files.write(staging, bytes)
            makeExecutable(staging)
            Files.move(staging, cache, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (first: Exception) {
            // Retry exactly once from a clean slate.
            Files.deleteIfExists(cache)
            try {
                Files.createDirectories(cache.parent)
                val staging = Files.createTempFile(cache.parent, ".materialize-", ".tmp")
                Files.write(staging, bytes)
                makeExecutable(staging)
                Files.move(staging, cache, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (second: Exception) {
                second.addSuppressed(first)
                throw IllegalStateException(
                    "The materialized libkodec cache at '$cache' could not be written or " +
                        "repaired after one re-extraction: ${second.message}",
                    second,
                )
            }
        }
        val cached = cache.readBytes().sha256Hex()
        if (cached != sha256) {
            Files.deleteIfExists(cache)
            throw IllegalStateException(
                "The materialized libkodec cache at '$cache' failed its SHA-256 verification " +
                    "after one clean re-extraction: expected $sha256, got $cached. The cache " +
                    "directory may be corrupted or hostile.",
            )
        }
        return cache
    }

    /** The owner-execute bit on POSIX (Windows needs none and has no POSIX view). */
    private fun makeExecutable(path: Path) {
        try {
            val permissions = Files.getPosixFilePermissions(path)
            permissions.add(PosixFilePermission.OWNER_EXECUTE)
            Files.setPosixFilePermissions(path, permissions)
        } catch (_: UnsupportedOperationException) {
            // Not a POSIX filesystem (Windows): the loader needs no exec bit there.
        }
    }

    private fun ByteArray.sha256Hex(): String =
        MessageDigest.getInstance("SHA-256").digest(this)
            .joinToString(separator = "") { byte -> "%02x".format(byte) }
}
