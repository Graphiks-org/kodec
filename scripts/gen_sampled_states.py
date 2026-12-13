#!/usr/bin/env python3
"""Generates test-data/sampled-decode/{fixtures.tsv,states.tsv}.

The state table of the sampled-decode arbitration: every covered state is one
(fixture, request target, frame) triple with the reference walk's decoded size,
the per-format delivery, the arbitration parity class, the content-independent
divergence measurement, and the golden discipline (a pixels file at or under
64 KiB, the SHA-256 column beyond, filled by the arbitration suite's first
run).

The walk mirrored here is kodec's integer walk (Resampler.computeSampleSize,
the verified port of the predecessor's sample-size selection); the nearest
pick measured here is the predecessor's float32 primitive vs kodec's exact
rational — both content-independent, so this offline measurement matches the
suite's.
"""
from __future__ import annotations

import math
import struct
from pathlib import Path

TEST_DATA = Path(__file__).resolve().parent.parent / "test-data"
ROUND = TEST_DATA / "sampled-decode"

GOLDEN_MAX_BYTES = 65536  # the frozen pixels files: outputs at or under 64 KiB


def f32(x: float) -> float:
    return struct.unpack("f", struct.pack("f", x))[0]


def pick_float(index: int, dst: int, source: int) -> int:
    """The predecessor's nearest pick: ceil((d + 0.5f) * (1f / (dst/src))) - 1."""
    inv = f32(1.0 / f32(dst / source))
    return math.ceil(f32(f32(index + 0.5) * inv)) - 1


def pick_int(index: int, dst: int, source: int) -> int:
    """kodec's exact rational: ceil((2d+1) * src / (2 dst)) - 1."""
    return ((2 * index + 1) * source + 2 * dst - 1) // (2 * dst) - 1


def rounded(dim: int, n: int) -> int:
    q, r = divmod(dim, n)
    return max(1, q + 1 if r >= n - r else q)


