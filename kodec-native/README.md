# kodec-native

`libkodec` is the native core of kodec: a shared library exposing a pure C ABI
(`include/kodec.h`, no JNI) over pinned libpng, libjpeg-turbo, libwebp and zlib
sources. Everything builds offline from the revisions locked in
`dependencies.lock.json`.

## Build and test

| Gradle task | Equivalent | What it does |
| --- | --- | --- |
| `./gradlew :kodec:prepareNative` | `python3 kodec-native/tools/prepare_native.py --fetch` | Verifies the lock, then fetches the pinned dependency sources (only step with network access). |
| `./gradlew :kodec:buildNative` | `python3 kodec-native/tools/prepare_native.py --build` | Verifies the lock again and builds `libkodec` offline. |
| `./gradlew :kodec:nativeTest` | `ctest --test-dir kodec-native/build/native --output-on-failure` | Runs the CTest suite against the built library. |

`prepare_native.py --build --sanitizers` rebuilds the same tree with
AddressSanitizer and UndefinedBehaviorSanitizer enabled.

`./gradlew :kodec:check` needs the native dependencies prepared first:
run `./gradlew :kodec:prepareNative` before it (CI runs the two tasks in
that order).

## Layout

| Path | Content |
| --- | --- |
| `include/kodec.h` | The public C ABI: the twelve exported entry points, stable input/output structs, no JNI. |
| `include/codec_backend.h` | The internal C++ seam between the API layer and the codec backends (with `include/srgb_profile.h`). |
| `src/` | `kodec_api.cpp` (ABI implementation) and the PNG, JPEG and WebP backends over a shared `codec_backend.cpp`. |
| `cmake/` and `config/` | Build recipes (`Dependencies.cmake`, `SourceManifest.cmake`) and locked configuration (`pnglibconf.h`, export allowlist), all hashed in `dependencies.lock.json`. |
| `tests/` | The CTest executables. |
| `tools/` | Python tooling: lock verification and builds (`prepare_native.py`), corpus extraction (`extract_corpus.py`), SHA-256 inventory (`inventory.py`), Python version contract (`python_contract.py`). |

## Tests

Three CTest tests:

- `kodec_api` — exercises the C ABI end to end (session lifetime, open and
  decode) against `test-data` images.
- `malformed_input` — replays truncated and corrupted inputs at the backend
  layer; every failure must be a clean rejected status, never a crash.
- `corpus_decode` — replays the 4,168 decode observations of `test-data`
  (built first by the `corpus_extract` fixture): each case runs twice, and
  statuses and pixel bytes are compared between the two passes and against
  the recorded golden files.

`corpus_decode` proves byte-exact regression against the predecessor
implementation: 0 failures, with 347 rows skipped by design — 342 BGRA rows
whose swizzle belongs to the Kotlin layer (`toPixelFormat`; the C contract
produces RGBA only) plus the 5 known engine capability divergences (the
spec §2 non-goals: APNG, CMYK, sRGB conversion).

## The lock rule

Any modification of `CMakeLists.txt`, `cmake/` or `config/` requires
recomputing the matching `config_sha256` entries of
`dependencies.lock.json`. The build refuses to run otherwise:
`prepare_native.py` verifies those hashes at configure time and fails closed.

The decode corpus under `../test-data` is an as-is import with a recorded
provenance — see `test-data/PROVENANCE.md` — and the third-party license
notices of the pinned dependencies are preserved under `LICENSES/`.
