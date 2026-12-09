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
AddressSanitizer and UndefinedBehaviorSanitizer enabled. On Linux the ctest
suite then also runs with LeakSanitizer explicitly on
(`ASAN_OPTIONS=detect_leaks=1:exitcode=23`, wired per test in
`CMakeLists.txt`): a green sanitizer run is a leak audit over the whole
suite — the corpus replay and the fault-matrix probes included. A leaking
probe fails the run (LeakSanitizer reports and exits 23 — the exitcode is
part of the gate: it lifts every fatal sanitizer report off the runtime's
default exit 1 (GCC 13.3) into one distinct code — 23 = a sanitizer report
fired; which class fired is read from the report header, never the exit
code).
Apple clang's ASan runtime refuses leak
detection on macOS outright — "AddressSanitizer: detect_leaks is not
supported on this platform" (measured on Apple clang 21.0.0, arm64 and
x86_64) — so the darwin sanitizer variant audits memory errors and UB only;
CI's real leak audit is the `linux-x86-64-lsan` entry of
`.github/workflows/native-matrix.yml` (it replaced the vacuous `leaks
-atExit` gate, which reported no leaks regardless of the binary on the
macos-26 runner).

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

Seven CTest tests (`corpus_extract` is the fixture that builds the flat
index the decode test replays):

- `corpus_extract` — fixture: builds `decode.tsv` and `pixels/` from the
  recorded sources under `test-data`.
- `kodec_api` — exercises the C ABI end to end (session lifetime, open and
  decode) against `test-data` images.
- `malformed_input` — replays truncated and corrupted inputs at the backend
  layer; every failure must be a clean rejected status, never a crash.
- `kodec_encoder` — exercises the encode ABI end to end (the PNG/JPEG/WebP
  sessions, the iCCP embedding, the streaming refusal contract) against
  `test-data` images.
- `corpus_decode` — replays the 4,179 decode observations of `test-data`:
  each case twice in the whole-file feeding mode, then once under each
  alternative feeding mode, then the truncation sweep (see Streaming
  below). Statuses, `kdc_info` fields and pixel bytes are compared between
  the passes and the modes, and against the recorded golden files.
  0 failures, with 346 rows skipped by design — 342 BGRA rows whose
  swizzle belongs to the Kotlin layer (`toPixelFormat`; the C contract
  produces RGBA only), the 3 known engine capability divergences (the
  spec §2 non-goals: the three to-sRGB colour conversions; APNG decoded
  through the frame surface since the K3 round, and the four-component
  CMYK/YCCK JPEG since the K1 round), and the 1 Kotlin-route id (an ICO
  with an embedded PNG payload — the pure-Kotlin engines' format since
  the K2 round: the session must refuse it, and the refusal is asserted;
  the public replay arbitrates its oracle golden).
- `fault_injection` — allocation-failure injection over the `kdc_*` session
  API: every probe must come back as a clean status, never a crash.
- `icc_lcms` — the ICC compiler's lcms2 oracle: the golden profile bytes
  cross-checked against littleCMS2 (test-only — lcms2 is linked into this
  test binary alone, never the shipping libraries or their allowlist).

## Streaming

`libkodec` decodes through a push/pull session, not a one-shot call: the
caller feeds bitstream bytes with `kdc_decoder_push` — any chunking, one
byte or the whole file — calls `kdc_decoder_eof` once, then pulls with
`kdc_decoder_info`, `kdc_decoder_profile`, `kdc_decoder_frame`,
`kdc_decoder_planes`, `kdc_decoder_configure`, `kdc_decoder_output_size`
and `kdc_decoder_read`. A definitive failed open is sticky: its mapped
status is returned by every subsequent call until the decoder is freed,
and it equals the end-of-stream verdict of the same bytes. A transient
allocation failure is not sticky (the streaming adapters restart; the
call may be retried).

