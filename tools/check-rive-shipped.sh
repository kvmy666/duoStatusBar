#!/usr/bin/env bash
set -euo pipefail

# Offline release gate: verify the Duo scenes (new and old) with the installed Rive CLI and compare
# the committed .riv files against pinned sha256 hashes. This gate does not rebuild the .riv files; it
# verifies the scenes and checks the binaries.
#
# The committed .riv files were produced offline by Rive 1.8.0 `--once` from
# these scenes and are verified with Rive 1.9.2.

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

# Hash ledger (one line per change; rebuild with tools/build-rive-pinned.sh, Rive 1.8.0 --once):
#   152       duo 4c59e9dc..  duo_old 464586ca..  shipped baseline
#   R37-A2-1  duo 3eeecc3a..  duo_old 5a3f4fec..  ring track declared after the fill (fill paints on top)
#   R37-A2-2  duo f896f06f..  duo_old 2f59e446..  event slot y=1; alarm recentred + fgColor-bound; both scenes (R37-A2)
SHIPPED_NEW_HASH="f896f06fbb7097075e5ece984561d74402d3861603a53030a45957618eb2344f"
SHIPPED_OLD_HASH="2f59e44680985e61c2d49f1e3ad9556cae12175960bbd37dd0819448c413ef5d"
SHIPPED_NEW="app/src/main/res/raw/duo.riv"
SHIPPED_OLD="app/src/main/res/raw/duo_old.riv"
SCENE="rive/duo/scene.rml"
SCENE_OLD="rive/duo/scene_old.rml"

if command -v rive >/dev/null 2>&1; then
    RIVE="$(command -v rive)"
elif [ -x "$HOME/.rive/bin/rive" ]; then
    RIVE="$HOME/.rive/bin/rive"
else
    echo "error: the Rive CLI ('rive') is required to verify both scenes" >&2
    echo "       install it or put it on PATH; this gate fails closed and never skips" >&2
    exit 1
fi

VERSION_LINE="$("$RIVE" --version 2>&1 | head -n 1)"
RIVE_VERSION="$(printf '%s\n' "$VERSION_LINE" | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -n 1)"
if [ -z "$RIVE_VERSION" ]; then
    echo "error: could not parse Rive CLI version from: $VERSION_LINE" >&2
    exit 1
fi
RIVE_MAJOR="${RIVE_VERSION%%.*}"
if [ "$RIVE_MAJOR" != "1" ]; then
    echo "error: Rive CLI $RIVE_VERSION is not supported; need >=1.9.1 <2.0.0" >&2
    exit 1
fi
if ! printf '1.9.1\n%s\n' "$RIVE_VERSION" | sort -V -C; then
    echo "error: Rive CLI $RIVE_VERSION is too old; need >=1.9.1 <2.0.0" >&2
    exit 1
fi

for scene in "$SCENE" "$SCENE_OLD"; do
    if [ ! -f "$scene" ]; then
        echo "error: missing Rive scene: $scene" >&2
        exit 1
    fi
done
for riv in "$SHIPPED_NEW" "$SHIPPED_OLD"; do
    if [ ! -f "$riv" ]; then
        echo "error: missing shipped Rive file: $riv" >&2
        exit 1
    fi
done

echo "using $VERSION_LINE (parsed $RIVE_VERSION)"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/duo-rive-verify.XXXXXX")"
SCENE_BACKUP="$WORK/scene.rml"

restore_scene() {
    if [ -f "$SCENE_BACKUP" ]; then
        cp -p "$SCENE_BACKUP" "$SCENE"
    fi
    rm -rf "$WORK"
}
trap restore_scene EXIT INT TERM

verify_scene() {
    local dir="$1"
    local label="$2"
    echo "verifying $label ..."
    ( cd "$dir" && "$RIVE" . --verify )
    echo "verified $label"
}

verify_scene rive/duo "$SCENE"

cp -p "$SCENE" "$SCENE_BACKUP"
cp -p "$SCENE_OLD" "$SCENE"
verify_scene rive/duo "$SCENE_OLD (swapped in as scene.rml)"
cp -p "$SCENE_BACKUP" "$SCENE"
rm -f "$SCENE_BACKUP"

hash_file() {
    sha256sum "$1" | cut -d' ' -f1
}

NEW_HASH="$(hash_file "$SHIPPED_NEW")"
OLD_HASH="$(hash_file "$SHIPPED_OLD")"

echo "$SHIPPED_NEW  $NEW_HASH"
echo "$SHIPPED_OLD  $OLD_HASH"

status=0
if [ "$NEW_HASH" != "$SHIPPED_NEW_HASH" ]; then
    echo "error: $SHIPPED_NEW hash $NEW_HASH != expected $SHIPPED_NEW_HASH" >&2
    status=1
fi
if [ "$OLD_HASH" != "$SHIPPED_OLD_HASH" ]; then
    echo "error: $SHIPPED_OLD hash $OLD_HASH != expected $SHIPPED_OLD_HASH" >&2
    status=1
fi
if [ "$status" -ne 0 ]; then
    exit "$status"
fi

echo "all Duo Rive scenes verify offline and match the shipped .riv hashes"
