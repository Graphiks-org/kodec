#!/usr/bin/env python3
"""Deterministic animated-PNG (APNG) fixtures, hand-assembled chunk by chunk.

This generator assembles the chunks itself — the committed bytes are built
here, byte by byte, not exported from an image library — so every malformation
is exactly the bytes the listing below names and every file is reproducible
from this script alone. The chunk layout follows libpng's: signature, IHDR, the
animation header (acTL) before IDAT, the first frame's fcTL before IDAT,
the IDAT datastream of the base image, then per additional frame one fcTL
plus its fdAT datastream, and IEND. Every chunk carries the standard CRC-32
over type+payload. All pixel payloads are filtered raw RGBA rows (filter
byte 0 per row) compressed with zlib level 9.

Writes under test-data/images/ (the committed bytes are the pin):

  png.anim.two.png            2 frames, num_plays 0 (infinite). Frame 0 is
                              the full canvas (dispose 0, blend 0, 100 ms),
                              frame 1 a sub-rect at (4,4) 8x8 (dispose 0,
                              blend 0, 250 ms).
  png.anim.three.png          3 frames, num_plays 2. Frame 0 full canvas
                              (dispose 0, blend 0, 100 ms); frame 1 the top
                              half (dispose 1 BACKGROUND, blend 1 OVER,
                              delay 1/0 — a denominator 0 reads as 100 per
                              the APNG convention, so 10 ms); frame 2 a
                              rect at (2,2) 8x8 (dispose 2 PREVIOUS,
                              blend 1, 70 ms).
  png.anim.plays7.png         2 frames, num_plays 7; frame 1 rect (2,3)
                              6x6, dispose 1, blend 1, 50 ms.
  png.anim.statictwin.png     the same base image as png.anim.two.png as a
                              PLAIN PNG (no acTL/fcTL/fdAT): the static
                              invariance twin.
  png.anim.nofctl.png         an acTL (num_frames 1) and a decodable IDAT
                              but NO fcTL anywhere: an animation that
                              declares itself and then carries no frame.
  png.anim.seqgap.png         2 frames whose second datastream's fdAT
                              sequence number jumps (7 instead of 2).
  png.anim.lying.more.png     num_frames 2 declared, THREE fcTL frames
                              carried: the lie is provable at the third
                              fcTL.
  png.anim.lying.fewer.png    num_frames 3 declared, TWO fcTL frames and a
                              complete container (IEND): the lie is only
                              provable once the stream ends.
  png.anim.truncated.png      png.anim.two.png cut mid-fdAT of frame 1:
                              the container ends without IEND. The cut
                              point is chosen so the partial datastream
                              inflates exactly 3 of the frame's 8 rows.
  png.anim.interlaced.png     a valid animation whose IHDR declares Adam7
                              interlacing (the IHDR byte only — the
                              datastream is the same plain filtered rows as
                              the static twin's): outside the managed decode
                              scope (the decoder refuses it up front, never
                              decodes it).
  png.anim.palette.png        a valid animation over an 8-bpp PALETTE base
                              image (PLTE before IDAT): the frames'
                              datastreams inherit the palette, so every
                              frame decodes through palette_to_rgb.
  png.anim.trns.png           the same palette animation with a tRNS chunk
                              (per-entry alpha 0/128/255/255): pins the
                              alpha the fdAT frames must carry.
  png.anim.stillonly.png      num_frames 1 with the default image as the
                              sole frame (fcTL 0 before IDAT, no fdAT): a
                              valid single-frame APNG. The fcTL carries
                              dispose_op PREVIOUS — the spec normalizes
                              the first fcTL's PREVIOUS to BACKGROUND,
                              which the decoder pins.
  png.anim.defaultimage.png   the stillonly sibling with an explicit declared
                              duration: the same single-frame first layout,
                              its fcTL declaring delay 1/1 (1000 ms) — the
                              one-frame first-layout duration the public
                              session must carry (the C2 pin).
  png.anim.staticnotframe.png the default image NOT part of the animation
                              (the spec's second layout): acTL, IDAT,
                              then fcTL 0 + one fdAT for the sole frame.
  png.anim.hugeframes.png     num_frames = 2^32-1: above the spec's
                              unsigned-int range (0..2^31-1) and beyond
                              the ABI's int32 — refused as malformed.

Rerun writes byte-identical files (the zlib output is pinned by the
committed bytes, exactly like every other generated fixture here).
"""
from __future__ import annotations

