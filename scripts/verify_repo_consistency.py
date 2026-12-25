#!/usr/bin/env python3
"""Verify MobileThermo repository consistency without external dependencies.

Checks:
1. hardware/phone_profiles.json schema, unique IDs, brand casing, and numeric bounds.
2. DeviceHardwareCatalog.kt built-in profiles and prefix/codename mappings match JSON.
3. Compact vs '+' flagship separation (e.g., Galaxy S21-S25 vs S21+-S25+).
4. SHA256SUMS.txt integrity against files present in the workspace.
5. Exact @Test count parity in README.md, docs/ARCHITECTURE.md, AUDIT_REPORT.md, and paper TeX.
"""

from __future__ import annotations

import hashlib
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ERRORS: list[str] = []


def fail(msg: str) -> None:
    ERRORS.append(msg)


def verify_catalog() -> tuple[int, int, int, int]:
    catalog_path = ROOT / "hardware" / "phone_profiles.json"
    kt_path = ROOT / "app" / "src" / "main" / "java" / "com" / "mobilethermo" / "physics" / "DeviceHardwareCatalog.kt"

    data = json.loads(catalog_path.read_text(encoding="utf-8"))
    if data.get("version") != 1:
        fail(f"phone_profiles.json version must be 1, got {data.get('version')!r}")
    profiles = data.get("profiles")
    if not isinstance(profiles, list) or not profiles:
        fail("phone_profiles.json profiles must be a non-empty list")
        return 0, 0, 0, 0
    if data.get("count") != len(profiles):
        fail(f"phone_profiles.json count={data.get('count')} != len(profiles)={len(profiles)}")

    by_id: dict[str, dict] = {}
    brands_lower: dict[str, str] = {}
    for p in profiles:
        pid = p.get("id")
        if not isinstance(pid, str) or not pid:
            fail(f"Invalid profile id: {p!r}")
            continue
        if pid in by_id:
            fail(f"Duplicate profile id: {pid}")
        by_id[pid] = p

        brand = p.get("b")
        if not isinstance(brand, str) or not brand.strip():
            fail(f"Missing brand for profile {pid}")
        else:
            bl = brand.strip().lower()
            prev = brands_lower.get(bl)
            if prev is not None and prev != brand.strip():
                fail(f"Brand casing mismatch: {prev!r} vs {brand.strip()!r}")
            brands_lower[bl] = brand.strip()

        l_m = p.get("l")
        r_th = p.get("r")
        tau = p.get("t")
        dual = p.get("d")
        if not isinstance(l_m, (int, float)) or not (0.02 <= l_m <= 0.25):
            fail(f"Out-of-range acoustic path l={l_m!r} for {pid}")
        if not isinstance(r_th, (int, float)) or not (1.5 <= r_th <= 10.0):
            fail(f"Out-of-range thermal_rth r={r_th!r} for {pid}")
        if not isinstance(tau, (int, float)) or not (300 <= tau <= 2000):
            fail(f"Out-of-range thermal_tau t={tau!r} for {pid}")
        if dual not in (0, 1):
            fail(f"Invalid dual-speaker flag d={dual!r} for {pid}")

    # Compact vs '+' separation checks for Galaxy S21..S25
    compact_plus_pairs = [
        ("samsung_galaxy_s21_5g", "samsung_galaxy_s21_plus_5g"),
        ("samsung_galaxy_s22", "samsung_galaxy_s22_plus"),
        ("samsung_galaxy_s23", "samsung_galaxy_s23_plus"),
        ("samsung_galaxy_s24", "samsung_galaxy_s24_plus"),
        ("samsung_galaxy_s25", "samsung_galaxy_s25_plus"),
    ]
    for base_id, plus_id in compact_plus_pairs:
        if base_id not in by_id or plus_id not in by_id:
            fail(f"Missing separated compact/+ pair: {base_id}, {plus_id}")
        elif by_id[base_id]["l"] >= by_id[plus_id]["l"]:
            fail(f"Expected {base_id}.l < {plus_id}.l ({by_id[base_id]['l']} vs {by_id[plus_id]['l']})")

    # Verify Kotlin built-in profiles and mappings
    kt = kt_path.read_text(encoding="utf-8")

    # Built-in profiles (skip generic_stereo / generic_mono which are synthetic fallbacks)
    builtin_block = re.search(
        r"val builtInProfiles: List<DeviceHardwareProfile> = listOf\((.*?)\n    \)",
        kt,
        re.S,
    )
    if not builtin_block:
        fail("Could not locate builtInProfiles in DeviceHardwareCatalog.kt")
    else:
        for m in re.finditer(
            r'id\s*=\s*"([^"]+)",.*?acousticPathLengthM\s*=\s*([0-9.]+),.*?'
            r'thermalRthKPerW\s*=\s*([0-9.]+),.*?thermalTauSec\s*=\s*([0-9.]+),.*?'
            r'hasDualSpeakers\s*=\s*(true|false)',
            builtin_block.group(1),
            re.S,
        ):
            pid, l_s, r_s, t_s, d_s = m.groups()
            if pid.startswith("generic_"):
                continue
            jp = by_id.get(pid)
            if jp is None:
                fail(f"Built-in profile {pid!r} missing from phone_profiles.json")
                continue
            if abs(float(l_s) - float(jp["l"])) > 1e-4:
                fail(f"Built-in {pid} path mismatch: kt={l_s} vs json={jp['l']}")
            if abs(float(r_s) - float(jp["r"])) > 1e-4:
                fail(f"Built-in {pid} Rth mismatch: kt={r_s} vs json={jp['r']}")
            if abs(float(t_s) - float(jp["t"])) > 1e-2:
                fail(f"Built-in {pid} tau mismatch: kt={t_s} vs json={jp['t']}")
            if (d_s == "true") != (jp["d"] == 1):
                fail(f"Built-in {pid} dual-speaker mismatch: kt={d_s} vs json={jp['d']}")

    def parse_map(var_name: str) -> list[tuple[str, str, bool]]:
        mm = re.search(
            rf"private val {var_name}: Map<String, ModelCodeMapping> = mapOf\((.*?)\n    \)",
            kt,
            re.S,
        )
        if not mm:
            fail(f"Could not locate {var_name} in DeviceHardwareCatalog.kt")
            return []
        entries: list[tuple[str, str, bool]] = []
        for m in re.finditer(
            r'"([^"]+)"\s+to\s+ModelCodeMapping\("([^"]+)",\s*"[^"]+"(?:,\s*isMono\s*=\s*(true|false))?\)',
            mm.group(1),
        ):
            entries.append((m.group(1), m.group(2), m.group(3) == "true"))
        return entries

    prefixes = parse_map("modelCodePrefixMap")
    codenames = parse_map("deviceCodenameMap")
    for map_name, entries in (("modelCodePrefixMap", prefixes), ("deviceCodenameMap", codenames)):
        seen_keys: set[str] = set()
        for key, target_id, is_mono in entries:
            kl = key.lower()
            if kl in seen_keys:
                fail(f"Duplicate key {key!r} in {map_name}")
            seen_keys.add(kl)
            jp = by_id.get(target_id)
            if jp is None:
                fail(f"{map_name}[{key!r}] -> unknown profile id {target_id!r}")
            elif is_mono != (jp["d"] == 0):
                fail(f"{map_name}[{key!r}] -> {target_id} isMono={is_mono} mismatches JSON d={jp['d']}")

    return len(by_id), len(brands_lower), len(prefixes), len(codenames)


