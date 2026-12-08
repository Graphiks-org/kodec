# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

---

## [Unreleased]

### Added
- Repository foundation: `:kodec` module (JVM, JDK 25, kotlinx-io as an API dependency), convention plugins, CI
- Native core `libkodec`: C ABI `kodec.h` without JNI, corpus harness over 4,168 decode observations
- Native streaming: push/pull session with chunk-independent delivery (info readiness per format: JPEG/PNG early, WebP at EOF) and rows served before EOF from the live decode for the streaming formats (spec §6.2: JPEG baseline, PNG; WebP one-shot at EOF); the ICC profile as pre-EOF stream metadata; feeding-mode invariants over the whole corpus (whole / 1-byte / 64 KiB / seeded random chunks, first-READY offsets and pre-EOF info compared across modes) and a truncation sweep at every recorded and synthesized prefix (with a delivery-completeness guard at the full cut)
- Native scaling and crop in the session: JPEG n/8 and WebP exact-fit scaling, lossless-JPEG scaling refused at configure, output-space region crop, `KDC_LIMIT` raised by the engines' open-time dimension guards
- Allocation-fault matrix over the session API (operator-new tier plus libc tier): every probe returns a clean status, recovers in place, and converges byte-identically; CI verifies no leaks per native test binary with `leaks -atExit`
- Generated JVM bindings over the frozen `kodec.h`: [kextract](https://github.com/klang-toolkit/kextract) pinned to the ecosystem revision, run inside a canonical linux/amd64 Docker image; regeneration is byte-stable (CI gates on the empty diff) and the output is tracked in git with the module's ABI dump
- JVM session wrapper: `KodecLibrary` (native library located once per process — `KODEC_NATIVE_LIB` override for dev/CI, embedded-jar path dormant until the packaging plan) and `KodecSession` (one confined arena per decoder, chunked pushes, ICC profile, frames/planes, configure/scale/crop, streaming RGBA and raw-plane reads, statuses mapped exactly like the corpus harness)
- Corpus replay through the JVM binding: all 4,168 cases, 0 failures, 347 labelled skips (342 BGRA Kotlin-layer rows + 5 spec-§2 non-goals), 2,645 goldens compared byte-for-byte, 580 Success decodes with the full row count pinned
- Allocation-fault matrix through the JVM binding: the `libkodec_fault` test-only variant (five `kdc_fault_*` hooks, own export allowlists, `kodec.h` untouched) replayed in ten scenarios — exact OutOfMemory mapping, coherent session state, still-armed retries, byte-identical recovery — in a dedicated Gradle test JVM
- CI: codegen byte-stability gate on the canonical platform and a deep-track skip policy (the corpus and fault-matrix suites must run, never silently skip)
- Public Kotlin decoding API v0.1 (JVM target, pure Kotlin in commonMain): `ImageDecoder` probe/decode/open and `ImageDecodeSession` row streaming over the native engine — values for sizes, rects, frames and ICC/EXIF metadata; pixel formats and transforms; exact target sizing through the engines' native scaling (JPEG n/8 fractions + centered output-space cut, WebP aspect-exact scaling, PNG/animated WebP center-cut at native resolution); partial renders of truncated or corrupt input (`IncompletePolicy.ACCEPT_PARTIAL` with truthful decoded-row counts); EXIF orientation honoring; animated WebP frames read in any order on a single canvas
- Corpus replay through the public API: all 4,168 cases with the same accounting gates as the binding replay (342 BGRA open-only rows + 5 spec-§2 non-goals labelled skips), 2,645 golden comparisons byte-for-byte, and the allocation-fault matrix's error surfacing probed through the public adapter (`ImageDecodingException` with `OUT_OF_MEMORY` under both incomplete policies)
- Pure-Kotlin decoders for GIF, BMP, ICO and WBMP (`commonMain`, integer-only, no JVM imports): the D6 frame discipline (single canvas, any order, replay from the nearest independent frame), GIF's NETSCAPE transparency and repetition with current-Skia parity, ICO per-entry DIB-true geometry (directory lies refused or followed truthfully), decode-the-prefix partial truth — surfaced through the public API by magic routing (`ImageFormat.canDecode` now `true` for all seven formats)
- Fixed-point resampler for the pure-Kotlin formats: exact target sizes and regions under the public contract (the N/8 selection mirror, the separable integer box filter with one truncating rounding, premultiplied alpha-coverage averaging, scale → centered cut → user-crop composition)
- Experimental raw YUV planes for JPEG (`readRawPlanes`, `@ExperimentalKodecApi`): the whole-image 8-bit Y/U/V planes with the codec's strides instead of RGBA rows, null for non-JPEG, the no-mixing rule enforced deterministically
- Public capture-oracle replay for the Kotlin-engine routes: the frozen capture's GIF frames (byte/SHA goldens), BMP rows byte-exact, WBMP synthesized round trips, with the documented deltas and rulings labelled in place (PNG-in-ICO entries deferred to a later plan; the GIF repetition Skia-parity ruling landed; one predecessor sha-only row)
- Public encoding API for PNG, JPEG and WebP (`ImageEncoder` facade: `canEncode`, `defaultOptions`, `encode` to a `ByteArray` or to a caller-owned kotlinx.io sink — written, flushed, never closed): per-format options (PNG compression level/filter, JPEG quality/chroma subsampling/progressive/alpha policy, WebP lossless/quality) with §6.5 defaults, pure-Kotlin validation (capability, options-class pairing, ranges) before any native work, and `ImageEncodingException` carrying `INVALID_OPTIONS`/`UNSUPPORTED_FORMAT`/`UNSUPPORTED_INPUT`/`OUT_OF_MEMORY`/`INTERNAL` (`ImageFormat.canEncode` is now `true` for PNG/JPEG/WebP; GIF/BMP/ICO/WBMP stay decode-only)
- Native encoders in `libkodec` (the `kodec.h` amendment is additive): PNG (zlib level + row filter), JPEG (quality/chroma subsampling/progressive/composite-over-black or refuse alpha) and WebP (lossless/quality) behind one bounded-staging session per encode, with sticky out-of-memory/refusal latches and a permanent allocation-fault sweep over every encoder shape (never a signal, never an escaped exception, never an internal status)
- Encoding goldens and the D7 hard gate: the v0.1 encoded outputs pinned by SHA-256 once, and the gate proves kodec's outputs carry no predecessor trace — the byte-level divergence from the capture's real predecessor streams (the "Skia" iCCP name and the skcms-serialized sRGB blob vs kodec's own profile name and native sRGB signalling) is documented in the goldens README, and the real predecessor streams run as negative fixtures
- GIF frame durations flow to the public session: the engine's parsed GCE delays surface in `FrameInfo.duration` (values only — the SPI gained `frameDuration`, the public shape is unchanged)
- Fixed: the WBMP multi-byte dimensions now read MOST-significant group first per the spec (SkWbmpCodec parity) — every real WBMP with a side ≥ 128 previously decoded as garbage (mandrill.wbmp 512×512 read 4×4)
- Fixed: multi-entry ICO frame order is LARGEST-area first (the SkCodec-compatible policy) — frame 0 was the first, usually 16×16, directory entry
- Known limitation of the engine-routed formats: per-frame animation metadata (`FrameInfo.disposal`/`blend`/`requiredFrame`) is not exposed yet — `disposal` is `NONE`, `blend` is `SOURCE`; the GIF `duration` now flows (the GCE delays) and the remaining axis is a small SPI addition queued after this plan

- Five-platform publication: the `libkodec` binaries (darwin-aarch64, darwin-x86-64, linux-aarch64, linux-x86-64, win32-x86-64 — MSVC builds the vendored recipes) are tracked in git with a machine-checkable provenance manifest (toolchain, flags, SHA-256, the CI run), the JVM loader resolves the running platform from the jar (SHA-256 verified against the manifest and a sidecar, materialized into a content-addressed cache, `KODEC_NATIVE_LIB` overrides for development), the publication POM carries kodec's MIT plus the four bundled libraries' licences and `META-INF/NOTICE.md` + `META-INF/licenses/` ride inside the jar (with the IJG acknowledgement), Dokka is wired, and the whole publication is proven end-to-end by a virgin consumer project resolving the artifact from Maven Local and decoding/encoding without any local build

### Removed
- The template's app starter

### Built with
- Kotlin 2.4.20, Gradle 9.6.1, kotlinx-io 0.9.3
