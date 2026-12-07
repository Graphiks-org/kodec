# The committed libkodec binaries (the packaging contract)

The five `libkodec` binaries (darwin-aarch64, darwin-x86-64, linux-aarch64,
linux-x86-64, win32-x86-64) tracked under this directory, laid out for the
JVM loader (`KodecLibrary.Platform.detect()`: `/<os>/<arch>/<fileName>` with
`os` ∈ {macos, linux, windows}, `arch` ∈ {x64, arm64}). `manifest.json` is the
machine-checkable provenance: per platform the SHA-256, the exact size, the
toolchain, the build flags, the source revision, and the CI run they came
from (a five-platform matrix run, every job green with the pinned corpus
line `4168 cases, 0 failures, 347 skipped`). Each binary carries a
`<fileName>.sha256` sidecar.

The coherence is enforced by a JVM test suite: the manifest's SHA-256s are
recomputed against the committed bytes (read through the same resource path
the loader uses), every loader-expected platform directory exists, and the
manifest is complete — the pins cannot drift silently.

## How these were produced, and how to re-generate (manual, today)

The binaries were committed MANUALLY this once, from the verified run:

1. Re-run the matrix (`.github/workflows/native-matrix.yml` — push to
   `feat/publication`/`master`, or `workflow_dispatch`) and wait for all five
   jobs green.
2. Download each `libkodec-<platform>` artifact (`gh run download`).
3. Verify per artifact: the architecture (`file`), the export surface
   (exactly the 17 `kdc_*` — Mach-O `nm -gU`/`dyld_info -exports`, ELF
   `nm -D --defined-only`, PE export-directory parse), the pinned corpus line
   inside `corpus-result.txt`, then SHA-256.
4. Copy into the loader layout above, recompute `manifest.json` (revision,
   toolchain, flags, SHA-256, sizes, run id, date) and the `.sha256`
   sidecars, commit.

Re-generation is manual (re-run the build matrix, download, verify,
re-place, commit). The binaries were built from the source revision in
`manifest.json` — re-embed ONLY from runs of that revision or a knowingly
re-verified one.
