#!/usr/bin/env python3
"""Explicit preparation, strict verification, and offline native builds.

Network access is opt-in (--fetch). Existing paths are never reset or replaced.
Local caches provide Git objects, never mutable working-tree files.
"""
import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

MODULE = Path(__file__).resolve().parents[1]


def git_bytes(path: Path, *args: str) -> bytes:
    try:
        return subprocess.check_output(
            ["git", "--no-replace-objects", "--no-optional-locks", "-c", "core.fsmonitor=false",
             "-C", str(path), *args], stderr=subprocess.PIPE)
    except subprocess.CalledProcessError as error:
        raise ValueError(f"Not a verified Git checkout: {path}: {os.fsdecode(error.stderr).strip()}") from error


def git(path: Path, *args: str) -> str:
    return os.fsdecode(git_bytes(path, *args)).strip()


def blob_hash(content: bytes) -> bytes:
    return hashlib.sha1(b"blob " + str(len(content)).encode() + b"\0" + content).hexdigest().encode()


def verify_checkout(path: Path, revision: str) -> None:
    if not re.fullmatch(r"[0-9a-f]{40}", revision):
        raise ValueError("A full lowercase 40-character Git revision is required")
    if path.is_symlink() or not path.is_dir():
        raise ValueError(f"Dependency is not a real directory: {path}")
    if Path(git(path, "rev-parse", "--show-toplevel")).resolve() != path.resolve():
        raise ValueError(f"Dependency is not the checkout root: {path}")
    if git(path, "rev-parse", "HEAD") != revision:
        raise ValueError(f"Dependency HEAD differs from locked revision: {path}")
    # Never use status/diff or filtered hash-object here: even the initial status
    # probe can execute mutable filter.<name>.clean commands. Read only immutable
    # tree metadata, the index entries, and the actual filesystem instead.
    tree = git_bytes(path, "ls-tree", "-rz", revision)
    tracked = {}
    expected_index = []
    for entry in tree.split(b"\0"):
        if not entry:
            continue
        info, name = entry.split(b"\t", 1)
        mode, kind, expected = info.split()
        if kind != b"blob":
            raise ValueError(f"Unsupported submodule in dependency: {os.fsdecode(name)}")
        tracked[name] = (mode, expected)
        expected_index.append(mode + b" " + expected + b" 0\t" + name)
    index = git_bytes(path, "ls-files", "--stage", "-z").split(b"\0")
    if sorted(entry for entry in index if entry) != sorted(expected_index):
        raise ValueError(f"Dependency index differs from locked tree: {path}")

    # The sole permitted normalization is the locked root '*.bat text eol=crlf'
    # rule needed by libwebp. No effective attribute lookup, user attribute file,
    # info/attributes, generic text normalization, encoding conversion, or filter
    # participates. Read the declaration from its replacement-disabled blob.
    bat_crlf = False
    attributes = tracked.get(b".gitattributes")
    if attributes and attributes[0] == b"100644":
        content = git_bytes(path, "cat-file", "blob", attributes[1].decode())
        if blob_hash(content) != attributes[1]:
            raise ValueError(f"Locked attributes object has invalid content: {path}")
        bat_crlf = b"*.bat text eol=crlf" in content.splitlines()

    # Do not let ignore rules hide untracked content; never traverse symlinked
    # directories. Only the root Git administrative entry is exempt.
    for directory, directories, files in os.walk(path, followlinks=False):
        if Path(directory) == path:
            directories[:] = [name for name in directories if name != ".git"]
            files = [name for name in files if name != ".git"]
        entries = files + [name for name in directories if (Path(directory) / name).is_symlink()]
        for name in entries:
            # The tree keys carry git's "/" separators; the Windows walk uses "\\"
            # (the publication matrix's win32-x86-64 job) — normalize there only, so
            # a POSIX filename containing a literal backslash cannot collide.
            relative = os.fsencode(str((Path(directory) / name).relative_to(path)))
            if sys.platform == "win32":
                relative = relative.replace(b"\\", b"/")
            if relative not in tracked:
                raise ValueError(f"Dependency has untracked or ignored content: {path / os.fsdecode(relative)}")

    # Independently check every tracked byte/mode: assume-unchanged, skip-worktree
    # and cached timestamps cannot conceal semantic modifications.
    for name, (mode, expected) in tracked.items():
        file = path / os.fsdecode(name)
        if mode == b"120000":
            if not file.is_symlink():
                raise ValueError(f"Dependency symlink changed: {file}")
            content = os.fsencode(os.readlink(file))
        else:
            if file.is_symlink() or not file.is_file():
                raise ValueError(f"Dependency file missing or replaced: {file}")
            content = file.read_bytes()
            # The executable bit is POSIX-meaningful only: an NTFS checkout can
            # never carry it (the win32-x86-64 matrix job). The content hash below
            # still verifies every byte.
            if sys.platform != "win32" and bool(file.stat().st_mode & 0o111) != (mode == b"100755"):
                raise ValueError(f"Dependency executable mode changed: {file}")
        if blob_hash(content) != expected:
            # Only accept the exact, uniform LF -> CRLF expansion of a locked
            # LF-only .bat blob; mixed endings and any semantic edit are refused.
            canonical = content.replace(b"\r\n", b"\n")
            if (mode == b"120000" or not bat_crlf or not name.endswith(b".bat") or
                    b"\r" in canonical or content != canonical.replace(b"\n", b"\r\n") or
                    blob_hash(canonical) != expected):
                raise ValueError(f"Dependency content differs from locked Git object: {file}")