def walk(sw: int, sh: int, tw: int, th: int) -> int:
    """kodec's integer walk (the port of the predecessor's selection)."""
    if tw == sw and th == sh:
        return 1
    if sw < tw or sh < th:
        return 1
    tw, th = max(tw, 1), max(th, 1)
    n = min(sw // tw, sh // th)
    cw, ch = rounded(sw, n), rounded(sh, n)
    if (cw, ch) == (tw, th):
        return n
    if (cw, ch) == (sw, sh) or n == 1:
        return 1
    if cw > tw and ch > th:
        while True:
            sw2, sh2 = rounded(sw, n + 1), rounded(sh, n + 1)
            if (sw2, sh2) == (tw, th):
                return n + 1
            if (sw2, sh2) == (cw, ch) or sw2 < tw or sh2 < th:
                return n
            n += 1
            cw, ch = sw2, sh2
    if cw >= tw and ch >= th:
        return n
    while n > 2:
        bw, bh = rounded(sw, n - 1), rounded(sh, n - 1)
        if (bw, bh) == (tw, th) or (bw >= tw and bh >= th):
            return n - 1
        n -= 1
    return 1


# The fixtures: (id, file, format, width, height, frames, capture id or "-").
# The capture id names the row of test-data/capture-2026-11 (frames.tsv) that
# pins the full-frame bytes; "-" = kodec-full (no frozen predecessor oracle
# for the full frame); a leading "!" on the capture id = the capture row
# exists but kodec's full decode documents a named delta against it (the
# binding's parity-suite tolerance buckets — the F1/m1 32-bpp BMP alpha+mask
# class): the recipe applies to kodec's full decode there.
FIXTURES = [
    ("flightAnim",     "capture-2026-11/inputs/flightAnim.gif", "GIF", 320, 240, list(range(60)), "gif-flightAnim"),
    ("test640x479",    "capture-2026-11/inputs/test640x479.gif", "GIF", 640, 479, list(range(4)), "gif-test640x479"),
    ("colorTables",    "capture-2026-11/inputs/colorTables.gif", "GIF", 640, 400, [0, 1], "gif-colorTables"),
    ("alphabetAnim",   "capture-2026-11/inputs/alphabetAnim.gif", "GIF", 100, 100, list(range(12)), "gif-alphabetAnim"),
    ("required",       "capture-2026-11/inputs/required.gif", "GIF", 100, 100, list(range(7)), "gif-required"),
    ("randPixelsAnim2", "capture-2026-11/inputs/randPixelsAnim2.gif", "GIF", 8, 8, list(range(4)), "gif-randPixelsAnim2"),
    ("xOffsetTooBig",  "capture-2026-11/inputs/xOffsetTooBig.gif", "GIF", 100, 90, [0, 1], "gif-xOffsetTooBig"),
    ("gif-transparent-index", "capture-2026-11/inputs/gif-transparent-index.gif", "GIF", 4, 2, [0, 1], "gif-gif-transparent-index"),
    ("color_wheel",    "capture-2026-11/inputs/color_wheel.gif", "GIF", 128, 128, [0], "gif-color_wheel"),
    ("box",            "capture-2026-11/inputs/box.gif", "GIF", 200, 55, [0], "gif-box"),
    ("randPixels",     "capture-2026-11/inputs/randPixels.gif", "GIF", 8, 8, [0], "gif-randPixels"),
    ("out-of-palette", "capture-2026-11/inputs/out-of-palette.gif", "GIF", 2, 2, [0], "gif-out-of-palette"),
    ("randPixelsBmp",  "capture-2026-11/inputs/randPixels.bmp", "BMP", 8, 8, [0], "bmp-randPixels"),
    ("rgb24prof",      "capture-2026-11/inputs/rgb24prof.bmp", "BMP", 127, 64, [0], "bmp-rgb24prof"),
    ("bmp32x32",       "capture-2026-11/inputs/bmp-size-32x32-8bpp.bmp", "BMP", 32, 32, [0], "bmp-bmp-size-32x32-8bpp"),
    ("bmp32bppTopdown", "capture-2026-11/inputs/32bpp-topdown-320x240.bmp", "BMP", 320, 240, [0], "!bmp-32bpp-topdown-320x240"),
    ("mandrill512png", "sampled-decode/inputs/mandrill_512.png", "PNG", 512, 512, [0], "-"),
    ("babyTux",        "sampled-decode/inputs/baby_tux.png", "PNG", 240, 246, [0], "-"),
    ("yellowRose",     "sampled-decode/inputs/yellow_rose.png", "PNG", 400, 301, [0], "-"),
    ("mandrillWbmp",   "sampled-decode/inputs/mandrill.wbmp", "WBMP", 512, 512, [0], "-"),
    ("mandrillQ075",   "sampled-decode/inputs/mandrill_512_q075.jpg", "JPEG", 512, 512, [0], "-"),
    ("mandrillH1v1",   "capture-2026-11/inputs/mandrill_h1v1.jpg", "JPEG", 512, 512, [0], "jpeg-mandrill_h1v1"),
    ("colorWheelJpg",  "capture-2026-11/inputs/color_wheel.jpg", "JPEG", 128, 128, [0], "jpeg-color_wheel"),
    ("colorWheelIco",  "capture-2026-11/inputs/color_wheel.ico", "ICO", 128, 128, [0], "!ico-color_wheel"),
    ("icoOversized",   "capture-2026-11/inputs/ico_oversized_512x384.ico", "ICO", 512, 384, [0], "ico-ico_oversized_512x384"),
    ("icoMixed",       "images/ico.mixed.ico", "ICO", 128, 128, [0], "-"),
    ("apngStaticTwin", "images/png.anim.statictwin.png", "PNG", 12, 12, [0], "-"),
    ("apngStillOnly",  "images/png.anim.stillonly.png", "PNG", 12, 12, [0], "-"),
    ("pngInterlaced",  "images/png.interlaced.png", "PNG", 6, 2, [0], "-"),
    ("stoplightH",     "capture-2026-11/inputs/stoplight_h.webp", "WEBP", 11, 29, [0, 1, 2], "webp-stoplight_h"),
    ("requiredWebp",   "capture-2026-11/inputs/required.webp", "WEBP", 100, 100, list(range(7)), "webp-required"),
]

# The named sizes of the predecessor arbitration (the documented pins).
NAMED: dict[str, list[tuple[int, int]]] = {
    "flightAnim": [(27, 19), (29, 22), (107, 80), (160, 120), (80, 60), (40, 30)],
    "test640x479": [(320, 239), (320, 240)],
    "mandrill512png": [(256, 256)],
    "mandrillQ075": [(256, 256), (171, 171), (130, 130)],
    "mandrillH1v1": [(256, 256), (171, 171), (130, 130)],
    "mandrillWbmp": [(256, 256)],
}

GIF_SWEEP = range(2, 21)          # the size sweep of the animated route
GIF_VARIANT = range(2, 14)        # the -1 variants (walk-boundary richness)
STILL_SWEEP = range(2, 9)         # the size sweep of the still routes
JPEG_SWEEP = range(2, 5)


def sweep(width: int, height: int, ns: range, variants: range | None) -> list[tuple[int, int]]:
    targets = {(width // n, height // n) for n in ns}
    if variants:
        targets |= {(width // n - 1, height // n - 1) for n in variants}
    return sorted(t for t in targets if t[0] > 0 and t[1] > 0)


def main() -> None:
    ROUND.mkdir(parents=True, exist_ok=True)
    (ROUND / "pixels").mkdir(exist_ok=True)

    fixtures_header = "id\tfile\tformat\twidth\theight\tframes\treference"
    fixtures_rows = []
    for fid, file, fmt, w, h, frames, ref in FIXTURES:
        if ref == "-":
            reference = "kodec-full"
        elif ref.startswith("!"):
            reference = "kodec-delta"
        else:
            reference = "capture-2026-11"
        fixtures_rows.append(f"{fid}\t{file}\t{fmt}\t{w}\t{h}\t{len(frames)}\t{reference}")
    (ROUND / "fixtures.tsv").write_text(
        "\n".join([fixtures_header] + fixtures_rows) + "\n", encoding="utf-8")

    header = ("id\tfile\tformat\tframe\ttarget_w\ttarget_h\tout_w\tout_h\tdelivery\t"
              "reference\tparity\tdivergence\tgolden\tsha256\tcorpus")
    rows: list[str] = []
    corpus_taken: dict[str, bool] = {}
    for fid, file, fmt, w, h, frames, ref in FIXTURES:
        if ref == "-" or ref.startswith("!"):
            reference = "kodec-full"
        else:
            reference = "capture-2026-11"
        targets = NAMED.get(fid, [])
        if fmt == "GIF":
            targets = sorted(set(targets) | set(sweep(w, h, GIF_SWEEP, GIF_VARIANT)))
        elif fmt == "WEBP":
            targets = [(max(1, w // 2), max(1, h // 2)), (w, h)]
        elif fmt == "JPEG":
            targets = sorted(set(targets) | set(sweep(w, h, JPEG_SWEEP, None)))
        else:
            targets = sorted(set(targets) | set(sweep(w, h, STILL_SWEEP, None)))
        for frame in frames:
            for (tw, th) in targets:
                if fmt == "WEBP":
                    delivery, ow, oh, parity, divergence = "identity", w, h, "byte", "-"
                elif fmt == "JPEG":
                    n = walk(w, h, tw, th)
                    ow, oh = rounded(w, n), rounded(h, n)
                    delivery, parity, divergence = "native-scaled", "native-mechanism", "-"
                else:
                    n = walk(w, h, tw, th)
                    ow, oh = rounded(w, n), rounded(h, n)
                    if n == 1 and (ow, oh) == (w, h):
                        continue  # the identity walk: no gather (the WebP rows carry the class)
                    if fmt == "GIF":
                        delivery = "nearest"
                        dx = sum(1 for x in range(ow) if pick_float(x, ow, w) != pick_int(x, ow, w))
                        dy = sum(1 for y in range(oh) if pick_float(y, oh, h) != pick_int(y, oh, h))
                        if dx or dy:
                            parity = "integer-pick"
                            divergence = f"float32-pick dx={dx} dy={dy}"
                        else:
                            parity, divergence = "byte", "-"
                    else:
                        delivery = "phase"
                        fw, fh = w // n, h // n
                        if (ow, oh) != (fw, fh):
                            parity = "rounded-tail"
                            tail = ("+1w" if ow != fw else "") + ("+1h" if oh != fh else "")
                            divergence = f"rounded-tail {tail}"
                        else:
                            parity, divergence = "byte", "-"
                out_bytes = ow * oh * 4
                sid = f"{fid}-f{frame}-t{tw}x{th}"
                golden = f"sampled-decode/pixels/{sid}.rgba" if out_bytes <= GOLDEN_MAX_BYTES else "-"
                mark = frame == frames[0] and (
                    (tw, th) in NAMED.get(fid, []) or not corpus_taken.get(fid))
                if mark:
                    corpus_taken[fid] = True
                corpus = "1" if mark else "0"
                rows.append(
                    f"{sid}\t{file}\t{fmt}\t{frame}\t{tw}\t{th}\t{ow}\t{oh}\t{delivery}\t"
                    f"{reference}\t{parity}\t{divergence}\t{golden}\t-\t{corpus}")
    (ROUND / "states.tsv").write_text("\n".join([header] + rows) + "\n", encoding="utf-8")
    print(f"fixtures: {len(FIXTURES)}; states: {len(rows)}")
    by_parity: dict[str, int] = {}
    for row in rows:
        by_parity[row.split("\t")[10]] = by_parity.get(row.split("\t")[10], 0) + 1
    print("parity classes:", by_parity)


if __name__ == "__main__":
    main()
