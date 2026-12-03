# Encoding goldens — the v0.1 rebaseline (D7)

These files are the **pinned encoding goldens of kodec v0.1**. They are generated
ONCE (this task), byte-compared and SHA-256-pinned by `D7EncodeGateTest`, and they
NEVER move again: any future diff is a documented design event, never a silent
rebaseline (plan D7: « rebaselinées une fois, diff consigné »).

## What they are NOT

The predecessor capture (`test-data/`) holds **no predecessor-encoded bytes** — its
26 `*.encode.*.pixels` fixtures are decode-expected PIXEL oracles of
predecessor-encoded images (cases.json `encode[]`: format/options/alpha/color per
fixture), not encoded streams. So the D7 "rebaseline" is by construction a **fresh
v0.1 golden set**: there is no old-vs-new byte diff to archive from the repo; the
predecessor divergence is documented from the design ruling instead (D7 + Q2), and
its absence from kodec's outputs is enforced by the hard gate below.

## The D7 divergence (the « diff consigné » duty)

The predecessor (the Skia-harness codec, design D7/Q2):

1. wrote **"Skia"** as the iCCP profile NAME;
2. embedded the **skcms-serialized sRGB profile** (a full ICC blob carrying Skia's
   profile description) wherever an sRGB intent needed signalling.

kodec v0.1 diverges BY DESIGN:

1. an embedded ICC profile is written **as-is** under kodec's own profile name —
   the PNG iCCP chunk is literally named `kodec` (never "Skia", never a
   third-party name);
2. an sRGB intent uses the format's native signalling — **PNG: an sRGB chunk**
   (no profile blob); **JPEG: the plain JFIF stream** (no APP2 profile);
   **WebP: nothing** (the container has no sRGB chunk — an sRGB intent encodes
   like untagged, wire-verified);
3. an Untagged intent writes **no profile chunk** on any format;
4. kodec **never infers** a profile.

The hard gate (`D7EncodeGateTest`) pins all four: the ASCII sequence `Skia` must
not appear anywhere in an encoded output (the predecessor's iCCP name and any
skcms profile description both carry it — the raw-byte scan is the skcms-blob
signature: the predecessor bytes themselves are not in the capture, so the gate
scans for the trace's own ASCII marker), plus the structural profile rules per
format, plus the exact golden bytes + SHA-256 per fixture. The negative test in
the suite injects a crafted `iCCP` chunk named "Skia" and proves the gate fails.

## The pinned set

Input determinism: the corpus inputs (test-data, inventory-pinned) decode
pixel-identically (the corpus gates) and the native encoders are deterministic
(the T2/T5 determinism tests) — so every golden regenerates byte-identically.

| Golden | Input | Format · options · profile | Size | SHA-256 |
|---|---|---|---|---|
| `png.corpus.palette.default.png` | `images/png.palette.png` decoded | PNG · Png() · Untagged | 96 | `d881c0557da142b0461a4173663836575034a4059e890186ee8684b997f3cddf` |
| `png.mire.default.png` | the 16×16 alpha mire (in-test generator) | PNG · Png() · Untagged | 124 | `f1c52c71658aefcd559acb97ee96c82f5eb1dc71336b21cceb6bcc6c13d8f363` |
| `png.mire.srgb.png` | the mire | PNG · Png() · Srgb | 137 | `775de97ac839a2d1731891e82ecdc8bbcebeda352133b948c8ca628b9e782f58` |
| `png.mire.icc.png` | the mire | PNG · Png() · Icc(32-byte synthetic blob, embedded as-is) | 183 | `81fc0d2f00f2cffc18d0ca0e39d90d964b30396fe77788de801c655e1f37ef1d` |
| `jpeg.corpus.q90.default.jpg` | `images/jpeg.20x20.jpeg` decoded | JPEG · Jpeg(90, S420, baseline, COMPOSITE_ON_BLACK) · Untagged | 646 | `7d4bb63e2c67aea38b36e56d532997203261200ff2d852c4ea38fe52563bb611` |
| `jpeg.mire.q90.icc.jpg` | the mire | JPEG · Jpeg(90) · Icc(32-byte blob as APP2 markers) | 741 | `6fe226c2ded41ffba6483f8b26025331157f06125ce3702f211771e888fe2d99` |
| `webp.corpus.lossy.q80.webp` | `images/webp.20x20.webp` decoded | WebP · Webp(lossy, 80) · Untagged | 82 | `20897c75b974c432b0f8c14ab1fe3178facd15f2d8b048dd4c1722da9c0a4e8f` |
| `webp.corpus.lossless.webp` | `images/webp.20x20.webp` decoded | WebP · Webp(lossless) · Untagged | 38 | `bc88f5bc75f7adda8db4620c512fb9d82dee599243644983365b4f14ff070a7c` |
| `webp.mire.lossless.icc.webp` | the mire | WebP · Webp(lossless) · Icc(32-byte blob as the ICCP chunk) | 404 | `978b99b03d550f57e8982adb314ff78b10a1931124a006d3f3fad8e37eab2798` |
| `webp.mire.lossless.srgb.webp` | the mire | WebP · Webp(lossless) · Srgb | 346 | `1abdf2e7f8d9d9a8abedfeeae0905184e66c73df30615068d26c08f89b45e226` |

The last one documents the WebP sRGB wire rule: its bytes equal the same input's
untagged lossless encode (asserted by the gate test — WebP has no sRGB chunk).
