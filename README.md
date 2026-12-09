# kodec

[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.20-purple?logo=kotlin)](https://kotlinlang.org)
[![Gradle](https://img.shields.io/badge/Gradle-9.6.1-blue?logo=gradle)](https://gradle.org)
[![Java](https://img.shields.io/badge/Java-25-red?logo=openjdk)](https://openjdk.org)
[![CI/CD](https://img.shields.io/badge/CI%2FCD-GitHub%20Actions-blue?logo=github-actions)](https://github.com/Graphiks-org/kodec/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Contributing](https://img.shields.io/badge/Contributing-guide-purple)](CONTRIBUTING.md)
[![Project: Planning](https://img.shields.io/badge/Status-Planning-blue)](https://github.com)

---

**kodec** is an image codec library for Kotlin Multiplatform: it reads, inspects and writes images. It supports the PNG, JPEG, WebP, GIF, BMP, ICO and WBMP formats. The library lives in the `:kodec` Gradle module, built with Kotlin 2.4.20 on a JDK 25 toolchain, and exposes kotlinx-io as an API dependency. Snapshot builds are published to Maven Local (and to the project's snapshot repository by CI); the API is not stable yet.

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
  `libkodec` — the developer/CI override the Gradle wiring sets when a build
  exists) or, by default, the embedded jar resource: the binary for the running
  platform is SHA-256-verified against the embedded manifest **and** a sidecar,
  materialized into a content-addressed cache, and loaded. The generated
  bindings resolve symbols lazily through `SymbolLookup.loaderLookup()`, so
  `System.load` must precede the first call — `KodecSession.open()` is the gate.
- **Session** — `KodecSession` is one confined arena per native decoder:
  chunked pushes, ICC profile, frames, planes, configure/scale/crop, the
  streaming RGBA and raw-plane reads, with statuses mapped exactly like the
  corpus harness (`map_open`/`map_decode`).
- **Replayed through the binding** — the frozen decode corpus: **4179 cases,
  0 failures, 346 skipped** (342 BGRA Kotlin-layer rows + 3 spec-§2
  non-goals — the three to-sRGB colour conversions; APNG decoded through
  the frame surface since the K3 round and the four-component CMYK/YCCK
  JPEG since the K1 round — + 1 Kotlin-route id whose row the native
  session refuses by design), **2655** goldens compared byte-for-byte,
  **589** Success decodes
  with the full row count pinned; the allocation-fault matrix replays through
  the `libkodec_fault` test variant (see `kodec-native/README.md`), ten
  scenarios across the exhausted-from-k model. The deep CI track runs both and
  fails on any labelled skip.

---

## 🖼️ The public decoding API (v0.1, JVM)

The first public Kotlin API over the native engine: `ImageDecoder.probe` /
`decode` / `open`, `ImageDecodeSession` with row streaming, partial renders
of truncated or corrupt input (`IncompletePolicy.ACCEPT_PARTIAL`, truthful
decoded-row counts), EXIF orientation honoring, animated WebP and animated
PNG frames (any read order, the raw rect pixels on the canvas) and exact
target sizing — per engine, exactly as the
codecs behave: JPEG downscales by its native n/8 fractions and cuts the
target out of the scaled output; WebP scales aspect-exact targets and
center-cuts anything else at native resolution, while animated WebP never
scales; PNG never scales and center-cuts. Formats: **PNG, JPEG, WebP** decode through the native engine;
**GIF, BMP, ICO, WBMP** decode through the pure-Kotlin engines (routing
table below). **PNG, JPEG and WebP also encode** through the native
encoders — see [Encoding](#️-encoding) below; GIF, BMP, ICO and WBMP are
decode-only.

```kotlin
// One-shot decode from bytes (RGBA_8888; incomplete input throws by default).
val image: Image = ImageDecoder.decode(bytes)

// From any kotlinx-io RawSource — kodec never closes your source — with an
// exact target size.
val scaled = ImageDecoder.decode(source, DecodeOptions(outputSize = ImageSize(320, 240)))

// Headers only: stops at JPEG's SOS and PNG's first IDAT, before end of
// stream (WebP is a whole-file format and reads to EOF; an animated PNG
// reads to EOF too, whatever its chunk layout — once the headers name more
// than one frame the frame table is end-of-stream-gated, so the probe drains
// the complete source like WebP, and the second spec layout, all-fdAT
// frames, withholds even the headers until then).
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
the native adapter is `internal`. Native access requires a JVM that allows
restricted native access (`--enable-native-access=ALL-UNNAMED`, wired by the
Gradle test tasks). The jar embeds the five `libkodec` binaries (§6.10) and
loads the right one automatically: SHA-256-verified against the embedded
manifest, materialized into a content-addressed cache
(`<tmpdir>/kodec-native/<sha256>/`), then loaded — no local build needed. The
`KODEC_NATIVE_LIB` environment variable remains the developer/CI override
(it wins when set). CI replays the frozen
corpus through this public path: **4179 cases, 0 failures, 345 labelled
skips**, 2656 golden comparisons byte-for-byte.

---

## ✍️ Encoding

PNG, JPEG and WebP encode through the native engine (`canEncode` is `true`
exactly for those three; GIF, BMP, ICO and WBMP are decode-only). Every
request is validated in pure Kotlin first — the format capability, the
options-class pairing, the option ranges — then encoded by one native
session per encode:

```kotlin
// One-shot encode with the §6.5 defaults (PNG: compressionLevel 6 + the
// ADAPTIVE filter; JPEG: quality 90, S420, baseline, composite-over-black;
// WebP: lossy at quality 80).
val png: ByteArray = ImageEncoder.encode(image, ImageFormat.PNG)

// Per-format options — each format takes its own options class (a
// mismatched class is INVALID_OPTIONS):
val jpg: ByteArray = ImageEncoder.encode(image, ImageFormat.JPEG,
    EncodeOptions.Jpeg(quality = 90, chromaSubsampling = ChromaSubsampling.S420,
        progressive = false, alpha = JpegAlpha.COMPOSITE_ON_BLACK))
val lossless = ImageEncoder.encode(image, ImageFormat.WEBP,
    EncodeOptions.Webp(lossless = true))

// Stream to a caller-owned sink: kodec writes, then flushes, and never
// closes the sink; sink errors propagate unwrapped.
ImageEncoder.encode(image, ImageFormat.PNG, sink, EncodeOptions.Png(compressionLevel = 9))
```

Rules (design §6.5): an out-of-range value or a wrong options class throws
`ImageEncodingException(INVALID_OPTIONS)` before any encode work (PNG
`compressionLevel` 0..9; JPEG `quality` 0..100; WebP `quality` 0..100); a
format without an encoder throws `UNSUPPORTED_FORMAT`; an image that cannot
be encoded as requested throws `UNSUPPORTED_INPUT` — a JPEG encode of an
alpha-bearing image under `JpegAlpha.REFUSE` or dimensions past the
encoder's guard. The encoder's sticky out-of-memory latch throws
`OUT_OF_MEMORY` (with an `OutOfMemoryError` cause — re-encoding may
succeed), and an unexpected internal condition throws `INTERNAL`. The
image's pixels are pushed to the session
as-is: straight (`UNPREMULTIPLIED`) alpha is the assumed semantics, a
`PREMULTIPLIED` image should be converted by the caller first, and an
`OPAQUE` image encodes without an alpha channel. Encodes are deterministic
per platform (§6.6 #10).

Colour profiles (§6.6 #12): `ColorProfile.Icc` bytes are embedded as-is (PNG
iCCP under kodec's own profile name, JPEG APP2 markers, WebP ICCP chunk);
`ColorProfile.Srgb` uses the format's native signalling (a PNG sRGB chunk; a
plain JFIF JPEG; nothing for WebP — the container has no sRGB chunk);
`ColorProfile.Untagged` writes no profile at all. kodec never infers a
profile.

### 🎨 Compiling your own profile: `IccProfile`

When you need an embedded profile for a space kodec doesn't hardcode,
`IccProfile.forSpace` compiles one in pure Kotlin (commonMain, no third-party
bytes) — a minimal, deterministic ICC v2 matrix/TRC display profile ready for
`ColorProfile.Icc`:

```kotlin
// The three pinned constants: sRGB and Display P3 share the standard
// piecewise sRGB response; Adobe RGB 98 uses its exact 563/256 gamma.
val srgb: ByteArray = IccProfile.srgb.bytes()
val p3: ByteArray = IccProfile.displayP3.bytes()
val adobe: ByteArray = IccProfile.adobeRgb.bytes()

// Any space: primaries + white point (CIE xy), transfer function. The
// pinned piecewise response spells all seven Parametric parameters (g..f);
// a neutral curve like this gamma needs only g.
val proPhoto = IccProfile.forSpace(
    red = Xy(0.7346, 0.2653), green = Xy(0.1596, 0.8404), blue = Xy(0.0366, 0.0001),
    whitePoint = Xy(0.3457, 0.3585),
    transfer = Parametric(g = 1.8),
)

// Attach it to an image through the public ImageBuffer (pixels are painted
// into its live backing array, row-major RGBA), then encode.
val buffer = ImageBuffer(ImageSize(64, 64), colorProfile = ColorProfile.Icc(proPhoto.bytes()))
for (y in 0 until 64) {
    for (x in 0 until 64) {
        val o = y * buffer.rowStride + x * 4
        buffer.pixels[o] = (x * 4).toByte(); buffer.pixels[o + 1] = (y * 4).toByte()
        buffer.pixels[o + 2] = 0x80.toByte(); buffer.pixels[o + 3] = 0xFF.toByte()
    }
}
val png: ByteArray = ImageEncoder.encode(buffer.toImage(), ImageFormat.PNG)
```

The gamut matrix is Bradford-adapted to the D50 PCS (the columns always sum
to the PCS illuminant), the TRC compiles as an ICC `para` tag — function
type 0 for a neutral curve like `Parametric(g = 1.8)`, function type 4 with
all seven parameters for a general response such as the piecewise sRGB one —
or as a 256-point `curv` for `Table`. Compilation is deterministic (same
description → byte-identical bytes) and refuses, naming the bound or
parameter, whatever it cannot represent truthfully: chromaticity coordinates
outside the open (0, 1), x + y > 1 (a negative z — the spectral locus itself
is accepted, where Display P3's red primary sits), NaN/infinite or
out-of-s15Fixed16-range `Parametric` parameters, g ≤ 0, tables shorter than
two samples; `Table` samples outside [0, 1] saturate into the tag's u16
range by contract. The bytes are pinned by golden files
(`test-data/icc-golden/`) and proven through littleCMS2 (the native
`icc_lcms` gate, test-only), Pillow (the manual
`scripts/icc_pillow_check.py`) and Apple ColorSync (measured in the task
report).

Encoded bytes deliberately differ from the predecessor capture (decision D7):
the predecessor wrote **"Skia"** as the iCCP profile name and embedded its
skcms-serialized sRGB profile as a blob; kodec's outputs carry no Skia trace —
the byte-level divergence and the hard gate that enforces it are documented in
[`kodec/src/jvmTest/resources/encoding-goldens/README-encoding-goldens.md`](kodec/src/jvmTest/resources/encoding-goldens/README-encoding-goldens.md)
(the pinned v0.1 encoding goldens live beside it).

---

## 📦 Publication

kodec publishes as one JVM artifact — `org.graphiks.kodec:kodec` (`1.0.0-SNAPSHOT` during incubation) — whose jar **embeds the five `libkodec` binaries** (design
§6.10: darwin-aarch64, darwin-x86-64, linux-aarch64, linux-x86-64,
win32-x86-64) plus their `manifest.json` (per-platform toolchain, flags,
SHA-256). At first use kodec resolves the running platform, verifies the
binary's SHA-256 against the manifest **and** a sidecar, materializes it into a
content-addressed cache (`<tmpdir>/kodec-native/<sha256>/`), and loads it — no
local build needed. The `KODEC_NATIVE_LIB` environment variable overrides this
with a locally built library (the developer/CI path).

Installation (Gradle, Kotlin DSL):

```kotlin
repositories {
    mavenLocal() // or the project's snapshot repository
    mavenCentral()
}
dependencies {
    implementation("org.graphiks.kodec:kodec:1.0.0-SNAPSHOT")
}
```

The JVM must allow restricted native access — on JDK 21+ add
`jvmArgs("--enable-native-access=ALL-UNNAMED")` to the application/test JVM
(older JDKs: nothing; the API is JVM-only in v0.1).

Supported platforms: macOS (arm64, x64), Linux (arm64, x64), Windows (x64).
Platform notes: the Windows DLL builds against the dynamic CRT — the
[VC++ Redistributable](https://learn.microsoft.com/en-us/cpp/windows/latest-supported-vc-redist)
is a runtime prerequisite; the Linux binaries need glibc ≥ 2.34 (Ubuntu 22.04+,
Debian 12, RHEL 9); if a host loads both an override library and the embedded
one, two copies of the same symbols coexist in the process (the first-loaded
serves the bindings — harmless for identical builds, worth knowing when
debugging).

The jar carries the licence obligations with it: `META-INF/NOTICE.md` (with
the acknowledgement this software is based in part on the work of the
Independent JPEG Group) and `META-INF/licenses/` with the full licence texts
of the four bundled libraries; the Maven publication carries the same files as
classified artifacts, and the POM lists kodec's MIT plus each library's
licence. Encoded-byte determinism is per platform (§6.6 #10): decoded pixels
must be identical across platforms, encoded bytes may differ — the encoding
goldens are therefore platform-scoped.

---

## 🧩 Formats and routing

| Format | Decode | Encode | Engine | Notes |
|---|---|---|---|---|
| PNG | ✅ | ✅ | native (libpng) | animated PNG (acTL/fcTL/fdAT) decodes through the frame surface: the header facts at the first IDAT (withheld entirely — NEED_INPUT — while the frame-0 declaration is still pending, which the spec's second layout makes legal; the determination — the frame table, or CORRUPT for a lying count — lands at end of stream), the fcTL frame table, an animation's frame settling at end of stream, every frame's raw rect pixels (the compositor is the consumer's job); an interlaced animation refuses `UNSUPPORTED_FEATURE` |
| JPEG | ✅ | ✅ | native (libjpeg) | n/8 native scaling |
| WebP | ✅ | ✅ | native (libwebp) | animated frames on one canvas |
| GIF | ✅ | — | pure Kotlin | whole-file-at-open (D6: the frame table and the NETSCAPE loop are only known at the trailer); every frame composites onto one canvas, readable in any order |
| BMP | ✅ | — | pure Kotlin | |
| ICO | ✅ | — | pure Kotlin | frame order = largest area first (the SkCodec-compatible policy); an entry whose payload is an embedded **PNG** image decodes through the same native PNG route a top-level PNG streams through (the frame at the embedded IHDR's truth); an entry carrying an RLE-compressed DIB refuses `UNSUPPORTED_FEATURE` |
| WBMP | ✅ | — | pure Kotlin | WAP-237 polarity: bit set = white, bit clear = black, MSB first |

Encoding: **PNG, JPEG and WebP** are encodable (`canEncode` is `true`,
[Encoding](#️-encoding) below); **GIF, BMP, ICO and WBMP** are decode-only
(`canEncode` is `false`). The routing is by
magic sniff at [ImageDecoder.open]/[probe]; the pure-Kotlin formats
consume the complete source at open (they are whole-input engines) and
serve rows through the same `SessionDriver` surface the native session
uses. GIF frame **durations** flow to the public session — the parsed GCE
delays surface in `FrameInfo.duration` (engine → SPI → public), so an
animation player built on kodec plays GIFs at their real delays; the
native-routed animated PNG carries the same public shapes (the fcTL table
maps to `duration`/`disposal`/`blend` directly). The pure-Kotlin engines'
own per-frame metadata beyond the duration (`disposal`/`blend`) stays
`NONE`/`SOURCE` for now — the values are parsed engine-side and the axis
is a small SPI addition queued after this plan. Animation repetition
counts come from the NETSCAPE block for GIF (loop `N` → `N` additional
plays, current-Skia parity) and from the acTL for PNG (`num_plays` is the
TOTAL play count per the APNG spec, and the public value is EXTRA loop
iterations: 0 → infinite, N → N−1 — the WebP sibling's semantics).

## 📐 The resampler (pure-Kotlin formats, public contract)

The pure-Kotlin formats reach exact target sizes and regions through a
fixed-point box resampler — the same public contract as the native path:

- **Scale selection** mirrors libjpeg's discipline: the candidate scales are
  the fractions N/8 (N = 8..1); the chosen fraction is the one whose output
  most closely CONTAINS the requested target (least scaled excess, ties prefer
  the finer scale). No engine upscales — a larger target clamps to the encoded
  size (the identity stays 1/1). A target smaller than the 1/8 output is still
  exact: the 1/8 scale is delivered and cropped, never refused.
- **The filter** is a separable box in eighth-of-pixel units: the output pixel
  `x` covers the source window `[x·8, (x+1)·8)`; the source pixel `p` covers
  `[p·N, (p+1)·N)` — all integers, so every overlap weight is exact and each
  axis sums to 8 (64 for the 2-D filter). Two exact passes: a horizontal sum
  (no division), then one vertical division by 64 — a single, truncating
  rounding for the whole filter. Edge windows drop their out-of-image part;
  the alpha divisor is the in-image coverage.
- **Alpha** is box-averaged (the coverage); the colors are averaged
  alpha-weighted (premultiplied space) `C = Σ(c·a·w)/Σ(a·w)` — GIF's binary
  transparency therefore yields the opaque pixels' color at the coverage alpha
  (a 3/4-opaque box → alpha 191), never an invented intermediate tint.
- **Composition** = scale → centered cut to the exact target → the user crop
  (target coordinates; without a target a crop is an encoded-space rect).

## 🌈 Experimental raw YUV planes (JPEG)

`ImageDecodeSession.readRawPlanes(frame = 0): YuvPlanes?` — opt-in with
`@OptIn(ExperimentalKodecApi::class)` — returns the JPEG's raw 8-bit Y/U/V
planes INSTEAD of the RGBA rows, or `null` for every non-JPEG image.
The planes cover the whole encoded image: `DecodeOptions.outputSize`, `crop`
and `pixelFormat` do not apply. Each plane is `rows` lines of `stride` bytes;
the meaningful bytes of a line are its width prefix (the `stride − width`
trailing bytes of every row, when the width is not a multiple of 8, are the
codec's written block padding — deterministic, never pixel data).

libjpeg does not mix the two delivery modes on one decode: the planes require
a frame whose rows were never read, and afterwards the RGBA reads of that
frame refuse — both directions throw `IllegalArgumentException`, enforced
deterministically in kodec (the native layer would silently re-decode).

```kotlin
@OptIn(ExperimentalKodecApi::class)
val planes = session.readRawPlanes(0) ?: return   // non-JPEG: null
// planes.y: ByteArray, planes.strideY: Int — index line r at r * strideY
```

---

## 🤝 Contributing

Contributions are welcome! See the [Contributing Guide](CONTRIBUTING.md).
