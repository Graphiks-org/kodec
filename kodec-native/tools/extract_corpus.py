#!/usr/bin/env python3
"""Flat index of the decode corpus: decode.tsv + pixels/*.bin.

Sources read under test-data:
  expected.json + cases.json     -> common/<id>     (images/<file> from cases.json)
  png-task5/results.json         -> png/<id>        (<id>.png)
  jpeg-task6/results.json        -> jpeg/<id>       (<id>.jpeg, else <id>.jpg ;
                                     the corpus actually only contains .jpg)
  webp-task7/results.json        -> webp/<id>       (<id>.webp ; for the 539 ids
                                     suffixed "-aligned", <id without suffix>.webp:
                                     the aligned variant shares the file of the
                                     non-aligned variant, only the expected stride
                                     changes — verified 1078/1078 ids resolved)
  webp-premul-task7/results.tsv  -> webppremul/<id>

decode.tsv: header "id file open decode width height alpha premul color
row_bytes pad pixels", tabs. The premul column is 1 for the webppremul
source — that corpus measures WebP MODE_rgbA output, premultiplied by
construction — and 0 elsewhere. Missing cells are "-" (text) or 0
(number): cases whose open failed (null info, null pixels).
"""
from __future__ import annotations

import argparse
import json
from dataclasses import dataclass
from pathlib import Path

PAD = 0x5A  # pad byte of the harness buffers and the goldens

HEADER = ("id", "file", "open", "decode", "width", "height", "alpha", "premul",
          "color", "row_bytes", "pad", "pixels")


@dataclass(frozen=True)
class Row:
    id: str
    file: str
    open: str
    decode: str
    width: int
    height: int
    alpha: str
    premul: int  # 1: premultiplied goldens (MODE_rgbA), 0 otherwise
    color: str
    row_bytes: int
    pad: int
    pixels: str  # path of the golden file, or "-"


def _golden(pixels_dir: Path, case_id: str, hex_pixels: str | None,
            height: int, row_bytes: int) -> str:
    """Writes the case's golden file and returns its path, or "-" without pixels.

    The corpus stores the expected buffer without the last row's padding
    (the hex embeds 0x5a after each complete row, except the last); the
    golden represents the harness's full buffer, height × row_bytes bytes,
    completed with PAD — hence the 54 bytes of common/png.truncated expected
    by the test for 51 bytes of hex.
    """
    if not hex_pixels:
        return "-"
    data = bytes.fromhex(hex_pixels)
    full = height * row_bytes
    if len(data) > full:
        raise ValueError(f"{case_id}: {len(data)} pixels bytes for a "
                         f"buffer of {full}")
    if len(data) < full:
        data += bytes([PAD]) * (full - len(data))
    path = pixels_dir / (case_id.replace("/", "_") + ".bin")
    path.write_bytes(data)
    return str(path)


def _json_row(case_id: str, file_rel: str, entry: dict, pixels_dir: Path) -> Row:
    """Row built from a JSON results entry (sources 1 to 4)."""
    info = entry.get("info")
    height = info["height"] if info else 0
    row_bytes = entry.get("rowBytes") or 0
    return Row(
        id=case_id,
        file=file_rel,
        open=entry.get("openResult") or "-",
        decode=entry.get("decodeResult") or "-",
        width=info["width"] if info else 0,
        height=height,
        alpha=info["alphaType"] if info else "-",
        premul=0,
        color=info["colorType"] if info else "-",
        row_bytes=row_bytes,
        pad=PAD,
        pixels=_golden(pixels_dir, case_id, entry.get("pixels"), height, row_bytes),
    )


def _common(test_data: Path, pixels_dir: Path) -> list[Row]:
    # cases.json already gives the path relative to test-data ("images/…"),
    # exactly the task-5 images/<file> rule.
    cases = {c["id"]: c["file"]
             for c in json.loads((test_data / "cases.json").read_text())["decode"]}
    entries = json.loads((test_data / "expected.json").read_text())["decode"]
    return [_json_row(f"common/{e['id']}", cases[e["id"]], e, pixels_dir)
            for e in entries]


def _png(test_data: Path, pixels_dir: Path) -> list[Row]:
    entries = json.loads((test_data / "png-task5/results.json").read_text())["decode"]
    return [_json_row(f"png/{cid}", f"png-task5/{cid}.png", e, pixels_dir)
            for cid, e in entries.items()]


