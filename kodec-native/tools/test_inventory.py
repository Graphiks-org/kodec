import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import inventory

INVENTORY = Path(__file__).resolve().parent / "inventory.py"


class InventoryTest(unittest.TestCase):
    def test_write_then_check_roundtrip(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "b.bin").write_bytes(b"bb")
            (root / "a").mkdir()
            (root / "a" / "c.bin").write_bytes(b"ccc")
            self.assertEqual(inventory.write(root), 2)
            self.assertTrue(inventory.check(root).ok)

    def test_check_reports_a_change(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "b.bin").write_bytes(b"bb")
            inventory.write(root)
            (root / "b.bin").write_bytes(b"xx")
            (root / "new.bin").write_bytes(b"n")
            self.assertEqual(inventory.check(root).problems, ["changed: b.bin", "added: new.bin"])

    def test_check_fails_without_an_inventory(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "b.bin").write_bytes(b"bb")
            report = inventory.check(root)
            self.assertFalse(report.ok)
            self.assertEqual(report.problems, ["missing: inventory.sha256"])

    def test_check_fails_on_an_empty_directory(self):
        # Pinned repro: before the fail-closed fix, an empty directory
        # without an inventory file exited 0.
        with tempfile.TemporaryDirectory() as tmp:
            report = inventory.check(Path(tmp))
            self.assertFalse(report.ok)
            self.assertEqual(report.problems, ["missing: inventory.sha256"])

    def test_check_fails_on_an_empty_inventory(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "b.bin").write_bytes(b"bb")
            (root / "inventory.sha256").write_text("", encoding="utf-8")
            report = inventory.check(root)
            self.assertFalse(report.ok)
            self.assertEqual(report.problems, ["empty: inventory.sha256"])

    def test_check_fails_when_the_root_is_not_a_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = Path(tmp) / "nowhere"
            report = inventory.check(missing)
            self.assertFalse(report.ok)
            self.assertEqual(report.problems, [f"invalid root: {missing}"])
            a_file = Path(tmp) / "plain-file"
            a_file.write_bytes(b"x")
            report = inventory.check(a_file)
            self.assertFalse(report.ok)
            self.assertEqual(report.problems, [f"invalid root: {a_file}"])

    def test_check_reports_a_missing_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "b.bin").write_bytes(b"bb")
            inventory.write(root)
            (root / "b.bin").unlink()
            report = inventory.check(root)
            self.assertFalse(report.ok)
            self.assertEqual(report.problems, ["missing: b.bin"])

    def test_cli_check_exit_codes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "b.bin").write_bytes(b"bb")
            # No inventory: failure (the gate must not open by default).
            failed = subprocess.run([sys.executable, str(INVENTORY), "--root", str(root), "--check"],
                                    capture_output=True, text=True)
            self.assertEqual(failed.returncode, 1)
            self.assertIn("missing: inventory.sha256", failed.stdout)
            # Missing root: failure.
            failed = subprocess.run([sys.executable, str(INVENTORY),
                                     "--root", str(root / "nowhere"), "--check"],
                                    capture_output=True, text=True)
            self.assertEqual(failed.returncode, 1)
            self.assertIn("invalid root:", failed.stdout)
            # Up-to-date inventory: OK, exit code 0.
            inventory.write(root)
            ok = subprocess.run([sys.executable, str(INVENTORY), "--root", str(root), "--check"],
                                capture_output=True, text=True)
            self.assertEqual(ok.returncode, 0, ok.stdout + ok.stderr)
            self.assertIn("OK", ok.stdout)
            # File changed after the inventory: failure, problem listed.
            (root / "b.bin").write_bytes(b"xx")
            failed = subprocess.run([sys.executable, str(INVENTORY), "--root", str(root), "--check"],
                                    capture_output=True, text=True)
            self.assertEqual(failed.returncode, 1)
            self.assertIn("changed: b.bin", failed.stdout)


if __name__ == "__main__":
    unittest.main()
