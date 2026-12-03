#!/usr/bin/env python3
"""R31 offline replay harness for the v3 attach / hide / identity code.

The harness reads two dump families and turns every view tree into rows the v3 logic can be
replayed against:

* standard `dumpsys activity service com.android.systemui/.SystemUIService` output:
  `      View Hierarchy:` followed by `<fully.qualified.Class>{<hash> <FLAGS> <l,t-r,b>
  [#hex pkg:id/name] [alpha=a] ...}` lines.  Bounds are parent-relative and are accumulated to
  window-absolute bounds here.
* the module's compact report tree:
  `view tree (status bar window):` followed by `  Class id=id WxH vis=0 @x,y` lines.  The
  coordinates are already window coordinates; parent/children come from indentation.

For every tree the harness identifies UI rows by resource id, not by vendor or class:

* `status_bar`                          -> surface `home`
* `keyguard_header` / `status_icon_area`-> surface `keyguard` (the outer header wins)
* `quick_qs_status_icons`               -> surface `shade+qs`
* `shade_header_system_icons`           -> surface `shade+qs` fallback when no QS id exists

Duplicate row instances (e.g. three `quick_qs_status_icons` in one OxygenOS tree) are grouped:
`row_instances` counts them, `present_blocks` counts every `IosBlockView` below the group, and
`expected_blocks` is one per distinct row identity.  The phone-v3c keyguard row therefore reports
`expected_blocks=1` even though the captured tree contains two `IosBlockView` nodes.

Battery candidates are detected by id/class tokens (`battery`, `BatteryMeterView`,
`battery_icon_view`, `battery_combo`, `battery_meter_composable_view`, ...).  A candidate does not
need a non-zero own box: the phone-v3c keyguard `StatBatteryMeterView#battery` is 0x0 and its
visible `battery_icon_view` child is counted in `visible_descendants`.  Containers, auxiliary
batteries (headset/buds) and shared icon hosts are reported but never adopted.  An anonymous
`ComposeView` with no battery id/class token is not guessed: the row reports `no_battery` and the
`anonymous_compose_in_row` warning, so the positional Compose rule stays a lane A decision.

Matrix columns (TSV, one header line, no timestamps):

    source pack family tree_index section root_class surface row_id row_class row_instances
    row_bounds battery_class battery_id battery_bounds battery_vis battery_alpha
    battery_own_area visible_descendants max_visible_descendants candidates present_blocks
    expected_blocks reason warnings tree_warnings candidate_details

`source` is repository-relative (`.pm/evidence/...`); `section` is the dump section header;
`tree_index` is 0-based per source.  `reason` is `battery=<id>; hold=proven|leak|nonzero`,
`no_battery`, `battery_container_only`, `node_shared`, `auxiliary_battery`, or `no_row`.
`candidate_details` lists every candidate as `Class#id@l,t-r,b vis=N alpha=A area=N vd=N rank=N`,
sorted by rank.  `warnings` is a comma-separated category list (never raw dump text).

Fixture extracts (`--emit-fixtures DIR`)

    # source: .pm/evidence/phone-v3c/sysui-dump.txt
    # source-id: <base32 sha1 prefix>
    # tree: 0
    # section: View Hierarchy
    # root: com.android.systemui.shade.NotificationShadeWindowView
    # window: 0,0-1272,2772
    # pruned: row-subtrees
    # surface: keyguard
    # row_id: keyguard_header
    # row_class: com.android.systemui.statusbar.phone.KeyguardStatusBarView
    # row_instances: 1
    # row_bounds: 0,0-1272,141
    # expected_blocks: 1
    # present_blocks: 2
    # battery_class: com.oplus.systemui.statusbar.pipeline.battery.ui.view.StatBatteryMeterView
    # battery_id: battery
    # battery_bounds: 688,90-688,90
    # battery_vis: 0
    # battery_alpha: 1
    # visible_descendants: 1
    # max_visible_descendants: 1
    # candidates: 8
    # reason: battery=battery; hold=leak
    # surface: shade+qs
    ...
    0|com.android.systemui.shade.NotificationShadeWindowView|legacy_window_root|0,0-1272,2772|4|1
    1|android.widget.FrameLayout|pictorial_dynamic_view|0,0-0,0|8|1
    ...

Node lines are `depth|class|id|l,t-r,b|vis|alpha`; `id` is `-` when the view has no id; bounds are
window-absolute (computed for dumpsys, as captured for compact trees); alpha is the captured value
(default 1 when the dump omits it).  `# surface` starts a new surface block; the keys that follow
apply to that surface until the next `# surface`.  Fixtures are pruned to the recognized row
subtrees plus their ancestors, so notification rows and all text/reader/build data stay out.  Every
emitted line is checked against the same privacy patterns as `tools/check-private-data.py`; a
rejected fixture is not written and the run exits non-zero.

Usage

    python3 -I tools/replay-v3.py --evidence /home/abdulkarim/duoStatusBar/.pm/evidence \\
        --packs phone-v3c,phone-v3b,u1202b --out /tmp/r31b-out \\
        --matrix /tmp/r31b-replay-matrix.tsv

    python3 -I tools/replay-v3.py --self-test

`--fixture-select` limits fixture emission, e.g.
`phone-v3c:0=v3c-shade,phone-v3c:1=v3c-home,u1202b:duo-report-...:0=u1202b-aosp`.
"""

from __future__ import annotations

import argparse
import base64
import collections
import hashlib
import os
import re
import sys

# --------------------------------------------------------------------------------------------------
# Data model
# --------------------------------------------------------------------------------------------------


class Bounds:
    __slots__ = ("l", "t", "r", "b")

    def __init__(self, left: int, top: int, right: int, bottom: int) -> None:
        self.l = left
        self.t = top
        self.r = right
        self.b = bottom

    @property
    def width(self) -> int:
        return self.r - self.l

    @property
    def height(self) -> int:
        return self.b - self.t

    @property
    def area(self) -> int:
        return max(0, self.width) * max(0, self.height)

    def intersects(self, other: "Bounds") -> bool:
        return (
            self.area > 0
            and self.l < other.r
            and self.r > other.l
            and self.t < other.b
            and self.b > other.t
        )

    def __eq__(self, other: object) -> bool:
        return (
            isinstance(other, Bounds)
            and (self.l, self.t, self.r, self.b) == (other.l, other.t, other.r, other.b)
        )

    def __repr__(self) -> str:
        return bounds_text(self)


class Node:
    __slots__ = ("cls", "id", "depth", "rel", "abs", "vis", "alpha", "parent", "children")

    def __init__(
        self,
        cls: str,
        id_name: str,
        depth: int,
        rel: Bounds,
        vis: int,
        alpha: float,
        absolute: bool,
    ) -> None:
        self.cls = cls or "-"
        self.id = id_name or "-"
        self.depth = depth
        self.rel = rel
        self.abs = rel if absolute else Bounds(0, 0, 0, 0)
        self.vis = vis
        self.alpha = alpha
        self.parent: Node | None = None
        self.children: list[Node] = []


