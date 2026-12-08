#!/usr/bin/env python3
"""Generate the CMYK/YCCK JPEG decode fixtures (four 32x32 inputs).

The corpus extension for the K1 task (CMYK/YCCK decoding): four deterministic
32x32 inputs exercising every branch of the CMYK path —

  jpeg.cmyk.adobe0.jpeg   baseline CMYK, APP14 Adobe transform=0 (Pillow)
  jpeg.cmyk.ycck.jpeg     baseline YCCK, APP14 Adobe transform=2 (reference
                          libjpeg converts the same CMYK values to YCCK)
  jpeg.cmyk.raw.jpeg      the Adobe fixture's component bytes with the APP14
                          marker spliced out (4 components, no Adobe marker)
  jpeg.cmyk.truncated.jpeg the Adobe fixture cut at 3/5 of the scan data

The first, second and fourth share the same raw CMYK intent (an LCG(42)
noise pattern, 8-bit CMYK); the spliced twin is byte-identical to the
Adobe fixture minus the marker. Quality 92, no subsampling (1x1 sampling
factors), baseline SOF0 — the decoder branches that matter are the color
space and the marker, not the frame type.

The pixel EXPECTATIONS are not produced here: they are captured once from
the original oracle (the predecessor harness's SkCodec consumer, run per
that harness's own capture documentation) into test-data/expected.json —
see test-data/PROVENANCE.md. This script only constructs the inputs, like
the corpus's other independent wire constructors.

The YCCK writer compiles a minimal libjpeg driver against the vendored,
revision-locked libjpeg-turbo of kodec-native (build/native must exist:
run `python3 kodec-native/tools/prepare_native.py --build` first).
"""
from __future__ import annotations

import argparse
import hashlib
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
IMAGES = REPO / "test-data" / "images"

SIZE = 32
QUALITY = 92

# The shared CMYK intent: LCG(42) noise, one 4-tuple per pixel, row-major.
def cmyk_values() -> list[tuple[int, int, int, int]]:
    rng = 42
    rows: list[tuple[int, int, int, int]] = []
    for _ in range(SIZE * SIZE):
        rng = (rng * 1664525 + 1013904223) & 0xFFFFFFFF
        rows.append(((rng >> 24) & 0xFF, (rng >> 16) & 0xFF, (rng >> 8) & 0xFF, rng & 0xFF))
    return rows


def segment_boundaries(data: bytes) -> dict[int, int]:
    """Marker byte -> segment offset, up to (excluding) SOS."""
    markers: dict[int, int] = {}
    i = 2  # SOI
    while i + 1 < len(data):
        if data[i] != 0xFF:
            raise ValueError(f"marker desync at {i}")
        marker = data[i + 1]
        if marker == 0xD8:
            i += 2
            continue
        if marker == 0xDA:  # SOS: the entropy-coded data follows
            markers[marker] = i
            break
        if 0xD0 <= marker <= 0xD7 or marker == 0x01 or marker == 0xFF:
            i += 2
            continue
        (length,) = struct.unpack(">H", data[i + 2:i + 4])
        markers[marker] = i
        i += 2 + length
    return markers


def write_adobe0(destination: Path) -> bytes:
    """The Pillow-written CMYK baseline: APP14 Adobe, transform=0."""
    from PIL import Image

    image = Image.new("CMYK", (SIZE, SIZE))
    image.putdata(cmyk_values())
    image.save(destination, format="JPEG", quality=QUALITY, subsampling=0)
    data = destination.read_bytes()
    markers = segment_boundaries(data)
    if 0xEE not in markers:
        raise ValueError("Pillow wrote no APP14 Adobe marker")
    payload = data[markers[0xEE] + 4:markers[0xEE] + 4 + 12]
    if payload[:5] != b"Adobe" or payload[11] != 0x00:
        raise ValueError(f"unexpected APP14 payload: {payload.hex()}")
    return data


# Minimal writer for the YCCK twin: the same CMYK bytes fed to the vendored
# reference libjpeg with jpeg_color_space = JCS_YCCK (an APP14 Adobe marker
# carrying transform=2). No subsampling, baseline, one row at a time.
YCCK_WRITER_C = r"""
#include <stdint.h>
#include <stdio.h>
#include "jpeglib.h"
#define W 32
#define H 32
int main(int argc, char **argv) {
    if (argc != 2) { fprintf(stderr, "usage: %s <out.jpg>\n", argv[0]); return 2; }
    struct jpeg_compress_struct c;
    struct jpeg_error_mgr e;
    FILE *out = fopen(argv[1], "wb");
    if (!out) return 1;
    c.err = jpeg_std_error(&e);
    jpeg_create_compress(&c);
    jpeg_stdio_dest(&c, out);
    c.image_width = W;
    c.image_height = H;
    c.input_components = 4;
    c.in_color_space = JCS_CMYK;
    jpeg_set_defaults(&c);
    c.jpeg_color_space = JCS_YCCK;   /* APP14 Adobe transform=2 on write */
    c.write_JFIF_header = FALSE;
    c.write_Adobe_marker = TRUE;
    for (int i = 0; i < 4; ++i) {
        c.comp_info[i].h_samp_factor = 1;
        c.comp_info[i].v_samp_factor = 1;
    }
    jpeg_set_quality(&c, QUALITY, TRUE);
    jpeg_start_compress(&c, TRUE);
    JSAMPLE row[W * 4];
    JSAMPROW rp[1] = { row };
    uint32_t rng = 42;
    while (c.next_scanline < H) {
        for (int x = 0; x < W; ++x) {
            rng = rng * 1664525u + 1013904223u;
            row[x * 4 + 0] = (JSAMPLE)((rng >> 24) & 0xff);
            row[x * 4 + 1] = (JSAMPLE)((rng >> 16) & 0xff);
            row[x * 4 + 2] = (JSAMPLE)((rng >> 8) & 0xff);
            row[x * 4 + 3] = (JSAMPLE)(rng & 0xff);
        }
        jpeg_write_scanlines(&c, rp, 1);
    }
    jpeg_finish_compress(&c);
    jpeg_destroy_compress(&c);
    fclose(out);
    return 0;
}
""".replace("QUALITY", str(QUALITY))


