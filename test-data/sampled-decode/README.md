# The sampled-decode arbitration captures

Regression oracles for the sampled decode (`DecodeOptions.targetSize`): the
covered states of the predecessor arbitration, frozen kodec-side. These files
freeze measured outputs and are not regenerated here; any observed difference
is a matter for investigation.

## Origin

The states come from the sampled-decode arbitration of the predecessor
harness's animation surface: the same states the binding's animation
compositor verified byte-for-byte against the predecessor before its switch
(0 bytes on the full-canvas class). The predecessor is the private
Skia-harness working repository's image-codec module — the same source the
rest of this corpus was captured from (see `../PROVENANCE.md`, the
`capture-2026-11/` round). The fixtures are complete copies of that
repository's image resources: the ones already carried by
`capture-2026-11/inputs/` are referenced in place (no duplicated bytes), and
five stills are imported here as complete copies:

- `inputs/mandrill_512.png`, `inputs/baby_tux.png`, `inputs/yellow_rose.png`,
  `inputs/mandrill.wbmp`, `inputs/mandrill_512_q075.jpg` — byte-identical
  copies (SHA-256 verified at the copy) of the predecessor harness's image
  resources, licensed by `../Skia-resource-LICENSE.txt` /
  `../Skia-resources-NOTICES.txt` like the rest of the Skia-origin images.

The real photographs live in this round's own `inputs/` (not `../images/`):
the `images/` pool feeds the native malformed-input truncation sweep, whose
runtime is quadratic in the file size and whose fixtures are the small
synthesized corpus images; the capture round made the same choice for its
own inputs.

The predecessor's sampled decode outputs were measured live through its JNI
surface during that arbitration and were never frozen as files (the
comparison was live, 0 bytes; the temporary harness is gone and kodec's bytes
are the gold after). The frozen form HERE is therefore:

1. the **full-frame references** — the predecessor's captured full-frame
   oracles in `../capture-2026-11/` (the published RGBA bytes, else the row's
   SHA-256 in `frames.tsv`), which the arbitration suite re-verified against
   kodec's full decode byte-for-byte on every state; and
2. the **predecessor's measured recipe** applied to those references — the
   recipe the binding verified 0-byte across the arbitration (per format:
   the rounded-size walk and the float32 nearest pick for GIF; the truncated
   decode grid and the phase gather `index·n + n/2` for the still formats;
   libjpeg's DCT scaling for JPEG; the identity for WebP, which never
   samples).