import struct
import zlib
from pathlib import Path

DEST = Path(__file__).resolve().parents[1] / "test-data" / "images"

SIGNATURE = b"\x89PNG\r\n\x1a\n"

# Per-frame tint added to the deterministic noise, so every frame's pixels
# differ from the base image and from each other. Index 0 is only used by
# the default-not-frame layout (its fdAT frame must be distinguishable
# from the default image).
TINTS = {0: (90, 150, 30), 1: (60, 20, 200), 2: (200, 40, 30)}


def o32(v: int) -> bytes:
    return struct.pack(">I", v)


def o16(v: int) -> bytes:
    return struct.pack(">H", v)


def chunk(ctype: bytes, payload: bytes) -> bytes:
    """One PNG chunk in the libpng layout: length, type, payload, CRC."""
    return (o32(len(payload)) + ctype + payload +
            struct.pack(">I", zlib.crc32(ctype + payload) & 0xFFFFFFFF))


def noise_rows(width: int, height: int, tint: tuple[int, int, int]) -> list[bytes]:
    """Filtered RGBA rows: filter byte 0 + LCG(42) noise shifted by the tint."""
    state = 42
    out = []
    for _ in range(height):
        row = bytearray([0])
        for _ in range(width):
            state = (state * 1664525 + 1013904223) & 0xFFFFFFFF
            row.append(((state >> 24) + tint[0]) & 0xFF)
            row.append(((state >> 16) + tint[1]) & 0xFF)
            row.append(((state >> 8) + tint[2]) & 0xFF)
            row.append(0xFF)
        out.append(bytes(row))
    return out


def rect_rows(x: int, y: int, w: int, h: int, tint: tuple[int, int, int]) -> bytes:
    """The frame's own rows: w-pixel slices of the (x+w)x(y+h) noise field,
    re-filtered (filter byte 0 at the head of every frame row)."""
    field = noise_rows(x + w, y + h, tint)
    rows = bytearray()
    for row in field[y:y + h]:
        rows.append(0)
        rows.extend(row[1 + x * 4:1 + (x + w) * 4])
    return bytes(rows)


def ihdr(w: int, h: int, interlace: int = 0, color: int = 6, depth: int = 8) -> bytes:
    return o32(w) + o32(h) + bytes([depth, color, 0, 0, interlace])


# The 4-entry palette of the palette fixtures: distinct, recognizable RGBs.
PALETTE = [(250, 0, 0), (0, 250, 0), (0, 0, 250), (250, 250, 0)]
# Per-entry alpha of the tRNS fixture: index 0 is fully transparent, index 1
# half — the alpha pin.
TRNS_ALPHA = bytes([0, 128, 255, 255])


def palette_index(x: int, y: int) -> int:
    """The deterministic index rule of the palette fixtures."""
    return (x + y) % len(PALETTE)


def palette_rows(x0: int, y0: int, w: int, h: int) -> bytes:
    """Filtered 8-bpp index rows for the rect at (x0, y0) size w×h (the
    indices are computed in absolute canvas coordinates)."""
    rows = bytearray()
    for row in range(h):
        rows.append(0)
        for col in range(w):
            rows.append(palette_index(x0 + col, y0 + row))
    return bytes(rows)


def plte() -> bytes:
    out = bytearray()
    for r, g, b in PALETTE:
        out += bytes([r, g, b])
    return bytes(out)


