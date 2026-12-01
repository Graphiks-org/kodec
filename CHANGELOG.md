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

### Removed
- The template's app starter

### Built with
- Kotlin 2.4.20, Gradle 9.6.1, kotlinx-io 0.9.3
