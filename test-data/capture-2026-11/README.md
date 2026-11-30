Regression oracles for the image decoders, produced by `CaptureProbeTest` of the `codec` module of the private Skia-harness working repository. Module commit at capture time: `cbc3b079ad1d2ad4eae159ca99f26f7d090106a2`, plus the commit of the capture itself (the one adding this directory). The corpus covers animated and static GIF, animated and static WebP, JPEG, BMP and ICO on 25 real files from `skia-custom/resources/images/`, complete copies in `inputs/`.

Regeneration — warning: the test starts by wiping the whole directory pointed to by `KODEC_CAPTURE` (README included). To verify the oracles without destroying anything, first follow the non-destructive capture below; only point `KODEC_CAPTURE` at the committed directory as a deliberate act (next section).

Non-destructive verification (fresh capture in a temporary directory, compared against the committed oracles):

```bash
cd <worktree root>
export JAVA_HOME=$(/usr/libexec/java_home)
SCRATCH=$(mktemp -d)
KODEC_CAPTURE="$SCRATCH" ./codec/gradlew -p codec --offline jvmTest --tests 'org.graphiks.kanvas.codec.CaptureProbeTest' --no-daemon --max-workers=1 --rerun
diff -r -x README.md codec/test-data/capture-2026-11 "$SCRATCH"
```

Expected result: `diff -r` prints nothing. The `-x README.md` option excludes the README, rewritten by the regeneration itself. `--rerun` is required: `KODEC_CAPTURE` is not an input of the Gradle task, otherwise the run would be UP-TO-DATE.

Intentional (destructive) regeneration — the same Gradle command pointed at the committed directory; it wipes all of `codec/test-data/capture-2026-11`, README included, then writes the fresh oracles there. The README restores itself afterwards via `git checkout -- codec/test-data/capture-2026-11/README.md`; the rest is the intended replacement:

```bash
cd <worktree root>
export JAVA_HOME=$(/usr/libexec/java_home)
KODEC_CAPTURE="$PWD/codec/test-data/capture-2026-11" ./codec/gradlew -p codec --offline jvmTest --tests 'org.graphiks.kanvas.codec.CaptureProbeTest' --no-daemon --max-workers=1 --rerun
```

Without `KODEC_CAPTURE`, the test silently skips itself. The three TSVs are tab-separated, with no header line. `images.tsv` describes each image: `id, file, format, width, height, alphaType, color, origin, frameCount, repetition`, where `id` is `<format>-<name without extension>` (e.g. `gif-flightAnim`). `frames.tsv` describes each decoded frame: `id, frame, requiredFrame, duration, fullyReceived, hasAlpha, disposal, blend, x, y, w, h, result, sha256, pixels`; a non-animated image has a single row obtained without `getFrameInfo` (`requiredFrame = -1`, `duration = 0`, full rect). `planes.tsv` describes the YUV planes of the JPEGs: `id, subsampling, rowBytesY, rowBytesU, rowBytesV, chromaWidth, chromaHeight, result, sha256Y, sha256U, sha256V`.

The raw RGBA pixels of each frame are written under `pixels/` (`*.rgba` files) only when they fit in 256 KiB at most; beyond that, the `pixels` column is `-` and only the SHA-256 of the `sha256` column is authoritative. The raw Y/U/V planes are always written under `planes/` (`.y`, `.u`, `.v` files).

These files are regression oracles: they freeze the current outputs of the module before the kodec extraction. Do not regenerate them and do not modify them by hand; any observed difference is a matter for investigation, not a mechanical update.