def fctl(seq: int, x: int, y: int, w: int, h: int,
         delay_num: int, delay_den: int, dispose: int, blend: int) -> bytes:
    return (o32(seq) + o32(w) + o32(h) + o32(x) + o32(y) +
            o16(delay_num) + o16(delay_den) + bytes([dispose, blend]))


# Frame specs: (x, y, w, h, delay_num, delay_den, dispose_op, blend_op).
FULL = (0, 0, 12, 12, 10, 100, 0, 0)
TWO = [FULL, (4, 4, 8, 8, 25, 100, 0, 0)]
THREE = [FULL, (0, 0, 12, 6, 1, 0, 1, 1), (2, 2, 8, 8, 7, 100, 2, 1)]
PLAYS7 = [(0, 0, 12, 12, 30, 100, 0, 0), (2, 3, 6, 6, 5, 100, 1, 1)]


def build(canvas, frames=None, num_plays=0, interlace=0, declare_frames=None,
          declare_actl=False, frame1_seq=None, cut_frame1_data_at=None,
          palette=False, trns=False, default_not_frame=False) -> bytes:
    """Assemble one file.

    frames: the frame spec list, or None for a plain PNG (or, with
      declare_actl, a declared animation carrying no fcTL at all).
    declare_frames: override the acTL's num_frames (the lying-acTL shapes).
    frame1_seq: rewrite frame 1's fdAT sequence number (the gap shape).
    cut_frame1_data_at: keep only the first N bytes of frame 1's compressed
      datastream and end the file there (the truncated-mid-fdAT shape).
    palette/trns: an 8-bpp palette base (PLTE, optionally tRNS) whose
      frames carry index rows.
    default_not_frame: the default image is NOT part of the animation (the
      spec's second layout): the IDAT comes before every fcTL, and the
      sole frame is an fdAT frame (num_frames forced to 1).
    """
    w, h = canvas
    color = 3 if palette else 6
    out = bytearray(SIGNATURE)
    out += chunk(b"IHDR", ihdr(w, h, interlace, color=color))
    if palette:
        out += chunk(b"PLTE", plte())
        if trns:
            out += chunk(b"tRNS", TRNS_ALPHA)
    if frames is not None or declare_actl:
        declared = len(frames) if frames is not None else 1
        if declare_frames is not None:
            declared = declare_frames
        out += chunk(b"acTL", o32(declared) + o32(num_plays))
    if palette:
        base = bytearray(palette_rows(0, 0, w, h))
    else:
        base = bytearray()
        for row in noise_rows(w, h, (0, 0, 0)):
            base.extend(row)
    seq = 0
    if frames and not default_not_frame:
        f0 = frames[0]
        out += chunk(b"fcTL", fctl(0, f0[0], f0[1], f0[2], f0[3], f0[4], f0[5], f0[6], f0[7]))
        seq = 1
    out += chunk(b"IDAT", zlib.compress(bytes(base), 9))
    for index, spec in enumerate(frames or []):
        if index == 0 and not default_not_frame:
            continue  # frame 0's fcTL and IDAT are written above
        x, y, fw, fh, dnum, dden, dispose, blend = spec
        if palette:
            data = zlib.compress(palette_rows(x, y, fw, fh), 9)
        else:
            data = zlib.compress(rect_rows(x, y, fw, fh, TINTS.get(index, (0, 0, 0))), 9)
        if cut_frame1_data_at is not None and index == 1:
            data = data[:cut_frame1_data_at]
        out += chunk(b"fcTL", fctl(seq, x, y, fw, fh, dnum, dden, dispose, blend))
        seq += 1
        out += chunk(b"fdAT", o32(seq if frame1_seq is None or index != 1 else frame1_seq) + data)
        seq += 1
    if cut_frame1_data_at is None:
        out += chunk(b"IEND", b"")
    return bytes(out)


