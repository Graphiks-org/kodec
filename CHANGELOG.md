# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

---

## [Unreleased]

### Added
- Repository foundation: `:kodec` module (JVM, JDK 25, kotlinx-io as an API dependency), convention plugins, CI
- Native core `libkodec`: C ABI `kodec.h` without JNI, corpus harness over 4,168 decode observations
- Native streaming: push/pull session with chunk-independent delivery (info readiness per format: JPEG/PNG early, WebP at EOF), feeding-mode invariants over the whole corpus (whole / 1-byte / 64 KiB / seeded random chunks) and a truncation sweep at every recorded and synthesized prefix

### Removed
- The template's app starter

### Built with
- Kotlin 2.4.20, Gradle 9.6.1, kotlinx-io 0.9.3
