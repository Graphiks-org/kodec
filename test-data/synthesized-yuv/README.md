# synthesized-yuv — raw-YUV-plane fixtures

Four small JPEGs (33×17, a gradient PPM) generated with **libjpeg-turbo
`cjpeg` 3.2.1** (`-quality 80 -sample HxV`) for Task 6 (the experimental
`ImageDecodeSession.readRawPlanes` surface). The frozen capture
(`capture-2026-11/planes.tsv`) covers only K420 and K444, and the committed
corpus holds no 422/440/411/410 JPEGs; these four exercise the remaining
`ChromaSubsampling` entries with odd dimensions (the chroma ceil: 33×17 →
422 = 17×17, 440 = 33×9, 411 = 9×17, 410 = 9×9).

They are inputs only — no golden plane bytes exist for them; the tests pin
their geometry (subsampling detection, chroma dimensions per the divisor
formula, plane sizing, determinism). The committed bytes are the fixtures;
their SHA-256 (provenance — the tests require exactly these files):

- `syn-410.jpg` `cc93d5be346cdd4dee20e0c6f436285d96fc8b97ff135f22217358b8f1a27dc6`
- `syn-411.jpg` `a56b6999ac25a09cf48b5773e3e3767bcc94c8d2dff452096c20fadba5c051ac`
- `syn-422.jpg` `e16da3dc697f8448da57b384c9eef90b023b01421ce59f95b094345f882dd53e`
- `syn-440.jpg` `585bcd2e1ee9f78221c4f18dbad6bcb0459513d3fb97a1e39059555f549390de`

Regenerate with:

```bash
# The gradient: x*7, y*15, (x+y)*5 per pixel (row-major, 33x17, binary PPM).
printf 'P6\n33 17\n255\n' > /tmp/grad.ppm
for spec in 2x1:syn-422 1x2:syn-440 4x1:syn-411 4x2:syn-410; do
  cjpeg -quality 80 -sample "${spec%%:*}" -outfile "test-data/synthesized-yuv/${spec##*:}.jpg" /tmp/grad.ppm
done
```