def main() -> None:
    DEST.mkdir(parents=True, exist_ok=True)
    fixtures = {
        "png.anim.two.png": build((12, 12), TWO, num_plays=0),
        "png.anim.three.png": build((12, 12), THREE, num_plays=2),
        "png.anim.plays7.png": build((12, 12), PLAYS7, num_plays=7),
        # The static twin: frame 0's image, no animation chunks at all.
        "png.anim.statictwin.png": build((12, 12)),
        # Review-focus malformations: a declared animation without frames,
        # a datastream sequence gap, an acTL lying in both directions.
        "png.anim.nofctl.png": build((12, 12), declare_actl=True),
        "png.anim.seqgap.png": build((12, 12), TWO, num_plays=0, frame1_seq=7),
        "png.anim.lying.more.png": build((12, 12), THREE, num_plays=0, declare_frames=2),
        "png.anim.lying.fewer.png": build((12, 12), TWO, num_plays=0, declare_frames=3),
        # The IHDR declares Adam7 interlacing (the byte only — the datastream
        # stays the plain filtered rows): a valid animation outside the
        # managed pixel-format scope (the decoder refuses it up front).
        "png.anim.interlaced.png": build((12, 12), TWO, num_plays=0, interlace=1),
        # The palette and tRNS fixtures: a valid animation over an 8-bpp
        # palette base (PLTE inherited by every frame; tRNS pins the alpha).
        "png.anim.palette.png": build((12, 12), TWO, num_plays=1, palette=True),
        "png.anim.trns.png": build((12, 12), TWO, num_plays=1, palette=True, trns=True),
        # num_frames 1 with the default image as the sole frame (fcTL 0
        # before IDAT, no fdAT): a valid single-frame APNG. The fcTL
        # carries dispose_op PREVIOUS — the spec normalizes the first
        # fcTL's PREVIOUS to BACKGROUND, which the decoder pins.
        "png.anim.stillonly.png": build((12, 12), [(0, 0, 12, 12, 0, 0, 2, 0)], num_plays=1),
        # The stillonly sibling with an EXPLICIT declared duration: num_frames
        # 1, the default image the sole frame (fcTL 0 before IDAT, no fdAT),
        # the fcTL declaring delay 1/1 — 1000 ms (the C2 fill's pin: the
        # one-frame first-layout duration the public session must carry).
        "png.anim.defaultimage.png": build((12, 12), [(0, 0, 12, 12, 1, 1, 0, 0)], num_plays=0),
        # The default image NOT part of the animation (the spec's second
        # layout): IDAT first, then fcTL 0 + one fdAT for the sole frame.
        "png.anim.staticnotframe.png": build(
            (12, 12), [(0, 0, 12, 6, 10, 100, 0, 0)],
            num_plays=1, default_not_frame=True),
        # num_frames above the spec's unsigned-int range (0..2^31-1) and
        # beyond the ABI's int32: refused as malformed.
        "png.anim.hugeframes.png": build((12, 12), declare_actl=True,
                                         declare_frames=0xFFFFFFFF),
    }
    # The truncated shape: find the cut of frame 1's compressed datastream
    # that inflates to exactly 3 of its 8 rows (a deterministic pin).
    data = zlib.compress(rect_rows(4, 4, 8, 8, TINTS[1]), 9)
    cut = None
    for n in range(1, len(data)):
        try:
            out = zlib.decompressobj().decompress(data[:n])
        except zlib.error:
            continue
        row_bytes = 8 * 4 + 1
        if len(out) >= 3 * row_bytes and len(out) < 4 * row_bytes:
            cut = n
            break
    if cut is None:
        raise SystemExit("no 3-row cut found")
    fixtures["png.anim.truncated.png"] = build((12, 12), TWO, num_plays=0,
                                               cut_frame1_data_at=cut)
    for name, payload in fixtures.items():
        (DEST / name).write_bytes(payload)
        print(f"{name}: {len(payload)} bytes")


if __name__ == "__main__":
    main()