class Tree:
    __slots__ = ("root", "section", "kind", "nodes", "warnings")

    def __init__(
        self,
        root: Node,
        section: str,
        kind: str,
        nodes: list[Node],
        warnings: collections.Counter,
    ) -> None:
        self.root = root
        self.section = section
        self.kind = kind
        self.nodes = nodes
        self.warnings = warnings


class Source:
    __slots__ = ("pack", "report", "rel_path", "path", "kind", "family")

    def __init__(
        self,
        pack: str,
        report: str | None,
        rel_path: str,
        path: str,
        kind: str,
        family: str,
    ) -> None:
        self.pack = pack
        self.report = report
        self.rel_path = rel_path
        self.path = path
        self.kind = kind
        self.family = family


class RowResult:
    __slots__ = (
        "surface",
        "row_id",
        "row_class",
        "row_instances",
        "row_bounds",
        "battery_class",
        "battery_id",
        "battery_bounds",
        "battery_vis",
        "battery_alpha",
        "battery_own_area",
        "visible_descendants",
        "max_visible_descendants",
        "candidates",
        "candidate_details",
        "present_blocks",
        "expected_blocks",
        "reason",
        "warnings",
    )

    def __init__(self) -> None:
        self.surface = "none"
        self.row_id = "-"
        self.row_class = "-"
        self.row_instances = 0
        self.row_bounds = None
        self.battery_class = "-"
        self.battery_id = "-"
        self.battery_bounds = None
        self.battery_vis = "-"
        self.battery_alpha = "-"
        self.battery_own_area = 0
        self.visible_descendants = 0
        self.max_visible_descendants = 0
        self.candidates = 0
        self.candidate_details = "-"
        self.present_blocks = 0
        self.expected_blocks = 0
        self.reason = "no_row"
        self.warnings = []


# --------------------------------------------------------------------------------------------------
# Dump grammar
# --------------------------------------------------------------------------------------------------

# Standard dumpsys node.  The flags token is deliberately non-greedy but may contain a space
# (`I.E...... ......ID`), so the bounds anchor decides where it ends.
STD_NODE = re.compile(
    r"^(?P<indent>[ \t]*)(?P<cls>[\w.$]+)\{(?P<hash>[0-9a-fA-F]+)\s+"
    r"(?P<flags>[A-Za-z. ]+?)\s+"
    r"(?P<l>-?\d+),(?P<t>-?\d+)-(?P<r>-?\d+),(?P<b>-?\d+)"
    r"(?:\s+#(?P<hex>[0-9a-fA-F]+)(?:\s+(?P<pkg>[^:\s]+):id/(?P<id>[^\s]+))?)?"
    r"(?:\s+alpha=(?P<alpha>-?[\d.]+))?"
)

# Compact module tree node.  Some reports print an anonymous view with no class token and some
# print a negative measured width (e.g. `-4x91`); both are accepted and reported as warnings.
COMPACT_NODE = re.compile(
    r"^(?P<indent>\s*)(?:(?P<cls>\S+)\s+)?id=(?P<id>\S+) "
    r"(?P<w>-?\d+)x(?P<h>-?\d+) vis=(?P<vis>[048]) @(?P<x>-?\d+),(?P<y>-?\d+)\s*$"
)

SECTION_END = re.compile(
    r"^\s*(?:SystemUI TableSection (?:START|END):|CRITICAL dump took|Dump took|"
    r"View Hierarchy:|view tree \()"
)

ROW_SURFACE = {
    "status_bar": "home",
    "keyguard_header": "keyguard",
    "status_icon_area": "keyguard",
    "quick_qs_status_icons": "shade+qs",
    "shade_header_system_icons": "shade+qs",
}

# A battery-looking node with one of these ids is a container/shared host, not an adoptable
# battery node.  The v3 hold rule adopts the concrete battery view, never the icon strip.
SHARED_IDS = {
    "system_icon_area",
    "system_icons",
    "system_icons_container",
    "statusIcons",
    "status_icon_area",
    "quick_qs_status_icons",
    "shade_header_system_icons",
    "status_bar",
    "status_bar_contents",
}

LEAF_BATTERY_IDS = {
    "battery_icon_view",
    "battery_content",
    "battery_text",
    "battery_percentage_view",
    "battery_charge_icon",
    "battery_charge_reverse",
    "battery_charge_out_image",
    "battery_icon_container",
    "battery_image",
    "hollow_battery_image",
    "battery_percentage_mark_view",
    "stat_battery_view",
}

AUXILIARY_BATTERY_TOKENS = ("bluetooth", "headset", "buds", "wearable", "device_battery", "cli_battery")

# --------------------------------------------------------------------------------------------------
# Privacy
# --------------------------------------------------------------------------------------------------

# Mirrors tools/check-private-data.py plus the fixture conventions in tools/gen-replay-fixtures.py.
# The value patterns require `=`/`:` after a label, so resource names such as `carrier_logo`,
# `operator_name`, `wifi_ssid_icon` and `phone` in a node line stay allowed.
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
    (
        "private-ipv4",
        re.compile(
            r"\b(?:192\.168\.\d{1,3}\.\d{1,3}|10\.\d{1,3}\.\d{1,3}\.\d{1,3}"
            r"|172\.(?:1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3})\b"
        ),
    ),
    ("mac", re.compile(r"(?<![0-9A-Fa-f:-])(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}(?![0-9A-Fa-f:-])")),
    (
        "ipv6",
        re.compile(
            r"(?<![0-9A-Fa-f:])(?:[0-9A-Fa-f]{1,4}:){3,}[0-9A-Fa-f]{0,4}(?![0-9A-Fa-f:])"
            r"|\bfe80::[0-9A-Fa-f:]*|\b(?:fc|fd)[0-9A-Fa-f]{2}:[0-9A-Fa-f:]+"
            r"|\b(?:2001|2600):[0-9A-Fa-f:]+"
        ),
    ),
]

# --------------------------------------------------------------------------------------------------
# Formatting helpers
# --------------------------------------------------------------------------------------------------


def bounds_text(bounds: Bounds | None) -> str:
    if bounds is None:
        return "-"
    return "%d,%d-%d,%d" % (bounds.l, bounds.t, bounds.r, bounds.b)


def alpha_text(alpha: float) -> str:
    text = ("%.3f" % alpha).rstrip("0").rstrip(".")
    return text if text else "0"


def slug(text: str) -> str:
    value = re.sub(r"[^a-z0-9]+", "-", text.lower()).strip("-")
    return value or "tree"