Two fixtures carry a **named kodec-delta** reference (`kodec-delta` in
`fixtures.tsv`): `32bpp-topdown-320x240.bmp` and `color_wheel.ico`. Their
capture rows froze the predecessor codec/'s 32-bpp alpha+mask behavior — the
same named bucket the binding's parity suite tolerated ("the BMP-32bpp file",
"the 32bpp icons") — and kodec's full decode deliberately differs from those
bytes (kodec's alpha handling is the corrected truth). The suite asserts the
delta exists and applies the recipe to kodec's full decode; every other
capture-referenced frame replays byte-exact.

`states.tsv` freezes every covered state: the reference walk's decoded size,
the delivery, the parity class, the content-independent divergence
measurement, and the golden (a `pixels/` file for outputs at or under 64 KiB,
else the SHA-256 column). The suite (`SampledDecodeArbitrationTest`) replays
each state through the public API, re-derives the recipe from the pinned
full frame, and compares byte-pour-bit.

## The convention splits, settled by this arbitration

1. **The GIF nearest pick (float32 vs the exact rational).** The
   predecessor's pick computed `ceil((d + 0.5f)·(1f/(dw/ow))) − 1` in float32
   with a double rounding; kodec's pick is the exact rational
   `ceil((2·d+1)·src/(2·dst)) − 1`. On the covered states they agree on
   2 376 of 2 780 (`byte`, asserted byte-pour-bit); on the 404
   `integer-pick` states the picks differ at 1–4 texel indices per state
   (pinned per state in the `divergence` column, content-independent), always
   on an exact-integer quotient where the float32 lands a few ULPs above and
   the ceiling jumps one texel right/down. kodec serves the exact rational:
   the predecessor's shift is a float artifact, the production no-float
   discipline holds, and the divergence is documented and pinned — never
   hidden. The named pins of the predecessor arbitration (flightAnim 27×19 →
   27×20, 107×80, 160×120, 80×60; test640x479 320×239 → 320×240) are
   pick-clean: they arbitrate byte-pour-bit.

2. **The still formats: the rounded-size edge clamp vs the truncated grid.**
   The predecessor's still sampled decode served the TRUNCATED grid `dim/n`;
   kodec's session contract serves the walk's ROUNDED size universally, with
   the phase gather's tail clamped to the edge. Where the extents coincide
   (dim divisible by n) the states arbitrate byte-pour-bit against the
   truncated recipe; on the 22 `rounded-tail` states the shared extent is
   asserted byte-identical to the predecessor's truncated gather and the
   divergence is exactly the tail row/column (the clamp) — measured, pinned
   per state, documented here.

3. **JPEG.** The predecessor's mechanism is libjpeg's DCT scaling (the N/8
   fractions); kodec's native route IS that mechanism. No predecessor bytes
   were frozen for JPEG sampled states (the binding measured its own linear
   substitute against the predecessor — mandrill 512→256: 108 202 B, max 32 —
   and kodec follows the true mechanism instead), so the 13 `native-mechanism`
   states pin the route byte-exact against kodec's exact-target route (the
   same native scaled configure).

## The full-frame references without a capture oracle

Five fixtures have no frozen predecessor full-frame oracle (the capture round
covered GIF/WebP/JPEG/BMP/ICO only): `mandrill_512.png`, `baby_tux.png`,
`yellow_rose.png`, `mandrill.wbmp`, `mandrill_512_q075.jpg` (the round's own
`inputs/`), and the kodec engine fixtures `ico.mixed.ico`,
`png.anim.statictwin.png`, `png.anim.stillonly.png`, `png.interlaced.png`
(`fixtures.tsv`, the `kodec-full` reference). On their states the recipe is
applied to kodec's own full decode: the sampled pins hold against the
documented recipe, and the formats' engines are byte-oracled elsewhere (the
4179-case corpus and the capture round). The predecessor harness measured
these same fixtures live at 0 bytes during the arbitration (mandrill_512 × 8
sizes, randPixels.bmp × 6, four APNG fixtures, mandrill.wbmp); the frozen
form here is kodec-side.

## The composition of the state set

The predecessor arbitration's exact request-size list lived in its temporary
harness and was never committed (0 bytes; kodec's bytes are the gold after).
`states.tsv` freezes kodec's covered set — 2 780 states over 31 fixtures:
the systematic size sweep (the floor-of-d/n targets and the −1 walk-boundary
variants per fixture), the named pins above, the full frame axis of every
animated fixture (flightAnim 60 frames × its sweep, test640x479 4,
colorTables 2, alphabetAnim 12 — frame 12 excluded, its documented
out-of-palette delta is pinned at the capture-oracle level — required 7,
randPixelsAnim2 4, xOffsetTooBig 2, gif-transparent-index 2, stoplight_h 3,
required.webp 7), and the still routes over the capture's BMP/ICO/JPEG set
plus the imported stills. The composition is generated by
`../scripts/gen_sampled_states.py`; `CorpusPublicTest` replays the 46
`corpus`-marked rows (one representative per fixture plus the named pins)
as the joined sampled cases.

## Regeneration

The tables are generated (`../scripts/gen_sampled_states.py`), the pixels
files and the SHA-256 column are produced by the suite's first run (which
fails for inspection — the IccProfileTest golden flow). Do not edit them by
hand; any observed difference is a matter for investigation.
