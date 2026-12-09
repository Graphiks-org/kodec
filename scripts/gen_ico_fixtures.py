#!/usr/bin/env python3
"""Deterministic PNG-payload ICO fixtures for the embedded-PNG decode route.

Writes three files under test-data/images/ (the committed bytes are the pin):

  ico.mixed.ico          two BMP entries (16x16 8-bpp palette, 32x32 32-bpp alpha,
                         hand-built DIBs) plus two PNG entries (64x64, 128x128)
                         whose payloads are Pillow-written PNG images — the writer
                         layout stores the payloads smallest-first after the
                         directory.
  ico.png.truncated.ico  one entry declaring a 64x64 PNG payload; the FILE is cut
                         at 3/5 of the payload, so the directory's bytesInRes
                         extends past end of stream (the entry's window holds only
                         a prefix).
  ico.png.lying.ico      one entry whose directory declaration says 32x32 while the
                         embedded PNG's IHDR declares 64x64 — a complete window
                         (IEND present) whose IDAT carries two valid scanlines and
                         then corrupt image data: the inner image cannot fill the
                         dimensions it declares, and its bytes fail mid-inflate.

The PNG payloads come from Pillow (>= 10; the committed fixture pins the bytes of
the Pillow version that wrote them). The 8-bpp/32-bpp DIB payloads are built
byte-exactly here (BITMAPINFOHEADER + palette + bottom-up XOR + 1-bpp AND mask)
so the small entries' pixels are known without a PNG dependency. Rerun writes
byte-identical files on the same Pillow build; the corpus/expected rows pin the
committed bytes either way.
"""
from __future__ import annotations

import io
import struct
import zlib
from pathlib import Path

import PIL.Image

DEST = Path(__file__).resolve().parents[1] / "test-data" / "images"


def o16(v: int) -> bytes:
    return struct.pack("<H", v)


def o32(v: int) -> bytes:
    return struct.pack("<I", v)


# ── PNG payloads (Pillow) ──────────────────────────────────────────────────────


def png_payload(size: int) -> bytes:
    """A Pillow-written PNG of `size`x`size`: gradients plus a transparent corner.

    R is the horizontal gradient, G the vertical gradient, B = the size (so every
    frame is identifiable from one pixel), A = 255 except a 4x4 transparent block
    at the top-left corner (the alpha-route pin).
    """
    rows = bytearray()
    for y in range(size):
        for x in range(size):
            if x < 4 and y < 4:
                rows += bytes((0, 0, 0, 0))
            else:
                r = (x * 255) // (size - 1)
                g = (y * 255) // (size - 1)
                rows += bytes((r, g, size & 0xFF, 255))
    image = PIL.Image.frombytes("RGBA", (size, size), bytes(rows))
    out = io.BytesIO()
    image.save(out, "png")
    return out.getvalue()


# ── BMP payloads (hand-built DIBs, the ICO-embedded layout) ───────────────────


