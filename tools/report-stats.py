#!/usr/bin/env python3
"""Recompute per-family iOS status and the strict iOS verdict from field reports.

Lane R27 / workstream E2. The 90 % metric needs a denominator of unique installs where the
module loaded, plus a strict per-device verdict. Today's dumps predate the logging upgrade
(lane 1), so they carry neither an install id nor an ``ios verdict:`` line. This tool therefore
reports the strict verdict as ``UNVERIFIED`` unless a real verdict line is present, and computes
a separately labelled *proxy* verdict from the frozen V2 evidence (design §13.1 V2 rules).

Design references:
  .pm/out-r26/design.md §13 (F.1 rules / verdict table, F.2 baseline)
  .pm/R26-REV-report.md §5 (minimum evidence contract)
  .pm/out-r26/logging-upgrade.md §3 (exact new line formats)

Privacy: user-message text, content descriptions, SSID/carrier/phone/IMSI/ICCID, serials and
absolute local paths are never emitted. Only relative pack/report ids and the opaque device
proxy (brand/model/sdk) are printed.

Usage:
  python3 -I tools/report-stats.py [--evidence DIR] [--out FILE] [--markdown FILE] [--self-test]

Defaults: evidence=/home/abdulkarim/duoStatusBar/.pm/evidence, out=stdout.
"""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
import re
import shutil
import sys
import tempfile
from datetime import datetime, timezone

DEFAULT_EVIDENCE = "/home/abdulkarim/duoStatusBar/.pm/evidence"
DEFAULT_PACKS = ("u1127", "u1129", "u1130", "u1201")
REPORT_PREFIXES = ("new-duo-report-", "duo-report-")

# Project-normalised family ids (mirrors the RomResolver / capability table).
FAMILY_ALIASES = {
    "oxygenos": "oxygenos",
    "oplus": "oxygenos",
    "oneplus": "oxygenos",
    "samsung": "samsung",
    "oneui": "samsung",
    "one_ui": "samsung",
    "xiaomi": "xiaomi",
    "hyperos": "xiaomi",
    "miui": "xiaomi",
    "poco": "xiaomi",
    "redmi": "xiaomi",
    "aosp": "aosp",
    "pixel": "aosp",
    "android": "aosp",
    "motorola": "motorola",
    "moto": "motorola",
    "coloros": "coloros",
    "oppo": "coloros",
    "realme": "coloros",
    "lineage": "lineage",
    "lineageos": "lineage",
    "vivo": "vivo",
    "iqoo": "vivo",
    "nothing": "nothing",
    "honor": "honor",
    "none": "none",
    "unknown": "none",
}

STRICT_DEVICES = {"works", "degraded", "broken", "unsupported", "no_evidence", "UNVERIFIED"}
STRICT_REQUIRED = (
    "family", "route", "device", "surfaces", "hide", "pieces",
    "doubled", "blanks", "readers", "tint", "reason",
)
VERDICT_ROUTES = {"v2", "v3", "none"}
SURFACE_TOKENS = {"ok", "pending", "failed", "unmeasured", "na"}

GAP_FIELDS = (
    "verdictLine", "epochOrInstall", "keyguard", "qs", "surfaceRoots",
    "iosSlot", "iosStock", "iosHide", "iosTint", "iosState", "iosReaders",
    "doubledBlanks",
)


def read_text(path: str) -> str:
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as fh:
            return fh.read()
    except OSError:
        return ""


def read_json(path: str) -> dict:
    try:
        with open(path, "r", encoding="utf-8") as fh:
            data = json.load(fh)
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def kv_tokens(text: str) -> dict:
    return dict(re.findall(r"(\w+)=([^\s]+)", text))


def to_int(value, default=None):
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def to_bool(value):
    if value in (True, "true", "yes", "1"):
        return True
    if value in (False, "false", "no", "0"):
        return False
    return None


def norm_family(raw) -> str:
    if not raw:
        return "none"
    return FAMILY_ALIASES.get(str(raw).strip().lower(), "none")


def parse_version(text: str) -> tuple:
    """Return (sort_key, display) for an appVersion like '2.1.7 (code 117)'."""
    text = (text or "").strip()
    if not text:
        return ((0, 0, 0, 0), "")
    code = 0
    m = re.search(r"code\s*(\d+)", text)
    if m:
        code = int(m.group(1))
    vm = re.search(r"(\d+)\.(\d+)\.(\d+)", text)
    if vm:
        nums = tuple(int(x) for x in vm.groups())
    else:
        nums = (0, 0, 0)
    return (nums + (code,), text.split()[0] if text.split() else text)


def report_id_from_folder(folder: str) -> str:
    rid = folder
    for prefix in REPORT_PREFIXES:
        if rid.startswith(prefix):
            return rid[len(prefix):]
    return rid


# ---------------------------------------------------------------------------
# Parsing
# ---------------------------------------------------------------------------

def parse_manifest(path: str) -> dict:
    m = read_json(path)
    dev = m.get("device") or {}
    adapter = m.get("adapter") or {}
    return {
        "appVersion": m.get("appVersion") or "",
        "buildType": m.get("buildType") or "",
        "installId": str(m.get("installId") or "").strip(),
        "device": {
            "manufacturer": dev.get("manufacturer") or "",
            "brand": dev.get("brand") or "",
            "model": dev.get("model") or "",
            "device": dev.get("device") or "",
            "product": dev.get("product") or "",
            "sdk": dev.get("sdk") or "",
        },
        "adapter": {
            "id": adapter.get("id") or "",
            "measured": to_bool(adapter.get("measured")),
        },
    }


def parse_diag(text: str) -> dict:
    state_m = re.search(r"module state:\s*(\S+)", text)
    owners = re.findall(r"features:\s*owner=(\w+)", text)
    if not owners:
        owners = re.findall(r"·\s*owner=(\w+)\s*·", text)
    attached_m = re.search(
        r"·\s*owner=\w+\s*·\s*stage=\d+\s*·\s*renderer=\w+\s*·\s*attached=(true|false)", text
    )
    engine_m = re.search(r"ios engine: calls=(\d+) hits=(\d+) misses=(\d+)", text)
    rom_m = re.search(r"rom family: id=(\S+)", text)
    cap_m = None
    for cap_m in re.finditer(r"capability: family=(\S+)\s+(.*)", text):
        pass
    capability = {}
    if cap_m:
        capability = kv_tokens(cap_m.group(2))
        capability["family"] = cap_m.group(1)
    return {
        "state": state_m.group(1) if state_m else "",
        "featuresOwner": owners[-1] if owners else "",
        "moduleAttached": to_bool(attached_m.group(1)) if attached_m else None,
        "engine": (
            {"calls": int(engine_m.group(1)), "hits": int(engine_m.group(2)),
             "misses": int(engine_m.group(3))}
            if engine_m else None
        ),
        "romFamily": rom_m.group(1) if rom_m else "",
        "capability": capability,
        "iosRequested": "iosMode=true" in text,
        "userMessagePresent": bool(re.search(r"^user message:", text, re.M)),
    }


def parse_strict_verdict(text: str) -> dict:
    base = {"device": "UNVERIFIED", "source": "none", "valid": False,
            "reason": "verdict_line_absent", "fields": {}}
    if "ios verdict:" not in text:
        return base
    line_m = re.search(r"^.*?\bios verdict:\s*(.*)$", text, re.M)
    if not line_m:
        return base
    body = line_m.group(1).strip()
    tokens = kv_tokens(body)
    missing = [k for k in STRICT_REQUIRED if k not in tokens]
    device = tokens.get("device", "")
    route = tokens.get("route", "")
    surfaces = tokens.get("surfaces", "")
    surfaces_map = dict(
        part.split(":", 1) for part in surfaces.split(",") if ":" in part
    )
    route_valid = route in VERDICT_ROUTES
    # A `works` verdict with no active route (route=none) is self-contradictory.
    works_route_ok = device != "works" or route in ("v2", "v3")
    surface_tokens_valid = all(
        name in surfaces_map and surfaces_map[name] in SURFACE_TOKENS
        for name in ("home", "keyguard", "shade", "qs")
    )
    device_valid = device in STRICT_DEVICES and device != "UNVERIFIED"
    valid = (
        not missing
        and device_valid
        and route_valid
        and works_route_ok
        and surface_tokens_valid
    )
    if valid:
        fields = {
            "route": route,
            "routeValid": route_valid,
            "worksRouteOk": works_route_ok,
            "surfaces": surfaces,
            "surfacesMap": surfaces_map,
            "surfaceTokensValid": surface_tokens_valid,
            "hide": tokens.get("hide", ""),
            "pieces": tokens.get("pieces", ""),
            "doubled": tokens.get("doubled", ""),
            "blanks": tokens.get("blanks", ""),
            "readers": tokens.get("readers", ""),
            "tint": tokens.get("tint", ""),
            "reason": tokens.get("reason", ""),
        }
        return {"device": device, "source": "module", "valid": True,
                "reason": "verdict_line", "fields": fields}
    reasons = []
    if missing:
        reasons.append("missing=" + ",".join(missing))
    if not device_valid:
        reasons.append("device=" + (device or "none"))
    if not route_valid:
        reasons.append("route=" + (route or "none"))
    if not works_route_ok:
        reasons.append("works_with_route=" + (route or "none"))
    if not surface_tokens_valid:
        reasons.append("surface_tokens")
    return {
        "device": "UNVERIFIED",
        "source": "module",
        "valid": False,
        "reason": "invalid_verdict_line:" + ";".join(reasons) if reasons
        else "invalid_verdict_line",
        "fields": {"rawKeys": sorted(tokens)},
    }


def parse_new_lines(text: str) -> dict:
    """Structured values from the logging-upgrade lines, when a report carries them."""
    out = {}
    epoch = re.search(r"ios epoch:\s*(.*)", text)
    if epoch:
        out["epoch"] = kv_tokens(epoch.group(1))
    roots = re.search(r"ios surface roots:\s*(.*)", text)
    if roots:
        out["surfaceRoots"] = kv_tokens(roots.group(1))
    readers = re.search(r"ios readers:\s*(.*)", text)
    if readers:
        out["readers"] = kv_tokens(readers.group(1))
    out["counts"] = {
        "slot": len(re.findall(r"^\s*ios slot:", text, re.M)),
        "slotInventory": len(re.findall(r"^\s*ios slot inventory:", text, re.M)),
        "stock": len(re.findall(r"^\s*ios stock:", text, re.M)),
        "hide": len(re.findall(r"^\s*ios hide:", text, re.M)),
        "hideFailed": len(re.findall(r"^\s*hide failed ", text, re.M)),
        "tint": len(re.findall(r"^\s*ios tint:", text, re.M)),
        "state": len(re.findall(r"^\s*ios state:", text, re.M)),
    }
    return out


