#!/usr/bin/env python3
"""Deterministic row-skip fixtures (the row-skip plan's settle matrix §5.3,
PNG non-interlaced): one tall base image plus byte-exact truncations cut at
source-row boundaries, so the sampled decode's truncation classes are
exercised at exact kept-row boundaries.

This generator assembles the chunks itself — the committed bytes are built
here, byte by byte, not exported from an image library — so every cut is
exactly the prefix the listing below names and every file is reproducible
from this script alone. The zlib stream puts a Z_SYNC_FLUSH boundary after
every filtered row, which makes source rows byte-addressable: a file prefix
ending at a recorded offset inflates to exactly the rows flushed before it.

Writes under test-data/row-skip/ (the committed bytes are the pin):

  tall-base.png       46×10 RGBA (opaque), LCG(7) noise pixels. Tall enough
                      to sample: n = 2 keeps rows 1,3,5,7,9 (23×5), n = 3
                      keeps rows 1,4,7 (15×4... see below — 15×3 with the
                      walk's rounded width (46+1)/3 = 15, height (10+1)/3 = 3
                      — kept rows phase_coord: 1, 4, 7). The tail source rows
                      8,9 sit AFTER the last kept row: the queue-truth class
                      has real rows to skip.
  tall-cut-r0.png     the prefix through source row 0's flush: before
                      phaseCoord(0) = 1 — TRUNCATED, decoded = 0.
  tall-cut-r3.png     the prefix through source row 3's flush: kept row 1
                      done, kept row 3... (n = 2: rows 1,3 done → decoded 2,
                      the mid-stream class; n = 3: row 1 done → decoded 1).
  tall-cut-r4.png     the prefix through source row 4's flush (n = 3: rows
                      1,4 done → decoded 2 = dy+1, the mid-stream class).
  tall-cut-r7.png     the prefix through source row 7's flush: every kept
                      row (n = 3) is materialized (decoded = 3 = outH) but
                      the queue rows 8,9 are missing — the QUEUE-TRUTH pin:
                      TRUNCATED, never a false FRAME_DONE.
  tall-corrupt-mid.png the container's pixel stream SPLIT into two IDAT
                      chunks at source row 6's flush boundary, with the
                      FIRST IDAT's chunk CRC corrupted (the payload bytes
                      intact, so rows 0..6 inflate cleanly; the CRC verdict
                      is libpng's PNG_CRC_ERROR_QUIT at the chunk end).
                      The verdict fires BETWEEN kept rows 4 and 7 (n = 3):
                      CORRUPT, decoded = 2 — the corruption class of the
                      settle matrix, whose decoded count only ever holds
                      kept rows.

The zlib death class is deliberately NOT used for corruption: libpng 1.6
defaults a mid-IDAT zlib error to a BENIGN warning (pngread.c arms
PNG_FLAG_BENIGN_ERRORS_WARN for read structs), so a corrupted deflate
stream truncates rather than corrupts — the committed truncation fixtures
already pin that class honestly.

Rerun writes byte-identical files (the zlib output is pinned by the
committed bytes, exactly like every other generated fixture here).
"""
from __future__ import annotations

import struct
import zlib
from pathlib import Path

DEST = Path(__file__).resolve().parents[1] / "test-data" / "row-skip"

SIGNATURE = b"\x89PNG\r\n\x1a\n"

WIDTH = 46
HEIGHT = 10


def o32(v: int) -> bytes:
    return struct.pack(">I", v)


def chunk(ctype: bytes, payload: bytes) -> bytes:
    """One PNG chunk in the libpng layout: length, type, payload, CRC."""
    return (o32(len(payload)) + ctype + payload +
            struct.pack(">I", zlib.crc32(ctype + payload) & 0xFFFFFFFF))


def ihdr(w: int, h: int) -> bytes:
    """13-byte IHDR: 8-bit truecolor RGB (color type 2 — the decode ADDS
    alpha 255, so the fixture pins the OPAQUE prefill class of the settle
    matrix; an RGBA color type would pin the transparent-zero class), non-
    interlaced."""
    return struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)


