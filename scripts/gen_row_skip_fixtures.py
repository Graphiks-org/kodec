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

── Task 2 (the Adam7 + APNG fixtures) ──────────────────────────────

  adam7-base.png      the SAME 46×10 RGBA LCG(7) image as tall-base, but
                      INTERLACED (Adam7, IHDR interlace 1): the zlib stream
                      carries the seven passes' rows, one Z_SYNC_FLUSH
                      boundary after every PASS row — 20 pass rows here
                      (p0:2, p1:2, p2:1, p3:3, p4:2, p5:5, p6:5) — so pass
                      rows are byte-addressable and the cuts land exactly
                      where the progressive reader's firing model says.
                      Filter 0 (None) on every pass row (valid Adam7: the
                      filter state resets per pass).
  adam7-cut-p0.png    the prefix through pass 0 row y=0's flush: pass 0
                      fires rows 0..7 (its 8-row block) but rows_complete_
                      counts PASS-6 fires only — decoded = 0 with pass-0
                      partial pixels already in the kept rows (the §5.3
                      Adam7 "before phaseCoord(0)" class).
  adam7-cut-p5.png    the prefix through pass 5 row y=4's flush: every
                      pass 0..5 has fired up to row 4, pass 6 never
                      starts — TRUNCATED, decoded = 0, the partial pixels
                      of ALL passes 0..5 present in the kept rows.
  adam7-cut-p6-mid.png  the prefix through pass 6 row y=3's flush: the
                      pass-6 fires so far are rows 0..4 (the case-5 tail
                      NULL at row 0, then data/NULL pairs) — decoded
                      counts the kept rows below 5 (n=3: rows 1,4 → 2).
  adam7-cut-p6-tail.png the prefix through pass 6 row y=7's flush: fires
                      rows 0..8 — EVERY kept row at n=3 (1,4,7) has its
                      pass-6 slot (decoded = 3 = outH) but row 9 never
                      fired, rows_complete_ = 9 < 10 — THE QUEUE TRUTH:
                      TRUNCATED, never a false DONE.
  adam7-corrupt-mid.png the pixel stream SPLIT into two IDAT chunks after
                      pass 6 row y=5's flush, the FIRST chunk's CRC
                      corrupted (the task-1 mechanism: PNG_CRC_ERROR_QUIT
                      fires at the chunk end — rows 0..6 have fired, so
                      n=3 reads CORRUPT with decoded = 2, the corruption
                      class whose count only ever holds kept rows).

  apng-base.png       a two-frame APNG on a 12×12 canvas (png.anim.two's
                      layout: fcTL 0 before IDAT — the default image IS
                      frame 0 — fcTL 1 for the rect (4,4,8,8) after IDAT,
                      one fdAT), COLOR TYPE 2 — the OPAQUE base, so the
                      undecoded kept pixels pin the OPAQUE PREFILL class
                      (the corpus's RGBA layouts pin the transparent-zero
                      class). The default image's IDAT and the frame's
                      fdAT each carry per-row Z_SYNC_FLUSH boundaries, so
                      fdAT rect rows are byte-addressable.
  apng-cut-fdat-0.png the cut after the FIRST fdAT chunk: frame 1's span
                      holds rect row 0 = canvas row 4 — OFF the phase grid
                      at n = 2 — the §5.3 "before phaseCoord(0)" class:
                      TRUNCATED, decoded = 0.
  apng-cut-fdat-1.png the container cut after the second fdAT CHUNK — the
                      frame's datastream is split into per-row fdAT chunks
                      (the animation scan concatenates the COMPLETE chunks,
                      so a chunk boundary is the honest row-addressable
                      cut, exactly png.anim.truncated's mechanism): frame
                      1's span holds rect rows 0..1 = canvas rows 4,5,
                      row 5 being the FIRST kept row at n=2 — the frame-1
                      read settles TRUNCATED with decoded = 1 (the kept
                      GRID rows of the rect completed — the counter is in
                      OUTPUT space, never the rect's raw rows), the
                      frame-0 read stays FRAME_DONE (the IDAT is intact).
  apng-cut-fdat-3.png the cut after the fourth fdAT chunk: rect rows 0..3
                      = canvas rows 4..7, of which 5 and 7 sit on the
                      grid — TRUNCATED, decoded = 2, the mid-rect class
                      of the settle matrix.
  apng-cut-fdat-6.png the cut after the seventh fdAT chunk: rect rows
                      0..6 = canvas rows 4..10 — at n = 4 the rect's kept
                      rows (canvas 6, 10) are ALL complete while rect row
                      7 (canvas 11) never inflated: the frame's source
                      has not reached fh — TRUNCATED with decoded = 2 =
                      the rect's FULL kept count at n = 4 (the APNG
                      queue-truth class; at n = 2 the same cut is a
                      mid-rect case: canvas 5,7,9 kept → decoded 3).
  apng-corrupt-fdat.png the otherwise-complete container whose frame's
                      rect row 5 (canvas row 9, a KEPT row at n = 2)
                      carries an INVALID FILTER BYTE (7): libpng's
                      "bad adaptive filter value" is a FATAL png_error in
                      the frame's synthetic decode (the pixel phase) —
                      CORRUPT with decoded = 2 (the kept rows 5,7 before
                      it; the rows after hold the opaque prefill). A
                      genuine malformed-data corruption, not a
                      truncation: the corrupted row's own bytes never
                      materialize.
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

    files.update(adam7_fixtures())
    files.update(apng_fixtures())

    for name, data in files.items():
        (DEST / name).write_bytes(data)
        print(f"{name}: {len(data)} bytes")


# ── Task 2: the Adam7 and APNG fixtures ────────────────────────────────
#
# The Adam7 fixtures reuse tall-base's exact image (46×10, LCG(7) noise)
# under IHDR interlace 1, so the sampled Adam7 decode arbitrates against
# the SAME extraction oracle at the same divisors (n = 2/3/4 deliver
# 23×5 / 15×3 / 12×3 — the tall matrix's delivery dims). The zlib stream
# flushes after every PASS row: libpng's progressive reader fires the
# row callback per pass row, and the firing order is pinned by pngpread.c
# (the case blocks): pass 0 fires rows 0..7 with its first row, pass 6
# fires NULL(data? no — the case-5 tail fires row 0 NULL, then data/NULL
# pairs per pass-6 row). The cuts below sit exactly on the firing model's
# boundaries, so each fixture pins one §5.3 class at a known decoded
# count.

# The Adam7 pass geometry (xstart, xinc, ystart, yinc) — libpng's arrays.
ADAM7_PASSES = ((0, 8, 0, 8), (4, 8, 0, 8), (0, 4, 4, 8),
                (2, 4, 0, 4), (0, 2, 2, 4), (1, 2, 0, 2), (0, 1, 1, 2))


def pass_rows(width: int, height: int):
    """The passes' (y, columns) sequence: for each pass in order, the
    image rows it owns and the pixel columns each pass row carries."""
    for xstart, xinc, ystart, yinc in ADAM7_PASSES:
        cols = list(range(xstart, width, xinc))
        if not cols:
            continue
        for y in range(ystart, height, yinc):
            yield y, cols


def adam7_fixtures() -> dict:
    width, height = WIDTH, HEIGHT
    # The full filtered pass-row sequence with flush boundaries.
    compressor = zlib.compressobj(9, zlib.DEFLATED, 15)
    payload = bytearray(compressor.compress(b""))  # the zlib header
    offsets = []
    rows = list(pass_rows(width, height))
    for y, cols in rows:
        # Filter 0 (None): valid Adam7 (the filter state resets per pass)
        # and deterministic — the pass row carries the TRUE image pixels
        # (the LCG noise of tall-base) at the pass's own columns.
        full = noise_row(y)
        row = bytearray([0])
        for x in cols:
            row += full[1 + x * 3:1 + x * 3 + 3]
        payload += compressor.compress(bytes(row))
        payload += compressor.flush(zlib.Z_SYNC_FLUSH)
        offsets.append(len(payload))
    payload += compressor.flush(zlib.Z_FINISH)
    payload = bytes(payload)

    def ihdr_interlaced() -> bytes:
        # 8-bit RGB (color type 2 — the decode ADDS alpha 255, the OPAQUE
        # prefill class), ADAM7 interlace.
        return struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 1)

    head = SIGNATURE + chunk(b"IHDR", ihdr_interlaced())
    idat_header = o32(len(payload)) + b"IDAT"

    def cut(pass_row_index: int) -> bytes:
        return head + idat_header + payload[:offsets[pass_row_index]]

    files = {
        "adam7-base.png": head + chunk(b"IDAT", payload) + chunk(b"IEND", b""),
        # Pass 0 row y=0 (global pass-row 0): rows 0..7 fired, decoded 0.
        "adam7-cut-p0.png": cut(0),
        # Pass 5 row y=4 (global 12): passes 0..5 present, decoded 0.
        "adam7-cut-p5.png": cut(12),
        # Pass 6 row y=3 (global 16): fires rows 0..4 → n=3 decoded 2.
        "adam7-cut-p6-mid.png": cut(16),
        # Pass 6 row y=7 (global 18): fires rows 0..8 → n=3 decoded 3
        # (= outH, the QUEUE TRUTH: rows_complete_ = 9 < 10).
        "adam7-cut-p6-tail.png": cut(18),
    }

    # The corruption class: split after pass 6 row y=5's flush (global
    # 17 — fires rows 0..6, n=3 decoded 2 between kept rows 4 and 7),
    # first chunk's CRC corrupted (the payload intact).
    split = offsets[17]
    def bad_crc_chunk(ctype: bytes, body: bytes) -> bytes:
        crc = (zlib.crc32(ctype + body) & 0xFFFFFFFF) ^ 0x5A5A5A5A
        return o32(len(body)) + ctype + body + struct.pack(">I", crc)
    files["adam7-corrupt-mid.png"] = (
        head + bad_crc_chunk(b"IDAT", payload[:split]) +
        chunk(b"IDAT", payload[split:]) +
        chunk(b"IEND", b""))

    # The assertable firing model, printed for the review: the pass-row
    # table and the fires each cut leaves.
    for name, idx in (("adam7-cut-p0.png", 0), ("adam7-cut-p5.png", 12),
                      ("adam7-cut-p6-mid.png", 16), ("adam7-cut-p6-tail.png", 18),
                      ("adam7-corrupt-mid.png", 17)):
        y, _ = rows[idx]
        print(f"  {name}: pass-row {idx} (y={y}) flush at {offsets[idx]}")
    return files