def detect_evidence_lines(text: str) -> dict:
    """Presence of the new logging-upgrade lines, scanned over the whole report text."""
    return {
        "epoch": "ios epoch:" in text,
        "installId": bool(re.search(r"\binstall(?:Id)?=([A-Za-z0-9_.:-]+)", text)),
        "surfaceRoots": "ios surface roots:" in text,
        "iosSlot": "ios slot:" in text or "ios slot inventory:" in text,
        "iosStock": "ios stock:" in text,
        "iosHide": "ios hide:" in text or "hide failed " in text,
        "iosTint": "ios tint:" in text,
        "iosState": "ios state:" in text,
        "iosReaders": "ios readers:" in text,
        "keyguard": bool(re.search(r"^\s*slots\s+keyguard:", text, re.M)),
        "qs": bool(
            re.search(r"^\s*slots\s+qs:", text, re.M)
            or re.search(r"ios surface roots:.*\bqs=", text)
            or "qs=captured" in text
        ),
    }


def parse_dump(text: str) -> dict:
    proof_blocks = set()
    for m in re.finditer(r"visibility proof failed surface=(.*?) reason=(\S+)", text):
        surface = m.group(1).strip()
        reason = m.group(2).strip()
        if surface:
            proof_blocks.add((surface, reason))

    version_m = re.search(r"^version:\s*(\S+)", text, re.M)
    adapter_id_m = re.search(r"rom adapter:\s*\n\s*id=(\S+)", text)
    rom_m = re.search(r"rom family: id=(\S+)", text)
    window_m = re.search(r"attached=(true|false) size=(\d+)x(\d+)", text)

    module = {}
    mblock = ""
    if "\nmodule:\n" in text:
        mblock = text.split("\nmodule:\n", 1)[1]
        mblock = re.split(r"\n(?:===|\S)", "\n" + mblock)[0]
    if mblock:
        stage_m = re.search(r"^\s*stage=(\d+)", mblock, re.M)
        renderer_m = re.search(r"^\s*renderer=(\w+)", mblock, re.M)
        pending_m = re.search(r"^\s*attachPending=(true|false)", mblock, re.M)
        module = {
            "stage": int(stage_m.group(1)) if stage_m else None,
            "renderer": renderer_m.group(1) if renderer_m else "",
            "attachPending": to_bool(pending_m.group(1)) if pending_m else None,
        }

    route_m = None
    for route_m in re.finditer(r"ios v2 route=(\w+)", text):
        pass
    verdict = parse_strict_verdict(text)
    route = verdict["fields"].get("route") if verdict["valid"] else None
    if not route:
        route = route_m.group(1) if route_m else "none"
    if route not in VERDICT_ROUTES:
        route = "none"

    resource_m = None
    for resource_m in re.finditer(r"ios v2 resource:\s*(.*)", text):
        pass
    resource = kv_tokens(resource_m.group(1)) if resource_m else {}

    battery_m = None
    for battery_m in re.finditer(r"ios v2 battery:\s*(.*)", text):
        pass
    battery = kv_tokens(battery_m.group(1)) if battery_m else {}
    battery = {
        "active": to_bool(battery.get("active")),
        "installed": to_bool(battery.get("installed")),
        "installs": to_int(battery.get("installs")),
        "reasserts": to_int(battery.get("reasserts")),
        "retries": to_int(battery.get("retries")),
        "failures": to_int(battery.get("failures")),
        "firstFailure": battery.get("firstFailure"),
    }

    coverage = {}
    for piece, resolved, total in re.findall(
        r"ios v2 coverage family=\S+ piece=(wifi|cell|label) resolved=(\d+)/(\d+)", text
    ):
        coverage[piece] = {"resolved": int(resolved), "total": int(total),
                           "full": int(resolved) == int(total) and int(total) > 0}

    slot_surfaces = set()
    for m in re.finditer(r"^\s*slots\s+([a-z_]+):", text, re.M):
        slot_surfaces.add(m.group(1))

    gaps = detect_evidence_lines(text)
    gaps["verdictLine"] = verdict["source"] != "none"
    gaps["doubledBlanks"] = bool(
        verdict["valid"] and "doubled" in verdict["fields"] and "blanks" in verdict["fields"]
    )

    return {
        "version": version_m.group(1) if version_m else "",
        "adapterId": adapter_id_m.group(1) if adapter_id_m else "",
        "romFamily": rom_m.group(1) if rom_m else "",
        "window": {
            "attached": to_bool(window_m.group(1)) if window_m else None,
            "width": int(window_m.group(2)) if window_m else None,
            "height": int(window_m.group(3)) if window_m else None,
        },
        "module": module,
        "route": route,
        "resource": {
            "family": resource.get("family"),
            "active": to_bool(resource.get("active")),
            "installed": to_bool(resource.get("installed")),
            "calls": to_int(resource.get("calls")),
            "hits": to_int(resource.get("hits")),
            "misses": to_int(resource.get("misses")),
            "failures": to_int(resource.get("failures")),
        },
        "battery": battery,
        "coverage": coverage,
        "slotSurfaces": sorted(slot_surfaces),
        "proofBlocks": sorted([{"surface": s, "reason": r} for s, r in proof_blocks],
                              key=lambda x: (x["surface"], x["reason"])),
        "strict": verdict,
        "gaps": gaps,
    }


# ---------------------------------------------------------------------------
# Report construction / classification
# ---------------------------------------------------------------------------

def discover_pack_roots(evidence: str) -> list:
    if not os.path.isdir(evidence):
        return []
    if all(os.path.isdir(os.path.join(evidence, p)) for p in DEFAULT_PACKS):
        return [p for p in DEFAULT_PACKS]
    roots = []
    for name in sorted(os.listdir(evidence)):
        path = os.path.join(evidence, name)
        if not os.path.isdir(path):
            continue
        if any(
            os.path.isdir(os.path.join(path, child))
            and child.startswith(REPORT_PREFIXES)
            for child in os.listdir(path)
        ):
            roots.append(name)
    if roots:
        return roots
    # A single pack directory may be passed directly (e.g. .../evidence/u1201). The "." sentinel
    # keeps the path join valid and is labelled with the directory name in collect_report_folders.
    if any(
        os.path.isdir(os.path.join(evidence, child))
        and child.startswith(REPORT_PREFIXES)
        for child in os.listdir(evidence)
    ):
        return ["."]
    return []


def collect_report_folders(evidence: str) -> list:
    folders = []
    for pack in discover_pack_roots(evidence):
        pack_path = os.path.join(evidence, pack)
        if not os.path.isdir(pack_path):
            continue
        label = os.path.basename(os.path.normpath(evidence)) if pack == "." else pack
        for folder in sorted(os.listdir(pack_path)):
            path = os.path.join(pack_path, folder)
            if os.path.isdir(path) and folder.startswith(REPORT_PREFIXES):
                folders.append({"pack": label, "folder": folder, "path": path})
    return folders


def build_report(entry: dict) -> dict:
    path = entry["path"]
    manifest = parse_manifest(os.path.join(path, "manifest.json"))
    diag = read_text(os.path.join(path, "diagnostics.txt"))
    dump = read_text(os.path.join(path, "diagnostics-dump.txt"))
    mlog = read_text(os.path.join(path, "module-log.txt"))

    diag_info = parse_diag(diag)
    dump_info = parse_dump(dump)

    state = diag_info["state"]
    dump_nonempty = bool(dump.strip())
    has_module = "\nmodule:\n" in ("\n" + dump)
    module_loaded = dump_nonempty and has_module and state != "NEVER_LOADED"

    if module_loaded:
        never_reason = None
    elif state == "NEVER_LOADED" and dump_nonempty:
        never_reason = "stale_dump"
    elif state == "NEVER_LOADED":
        never_reason = "never_loaded"
    else:
        never_reason = "no_dump"

    family_raw = dump_info["romFamily"] or diag_info["romFamily"]
    if family_raw:
        family = norm_family(family_raw)
        family_source = "rom family"
    elif manifest["adapter"]["id"]:
        family = norm_family(manifest["adapter"]["id"])
        family_source = "manifest"
    else:
        family = "unknown"
        family_source = "unknown"

    resource = dump_info["resource"]
    owner = diag_info["featuresOwner"]
    combined = diag + "\n" + dump + "\n" + mlog
    strict = parse_strict_verdict(combined) if module_loaded else parse_strict_verdict("")
    route = dump_info["route"]
    if strict["valid"] and strict["fields"].get("route") in VERDICT_ROUTES:
        route = strict["fields"]["route"]
    if not module_loaded:
        # A dump under a NEVER_LOADED state belongs to an earlier session; its route is stale.
        route = "none"
    ios_effective = bool(
        module_loaded
        and (
            owner == "ios"
            or route in ("v2", "v3")
            or (resource.get("active") is True and resource.get("installed") is True)
        )
    )

    # The manifest id is a fallback only: a module line (`install=`/`installId=`) always wins, because
    # it is written by the process that produced the dump. The id is opaque (a random UUID).
    line_install_ids = sorted(set(
        a or b for a, b in re.findall(
            r"\binstallId=([A-Za-z0-9_.:-]+)|\binstall=([A-Za-z0-9_.:-]+)", combined
        )
    ))
    manifest_install_id = manifest["installId"]
    install_ids = line_install_ids or (
        [manifest_install_id] if manifest_install_id else []
    )

    module_attached = diag_info["moduleAttached"]
    if module_attached is None:
        if dump_info["module"].get("attachPending") is True:
            module_attached = False
        elif dump_info["window"].get("attached") is not None:
            module_attached = dump_info["window"]["attached"]

    gaps = {k: False for k in ("epoch", "installId") + GAP_FIELDS}
    if module_loaded:
        gaps.update(detect_evidence_lines(combined))
        # A manifest id is evidence too when no module line carries one.
        if not gaps["installId"] and install_ids:
            gaps["installId"] = True
    gaps["verdictLine"] = strict["source"] != "none"
    gaps["epochOrInstall"] = gaps["epoch"] or gaps["installId"]
    gaps["doubledBlanks"] = bool(
        strict["valid"] and "doubled" in strict["fields"] and "blanks" in strict["fields"]
    )

    version_key, version_display = parse_version(manifest["appVersion"] or dump_info["version"])

    return {
        "pack": entry["pack"],
        "folder": entry["folder"],
        "reportId": report_id_from_folder(entry["folder"]),
        "relativePath": entry["pack"] + "/" + entry["folder"],
        "dumpLength": len(dump),
        "mtime": os.path.getmtime(os.path.join(path, "diagnostics-dump.txt"))
        if os.path.exists(os.path.join(path, "diagnostics-dump.txt")) else 0.0,
        "appVersion": manifest["appVersion"] or dump_info["version"],
        "versionKey": version_key,
        "versionDisplay": version_display,
        "buildType": manifest["buildType"],
        "device": manifest["device"],
        "adapter": manifest["adapter"],
        "moduleState": state,
        "moduleLoaded": module_loaded,
        "neverLoadedReason": never_reason,
        "dumpPresent": dump_nonempty,
        "hasModuleSection": has_module,
        "family": family,
        "familySource": family_source,
        "familyRaw": family_raw or manifest["adapter"]["id"] or "",
        "iosRequested": bool(diag_info["iosRequested"]),
        "iosEffective": ios_effective,
        "featuresOwner": owner,
        "route": route,
        "resource": resource,
        "battery": dump_info["battery"],
        "coverage": dump_info["coverage"],
        "capability": diag_info["capability"],
        "engine": diag_info["engine"],
        "slotSurfaces": dump_info["slotSurfaces"],
        "proofBlocks": dump_info["proofBlocks"],
        "module": {
            "stage": dump_info["module"].get("stage"),
            "renderer": dump_info["module"].get("renderer"),
            "attached": module_attached,
            "windowAttached": dump_info["window"]["attached"],
            "windowSize": (
                "%sx%s" % (dump_info["window"]["width"], dump_info["window"]["height"])
                if dump_info["window"]["width"] is not None else None
            ),
        },
        "strict": strict,
        "gaps": gaps,
        "installIds": install_ids,
        "newLines": parse_new_lines(combined),
        "userMessagePresent": diag_info["userMessagePresent"],
        "proxyKey": "|".join(
            str(manifest["device"].get(k, "")) for k in ("brand", "model", "sdk")
        ),
        "proxyKeyFull": "|".join(
            str(manifest["device"].get(k, "")) for k in ("brand", "model", "device", "sdk")
        ),
    }


