#!/usr/bin/env python3
"""SHA-256 inventory of a directory tree, verified in CI.

`write` records one "<sha256>  <relative path>" line per regular file
(sorted paths, the inventory itself excluded); `check` recomputes the
digests and reports "changed:", "added:" and "missing:" paths, sorted
within each category.

`check` fails (a problem listed, ok=false) when the root is not a
directory, or when the inventory file is absent or empty: the check must
never pass for lack of an inventory.
"""
from __future__ import annotations

import argparse
import hashlib
import sys
from dataclasses import dataclass
from pathlib import Path

INVENTORY_NAME = "inventory.sha256"


def _hash_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _entries(root: Path) -> dict[str, str]:
    """Hash of every regular file under root, keyed by sorted POSIX relative path."""
    inventory = root / INVENTORY_NAME
    files = sorted(
        (path for path in root.rglob("*") if path.is_file() and path != inventory),
        key=lambda path: path.relative_to(root).as_posix())
    return {path.relative_to(root).as_posix(): _hash_file(path) for path in files}


def write(root: Path) -> int:
    entries = _entries(root)
    content = "".join(f"{digest}  {path}\n" for path, digest in entries.items())
    (root / INVENTORY_NAME).write_text(content, encoding="utf-8")
    return len(entries)


@dataclass
class Report:
    ok: bool
    problems: list[str]


def _recorded(root: Path) -> dict[str, str]:
    recorded: dict[str, str] = {}
    inventory = root / INVENTORY_NAME
    if not inventory.exists():
        return recorded
    for line in inventory.read_text(encoding="utf-8").splitlines():
        digest, separator, path = line.partition("  ")
        if not separator or path in recorded:
            raise ValueError(f"Malformed inventory line: {line!r}")
        recorded[path] = digest
    return recorded


def check(root: Path) -> Report:
    if not root.is_dir():
        return Report(ok=False, problems=[f"invalid root: {root}"])
    inventory = root / INVENTORY_NAME
    if not inventory.is_file():
        return Report(ok=False, problems=[f"missing: {INVENTORY_NAME}"])
    if not inventory.read_text(encoding="utf-8").strip():
        return Report(ok=False, problems=[f"empty: {INVENTORY_NAME}"])
    recorded = _recorded(root)
    current = _entries(root)
    changed = [f"changed: {path}" for path, digest in current.items()
               if path in recorded and recorded[path] != digest]
    added = [f"added: {path}" for path in current if path not in recorded]
    missing = [f"missing: {path}" for path in recorded if path not in current]
    problems = sorted(changed) + sorted(added) + sorted(missing)
    return Report(ok=not problems, problems=problems)


def main() -> int:
    parser = argparse.ArgumentParser(description="SHA-256 inventory of a directory tree")
    parser.add_argument("--root", type=Path, required=True, help="directory to inventory")
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--write", action="store_true",
                        help=f"write root/{INVENTORY_NAME}")
    action.add_argument("--check", action="store_true",
                        help=f"verify the tree against root/{INVENTORY_NAME}")
    arguments = parser.parse_args()
    if arguments.write:
        print(f"{write(arguments.root)} files")
        return 0
    report = check(arguments.root)
    for problem in report.problems:
        print(problem)
    if report.ok:
        print("OK")
        return 0
    return 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (ValueError, OSError) as error:
        print(f"inventory: {error}", file=sys.stderr)
        sys.exit(1)