def noise_row(y: int) -> bytes:
    """Filtered RGB row: filter byte 0 + LCG(7) seeded per row, so every
    pixel is deterministic and position-dependent."""
    state = (7 * 65537 + y * 2654435761) & 0xFFFFFFFF
    row = bytearray([0])
    for _ in range(WIDTH * 3):
        state = (state * 1664525 + 1013904223) & 0xFFFFFFFF
        row.append((state >> 24) & 0xFF)
    return bytes(row)


def idat_with_row_boundaries() -> tuple[bytes, list[int]]:
    """The IDAT payload: one zlib stream with a Z_SYNC_FLUSH boundary after
    every row. Returns the payload and the payload offsets after each row's
    flush — a file cut at signature+IHDR+len+4+limited payload inflates to
    exactly that many rows."""
    compressor = zlib.compressobj(9, zlib.DEFLATED, 15)
    payload = bytearray(compressor.compress(b""))  # the zlib header
    offsets = []
    for y in range(HEIGHT):
        payload += compressor.compress(noise_row(y))
        payload += compressor.flush(zlib.Z_SYNC_FLUSH)
        offsets.append(len(payload))
    payload += compressor.flush(zlib.Z_FINISH)
    return bytes(payload), offsets


def container(idat_payload: bytes) -> bytes:
    """The whole container: signature, IHDR, one IDAT, IEND."""
    return (SIGNATURE + chunk(b"IHDR", ihdr(WIDTH, HEIGHT)) +
            chunk(b"IDAT", idat_payload) + chunk(b"IEND", b""))


def prefix_through_row(idat_payload: bytes, offsets: list[int], row: int) -> bytes:
    """The container prefix through source row [row]'s flushed bytes: the
    IDAT chunk header, the payload's first offsets[row] bytes, nothing else
    (no CRC, no IEND — a truncated container)."""
    head = SIGNATURE + chunk(b"IHDR", ihdr(WIDTH, HEIGHT))
    idat_header = o32(len(idat_payload)) + b"IDAT"
    return head + idat_header + idat_payload[:offsets[row]]


def main() -> None:
    DEST.mkdir(parents=True, exist_ok=True)
    payload, offsets = idat_with_row_boundaries()

    files = {
        "tall-base.png": container(payload),
        "tall-cut-r0.png": prefix_through_row(payload, offsets, 0),
        "tall-cut-r3.png": prefix_through_row(payload, offsets, 3),
        "tall-cut-r4.png": prefix_through_row(payload, offsets, 4),
        "tall-cut-r7.png": prefix_through_row(payload, offsets, 7),
    }

    # The corruption class (the settle matrix's last column): the pixel
    # stream split into two IDAT chunks at source row 6's flush boundary,
    # the FIRST chunk carrying a corrupted CRC (its payload bytes intact —
    # rows 0..6 inflate cleanly, then libpng's PNG_CRC_ERROR_QUIT fires at
    # the chunk end, between kept rows 4 and 7 at n = 3: CORRUPT with
    # decoded = 2). A corrupted deflate stream is NOT this class: libpng
    # 1.6 defaults a mid-IDAT zlib error to a benign warning (a
    # truncation), so the chunk-CRC route is the honest corruption class.
    split = offsets[6]
    def bad_crc_chunk(ctype: bytes, payload: bytes) -> bytes:
        crc = (zlib.crc32(ctype + payload) & 0xFFFFFFFF) ^ 0x5A5A5A5A
        return o32(len(payload)) + ctype + payload + struct.pack(">I", crc)
    files["tall-corrupt-mid.png"] = (
        SIGNATURE + chunk(b"IHDR", ihdr(WIDTH, HEIGHT)) +
        bad_crc_chunk(b"IDAT", payload[:split]) +
        chunk(b"IDAT", payload[split:]) +
        chunk(b"IEND", b""))

    for name, data in files.items():
        (DEST / name).write_bytes(data)
        print(f"{name}: {len(data)} bytes")


if __name__ == "__main__":
    main()
