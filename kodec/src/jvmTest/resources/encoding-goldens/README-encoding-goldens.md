# Encoding goldens — the v0.1 rebaseline (D7)

These files are the **pinned encoding goldens of kodec v0.1**, generated ONCE (this
task), byte-compared and SHA-256-pinned by `SkiaDivergenceGateTest`, and they NEVER move
again: any future diff is a documented design event, never a silent rebaseline
(plan D7: « rebaselinées une fois, diff consigné »).

## Provenance & platform

Determinism is per-platform (§6.6 #10): these goldens were generated on
**darwin/arm64** (the CI deep track runs `macos-26`, the same host class) with the
vendored libpng/zlib/libjpeg/libwebp pins of `kodec-native/dependencies.lock.json`.
Before plan 7's five-platform matrix, the goldens need platform scoping (a
per-platform set or a documented guard) — recorded as a plan-7 obligation.

## What the capture holds (the corrected audit)

**The predecessor's 26 encoded streams ARE in the repo**: `test-data/expected.json`
→ `encode[]`, each entry carrying `encoded` (the hex of the predecessor's stream),
`rawContainer.icc` and `redecoded`. The 26 `images/*.encode.*.pixels` fixtures are
the SOURCE pixmaps those streams were encoded from (`cases.json.encode[].pixels`,
same SHA-256 as each case's `pixels` field; `source: "original-Skia-pixmap-encoder"`)
— the DECODE oracles live in `expected.json.encode[].redecoded`. So the D7 « diff
consigné » is REAL and byte-level: the diff below is derived from those streams, and
the gate (`SkiaDivergenceGateTest`) feeds the real streams back as negative fixtures.

## The D7 divergence — the real byte-level diff

The predecessor (the Skia-harness codec; `SkWriteICCProfile` in Skia's
`src/encode/SkICC.cpp`) wrote, on its three `color=linear` streams:

| Predecessor stream (`expected.json.encode[]`) | Bytes | What it carries |
|---|---|---|
| `png.encode.icc` | 380 | `IHDR sBIT iCCP IDAT IEND` — the iCCP chunk is literally named **`Skia`** (ASCII at file offset 57) and inflates to the **488-byte ICC profile** (== `cases.json.encode[].sourceICC` == `rawContainer.icc`) |
| `jpeg.encode.icc` | 843 | the **same 488-byte blob verbatim** in `APP2 "ICC_PROFILE\0"` (1/1) |
| `webp.encode.icc` | 660 | the **same 488-byte blob verbatim** in the container's `ICCP` chunk |

The 488-byte blob is the Skia-written sRGB-gamut/linear-transfer ICC profile
(version 4.3.0, `mntr`/`RGB `/`XYZ `, tags `desc rXYZ gXYZ bXYZ wtpt rTRC gTRC bTRC
cprt`; `desc` = "sRGB Gamut with Linear Transfer", `cprt` = "Google Inc. 2016";
SHA-256 `cc3b57d60eed346634fd06a2726ab3a090782c42e8508b903c48e9c6694d0dd2`). Its
text records are UTF-16BE — the blob contains **no ASCII "Skia"**; the only ASCII
trace is the PNG iCCP chunk NAME.

kodec v0.1 diverges BY DESIGN:

1. an embedded ICC profile is written **as-is** under kodec's own profile name — the
   PNG iCCP chunk is literally named **`kodec`** (never "Skia", never a third-party
   name). Honest nuance: "as-is" means a caller handing kodec the predecessor's own
   488-byte profile gets those bytes back verbatim — the NAME differs, the profile
   bytes do not (pinned by `kodecDivergesFromThePredecessorExactlyAsDocumented`);
2. an sRGB intent uses the format's native signalling — **PNG: an sRGB chunk** (no
   profile blob); **JPEG: the plain JFIF stream** (no APP2 profile); **WebP:
   nothing** (the container has no sRGB chunk — an sRGB intent encodes like
   untagged, wire-verified). The predecessor embedded the blob even for its
   sRGB-gamut intent (`color=linear`);
3. an Untagged intent writes **no profile chunk** on any format — the 23 untagged
   predecessor streams are structurally identical in that respect (the gate verifies
   they carry no profile payload);
4. kodec **never infers** a profile.

Carry-forward (native, frozen → orchestrator ruling): the legacy parity encoder
`kodec-native/src/png_backend.cpp:266` (`kodec_backend`, static, native-tests-only,
not shipped) still writes an iCCP named "Skia" — the in-repo reproducer of the
predecessor's bytes.

## The gate

`SkiaDivergenceGateTest` enforces, on the goldens, on fresh encodes (including option
variants), and against the REAL predecessor streams:

1. the ASCII scan: **`Skia` must not appear anywhere** — it catches the predecessor's
   iCCP name and stray raw text (a "made with Skia" COM marker). It is NOT the skcms
   detector (the blob's texts are UTF-16BE; a PNG iCCP payload is deflated);
2. the skcms signature: the two UTF-16BE records of the blob —
   `sRGB Gamut with Linear Transfer` (offset 268) and `Google Inc. 2016` (offset 456),
   the `SkICC.cpp` constants, byte-extracted from the capture — must not appear in
   any profile payload, with PNG iCCP payloads INFLATED before the scan; plus the
   exact blob SHA-256 as the identity pin;
3. the structural profile rules per format (the `kodec` iCCP name / sRGB chunk /
   nothing; the APP2 chain / plain JFIF; the ICCP chunk / none);
4. the negative proof: all three traced predecessor streams are CAUGHT (the PNG by
   the name + the inflated payload, the JPEG and the WebP by the UTF-16BE
   signature); the 23 untagged predecessor streams pass the structural rules (they
   carry no profile payload). Crafted injections bite each rule separately: a
   "Skia"-named iCCP (the scan), an "Acme!"-named iCCP (the name rule alone), and
   the real blob under kodec's honest name (the signature rule alone).