def write_ycck(destination: Path) -> bytes:
    """The reference-libjpeg YCCK twin (APP14 Adobe, transform=2)."""
    native = REPO / "kodec-native" / "build" / "native"
    headers = REPO / "kodec-native" / "build" / "deps" / "libjpeg-turbo" / "src"
    archives = [native / f"libcodec_jpeg{suffix}.a" for suffix in ("", "12", "16")]
    missing = [path for path in [*archives, headers] if not path.exists()]
    if missing:
        raise SystemExit(
            "the vendored libjpeg build is missing ("
            + ", ".join(str(p) for p in missing)
            + "); run: python3 kodec-native/tools/prepare_native.py --build"
        )
    with tempfile.TemporaryDirectory(prefix="cmyk-fixtures-") as scratch:
        source = Path(scratch) / "ycck_writer.c"
        binary = Path(scratch) / "ycck_writer"
        source.write_text(YCCK_WRITER_C)
        subprocess.run(
            ["clang", "-O2", f"-I{headers}", str(source), *map(str, archives),
             "-lm", "-o", str(binary)],
            check=True,
        )
        subprocess.run([str(binary), str(destination)], check=True)
    data = destination.read_bytes()
    markers = segment_boundaries(data)
    if 0xEE not in markers:
        raise ValueError("libjpeg wrote no APP14 Adobe marker")
    payload = data[markers[0xEE] + 4:markers[0xEE] + 4 + 12]
    if payload[:5] != b"Adobe" or payload[11] != 0x02:
        raise ValueError(f"unexpected APP14 payload: {payload.hex()}")
    return data


def splice_out_app14(data: bytes) -> bytes:
    """Remove the APP14 marker segment; every other byte stays identical."""
    markers = segment_boundaries(data)
    if 0xEE not in markers:
        raise ValueError("no APP14 marker to splice out")
    at = markers[0xEE]
    (length,) = struct.unpack(">H", data[at + 2:at + 4])
    return data[:at] + data[at + 2 + length:]


def truncate_scan(data: bytes, numerator: int = 3, denominator: int = 5) -> bytes:
    """Cut inside the entropy-coded scan (no EOI), at numerator/denominator
    of the scan bytes (~60%): the headers stay complete, the decode
    truncates mid-scan (K1's IncompleteInput case)."""
    markers = segment_boundaries(data)
    if 0xDA not in markers:
        raise ValueError("no SOS marker")
    sos = markers[0xDA]
    (length,) = struct.unpack(">H", data[sos + 2:sos + 4])
    scan_start = sos + 2 + length
    cut = scan_start + (len(data) - scan_start) * numerator // denominator
    return data[:cut]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.parse_args()
    fixtures = {
        "jpeg.cmyk.adobe0.jpeg": write_adobe0,
        "jpeg.cmyk.ycck.jpeg": write_ycck,
    }
    written: dict[str, bytes] = {}
    IMAGES.mkdir(parents=True, exist_ok=True)
    for name, writer in fixtures.items():
        data = writer(IMAGES / name)
        written[name] = data
        print(f"{name}: {len(data)} bytes sha256={hashlib.sha256(data).hexdigest()}")
    raw = splice_out_app14(written["jpeg.cmyk.adobe0.jpeg"])
    (IMAGES / "jpeg.cmyk.raw.jpeg").write_bytes(raw)
    written["jpeg.cmyk.raw.jpeg"] = raw
    print(f"jpeg.cmyk.raw.jpeg: {len(raw)} bytes (APP14 spliced out)")
    cut = truncate_scan(written["jpeg.cmyk.adobe0.jpeg"])
    (IMAGES / "jpeg.cmyk.truncated.jpeg").write_bytes(cut)
    written["jpeg.cmyk.truncated.jpeg"] = cut
    print(f"jpeg.cmyk.truncated.jpeg: {len(cut)} bytes (scan cut at 3/5)")
    for name in ("jpeg.cmyk.raw.jpeg", "jpeg.cmyk.truncated.jpeg"):
        data = written[name]
        print(f"  {name}: sha256={hashlib.sha256(data).hexdigest()}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        print(f"gen_cmyk_fixtures: {error}", file=sys.stderr)
        raise SystemExit(1)