def prepare_dependency(dependency: dict, deps: Path, *, fetch: bool,
                       local_cache: Path | None = None) -> Path:
    name, revision = dependency["name"], dependency["revision"]
    if not re.fullmatch(r"[a-z0-9-]+", name):
        raise ValueError(f"Invalid dependency name: {name}")
    destination = deps / name
    if destination.exists() or destination.is_symlink():
        verify_checkout(destination, revision)
        return destination
    if not fetch:
        raise ValueError(f"Missing locked source {destination}; run prepareNative explicitly")
    deps.mkdir(parents=True, exist_ok=True)
    source = str(local_cache / name) if local_cache is not None else dependency["url"]
    # Temporary directories remain within the module's dependency area. A failed
    # clone is never mistaken for a prepared checkout on a later invocation.
    with tempfile.TemporaryDirectory(prefix=f".{name}-", dir=deps) as temporary:
        checkout = Path(temporary) / "checkout"
        subprocess.run(["git", "clone", "--no-hardlinks", "--no-checkout", source,
                        str(checkout)], check=True)
        subprocess.run(["git", "-C", str(checkout), "checkout", "--detach", revision], check=True)
        verify_checkout(checkout, revision)
        checkout.rename(destination)
    return destination


def verify_configs(lock: dict, *, module: Path = MODULE) -> None:
    for relative, expected in lock["config_sha256"].items():
        file = module / relative
        if hashlib.sha256(file.read_bytes()).hexdigest() != expected:
            raise ValueError(f"Imported configuration hash mismatch: {file}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fetch", action="store_true", help="explicitly obtain missing sources")
    parser.add_argument("--build", action="store_true", help="configure and build offline after verification")
    parser.add_argument("--local-cache", type=Path, help="directory containing Git object caches by dependency name")
    parser.add_argument("--sanitizers", action="store_true")
    args = parser.parse_args()
    lock = json.loads((MODULE / "dependencies.lock.json").read_text())
    verify_configs(lock)
    for dependency in lock["dependencies"]:
        prepare_dependency(dependency, MODULE / "build/deps", fetch=args.fetch, local_cache=args.local_cache)
    verify_configs({"config_sha256": lock.get("source_config_sha256", {})}, module=MODULE / "build/deps")
    if args.build:
        environment = os.environ.copy()
        toolchain = []
        if sys.platform == "darwin":
            for language, compiler in (("C", "clang"), ("CXX", "clang++")):
                binary = subprocess.check_output(["xcrun", "--find", compiler], text=True).strip()
                toolchain.append(f"-DCMAKE_{language}_COMPILER={binary}")
        subprocess.run(["cmake", "-S", str(MODULE), "-B", str(MODULE / "build/native"), *toolchain,
                        "-DCMAKE_BUILD_TYPE=RelWithDebInfo",
                        f"-DKODEC_SANITIZERS={'ON' if args.sanitizers else 'OFF'}"],
                       check=True, env=environment)
        subprocess.run(["cmake", "--build", str(MODULE / "build/native"), "--config", "RelWithDebInfo"],
                       check=True, env=environment)
    print("All kodec dependencies and imported configurations verified.")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (ValueError, subprocess.CalledProcessError, OSError) as error:
        print(f"prepare_native: {error}", file=sys.stderr)
        sys.exit(1)