def verify_sha256sums() -> None:
    sums_path = ROOT / "SHA256SUMS.txt"
    for line_no, raw in enumerate(sums_path.read_text(encoding="utf-8").splitlines(), start=1):
        line = raw.strip()
        if not line:
            continue
        parts = line.split(None, 1)
        if len(parts) != 2:
            fail(f"SHA256SUMS.txt:{line_no} malformed line: {raw!r}")
            continue
        expected, rel_path = parts
        rel_path = rel_path.lstrip("*").strip()
        target = ROOT / rel_path
        if not target.is_file():
            fail(f"SHA256SUMS.txt:{line_no} missing file: {rel_path}")
            continue
        actual = hashlib.sha256(target.read_bytes()).hexdigest()
        if actual != expected:
            fail(f"SHA256SUMS.txt:{line_no} checksum mismatch for {rel_path}: {actual} != {expected}")


def count_tests() -> int:
    total = 0
    for p in sorted((ROOT / "app" / "src" / "test").rglob("*.kt")):
        text = p.read_text(encoding="utf-8")
        total += len(re.findall(r"^\s*@Test\b", text, re.M))
    return total


def verify_doc_counts(test_count: int, profile_count: int, brand_count: int, prefix_count: int, codename_count: int) -> None:
    mapping_total = prefix_count + codename_count
    p_str = f"{profile_count:,}"

    checks = [
        ("README.md", f"{test_count} tests", "test count"),
        ("README.md", f"{p_str} Android phone", "profile count"),
        ("README.md", f"{brand_count} brands", "brand count"),
        ("README.md", f"{mapping_total} `Build.MODEL` / `Build.DEVICE` mappings", "mapping count"),
        ("docs/ARCHITECTURE.md", f"{mapping_total} popular stereo & mono mappings", "mapping count"),
        ("AUDIT_REPORT.md", f"`{test_count}` `@Test` methods", "test count"),
        (".zenodo.json", f"{test_count}-test", "test count"),
        ("paper/MobileThermo_Paper.tex", f"{test_count} deterministic JVM", "test count"),
        ("paper/MobileThermo_Paper.tex", f"{mapping_total}-entry", "mapping count"),
    ]
    for rel, needle, label in checks:
        text = (ROOT / rel).read_text(encoding="utf-8")
        if needle not in text:
            fail(f"{rel} missing expected {label}: {needle!r}")

    # Guard against stale legacy numbers returning
    stale_checks = [
        ("README.md", r"\b57 tests\b"),
        ("README.md", r"\b122-prefix\b"),
        ("AUDIT_REPORT.md", r"\b57 / 57\b"),
        ("AUDIT_REPORT.md", r"\b57 baseline tests\b"),
        ("AUDIT_REPORT.md", r"\b122-prefix\b"),
        ("AUDIT_REPORT.md", r"\b122 prefixes\b"),
        ("AUDIT_REPORT.md", r"V1/V2/V3 signing enabled"),
        ("paper/MobileThermo_Paper.tex", r"\b57 deterministic\b"),
        ("paper/MobileThermo_Paper.tex", r"\b122-prefix\b"),
        ("fastlane/metadata/android/en-US/full_description.txt", r"RFC 4180"),
    ]
    for rel, pattern in stale_checks:
        text = (ROOT / rel).read_text(encoding="utf-8")
        if re.search(pattern, text):
            fail(f"{rel} still contains stale pattern {pattern!r}")


