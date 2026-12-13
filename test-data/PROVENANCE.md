# Test corpus provenance

This directory is an as-is import of the test corpus of the predecessor
repository. These are regression oracles: they freeze measured outputs and
are not regenerated here; any observed difference is a matter for
investigation.

## Origin

- Source: the predecessor image-codec module of the Skia-harness working repository (private, not publicly accessible).
- Original path: `codec/test-data`
- Original branch at import time: `codex/graphite-kotlin-aa-step-5`

The source repository is private; the commit identifiers below are opaque traceability anchors, not public references.

## Relevant history (in the origin repository)

- Last commit touching `codec/test-data` before the capture:
  `f8072865fd3cf358525d47cafe50db0648f26867` (one line of
  `audit-manifest.json`). Last commit touching the `codec/` module before
  the capture: `d82021bf193280eacb7939a3c69f42be42bc7373`; the
  `codec/test-data` tree stays identical
  (`d7cf5dc57e040f65fb84174ad87ae75bbe22626b`) up to the capture's parent.
- Capture of the oracles (task 1):
  `3b35c884c2dbca8d95268c372225191802bb22c6` — "test(codec): capture the
  GIF, animated WebP, BMP, ICO and YUV-plane oracles before kodec". The
  capture README (`capture-2026-11/README.md`) itself records the module
  commit at capture time: `cbc3b079ad1d2ad4eae159ca99f26f7d090106a2`.
- Post-capture fixes, limited to the capture README:
  `3a9764d0e91475755701bf0a9ab9fd8c2efe0930` then
  `98cc141941febb76ec69dfea75c0451a27ec0517`. Between the capture and the
  import, no corpus data byte changed.
- HEAD of the origin repository at import time (verified at copy):
  `e3e8808a77bb2d0bbf59a7e87fce96124e714415`.

## Content

- common corpus: `images/`, `cases.json`, `expected.json`
- `png-task5/`, `jpeg-task6/`, `webp-task7/`, `webp-premul-task7/`,
  `pixel-conversion/`
- `capture-2026-11/`: capture of the GIF, animated WebP, BMP, ICO and
  YUV-plane oracles produced before the kodec extraction (see
  `capture-2026-11/README.md`)

## Predecessor historical evidence

`audit-manifest.json`, `provenance.json`, `compatibility.json` and the
compressed evidence files `candidate-build-evidence.json.gz` and
`reference-build-evidence.json.gz` are the predecessor's historical
evidence: they describe Skia oracle builds (the `codec` module of
the private Skia-harness repository) and are kept as-is. They document the origin of the data; they
do not describe this repository's builds.

## Licenses

`Skia-resource-LICENSE.txt` and `Skia-resources-NOTICES.txt` accompany the
Skia-origin images (complete copies of `skia-custom/resources/images/` in
`images/` and `capture-2026-11/inputs/`).

## Verification at import

The 3,131 corpus files covered by `audit-manifest.json` (3,137 entries in
the manifest, minus `dependencies.lock.json` and five Kotlin sources left
in the private Skia-harness repository) were re-verified byte for byte, by SHA-256, against that
manifest at import into kodec: `verified 3131`, no mismatch. The 88 files
not covered by the manifest — the 87 files of `capture-2026-11/` and the
manifest itself — were verified blob-identical to
`e3e8808a:codec/test-data`.

## Post-import additions

Generated for the native-scale fix round, as scaled
decode oracles — not part of the as-is import above:

- `images/jpeg.20x20.jpeg`: solid-colour (52,130,200) 20×20 baseline JPEG,
  written by cjpeg (libjpeg-turbo) at quality 95 from a solid P6 PPM.
  Decodes exactly uniform (52,131,200 — the DC quantization shift).
- `images/webp.20x20.webp`: the same solid colour as a lossless WebP
  (libwebp): exact colour at every scale.

Generated for the owned ICC profile compiler  —
`icc-golden/` is not part of the as-is import either:

- `icc-golden/{srgb,display-p3,adobe-rgb}.icc`: the minimal ICC v2 profiles
  the owned compiler emits (`IccProfile.srgb` / `displayP3` / `adobeRgb`,
  572 and 572 and 548 bytes — the piecewise type 4 TRC payload carries all
  seven ICC parameters, the pure-gamma type 0 payload one). Written and
  byte-pinned by the JVM suite
  (`IccProfileTest.goldenFilesMatchCompilerOutput`); this inventory pins
  their bytes, and the native littleCMS2 oracle (`icc_lcms_test`, TEST-only)
  reads them through lcms2 against independently computed primaries.

Generated for the final-review fix wave, as the lossless-JPEG
scale-refusal oracle — not part of the as-is import above:

- `images/jpeg.lossless.jpeg`: the same solid colour as a 20×20 lossless
  (SOF3) JPEG, written by `cjpeg -lossless 1` (libjpeg-turbo 3.2.1) from
  the same solid P6 PPM. Pins the configure-time refusal of a scaled
  request (lossless JPEG has no DCT scale: KDC_UNSUPPORTED) and the exact
  identity decode.

Generated for the CMYK/YCCK decode round, as decode inputs and
original-oracle expectations for four-component JPEG — not part of the
as-is import above:

- `images/jpeg.cmyk.adobe0.jpeg`, `images/jpeg.cmyk.ycck.jpeg`,
  `images/jpeg.cmyk.raw.jpeg`, `images/jpeg.cmyk.truncated.jpeg`: four
  deterministic 32×32 four-component JPEGs (LCG(42) CMYK noise, baseline
  SOF0, quality 92, 1×1 sampling), written by `scripts/gen_cmyk_fixtures.py`:
  an APP14 Adobe transform=0 CMYK file (Pillow), an APP14 Adobe transform=2
  YCCK file (the same CMYK values through the vendored, revision-locked
  reference libjpeg), the Adobe file with its APP14 marker spliced out
  (component bytes otherwise identical), and the Adobe file cut at 3/5 of
  the entropy-coded scan (no EOI).
- The `decode` expectations of the four `jpeg.cmyk.*` cases in
  `cases.json`/`expected.json` were captured from the original oracle (the
  predecessor harness's SkCodec consumer, built per its own documented
  procedure) and are not regenerable here. Before capture, the consumer
  build replayed the five committed JPEG cases (`jpeg.rgb`, `jpeg.cmyk`,
  `jpeg.gray`, `jpeg.progressive`, `jpeg.truncated`) byte-identically to
  their committed expectations.
- The `jpeg.cmyk` case's `unsupportedRequest` was cleared: the refusal it
  recorded is the behaviour this round replaces; its pixel expectations
  (captured with the original import) are unchanged and now arbitrated.

## PNG-payload ICO decode round

Generated for the PNG-typed-ICO decode round, as decode inputs and
original-oracle expectations for ICO entries whose payload is an embedded
PNG image — not part of the as-is import above:

- `images/ico.mixed.ico`: one 5354-byte icon carrying two BMP entries
  (16×16 8-bpp palette, 32×32 32-bpp alpha, hand-built DIBs) and two
  Pillow-written PNG payloads (64×64, 128×128), stored smallest-first —
  written by `scripts/gen_ico_fixtures.py` (Pillow 13.0.0; the committed
  bytes are the pin).
