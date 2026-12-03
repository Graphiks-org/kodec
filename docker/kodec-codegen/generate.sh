#!/usr/bin/env bash
# Run the kodec binding generation pipeline inside the codegen container.
set -euo pipefail

JDK_HOME="${JDK_HOME:-/opt/java/openjdk}"
LLVM_HOME="${LLVM_HOME:-/usr/lib/llvm-18}"
REPO=/work
KEXTRACT_DIR="${KEXTRACT_DIR:-$REPO/third_party/kextract}"
REQUIRED_KEXTRACT_REVISION=e1d922eefb6b65887c6cc4bd98370ad2d7ba8b45
OUT_KT="$REPO/kodec/src/jvmMain/kotlin/org/graphiks/kodec/internal/jvm/generated"
STAGING_KT="$REPO/kodec/build/kextract-generated"
GENERATED_KT="$OUT_KT"
HEADER_INPUT="$REPO/kodec-native/include/kodec.h"

echo "[gen] llvm=$LLVM_HOME jdk=$JDK_HOME"

if [[ ! -x "$KEXTRACT_DIR/gradlew" ]]; then
    echo "[gen] kextract submodule is missing: $KEXTRACT_DIR" >&2
    echo "[gen] initialize it with: git submodule update --init third_party/kextract" >&2
    exit 1
fi

actual_kextract_revision="$(git -C "$KEXTRACT_DIR" rev-parse HEAD)"
if [[ "$actual_kextract_revision" != "$REQUIRED_KEXTRACT_REVISION" ]]; then
    echo "[gen] expected kextract $REQUIRED_KEXTRACT_REVISION, found $actual_kextract_revision" >&2
    exit 1
fi
if [[ -n "$(git -C "$KEXTRACT_DIR" status --porcelain --untracked-files=all)" ]]; then
    echo "[gen] kextract worktree must be clean at $REQUIRED_KEXTRACT_REVISION" >&2
    exit 1
fi

rm -rf "$STAGING_KT"
mkdir -p "$STAGING_KT"

echo "[gen] building kextract at $actual_kextract_revision"
(
    cd "$KEXTRACT_DIR"
    # The packaged runtime and LLVM libraries are architecture-specific, while
    # Gradle's up-to-date state does not include the Docker platform. Rebuild
    # them so an earlier arm64 run cannot leak into canonical amd64 generation.
    ./gradlew --no-daemon \
        -Pjdk_home="$JDK_HOME" \
        -Pllvm_home="$LLVM_HOME" \
        clean \
        createKextractImage
)
KEXTRACT="$KEXTRACT_DIR/build/kextract/bin/kextract"
[[ -x "$KEXTRACT" ]]
"$KEXTRACT" --help >/dev/null 2>&1

args=(
    -t org.graphiks.kodec.internal.jvm.generated
    -o "$STAGING_KT"
    # No -l: with a library name kextract emits a LOOKUP that dlopens it
    # verbatim (SymbolLookup.libraryLookup("kodec", …)) at class-init — no
    # lib-prefix/suffix mapping, so a normal libkodec.so/dylib would never
    # resolve. Without it every symbol resolves lazily through
    # SymbolLookup.loaderLookup(), and the wrapper controls loading
    # (System.load of the materialized libkodec) before first use.
    # kextract prepends its bundled clang builtin headers; in hosted mode their
    # stdint.h wrapper falls back to include_next and finds no system headers in
    # the parse. Freestanding makes the bundled headers self-sufficient
    # (kodec.h's fixed-width types resolve from the bundle itself).
    -A -ffreestanding
)
# The whole libkodec C ABI: this list tracks kodec.h exactly (the decoder
# functions of the original contract, plus the encoder session added by the
# encoding plan's additive header amendment).
for function in \
    kdc_decoder_new kdc_decoder_free \
    kdc_decoder_push kdc_decoder_eof \
    kdc_decoder_info kdc_decoder_profile kdc_decoder_frame kdc_decoder_planes \
    kdc_decoder_configure kdc_decoder_output_size \
    kdc_decoder_read kdc_decoder_read_planes \
    kdc_encoder_new kdc_encoder_free \
    kdc_encoder_write kdc_encoder_read kdc_encoder_finish
do
    args+=(--include-function "$function")
done

# The handle types are opaque typedefs; the four record structs ship both their
# layout and their typedef spelling (kodec.h defines no kdc_size struct).
args+=(--include-typedef kdc_decoder)
args+=(--include-typedef kdc_encoder)
for struct in kdc_info kdc_frame kdc_output kdc_planes; do
    args+=("--include-struct" "$struct" "--include-typedef" "$struct")
done
# The six enum typedefs expose the named C constants as Kotlin functions.
for enum in kdc_status kdc_format kdc_profile_kind kdc_disposal kdc_blend kdc_chroma; do
    args+=(--include-typedef "$enum")
done

echo "[gen] generating Kotlin FFM bindings with kextract"
"$KEXTRACT" "${args[@]}" "$HEADER_INPUT"

# kextract derives the output file name from the input header's spelling
# (kodec.h -> kodec_h.kt). The tracked binding is the conventionally
# capitalized Kodec_h.kt; the rename is deterministic and part of this
# pipeline, so regeneration stays byte-stable.
RAW_KT="$STAGING_KT/org/graphiks/kodec/internal/jvm/generated/kodec_h.kt"
if [[ ! -f "$RAW_KT" ]]; then
    echo "[gen] kextract produced no kodec_h.kt under $STAGING_KT" >&2
    find "$STAGING_KT" -type f >&2
    exit 1
fi

rm -rf "$GENERATED_KT"
mkdir -p "$GENERATED_KT"
mv "$RAW_KT" "$GENERATED_KT/Kodec_h.kt"

# Generated code sits beside hand-written public API under the module's
# explicit-API discipline. kextract emits default-public declarations and
# setter helpers with inferred return types, so exempt the file itself via a
# file-level suppression. Prepending is deterministic: regeneration stays
# byte-stable.
SUPPRESS='@file:Suppress("NO_EXPLICIT_VISIBILITY_IN_API_MODE", "NO_EXPLICIT_RETURN_TYPE_IN_API_MODE")'
for file in "$GENERATED_KT"/*.kt; do
    if ! grep -q '^@file:Suppress' "$file"; then
        printf '%s\n\n' "$SUPPRESS" | cat - "$file" > "$file.tmp"
        mv "$file.tmp" "$file"
    fi
done

# kextract emits indentation-only blank lines. Normalize generated whitespace
# so regenerated sources pass Git's whitespace checks without altering bindings.
perl -0pi -e 's/[ \t]+$//mg; s/\n{2,}\z/\n/' "$GENERATED_KT"/*.kt

if ! git -C "$REPO" ls-files --error-unmatch "$GENERATED_KT/Kodec_h.kt" >/dev/null; then
    echo "[gen] generated binding must remain tracked: $GENERATED_KT/Kodec_h.kt" >&2
    echo "[gen] (first run: stage it with git add, then rerun)" >&2
    exit 1
fi
if [[ -n "$(git -C "$REPO" ls-files --others --exclude-standard -- "$GENERATED_KT")" ]]; then
    echo "[gen] generated package contains untracked output: $GENERATED_KT" >&2
    exit 1
fi
if ! git -C "$REPO" diff --quiet -- "$GENERATED_KT"; then
    echo "[gen] generated binding differs from the tracked working tree" >&2
    git -C "$REPO" diff -- "$GENERATED_KT" >&2
    exit 1
fi

echo "[gen] generated sources:"
find "$GENERATED_KT" -name '*.kt' -print