def verify_version_parity() -> str:
    gradle = (ROOT / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    vm = re.search(r'^\s*versionName\s*=\s*"([^"]+)"', gradle, re.M)
    if not vm:
        fail("Could not find versionName in app/build.gradle.kts")
        return ""
    ver = vm.group(1)
    cff = (ROOT / "CITATION.cff").read_text(encoding="utf-8")
    if f'version: "{ver}"' not in cff:
        fail(f'CITATION.cff missing version: "{ver}"')
    readme = (ROOT / "README.md").read_text(encoding="utf-8")
    if f"version   = {{{ver}}}" not in readme:
        fail(f"README.md BibTeX missing version {{{ver}}}")
    return ver


def main() -> int:
    ver = verify_version_parity()
    profile_count, brand_count, prefix_count, codename_count = verify_catalog()
    verify_sha256sums()
    test_count = count_tests()
    verify_doc_counts(test_count, profile_count, brand_count, prefix_count, codename_count)

    print(
        f"Summary: v{ver or '?'}, {profile_count:,} profiles, {brand_count} brands, "
        f"{prefix_count + codename_count} mappings ({prefix_count} prefixes + {codename_count} codenames), "
        f"{test_count} @Test methods"
    )
    if ERRORS:
        print(f"FAILED ({len(ERRORS)} issue(s)):", file=sys.stderr)
        for err in ERRORS:
            print(f"  - {err}", file=sys.stderr)
        return 1
    print("OK: all repository consistency checks passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