def dedupe_reports(entries: list) -> tuple:
    """Collapse duplicated report ids. Returns (reports, duplicates info)."""
    grouped = {}
    for entry in entries:
        rid = report_id_from_folder(entry["folder"])
        grouped.setdefault(rid, []).append(entry)

    reports = []
    duplicates = []
    for rid in sorted(grouped):
        copies = grouped[rid]
        built = [build_report(c) for c in copies]
        # Largest dump wins; then newest mtime; then deterministic path order.
        built.sort(key=lambda r: (-r["dumpLength"], -r["mtime"], r["relativePath"]))
        chosen = dict(built[0])
        if len(built) > 1:
            chosen["packs"] = sorted({b["pack"] for b in built})
            chosen["folders"] = [b["relativePath"] for b in built]
            chosen["duplicateCopies"] = len(built)
            duplicates.append({
                "reportId": rid,
                "packs": sorted({b["pack"] for b in built}),
                "folders": [b["relativePath"] for b in built],
                "chosen": chosen["relativePath"],
                "chosenReason": "largest_dump_then_newest",
            })
        else:
            chosen["packs"] = [chosen["pack"]]
            chosen["folders"] = [chosen["relativePath"]]
            chosen["duplicateCopies"] = 1
        reports.append(chosen)
    return reports, duplicates


# ---------------------------------------------------------------------------
# Verdict evaluation
# ---------------------------------------------------------------------------

def capability_unsupported(report: dict) -> bool:
    family = report["family"]
    cap = report["capability"]
    if family in ("none", "unknown"):
        return True
    pieces = [cap.get(p) for p in ("wifi", "cell", "label", "battery") if cap.get(p)]
    if not pieces:
        return False
    return all(v in ("VENDOR_STATIC", "UNSUPPORTED") for v in pieces)


def evaluate_proxy(report: dict) -> dict:
    """A clearly-labelled proxy verdict from today's V2 evidence (never strict)."""
    base = {"strict": False, "historical": False, "reason": "", "route": report["route"]}
    if not report["moduleLoaded"]:
        reason = report["neverLoadedReason"] or "no_dump"
        return dict(base, device="noEvidence", reason=reason)
    if not report["iosRequested"]:
        return dict(base, device="notRequested", reason="ios_off")
    if report["strict"]["valid"]:
        return dict(base, device=report["strict"]["device"], reason="from_verdict",
                    fromVerdict=True)

    route = report["route"]
    if route == "v3":
        return dict(base, device="degraded", reason="v3_requires_verdict")

    if route == "v2":
        reasons = []
        resource = report["resource"]
        if not (resource.get("active") is True and resource.get("installed") is True):
            reasons.append("resource_inactive")
        for piece in ("wifi", "cell", "label"):
            cov = report["coverage"].get(piece)
            if not cov:
                reasons.append(piece + "_coverage_missing")
            elif not cov["full"]:
                reasons.append(piece + "_coverage_partial")
        battery = report["battery"]
        if battery.get("installs") is None:
            reasons.append("battery_unknown")
        else:
            if battery["installs"] <= 0:
                # R26 R2: installed=true with installs=0 is NOT a battery install.
                reasons.append("installs_zero")
            if (battery.get("failures") or 0) > 0:
                reasons.append("battery_failures")
        if reasons:
            return dict(base, device="degraded", reason="+".join(reasons))
        return dict(base, device="worksV2", reason="v2_full_coverage")

    if capability_unsupported(report):
        return dict(base, device="unsupported", reason="unsupported_family")
    return dict(base, device="degraded", reason="no_route")


# ---------------------------------------------------------------------------
# Aggregation
# ---------------------------------------------------------------------------

def empty_counts() -> dict:
    return {k: 0 for k in (
        "reports", "uniqueDeviceProxies", "moduleLoaded", "neverLoaded",
        "iosRequested", "iosEffective", "routeV2", "routeV3", "routeNone",
        "strictWorks", "strictDegraded", "strictBroken", "strictUnsupported",
        "strictNoEvidence", "strictUnverified", "strictSourceModule", "strictSourceNone",
        "proxyWorksV2", "proxyDegraded", "proxyUnsupported", "proxyNoEvidence",
        "proxyNotRequested", "proxyFromVerdict",
    )}


