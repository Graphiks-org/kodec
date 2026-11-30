# Native dependency notices

This software is based in part on the work of the Independent JPEG Group.

The sources are cloned at the exact revisions in `../dependencies.lock.json`.
No dependency source is modified. This directory preserves their notices:

| File | Locked source |
| --- | --- |
| libpng-LICENSE.txt | libpng / LICENSE |
| libjpeg-turbo-LICENSE.md | libjpeg-turbo / LICENSE.md |
| libjpeg-turbo-README.ijg | libjpeg-turbo / README.ijg (complete) |
| libjpeg-turbo-SIMD.txt | libjpeg-turbo / simd/nasm/jsimdext.inc (notice) |
| libwebp-COPYING.txt | libwebp / COPYING |
| libwebp-PATENTS.txt | libwebp / PATENTS |
| zlib-LICENSE.txt | zlib / LICENSE |
| Skia-BSD.txt | Skia / LICENSE (build recipes/configuration adaptation only) |
| Chromium-BSD.txt | Chromium / LICENSE (zlib SIMD/CPU feature code) |

Chromium's repository-wide notice was retrieved from
`https://chromium.googlesource.com/chromium/src/+/refs/heads/main/LICENSE?format=TEXT`
on 2026-10-05; the committed text is a notice, not an executable dependency.

Per-file notices remain in the pristine dependency checkouts, including
Chromium's BSD-licensed zlib optimizations and Arm's JPEG SIMD contributions.
The module's CMake recipe is a marked adaptation of Skia build recipes, not a
claim that those recipes or dependencies were authored by this module.
