#!/usr/bin/env bash
set -euo pipefail

# R37 parity renders: draws every state R37ParityDumpTest dumped with the Rive scene at the same
# 240x272 size (the artboard wrapped in a x2 node in a temp copy; the real scene is not touched),
# then writes a side-by-side strip and a numeric per-state diff.
#
#   R37_PARITY_OUT=/some/dir ./gradlew :app:testDebugUnitTest --tests '*R37ParityDumpTest'
#   tools/r37-parity.sh /some/dir [advance]
#
# `advance` (default 3s) is how much state-machine time runs before the capture, so the timelines
# have settled. Needs the Rive CLI (1.9.x) on PATH or in ~/.rive/bin and python3 with Pillow.

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIR="${1:?usage: r37-parity.sh <dump-dir> [advance]}"
ADVANCE="${2:-3s}"
RIVE="$(command -v rive || echo "$HOME/.rive/bin/rive")"

WORK="$(mktemp -d "${TMPDIR:-/tmp}/duo-parity.XXXXXX")"
trap 'rm -rf "${WORK:?}"' EXIT

wrap() {
    python3 -I - "$1" "$2" <<'EOF'
import sys
src, dst = sys.argv[1], sys.argv[2]
t = open(src).read()
t = t.replace('<Artboard width="120" height="136"', '<Artboard width="240" height="272"', 1)
i = t.index('<Node x="60" y="77.5" name="duoGroup"')
t = t[:i] + '<Node x="0" y="0" scaleX="2" scaleY="2" name="parityZoom">\n' + t[i:]
j = t.index('<StateMachine name="Duo"')
c = t.rindex('</Node>', 0, j) + len('</Node>')
t = t[:c] + '\n</Node>\n' + t[c:]
open(dst, 'w').write(t)
EOF
}

for style in classic dual; do
    mkdir -p "$WORK/$style"
    cp "$ROOT/rive/duo/rive.yaml" "$ROOT/rive/duo/SysSans.ttf" "$WORK/$style/"
    sed -i '/^exclude:/,/scene_old.rml/d' "$WORK/$style/rive.yaml"
    if [ "$style" = classic ]; then src=scene_old.rml; else src=scene.rml; fi
    wrap "$ROOT/rive/duo/$src" "$WORK/$style/scene.rml"
done

for data in "$DIR"/*.data; do
    name="$(basename "$data" .data)"
    style="${name%%-*}"
    args=()
    while IFS= read -r line; do
        [ -n "$line" ] && args+=("--data=$line")
    done < "$data"
    ( cd "$WORK/$style" && "$RIVE" . --screenshot="$DIR/$name-rive.png" "${args[@]}" \
        --advance="$ADVANCE" >/dev/null 2>&1 )
done

python3 -I - "$DIR" <<'EOF'
import sys, os, glob
from PIL import Image, ImageChops
d = sys.argv[1]
BG = (16, 16, 24, 255)
rows = []
print("%-34s %8s %8s %8s" % ("state", "rive_ink", "comp_ink", "diff_px"))
for rp in sorted(glob.glob(os.path.join(d, "*-rive.png"))):
    name = os.path.basename(rp)[:-9]
    cp = os.path.join(d, name + "-compact.png")
    if not os.path.exists(cp):
        continue
    def flat(p):
        im = Image.open(p).convert("RGBA")
        bg = Image.new("RGBA", im.size, BG)
        bg.alpha_composite(im)
        return bg.convert("RGB")
    r, c = flat(rp), flat(cp)
    def ink(im):
        return sum(1 for px in im.getdata() if max(px) > 60)
    diff = ImageChops.difference(r, c).convert("L")
    dpx = sum(1 for v in diff.getdata() if v > 48)
    print("%-34s %8d %8d %8d" % (name, ink(r), ink(c), dpx))
    strip = Image.new("RGB", (r.width * 3 + 20, r.height), (255, 255, 255))
    strip.paste(r, (0, 0)); strip.paste(c, (r.width + 10, 0))
    strip.paste(diff.point(lambda v: 255 if v > 48 else 0).convert("RGB"), (2 * r.width + 20, 0))
    strip.save(os.path.join(d, name + "-strip.png"))
EOF