def aggregate(reports: list, folder_stats: dict, duplicates: list) -> dict:
    newest_key = max((r["versionKey"] for r in reports), default=(0, 0, 0, 0))

    # Attach proxy + historical flags. Historical = a proxy-works report older than the
    # newest build in the corpus (today: the OnePlus 2.1.5 report, not current 2.1.8).
    for r in reports:
        r["proxy"] = evaluate_proxy(r)
        r["proxy"]["strict"] = False
        if r["proxy"]["device"] == "worksV2":
            newer_for_device = any(
                o["proxyKeyFull"] == r["proxyKeyFull"]
                and o["versionKey"] > r["versionKey"]
                for o in reports
            )
            r["proxy"]["historical"] = (
                r["versionKey"] < newest_key or newer_for_device
            )
            if newer_for_device:
                r["proxy"]["reason"] = r["proxy"]["reason"] + "+newer_build_for_device"
            elif r["versionKey"] < newest_key:
                r["proxy"]["reason"] = r["proxy"]["reason"] + "+older_than_newest_build"
        r["proxy"]["newestBuild"] = ".".join(str(x) for x in newest_key[:3])

    families = {}
    for r in reports:
        f = families.setdefault(r["family"], {
            "family": r["family"],
            "counts": empty_counts(),
            "coverage": {p: {"full": 0, "partial": 0, "total": 0}
                         for p in ("wifi", "cell", "label")},
            "battery": {"installed": 0, "installsPositive": 0,
                        "failuresRows": 0, "failuresTotal": 0, "rows": 0},
            "gaps": {k: 0 for k in GAP_FIELDS},
            "sources": {"romFamily": 0, "manifest": 0, "unknown": 0},
            "proxies": set(),
        })
        c = f["counts"]
        c["reports"] += 1
        f["proxies"].add(r["proxyKeyFull"])
        if r["moduleLoaded"]:
            c["moduleLoaded"] += 1
        else:
            c["neverLoaded"] += 1
        if r["iosRequested"]:
            c["iosRequested"] += 1
        if r["iosEffective"]:
            c["iosEffective"] += 1
        c["routeV2" if r["route"] == "v2" else "routeV3" if r["route"] == "v3"
          else "routeNone"] += 1

        strict = r["strict"]
        if strict["source"] == "module":
            c["strictSourceModule"] += 1
        else:
            c["strictSourceNone"] += 1
        strict_map = {
            "works": "strictWorks", "degraded": "strictDegraded",
            "broken": "strictBroken", "unsupported": "strictUnsupported",
            "no_evidence": "strictNoEvidence", "UNVERIFIED": "strictUnverified",
        }
        c[strict_map.get(strict["device"], "strictUnverified")] += 1

        proxy = r["proxy"]
        proxy_map = {
            "worksV2": "proxyWorksV2", "degraded": "proxyDegraded",
            "unsupported": "proxyUnsupported", "noEvidence": "proxyNoEvidence",
            "notRequested": "proxyNotRequested",
        }
        if proxy.get("fromVerdict"):
            c["proxyFromVerdict"] += 1
        else:
            c[proxy_map.get(proxy["device"], "proxyNoEvidence")] += 1

        source_map = {"rom family": "romFamily", "manifest": "manifest", "unknown": "unknown"}
        f["sources"][source_map.get(r["familySource"], "unknown")] += 1

        if r["moduleLoaded"]:
            for piece in ("wifi", "cell", "label"):
                cov = r["coverage"].get(piece)
                if cov:
                    f["coverage"][piece]["total"] += 1
                    f["coverage"][piece]["full" if cov["full"] else "partial"] += 1
            battery = r["battery"]
            f["battery"]["rows"] += 1
            if battery.get("installed") is True:
                f["battery"]["installed"] += 1
            if (battery.get("installs") or 0) > 0:
                f["battery"]["installsPositive"] += 1
            if (battery.get("failures") or 0) > 0:
                f["battery"]["failuresRows"] += 1
                f["battery"]["failuresTotal"] += battery["failures"]
            for gap in GAP_FIELDS:
                if not r["gaps"].get(gap):
                    f["gaps"][gap] += 1

    family_rows = []
    for name in sorted(families):
        f = families[name]
        row = dict(f["counts"])
        row["family"] = name
        row["uniqueDeviceProxies"] = len(f["proxies"])
        row["routes"] = {
            "v2": row["routeV2"], "v3": row["routeV3"], "none": row["routeNone"],
        }
        row["strictVerdicts"] = {
            key: row[value] for key, value in (
                ("works", "strictWorks"), ("degraded", "strictDegraded"),
                ("broken", "strictBroken"), ("unsupported", "strictUnsupported"),
                ("no_evidence", "strictNoEvidence"), ("UNVERIFIED", "strictUnverified"),
            )
        }
        row["strictSources"] = {
            "module": row["strictSourceModule"], "none": row["strictSourceNone"],
        }
        row["proxyVerdicts"] = {
            key: row[value] for key, value in (
                ("worksV2", "proxyWorksV2"), ("degraded", "proxyDegraded"),
                ("unsupported", "proxyUnsupported"), ("noEvidence", "proxyNoEvidence"),
                ("notRequested", "proxyNotRequested"), ("fromVerdict", "proxyFromVerdict"),
            )
        }
        row["coverage"] = f["coverage"]
        row["battery"] = f["battery"]
        row["gaps"] = f["gaps"]
        row["familySources"] = f["sources"]
        row["evidenceGapReports"] = sum(
            1 for r in reports
            if r["family"] == name and r["moduleLoaded"]
            and any(not r["gaps"].get(g) for g in
                    ("verdictLine", "epochOrInstall", "keyguard", "qs", "surfaceRoots"))
        )
        family_rows.append(row)

    loaded = [r for r in reports if r["moduleLoaded"]]
    ios_rows = [r for r in reports if r["iosRequested"]]

    # Device-level proxy works: latest report per full proxy key.
    by_proxy = {}
    for r in reports:
        by_proxy.setdefault(r["proxyKeyFull"], []).append(r)
    latest_proxy_works = 0
    historical_proxy_works = 0
    for key in sorted(by_proxy):
        rows = sorted(by_proxy[key], key=lambda r: (r["versionKey"], r["reportId"]))
        latest = rows[-1]
        if latest["proxy"]["device"] == "worksV2":
            if latest["proxy"]["historical"]:
                historical_proxy_works += 1
            else:
                latest_proxy_works += 1

    # Name every proxy-works report row so the historical flag is visible (never strict).
    proxy_works_reports = []
    for r in sorted(reports, key=lambda r: r["reportId"]):
        if r["proxy"]["device"] != "worksV2":
            continue
        proxy_works_reports.append({
            "id": r["reportId"],
            "pack": ",".join(r["packs"]),
            "version": r["appVersion"],
            "family": r["family"],
            "route": r["route"],
            "historical": r["proxy"]["historical"],
            "reason": r["proxy"]["reason"],
            "strict": False,
        })

    proof_reports = set()
    proof_blocks = set()
    for r in reports:
        for block in r["proofBlocks"]:
            proof_reports.add(r["reportId"])
            proof_blocks.add((r["reportId"], block["surface"], block["reason"]))

    install_ids = sorted({i for r in reports for i in r["installIds"]})
    if not install_ids:
        install_present = "no"
    elif all(r["installIds"] for r in loaded):
        install_present = "yes"
    else:
        install_present = "partial"

    reason_notes = {
        "never_loaded": "state NEVER_LOADED and no dump; excluded from the denominator",
        "stale_dump": "state NEVER_LOADED but a dump exists from an earlier session; excluded",
        "no_dump": "no dump and state is not NEVER_LOADED (e.g. NOT_REPORTING); excluded",
    }
    never_loaded = []
    for r in reports:
        if r["moduleLoaded"]:
            continue
        dev = r["device"]
        never_loaded.append({
            "proxyKey": r["proxyKey"],
            "proxyKeyHash": hashlib.sha1(r["proxyKeyFull"].encode("utf-8")).hexdigest()[:12],
            "brand": dev.get("brand", ""),
            "model": dev.get("model", ""),
            "sdk": dev.get("sdk", ""),
            "packs": r["packs"],
            "reportIds": [r["reportId"]],
            "folders": r["folders"],
            "moduleState": r["moduleState"],
            "reason": r["neverLoadedReason"],
            "note": reason_notes.get(r["neverLoadedReason"], ""),
            "inDenominator": False,
        })

    # Count NEVER_LOADED state rows separately from the total never-loaded rows.
    never_state_rows = sum(1 for r in reports if r["moduleState"] == "NEVER_LOADED")
    never_reasons = {}
    for row in never_loaded:
        never_reasons[row["reason"]] = never_reasons.get(row["reason"], 0) + 1

    dup_ids = ", ".join(d["reportId"] for d in duplicates) or "none"
    dedupe_note = (
        "reportFolders=%d collapse to uniqueReportIds=%d after stripping "
        "new-duo-report-/duo-report- and collapsing %d duplicate id(s) (%s); each "
        "duplicate is one report row with a packs list and the largest-dump copy chosen."
        % (folder_stats["reportFolders"], len(reports), len(duplicates), dup_ids)
    )
    never_note = (
        "neverLoaded has %d report-level rows = %d NEVER_LOADED-state rows "
        "(%d no-dump -> never_loaded, %d stale-dump -> stale_dump) + %d "
        "non-NEVER_LOADED report(s) with no dump -> no_dump. The replay index's "
        "folder-level no-dump skips (%d) are these %d NEVER_LOADED no-dump folder(s) "
        "+ %d other no-dump folder(s); after dedupe they are %d never_loaded + %d "
        "stale_dump + %d no_dump = %d report-level rows."
        % (
            len(never_loaded), never_state_rows,
            never_reasons.get("never_loaded", 0), never_reasons.get("stale_dump", 0),
            never_reasons.get("no_dump", 0),
            never_reasons.get("never_loaded", 0) + never_reasons.get("no_dump", 0),
            never_reasons.get("never_loaded", 0), never_reasons.get("no_dump", 0),
            never_reasons.get("never_loaded", 0), never_reasons.get("stale_dump", 0),
            never_reasons.get("no_dump", 0), len(never_loaded),
        )
    )

    strict_counts = {k: 0 for k in (
        "works", "degraded", "broken", "unsupported", "no_evidence", "UNVERIFIED"
    )}
    strict_source = {"module": 0, "none": 0}
    for r in reports:
        strict_counts[r["strict"]["device"]] = strict_counts.get(r["strict"]["device"], 0) + 1
        strict_source[r["strict"]["source"]] = strict_source.get(r["strict"]["source"], 0) + 1

    proxy_counts = {k: 0 for k in (
        "worksV2", "degraded", "unsupported", "noEvidence", "notRequested",
        "fromVerdict"
    )}
    for r in reports:
        key = "fromVerdict" if r["proxy"].get("fromVerdict") else r["proxy"]["device"]
        proxy_counts[key] = proxy_counts.get(key, 0) + 1

    gap_totals = {k: 0 for k in GAP_FIELDS}
    for r in loaded:
        for gap in GAP_FIELDS:
            if not r["gaps"].get(gap):
                gap_totals[gap] += 1

    corpus = {
        "packs": sorted({r["pack"] for r in reports}),
        "reportFolders": folder_stats["reportFolders"],
        "uniqueReportIds": len(reports),
        "duplicateIds": len(duplicates),
        "dumps": folder_stats["nonEmptyDumps"],
        "moduleLoadedDumps": folder_stats["moduleLoadedDumps"],
        "moduleLoadedReports": len(loaded),
        "neverLoadedRows": len(never_loaded),
        "neverLoadedStateRows": never_state_rows,
        "neverLoadedReasons": dict(sorted(never_reasons.items())),
        "dedupeNote": dedupe_note,
        "neverLoadedNote": never_note,
        "proofReports": len(proof_reports),
        "proofBlocks": len(proof_blocks),
        "uniqueDeviceProxies": len({r["proxyKeyFull"] for r in reports}),
        "iosRequested": len(ios_rows),
        "iosRequestedProxies": len({r["proxyKeyFull"] for r in ios_rows}),
        "iosEffective": sum(1 for r in reports if r["iosEffective"]),
        "newestBuild": ".".join(str(x) for x in newest_key[:3]),
    }

    identity = {
        "installIdPresent": install_present,
        "uniqueInstalls": len(install_ids) if install_ids else "UNVERIFIED",
        "installIdsObserved": len(install_ids),
        "proxyKey": "brand|model|sdk (opaque; device/product never printed)",
        "proxyKeyFullHash": "sha1(brand|model|device|sdk)",
        "proxyUnique": corpus["uniqueDeviceProxies"],
        "denominator": (
            "unique installs where the module loaded; the opaque id is taken from a module "
            "`install=`/`installId=` line when present, otherwise from the report manifest "
            "(manifest is a fallback only); a report with neither stays UNVERIFIED and proxy "
            "keys are never used as installs"
        ),
    }

    totals = {
        "reports": len(reports),
        "reportFolders": folder_stats["reportFolders"],
        "moduleLoaded": len(loaded),
        "moduleLoadedDumps": folder_stats["moduleLoadedDumps"],
        "neverLoadedRows": len(never_loaded),
        "iosRequested": len(ios_rows),
        "iosEffective": sum(1 for r in reports if r["iosEffective"]),
        "routeV2": sum(1 for r in reports if r["route"] == "v2"),
        "routeV3": sum(1 for r in reports if r["route"] == "v3"),
        "routeNone": sum(1 for r in reports if r["route"] == "none"),
        "routes": {
            "v2": sum(1 for r in reports if r["route"] == "v2"),
            "v3": sum(1 for r in reports if r["route"] == "v3"),
            "none": sum(1 for r in reports if r["route"] == "none"),
        },
        "strictWorks": strict_counts["works"],
        "strictSource": strict_source,
        "strictCounts": strict_counts,
        "strictVerdicts": strict_counts,
        "proxyCounts": proxy_counts,
        "proxyVerdicts": proxy_counts,
        "proxyWorksV2Latest": latest_proxy_works,
        "proxyWorksV2Historical": historical_proxy_works,
        "proxyWorksV2Reports": proxy_works_reports,
        "proofReports": len(proof_reports),
        "proofBlocks": len(proof_blocks),
        "uniqueDeviceProxies": corpus["uniqueDeviceProxies"],
        "missing": {k: v for k, v in gap_totals.items()},
    }

    return {
        "corpus": corpus,
        "identity": identity,
        "families": family_rows,
        "neverLoaded": never_loaded,
        "neverLoadedNote": never_note,
        "totals": totals,
        "duplicates": duplicates,
        "gaps": gap_totals,
        "reports": [serialise_report(r) for r in reports],
    }


