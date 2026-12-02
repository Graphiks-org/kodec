# kodec

[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.20-purple?logo=kotlin)](https://kotlinlang.org)
[![Gradle](https://img.shields.io/badge/Gradle-9.6.1-blue?logo=gradle)](https://gradle.org)
[![Java](https://img.shields.io/badge/Java-25-red?logo=openjdk)](https://openjdk.org)
[![CI/CD](https://img.shields.io/badge/CI%2FCD-GitHub%20Actions-blue?logo=github-actions)](https://github.com/Graphiks-org/kodec/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Contributing](https://img.shields.io/badge/Contributing-guide-purple)](CONTRIBUTING.md)
[![Project: Planning](https://img.shields.io/badge/Status-Planning-blue)](https://github.com)

---

**kodec** is an image codec library for Kotlin Multiplatform: it reads, inspects and writes images. It supports the PNG, JPEG, WebP, GIF, BMP, ICO and WBMP formats. The library lives in the `:kodec` Gradle module, built with Kotlin 2.4.20 on a JDK 25 toolchain, and exposes kotlinx-io as an API dependency. The project is under construction: nothing is published yet and the API is not stable.

---

<!-- ==========================================
     BADGES DE STATUT DE PROJET PERSONNALISABLES
     Décommentez/copiez simplement le badge correspondant au statut actuel de votre projet.
     ========================================== -->

<!-- STATUT : EN PLANIFICATION (PLANNING) -->
<!-- [![Projet: Planning](https://img.shields.io/badge/Statut-Planning-blue)](https://github.com) -->

<!-- STATUT : INCUBATION / EN DÉVELOPPEMENT (INCUBATING) -->
<!-- [![Projet: Incubating](https://img.shields.io/badge/Statut-Incubating-orange)](https://github.com) -->

<!-- STATUT : STABLE / PRÊT PRODUCTION (STABLE) -->
<!-- [![Projet: Stable](https://img.shields.io/badge/Statut-Stable-green)](https://github.com) -->

<!-- STATUT : DEPRÉCIÉ (DEPRECATED) -->
<!-- [![Projet: Deprecated](https://img.shields.io/badge/Statut-Deprecated-red)](https://github.com) -->

<!-- STATUT : ARCHIVÉ (ARCHIVED) -->
<!-- [![Projet: Archived](https://img.shields.io/badge/Statut-Archived-lightgrey)](https://github.com) -->

## 🛠️ Development Commands

### Build the library

```bash
./gradlew :kodec:build
```

### Run the JVM tests

```bash
./gradlew :kodec:jvmTest
```

---

## 🔗 The JVM binding

The `kodec` module carries generated Java FFM bindings over the frozen C ABI
(`kodec-native/include/kodec.h`) and a thin Kotlin session wrapper on top:

- **Codegen** — [kextract](https://github.com/klang-toolkit/kextract) (pinned
  to the same revision as the ecosystem) parses `kodec.h` inside a canonical
  `linux/amd64` Docker image (`docker/kodec-codegen/`, driven by
  `scripts/gen-kodec.sh`); the regenerated Kotlin must come back byte-identical
  to the tracked sources — CI gates regeneration on the empty diff
  (`codegen-integrity` job, deep track). The generated file
  (`kodec/src/jvmMain/kotlin/org/graphiks/kodec/internal/jvm/generated/Kodec_h.kt`)
  is tracked in git and covered by the module's ABI dump.
- **Loading** — `KodecLibrary` locates the native library once per process:
  the `KODEC_NATIVE_LIB` environment variable (absolute path of the built
  `libkodec` — the developer/CI override the Gradle wiring sets) or, once the
  packaging plan commits per-platform binaries, the embedded jar resource
  verified against its SHA-256 sidecar. The generated bindings resolve symbols
  lazily through `SymbolLookup.loaderLookup()`, so `System.load` must precede
  the first call — `KodecSession.open()` is the gate.
- **Session** — `KodecSession` is one confined arena per native decoder:
  chunked pushes, ICC profile, frames, planes, configure/scale/crop, the
  streaming RGBA and raw-plane reads, with statuses mapped exactly like the
  corpus harness (`map_open`/`map_decode`).
- **Replayed through the binding** — the frozen decode corpus: **4168 cases,
  0 failures, 347 skipped** (342 BGRA Kotlin-layer rows + 5 spec-§2
  non-goals), **2645** goldens compared byte-for-byte, **580** Success decodes
  with the full row count pinned; the allocation-fault matrix replays through
  the `libkodec_fault` test variant (see `kodec-native/README.md`), ten
  scenarios across the exhausted-from-k model. The deep CI track runs both and
  fails on any labelled skip.

---

## 🖼️ The public decoding API (v0.1, JVM)

The first public Kotlin API over the native engine: `ImageDecoder.probe` /
`decode` / `open`, `ImageDecodeSession` with row streaming, partial renders
of truncated or corrupt input (`IncompletePolicy.ACCEPT_PARTIAL`, truthful
decoded-row counts), EXIF orientation honoring, animated WebP frames (any
read order, one canvas) and exact target sizing — per engine, exactly as the
codecs behave: JPEG downscales by its native n/8 fractions and cuts the
target out of the scaled output; WebP scales aspect-exact targets and
center-cuts anything else at native resolution, while animated WebP never
scales; PNG never scales and center-cuts. Formats: **PNG, JPEG, WebP** decode (GIF, BMP, ICO and WBMP
arrive with the pure-Kotlin engines; encoding is not part of this API).

```kotlin
// One-shot decode from bytes (RGBA_8888; incomplete input throws by default).
val image: Image = ImageDecoder.decode(bytes)

// From any kotlinx-io RawSource — kodec never closes your source — with an
// exact target size.
val scaled = ImageDecoder.decode(source, DecodeOptions(outputSize = ImageSize(320, 240)))

// Headers only: stops at JPEG's SOS and PNG's first IDAT, before end of
// stream (WebP is a whole-file format and reads to EOF).
val info: ImageInfo = ImageDecoder.probe(source)

// Row-by-row session with partial-input tolerance.
val session = ImageDecoder.open(source, DecodeOptions(incomplete = IncompletePolicy.ACCEPT_PARTIAL))
try {
    val buffer = ImageBuffer(session.outputSize(0))
    while (true) {
        when (val result = session.read(buffer, 0)) {
            is ReadResult.Rows -> {}           // more rows follow
            ReadResult.Complete -> break       // the frame is fully delivered
            is ReadResult.Incomplete -> break  // result.decodedRows rows rendered
        }
    }
} finally {
    session.close()
}
```

The API is JVM-only in v0.1 and pure Kotlin (`commonMain`, no JVM imports);
the native adapter is `internal`. Decoding requires a JVM that allows
restricted native access (`--enable-native-access=ALL-UNNAMED`, wired by the
Gradle test tasks) and a built `libkodec` — the `KODEC_NATIVE_LIB`
environment variable is the developer/CI override. CI replays the frozen
corpus through this public path: **4168 cases, 0 failures, 347 labelled
skips**, 2645 golden comparisons byte-for-byte.

---

## 🤝 Contributing

Contributions are welcome! See the [Contributing Guide](CONTRIBUTING.md).
