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
                         (38, 181, 2198, 1078, 684))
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
        # The K3 round: the animated-PNG rows are kodec's own truthful pins
        # (the oracle serves only a static view of these containers). The
        # frame-0 golden is the shared base image, equal for all four
        # Success rows; nofctl refuses at open.
        anim_row = next(r for r in index["rows"] if r.id == "common/png.anim.two")
        self.assertEqual((anim_row.open, anim_row.decode, anim_row.width, anim_row.height,
                          anim_row.row_bytes),
                         ("Success", "Success", 12, 12, 51))
        # The K3 fix rounds: nofctl (Review Focus 3's first shape) refuses
        # CORRUPT at end of stream — its headers are legally indeterminate
        # under the spec's second layout, and the declared frame's absence
        # settles at the complete container. hugeframes refuses AT the acTL
        # scan (num_frames outside the spec's unsigned-int range).
        nofctl_row = next(r for r in index["rows"] if r.id == "common/png.anim.nofctl")
        self.assertEqual((nofctl_row.open, nofctl_row.decode, nofctl_row.width, nofctl_row.height,
                          nofctl_row.row_bytes, nofctl_row.pixels),
                         ("InvalidInput", "-", 0, 0, 0, "-"))
        huge_row = next(r for r in index["rows"] if r.id == "common/png.anim.hugeframes")
        self.assertEqual((huge_row.open, huge_row.decode, huge_row.width, huge_row.height,
                          huge_row.row_bytes, huge_row.pixels),
                         ("InvalidInput", "-", 0, 0, 0, "-"))
