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

Five CTest tests (`corpus_extract` is the fixture that builds the flat
index the decode test replays):

- `corpus_extract` — fixture: builds `decode.tsv` and `pixels/` from the
  recorded sources under `test-data`.
- `kodec_api` — exercises the C ABI end to end (session lifetime, open and
  decode) against `test-data` images.
- `malformed_input` — replays truncated and corrupted inputs at the backend
  layer; every failure must be a clean rejected status, never a crash.
- `corpus_decode` — replays the 4,168 decode observations of `test-data`:
  each case twice in the whole-file feeding mode, then once under each
  alternative feeding mode, then the truncation sweep (see Streaming
  below). Statuses, `kdc_info` fields and pixel bytes are compared between
  the passes and the modes, and against the recorded golden files.
  0 failures, with 347 rows skipped by design — 342 BGRA rows whose
  swizzle belongs to the Kotlin layer (`toPixelFormat`; the C contract
  produces RGBA only) plus the 5 known engine capability divergences (the
  spec §2 non-goals: APNG, CMYK, sRGB conversion).
- `fault_injection` — allocation-failure injection over the `kdc_*` session
  API: every probe must come back as a clean status, never a crash.

## Streaming

`libkodec` decodes through a push/pull session, not a one-shot call: the
caller feeds bitstream bytes with `kdc_decoder_push` — any chunking, one
byte or the whole file — calls `kdc_decoder_eof` once, then pulls with
`kdc_decoder_info`, `kdc_decoder_profile`, `kdc_decoder_frame`,
`kdc_decoder_planes`, `kdc_decoder_configure`, `kdc_decoder_output_size`
and `kdc_decoder_read`. A failed open is sticky: its mapped status is
returned by every subsequent call until the decoder is freed.

Info readiness (decision D6) is per format: JPEG and PNG parse their
headers as the bytes arrive, so `kdc_decoder_info` may return
`KDC_INFO_READY` before EOF — JPEG once the headers through SOS are
parsed, PNG at the first IDAT header. WebP keeps the whole-input path
(GIF, a later plan's format, would do the same) and reports the info only
at EOF. A definitive pre-EOF header verdict (a corrupt header, an APNG
scan, an out-of-envelope dimension) is sticky and matches the
end-of-stream verdict: the same bytes decide both.

Feeding-mode invariants, enforced by `corpus_decode` over all 4,168
corpus cases: whatever the feeding mode — whole file (twice), 1 byte,
64 KiB chunks, or seeded pseudo-random chunks of 1..64 bytes (LCG, seed
42) — the open verdict, the full `kdc_info`, the decode status and the
delivered pixel bytes are identical. The delivery does not depend on the
chunking, and the skip policy does not depend on the mode (see below).

Truncation sweep: every prefix of the corpus truncation families
(`-cut-N` / `-truncate-N`, the offset is in the file names; the
offset-less `*truncated*` singles are probed as-is) and every byte offset
of three sampled complete files (one per format) must decode without a
crash, with a terminal status in {`KDC_FRAME_DONE`, `KDC_TRUNCATED`,
`KDC_CORRUPT`, `KDC_UNSUPPORTED`}, and with delivered rows — the rows
actually written into the caller's buffer, counted against the harness's
pad fill — that never decrease as the prefix grows. (The `*rows`
bookkeeping may legitimately dip where a prefix cuts through the
end-marker bytes: the corpus pins those Success/IncompleteInput
oscillations, and `*rows` follows the status; the delivery may not dip.)

Skip accounting, a contract on the frozen corpus: the skipped total is
342 BGRA rows (the Kotlin `toPixelFormat` swizzle; the C contract
produces RGBA only) plus 5 spec §2 non-goals (APNG, CMYK, sRGB
conversion) — 347, counted per case, identically under every feeding
mode. The count may only go down: a regression adds failures, never new
skips (both skip lists are closed and verified against the TSV).

## The lock rule

Any modification of `CMakeLists.txt`, `cmake/` or `config/` requires
recomputing the matching `config_sha256` entries of
`dependencies.lock.json`. The build refuses to run otherwise:
`prepare_native.py` verifies those hashes at configure time and fails closed.

The decode corpus under `../test-data` is an as-is import with a recorded
provenance — see `test-data/PROVENANCE.md` — and the third-party license
notices of the pinned dependencies are preserved under `LICENSES/`.
