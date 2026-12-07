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
 *    developer/CI override; the Gradle wiring sets it for `jvmTest` when the built library
 *    exists (the deep track builds it first). No SHA-256 check: the file is the operator's
 *    own build, verified by the native tests.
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

            fun detect(
                osName: String = System.getProperty("os.name"),
                osArch: String = System.getProperty("os.arch"),
            ): Platform {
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

    /** The platform the JVM runs on; lazy so an unsupported host fails at first use
     *  with its actionable message, not at class initialisation. */
    val platform: Platform by lazy { Platform.detect() }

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

    /** TEST-ONLY: clears the remembered load (where a built library exists, the env
     *  override loads the build-tree library through the corpus suites before the
     *  embedded tests run; on a fresh checkout the committed binaries load first).
     *  Never call from product code. */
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
        manifest: List<ManifestEntry>,
        sidecar: String,
    ): String {
        val manifestEntry = manifest.singleOrNull { it.resourcePath == resource }
            ?: throw IllegalStateException(
                "The embedded manifest has no (single) entry for '$resource' — the jar's native " +
                    "resources and manifest.json are out of sync; refusing to load.",
            )
        val actual = bytes.sha256Hex()
        if (actual != manifestEntry.sha256) {
            throw IllegalStateException(
                "The embedded libkodec resource '$resource' does not match its manifest.json " +
                    "SHA-256: expected ${manifestEntry.sha256}, got $actual. Refusing to load.",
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

    /** One committed binary's manifest row. */
    internal data class ManifestEntry(
        val platform: String,
        val resourcePath: String,
        val sha256: String,
        val bytes: Long,
    )

    private fun manifestRefuse(why: String): Nothing = throw IllegalStateException(
        "The embedded native manifest is unusable ($why). Refusing to load an " +
            "unverifiable binary.",
    )

    /**
     * The manifest's rows, parsed by the real recursive-descent JSON parser
     * ([Json]) — the manifest's grammar is STRICT JSON: objects, arrays,
     * strings with the full escape set (`\uXXXX` carrying exactly four hex
     * digits — a short or non-hex escape is a syntax error at the escape's
     * offset, never a stray `NumberFormatException`), numbers in the JSON
     * grammar only (no leading `+`, no leading zeros, no bare `.5`, no
     * `NaN`/`Infinity`), literals; trailing content after the document is
     * refused with its offset. The schema pass refuses anything unlike a
     * manifest: a non-object root, no platforms array, a non-object entry, a
     * missing/mis-typed field, a sha256 that is not 64 lower-case hex, duplicate
     * rows, zero entries. Every refusal names what and where.
     *
     * The parser's grammar is STRICT JSON for numbers and the escape set; it is
     * deliberately LENIENT in three ways that all fail closed (an unusable table
     * can only make a load refuse, never make an unverifiable binary load):
     * raw control characters inside strings are accepted, non-JSON whitespace
     * forms are treated as whitespace, and duplicate object keys parse with the
     * later key winning. Nesting is depth-unbounded (the manifest nests two
     * levels).
     */
    internal fun parseManifest(text: String): List<ManifestEntry> {
        val root = try {
            Json.parse(text)
        } catch (error: Json.SyntaxError) {
            manifestRefuse("not valid JSON (${error.message})")
        } ?: manifestRefuse("the document is empty")
        val rootObject = root as? Map<*, *> ?: manifestRefuse("the root is not a JSON object")
        val platforms = rootObject["platforms"] as? List<*>
            ?: manifestRefuse("no \"platforms\" array at the root")
        val entries = mutableListOf<ManifestEntry>()
        val seenResources = mutableSetOf<String>()
        platforms.forEachIndexed { index, element ->
            val entry = element as? Map<*, *>
                ?: manifestRefuse("platforms[$index] is not a JSON object")
            fun field(name: String): Any? = entry[name]
                ?: manifestRefuse("platforms[$index] carries no \"$name\"")
            val platform = field("platform") as? String
                ?: manifestRefuse("platforms[$index].platform is not a string")
            val resource = field("resource") as? String
                ?: manifestRefuse("platforms[$index].resource is not a string")
            val sha256 = field("sha256") as? String
                ?: manifestRefuse("platforms[$index].sha256 is not a string")
            val bytes = when (val raw = field("bytes")) {
                is Long -> raw
                is Int -> raw.toLong()
                is Double -> if (raw == raw.toLong().toDouble()) raw.toLong()
                    else manifestRefuse("platforms[$index].bytes is not an integer")
                else -> manifestRefuse("platforms[$index].bytes is not a number")
            }
            if (!Regex("[0-9a-f]{64}").matches(sha256)) {
                manifestRefuse(
                    "platforms[$index] ($platform): sha256 must be 64 lower-case hex, " +
                        "got \"$sha256\"",
                )
            }
            if (!seenResources.add(resource)) {
                manifestRefuse("duplicate resource row for $resource")
            }
            entries.add(ManifestEntry(platform, resource, sha256, bytes))
        }
        if (entries.isEmpty()) manifestRefuse("zero usable platform entries")
        return entries
    }

    /** A real recursive-descent JSON parser: objects, arrays, strings (the full
     *  escape set, `\uXXXX` included — exactly four hex digits or a syntax error
     *  at the escape's offset), numbers in the STRICT JSON grammar (leading
     *  `+`, leading zeros, bare fractions and the `NaN`/`Infinity` words are
     *  errors), literals; strict trailing content. Every syntax failure carries
     *  its offset. */
    internal object Json {
        class SyntaxError(val offset: Int, why: String) : IllegalStateException("at offset $offset: $why")

        /** Strict JSON number: `-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?`. */
        private val jsonNumber = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

        fun parse(text: String): Any? {
            val parser = Parser(text)
            val value = parser.value()
            parser.expectEnd()
            return value
        }

        private class Parser(private val text: String) {
            var pos = 0
                private set

            fun expectEnd() {
                skipWhitespace()
                if (pos != text.length) throw SyntaxError(pos, "trailing content after the document")
            }

            fun value(): Any? {
                skipWhitespace()
                if (pos >= text.length) throw SyntaxError(pos, "unexpected end of input")
                return when (text[pos]) {
                    '{' -> parseObject()
                    '[' -> parseArray()
                    '"' -> parseString()
                    else -> parseLiteralOrNumber()
                }
            }

            private fun skipWhitespace() {
                while (pos < text.length && text[pos].isWhitespace()) pos++
            }

            private fun expect(c: Char) {
                skipWhitespace()
                if (pos >= text.length) throw SyntaxError(pos, "unexpected end of input, expected '$c'")
                if (text[pos] != c) throw SyntaxError(pos, "expected '$c', found '${text[pos]}'")
                pos++
            }

            private fun parseObject(): Map<String, Any?> {
                expect('{')
                val map = mutableMapOf<String, Any?>()
                skipWhitespace()
                if (pos < text.length && text[pos] == '}') { pos++; return map }
                while (true) {
                    skipWhitespace()
                    val key = parseString()
                    expect(':')
                    map[key] = value()
                    skipWhitespace()
                    when {
                        pos < text.length && text[pos] == ',' -> pos++
                        pos < text.length && text[pos] == '}' -> { pos++; return map }
                        else -> throw SyntaxError(pos, "expected ',' or '}'")
                    }
                }
            }

            private fun parseArray(): MutableList<Any?> {
                expect('[')
                val list = mutableListOf<Any?>()
                skipWhitespace()
                if (pos < text.length && text[pos] == ']') { pos++; return list }
                while (true) {
                    list.add(value())
                    skipWhitespace()
                    when {
                        pos < text.length && text[pos] == ',' -> pos++
                        pos < text.length && text[pos] == ']' -> { pos++; return list }
                        else -> throw SyntaxError(pos, "expected ',' or ']'")
                    }
                }
            }

            private fun parseString(): String {
                expect('"')
                val builder = StringBuilder()
                while (pos < text.length) {
                    when (val c = text[pos]) {
                        '"' -> { pos++; return builder.toString() }
                        '\\' -> {
                            if (pos + 1 >= text.length) throw SyntaxError(pos, "unterminated escape")
                            when (val escape = text[pos + 1]) {
                                '"' -> builder.append('"')
                                '\\' -> builder.append('\\')
                                '/' -> builder.append('/')
                                'b' -> builder.append('\b')
                                'f' -> builder.append('\u000C')
                                'n' -> builder.append('\n')
                                'r' -> builder.append('\r')
                                't' -> builder.append('\t')
                                'u' -> {
                                    // Strict JSON: exactly four hex digits, else a syntax
                                    // error at the escape's offset (never a stray
                                    // NumberFormatException, never a sign-tolerant decode).
                                    if (pos + 6 > text.length) {
                                        throw SyntaxError(pos, "unterminated \\uXXXX escape (four hex digits required)")
                                    }
                                    val hex = text.substring(pos + 2, pos + 6)
                                    if (hex.any { c -> c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F' }) {
                                        throw SyntaxError(pos, "\\uXXXX must carry four hex digits, found \"$hex\"")
                                    }
                                    builder.append(hex.toInt(16).toChar())
                                    pos += 4
                                }
                                else -> throw SyntaxError(pos, "unknown escape")
                            }
                            pos += 2
                        }
                        else -> {
                            builder.append(c)
                            pos++
                        }
                    }
                }
                throw SyntaxError(pos, "unterminated string")
            }

            private fun parseLiteralOrNumber(): Any? {
                val start = pos
                while (pos < text.length && !text[pos].isWhitespace() && text[pos] !in ",]}") pos++
                val token = text.substring(start, pos)
                if (token.isEmpty()) throw SyntaxError(start, "expected a value")
                return when (token) {
                    "true" -> true
                    "false" -> false
                    "null" -> null
                    else -> {
                        // The manifest's grammar is strict JSON: a number is
                        // `-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?` — a leading
                        // `+`, a leading zero (`01`), a bare fraction (`.5`, `1.`), a
                        // stray suffix (`1d`) or the `NaN`/`Infinity` words are syntax
                        // errors at the token's offset, not values.
                        if (!jsonNumber.matches(token)) {
                            throw SyntaxError(start, "invalid JSON number '$token'")
                        }
                        token.toLongOrNull()
                            ?: token.toDoubleOrNull()
                            ?: throw SyntaxError(start, "invalid JSON number '$token'")
                    }
                }
            }
        }
    }

    /**
     * The content-addressed cache: `<tmpdir>/kodec-native/<sha256>/<fileName>`. A cached
     * copy whose SHA-256 still matches is reused untouched (no re-extraction); a tampered
     * copy is deleted and re-extracted exactly once; a still-broken cache refuses
     * actionably (the pinned semantic: refuse-and-retry-once — the resource itself is
     * manifest-verified above, so a persistent mismatch means a broken jar, not a stale
     * cache). The unwritable-directory refusal is reachable: `java.io.tmpdir` pointing at
     * a read-only or hardened-sandbox location fails `createDirectories` on both attempts
     * and surfaces the actionable message naming the cache path (the
     * `KODEC_NATIVE_LIB` override or `-Djava.io.tmpdir=<writable>` remains the escape
     * hatch — this message names both). The repair's clean-slate delete is guarded too: a
     * tampered cache file in a READ-ONLY directory cannot even be deleted, and that
     * refusal is wrapped actionably — what was attempted (the delete for re-extraction),
     * the path, the permission state, both escape hatches — never a raw
     * [java.nio.file.AccessDeniedException].
     */
    internal fun materializeVerified(bytes: ByteArray, sha256: String): Path {
        val cache = cacheRoot.resolve(sha256).resolve(platform.fileName)
        if (Files.isRegularFile(cache) && cache.readBytes().sha256Hex() == sha256) return cache
        try {
            materialize(bytes, cache)
        } catch (first: Exception) {
            // Retry exactly once from a clean slate; the delete itself may be refused
            // (a tampered file in a read-only directory) — wrapped, never raw.
            try {
                Files.deleteIfExists(cache)
            } catch (cleanup: Exception) {
                cleanup.addSuppressed(first)
                throw IllegalStateException(
                    "The tampered libkodec cache file at '$cache' could not be deleted " +
                        "for re-extraction (the cache directory appears read-only): " +
                        "${cleanup.message}. Repair the cache manually, or set " +
                        "$LIB_ENV_VAR or move -Djava.io.tmpdir to a writable location.",
                    cleanup,
                )
            }
            try {
                materialize(bytes, cache)
            } catch (second: Exception) {
                second.addSuppressed(first)
                throw IllegalStateException(
                    "The materialized libkodec cache at '$cache' could not be written or " +
                        "repaired after one re-extraction: ${second.message}. If the cache " +
                        "directory is not writable, set $LIB_ENV_VAR or move " +
                        "-Djava.io.tmpdir to a writable location.",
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

    /** Stages the bytes, sets the exec bit, moves atomically into the cache path. */
    private fun materialize(bytes: ByteArray, cache: Path) {
        Files.createDirectories(cache.parent)
        val staging = Files.createTempFile(cache.parent, ".materialize-", ".tmp")
        try {
            Files.write(staging, bytes)
            makeExecutable(staging)
            Files.move(staging, cache, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(staging) // a failed move must not leak its staging file
        }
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
