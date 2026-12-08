import unittest
from pathlib import Path

import extract_corpus

ROOT = Path(__file__).resolve().parents[2]


class ExtractCorpusTest(unittest.TestCase):
    def test_counts_and_a_known_row(self):
        index = extract_corpus.extract(ROOT / "test-data", ROOT / "kodec-native/build/corpus")
        self.assertEqual(
            extract_corpus.HEADER,
            ("id", "file", "open", "decode", "width", "height", "alpha", "premul",
             "color", "row_bytes", "pad", "pixels"))
        self.assertEqual((index["common"], index["png"], index["jpeg"], index["webp"], index["webppremul"]),
                         (32, 181, 2198, 1078, 684))
        row = next(r for r in index["rows"] if r.id == "common/png.truncated")
        self.assertEqual((row.open, row.decode, row.width, row.height, row.row_bytes),
                         ("Success", "IncompleteInput", 6, 2, 27))
        self.assertEqual(row.premul, 0)  # outside webppremul, no premultiplication
        self.assertEqual(Path(row.pixels).stat().st_size, 54)
        premul_row = next(r for r in index["rows"]
                          if r.id == "webppremul/retained-mode0-cut-134-RGBA-pad0")
        self.assertEqual((premul_row.open, premul_row.decode, premul_row.premul),
                         ("Success", "Success", 1))
        ico_row = next(r for r in index["rows"] if r.id == "common/ico.mixed")
        self.assertEqual((ico_row.open, ico_row.decode, ico_row.width, ico_row.height,
                          ico_row.row_bytes, ico_row.premul),
                         ("Success", "Success", 128, 128, 515, 0))