def source_id(*parts: str) -> str:
    digest = hashlib.sha1("|".join(parts).encode("utf-8")).digest()
    # Base32 keeps letters and 2-7 only; lower-cased it cannot contain a long digit run.
    return base64.b32encode(digest).decode("ascii").rstrip("=").lower()[:10]


def fixture_source_label(source: Source, section: str) -> str:
    if source.pack in ("phone-v3c", "phone-v3b"):
        return ".pm/evidence/%s/sysui-dump.txt" % source.pack
    family = source.family if source.family and source.family != "-" else "unknown"
    return ".pm/evidence/u1202b/%s/%s" % (slug(family), slug(section))


# --------------------------------------------------------------------------------------------------
# Tree parsing
# --------------------------------------------------------------------------------------------------


def iter_descendants(node: Node):
    for child in node.children:
        yield child
        yield from iter_descendants(child)


def subtree_excluding(node: Node, excluded_ids: set[str]) -> list[Node]:
    """Descendants of `node`, stopping at row ids that belong to another surface."""
    out: list[Node] = []

    def walk(current: Node) -> None:
        for child in current.children:
            if child.id in excluded_ids:
                continue
            out.append(child)
            walk(child)

    walk(node)
    return out


def _build_tree(
    entries: list[Node],
    section: str,
    kind: str,
    warnings: collections.Counter,
    absolute: bool,
) -> Tree | None:
    if not entries:
        return None
    root = entries[0]
    root.parent = None
    root.depth = 0
    if not absolute:
        root.abs = root.rel
    stack: list[Node] = [root]
    for node in entries[1:]:
        if node.depth <= 0:
            warnings["multiple_roots"] += 1
            node.depth = 1
        while stack and stack[-1].depth >= node.depth:
            stack.pop()
        if not stack:
            warnings["orphan_node"] += 1
            parent = root
        else:
            parent = stack[-1]
            if parent.depth + 1 != node.depth:
                warnings["depth_jump"] += 1
        node.parent = parent
        parent.children.append(node)
        stack.append(node)

    if not absolute:
        def assign(current: Node) -> None:
            parent = current.parent
            if parent is not None:
                current.abs = Bounds(
                    parent.abs.l + current.rel.l,
                    parent.abs.t + current.rel.t,
                    parent.abs.l + current.rel.r,
                    parent.abs.t + current.rel.b,
                )
            for child in current.children:
                assign(child)

        assign(root)
    return Tree(root, section, kind, entries, warnings)


