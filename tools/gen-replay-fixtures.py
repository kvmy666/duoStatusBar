#!/usr/bin/env python3
"""Build the dump-replay corpus from the field evidence packs.

The output is test-only, sanitised harness data: for every usable report dump the fixture carries
only the `window:` attached line, the `visibility proof failed ...` blocks (with their four-space
chain lines) and the `view tree (status bar window):` lines.  `ReplayProofParser` consumes exactly
those pieces, so no build/readers/module/user/logcat text is copied.

Run (from the repository root):

     python3 -I tools/gen-replay-fixtures.py \
         --evidence /home/abdulkarim/duoStatusBar/.pm/evidence \
         --out app/src/test/resources/replay/field \
         --packs u1127,u1129,u1130,u1201

The generator is deterministic (packs in the order given, folders sorted, no timestamps) and prints
a summary that the companion JUnit test pins.
"""

import argparse
import hashlib
import os
import re
import sys

SCHEMA = "duo-replay-corpus/1"
FIXTURE_SUFFIX = ".txt"
INDEX_NAME = "index.tsv"

RE_REPORT = re.compile(r"^(new-)?duo-report-(.+)$")
RE_ATTACHED = re.compile(r"^  attached=(true|false) size=(\d+)x(\d+)$")
RE_PROOF = re.compile(
    r"^  visibility proof failed surface=(.*?) reason=(\S+) "
    r"rect=\[(-?\d+),(-?\d+),(-?\d+),(-?\d+)\] window=(\d+)x(\d+) "
    r"visible=\[(-?\d+),(-?\d+),(-?\d+),(-?\d+)\] "
    r"culprit=(none|(\S+)#(\S+) \(left=(-?\d+), translationX=(-?[\d.]+), clip=(true|false)\))"
)
RE_CHAIN = re.compile(
    r"^    (\S+)#(\S+) bounds=\[(-?\d+),(-?\d+),(-?\d+),(-?\d+)\] "
    r"vis=(\d+) alpha=(-?[\d.]+) translationX=(-?[\d.]+) clip=(true|false) "
    r"measured=(\d+)x(\d+) lp=(\S+)x(\S+) weight=(-?[\d.]+) clipToPadding=(true|false) "
    r"padding=\[(-?\d+),(-?\d+),(-?\d+),(-?\d+)\] "
    r"content=\[(-?\d+),(-?\d+),(-?\d+),(-?\d+)\]"
)
# `id` is a plain token; `@` coordinates are not an email, so the pattern is deliberately specific.
RE_TREE = re.compile(r"^( +)(\S+) id=(\S+) (\d+)x(\d+) vis=([048]) @(-?\d+),(-?\d+)$")