def serialise_report(r: dict) -> dict:
    dev = r["device"]
    return {
        "reportId": r["reportId"],
        "packs": r["packs"],
        "folders": r["folders"],
        "chosen": r["relativePath"],
        "duplicateCopies": r["duplicateCopies"],
        "appVersion": r["appVersion"],
        "buildType": r["buildType"],
        "family": r["family"],
        "familySource": r["familySource"],
        "familyRaw": r["familyRaw"],
        "device": {"brand": dev.get("brand", ""), "model": dev.get("model", ""),
                   "sdk": dev.get("sdk", "")},
        "adapter": r["adapter"],
        "moduleState": r["moduleState"],
        "moduleLoaded": r["moduleLoaded"],
        "neverLoadedReason": r["neverLoadedReason"],
        "dumpPresent": r["dumpPresent"],
        "hasModuleSection": r["hasModuleSection"],
        "iosRequested": r["iosRequested"],
        "iosEffective": r["iosEffective"],
        "featuresOwner": r["featuresOwner"],
        "route": r["route"],
        "resource": r["resource"],
        "battery": r["battery"],
        "coverage": r["coverage"],
        "module": r["module"],
        "slotSurfaces": r["slotSurfaces"],
        "proofBlocks": r["proofBlocks"],
        "strict": r["strict"],
        "proxy": r["proxy"],
        "gaps": r["gaps"],
        "installIdPresent": bool(r["installIds"]),
        "installIds": r["installIds"],
        "newLines": r["newLines"],
        "userMessagePresent": r["userMessagePresent"],
        "proxyKey": r["proxyKey"],
        "proxyKeyHash": hashlib.sha1(r["proxyKeyFull"].encode("utf-8")).hexdigest()[:12],
    }


# ---------------------------------------------------------------------------
# Rendering
# ---------------------------------------------------------------------------

def build_markdown(stats: dict, generated_at: str) -> str:
    corpus = stats["corpus"]
    totals = stats["totals"]
    lines = []
    lines.append("# Duo Status Bar — field-report statistics")
    lines.append("")
    lines.append("Generated: %s" % generated_at)
    lines.append("")
    lines.append(
        "Strict verdict source: `%s` (module verdict lines present: %d). "
        "Proxy verdicts are recomputed from frozen V2 evidence and are never strict."
        % (
            "module" if totals["strictSource"]["module"] else "none",
            totals["strictSource"]["module"],
        )
    )
    lines.append("")
    lines.append("## Corpus")
    lines.append("")
    lines.append("| Metric | Value |")
    lines.append("|---|---:|")
    for label, key in (
        ("Packs", "packs"),
        ("Report folders", "reportFolders"),
        ("Unique report ids", "uniqueReportIds"),
        ("Duplicate ids collapsed", "duplicateIds"),
        ("Non-empty dumps", "dumps"),
        ("Module-loaded dumps", "moduleLoadedDumps"),
        ("Module-loaded unique reports", "moduleLoadedReports"),
        ("Never-loaded rows", "neverLoadedRows"),
        ("NEVER_LOADED state rows", "neverLoadedStateRows"),
        ("Proof reports", "proofReports"),
        ("Proof blocks (unique)", "proofBlocks"),
        ("Unique device proxies", "uniqueDeviceProxies"),
        ("iOS requested", "iosRequested"),
        ("iOS effective", "iosEffective"),
    ):
        value = corpus[key]
        if isinstance(value, list):
            value = ", ".join(value)
        lines.append("| %s | %s |" % (label, value))
    lines.append("")
    lines.append("Denominator: %s." % stats["identity"]["denominator"])
    lines.append("")
    lines.append("Population note: %s" % corpus["dedupeNote"])
    lines.append("")
    lines.append("Never-loaded note: %s" % corpus["neverLoadedNote"])
    lines.append("")

    lines.append("## Per family")
    lines.append("")
    lines.append(
        "Counts are unique report rows after duplicate-id collapse; `unique proxies` is the "
        "distinct `brand|model|sdk` proxy. `proxy works` is a report-row count, while the "
        "latest/historical split below is per unique device proxy."
    )
    lines.append("")
    lines.append(
        "| Family | reports | unique proxies | module-loaded | never-loaded | "
        "iOS requested | effective | route v2 | strict works | proxy works | "
        "degraded/UNVERIFIED | missing |"
    )
    lines.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|---:|")
    for f in stats["families"]:
        lines.append(
            "| %s | %d | %d | %d | %d | %d | %d | %d | %d | %d | deg=%d / unv=%d | %d |"
            % (
                f["family"], f["reports"], f["uniqueDeviceProxies"], f["moduleLoaded"],
                f["neverLoaded"], f["iosRequested"], f["iosEffective"], f["routeV2"],
                f["strictWorks"], f["proxyWorksV2"], f["proxyDegraded"],
                f["strictUnverified"], f["evidenceGapReports"],
            )
        )
    lines.append(
        "| **all** | %d | %d | %d | %d | %d | %d | %d | %d | %d | deg=%d / unv=%d | %d |"
        % (
            totals["reports"], totals["uniqueDeviceProxies"], totals["moduleLoaded"],
            totals["neverLoadedRows"], totals["iosRequested"], totals["iosEffective"],
            totals["routeV2"], totals["strictWorks"], totals["proxyCounts"]["worksV2"],
            totals["proxyCounts"]["degraded"], totals["strictCounts"]["UNVERIFIED"],
            sum(f["evidenceGapReports"] for f in stats["families"]),
        )
    )
    lines.append("")
    lines.append(
        "Proxy works: latest=%d, historical=%d (newest build in corpus %s). "
        "A proxy works report on a build older than the newest corpus build is flagged "
        "historical; it is not current evidence."
        % (
            totals["proxyWorksV2Latest"], totals["proxyWorksV2Historical"],
            corpus["newestBuild"],
        )
    )
    lines.append("")
    lines.append(
        "Proxy V2 works are labelled strict=false; only strict works count. "
        "They are V2 coverage evidence, not a current or strict success."
    )
    lines.append("")
    lines.append("| Proxy-works report | Pack | Version | Family | Historical | Reason |")
    lines.append("|---|---|---|---|---|---|")
    for row in totals["proxyWorksV2Reports"]:
        lines.append(
            "| %s | %s | %s | %s | %s | %s |"
            % (
                row["id"], row["pack"], row["version"], row["family"],
                "yes" if row["historical"] else "no", row["reason"],
            )
        )
    lines.append("")

    lines.append("## Per-piece coverage (module-loaded reports)")
    lines.append("")
    lines.append("| Family | Wi-Fi full/partial/total | Cell full/partial/total | "
                 "Label full/partial/total | Battery installed | installs>0 | failures |")
    lines.append("|---|---|---|---|---:|---:|---:|")
    for f in stats["families"]:
        cov = f["coverage"]
        bat = f["battery"]
        lines.append(
            "| %s | %d/%d/%d | %d/%d/%d | %d/%d/%d | %d | %d | %d rows / %d total |"
            % (
                f["family"],
                cov["wifi"]["full"], cov["wifi"]["partial"], cov["wifi"]["total"],
                cov["cell"]["full"], cov["cell"]["partial"], cov["cell"]["total"],
                cov["label"]["full"], cov["label"]["partial"], cov["label"]["total"],
                bat["installed"], bat["installsPositive"],
                bat["failuresRows"], bat["failuresTotal"],
            )
        )
    lines.append("")
    lines.append(
        "Battery pass requires `installs>0` AND `failures==0`. "
        "`installed=true` with `installs=0` is not a battery install (R26 R2)."
    )
    lines.append("")

    module_verdicts = totals["strictSource"]["module"]
    if module_verdicts > 0 or totals["strictWorks"] > 0:
        counts = totals["strictCounts"]
        lines.append("## Strict verdict")
        lines.append("")
        lines.append(
            "Strict device verdicts are computed from module `ios verdict:` lines "
            "(module verdict lines present: %d)." % module_verdicts
        )
        lines.append("")
        if module_verdicts == 0 and totals["strictWorks"] > 0:
            lines.append(
                "Consistency warning: strict works=%d but module verdict lines=%d; "
                "a works count cannot come from a module source that is absent, so the "
                "strict source and the works count disagree."
                % (totals["strictWorks"], module_verdicts)
            )
            lines.append("")
        lines.append("| Strict verdict | Count |")
        lines.append("|---|---:|")
        for label in ("works", "degraded", "broken", "unsupported", "no_evidence",
                      "UNVERIFIED"):
            lines.append("| %s | %d |" % (label, counts.get(label, 0)))
        lines.append("")
        lines.append("| Strict source | Count |")
        lines.append("|---|---:|")
        lines.append("| module | %d |" % totals["strictSource"]["module"])
        lines.append("| none | %d |" % totals["strictSource"]["none"])
        lines.append("")
        lines.append("Strict works: %d." % totals["strictWorks"])
        lines.append("")
    else:
        lines.append("## Strict verdict cannot be computed")
        lines.append("")
        lines.append(
            "Today's evidence has %d `ios verdict:` line(s); strict device verdicts are "
            "`UNVERIFIED` with `source=none`. Missing fields across the %d module-loaded "
            "reports:" % (totals["strictSource"]["module"], totals["moduleLoaded"])
        )
        lines.append("")
        lines.append("| Field | Loaded reports missing it |")
        lines.append("|---|---:|")
        for gap in GAP_FIELDS:
            lines.append("| %s | %d |" % (gap, stats["gaps"].get(gap, 0)))
        lines.append("")
        lines.append(
            "The logging upgrade (lane 1) must add `ios verdict:`, `ios epoch:`/install id, "
            "`slots keyguard`, `ios surface roots:` (incl. QS), `ios slot:`, `ios stock:`, "
            "`ios hide:`/`hide failed`, `ios tint:`, `ios state:`, `ios readers:`, and "
            "`doubled=`/`blanks=` before a strict verdict can be counted."
        )
        lines.append("")

    lines.append("## Never-loaded reports (excluded from the denominator)")
    lines.append("")
    lines.append(corpus["neverLoadedNote"])
    lines.append("")
    lines.append("| Proxy (brand/model/sdk) | Reason | State | Packs | Report ids |")
    lines.append("|---|---|---|---|---|")
    for row in stats["neverLoaded"]:
        lines.append(
            "| %s | %s | %s | %s | %s |"
            % (
                row["proxyKey"], row["reason"], row["moduleState"],
                ", ".join(row["packs"]), ", ".join(row["reportIds"]),
            )
        )
    lines.append("")
    lines.append(
        "Reasons: `never_loaded` = state NEVER_LOADED without a dump; "
        "`stale_dump` = state NEVER_LOADED with a dump from an earlier session; "
        "`no_dump` = a report with no dump that is not NEVER_LOADED (e.g. NOT_REPORTING)."
    )
    lines.append("")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# Orchestration
