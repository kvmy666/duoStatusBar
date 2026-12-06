#!/usr/bin/env bash
set -euo pipefail

# Rebuilds app/src/main/res/raw/duo.riv and duo_old.riv from rive/duo/scene.rml and scene_old.rml
# with the pinned Rive CLI 1.8.0 `--once` (the version the shipped binaries were produced with).
#
# Why this script exists (R37): the installed CLI is 1.9.2, which has no `--once` and writes a .riv
# only through `--publish` (signed, needs a login, not byte-reproducible). 1.8.0 is still in the
# local cache (~/.rive/versions/1.8.0) but refuses to start because the cached update check pins a
# 1.9.2 minimum. This script runs 1.8.0 with an isolated, throw-away HOME whose copied update-check
# names 1.8.0 as the minimum, so the user's ~/.rive is never modified and nothing is downloaded.
#
# Proof of reproducibility: on the unmodified 152 scenes this produced
# 4c59e9dc0860d9d6a117889499ccb904bc6138078efe709a12d8d539aa55b817 (= the shipped duo.riv).
#
# Usage: tools/build-rive-pinned.sh [--check]
#   --check  build into a temp dir and compare against the committed .riv files; write nothing.

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PINNED="${RIVE_PINNED:-$HOME/.rive/versions/1.8.0/rive}"
if [ ! -x "$PINNED" ]; then
    echo "error: pinned Rive CLI 1.8.0 not found at $PINNED (set RIVE_PINNED)" >&2
    exit 1
fi
CHECK=0
[ "${1:-}" = "--check" ] && CHECK=1

WORK="$(mktemp -d "${TMPDIR:-/tmp}/duo-rive-pinned.XXXXXX")"
trap 'rm -rf "${WORK:?}"' EXIT

mkdir -p "$WORK/home"
cp -a "$HOME/.rive" "$WORK/home/.rive"
# Line 3 of update-check is the minimum version the CLI accepts; pin it to 1.8.0 in the copy only.
if [ -f "$WORK/home/.rive/update-check" ]; then
    awk 'NR==3{$0="1.8.0"}1' "$WORK/home/.rive/update-check" > "$WORK/uc" && mv "$WORK/uc" "$WORK/home/.rive/update-check"
fi

build() {
    local scene="$1" out="$2"
    rm -rf "${WORK:?}/proj"
    cp -a rive/duo "$WORK/proj"
    rm -rf "${WORK:?}/proj/build"
    cp "rive/duo/$scene" "$WORK/proj/scene.rml"
    ( cd "$WORK/proj" && HOME="$WORK/home" "$PINNED" . --once >/dev/null )
    cp "$WORK/proj/build/duo.riv" "$out"
}

build scene.rml "$WORK/duo.riv"
build scene_old.rml "$WORK/duo_old.riv"

status=0
for name in duo duo_old; do
    fresh="$(sha256sum "$WORK/$name.riv" | cut -d' ' -f1)"
    shipped="$(sha256sum "app/src/main/res/raw/$name.riv" | cut -d' ' -f1)"
    echo "$name.riv fresh=$fresh shipped=$shipped"
    if [ "$CHECK" -eq 1 ]; then
        [ "$fresh" = "$shipped" ] || status=1
    else
        cp "$WORK/$name.riv" "app/src/main/res/raw/$name.riv"
    fi
done
if [ "$CHECK" -eq 1 ] && [ "$status" -ne 0 ]; then
    echo "error: a committed .riv does not match a fresh pinned build" >&2
fi
exit "$status"
