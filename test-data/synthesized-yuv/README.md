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
formula, plane sizing, determinism). Regenerate with:

```bash
printf 'P6\n33 17\n255\n' > /tmp/grad.ppm   # + the gradient bytes
for spec in 2x1:syn-422 1x2:syn-440 4x1:syn-411 4x2:syn-410; do
  cjpeg -quality 80 -sample "${spec%%:*}" -outfile "test-data/synthesized-yuv/${spec##*:}.jpg" /tmp/grad.ppm
done
```