# Sanitisation: any line that looks like a personal value rejects the whole fixture (loud, not
# silent). Resource *names* are safe: `id=carrier_logo`, `id=operator_name` and
# `carrier_logo_container` must pass, so each value pattern requires an `=`/`:` after the label.
SANITISE = [
    ("email", re.compile(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}")),
    ("home-path", re.compile(r"/home/")),
    ("user-message", re.compile(r"user message", re.IGNORECASE)),
    ("content-description", re.compile(r"(?i)contentDescription\s*[=:]")),
    ("content-description-token", re.compile(r"\bcd\s*[=:]")),
    (
        "labelled-value",
        re.compile(
            r"(?i)\b(ssid|wifi_ssid|carriername|carrier_name|carrier|operator|accountname|account"
            r"|imei|iccid|imsi|phone)\s*[=:]"
        ),
    ),
    ("build-identifier", re.compile(r"(?i)\b(MODEL|BRAND|DEVICE|PRODUCT|SERIAL|SERIALNO)\s*=")),
    ("timestamp", re.compile(r"\b\d{7,}\b")),
]

# Ring geometry mirrored from RingGeometry.kt so the generator can record the expected verdict,
# which the l1-1 fixtures also carry as `# expect:`.  This is the independent check the test makes.
ARTBOARD_SIZE = 120.0
ARTBOARD_HEIGHT = 136.0
RING_CENTER_Y = 77.5
RING_INK_RADIUS = 55.5
DRAWN_VISIBLE_FRACTION = 0.75


class Bounds:
    __slots__ = ("left", "top", "right", "bottom")

    def __init__(self, left, top, right, bottom):
        self.left = left
        self.top = top
        self.right = right
        self.bottom = bottom

    @property
    def width(self):
        return self.right - self.left

    @property
    def height(self):
        return self.bottom - self.top

    def contains(self, other):
        return (
            self.left <= other.left
            and self.top <= other.top
            and self.right >= other.right
            and self.bottom >= other.bottom
        )

    def __eq__(self, other):
        return (
            isinstance(other, Bounds)
            and (self.left, self.top, self.right, self.bottom)
            == (other.left, other.top, other.right, other.bottom)
        )


def intersect(a, b):
    left = max(a.left, b.left)
    top = max(a.top, b.top)
    right = max(left, min(a.right, b.right))
    bottom = max(top, min(a.bottom, b.bottom))
    return Bounds(left, top, right, bottom)


class Node:
    __slots__ = (
        "class_name", "id_name", "bounds", "visibility", "alpha", "translation_x",
        "clip_children", "measured_width", "measured_height", "lp_width", "lp_height",
        "weight", "clip_to_padding", "content",
    )


class Proof:
    __slots__ = ("surface", "reason", "rect", "window_width", "window_height", "visible", "chain")


def drawn_content(view):
    if view.width <= 0 or view.height <= 0:
        return view
    scale = min(view.width / ARTBOARD_SIZE, view.height / ARTBOARD_HEIGHT)
    cx = view.left + view.width / 2.0
    cy = view.top + (view.height - ARTBOARD_HEIGHT * scale) / 2.0 + RING_CENTER_Y * scale
    radius = RING_INK_RADIUS * scale
    import math

    return Bounds(
        math.floor(cx - radius),
        math.floor(cy - radius),
        math.ceil(cx + radius),
        math.ceil(cy + radius),
    )


def visible_fraction(rect, window):
    area = rect.width * rect.height
    if area <= 0:
        return 0.0
    left = max(rect.left, window.left)
    top = max(rect.top, window.top)
    right = min(rect.right, window.right)
    bottom = min(rect.bottom, window.bottom)
    if right <= left or bottom <= top:
        return 0.0
    return ((right - left) * (bottom - top)) / float(area)


def clip_culprit(chain, view):
    visible = view
    for node in chain[1:]:
        nxt = visible
        if node.clip_children:
            nxt = intersect(nxt, node.bounds)
        if node.clip_to_padding:
            nxt = intersect(nxt, node.content)
        if nxt != visible:
            return node
        visible = nxt
    return None


def evaluate(proof, attached):
    """Mirror of ReplayProofParser.resultFor + BoxProof.evaluate (no Android)."""
    if not proof.chain:
        return "zero-size"
    self_node = proof.chain[0]
    ancestors = proof.chain[1:]
    view = self_node.bounds
    drawn = drawn_content(view)
    window = Bounds(0, 0, proof.window_width, proof.window_height)
    window_sized = (
        proof.window_width > 0
        and proof.window_height > 0
        and proof.window_width >= drawn.width
        and proof.window_height >= drawn.height
    )
    ancestor_visible = all(n.visibility == 0 for n in ancestors)
    ancestor_invisible = any(n.visibility == 4 for n in ancestors)
    ancestor_gone = any(n.visibility == 8 for n in ancestors)
    window_visible = proof.chain[-1].visibility == 0
    clipped = clip_culprit(proof.chain, drawn) is not None
    alpha = min(n.alpha for n in proof.chain)
    if not attached:
        return "detached"
    # parentOk is assumed, as in resultFor.
    if not (self_node.visibility == 0):
        return "view-gone"
    if ancestor_gone:
        return "ancestor-gone"
    if not ancestor_visible or ancestor_invisible:
        return "ancestor-invisible"
    if view.width <= 0 or view.height <= 0:
        return "zero-size"
    if alpha <= 0:
        return "alpha0"
    if not window_sized:
        return "window-unsized"
    if not window_visible:
        return "window-hidden"
    if not window.contains(drawn) and visible_fraction(drawn, window) < DRAWN_VISIBLE_FRACTION:
        return "offscreen"
    if clipped:
        return "clipped"
    return "ok"


def parse_int(token):
    return -1 if token == "match" else (-2 if token == "wrap" else int(token))


def lp_size(value):
    return "match" if value == -1 else ("wrap" if value == -2 else str(value))


def box_number(value):
    """Mirror BoxProof.boxNumber: integral floats lose the `.0`, otherwise one decimal."""
    if value == int(value):
        return str(int(value))
    return "%.1f" % value


def canonical_chain(line):
    """Write the chain line exactly as BoxProof.nodeLine would, so the round-trip holds."""
    m = RE_CHAIN.match(line)
    if not m:
        return line
    g = m.groups()
    return (
        "    %s#%s bounds=[%s,%s,%s,%s] vis=%s alpha=%s translationX=%s clip=%s "
        "measured=%sx%s lp=%sx%s weight=%s clipToPadding=%s "
        "padding=[%s,%s,%s,%s] content=[%s,%s,%s,%s]"
        % (
            g[0], g[1], g[2], g[3], g[4], g[5], g[6],
            box_number(float(g[7])), box_number(float(g[8])), g[9],
            g[10], g[11], lp_size(parse_int(g[12])), lp_size(parse_int(g[13])),
            box_number(float(g[14])), g[15],
            g[16], g[17], g[18], g[19], g[20], g[21], g[22], g[23],
        )
    )


def parse_proof(line):
    m = RE_PROOF.match(line)
    if not m:
        return None
    p = Proof()
    p.surface = m.group(1)
    p.reason = m.group(2)
    p.rect = Bounds(int(m.group(3)), int(m.group(4)), int(m.group(5)), int(m.group(6)))
    p.window_width = int(m.group(7))
    p.window_height = int(m.group(8))
    p.visible = Bounds(int(m.group(9)), int(m.group(10)), int(m.group(11)), int(m.group(12)))
    p.chain = []
    return p


def parse_chain(line, proof):
    m = RE_CHAIN.match(line)
    if not m:
        return False
    n = Node()
    n.class_name = m.group(1)
    n.id_name = m.group(2)
    n.bounds = Bounds(int(m.group(3)), int(m.group(4)), int(m.group(5)), int(m.group(6)))
    n.visibility = int(m.group(7))
    n.alpha = float(m.group(8))
    n.translation_x = float(m.group(9))
    n.clip_children = m.group(10) == "true"
    n.measured_width = int(m.group(11))
    n.measured_height = int(m.group(12))
    n.lp_width = parse_int(m.group(13))
    n.lp_height = parse_int(m.group(14))
    n.weight = float(m.group(15))
    n.clip_to_padding = m.group(16) == "true"
    n.content = Bounds(int(m.group(21)), int(m.group(22)), int(m.group(23)), int(m.group(24)))
    proof.chain.append(n)
    return True


def compress_ranges(numbers):
    ordered = sorted(set(numbers))
    if not ordered:
        return "-"
    parts = []
    start = prev = ordered[0]
    for n in ordered[1:]:
        if n == prev + 1:
            prev = n
            continue
        parts.append(str(start) if start == prev else "%d-%d" % (start, prev))
        start = prev = n
    parts.append(str(start) if start == prev else "%d-%d" % (start, prev))
    return ",".join(parts)


def sanitise(lines):
    """Return (ok, reason, offender). `lines` are (line_number, text) output lines."""
    for number, text in lines:
        for name, pattern in SANITISE:
            if pattern.search(text):
                return False, name, "%d:%s" % (number, text)
    return True, None, None


def read_text(path):
    with open(path, "r", encoding="utf-8", errors="replace") as handle:
        return handle.read()


def module_state(diagnostics_path, dump_text):
    if os.path.isfile(diagnostics_path):
        m = re.search(r"^module state:\s*(\S+)", read_text(diagnostics_path), re.MULTILINE)
        if m:
            return m.group(1)
    m = re.search(r"^module state:\s*(\S+)", dump_text, re.MULTILINE)
    return m.group(1) if m else None


def relative_source(pack, report):
    return ".pm/evidence/%s/%s/diagnostics-dump.txt" % (pack, report)


def analyse(report_dir, pack, report):
    """Collect the usable metadata plus the exact fixture lines for one report folder."""
    info = {
        "dir": report_dir,
        "pack": pack,
        "report": report,
        "source": relative_source(pack, report),
        "exists": False,
        "bytes": 0,
        "sha": "-",
        "version": "-",
        "family": "-",
        "state": None,
        "has_module": False,
        "has_window": False,
        "attached_line": None,
        "proof_blocks": [],
        "proofs": 0,
        "tree_lines": [],
        "tree_count": 0,
        "tree_invalid": False,
        "lines": [],
    }
    dump_path = os.path.join(report_dir, "diagnostics-dump.txt")
    diagnostics_path = os.path.join(report_dir, "diagnostics.txt")
    if os.path.isfile(dump_path):
        info["exists"] = True
        info["bytes"] = os.path.getsize(dump_path)
    text = read_text(dump_path) if info["exists"] else ""
    info["state"] = module_state(diagnostics_path, text)
    if not text or not text.strip():
        return info

    with open(dump_path, "rb") as handle:
        info["sha"] = hashlib.sha256(handle.read()).hexdigest()
    info["has_module"] = re.search(r"^module:", text, re.MULTILINE) is not None
    info["has_window"] = re.search(r"^window:", text, re.MULTILINE) is not None
    m = re.search(r"^version:\s*(.+)$", text, re.MULTILINE)
    if m:
        info["version"] = m.group(1).strip()
    m = re.search(r"^\s*rom family:\s*id=(\S+)", text, re.MULTILINE) or re.search(
        r"^\s*id=(\S+)\s+label=", text, re.MULTILINE
    )
    if m:
        info["family"] = m.group(1)

    raw_lines = text.splitlines()
    declared = {}  # line number -> selected text (1-based)

    for index, raw in enumerate(raw_lines):
        line = raw.rstrip()
        number = index + 1
        attached = RE_ATTACHED.match(line)
        if attached and info["attached_line"] is None:
            info["attached_line"] = line
            declared[number] = line

    # Proof blocks: only the untimestamped `visibility proof failed` lines (two-space indent).
    current = None
    for index, raw in enumerate(raw_lines):
        line = raw.rstrip()
        number = index + 1
        if RE_PROOF.match(line):
            current = {"number": number, "lines": [line]}
            info["proof_blocks"].append(current)
            declared[number] = line
            continue
        if current is not None and RE_CHAIN.match(line):
            canonical = canonical_chain(line)
            current["lines"].append(canonical)
            declared[number] = canonical
            continue
        if current is not None:
            current = None

    # Status-bar tree only; stop at the first line that is not a two-space tree/placeholder line.
    tree_start = None
    for index, raw in enumerate(raw_lines):
        if raw.rstrip() == "view tree (status bar window):":
            tree_start = index + 1
            break
    if tree_start is not None:
        collected = []
        numbers = []
        j = tree_start
        while j < len(raw_lines) and raw_lines[j].startswith("  ") and raw_lines[j].strip():
            collected.append(raw_lines[j].rstrip())
            numbers.append(j + 1)
            j += 1
        if all(RE_TREE.match(line) for line in collected):
            info["tree_lines"] = collected
            info["tree_count"] = len(collected)
            for number, line in zip(numbers, collected):
                declared[number] = line
        elif collected:
            # A placeholder ("no status bar window attached yet") is a real no-tree report.
            info["tree_invalid"] = True

    info["proofs"] = len(info["proof_blocks"])
    info["lines"] = [(n, declared[n]) for n in sorted(declared)]
    return info


def expect_wire(info):
    """Recorded main verdict for the l1-1 convention; None when the dump has no main proof."""
    attached = info["attached_line"] is not None and "attached=true" in info["attached_line"]
    wires = []
    for block in info["proof_blocks"]:
        proof = parse_proof(block["lines"][0])
        for line in block["lines"][1:]:
            parse_chain(line, proof)
        if proof.surface == "main":
            wires.append(evaluate(proof, attached))
    if not wires:
        return None
    if len(set(wires)) != 1:
        raise SystemExit(
            "inconsistent main verdicts for %s/%s: %r" % (info["pack"], info["report"], wires)
        )
    return wires[0]


def usable_skip(info):
    """Return a skip reason for a folder that cannot become a fixture, else None."""
    if not info["exists"]:
        return "no-dump"
    if info["bytes"] == 0:
        return "empty-dump"
    if info["state"] == "NEVER_LOADED":
        return "stale-never-loaded"
    if not (info["has_module"] and info["has_window"]):
        return "no-window"
    if info["attached_line"] is None:
        return "no-window"
    return None


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--evidence",
        default=os.environ.get("DUO_EVIDENCE", "/home/abdulkarim/duoStatusBar/.pm/evidence"),
    )
    parser.add_argument("--out", default="app/src/test/resources/replay/field")
    parser.add_argument("--packs", default="u1127,u1129,u1130,u1201")
    args = parser.parse_args(argv)
    packs = [p.strip() for p in args.packs.split(",") if p.strip()]

    folders = []
    for pack in packs:
        pack_dir = os.path.join(args.evidence, pack)
        if not os.path.isdir(pack_dir):
            raise SystemExit("missing evidence pack: %s" % pack_dir)
        for name in sorted(os.listdir(pack_dir)):
            if not RE_REPORT.match(name):
                continue
            path = os.path.join(pack_dir, name)
            if os.path.isdir(path):
                folders.append((pack, name, path))

    infos = [analyse(path, pack, name) for pack, name, path in folders]

    # Dedupe by report identity (the timestamp), keeping the first usable appearance.
    canonical = {}
    order = []
    for info in infos:
        identity = RE_REPORT.match(info["report"]).group(2)
        if identity not in canonical:
            canonical[identity] = info
            order.append(identity)
        else:
            first = canonical[identity]
            if usable_skip(first) is not None and usable_skip(info) is None:
                canonical[identity] = info

    reasons = {}
    for info in infos:
        identity = RE_REPORT.match(info["report"]).group(2)
        if canonical[identity] is not info:
            reasons[id(info)] = "duplicate"
        else:
            reasons[id(info)] = usable_skip(info)

    os.makedirs(args.out, exist_ok=True)
    command = "python3 -I tools/gen-replay-fixtures.py --evidence %s --out %s --packs %s" % (
        args.evidence,
        args.out,
        ",".join(packs),
    )

    rows = []
    summary = {"folders": len(infos), "fixtures": 0, "proofs": 0, "proof_reports": 0, "tree": 0}
    skip_counts = {}
    written = set()

    for info in infos:
        identity = RE_REPORT.match(info["report"]).group(2)
        canonical_info = canonical[identity]
        skip = reasons[id(info)]
        meta = {
            "fixture": "-",
            "pack": info["pack"],
            "report": info["report"],
            "source": info["source"],
            "sha": info["sha"] if info["exists"] and info["bytes"] > 0 else "-",
            "bytes": str(info["bytes"]) if info["exists"] else "-",
            "version": info["version"] if info["exists"] and info["bytes"] > 0 else "-",
            "family": info["family"] if info["exists"] and info["bytes"] > 0 else "-",
            "proofs": "0",
            "tree": "0",
            "skip": skip or "-",
        }
        if skip is None:
            data_lines = []
            if info["attached_line"] is not None:
                data_lines.append((0, info["attached_line"]))
            for block in info["proof_blocks"]:
                data_lines.extend((0, line) for line in block["lines"])
            data_lines.extend((0, line) for line in info["tree_lines"])
            ok, reason, offender = sanitise(data_lines)
            if not ok:
                meta["skip"] = "privacy"
                skip = "privacy"
                print(
                    "WARNING: %s/%s rejected (%s): %s" % (info["pack"], info["report"], reason, offender),
                    file=sys.stderr,
                )
            else:
                fixture = "%s__%s%s" % (info["pack"], info["report"], FIXTURE_SUFFIX)
                fixture_path = os.path.join(args.out, fixture)
                header = [
                    "# source: %s lines %s" % (info["source"], compress_ranges([n for n, _ in info["lines"]])),
                    "# pack: %s" % info["pack"],
                    "# report: %s" % info["report"],
                    "# dump-sha256: %s" % info["sha"],
                    "# version: %s" % info["version"],
                    "# family: %s" % info["family"],
                    "# proofs: %d" % info["proofs"],
                    "# tree-lines: %d" % info["tree_count"],
                ]
                expect = expect_wire(info)
                if expect is not None:
                    header.append("# expect: %s" % expect)
                body = ["window:"]
                if info["attached_line"] is not None:
                    body.append(info["attached_line"])
                for block in info["proof_blocks"]:
                    body.extend(block["lines"])
                body.extend(info["tree_lines"])
                with open(fixture_path, "w", encoding="utf-8", newline="\n") as handle:
                    handle.write("\n".join(header + body) + "\n")
                written.add(fixture)
                meta["fixture"] = fixture
                meta["proofs"] = str(info["proofs"])
                meta["tree"] = str(info["tree_count"])
                summary["fixtures"] += 1
                summary["proofs"] += info["proofs"]
                summary["tree"] += info["tree_count"]
                if info["proofs"] > 0:
                    summary["proof_reports"] += 1

        if meta["skip"] != "-":
            skip_counts[meta["skip"]] = skip_counts.get(meta["skip"], 0) + 1
        rows.append(meta)

    index_path = os.path.join(args.out, INDEX_NAME)
    skip_total = sum(skip_counts.values())
    skip_order = ["no-dump", "stale-never-loaded", "no-window", "duplicate"]
    skip_order += [reason for reason in sorted(skip_counts) if reason not in skip_order]
    skip_detail = ", ".join("%s %d" % (r, skip_counts.get(r, 0)) for r in skip_order)
    with open(index_path, "w", encoding="utf-8", newline="\n") as handle:
        handle.write("# schema: %s\n" % SCHEMA)
        handle.write("# generator: %s\n" % command)
        handle.write(
            "# coverage: %d report folders = %d fixtures + %d skips (%s)\n"
            % (summary["folders"], summary["fixtures"], skip_total, skip_detail)
        )
        handle.write(
            "# note: report-stats.py dedupes cross-pack report ids (%d unique) and classifies "
            "never-loaded separately; this index is folder-level.\n" % len(canonical)
        )
        handle.write(
            "# columns: fixture\tpack\treport\tsource\tdump_sha256\tdump_bytes\tversion\t"
            "family\tproofs\ttree_lines\tskip\n"
        )
        handle.write(
            "# a row with fixture=- is an explicit skip; skip is one of "
            "no-dump, empty-dump, stale-never-loaded, no-window, duplicate, privacy\n"
        )
        handle.write(
            "# trees are kept for every usable dump while the corpus stays under the size budget; "
            "a report whose status-bar tree is a placeholder keeps proofs only (tree_lines=0)\n"
        )
        handle.write(
            "# fixture\tsourced from the untimestamped module section only; user/build/readers/logcat "
            "text is never copied\n"
        )
        for meta in rows:
            handle.write(
                "\t".join(
                    [
                        meta["fixture"], meta["pack"], meta["report"], meta["source"],
                        meta["sha"], meta["bytes"], meta["version"], meta["family"],
                        meta["proofs"], meta["tree"], meta["skip"],
                    ]
                )
                + "\n"
            )

    total_bytes = os.path.getsize(index_path)
    for name in sorted(written):
        total_bytes += os.path.getsize(os.path.join(args.out, name))

    print("report folders: %d" % summary["folders"])
    print("usable fixtures: %d" % summary["fixtures"])
    for reason in sorted(skip_counts):
        print("skip %s: %d" % (reason, skip_counts[reason]))
    print("total proofs: %d" % summary["proofs"])
    print("reports with >=1 proof: %d" % summary["proof_reports"])
    print("tree lines: %d" % summary["tree"])
    print("total bytes: %d" % total_bytes)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
