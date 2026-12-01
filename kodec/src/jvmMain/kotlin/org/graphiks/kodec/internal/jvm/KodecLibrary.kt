package org.graphiks.kodec.internal.jvm

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Loads `libkodec` — the native core built from `kodec-native/` — into the process,
 * exactly once, before the first generated `kdc_*` call.
 *
 * The generated bindings resolve every symbol through [java.lang.foreign.SymbolLookup.loaderLookup],
 * so the library MUST be loaded with [System.load] (or `System.loadLibrary`) from the same
 * class loader before any binding runs; a premature call fails with `NoSuchElementException`
 * and is retryable. [ensureLoaded] is the single gate for that.
 *
 * Resolution order:
 * 1. **`KODEC_NATIVE_LIB` environment variable** — absolute path of the built library
 *    (`kodec-native/build/native/libkodec.dylib` / `libkodec.so`). The developer/CI override;
 *    the Gradle wiring sets it for `jvmTest`. No SHA-256 check: the file is the operator's own
 *    build, verified by the native tests.
 * 2. **Embedded jar resource** `/org/graphiks/kodec/native/<os>/<arch>/<fileName>` verified
 *    against its `<fileName>.sha256` sidecar (the kffi-harfbuzz pattern: resource → SHA-256 →
 *    materialize to a temp dir → `System.load`). The resource is not committed yet — Task 5's
 *    publishing wiring adds the per-platform binaries; until then resolution (2) is dormant
 *    and only (1) can succeed.
 *
 * Load failures are not cached: a failed [ensureLoaded] may be retried (matching kffi's loader
 * semantics), while a successful load is remembered for the process lifetime.
 */
internal object KodecLibrary {

    /** Environment variable pointing at the built `libkodec` (absolute path). */
    const val LIB_ENV_VAR: String = "KODEC_NATIVE_LIB"

    /** Classpath root of the embedded per-platform binaries. */
    const val RESOURCE_ROOT: String = "/org/graphiks/kodec/native"

    /** The platform the JVM runs on, normalized for resource lookup. */
    internal data class Platform(
        val os: String,
        val arch: String,
        val fileName: String,
    ) {
        val resourcePath: String get() = "$RESOURCE_ROOT/$os/$arch/$fileName"

        internal companion object {
            fun detect(): Platform {
                val os = when {
                    System.getProperty("os.name").startsWith("Mac", ignoreCase = true) -> "macos"
                    System.getProperty("os.name").startsWith("Linux", ignoreCase = true) -> "linux"
                    System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> "windows"
                    else -> System.getProperty("os.name").lowercase()
                }
                val arch = when (System.getProperty("os.arch").lowercase()) {
                    "amd64", "x86_64" -> "x64"
                    "aarch64", "arm64" -> "arm64"
                    else -> System.getProperty("os.arch").lowercase()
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
     * embedded resource (and its sidecar) are on the classpath. Does not load anything.
     */
    fun isAvailable(): Boolean {
        val override = System.getenv(LIB_ENV_VAR)
        if (override != null) return Files.isRegularFile(Path.of(override))
        val main = KodecLibrary::class.java.getResourceAsStream(platform.resourcePath)
        val sidecar = KodecLibrary::class.java.getResourceAsStream(platform.resourcePath + ".sha256")
        return main != null && sidecar != null
    }

    /**
     * Loads the library on first use and returns the absolute path it was loaded from.
     * Thread-safe and idempotent: subsequent calls return the same path without re-loading.
     *
     * @throws IllegalStateException when the library cannot be located, or the located file
     *   fails its SHA-256 verification — the message names the env var and/or resource path.
     * @throws UnsatisfiedLinkError wrapping the original [LinkageError] when [System.load]
     *   rejects the file; the message carries the attempted path and the platform.
     */
    fun ensureLoaded(): String {
        loadedPath?.let { return it }
        return synchronized(lock) {
            loadedPath ?: loadOnce().also { loadedPath = it }
        }
    }

    private fun loadOnce(): String {
        val override = System.getenv(LIB_ENV_VAR)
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

    private fun loadFile(path: Path): String {
        val absolute = path.toAbsolutePath().toString()
        try {
            System.load(absolute)
        } catch (error: LinkageError) {
            throw UnsatisfiedLinkError(
                "Failed to load libkodec at '$absolute' " +
                    "(${platform.os}/${platform.arch}): ${error.message}",
            ).initCause(error) as UnsatisfiedLinkError
        }
        return absolute
    }

    private fun loadEmbedded(): String {
        val resource = platform.resourcePath
        val bytes = KodecLibrary::class.java.getResourceAsStream(resource)?.use { it.readBytes() }
            ?: throw IllegalStateException(
                "libkodec could not be located for ${platform.os}/${platform.arch}: the embedded " +
                    "resource '$resource' is not on the classpath. Either set $LIB_ENV_VAR to the " +
                    "absolute path of the built library (python3 kodec-native/tools/prepare_native.py " +
                    "--build), or embed the per-platform binary and its .sha256 sidecar in the jar.",
            )
        val expected = KodecLibrary::class.java.getResourceAsStream("$resource.sha256")
            ?.use { stream -> String(stream.readBytes()).trim() }
            ?: throw IllegalStateException(
                "The embedded libkodec resource '$resource' has no .sha256 sidecar to verify " +
                    "against; refusing to load an unchecked binary.",
            )
        val actual = bytes.sha256Hex()
        if (actual != expected) {
            throw IllegalStateException(
                "The embedded libkodec resource '$resource' failed its SHA-256 verification: " +
                    "expected $expected, got $actual.",
            )
        }
        return loadFile(materialize(bytes))
    }

    private fun materialize(bytes: ByteArray): Path {
        val dir = Files.createTempDirectory("libkodec-")
        val path = dir.resolve(platform.fileName)
        Files.write(path, bytes)
        path.toFile().deleteOnExit()
        return path
    }

    private fun ByteArray.sha256Hex(): String =
        MessageDigest.getInstance("SHA-256").digest(this)
            .joinToString(separator = "") { byte -> "%02x".format(byte) }
}
