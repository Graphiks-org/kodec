# Original JPEG observations

Generated explicitly by `codec/tools/generate_jpeg_task6.py` through the unchanged,
verified original consumer at `codec/build/oracle/task4-cpu-complete/codec-oracle`
and immutable `task4-source`. No candidate results or shared Skia/GPU rebuilds.

`results.json` preserves **original** statuses, source metadata, requested
RGBA/UNPREMUL output, pixels, encoded bytes, and independent redecodes. The
portable Kotlin fixtures use raw container ICC rather than Skia's semantic ICC
serialization. `provenance.json` binds all inputs/results/fixtures, commands, and
the existing full reference-v3/consumer-v2 evidence at
`../pixel-conversion/build-evidence.json.gz`. Original Skia's license is retained
at `../pixel-conversion/Skia-LICENSE.txt` (see that directory's source provenance).

Coverage: 2,198 decodes (every tiny baseline/gray/progressive byte truncation,
every entropy-byte truncation of a 17x33 baseline, malformed ICC numbering,
duplicate/missing/empty segments, opaque ICC, EXIF endian/offset/count/type/value
bounds, malformed SOF/SOS). 108 encodes independently exercise alpha
OPAQUE/PREMUL/UNPREMUL, IGNORE/BLEND_ON_BLACK, quality 0/100, 420/422/444, and
untagged/explicit sRGB/linear ICC. The unchanged consumer accepts `linear`, not
an ICC path: its original linear ICC serialization equals the supplied fixture
profile. `tall_source` records the independent original encoding used as a decode
input, never a candidate round-trip.

JPEG source `getInfo()` is OPAQUE; the requested UNPREMUL output is a distinct
contract. Missing EOI does not imply failure if the original can decode all
baseline rows; progressive output selects the last completed scan. Incomplete
RGBA rows are zero-filled, including alpha, with padding untouched.

Existing canonical ICC encodes and all 108 supplemental encodes are byte-identical
on the captured macOS ARM64 configuration. A modified raw ICC creation date or
opaque large profile intentionally differs in APP2 only; raw bytes are preserved,
not silently canonicalized/dropped. Profiles over 65,519 bytes are emitted across
ordered APP2 markers and reassembled by segment number even if wire order differs.
The pinned original encoder supports only one ICC APP2; those larger raw transport
tests assert the module's mandatory conservation contract, not original byte parity.

Production uses no Skia calls. CMYK/YCCK decoding returns InvalidConversion;
cross-profile requests are refused. Pinned SkJpegEncoderImpl's legacy black blend
has a colorless destination and does not request a linear-light transform; tagged
inputs retain metadata and use the independently measured common premultiplication.
No linear-light blending or profile conversion is advertised.

## Round-1 metadata selection regressions

`association-proofs.json` specifies raw ICC expectations independently from the
generic extractor. Each recipe's **original** effective color serialization must
match its standalone original linear/sRGB/untagged control; distinctive linear
versus sRGB trailing records make the first accepted set observable. The generator
fails if either this original witness or extraction disagrees. Pinned original
`SkJpegMetadataDecoderImpl::read_metadata` skips records no larger than the ICC
header, rejects duplicate/conflicting parts *before* completion, and stops at the
first complete set. Later records cannot erase it. The already-published
`icc-duplicate` Kotlin metadata expectation was corrected from Untagged to the
original's selected linear ICC; **original JSON statuses, pixels, color-space
observations and encoded bytes are unchanged**. Regeneration checks their exact
equality against previously published observations.

New original cases include ICC trailing duplicate/conflict/different-profile,
short/empty-before-valid and invalid numbering before completion; EXIF invalid9
then valid6, header-only Exif before valid APP1, surviving entry in truncated root,
truncated/bounded sub-IFD, out-of-range sub-IFD offset, root cycle, ignored nested
sub-IFD and root/sub-IFD ordering. EXIF orientation expectations come directly from
the original consumer, never a candidate TIFF parser. Native traversal uses two
bounded frames (root and immediate Exif sub-IFD), ignores nested sub-IFD pointers,
and scans only fully available entries; first valid orientation wins in original
entry order. No recursion or automatic pixel rotation.
