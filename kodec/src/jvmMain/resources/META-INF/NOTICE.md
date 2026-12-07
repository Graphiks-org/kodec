# Notices

kodec — image codecs for Kotlin Multiplatform.

kodec's Kotlin code is licensed under **The MIT License** (see the root
`LICENSE` file).

The published jar embeds the following independently licensed native
libraries (design §6.10). Their licence texts accompany the artifact as
classified licence files on the Maven publication and in
`kodec-native/LICENSES/`:

- **libpng** — the PNG Reference Library license version 2
  (`libpng-LICENSE.txt`).
- **libjpeg-turbo** — the IJG licence and the BSD 3-clause licence
  (`libjpeg-turbo-LICENSE.md`, `libjpeg-turbo-README.ijg`), with the SIMD
  extension notice (`libjpeg-turbo-SIMD.txt`).
- **libwebp** — the BSD 3-clause licence (`libwebp-COPYING.txt`) and its
  patents notice (`libwebp-PATENTS.txt`).
- **zlib** — the zlib licence (`zlib-LICENSE.txt`) as adapted by the
  Chromium project (the feature-detection and SIMD additions carry
  `Chromium-BSD.txt`).

This software uses no other third-party native components. The vendored
build-recipe provenance licences (the BSD notices for the adapted build
files) remain in `kodec-native/LICENSES/` and govern those build files,
not the shipped binaries.