- `images/ico.png.truncated.ico`: one entry declaring a 64×64 PNG payload
  whose file ends at 3/5 of the payload — the directory's `bytesInRes`
  extends past end of stream (the entry's window holds only a prefix).
- `images/ico.png.lying.ico`: one entry whose directory declaration says
  32×32 while the embedded PNG's IHDR declares 64×64 — a complete window
  (IEND present) whose IDAT carries two valid scanlines and then corrupt
  image data.
- The `decode` expectations of the `ico.mixed` case in
  `cases.json`/`expected.json` were captured from the original oracle (the
  predecessor harness's SkCodec consumer, built per its own documented
  procedure) and are not regenerable here. Before capture, the consumer
  build replayed eight committed corpus rows (`jpeg.rgb`, `jpeg.gray`,
  `jpeg.cmyk.adobe0`, `jpeg.cmyk.ycck`, `jpeg.truncated`, `png.rgba`,
  `png.icc`, `webp.lossy`) byte-identically to their committed
  expectations (8/8, each row's own capture padding).
- `ico.png.truncated.ico` and `ico.png.lying.ico` are engine-fixture
  inputs only (no corpus rows): the original oracle refuses the truncated
  window at open (`IncompleteInput`) while the per-entry decode settles it
  at the frame read (the design §6.5 granularity), and the lying entry's
  mid-inflate failure leaves a decoder-defined partial-row count (the
  original oracle 0 rows, kodec's own route 1) — both shapes are pinned by
  kodec's own truthful-verdict tests, not by oracle parity.

## Animated-PNG decode round

Generated for the animated-PNG decode round, as decode inputs and kodec-pinned
expectations for the acTL/fcTL/fdAT container — not part of the as-is import
above:

- `images/png.anim.two.png`, `png.anim.three.png`, `png.anim.plays7.png`,
  `png.anim.statictwin.png`, `png.anim.nofctl.png`, `png.anim.seqgap.png`,
  `png.anim.lying.more.png`, `png.anim.lying.fewer.png`,
  `png.anim.truncated.png`, `png.anim.interlaced.png`: ten deterministic
  12×12 RGBA containers written by `scripts/gen_apng_fixtures.py` (the chunks
  are hand-assembled — the PNG chunk layout libpng writes; Pillow confirmed
  the structure of the valid animations at generation time). Two valid
  animations (dispose/blend/delay variations, sub-rect frames), one plain
  static twin of the same base image, the review-focus malformations (a
  declared animation without frames, a datastream sequence gap, an acTL
  lying about `num_frames` in both directions), a container cut mid-fdAT,
  and a valid animation whose IHDR declares Adam7 interlacing on a
  datastream that is not Adam7-encoded (the fixture sets the IHDR byte
  only — the rows are the static twin's plain filtered rows; the interlace
  refusal's pin, outside the managed pixel-format scope). The committed
  bytes are the pin.
- The `png.anim.*` case rows in `cases.json`/`expected.json` are kodec's own
  truthful-verdict pins, NOT original-oracle captures: the oracle serves
  only a static view of these containers, so the rows pin kodec's verdicts
  (the frame-0 pixels equal the static twin's decode, which the original
  oracle's `png.animated` capture already arbitrated for the shared base
  image). The `png.animated` case's `unsupportedRequest` was cleared: the
  refusal it recorded is the behaviour this round replaces; its pixel
  expectations (captured with the original import) are unchanged and now
  arbitrated as frame 0.
- Fix rounds (still 2026-12-08): the corpus row `png.anim.nofctl` —
  Review Focus 3's first shape (an acTL, no fcTL anywhere) — carries its
  truthful open cell, `InvalidInput`: the spec's second layout (the
  default image not part of the animation — every fcTL after IDAT) makes
  "no fcTL yet" legally indeterminate at the headers, so the session
  withholds its info pre-EOF and the declared frame's absence settles
  CORRUPT at end of stream (the probe drives the suspended session to EOF
  and the verdict throws through it). `png.anim.hugeframes` (num_frames
  above the spec's unsigned-int range) refuses at the acTL scan, before
  any READY — a different class (the range refusal), so both rows are
  carried beside each other. The corpus carries six `png.anim.*` rows in
  total: the three valid animations (`two`, `three`, `plays7`), the
  truncated container, the no-fcTL shape, and the huge count — each with
  its truthful open/decode cells. The malformed shapes whose verdicts
  surface mid-container or only at end of stream (the datastream sequence
  gap, the acTL lying about `num_frames` in either direction) are
  native-session pins (kodec_api_test / ApngPublicTest), not corpus rows;
  the remaining engine-fixture pins are the static twin and the
  interlaced shape.
- More fix-round fixtures (same generator, same pin discipline):
  `png.anim.palette.png` and `png.anim.trns.png` (a valid animation over an
  8-bpp palette base, the latter with per-entry tRNS alphas — the fdAT
  frames inherit PLTE/tRNS per the spec), `png.anim.stillonly.png`
  (num_frames 1 with the default image as the sole frame, its fcTL carrying
  dispose_op PREVIOUS — the spec's first-fcTL normalization pin),
  `png.anim.defaultimage.png` (the stillonly sibling whose fcTL declares an
  explicit 1000 ms delay — the one-frame first-layout duration the public
  session carries, the C2 pin),
  `png.anim.staticnotframe.png` (the default image NOT part of the
  animation — the spec's second layout — whose sole frame is an fdAT
  frame), and `png.anim.hugeframes.png` (num_frames above the spec's
  unsigned-int range, refused as malformed).

## Sampled-decode arbitration round

Generated for the sampled-decode round, as the covered states of the
predecessor arbitration, frozen kodec-side — `sampled-decode/` is not part
of the as-is import above (see `sampled-decode/README.md`, the round's
conventions and divergence classes):

- Five stills imported as complete copies of the predecessor harness's image
  resources (byte-identical at the copy, SHA-256 verified; the Skia resource
  licences above cover them): `sampled-decode/inputs/mandrill_512.png`,
  `sampled-decode/inputs/baby_tux.png`, `sampled-decode/inputs/yellow_rose.png`,
  `sampled-decode/inputs/mandrill.wbmp`, `sampled-decode/inputs/mandrill_512_q075.jpg`
  — the round's own inputs directory, like the capture's
  (`capture-2026-11/inputs/`): the `images/` pool stays the small synthesized
  fixtures the native malformed-input truncation sweep is sized for. The
  remaining fixtures of the round are the capture's own inputs
  (`capture-2026-11/inputs/`, referenced in place, no duplicated bytes) and
  the corpus's own engine fixtures.
- `sampled-decode/states.tsv` freezes 2 780 covered states (the fixture,
  the request target, the frame, the decoded size, the delivery, the parity
  class, the content-independent divergence measurement), and
  `sampled-decode/pixels/` freezes the expected sampled bytes of every state
  whose output fits 64 KiB (2 612 files); the larger states carry the
  SHA-256 of the same bytes in the table. The expected bytes are the
  predecessor's measured recipe applied to the full-frame references: the
  capture's own oracles where one exists (every capture-referenced frame
  re-verified against kodec's full decode — 114 rows, 112 byte-exact and 2
  named kodec-delta), or kodec's full decode for the fixtures without a
  frozen oracle.
- Two fixtures carry a named kodec-delta reference
  (`32bpp-topdown-320x240.bmp`, `color_wheel.ico`): their capture rows froze
  the predecessor codec/'s 32-bpp alpha+mask behavior — the binding parity
  suite's named tolerance buckets ("the BMP-32bpp file", "the 32bpp icons")
  — and kodec's full decode deliberately differs from those bytes (kodec's
  alpha handling is the corrected truth); the suite asserts the delta exists
  and the recipe applies to kodec's decode.
- The arbitration test (`SampledDecodeArbitrationTest`) replays every state
  through the public API against the recipe: byte-pour-bit on the 2 341
  `byte` states (where the conventions agree, including every named pin of
  the predecessor arbitration); the measured convention splits documented
  and pinned per state, never hidden — the 404 `integer-pick` states (the
  predecessor's float32 nearest pick jumps one texel right/down at 1–4
  indices on an exact-integer quotient; kodec serves the exact rational) and
  the 22 `rounded-tail` states (kodec's rounded-size canvas vs the
  predecessor's truncated grid: the shared extent byte-identical, the
  divergence exactly the tail row/column). The 13 JPEG states pin the native
  DCT-scaled route against kodec's own exact-target route (the predecessor's
  mechanism is libjpeg's fraction scaling — the same mechanism; the binding
  measured its linear substitute diverging and kodec follows the true
  mechanism). 46 representative rows join the corpus replay
  (`CorpusPublicTest.theSampledCasesJoinTheCorpus`).