Info readiness (decision D6) is per format: JPEG and PNG parse their
headers as the bytes arrive, so `kdc_decoder_info` may return
`KDC_INFO_READY` before EOF — JPEG once the headers through SOS are
parsed, PNG at the first IDAT header — and for an animated PNG whose
default image is declared frame 0 (an fcTL before IDAT) that info already
carries the animation's header facts (the acTL's frame count and the
mapped repetition). An animation whose frame-0 declaration is still
pending — no fcTL at the IDAT header, which the spec's second layout (the
default image not part of the animation) makes legal — is legally
indeterminate: the info does not report (the session stays suspended,
NEED_INPUT) entirely while undetermined — the determination (the frame
table, or CORRUPT for a lying count) lands at end of stream, so a READY
can never be retracted by the remaining stream. The frame TABLE itself is
end-of-stream gated (kodec.h). WebP keeps the whole-input path (GIF, a
later plan's format, would do the same) and reports the info only at EOF.
A definitive pre-EOF header verdict (a corrupt header, a malformed
animation — an acTL lie about its frames, a datastream sequence gap, an
out-of-envelope or over-limit dimension) is sticky and matches the
end-of-stream verdict: the same bytes decide both. An acTL whose declared
frame never arrived is indeterminate pre-EOF and settles CORRUPT at end of
stream (the lie is only provable once the stream ends). A truncated
header, by contrast, is a suspension, not a verdict.

Rows also stream before EOF for the true streaming formats (spec §6.2):
once the info is READY and a configure succeeded, a JPEG/PNG session
serves rows from the live decode — baseline JPEG scanlines and PNG canvas
rows as they are produced, at most `max_rows` per read, resuming after
the previous read (`KDC_ROWS` while rows flow, `KDC_NEED_INPUT` when the
ring is exhausted and the decode suspended, `KDC_FRAME_DONE` once the
frame is complete and fully delivered; a frame may complete before EOF).
An ANIMATED PNG's frame completes at end of stream only — the
num_frames-vs-fcTL-count determination is a whole-stream property, so the
rows flow but the acceptance never lands before EOF (a static image keeps
the rows-decide rule).
`kdc_decoder_profile` is stream metadata too: served pre-EOF once the
JPEG APP2 set (at SOS) or the PNG iCCP (before the first IDAT) is
complete. The PNG staging canvas — the one w×4×h allocation — is
deferred to the first read or end of stream, so a pre-EOF info poll
never allocates it. WebP reads stay one-shot at EOF (whole file at open,
D6).

Feeding-mode invariants, enforced by `corpus_decode` over all 4,179
corpus cases: every pass polls `kdc_info` after every push (driving the
streaming adapters for real), and whatever the feeding mode — whole file
(twice), 1 byte, 64 KiB chunks, or seeded pseudo-random chunks of 1..64
bytes (LCG, seed 42) — the open verdict, the full `kdc_info`, the decode
status, `*rows` and the delivered pixel bytes are identical, as is the
pre-EOF READY observation: it happens in all modes or none, its `kdc_info`
equals the at-EOF one (the metadata is final at the headers), the whole
mode flips READY exactly at its single push, and no coarser mode is READY
before the byte-precise 1-byte mode. The delivery does not depend on the
chunking, and the skip policy does not depend on the mode (see below).

Truncation sweep: every prefix of the corpus truncation families
(`-cut-N` / `-truncate-N`, the offset is in the file names — and equals
the file's byte count, pinned by the harness; the offset-less
`*truncated*` singles are probed as-is) and every byte offset of three
sampled complete files (one per format) must decode without a crash,
with a terminal status in {`KDC_FRAME_DONE`, `KDC_TRUNCATED`,
`KDC_CORRUPT`, `KDC_UNSUPPORTED`}, and with delivered rows — the rows
actually written into the caller's buffer, counted against the harness's
pad fill — that never decrease as the prefix grows. At the full cut the
delivery is pinned complete (every row written), so the pad-derived count
cannot pass vacuously. (The `*rows` bookkeeping may legitimately dip
where a prefix cuts through the end-marker bytes: the corpus pins those
Success/IncompleteInput oscillations, and `*rows` follows the status; the
delivery may not dip.)

Skip accounting, a contract on the frozen corpus: the skipped total is
342 rows whose TSV color column says BGRA (the Kotlin `toPixelFormat`
swizzle; the C contract produces RGBA only — the open is still verified,
per mode) plus 3 rows in the closed capability list (the spec §2
non-goals: the three to-sRGB colour conversions — APNG decoded through
the frame surface since the K3 round, the four-component CMYK/YCCK JPEG
since the K1 round) plus the 1 Kotlin-route id (the K2 round's ICO row;
the session's refusal is the asserted check) — 346, counted per case,
identically under every feeding mode. The count
may only go down: a regression adds failures, never new skips (both skip
lists are closed and verified against the TSV).

## Scale and crop

Scaling is native per engine, at configure: JPEG decodes at the n/8
fractions of libjpeg-turbo (the largest fraction whose output fits the
request wins; nothing below 1/8 exists — libjpeg-turbo clamps finer
requests, so the finest scale is delivered rather than refused), WebP
scales exactly to any target via `use_scaling` (static images only),
PNG has no engine scale, animated WebP composites at fragment size, and
lossless JPEG (SOF3/SOF11) has no DCT scale at all — a scaled request on
any of these is refused with `KDC_UNSUPPORTED` at configure; the caller
(the Kotlin resampler, a later plan) downsamples further. The engine's
real output geometry is verified against the resolved request before any
row is written.

The region (`crop_*`) is an OUTPUT-space rect: the session scales to the
resolved output, then cuts the rect out of the scaled staging — the
coordinates are the ones `kdc_decoder_output_size` reports after the
configure, and the result equals an engine crop (spec §6.2). Without
scaling the output space is the encoded image.

## The lock rule

Any modification of `CMakeLists.txt`, `cmake/` or `config/` requires
recomputing the matching `config_sha256` entries of
`dependencies.lock.json`. The build refuses to run otherwise:
`prepare_native.py` verifies those hashes at configure time and fails closed.

The decode corpus under `../test-data` is an as-is import with a recorded
provenance — see `test-data/PROVENANCE.md` — and the third-party license
notices of the pinned dependencies are preserved under `LICENSES/`.

## The fault-hook variant (test-only)

`kodec_fault` is a second shared library built from the SAME session sources
as `libkodec` plus the shared allocation-fault core
(`tests/fault_core.{h,cpp}`) — the one implementation the C++ matrix
(`tests/fault_injection_test.cpp`) also compiles. It exists for the JVM
allocation-fault matrix (`../kodec/src/jvmTest/.../KodecFaultMatrixTest.kt`)
— whose task JVM also replays the PUBLIC fault probes through the public
Kotlin adapter (`PublicFaultProbesTest`) — and never ships.

- **Hooks** — five test-only C-ABI entry points declared in
  `include/kodec_fault_hooks.h` (never in the frozen `kodec.h`):
  `kdc_fault_reset`, `kdc_fault_arm(k)` ("exhausted from allocation k
  onward"), `kdc_fault_disarm`, `kdc_fault_count`, `kdc_fault_new_tier_at`.
- **Encoder sites** — in the fault builds only (the C++ matrix binary and
  this variant, the targets that define `KODEC_FAULT_SITES`), the encoder
  session's own allocation calls in `kodec_encoder.cpp` rename onto the
  shared core's per-site allocators (`tests/fault_core.h`): one named id
  per armed-leaf site (the session object, the libpng/zlib write path, the
  iCCP deflate, the JPEG destination and composite row, the WebP staging
  and out growth). The C++ matrix's encoder sweep denies each site by name
  and occurrence — exhausted from site k, per phase (create → NULL, write
  → the write refuses, finish → the finish refuses) — as its first tier,
  and keeps the process-wide `arm(k)` as a second tier for the libraries'
  internals (see the two-tiers bullet below); the old global-only sweep
  counted whatever the harness itself allocated inside the window, which
  is why the named tier exists. The shipping `libkodec` never defines the
  macro: its allocator calls stay the plain ones and no fault symbol
  exists in it (the pinned export allowlists prove it).
- **Build** — part of the standard build (any `cmake --build` over this
  tree, including `tools/prepare_native.py --build`); the dylib lands next
  to `libkodec` (`build/native/libkodec_fault.dylib|so`).
- **Exports** — its own allowlists (`config/exported_symbols_fault.txt`,
  `config/exported_symbols_fault.map`): the twelve `kdc_*` entry points plus
  the five `kdc_fault_*` hooks, nothing else. The main library's pinned
  allowlists are untouched and export no `kdc_fault_*` symbol.
- **Tier** — `KODEC_FAULT_DYLIB` keeps the plain-malloc tier: a dylib-side
  malloc override would neither see nor safely interpose the engines' C
  allocators, so the engines' internal allocations stay uncountable in the
  dylib exactly like in the sanitizer build; kodec's own allocations ARE
  covered — the operator-new tier through the core's overrides and, under
  `KODEC_FAULT_SITES`, the encoder session's own allocation calls through
  the per-site allocators. The dylib is passive while disarmed —
  allocations forward to the real allocator.
- **The encoder sweep's two tiers** — the C++ matrix's encoder session
  sweep runs BOTH, per shape: (1) the dedicated per-site arm — the
  session's own allocation sites (the armed-leaf machinery: the session
  object, the libpng/zlib write path, the iCCP deflate, the JPEG
  destination and composite row, the WebP staging and out growth), denied
  by name and occurrence with the phase-exact contract (create → NULL,
  write → the write refuses, finish → the finish refuses); (2) the
  process-wide `arm(k)` over the whole lifecycle window — the pre-K5c
  sweep, kept because the libraries' internals (libjpeg's jmemnobs pools,
  libwebp's internals and mux) are reachable only through the process
  malloc override, never through kodec's named sites. Tier 2's bar is
  outcome-level (NULL / sticky OOM / truthful absorbed — a global k may
  sit in a window the faulted path never re-enters); the libjpeg-pool and
  libwebp-internal OOM mappings and the error-manager-before-create
  ordering are pinned there, not in tier 1.

**No orphans under the sweep** — a denial landing inside the vendored
zlib's `deflateInit2` does not abandon the half-built `deflate_state`:
the init's blocks are recorded session-side as they are handed out and the
armed-leaf abort releases exactly those before the `png_error` unwind.
Plain `deflateEnd` is not a safe release here: this zlib assigns each
buffer pointer immediately after allocating it and never clears the ones a
mid-init abort has not reached, so its TRY_FREE walk over the half-built
state would free garbage (measured: a wild free that SEGVs the sanitizer
runtimes; macOS's zone-checked `real_free` merely ignores it). The two
release paths: the iCCP stream rolls back through its allocator's failure
path (`iccp_release`); libpng's IDAT stream allocates through the wrapped
zstream allocators installed at create (`kodec_png_zstream_harden`) and is
released at the landing pad before the destroy through
`kodec_png_zstream_release`, compiled into the `codec_png` target where
`pngpriv.h` is readable — exact on the partial state, exact and idempotent
on a fully initialized one. The sweep leaves no `deflate_state` behind and
a green sanitizer run stays a whole-suite leak audit.

**One session library per process**: loading `libkodec` and `libkodec_fault`
into the same process would leave `kdc_*` symbol resolution ambiguous for
`SymbolLookup.loaderLookup()`. The JVM side keeps the two apart by running
the fault matrix in a dedicated Gradle test JVM
(`:kodec:jvmFaultTest`, `KODEC_NATIVE_LIB` pointed at the variant).

## The lcms2 oracle (test-only)

littleCMS2 (lcms2, release 2.16) is a fifth pinned dependency in
`dependencies.lock.json`, fetched and verified by the same
`prepare_native.py` mechanism — but it is a TEST-ONLY oracle for the owned
ICC profile compiler: the `icc_lcms` ctest (`tests/icc_lcms_test.cpp`)
reads the JVM suite's golden profiles (`../test-data/icc-golden/`) through
lcms2 and checks them against independently computed primaries. The
`codec_lcms` static library is linked into that test binary alone — never
into `kodec` or `kodec_fault` — so it stays out of the export allowlists,
the publication artifacts and the runtime POM attribution. The third
reader, `scripts/icc_pillow_check.py`, is a manual developer script (Pillow
and its bundled lcms2), not a CI requirement.
