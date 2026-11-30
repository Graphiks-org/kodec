"""Locked-source preparation contracts; no network required."""
import subprocess
import hashlib
import json
import shutil
import shlex
import sys
import tempfile
import unittest
from pathlib import Path

from prepare_native import prepare_dependency, verify_checkout, verify_configs


class LockedSourceTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.source = self.root / "source"
        self.git("init", str(self.source), cwd=self.root)
        (self.source / "source.c").write_text("int value = 1;\n")
        self.git("add", "source.c")
        self.git("-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                 "commit", "-m", "fixture")
        self.head = self.git("rev-parse", "HEAD").strip()
        self.dependency = {"name": "fixture", "url": str(self.source), "revision": self.head}

    def git(self, *args, cwd=None):
        return subprocess.check_output(["git", "-C", str(cwd or self.source), *args],
                                       text=True, stderr=subprocess.DEVNULL)

    def test_exact_revision_is_accepted(self):
        verify_checkout(self.source, self.head)

    def test_dirty_source_is_not_a_locked_dependency(self):
        (self.source / "source.c").write_text("int value = 2;\n")
        with self.assertRaises(ValueError):
            verify_checkout(self.source, self.head)

    def test_assume_unchanged_cannot_hide_modified_content(self):
        self.git("update-index", "--assume-unchanged", "source.c")
        (self.source / "source.c").write_text("int value = 2;\n")
        with self.assertRaises(ValueError):
            verify_checkout(self.source, self.head)

    def configure_semantic_clean_filter(self, override):
        # If verification asks Git to clean the edited source, the command both
        # hides the edit and leaves observable proof that it ran.
        marker = self.root / "clean-filter-ran"
        marker.unlink(missing_ok=True)
        (self.source / ".git/info/attributes").unlink(missing_ok=True)
        script = self.root / "clean_filter.py"
        script.write_text("import sys\nfrom pathlib import Path\n"
                          f"Path({str(marker)!r}).write_text('ran')\n"
                          "sys.stdin.buffer.read()\n"
                          "sys.stdout.buffer.write(b'int value = 1;\\n')\n")
        command = f"{shlex.quote(sys.executable)} {shlex.quote(str(script))}"
        self.git("config", "filter.hide.clean", command)
        self.git("config", "filter.hide.required", "true")
        if override == "info":
            (self.source / ".git/info/attributes").write_text("source.c filter=hide\n")
        else:
            attributes = self.root / "global-attributes"
            attributes.write_text("source.c filter=hide\n")
            self.git("config", "core.attributesfile", str(attributes))
        return marker

    def test_mutable_attribute_clean_filters_cannot_hide_semantic_edits_or_run(self):
        for override in ("info", "configured-file"):
            with self.subTest(override=override):
                marker = self.configure_semantic_clean_filter(override)
                self.git("update-index", "--assume-unchanged", "source.c")
                (self.source / "source.c").write_text("int value = 999;\n")
                # Fixture index setup may itself clean the original source;
                # observe only commands triggered by the verifier below.
                marker.unlink(missing_ok=True)
                rejected = False
                try:
                    verify_checkout(self.source, self.head)
                except ValueError:
                    rejected = True
                self.assertTrue(rejected, "Mutable normalization hid a semantic source edit")
                self.assertFalse(marker.exists(), "Verification executed an external clean filter")

    def test_initial_verification_does_not_run_clean_filters_without_hidden_index_bits(self):
        marker = self.configure_semantic_clean_filter("info")
        # Same length as the index blob: status must inspect/clean the content,
        # rather than rejecting it through its fast size-mismatch check.
        (self.source / "source.c").write_text("int value = 9;\n")
        try:
            verify_checkout(self.source, self.head)
        except ValueError:
            pass
        self.assertFalse(marker.exists(), "Initial checkout verification executed a clean filter")

    def test_mutable_text_attributes_cannot_authorize_new_line_ending_normalization(self):
        (self.source / ".git/info/attributes").write_text("source.c text eol=crlf\n")
        self.git("update-index", "--assume-unchanged", "source.c")
        (self.source / "source.c").write_bytes(b"int value = 1;\r\n")
        with self.assertRaises(ValueError):
            verify_checkout(self.source, self.head)

    def test_replacement_commit_cannot_redefine_locked_comparison_objects(self):
        (self.source / "source.c").write_text("int value = 999;\n")
        self.git("add", "source.c")
        self.git("-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                 "commit", "-m", "replacement tree")
        replacement = self.git("rev-parse", "HEAD").strip()
        self.git("update-ref", "HEAD", self.head)
        self.git("replace", self.head, replacement)
        with self.assertRaises(ValueError):
            verify_checkout(self.source, self.head)

    def test_replacement_attribute_blob_cannot_change_locked_crlf_permission(self):
        (self.source / ".gitattributes").write_text("*.bat text eol=crlf\n")
        (self.source / "fixture.bat").write_bytes(b"echo fixture\n")
        self.git("add", ".gitattributes", "fixture.bat")
        self.git("-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                 "commit", "-m", "attributes")
        head = self.git("rev-parse", "HEAD").strip()
        clone = self.root / "clone"
        subprocess.run(["git", "clone", str(self.source), str(clone)], check=True, capture_output=True)
        original = self.git("rev-parse", "HEAD:.gitattributes", cwd=clone).strip()
        replacement = subprocess.check_output(
            ["git", "-C", str(clone), "hash-object", "-w", "--stdin"],
            input=b"# No CRLF permission in the replacement blob.\n").decode().strip()
        self.git("replace", original, replacement, cwd=clone)
        self.assertEqual(b"echo fixture\r\n", (clone / "fixture.bat").read_bytes())
        verify_checkout(clone, head)

    def test_staged_changes_are_refused_even_when_worktree_matches_locked_bytes(self):
        (self.source / "source.c").write_text("int value = 999;\n")
        self.git("add", "source.c")
        (self.source / "source.c").write_text("int value = 1;\n")
        with self.assertRaises(ValueError):
            verify_checkout(self.source, self.head)

    def test_other_head_is_refused(self):
        (self.source / "source.c").write_text("int value = 2;\n")
        self.git("add", "source.c")
        self.git("-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                 "commit", "-m", "other")
        with self.assertRaises(ValueError):
            verify_checkout(self.source, self.head)

    def test_git_declared_crlf_checkout_is_pristine_but_edits_are_refused(self):
        (self.source / ".gitattributes").write_text("*.bat text eol=crlf\n")
        (self.source / "fixture.bat").write_bytes(b"echo fixture\n")
        self.git("add", ".gitattributes", "fixture.bat")
        self.git("-c", "user.name=Test", "-c", "user.email=test@example.invalid",
                 "commit", "-m", "attributes")
        head = self.git("rev-parse", "HEAD").strip()
        clone = self.root / "clone"
        subprocess.run(["git", "clone", str(self.source), str(clone)], check=True, capture_output=True)
        self.assertEqual(b"echo fixture\r\n", (clone / "fixture.bat").read_bytes())
        verify_checkout(clone, head)
        self.git("update-index", "--assume-unchanged", "fixture.bat", cwd=clone)
        (clone / "fixture.bat").write_bytes(b"echo modified\r\n")
        with self.assertRaises(ValueError):
            verify_checkout(clone, head)

    def test_untracked_and_ignored_content_is_refused(self):
        for name in ("untracked.c", "ignored.c"):
            with self.subTest(name=name):
                (self.source / ".git/info/exclude").write_text("ignored.c\n")
                file = self.source / name
                file.write_text("unexpected\n")
                with self.assertRaises(ValueError):
                    verify_checkout(self.source, self.head)
                file.unlink()

    def test_existing_unverified_path_is_never_overwritten(self):
        destination = self.root / "deps" / "fixture"
        destination.mkdir(parents=True)
        (destination / "sentinel").write_text("user content")
        with self.assertRaises(ValueError):
            prepare_dependency(self.dependency, self.root / "deps", fetch=True)
        self.assertEqual("user content", (destination / "sentinel").read_text())

    def test_missing_offline_source_fails_without_creating_checkout(self):
        with self.assertRaises(ValueError):
            prepare_dependency(self.dependency, self.root / "deps", fetch=False)
        self.assertFalse((self.root / "deps" / "fixture").exists())

    def test_explicit_fetch_clones_exact_detached_revision(self):
        destination = prepare_dependency(self.dependency, self.root / "deps", fetch=True)
        verify_checkout(destination, self.head)
        self.assertEqual("HEAD", self.git("rev-parse", "--abbrev-ref", "HEAD", cwd=destination).strip())
        # Rerunning does not reset or replace an existing checkout.
        (destination / "source.c").write_text("changed\n")
        with self.assertRaises(ValueError):
            prepare_dependency(self.dependency, self.root / "deps", fetch=True)
        self.assertEqual("changed\n", (destination / "source.c").read_text())

    def test_parent_repository_is_not_a_dependency_checkout(self):
        child = self.source / "child"
        child.mkdir()
        with self.assertRaises(ValueError):
            verify_checkout(child, self.head)

    def test_imported_config_hashes_are_verified(self):
        config = self.root / "configuration.h"
        config.write_bytes(b"locked configuration\n")
        lock = {"config_sha256": {"configuration.h": hashlib.sha256(config.read_bytes()).hexdigest()}}
        verify_configs(lock, module=self.root)
        config.write_bytes(b"modified configuration\n")
        with self.assertRaises(ValueError):
            verify_configs(lock, module=self.root)

    def test_cli_requires_explicit_fetch_and_preserves_modified_checkouts(self):
        module = self.root / "module"
        (module / "tools").mkdir(parents=True)
        script = module / "tools/prepare_native.py"
        shutil.copyfile(Path(__file__).with_name("prepare_native.py"), script)
        (module / "dependencies.lock.json").write_text(json.dumps({
            "config_sha256": {}, "source_config_sha256": {}, "dependencies": [self.dependency]}))
        missing = subprocess.run([sys.executable, str(script)], capture_output=True, text=True)
        self.assertEqual(1, missing.returncode)
        self.assertIn("run prepareNative explicitly", missing.stderr)
        self.assertFalse((module / "build/deps/fixture").exists())
        fetched = subprocess.run([sys.executable, str(script), "--fetch"], capture_output=True, text=True)
        self.assertEqual(0, fetched.returncode, fetched.stderr)
        lock_file = module / "dependencies.lock.json"
        lock = json.loads(lock_file.read_text())
        lock["source_config_sha256"] = {"fixture/source.c": "0" * 64}
        lock_file.write_text(json.dumps(lock))
        bad_config = subprocess.run([sys.executable, str(script)], capture_output=True, text=True)
        self.assertEqual(1, bad_config.returncode)
        self.assertIn("configuration hash mismatch", bad_config.stderr.lower())
        lock["source_config_sha256"] = {}
        lock_file.write_text(json.dumps(lock))
        modified = module / "build/deps/fixture/source.c"
        modified.write_text("user modification\n")
        refused = subprocess.run([sys.executable, str(script), "--fetch"], capture_output=True, text=True)
        self.assertEqual(1, refused.returncode)
        self.assertEqual("user modification\n", modified.read_text())


if __name__ == "__main__":
    unittest.main()
