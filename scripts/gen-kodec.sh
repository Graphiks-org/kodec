#!/usr/bin/env bash
# Regenerate the kodec JVM bindings from kodec.h through Docker.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IMAGE=kodec-codegen
# Generate tracked source on one canonical Linux LP64 architecture so kextract
# comments and architecture macros remain byte-for-byte identical on every host.
# Docker emulates amd64 when regeneration runs from an arm64 machine.
readonly DOCKER_PLATFORM=linux/amd64
GIT_COMMON_DIR="$(git -C "$REPO_ROOT" rev-parse --git-common-dir)"
if [[ "$GIT_COMMON_DIR" != /* ]]; then
    GIT_COMMON_DIR="$(cd "$REPO_ROOT/$GIT_COMMON_DIR" && pwd)"
fi
WORKTREE_GITDIR="$(git -C "$REPO_ROOT" rev-parse --absolute-git-dir)"
SUBMODULE_GITDIR="$REPO_ROOT/third_party/kextract/.git"
if [[ -f "$SUBMODULE_GITDIR" ]]; then
    # The submodule's gitdir link must be absolute: git writes it relative to
    # the HOST depth of the checkout (.git in a plain clone, deeper inside a
    # linked worktree), and inside the container (/work) that depth differs, so
    # a relative link cannot be resolved. --absolute-git-dir yields <main>/.git
    # in a plain clone and <main>/.git/worktrees/<name> in a linked worktree;
    # the common-dir mount below serves the same path in the container from
    # both layouts. Idempotent.
    printf 'gitdir: %s/modules/third_party/kextract\n' "$WORKTREE_GITDIR" > "$SUBMODULE_GITDIR"
fi

docker build --platform "$DOCKER_PLATFORM" -t "$IMAGE" "$REPO_ROOT/docker/kodec-codegen"

TTY_ARGS=()
if [[ -t 1 ]]; then
    TTY_ARGS=(-t)
fi

# Mount the common Git directory at its host path too: linked-worktree
# submodules use absolute gitdir paths, and generate.sh verifies their commit.
# The safe.directory entries let the container's root user run git over the
# runner-owned bind mount without tripping the dubious-ownership check (CI
# runners checkout as a non-root user; local worktrees as the local user).
# safe.directory matches EXACT worktree paths (git setup.c), so the
# superproject (/work) and the submodule worktree (/work/third_party/kextract)
# each need their own entry.
docker run --rm --platform "$DOCKER_PLATFORM" "${TTY_ARGS[@]}" \
    -v "$REPO_ROOT:/work" \
    -v "$REPO_ROOT:$REPO_ROOT" \
    -v "$GIT_COMMON_DIR:$GIT_COMMON_DIR:ro" \
    -v kodec-gradle-cache:/root/.gradle \
    -e GIT_CONFIG_COUNT=2 \
    -e GIT_CONFIG_KEY_0=safe.directory \
    -e GIT_CONFIG_VALUE_0=/work \
    -e GIT_CONFIG_KEY_1=safe.directory \
    -e GIT_CONFIG_VALUE_1=/work/third_party/kextract \
    "$IMAGE" bash /work/docker/kodec-codegen/generate.sh