def parse_standard_section(
    lines: list[str], header_index: int
) -> tuple[Tree | None, collections.Counter]:
    warnings: collections.Counter = collections.Counter()
    first = header_index + 1
    while first < len(lines) and not lines[first].strip():
        first += 1
    if first >= len(lines):
        return None, warnings
    first_match = STD_NODE.match(lines[first])
    if first_match is None:
        warnings["unparsed_root"] += 1
        return None, warnings
    base_indent = len(first_match.group("indent"))
    entries: list[Node] = []

    for index in range(first, len(lines)):
        raw = lines[index]
        if not raw.strip():
            # A blank line can sit inside a tree; only stop when the next non-blank line is no
            # longer part of this tree (dedented below its node indent).
            next_index = index + 1
            while next_index < len(lines) and not lines[next_index].strip():
                next_index += 1
            if next_index < len(lines):
                next_indent = len(lines[next_index]) - len(lines[next_index].lstrip())
                if next_indent >= base_indent:
                    continue
            break
        if SECTION_END.match(raw) and index != first:
            break
        indent = len(raw) - len(raw.lstrip())
        match = STD_NODE.match(raw)
        if match is None and "viewString=" in raw:
            position = raw.find("viewString=") + len("viewString=")
            match = STD_NODE.match(raw[:indent] + raw[position:])
        if match is None:
            if indent < base_indent:
                warnings["dedented-line"] += 1
            else:
                warnings["unparsed-line"] += 1
            continue
        depth = max(0, (indent - base_indent) // 2)
        if (indent - base_indent) % 2:
            warnings["odd_indent"] += 1
        flags = match.group("flags").strip()
        visibility = {"V": 0, "I": 4, "G": 8}.get(flags[:1] if flags else "", 0)
        if flags[:1] not in ("V", "I", "G"):
            warnings["unknown_visibility"] += 1
        alpha = float(match.group("alpha")) if match.group("alpha") else 1.0
        rel = Bounds(
            int(match.group("l")),
            int(match.group("t")),
            int(match.group("r")),
            int(match.group("b")),
        )
        node = Node(match.group("cls"), match.group("id") or "-", depth, rel, visibility, alpha, False)
        entries.append(node)

    return _build_tree(entries, "View Hierarchy", "standard", warnings, absolute=False), warnings


def parse_compact_section(
    lines: list[str], header_index: int
) -> tuple[Tree | None, collections.Counter]:
    warnings: collections.Counter = collections.Counter()
    first = header_index + 1
    while first < len(lines) and not lines[first].strip():
        first += 1
    if first >= len(lines):
        return None, warnings
    if lines[first].strip().startswith("("):
        warnings["placeholder"] += 1
        return None, warnings
    first_match = COMPACT_NODE.match(lines[first])
    if first_match is None:
        warnings["unparsed_root"] += 1
        return None, warnings
    base_indent = len(first_match.group("indent"))
    section = lines[header_index].strip()
    entries: list[Node] = []

    for index in range(first, len(lines)):
        raw = lines[index]
        if not raw.strip():
            # A blank line can sit inside a tree; only stop when the next non-blank line is no
            # longer part of this tree (dedented below its base indent).
            next_index = index + 1
            while next_index < len(lines) and not lines[next_index].strip():
                next_index += 1
            if next_index < len(lines):
                next_indent = len(lines[next_index]) - len(lines[next_index].lstrip())
                if next_indent >= base_indent:
                    continue
            break
        indent = len(raw) - len(raw.lstrip())
        if indent < base_indent:
            break
        match = COMPACT_NODE.match(raw)
        if match is None:
            warnings["unparsed-line"] += 1
            continue
        cls = match.group("cls")
        if cls is None:
            cls = "-"
            warnings["missing_class"] += 1
        width = int(match.group("w"))
        height = int(match.group("h"))
        if width < 0 or height < 0:
            warnings["negative_size"] += 1
        x = int(match.group("x"))
        y = int(match.group("y"))
        depth = max(0, (indent - base_indent) // 2)
        if (indent - base_indent) % 2:
            warnings["odd_indent"] += 1
        rel = Bounds(x, y, x + width, y + height)
        entries.append(
            Node(cls, match.group("id"), depth, rel, int(match.group("vis")), 1.0, True)
        )

    return _build_tree(entries, section, "compact", warnings, absolute=True), warnings


def parse_trees(lines: list[str], kind: str) -> list[Tree]:
    trees: list[Tree] = []
    if kind == "standard":
        for index, line in enumerate(lines):
            if line.strip() == "View Hierarchy:":
                tree, _ = parse_standard_section(lines, index)
                if tree is not None:
                    trees.append(tree)
    else:
        for index, line in enumerate(lines):
            if line.startswith("view tree ("):
                tree, _ = parse_compact_section(lines, index)
                if tree is not None:
                    trees.append(tree)
    return trees


# --------------------------------------------------------------------------------------------------
# Row / battery analysis
# --------------------------------------------------------------------------------------------------


def row_groups(tree: Tree) -> list[tuple[str, list[Node]]]:
    by_id: dict[str, list[Node]] = {}
    for node in tree.nodes:
        if node.id in ROW_SURFACE:
            by_id.setdefault(node.id, []).append(node)
    groups: list[tuple[str, list[Node]]] = []
    if by_id.get("status_bar"):
        groups.append(("home", by_id["status_bar"]))
    keyguard = by_id.get("keyguard_header") or by_id.get("status_icon_area")
    if keyguard:
        groups.append(("keyguard", keyguard))
    shade = by_id.get("quick_qs_status_icons") or by_id.get("shade_header_system_icons")
    if shade:
        groups.append(("shade+qs", shade))
    return groups


def is_battery_candidate(node: Node) -> bool:
    return "battery" in (node.cls + " " + node.id).lower()


def is_battery_container(node: Node) -> bool:
    cls = node.cls.lower()
    id_name = node.id.lower()
    return ("battery" in cls and "container" in cls) or (
        "battery" in id_name and "container" in id_name
    )


def is_auxiliary_battery(node: Node) -> bool:
    text = (node.cls + " " + node.id).lower()
    return any(token in text for token in AUXILIARY_BATTERY_TOKENS)


def is_shared_battery_host(node: Node) -> bool:
    if node.id in SHARED_IDS:
        return True
    non_battery = ("wifi", "mobile", "signal", "clock", "notification", "privacy", "statusicons", "carrier")

    def walk(current: Node) -> bool:
        text = (current.cls + " " + current.id).lower()
        if current is not node and "battery" not in text and any(t in text for t in non_battery):
            return True
        return any(walk(child) for child in current.children)

    return walk(node)


def visible_descendants(node: Node, screen: Bounds) -> int:
    """Descendants that are effectively visible by their own captured facts.

    The candidate itself may be 0x0 or GONE (the phone-v3c keyguard box is 0x0); the count is
    about what its subtree draws.  A descendant counts when it is VISIBLE, alpha > 0, has a
    non-zero box, and that box intersects the screen/window.
    """
    count = 0
    for child in iter_descendants(node):
        if (
            child.vis == 0
            and child.alpha > 0
            and child.abs.area > 0
            and child.abs.intersects(screen)
        ):
            count += 1
    return count


def battery_score(node: Node, screen: Bounds) -> int:
    cls = node.cls.lower()
    id_name = node.id.lower()
    score = 0
    if "batterymeterview" in cls:
        score += 100
    if id_name == "battery":
        score += 80
    if id_name == "batteryremainingicon":
        score += 80
    if id_name == "battery_meter_composable_view":
        score += 70
    if id_name == "battery_composable_view":
        score += 70
    if id_name == "battery_combo":
        score += 60
    if id_name == "battery_indicator":
        score += 50
    if "batteryindicator" in cls:
        score += 50
    if "batteryview" in cls:
        score += 45
    if "batteryicon" in cls:
        score += 35
    if "common_statusbar_battery_container" in id_name or "common_battery_statusbar_container" in id_name:
        score += 10
    if "battery" in id_name:
        score += 15
    if "battery" in cls:
        score += 5
    if is_battery_container(node):
        score -= 150
    if is_auxiliary_battery(node):
        score -= 200
    if is_shared_battery_host(node):
        score -= 250
    if visible_descendants(node, screen) > 0:
        score += 40
    if node.abs.area > 0:
        score += 20
    if node.vis == 0:
        score += 10
    elif node.vis == 4:
        score -= 5
    elif node.vis == 8:
        score -= 10
    if id_name in LEAF_BATTERY_IDS:
        score -= 25
    return score


def candidate_detail(node: Node, screen: Bounds) -> str:
    return "%s#%s@%s vis=%d alpha=%s area=%d vd=%d rank=%d" % (
        node.cls,
        node.id,
        bounds_text(node.abs),
        node.vis,
        alpha_text(node.alpha),
        node.abs.area,
        visible_descendants(node, screen),
        battery_score(node, screen),
    )


def analyze_tree(tree: Tree, screen: Bounds) -> list[RowResult]:
    results: list[RowResult] = []
    groups = row_groups(tree)
    for surface, rows in groups:
        excluded: set[str] = set()
        for other_surface, other_rows in groups:
            if other_surface == surface:
                continue
            for other in other_rows:
                excluded.add(other.id)
        if surface == "home":
            excluded.add("status_icon_area")

        candidates: list[tuple[Node, Node]] = []
        present_blocks = 0
        anonymous_compose = False
        for row in rows:
            for node in subtree_excluding(row, excluded):
                if is_battery_candidate(node):
                    candidates.append((node, row))
                if node.cls.endswith("IosBlockView") or "IosBlockView" in node.cls:
                    present_blocks += 1
                if node.cls.endswith("ComposeView") and "battery" not in (node.cls + node.id).lower():
                    anonymous_compose = True

        result = RowResult()
        result.surface = surface
        result.row_instances = len(rows)
        result.present_blocks = present_blocks
        result.warnings = []

        ranked = sorted(
            candidates,
            key=lambda pair: (
                -battery_score(pair[0], screen),
                pair[0].depth,
                pair[0].cls,
                pair[0].id,
                pair[0].abs.l,
                pair[0].abs.t,
            ),
        )
        result.candidates = len(candidates)
        result.max_visible_descendants = max(
            (visible_descendants(node, screen) for node, _ in candidates), default=0
        )
        if ranked:
            result.candidate_details = "; ".join(
                candidate_detail(node, screen) for node, _ in ranked
            )
            chosen, chosen_row = ranked[0]
            result.row_id = chosen_row.id
            result.row_class = chosen_row.cls
            result.row_bounds = chosen_row.abs
            result.battery_class = chosen.cls
            result.battery_id = chosen.id
            result.battery_bounds = chosen.abs
            result.battery_vis = str(chosen.vis)
            result.battery_alpha = alpha_text(chosen.alpha)
            result.battery_own_area = chosen.abs.area
            result.visible_descendants = visible_descendants(chosen, screen)
            if chosen.abs.area > 0:
                hold = "nonzero"
            elif result.visible_descendants > 0:
                hold = "leak"
            else:
                hold = "proven"
            if is_battery_container(chosen):
                result.expected_blocks = 0
                result.reason = "battery_container_only"
            elif is_auxiliary_battery(chosen):
                result.expected_blocks = 0
                result.reason = "auxiliary_battery"
            elif is_shared_battery_host(chosen):
                result.expected_blocks = 0
                result.reason = "node_shared"
            else:
                result.expected_blocks = 1
                result.reason = "battery=%s; hold=%s" % (chosen.id, hold)
        else:
            result.row_id = rows[0].id
            result.row_class = rows[0].cls
            result.row_bounds = rows[0].abs
            result.reason = "no_battery"
            result.expected_blocks = 0
            if anonymous_compose:
                result.warnings.append("anonymous_compose_in_row")
        results.append(result)
    return results


def screen_for(trees: list[Tree]) -> Bounds:
    roots = [tree.root.abs for tree in trees]
    return Bounds(
        min(root.l for root in roots),
        min(root.t for root in roots),
        max(root.r for root in roots),
        max(root.b for root in roots),
    )


# --------------------------------------------------------------------------------------------------
# Fixtures
# --------------------------------------------------------------------------------------------------


def prune_nodes(tree: Tree) -> list[Node]:
    keep: set[Node] = set()
    if tree.root is not None:
        keep.add(tree.root)
    row_nodes: list[Node] = []
    for node in tree.nodes:
        if node.id in ROW_SURFACE:
            row_nodes.append(node)
    for row in row_nodes:
        keep.add(row)
        for descendant in iter_descendants(row):
            keep.add(descendant)
        parent = row.parent
        while parent is not None:
            keep.add(parent)
            parent = parent.parent
    return [node for node in tree.nodes if node in keep]


def fixture_text(
    source: Source,
    tree: Tree,
    tree_index: int,
    rows: list[RowResult],
    screen: Bounds,
) -> tuple[str | None, str | None]:
    label = fixture_source_label(source, tree.section)
    ident = source_id(source.rel_path, tree.section, str(tree_index))
    kept = prune_nodes(tree)
    lines: list[str] = [
        "# source: %s" % label,
        "# source-id: %s" % ident,
        "# tree: %d" % tree_index,
        "# section: %s" % tree.section,
        "# root: %s" % tree.root.cls,
        "# window: %s" % bounds_text(screen),
        "# pruned: row-subtrees",
    ]
    for row in rows:
        lines.extend(
            [
                "# surface: %s" % row.surface,
                "# row_id: %s" % row.row_id,
                "# row_class: %s" % row.row_class,
                "# row_instances: %d" % row.row_instances,
                "# row_bounds: %s" % bounds_text(row.row_bounds),
                "# expected_blocks: %d" % row.expected_blocks,
                "# present_blocks: %d" % row.present_blocks,
                "# battery_class: %s" % row.battery_class,
                "# battery_id: %s" % row.battery_id,
                "# battery_bounds: %s" % bounds_text(row.battery_bounds),
                "# battery_vis: %s" % row.battery_vis,
                "# battery_alpha: %s" % row.battery_alpha,
                "# visible_descendants: %d" % row.visible_descendants,
                "# max_visible_descendants: %d" % row.max_visible_descendants,
                "# candidates: %d" % row.candidates,
                "# reason: %s" % row.reason,
            ]
        )
    for node in kept:
        lines.append(
            "%d|%s|%s|%s|%d|%s"
            % (
                node.depth,
                node.cls,
                node.id,
                bounds_text(node.abs),
                node.vis,
                alpha_text(node.alpha),
            )
        )
    text = "\n".join(lines) + "\n"
    ok, reason, line_number = sanitise_text(text)
    if not ok:
        return None, "%s (line %d)" % (reason, line_number)
    return text, None


def sanitise_text(text: str) -> tuple[bool, str | None, int]:
    for number, line in enumerate(text.splitlines(), start=1):
        for name, pattern in SANITISE:
            if pattern.search(line):
                return False, name, number
    return True, None, 0


# --------------------------------------------------------------------------------------------------
# Discovery / run
# --------------------------------------------------------------------------------------------------


def read_text(path: str) -> str:
    with open(path, "r", encoding="utf-8", errors="replace") as handle:
        return handle.read()


def source_family(text: str) -> str:
    match = re.search(r"^\s*rom family:\s*id=(\S+)", text, re.MULTILINE)
    if match:
        return match.group(1)
    match = re.search(r"^\s*id=(\S+)\s+label=", text, re.MULTILINE)
    return match.group(1) if match else "-"


def relative_source(evidence: str, path: str) -> str:
    evidence_abs = os.path.abspath(evidence)
    if os.path.basename(evidence_abs) == "evidence":
        root = os.path.dirname(os.path.dirname(evidence_abs))
    else:
        root = os.path.dirname(evidence_abs)
    return os.path.relpath(path, root).replace(os.sep, "/")


def discover_sources(evidence: str, packs: list[str]) -> list[Source]:
    sources: list[Source] = []
    for pack in packs:
        pack_dir = os.path.join(evidence, pack)
        if not os.path.isdir(pack_dir):
            raise SystemExit("missing evidence pack: %s" % pack_dir)
        dump = os.path.join(pack_dir, "sysui-dump.txt")
        if os.path.isfile(dump):
            sources.append(Source(pack, None, relative_source(evidence, dump), dump, "standard", "-"))
            continue
        for name in sorted(os.listdir(pack_dir)):
            path = os.path.join(pack_dir, name, "diagnostics-dump.txt")
            if not os.path.isfile(path):
                continue
            rel = relative_source(evidence, path)
            text = read_text(path)
            sources.append(Source(pack, name, rel, path, "compact", source_family(text)))
    return sources


def parse_select(spec: str | None) -> dict[tuple[str, str | None, int], str]:
    selected: dict[tuple[str, str | None, int], str] = {}
    if not spec:
        return selected
    for item in spec.split(","):
        item = item.strip()
        if not item:
            continue
        key, _, name = item.partition("=")
        parts = key.split(":")
        if len(parts) == 2:
            pack, report, tree = parts[0], None, int(parts[1])
        elif len(parts) == 3:
            pack, report, tree = parts[0], parts[1], int(parts[2])
        else:
            raise SystemExit("bad --fixture-select item: %s" % item)
        selected[(pack, report, tree)] = name or "%s-%d" % (pack, tree)
    return selected


def matrix_header() -> list[str]:
    return [
        "source",
        "pack",
        "family",
        "tree_index",
        "section",
        "root_class",
        "surface",
        "row_id",
        "row_class",
        "row_instances",
        "row_bounds",
        "battery_class",
        "battery_id",
        "battery_bounds",
        "battery_vis",
        "battery_alpha",
        "battery_own_area",
        "visible_descendants",
        "max_visible_descendants",
        "candidates",
        "present_blocks",
        "expected_blocks",
        "reason",
        "warnings",
        "tree_warnings",
        "candidate_details",
    ]


def matrix_row(
    source: Source,
    tree: Tree,
    tree_index: int,
    row: RowResult,
    warnings: collections.Counter,
) -> list[str]:
    warning_text = ",".join(row.warnings) or "-"
    tree_warning_text = ",".join(
        "%s=%d" % (name, count) for name, count in sorted(warnings.items())
    ) or "-"
    return [
        source.rel_path,
        source.pack,
        source.family,
        str(tree_index),
        tree.section,
        tree.root.cls,
        row.surface,
        row.row_id,
        row.row_class,
        str(row.row_instances),
        bounds_text(row.row_bounds),
        row.battery_class,
        row.battery_id,
        bounds_text(row.battery_bounds),
        row.battery_vis,
        row.battery_alpha,
        str(row.battery_own_area),
        str(row.visible_descendants),
        str(row.max_visible_descendants),
        str(row.candidates),
        str(row.present_blocks),
        str(row.expected_blocks),
        row.reason,
        warning_text,
        tree_warning_text,
        row.candidate_details,
    ]


def run(args: argparse.Namespace) -> int:
    sources = discover_sources(args.evidence, [p.strip() for p in args.packs.split(",") if p.strip()])
    selected = parse_select(args.fixture_select)
    os.makedirs(args.out, exist_ok=True)
    if args.emit_fixtures:
        os.makedirs(args.emit_fixtures, exist_ok=True)

    matrix: list[list[str]] = [matrix_header()]
    tree_rows: list[list[str]] = [
        ["source", "tree_index", "section", "root_class", "nodes", "rows", "warnings"]
    ]
    surface_counts: collections.Counter = collections.Counter()
    warning_counts: collections.Counter = collections.Counter()
    expected_counts: collections.Counter = collections.Counter()
    fixture_index: list[list[str]] = [
        [
            "fixture",
            "source",
            "source_id",
            "tree",
            "surface",
            "expected_blocks",
            "present_blocks",
            "visible_descendants",
            "battery_id",
        ]
    ]
    fixture_count = 0
    fixture_bytes = 0
    privacy_rejects: list[tuple[str, str]] = []
    sources_with_trees = 0
    trees_parsed = 0
    sections_total = 0
    empty_sections = 0

    for source in sources:
        text = read_text(source.path)
        lines = text.splitlines()
        if source.kind == "standard":
            sections = sum(1 for line in lines if line.strip() == "View Hierarchy:")
        else:
            sections = sum(1 for line in lines if line.startswith("view tree ("))
        sections_total += sections
        trees = parse_trees(lines, source.kind)
        empty_sections += max(0, sections - len(trees))
        if not trees:
            continue
        sources_with_trees += 1
        screen = screen_for(trees)
        for tree_index, tree in enumerate(trees):
            trees_parsed += 1
            for name, count in tree.warnings.items():
                warning_counts[name] += count
            rows = analyze_tree(tree, screen)
            tree_rows.append(
                [
                    source.rel_path,
                    str(tree_index),
                    tree.section,
                    tree.root.cls,
                    str(len(tree.nodes)),
                    str(len(rows)),
                    ",".join("%s=%d" % item for item in sorted(tree.warnings.items())) or "-",
                ]
            )
            if not rows:
                empty = RowResult()
                matrix.append(matrix_row(source, tree, tree_index, empty, tree.warnings))
                surface_counts["none"] += 1
                continue
            for row in rows:
                surface_counts[row.surface] += 1
                expected_counts[(row.surface, row.expected_blocks)] += 1
                matrix.append(matrix_row(source, tree, tree_index, row, tree.warnings))

            if args.emit_fixtures:
                key = (source.pack, source.report, tree_index)
                if selected and key not in selected:
                    continue
                if not selected:
                    if source.pack in ("phone-v3c", "phone-v3b"):
                        name = "%s-%d.txt" % (source.pack.replace("phone-", ""), tree_index)
                    else:
                        name = "u1202b-%s-%d-%s.txt" % (
                            slug(source.family),
                            tree_index,
                            source_id(source.rel_path, tree.section, str(tree_index))[:6],
                        )
                else:
                    name = selected[key]
                    if not name.endswith(".txt"):
                        name += ".txt"
                content, reason = fixture_text(source, tree, tree_index, rows, screen)
                if content is None:
                    privacy_rejects.append((name, reason or "privacy"))
                    continue
                path = os.path.join(args.emit_fixtures, name)
                with open(path, "w", encoding="utf-8", newline="\n") as handle:
                    handle.write(content)
                fixture_count += 1
                fixture_bytes += len(content.encode("utf-8"))
                label = fixture_source_label(source, tree.section)
                ident = source_id(source.rel_path, tree.section, str(tree_index))
                for row in rows:
                    fixture_index.append(
                        [
                            name,
                            label,
                            ident,
                            str(tree_index),
                            row.surface,
                            str(row.expected_blocks),
                            str(row.present_blocks),
                            str(row.visible_descendants),
                            row.battery_id,
                        ]
                    )

    matrix_parent = os.path.dirname(os.path.abspath(args.matrix))
    if matrix_parent:
        os.makedirs(matrix_parent, exist_ok=True)
    with open(args.matrix, "w", encoding="utf-8", newline="\n") as handle:
        for row in matrix:
            handle.write("\t".join(row) + "\n")

    with open(os.path.join(args.out, "trees.tsv"), "w", encoding="utf-8", newline="\n") as handle:
        for row in tree_rows:
            handle.write("\t".join(row) + "\n")

    if args.emit_fixtures:
        index_lines = [
            "# columns: fixture\tsource\tsource_id\ttree\tsurface\texpected_blocks\tpresent_blocks\tvisible_descendants\tbattery_id"
        ]
        index_lines.extend("\t".join(row) for row in fixture_index[1:])
        index_text = "\n".join(index_lines) + "\n"
        ok, reason, line_number = sanitise_text(index_text)
        if not ok:
            privacy_rejects.append(("index.tsv", "%s (line %d)" % (reason, line_number)))
        else:
            with open(
                os.path.join(args.emit_fixtures, "index.tsv"),
                "w",
                encoding="utf-8",
                newline="\n",
            ) as handle:
                handle.write(index_text)

    def find(pack: str, tree_index: int, surface: str) -> RowResult | None:
        for row in matrix[1:]:
            if row[1] == pack and row[3] == str(tree_index) and row[6] == surface:
                result = RowResult()
                result.surface = surface
                result.row_id = row[7]
                result.row_class = row[8]
                result.row_instances = int(row[9])
                result.row_bounds = None
                result.battery_class = row[11]
                result.battery_id = row[12]
                result.battery_bounds = None
                result.battery_vis = row[14]
                result.battery_alpha = row[15]
                result.battery_own_area = int(row[16])
                result.visible_descendants = int(row[17])
                result.max_visible_descendants = int(row[18])
                result.candidates = int(row[19])
                result.present_blocks = int(row[20])
                result.expected_blocks = int(row[21])
                result.reason = row[22]
                return result
        return None

    keyguard = find("phone-v3c", 0, "keyguard")
    qs = find("phone-v3c", 0, "shade+qs")
    summary_lines = [
        "sources scanned: %d" % len(sources),
        "sources with trees: %d" % sources_with_trees,
        "dump sections: %d" % sections_total,
        "empty/placeholder sections: %d" % empty_sections,
        "trees parsed: %d" % trees_parsed,
        "rows found: %d" % sum(count for surface, count in surface_counts.items() if surface != "none"),
        "trees with no row: %d" % surface_counts.get("none", 0),
    ]
    for surface in ("home", "keyguard", "shade+qs", "none"):
        summary_lines.append("rows %s: %d" % (surface, surface_counts.get(surface, 0)))
    for (surface, expected), count in sorted(expected_counts.items()):
        summary_lines.append("expected %s=%d: %d" % (surface, expected, count))
    if keyguard is not None:
        summary_lines.append(
            "phone-v3c keyguard: expected=%d present=%d visible_descendants=%d row_instances=%d battery=%s"
            % (
                keyguard.expected_blocks,
                keyguard.present_blocks,
                keyguard.visible_descendants,
                keyguard.row_instances,
                keyguard.battery_id,
            )
        )
    if qs is not None:
        summary_lines.append(
            "phone-v3c shade+qs: expected=%d present=%d visible_descendants=%d row_instances=%d battery=%s"
            % (
                qs.expected_blocks,
                qs.present_blocks,
                qs.visible_descendants,
                qs.row_instances,
                qs.battery_id,
            )
        )
    summary_lines.append(
        "parse warnings: %s"
        % (", ".join("%s=%d" % item for item in sorted(warning_counts.items())) or "none")
    )
    if args.emit_fixtures:
        summary_lines.append("fixtures emitted: %d" % fixture_count)
        summary_lines.append("fixture bytes: %d" % fixture_bytes)
        summary_lines.append("fixture privacy rejects: %d" % len(privacy_rejects))
        for name, reason in privacy_rejects:
            summary_lines.append("  rejected %s: %s" % (name, reason))

    summary = "\n".join(summary_lines) + "\n"
    with open(os.path.join(args.out, "summary.txt"), "w", encoding="utf-8", newline="\n") as handle:
        handle.write(summary)
    sys.stdout.write(summary)
    if privacy_rejects:
        return 2
    return 0


# --------------------------------------------------------------------------------------------------
# Self test
# --------------------------------------------------------------------------------------------------


def self_test() -> int:
    failures = 0
    checks = 0

    def check(condition: bool, message: str) -> None:
        nonlocal failures, checks
        checks += 1
        if not condition:
            failures += 1
            print("FAIL: %s" % message)

    def analyze_text(lines: list[str], kind: str) -> tuple[list[Tree], list[RowResult]]:
        trees = parse_trees(lines, kind)
        if not trees:
            return [], []
        screen = screen_for(trees)
        return trees, analyze_tree(trees[0], screen)

    standard = [
        "      View Hierarchy:",
        "        com.example.Root{aaa V.E...... ......ID 0,0-100,100 #7f000001 app:id/root alpha=1.0 viewInfo = }",
        "          android.widget.FrameLayout{bbb V.E...... ......ID 0,0-100,100 #7f000002 app:id/status_bar alpha=1.0 viewInfo = }",
        "            com.example.BatteryMeterView{ccc V.E...... ......ID 10,10-10,10 #7f000003 app:id/battery alpha=1.0 viewInfo = }",
        "              android.widget.ImageView{ddd V.ED..... ......ID 2,-5-20,10 #7f000004 app:id/battery_icon_view alpha=1.0 viewInfo = }",
        "            [super:com.example.Notification{aee V.E...... ......ID 0,0-10,10 #7f000005 app:id/notification alpha=1.0 viewInfo = }, msender=someone]",
        "            com.example.IosBlockView{fff V.ED..... ......ID 0,0-20,20 alpha=1.0 viewInfo = }",
        "",
    ]
    _, rows = analyze_text(standard, "standard")
    check(len(rows) == 1, "standard tree finds one home row")
    if rows:
        row = rows[0]
        check(row.surface == "home", "standard row surface is home")
        check(row.expected_blocks == 1, "0x0 battery with visible child expects one block")
        check(row.visible_descendants == 1, "0x0 battery counts its visible child")
        check(row.present_blocks == 1, "standard tree counts the present IosBlockView")
        check(row.row_instances == 1, "standard tree has one row instance")

    # A blank line inside a View Hierarchy span must not truncate the tree: rows after it still parse.
    standard_blank = [
        "      View Hierarchy:",
        "        com.example.Root{aaa V.E...... ......ID 0,0-100,100 #7f000001 app:id/root alpha=1.0 viewInfo = }",
        "          android.widget.FrameLayout{bbb V.E...... ......ID 0,0-100,100 #7f000002 app:id/status_bar alpha=1.0 viewInfo = }",
        "            com.example.BatteryMeterView{ccc V.E...... ......ID 10,10-10,10 #7f000003 app:id/battery alpha=1.0 viewInfo = }",
        "              android.widget.ImageView{ddd V.ED..... ......ID 2,-5-20,10 #7f000004 app:id/battery_icon_view alpha=1.0 viewInfo = }",
        "",
        "          android.widget.FrameLayout{eee V.E...... ......ID 0,0-100,100 #7f000005 app:id/keyguard_header alpha=1.0 viewInfo = }",
        "            com.example.BatteryMeterView{fff V.E...... ......ID 10,10-10,10 #7f000006 app:id/battery alpha=1.0 viewInfo = }",
        "              android.widget.ImageView{ggg V.ED..... ......ID 2,-5-20,10 #7f000007 app:id/battery_icon_view alpha=1.0 viewInfo = }",
        "",
    ]
    _, rows = analyze_text(standard_blank, "standard")
    check(
        {row.surface for row in rows} == {"home", "keyguard"},
        "standard blank line keeps rows after the blank",
    )

    duplicate = [
        "      View Hierarchy:",
        "        com.example.Root{aaa V.E...... ......ID 0,0-100,100 #7f000001 app:id/root alpha=1.0 viewInfo = }",
        "          android.widget.FrameLayout{bbb V.E...... ......ID 0,0-100,100 #7f000002 app:id/status_bar alpha=1.0 viewInfo = }",
        "            com.example.BatteryMeterView{ccc V.E...... ......ID 10,10-10,10 #7f000003 app:id/battery alpha=1.0 viewInfo = }",
        "              android.widget.ImageView{ddd V.ED..... ......ID 2,-5-20,10 #7f000004 app:id/battery_icon_view alpha=1.0 viewInfo = }",
        "            com.example.IosBlockView{fff V.ED..... ......ID 0,0-20,20 alpha=1.0 viewInfo = }",
        "          android.widget.FrameLayout{9a V.E...... ......ID 0,0-100,100 #7f000006 app:id/status_bar alpha=1.0 viewInfo = }",
        "            com.example.BatteryMeterView{9b V.E...... ......ID 20,20-20,20 #7f000007 app:id/battery alpha=1.0 viewInfo = }",
        "              android.widget.ImageView{9c V.ED..... ......ID 2,-5-20,10 #7f000008 app:id/battery_icon_view alpha=1.0 viewInfo = }",
        "            com.example.IosBlockView{9d V.ED..... ......ID 0,0-20,20 alpha=1.0 viewInfo = }",
        "",
    ]
    _, rows = analyze_text(duplicate, "standard")
    check(len(rows) == 1, "duplicate standard rows still one surface row")
    if rows:
        check(rows[0].row_instances == 2, "duplicate standard row instances are counted")
        check(rows[0].expected_blocks == 1, "duplicate row instances still expect one block")
        check(rows[0].present_blocks == 2, "duplicate row instances count both blocks")

    no_battery = [
        "      View Hierarchy:",
        "        com.example.Root{aaa V.E...... ......ID 0,0-100,100 #7f000001 app:id/root alpha=1.0 viewInfo = }",
        "          android.widget.FrameLayout{bbb V.E...... ......ID 0,0-100,100 #7f000002 app:id/status_bar alpha=1.0 viewInfo = }",
        "            com.example.IosBlockView{fff V.ED..... ......ID 0,0-20,20 alpha=1.0 viewInfo = }",
        "",
    ]
    _, rows = analyze_text(no_battery, "standard")
    check(len(rows) == 1, "no-battery tree finds the row")
    if rows:
        check(rows[0].expected_blocks == 0, "no-battery row expects no block")
        check(rows[0].reason == "no_battery", "no-battery row reports no_battery")

    compact = [
        "view tree (status bar window):",
        "  StatusBarWindowView id=- 100x100 vis=0 @0,0",
        "    PhoneStatusBarView id=status_bar 100x100 vis=0 @0,0",
        "      BatteryMeterView id=battery 0x0 vis=0 @10,10",
        "        ImageView id=battery_icon_view 20x10 vis=0 @2,0",
        "      IosBlockView id=- 20x20 vis=0 @30,10",
        "      StatusBarIconView(slot='wifi' alpha=1.0 icon=null)",
        "      SystemPromptView:{hash: 1,lastVisible = false}",
        "      id=- 10x10 vis=0 @0,0",
        "      Foo id=bar -4x10 vis=0 @0,0",
        "",
    ]
    trees, rows = analyze_text(compact, "compact")
    check(len(trees) == 1, "compact tree parses despite odd lines")
    check(len(rows) == 1, "compact tree finds one home row")
    if rows:
        check(rows[0].expected_blocks == 1, "compact 0x0 battery expects one block")
        check(rows[0].visible_descendants == 1, "compact 0x0 battery counts its visible child")
        check(rows[0].present_blocks == 1, "compact tree counts the present block")

    # A blank line inside the compact view tree must not truncate it either.
    compact_blank = [
        "view tree (status bar window):",
        "  StatusBarWindowView id=- 100x100 vis=0 @0,0",
        "    PhoneStatusBarView id=status_bar 100x100 vis=0 @0,0",
        "      BatteryMeterView id=battery 10x10 vis=0 @10,10",
        "        ImageView id=battery_icon_view 5x5 vis=0 @0,0",
        "",
        "    ConstraintLayout id=quick_qs_status_icons 100x50 vis=0 @0,50",
        "      BatteryMeterView id=batteryRemainingIcon 10x10 vis=0 @10,0",
        "        ImageView id=battery_icon_view 5x5 vis=0 @0,0",
        "",
    ]
    _, rows = analyze_text(compact_blank, "compact")
    check(
        {row.surface for row in rows} == {"home", "shade+qs"},
        "compact blank line keeps rows after the blank",
    )

    duplicate_compact = [
        "view tree (status bar window):",
        "  StatusBarWindowView id=- 100x100 vis=0 @0,0",
        "    PhoneStatusBarView id=status_bar 100x100 vis=0 @0,0",
        "      BatteryMeterView id=battery 10x10 vis=0 @10,10",
        "        ImageView id=battery_icon_view 5x5 vis=0 @0,0",
        "      IosBlockView id=- 20x20 vis=0 @30,10",
        "    ConstraintLayout id=quick_qs_status_icons 100x50 vis=0 @0,50",
        "      BatteryMeterView id=batteryRemainingIcon 10x10 vis=0 @10,0",
        "        ImageView id=battery_icon_view 5x5 vis=0 @0,0",
        "      IosBlockView id=- 20x20 vis=0 @30,0",
        "    ConstraintLayout id=quick_qs_status_icons 100x50 vis=0 @0,50",
        "      BatteryMeterView id=batteryRemainingIcon 10x10 vis=0 @10,0",
        "        ImageView id=battery_icon_view 5x5 vis=0 @0,0",
        "      IosBlockView id=- 20x20 vis=0 @30,0",
        "",
    ]
    _, rows = analyze_text(duplicate_compact, "compact")
    qs = [row for row in rows if row.surface == "shade+qs"]
    check(len(qs) == 1, "duplicate compact QS rows still one surface row")
    if qs:
        check(qs[0].row_instances == 2, "duplicate compact QS instances are counted")
        check(qs[0].expected_blocks == 1, "duplicate compact QS rows expect one block")
        check(qs[0].present_blocks == 2, "duplicate compact QS rows count both blocks")

    print("self-test: %d checks, %d failures" % (checks, failures))
    return 1 if failures else 0


# --------------------------------------------------------------------------------------------------
# CLI
# --------------------------------------------------------------------------------------------------


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="R31 v3 offline replay harness")
    parser.add_argument(
        "--evidence",
        default=os.environ.get("DUO_EVIDENCE", "/home/abdulkarim/duoStatusBar/.pm/evidence"),
    )
    parser.add_argument("--packs", default="phone-v3c,phone-v3b,u1202b")
    parser.add_argument("--out", default=None)
    parser.add_argument("--matrix", default=None)
    parser.add_argument("--emit-fixtures", default=None)
    parser.add_argument("--fixture-select", default=None)
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args(argv)

    if args.self_test:
        return self_test()
    if not args.out or not args.matrix:
        parser.error("--out and --matrix are required unless --self-test is used")
    return run(args)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