def bmp_payload_8bpp(size: int, colors: tuple[int, int]) -> bytes:
    """A bare BITMAPINFOHEADER DIB: `size`x`size`, 8-bpp, a 2-color palette, a
    checkerboard XOR plane (bottom-up, alternating the palette indices 0 and 1)
    and an all-0 AND mask."""
    stride = (size + 3) // 4 * 4
    palette = b"".join(bytes((c, c, c, 0)) for c in colors)
    xor = bytearray()
    for file_row in range(size):
        y = size - 1 - file_row
        for x in range(size):
            xor.append(0 if (x + y) % 2 == 0 else 1)
        xor += bytes(stride - size)
    mask_rows = ((size + 31) // 32) * 4
    header = (
        o32(40) + o32(size) + o32(size * 2) + o16(1) + o16(8)
        + o32(0) + o32(0) + o32(0) + o32(0) + o32(2) + o32(0)
    )
    return header + palette + bytes(xor) + bytes(mask_rows * size)


def bmp_payload_32bpp(size: int, blue: int) -> bytes:
    """A bare BITMAPINFOHEADER DIB: `size`x`size`, 32-bpp BGRA with a real alpha
    gradient (bottom-up), and an all-0 AND mask."""
    header = (
        o32(40) + o32(size) + o32(size * 2) + o16(1) + o16(32)
        + o32(0) + o32(0) + o32(0) + o32(0) + o32(0) + o32(0)
    )
    plane = bytearray()
    for file_row in range(size):
        y = size - 1 - file_row
        for x in range(size):
            plane += bytes((blue, (x * 255) // (size - 1), (y * 255) // (size - 1), 255))
    mask_rows = ((size + 31) // 32) * 4
    return header + bytes(plane) + bytes(mask_rows * size)


# ── a hand-built PNG for the lying fixture (Pillow cannot write short data) ────

_CRC_TABLE = None


def _crc32(data: bytes) -> int:
    global _CRC_TABLE
    if _CRC_TABLE is None:
        table = []
        for n in range(256):
            c = n
            for _ in range(8):
                c = (c >> 1) ^ (0xEDB88320 if c & 1 else 0)
            table.append(c)
        _CRC_TABLE = table
    crc = 0xFFFFFFFF
    for b in data:
        crc = _CRC_TABLE[(crc ^ b) & 0xFF] ^ (crc >> 8)
    return crc ^ 0xFFFFFFFF


def png_chunk(kind: bytes, payload: bytes) -> bytes:
    return (
        struct.pack(">I", len(payload)) + kind + payload
        + struct.pack(">I", _crc32(kind + payload))
    )


def lying_png_payload(width: int, height: int, delivered_rows: int) -> bytes:
    """A valid-structure PNG whose IHDR declares `width`x`height` while its IDAT
    carries only `delivered_rows` complete scanlines (each prefixed by its
    filter byte 0) followed by corrupted deflate bytes, then IEND — the inner
    image cannot fill the dimensions it declares and its data fails mid-inflate
    (the native route answers its data error, not a shortage)."""
    def be32(v: int) -> bytes:
        return struct.pack(">I", v)

    ihdr = be32(width) + be32(height) + bytes((8, 6, 0, 0, 0))  # 8-bit RGBA
    stride = width * 4
    raw = b"".join(b"\x00" + bytes(((x * 7) % 256 for x in range(stride)))
                   for _ in range(delivered_rows))
    good = zlib.compress(raw, 9)
    # The corruption flips a byte inside the deflate stream (never in a chunk
    # CRC: the session's PNG route settles a finished zlib stream regardless of
    # its chunk CRC — the observed route behavior this fixture pins is the
    # inflate failure, not a shortage).
    bad = bytearray(good)
    bad[len(bad) // 2] ^= 0xFF
    return (
        bytes((0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        + png_chunk(b"IHDR", ihdr)
        + png_chunk(b"IDAT", bytes(bad))
        + png_chunk(b"IEND", b"")
    )


# ── the ICO assembler ──────────────────────────────────────────────────────────


def ico_file(entries: list[tuple[int, int, bytes]]) -> bytes:
    """An ICONDIR (type 1) whose payloads are laid out sequentially after the
    directory, in the given order."""
    out = io.BytesIO()
    out.write(o16(0))  # reserved
    out.write(o16(1))  # type: icon
    out.write(o16(len(entries)))
    offset = 6 + 16 * len(entries)
    directory = b""
    for width, height, payload in entries:
        directory += (
            o8like(width) + o8like(height) + bytes((0, 0))
            + o16(1) + o16(32)
            + o32(len(payload)) + o32(offset)
        )
        offset += len(payload)
    out.write(directory)
    for _, _, payload in entries:
        out.write(payload)
    return out.getvalue() + b""


def o8like(v: int) -> bytes:
    """The directory's width/height byte: 0 means 256."""
    return bytes((0 if v >= 256 else v,))


def cut(payload: bytes, fraction: tuple[int, int]) -> bytes:
    return payload[: len(payload) * fraction[0] // fraction[1]]


def main() -> int:
    DEST.mkdir(parents=True, exist_ok=True)

    # ico.mixed.ico: BMP 16/32 + PNG 64/128, stored smallest-first.
    mixed = ico_file([
        (16, 16, bmp_payload_8bpp(16, (16, 240))),
        (32, 32, bmp_payload_32bpp(32, 32)),
        (64, 64, png_payload(64)),
        (128, 128, png_payload(128)),
    ])
    (DEST / "ico.mixed.ico").write_bytes(mixed)

    # ico.png.truncated.ico: the directory promises a full 64x64 PNG payload;
    # the file ends at 3/5 of it (the window extends past end of stream).
    payload = png_payload(64)
    directory = (
        o16(0) + o16(1) + o16(1)
        + o8like(64) + o8like(64) + bytes((0, 0)) + o16(1) + o16(32)
        + o32(len(payload)) + o32(22)
    )
    truncated = directory + cut(payload, (3, 5))
    (DEST / "ico.png.truncated.ico").write_bytes(truncated)

    # ico.png.lying.ico: the directory declares 32x32; the embedded PNG's IHDR
    # declares 64x64 and its IDAT carries two scanlines + IEND (a complete
    # window whose inner image cannot fill its declared dimensions).
    lying_payload = lying_png_payload(64, 64, delivered_rows=2)
    directory = (
        o16(0) + o16(1) + o16(1)
        + o8like(32) + o8like(32) + bytes((0, 0)) + o16(1) + o16(32)
        + o32(len(lying_payload)) + o32(22)
    )
    lying = directory + lying_payload
    (DEST / "ico.png.lying.ico").write_bytes(lying)

    for name in ("ico.mixed.ico", "ico.png.truncated.ico", "ico.png.lying.ico"):
        data = (DEST / name).read_bytes()
        print(f"{name}: {len(data)} bytes")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