# The APNG fixtures: png.anim.two's layout on a 12×12 canvas — acTL(2, 0),
# fcTL 0 (0,0,12,12) BEFORE the IDAT (the default image is frame 0), the
# default image, fcTL 1 (4,4,8,8), one fdAT (frame 1's rect datastream).
# Both pixel streams flush per row, so fdAT rect rows are byte-addressable
# and the cuts pin the §5.3 APNG classes (the frame's SOURCE rows decide
# its verdict; *rows counts the kept GRID rows of the rect).

APNG_CANVAS = 12
APNG_RECT = (4, 4, 8, 8)  # x, y, w, h — inside the canvas, off the origin


def apng_fixtures() -> dict:
    canvas = APNG_CANVAS
    rx, ry, rw, rh = APNG_RECT
    # COLOR TYPE 2 (truecolor RGB — no alpha): the base is OPAQUE, so the
    # undecoded kept pixels of a truncated/corrupt frame hold the OPAQUE
    # PREFILL (0,0,0,255) — the settle matrix's opaque-prefill class, the
    # mutation-visible half of the prefill discipline (the transparent
    # zero class is the corpus's RGBA layouts').
    bpp = 3

    def fctl(seq: int, x: int, y: int, w: int, h: int, delay=(10, 100)) -> bytes:
        return (struct.pack(">IIIII", seq, w, h, x, y) +
                struct.pack(">HH", *delay) + bytes([0, 0]))  # dispose 0, blend 0

    def row_stream(w: int, h: int, x_off: int = 0, y_off: int = 0, bad_filter_row: int = -1):
        """One pixel stream (the default image, or the frame rect):
        per-row filter-0 rows of LCG(7) noise, Z_SYNC_FLUSH after every
        row. bad_filter_row: that row's filter byte is 7 (an INVALID
        filter type — a fatal png_error in the synthetic frame decode;
        the corruption class). Returns (payload, per-row offsets)."""
        compressor = zlib.compressobj(9, zlib.DEFLATED, 15)
        payload = bytearray(compressor.compress(b""))
        offsets = []
        for y in range(h):
            state = (7 * 65537 + (y + y_off) * 2654435761 + x_off * 97) & 0xFFFFFFFF
            row = bytearray([7 if y == bad_filter_row else 0])
            for _ in range(w * bpp):
                state = (state * 1664525 + 1013904223) & 0xFFFFFFFF
                row.append((state >> 24) & 0xFF)
            payload += compressor.compress(bytes(row))
            payload += compressor.flush(zlib.Z_SYNC_FLUSH)
            offsets.append(len(payload))
        payload += compressor.flush(zlib.Z_FINISH)
        return bytes(payload), offsets

    def ihdr(w: int, h: int) -> bytes:
        # 8-bit truecolor RGB (color type 2 — the decode ADDS alpha 255:
        # the base is opaque, the prefill class above).
        return struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)

    base_payload, base_offsets = row_stream(canvas, canvas)
    rect_payload, rect_offsets = row_stream(rw, rh, x_off=rx, y_off=ry)
    # The corruption variant: the same frame, rect row 5 (canvas row 9 —
    # a KEPT row at n = 2) carrying the invalid filter byte. Everything
    # else byte-identical, so the pin isolates the corruption.
    corrupt_payload, corrupt_offsets = row_stream(rw, rh, x_off=rx, y_off=ry,
                                                  bad_filter_row=5)
    # The frame's datastream, split into PER-ROW fdAT chunks: each chunk's
    # payload is the 4-byte sequence number + that row's flushed bytes.
    # The animation scan concatenates the payloads of the COMPLETE chunks
    # (sequence numbers stripped), so a cut after chunk k hands the frame
    # decode exactly k+1 rect rows — the honest row-addressable
    # truncation (png.anim.truncated's own mechanism).
    def row_chunks_of(payload: bytes, offsets: list) -> list:
        chunks = []
        for r in range(rh):
            begin = 0 if r == 0 else offsets[r - 1]
            end = len(payload) if r == rh - 1 else offsets[r]  # the last chunk carries the finish
            chunks.append(payload[begin:end])
        return chunks

    row_chunks = row_chunks_of(rect_payload, rect_offsets)

    def container(rect_payload_bytes: bytes) -> bytes:
        return (SIGNATURE + chunk(b"IHDR", ihdr(canvas, canvas)) +
                chunk(b"acTL", struct.pack(">II", 2, 0)) +
                chunk(b"fcTL", fctl(0, 0, 0, canvas, canvas)) +
                chunk(b"IDAT", base_payload) +
                chunk(b"fcTL", fctl(1, rx, ry, rw, rh, delay=(25, 100))) +
                chunk(b"fdAT", struct.pack(">I", 2) + rect_payload_bytes) +
                chunk(b"IEND", b""))

    def fdat_chunks(upto_rows: int, chunks=None) -> bytes:
        return b"".join(chunk(b"fdAT", struct.pack(">I", 2 + r) + (chunks or row_chunks)[r])
                        for r in range(upto_rows))

    def cut(rect_rows: int) -> bytes:
        """The container prefix whose last complete chunk is the fdAT
        carrying rect row [rect_rows-1]: frames 0..1 declared, the
        frame's span holding exactly those rows, no IEND (a truncated
        container — the base frame still decodes)."""
        return (SIGNATURE + chunk(b"IHDR", ihdr(canvas, canvas)) +
                chunk(b"acTL", struct.pack(">II", 2, 0)) +
                chunk(b"fcTL", fctl(0, 0, 0, canvas, canvas)) +
                chunk(b"IDAT", base_payload) +
                chunk(b"fcTL", fctl(1, rx, ry, rw, rh, delay=(25, 100))) +
                fdat_chunks(rect_rows))

    # The corruption container: COMPLETE (the corruption is the point),
    # the frame's datastream the corruption variant — all 8 per-row
    # chunks, then IEND.
    def corrupt_container() -> bytes:
        return (SIGNATURE + chunk(b"IHDR", ihdr(canvas, canvas)) +
                chunk(b"acTL", struct.pack(">II", 2, 0)) +
                chunk(b"fcTL", fctl(0, 0, 0, canvas, canvas)) +
                chunk(b"IDAT", base_payload) +
                chunk(b"fcTL", fctl(1, rx, ry, rw, rh, delay=(25, 100))) +
                fdat_chunks(rh, row_chunks_of(corrupt_payload, corrupt_offsets)) +
                chunk(b"IEND", b""))

    files = {
        "apng-base.png": container(rect_payload),
        # Rect row 0 = canvas row 4 — OFF the grid at n=2 → decoded 0
        # (the §5.3 "before phaseCoord(0)" class).
        "apng-cut-fdat-0.png": cut(1),
        # Rect rows 0..1 = canvas rows 4,5 — row 5 is the first kept row
        # at n=2 → the frame read's decoded count is 1.
        "apng-cut-fdat-1.png": cut(2),
        # Rect rows 0..3 = canvas rows 4..7 — rows 5,7 on the grid →
        # decoded 2.
        "apng-cut-fdat-3.png": cut(4),
        # Rect rows 0..6 = canvas rows 4..10 — at n=4 the rect's kept
        # rows (6,10) are ALL done while rect row 7 (canvas 11) is
        # missing: the queue truth (TRUNCATED, decoded = 2 = the full
        # kept count at n=4); at n=2 a mid case (rows 5,7,9 → decoded 3).
        "apng-cut-fdat-6.png": cut(7),
        # The corruption class: rect row 5's invalid filter byte fires
        # the frame's pixel phase (CORRUPT), decoded = the kept rows
        # 5,7 before it.
        "apng-corrupt-fdat.png": corrupt_container(),
    }
    for name, rows_count in (("apng-cut-fdat-0.png", 1), ("apng-cut-fdat-1.png", 2),
                             ("apng-cut-fdat-3.png", 4), ("apng-cut-fdat-6.png", 7),
                             ("apng-corrupt-fdat.png", 8)):
        print(f"  {name}: {rows_count} fdAT rect row chunk(s)")
    return files


if __name__ == "__main__":
    main()