# ---------------------------------------------------------------------------

def folder_stats(entries: list) -> dict:
    non_empty = 0
    module_loaded = 0
    for entry in entries:
        dump = read_text(os.path.join(entry["path"], "diagnostics-dump.txt"))
        diag = read_text(os.path.join(entry["path"], "diagnostics.txt"))
        state_m = re.search(r"module state:\s*(\S+)", diag)
        state = state_m.group(1) if state_m else ""
        if dump.strip():
            non_empty += 1
        if dump.strip() and "\nmodule:\n" in ("\n" + dump) and state != "NEVER_LOADED":
            module_loaded += 1
    return {
        "reportFolders": len(entries),
        "nonEmptyDumps": non_empty,
        "moduleLoadedDumps": module_loaded,
    }


def compute(evidence: str) -> dict:
    entries = collect_report_folders(evidence)
    stats_folders = folder_stats(entries)
    reports, duplicates = dedupe_reports(entries)
    data = aggregate(reports, stats_folders, duplicates)
    generated_at = datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace(
        "+00:00", "Z")
    data["generatedAt"] = generated_at
    data["tool"] = "report-stats.py"
    data["evidence"] = {
        "packs": data["corpus"]["packs"],
        "reportFolders": data["corpus"]["reportFolders"],
        "note": "paths are relative pack/report ids; no absolute evidence path is emitted",
    }
    ordered = {
        "tool": data["tool"],
        "generatedAt": data["generatedAt"],
        "evidence": data["evidence"],
        "corpus": data["corpus"],
        "identity": data["identity"],
        "totals": data["totals"],
        "families": data["families"],
        "neverLoaded": data["neverLoaded"],
        "neverLoadedNote": data["neverLoadedNote"],
        "duplicates": data["duplicates"],
        "gaps": data["gaps"],
        "reports": data["reports"],
    }
    return ordered


# ---------------------------------------------------------------------------
# Self-test (synthetic corpus; does not touch the real evidence)
# ---------------------------------------------------------------------------

SELFTEST_START = "/*SELFTEST_USER_MESSAGE_TEXT_DO_NOT_EMIT*/"
SELFTEST_PATH = "/home/selftest/private/path"

# Opaque install ids for the manifest/line precedence checks.
MANIFEST_ONLY_ID = "11111111-1111-1111-1111-111111111111"
LINE_WINS_ID = "22222222-2222-2222-2222-222222222222"
MANIFEST_LOSES_ID = "33333333-3333-3333-3333-333333333333"
EPOCH_ID = "44444444-4444-4444-4444-444444444444"


def _write(path: str, text: str) -> None:
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(text)


def _manifest(version: str, brand: str, model: str, device: str, sdk: str,
              adapter: str, install_id=None) -> str:
    data = {
        "appVersion": version,
        "buildType": "release",
        "device": {"manufacturer": brand, "brand": brand, "model": model,
                   "device": device, "product": model, "sdk": sdk},
        "adapter": {"id": adapter, "measured": "false"},
    }
    if install_id is not None:
        data["installId"] = install_id
    return json.dumps(data)


def _diag(state: str, ios: bool, owner: str, extra: str = "") -> str:
    return (
        "Duo Status Bar diagnostics\n"
        "user message:\n" + SELFTEST_START + "\n"
        "settings: DuoSettings(iosMode=%s)\n"
        "module state: %s (synthetic)\n"
        "process=com.android.systemui pid=1 · owner=%s · stage=0 · renderer=none · "
        "attached=false · size=100%%\n"
        "features: owner=%s renderer=none stage=0 override=none rev=1\n"
        "ios engine: calls=1 hits=1 misses=0\n"
        "%s"
        % ("true" if ios else "false", state, owner, owner, extra)
    )


def _dump(route: str, coverage: dict, battery: dict, resource: dict,
          proof: str = "", extra: str = "", module: bool = True) -> str:
    lines = [
        "Duo Status Bar diagnostic dump",
        "version: 9.9.9 (code 999)",
        "window:",
        "  attached=true size=1080x100",
    ]
    if module:
        lines += [
            "module:",
            "  stage=0 attempts=0",
            "  renderer=none ready=false",
            "  ios v2 resource: family=%s active=%s installed=%s calls=1 hits=1 misses=0 "
            "failures=0" % (resource.get("family", "samsung"),
                            str(resource.get("active", True)).lower(),
                            str(resource.get("installed", True)).lower()),
            "  ios v2 route=%s family=%s" % (route, resource.get("family", "samsung")),
        ]
        for piece in ("wifi", "cell", "label"):
            if piece in coverage:
                lines.append("  ios v2 coverage family=samsung piece=%s resolved=%d/%d"
                             % (piece, coverage[piece][0], coverage[piece][1]))
        if battery:
            lines.append(
                "  ios v2 battery: active=%s installed=%s views=1 installs=%d "
                "reasserts=0 retries=0 failures=%d firstFailure=none level=50 state=NORMAL"
                % (str(battery.get("active", True)).lower(),
                   str(battery.get("installed", True)).lower(),
                   battery.get("installs", 0), battery.get("failures", 0))
            )
        lines += [
            "  ios v2 diag:",
            "    slots home: battery(outer=1x1 leaf=1x1)",
            "    slots shade_header: slots=none",
        ]
    if proof:
        lines.append(proof)
    if extra:
        lines.append(extra)
    return "\n".join(lines) + "\n"


