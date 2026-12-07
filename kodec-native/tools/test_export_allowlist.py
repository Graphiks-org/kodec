"""Verifies that the final binary dynamically exports exactly the kodec
entries of config/exported_symbols.txt — the file is the source of truth
(what CMake feeds the linker's export list), and this verifier holds the
built binary to it.

Required before binding integration: the upstream libpng/libjpeg/
libwebp/zlib symbols must not appear in the dynamic export trie
(interposition risk when the library is loaded next to the binding's own
Skia codecs). The symtab may still list them; the export trie is what
counts (LC_DYLD_EXPORTS_TRIE / export_off of LC_DYLD_INFO_ONLY).
"""
import re
import struct
import subprocess
import unittest
from pathlib import Path

MODULE = Path(__file__).resolve().parents[1]
EXPORTS = MODULE / "config/exported_symbols.txt"
HEADER = MODULE / "include/kodec.h"


def declared_symbols():
    """The KODEC_API entry points the frozen header declares — the config file's
    convention (the Mach-O leading underscore; the config IS a Mach-O export
    list). See declared_entry_points for the per-format form."""
    return declared_entry_points(macho=True)


def declared_entry_points(macho: bool):
    """The KODEC_API entry points the frozen header declares — the contract the
    allowlist must track (never a hand-copied copy). Mach-O prefixes a leading
    underscore (the config file's and the export trie's convention); ELF's
    .dynsym carries the bare names (the publication matrix's Linux jobs)."""
    import re
    text = HEADER.read_text()
    names = set(re.findall(r"KODEC_API\s+[\w\s\*]+?\b(kdc_\w+)\s*\(", text))
    return {"_" + name for name in names} if macho else names


def dylib_path():
    for name in ("libkodec.dylib", "libkodec.so"):
        candidate = MODULE / "build/native" / name
        if candidate.is_file():
            return candidate
    return None


def _uleb(data, pos):
    value = shift = 0
    while True:
        b = data[pos]
        pos += 1
        value |= (b & 0x7F) << shift
        if not b & 0x80:
            return value, pos
        shift += 7


def macos_exported_symbols(path):
    """Symbols of the export trie of a 64-bit Mach-O dylib."""
    blob = path.read_bytes()
    magic = struct.unpack_from("<I", blob, 0)[0]
    if magic not in (0xFEEDFACF, 0xCFFAEDFE):
        raise ValueError("not a 64-bit Mach-O")
    endian = "<" if magic == 0xFEEDFACF else ">"
    ncmds = struct.unpack_from(endian + "I", blob, 16)[0]
    off = 32
    export_off = export_size = 0
    for _ in range(ncmds):
        cmd, cmdsize = struct.unpack_from(endian + "II", blob, off)
        cand_off = cand_size = 0
        if cmd == 0x33:  # LC_DYLD_EXPORTS_TRIE
            cand_off = struct.unpack_from(endian + "I", blob, off + 8)[0]
            cand_size = struct.unpack_from(endian + "I", blob, off + 12)[0]
        elif cmd in (0x1D, 0x80000022):  # LC_DYLD_INFO / LC_DYLD_INFO_ONLY
            cand_off = struct.unpack_from(endian + "I", blob, off + 40)[0]
            cand_size = struct.unpack_from(endian + "I", blob, off + 44)[0]
        if cand_size > 0 and export_size == 0:
            export_off, export_size = cand_off, cand_size
        off += cmdsize
    if not export_size:
        return set()
    trie = blob[export_off:export_off + export_size]

    names = set()

    def walk(pos, prefix):
        terminal_size, pos = _uleb(trie, pos)
        if terminal_size:
            flags, _ = _uleb(trie, pos)
            names.add(prefix)
            pos += terminal_size
        child_count = trie[pos]
        pos += 1
        for _ in range(child_count):
            label_end = trie.index(b"\0", pos)
            label = trie[pos:label_end].decode()
            child, pos = _uleb(trie, label_end + 1)
            walk(child, prefix + label)

    walk(0, "")
    return names


def linux_exported_symbols(path):
    out = subprocess.check_output(["nm", "-D", "--defined-only", str(path)], text=True)
    return {line.split()[-1] for line in out.splitlines() if line.strip()}


class ExportAllowlistTest(unittest.TestCase):
    def test_allowlist_file_tracks_the_header_contract(self):
        # The config is the allowlist CMake feeds the linker; it must carry
        # exactly the KODEC_API entry points the frozen header declares — a
        # header amendment without the allowlist (or vice versa) fails here.
        listed = {line.strip() for line in EXPORTS.read_text().splitlines()
                  if line.strip() and not line.startswith("#")}
        self.assertEqual(declared_symbols(), listed)

    def test_built_binary_exports_only_kodec_entry_points(self):
        path = dylib_path()
        if path is None:
            self.fail("binary not built (buildNative required) — in CI, a "
                      "broken build must not hide behind a SKIP")
        macho = path.suffix == ".dylib"
        exported = macos_exported_symbols(path) if macho \
            else linux_exported_symbols(path)
        self.assertEqual(declared_entry_points(macho), exported)

    def test_no_upstream_codec_symbols_in_export_trie(self):
        path = dylib_path()
        if path is None:
            self.fail("binary not built (buildNative required) — in CI, a "
                      "broken build must not hide behind a SKIP")
        exported = macos_exported_symbols(path) if path.suffix == ".dylib" \
            else linux_exported_symbols(path)
        leaked = [s for s in exported
                  if re.search(r"(WebP|SharpYuv|png_|jpeg_|inflate|zlibVersion|compress)", s)
                  and not s.startswith("_kdc_")]
        self.assertEqual([], leaked)


if __name__ == "__main__":
    unittest.main()