def _jpeg(test_data: Path, pixels_dir: Path) -> list[Row]:
    entries = json.loads((test_data / "jpeg-task6/results.json").read_text())["decode"]
    rows = []
    for cid, e in entries.items():
        directory = test_data / "jpeg-task6"
        stem = f"{cid}.jpeg" if (directory / f"{cid}.jpeg").exists() else f"{cid}.jpg"
        rows.append(_json_row(f"jpeg/{cid}", f"jpeg-task6/{stem}", e, pixels_dir))
    return rows


def _webp(test_data: Path, pixels_dir: Path) -> list[Row]:
    entries = json.loads((test_data / "webp-task7/results.json").read_text())["decode"]
    rows = []
    for cid, e in entries.items():
        name = f"{cid}.webp"
        if not (test_data / "webp-task7" / name).exists() and cid.endswith("-aligned"):
            name = f"{cid[:-len('-aligned')]}.webp"
        rows.append(_json_row(f"webp/{cid}", f"webp-task7/{name}", e, pixels_dir))
    return rows


def _webp_premul(test_data: Path, pixels_dir: Path) -> list[Row]:
    """results.tsv: 11 tab-separated columns, no header.

    Correspondence validated field by field against results.json (684/684 without
    divergence, alpha = originalAlpha): 1 id, 2 file, 3 open, 4 width,
    5 height, 6 color, 7 alpha, 8 unused flag, 9 decode,
    10 row_bytes, 11 hex pixels. The task-5 table numbers without the
    id column (file=1, open=2…): everything shifts by +1 from open on.
    """
    rows = []
    for line in (test_data / "webp-premul-task7/results.tsv").read_text().splitlines():
        if not line:
            continue
        cols = line.split("\t")
        if len(cols) != 11:
            raise ValueError(f"results.tsv: {len(cols)} columns instead of 11: {cols[:3]}…")
        cid = f"webppremul/{cols[0]}"
        width, height = int(cols[3]), int(cols[4])
        row_bytes = int(cols[9])
        rows.append(Row(
            id=cid,
            file=f"webp-premul-task7/{cols[1]}",
            open=cols[2],
            decode=cols[8],
            width=width,
            height=height,
            alpha=cols[6],
            premul=1,  # MODE_rgbA: premultiplied output by construction
            color=cols[5],
            row_bytes=row_bytes,
            pad=PAD,
            pixels=_golden(pixels_dir, cid, cols[10] if cols[10] != "-" else None,
                           height, row_bytes),
        ))
    return rows


SOURCES = (("common", _common), ("png", _png), ("jpeg", _jpeg),
           ("webp", _webp), ("webppremul", _webp_premul))


def _write_table(out: Path, rows: list[Row]) -> None:
    lines = ["\t".join(HEADER)]
    for r in rows:
        cells = (r.id, r.file, r.open, r.decode, str(r.width), str(r.height),
                 r.alpha, str(r.premul), r.color, str(r.row_bytes),
                 f"0x{r.pad:02x}", r.pixels)
        for cell in cells:
            if "\t" in cell or "\n" in cell:
                raise ValueError(f"{r.id}: invalid tab-separated cell: {cell!r}")
        lines.append("\t".join(cells))
    (out / "decode.tsv").write_text("\n".join(lines) + "\n")


def extract(test_data: Path, out: Path) -> dict:
    """Writes decode.tsv and pixels/ under out; returns rows and the per-source count."""
    test_data = Path(test_data)
    out = Path(out)
    pixels_dir = out / "pixels"
    pixels_dir.mkdir(parents=True, exist_ok=True)
    rows: list[Row] = []
    index: dict = {}
    for name, source in SOURCES:
        source_rows = source(test_data, pixels_dir)
        index[name] = len(source_rows)
        rows.extend(source_rows)
    for r in rows:  # integrity: every referenced image must exist
        if not (test_data / r.file).exists():
            raise FileNotFoundError(f"{r.id}: {r.file} missing from the corpus")
    _write_table(out, rows)
    index["rows"] = rows
    return index


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--test-data", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()
    index = extract(args.test_data, args.out)
    counts = ", ".join(f"{name}={index[name]}" for name, _ in SOURCES)
    print(f"decode.tsv: {len(index['rows'])} cases ({counts}) in {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