def run_self_test() -> int:
    failures = []

    def check(name: str, condition: bool, detail: str = "") -> None:
        if condition:
            print("PASS %s" % name)
        else:
            print("FAIL %s %s" % (name, detail))
            failures.append(name)

    tmp = tempfile.mkdtemp(prefix="report-stats-selftest-")
    try:
        evidence = os.path.join(tmp, "evidence")
        # Pack p1: a full v2 works report, no verdict line.
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000001", "manifest.json"),
               _manifest("1.0.0 (code 10)", "OnePlus", "CPHX", "devx", "36", "oxygenos"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000001", "diagnostics.txt"),
               _diag("OK", True, "ios"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000001", "diagnostics-dump.txt"),
               _dump("v2", {"wifi": (5, 5), "cell": (9, 9), "label": (4, 4)},
                     {"installs": 3, "failures": 0}, {"family": "oxygenos"}))
        # Pack p2: duplicate id with a larger dump -> chosen copy. Its manifest carries an install id
        # but its dump has no install line, so the manifest is the only source (manifest-only case).
        _write(os.path.join(evidence, "p2", "new-duo-report-20260101-000001", "manifest.json"),
               _manifest("1.0.0 (code 10)", "OnePlus", "CPHX", "devx", "36", "oxygenos",
                         install_id=MANIFEST_ONLY_ID))
        _write(os.path.join(evidence, "p2", "new-duo-report-20260101-000001", "diagnostics.txt"),
               _diag("OK", True, "ios"))
        _write(os.path.join(evidence, "p2", "new-duo-report-20260101-000001", "diagnostics-dump.txt"),
               _dump("v2", {"wifi": (5, 5), "cell": (9, 9), "label": (4, 4)},
                     {"installs": 3, "failures": 0}, {"family": "oxygenos"},
                     extra="# duplicate copy with a larger dump #"))

        # Verdict line present -> strict works, source module. The manifest id must lose to the line id.
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000002", "manifest.json"),
               _manifest("1.0.0 (code 10)", "Samsung", "SM-X", "devx", "36", "samsung",
                         install_id=MANIFEST_LOSES_ID))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000002", "diagnostics.txt"),
               _diag("IOS_ACTIVE", True, "ios"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000002", "diagnostics-dump.txt"),
               _dump("v3", {"wifi": (5, 5), "cell": (9, 9), "label": (4, 4)},
                     {"installs": 1, "failures": 0}, {"family": "samsung"},
                     extra=("ios verdict: family=samsung route=v3 device=works "
                            "surfaces=home:ok,keyguard:ok,shade:ok,qs:na hide=proven "
                            "pieces=wifi:ok,cell:ok,label:ok,battery:ok doubled=none "
                            "blanks=none readers=wifi:ok,cell:ok,battery:ok,label:ok "
                            "tint=ok reason=agree install=" + LINE_WINS_ID)))

        # HyperOS requested, no route, vendor-static -> unsupported + family xiaomi.
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000003", "manifest.json"),
               _manifest("1.0.0 (code 10)", "Xiaomi", "M2010", "devx", "36", "hyperos"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000003", "diagnostics.txt"),
               _diag("IOS_UNSUPPORTED", True, "duo",
                     "capability: family=hyperos engine=UNVERIFIED wifi=VENDOR_STATIC "
                     "cell=VENDOR_STATIC label=VENDOR_STATIC battery=VENDOR_STATIC\n"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000003", "diagnostics-dump.txt"),
               _dump("none", {}, {}, {"family": "none", "active": False, "installed": True}))

        # NEVER_LOADED without a dump.
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000004", "manifest.json"),
               _manifest("1.0.0 (code 10)", "Google", "Pixel", "devx", "36", "aosp"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000004", "diagnostics.txt"),
               _diag("NEVER_LOADED", True, "none"))

        # NEVER_LOADED with a stale dump.
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000005", "manifest.json"),
               _manifest("1.0.0 (code 10)", "Google", "Pixel", "devx", "36", "aosp"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000005", "diagnostics.txt"),
               _diag("NEVER_LOADED", True, "none"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000005", "diagnostics-dump.txt"),
               _dump("none", {}, {}, {"family": "aosp", "active": False, "installed": True}))

        # Not reporting, no dump -> no_dump.
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000006", "manifest.json"),
               _manifest("1.0.0 (code 10)", "Google", "Pixel", "devx", "36", "aosp"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000006", "diagnostics.txt"),
               _diag("NOT_REPORTING", False, "none"))

        # installed=true, installs=0 -> not a battery install.
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000007", "manifest.json"),
               _manifest("1.0.0 (code 10)", "Samsung", "SM-Y", "devy", "36", "samsung"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000007", "diagnostics.txt"),
               _diag("IOS_ACTIVE", True, "ios"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000007", "diagnostics-dump.txt"),
               _dump("v2", {"wifi": (5, 5), "cell": (9, 9), "label": (4, 4)},
                     {"installs": 0, "failures": 0}, {"family": "samsung"}))

        # Proof surface with a space must be captured whole.
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000008", "manifest.json"),
               _manifest("1.0.0 (code 10)", "Samsung", "SM-Z", "devz", "36", "samsung"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000008", "diagnostics.txt"),
               _diag("IOS_ACTIVE", True, "ios"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000008", "diagnostics-dump.txt"),
               _dump("none", {}, {}, {"family": "samsung"},
                     proof=("visibility proof failed surface=shade header reason=offscreen "
                            "rect=[1,1,2,2] window=1080x100 visible=[1,1,2,2] "
                            "culprit=DuoRiveView#0x1")))

        # Requested but effective Duo (R26 E9), no route, supported family -> degraded.
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000009", "manifest.json"),
               _manifest("1.0.0 (code 10)", "Samsung", "SM-W", "devw", "36", "samsung"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000009", "diagnostics.txt"),
               _diag("OK", True, "duo",
                     "capability: family=samsung wifi=PARTIAL cell=PARTIAL "
                     "label=PARTIAL battery=PARTIAL\n"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000009", "diagnostics-dump.txt"),
               _dump("none", {}, {}, {"family": "samsung", "active": False,
                                      "installed": True}))

        # Newer build for the same device as report 000002, proving strict parsing.
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000010", "manifest.json"),
               _manifest("2.0.0 (code 20)", "Samsung", "SM-X", "devx", "36", "samsung"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000010", "diagnostics.txt"),
               _diag("IOS_ACTIVE", True, "ios",
                     "ios epoch: pid=1 activatedAt=100 generation=1 build=2.0.0 "
                     "epoch=1:100:1 install=" + EPOCH_ID + "\n"
                     "ios surface roots: home=attached keyguard=attached shade=attached "
                     "header=attached qs=attached\n"
                     "ios slot: surface=home role=wifi slot=wifi\n"
                     "slots keyguard: battery(outer=1x1 leaf=1x1)\n"
                     "ios stock: surface=home slot=wifi occ=1\n"
                     "ios hide: surface=home slot=wifi state=proven\n"
                     "ios tint: surface=home source=onDarkChanged color=WHITE\n"
                     "ios state: piece=wifi source=api chosen=api disagree=0\n"
                     "ios readers: wifi=live cell=live battery=live label=stock subs=1\n"))
        _write(os.path.join(evidence, "p1", "duo-report-20260101-000010", "diagnostics-dump.txt"),
               _dump("v2", {"wifi": (5, 5), "cell": (9, 9), "label": (4, 4)},
                     {"installs": 3, "failures": 0}, {"family": "samsung"}))

        stats = compute(evidence)
        by_id = {r["reportId"]: r for r in stats["reports"]}

        check("fields/no_absolute_path", "/home/" not in json.dumps(stats))
        check("privacy/no_user_text", SELFTEST_START not in json.dumps(stats))
        check("privacy/no_absolute_path_literal", SELFTEST_PATH not in json.dumps(stats))

        check("corpus/folders", stats["corpus"]["reportFolders"] == 11,
              str(stats["corpus"]["reportFolders"]))
        check("dedupe/unique_ids", stats["corpus"]["uniqueReportIds"] == 10,
              str(stats["corpus"]["uniqueReportIds"]))
        dup = stats["duplicates"][0]
        check("dedupe/chosen_largest", by_id["20260101-000001"]["chosen"].endswith(
            "p2/new-duo-report-20260101-000001"), by_id["20260101-000001"]["chosen"])
        check("dedupe/packs", by_id["20260101-000001"]["packs"] == ["p1", "p2"],
              str(by_id["20260101-000001"]["packs"]))

        strict_works = by_id["20260101-000002"]["strict"]
        check("strict/verdict_works", strict_works["device"] == "works"
              and strict_works["source"] == "module", str(strict_works))
        check("strict/unverified_when_absent",
              by_id["20260101-000001"]["strict"]["device"] == "UNVERIFIED"
              and by_id["20260101-000001"]["strict"]["source"] == "none")
        invalid = parse_strict_verdict(
            "ios verdict: family=samsung route=v2 device=works")
        check("strict/invalid_never_invents_works",
              invalid["device"] == "UNVERIFIED" and invalid["source"] == "module"
              and not invalid["valid"], str(invalid))

        def _verdict(route, device, surface="ok"):
            return (
                "ios verdict: family=samsung route=%s device=%s "
                "surfaces=home:%s,keyguard:%s,shade:%s,qs:%s hide=proven "
                "pieces=wifi:ok,cell:ok,label:ok,battery:ok doubled=none "
                "blanks=none readers=wifi:ok,cell:ok,battery:ok,label:ok "
                "tint=ok reason=agree"
                % (route, device, surface, surface, surface, surface)
            )

        bad_route = parse_strict_verdict(_verdict("bogus", "works"))
        check("strict/route_bogus_rejected",
              not bad_route["valid"] and bad_route["device"] == "UNVERIFIED"
              and bad_route["source"] == "module", str(bad_route))
        none_works = parse_strict_verdict(_verdict("none", "works"))
        check("strict/works_without_route_rejected",
              not none_works["valid"] and none_works["device"] == "UNVERIFIED",
              str(none_works))
        bad_surface = parse_strict_verdict(_verdict("v2", "works", "bogus"))
        check("strict/surface_token_rejected",
              not bad_surface["valid"] and bad_surface["device"] == "UNVERIFIED",
              str(bad_surface))
        ok_v2 = parse_strict_verdict(_verdict("v2", "works"))
        check("strict/valid_v2_works",
              ok_v2["valid"] and ok_v2["device"] == "works"
              and ok_v2["source"] == "module"
              and ok_v2["fields"]["routeValid"] is True
              and ok_v2["fields"]["surfaceTokensValid"] is True,
              str(ok_v2))
        ok_v3 = parse_strict_verdict(_verdict("v3", "works"))
        check("strict/valid_v3_works",
              ok_v3["valid"] and ok_v3["device"] == "works"
              and ok_v3["fields"]["surfacesMap"] == {
                  "home": "ok", "keyguard": "ok", "shade": "ok", "qs": "ok"},
              str(ok_v3))
        # Direct parser calls must not change corpus aggregation.
        check("strict/invalid_does_not_count",
              stats["totals"]["strictWorks"] == 1, str(stats["totals"]["strictWorks"]))

        check("family/hyperos_alias", by_id["20260101-000003"]["family"] == "xiaomi",
              by_id["20260101-000003"]["family"])
        check("proxy/unsupported",
              by_id["20260101-000003"]["proxy"]["device"] == "unsupported",
              str(by_id["20260101-000003"]["proxy"]))
        check("proxy/works_v2_no_verdict",
              by_id["20260101-000001"]["proxy"]["device"] == "worksV2",
              str(by_id["20260101-000001"]["proxy"]))
        check("proxy/installs_zero",
              by_id["20260101-000007"]["proxy"]["device"] == "degraded"
              and "installs_zero" in by_id["20260101-000007"]["proxy"]["reason"],
              str(by_id["20260101-000007"]["proxy"]))
        check("proxy/no_route_degraded",
              by_id["20260101-000009"]["proxy"]["device"] == "degraded"
              and by_id["20260101-000009"]["proxy"]["reason"] == "no_route",
              str(by_id["20260101-000009"]["proxy"]))
        check("requested/effective_split",
              by_id["20260101-000009"]["iosRequested"] is True
              and by_id["20260101-000009"]["iosEffective"] is False,
              str((by_id["20260101-000009"]["iosRequested"],
                   by_id["20260101-000009"]["iosEffective"])))

        reasons = {row["reportIds"][0]: row["reason"] for row in stats["neverLoaded"]}
        check("never/never_loaded", reasons.get("20260101-000004") == "never_loaded",
              str(reasons))
        check("never/stale_dump", reasons.get("20260101-000005") == "stale_dump", str(reasons))
        check("never/no_dump", reasons.get("20260101-000006") == "no_dump", str(reasons))
        check("never/in_denominator_false",
              all(row["inDenominator"] is False for row in stats["neverLoaded"]))

        proof = by_id["20260101-000008"]["proofBlocks"]
        check("proof/surface_with_space",
              any(b["surface"] == "shade header" for b in proof), str(proof))

        gaps = by_id["20260101-000010"]["gaps"]
        check("newlines/epoch_install", gaps["epoch"] and gaps["installId"], str(gaps))
        new_lines = by_id["20260101-000010"]["newLines"]
        check("newlines/parsed_values",
              new_lines["epoch"].get("pid") == "1"
              and new_lines["surfaceRoots"].get("keyguard") == "attached"
              and new_lines["readers"].get("wifi") == "live"
              and new_lines["counts"]["slot"] == 1,
              str(new_lines))
        check("newlines/keyguard", gaps["keyguard"], str(gaps))
        check("newlines/qs", gaps["qs"], str(gaps))
        check("newlines/surface_roots", gaps["surfaceRoots"], str(gaps))
        check("newlines/slot_stock_hide_tint_state_readers",
              all(gaps[k] for k in ("iosSlot", "iosStock", "iosHide", "iosTint",
                                    "iosState", "iosReaders")), str(gaps))

        # Install id sources: manifest-only counts, a module line always wins, and both the verdict
        # `install=` and the epoch `install=` forms are parsed.
        check("install/manifest_only",
              by_id["20260101-000001"]["installIds"] == [MANIFEST_ONLY_ID]
              and by_id["20260101-000001"]["gaps"]["installId"] is True
              and by_id["20260101-000001"]["gaps"]["epochOrInstall"] is True,
              str((by_id["20260101-000001"]["installIds"],
                   by_id["20260101-000001"]["gaps"])))
        check("install/line_wins_over_manifest",
              by_id["20260101-000002"]["installIds"] == [LINE_WINS_ID]
              and MANIFEST_LOSES_ID not in by_id["20260101-000002"]["installIds"],
              str(by_id["20260101-000002"]["installIds"]))
        check("install/verdict_install_parsed",
              LINE_WINS_ID in by_id["20260101-000002"]["installIds"]
              and by_id["20260101-000002"]["gaps"]["installId"] is True,
              str(by_id["20260101-000002"]["installIds"]))
        check("install/epoch_install_parsed",
              new_lines["epoch"].get("install") == EPOCH_ID
              and by_id["20260101-000010"]["installIds"] == [EPOCH_ID],
              str((new_lines["epoch"], by_id["20260101-000010"]["installIds"])))
        check("install/unique_installs",
              stats["identity"]["uniqueInstalls"] == 3,
              str(stats["identity"]["uniqueInstalls"]))

        check("corpus/proof_reports", stats["corpus"]["proofReports"] == 1,
              str(stats["corpus"]["proofReports"]))
        check("corpus/proof_blocks", stats["corpus"]["proofBlocks"] == 1,
              str(stats["corpus"]["proofBlocks"]))
        check("totals/strict_works", stats["totals"]["strictWorks"] == 1,
              str(stats["totals"]["strictWorks"]))
        check("totals/proxy_partition",
              sum(stats["totals"]["proxyCounts"].values()) == stats["totals"]["reports"],
              str(stats["totals"]["proxyCounts"]))
        check("totals/module_loaded_dumps", stats["totals"]["moduleLoadedDumps"] == 8,
              str(stats["totals"]["moduleLoadedDumps"]))

        dedupe_note = stats["corpus"].get("dedupeNote", "")
        never_note = stats["corpus"].get("neverLoadedNote", "")
        check("notes/dedupe",
              "reportFolders=11" in dedupe_note and "uniqueReportIds=10" in dedupe_note
              and "1 duplicate id" in dedupe_note, dedupe_note)
        check("notes/never_loaded",
              "3 report-level rows" in never_note
              and "2 NEVER_LOADED-state rows" in never_note
              and "1 non-NEVER_LOADED report" in never_note, never_note)
        check("notes/top_level_never_note", stats.get("neverLoadedNote") == never_note)
        check("notes/row_note",
              all(row.get("note") for row in stats["neverLoaded"])
              and any("earlier session" in row["note"] for row in stats["neverLoaded"]),
              str([row.get("note") for row in stats["neverLoaded"]]))

        proxy_rows = stats["totals"]["proxyWorksV2Reports"]
        check("proxy_works/list", len(proxy_rows) == 2
              and {row["id"] for row in proxy_rows} == {"20260101-000001",
                                                        "20260101-000010"},
              str(proxy_rows))
        check("proxy_works/fields",
              all(set(row) >= {"id", "pack", "version", "family", "historical",
                               "reason", "strict"} for row in proxy_rows)
              and all(row["strict"] is False for row in proxy_rows), str(proxy_rows))
        by_proxy_id = {row["id"]: row for row in proxy_rows}
        check("proxy_works/historical_vs_latest",
              by_proxy_id["20260101-000001"]["historical"] is True
              and by_proxy_id["20260101-000010"]["historical"] is False
              and stats["totals"]["proxyWorksV2Historical"] == 1
              and stats["totals"]["proxyWorksV2Latest"] == 1,
              str((by_proxy_id, stats["totals"]["proxyWorksV2Historical"],
                   stats["totals"]["proxyWorksV2Latest"])))

        # Determinism excluding generatedAt.
        a = dict(stats)
        b = compute(evidence)
        a.pop("generatedAt", None)
        b.pop("generatedAt", None)
        check("deterministic", json.dumps(a, sort_keys=True) == json.dumps(b, sort_keys=True))

        # Markdown must not leak user text or absolute paths, and must carry the disclaimer.
        md = build_markdown(stats, stats["generatedAt"])
        check("markdown/no_user_text", SELFTEST_START not in md)
        check("markdown/no_absolute_path", "/home/" not in md)
        check("markdown/proxy_disclaimer",
              "Proxy V2 works are labelled strict=false; only strict works count." in md)
        check("markdown/population_notes",
              "Population note:" in md and "Never-loaded note:" in md)

        # A computed strict source must render the same numbers as the JSON; only an absent
        # source may fall back to the "cannot be computed" section.
        strict_on = copy.deepcopy(stats)
        strict_on["totals"]["strictWorks"] = 1
        strict_on["totals"]["strictSource"] = {"module": 1, "none": 0}
        strict_on["totals"]["strictCounts"] = {
            "works": 1, "degraded": 0, "broken": 0, "unsupported": 0,
            "no_evidence": 0, "UNVERIFIED": stats["totals"]["reports"] - 1,
        }
        strict_on_md = build_markdown(strict_on, stats["generatedAt"])
        check("markdown/strict_verdict_matches_json",
              "## Strict verdict\n" in strict_on_md
              and "## Strict verdict cannot be computed" not in strict_on_md
              and "Strict works: 1." in strict_on_md
              and "| module | 1 |" in strict_on_md,
              strict_on_md[:200])

        strict_off = copy.deepcopy(stats)
        strict_off["totals"]["strictWorks"] = 0
        strict_off["totals"]["strictSource"] = {"module": 0, "none": stats["totals"]["reports"]}
        strict_off["totals"]["strictCounts"] = {
            "works": 0, "degraded": 0, "broken": 0, "unsupported": 0,
            "no_evidence": 0, "UNVERIFIED": stats["totals"]["reports"],
        }
        strict_off_md = build_markdown(strict_off, stats["generatedAt"])
        check("markdown/strict_verdict_absent_keeps_heading",
              "## Strict verdict cannot be computed" in strict_off_md
              and "## Strict verdict\n" not in strict_off_md,
              strict_off_md[:200])

        # module=1, works=0: the section is still computed from the module source.
        strict_zero_works = copy.deepcopy(stats)
        strict_zero_works["totals"]["strictWorks"] = 0
        strict_zero_works["totals"]["strictSource"] = {"module": 1, "none": 0}
        strict_zero_works["totals"]["strictCounts"] = {
            "works": 0, "degraded": 1, "broken": 0, "unsupported": 0,
            "no_evidence": 0, "UNVERIFIED": stats["totals"]["reports"] - 1,
        }
        strict_zero_md = build_markdown(strict_zero_works, stats["generatedAt"])
        check("markdown/strict_module_without_works_matches_json",
              "## Strict verdict\n" in strict_zero_md
              and "## Strict verdict cannot be computed" not in strict_zero_md
              and "Strict works: 0." in strict_zero_md
              and "| module | 1 |" in strict_zero_md
              and "Consistency warning:" not in strict_zero_md,
              strict_zero_md[:200])

        # module=0, works=1: contradictory, keep the section and warn instead of hiding it.
        strict_contradiction = copy.deepcopy(stats)
        strict_contradiction["totals"]["strictWorks"] = 1
        strict_contradiction["totals"]["strictSource"] = {
            "module": 0, "none": stats["totals"]["reports"]
        }
        strict_contradiction["totals"]["strictCounts"] = {
            "works": 1, "degraded": 0, "broken": 0, "unsupported": 0,
            "no_evidence": 0, "UNVERIFIED": stats["totals"]["reports"] - 1,
        }
        strict_contradiction_md = build_markdown(strict_contradiction, stats["generatedAt"])
        check("markdown/strict_works_without_module_warns",
              "## Strict verdict\n" in strict_contradiction_md
              and "## Strict verdict cannot be computed" not in strict_contradiction_md
              and "Consistency warning:" in strict_contradiction_md
              and "Strict works: 1." in strict_contradiction_md,
              strict_contradiction_md[:300])
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    if failures:
        print("FAIL (%d checks failed)" % len(failures))
        return 1
    print("PASS (all checks)")
    return 0


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def main(argv=None) -> int:
    parser = argparse.ArgumentParser(
        description="Recompute per-family iOS status and strict verdicts from field reports.")
    parser.add_argument("--evidence", default=DEFAULT_EVIDENCE,
                        help="evidence root containing the report packs "
                             "(default: %(default)s)")
    parser.add_argument("--out", default=None,
                        help="write JSON here (default: stdout)")
    parser.add_argument("--markdown", default=None,
                        help="write a Markdown summary here")
    parser.add_argument("--self-test", action="store_true",
                        help="run synthetic parser/aggregation checks and exit")
    args = parser.parse_args(argv)

    if args.self_test:
        return run_self_test()

    if not os.path.isdir(args.evidence):
        print("error: evidence directory not found: %s" % args.evidence, file=sys.stderr)
        return 2

    stats = compute(args.evidence)
    payload = json.dumps(stats, indent=2, sort_keys=False, ensure_ascii=False)
    if args.out:
        out_dir = os.path.dirname(os.path.abspath(args.out))
        if out_dir:
            os.makedirs(out_dir, exist_ok=True)
        with open(args.out, "w", encoding="utf-8") as fh:
            fh.write(payload + "\n")
    else:
        print(payload)

    if args.markdown:
        md_dir = os.path.dirname(os.path.abspath(args.markdown))
        if md_dir:
            os.makedirs(md_dir, exist_ok=True)
        with open(args.markdown, "w", encoding="utf-8") as fh:
            fh.write(build_markdown(stats, stats["generatedAt"]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
