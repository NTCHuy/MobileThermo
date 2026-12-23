#!/usr/bin/env python3
"""
Compile MobileThermo's hardware/phone_profiles.json catalog from open-source
GSMArena smartphone datasets + curated 2019–2026 CSV specs.

Heuristic physics mapping (geometry/material defaults, not per-device lab calibration):
  - acousticPathLengthM (l): stereo -> clamp((height_mm - 12) / 1000, 0.115..0.175); mono -> 0.032
  - thermalRthKPerW (r): glass_titanium=3.6, metal=3.8, glass_aluminum=3.9, glass_plastic=4.3, plastic=4.6
  - thermalTauSec (t): clamp(round(700 + (weight_g - 140) * 3.0), 720..1150)
"""
import argparse
import ast
import csv
from datetime import date
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEFAULT_RAW_DIR = os.environ.get(
    "MOBILETHERMO_RAW_DATASETS",
    os.path.join(os.path.dirname(ROOT), "raw_datasets"),
)
OUT_PATH = os.path.join(ROOT, "hardware", "phone_profiles.json")

EXCLUDE_RE = re.compile(
    r"\b(tab|pad|watch|band|buds|glass|book|slate|gear|mediapad|matepad|iconia|transformer|zenpad|folio|ideatab|a7 lite|chromebook|nexus 7|nexus 9|nexus 10|pixel c|pixel tablet|mi pad|redmi pad|poco pad|galaxy view|note pro 12|note 10\.1|note 8\.0)\b",
    re.IGNORECASE,
)

RTH_BY_MATERIAL = {
    "glass_titanium": 3.6,
    "metal": 3.8,
    "glass_aluminum": 3.9,
    "glass_plastic": 4.3,
    "plastic": 4.6,
}


def unbytes(val: str) -> str:
    if not val:
        return ""
    s = val.strip()
    if (s.startswith("b'") and s.endswith("'")) or (s.startswith('b"') and s.endswith('"')):
        try:
            b = ast.literal_eval(s)
            if isinstance(b, bytes):
                return b.decode("utf-8", errors="replace").strip()
        except Exception:
            return s[2:-1].strip()
    return s


def parse_height_mm(dim_str: str):
    if not dim_str:
        return None
    s = dim_str.replace("\n", " ")
    # Prefer Unfolded dimensions for foldables
    m_unf = re.search(r"Unfolded[^0-9]*(\d+(?:\.\d+)?)\s*x\s*(\d+(?:\.\d+)?)", s, re.IGNORECASE)
    if m_unf:
        h = float(m_unf.group(1))
        if 110.0 <= h <= 195.0:
            return h
    m = re.search(r"(\d+(?:\.\d+)?)\s*x\s*(\d+(?:\.\d+)?)\s*x\s*(\d+(?:\.\d+)?)\s*mm", s, re.IGNORECASE)
    if not m:
        m = re.search(r"(\d+(?:\.\d+)?)\s*x\s*(\d+(?:\.\d+)?)", s, re.IGNORECASE)
    if not m:
        return None
    h = float(m.group(1))
    w = float(m.group(2))
    # Reject tablets where width > 105mm (unless foldable) or height outside smartphone range
    if w > 105.0 and "unfolded" not in s.lower() and "fold" not in s.lower():
        return None
    if 110.0 <= h <= 195.0:
        return h
    return None


def parse_weight_g(wt_str: str):
    if not wt_str:
        return None
    m = re.search(r"(\d+(?:\.\d+)?)\s*g\b", wt_str, re.IGNORECASE)
    if not m:
        return None
    w = float(m.group(1))
    if 85.0 <= w <= 350.0:
        return w
    return None


def classify_build(build_str: str) -> str:
    s = (build_str or "").lower()
    if not s:
        return "plastic"
    if "titanium" in s:
        return "glass_titanium"
    if "aluminum back" in s or "aluminium back" in s or "metal back" in s or "aluminum body" in s:
        return "metal"
    if "aluminum frame" in s or "aluminium frame" in s or "stainless steel" in s or "steel frame" in s:
        if "plastic back" in s:
            return "glass_plastic"
        return "glass_aluminum"
    if "glass back" in s or "ceramic" in s:
        return "glass_plastic"
    if "plastic" in s or "polymer" in s or "leather" in s:
        return "plastic"
    return "glass_plastic"


CANONICAL_BRANDS = {
    "asus": "ASUS",
    "blu": "BLU",
    "google": "Google",
    "hmd": "HMD",
    "honor": "Honor",
    "htc": "HTC",
    "huawei": "Huawei",
    "infinix": "Infinix",
    "iqoo": "iQOO",
    "lenovo": "Lenovo",
    "lg": "LG",
    "meizu": "Meizu",
    "motorola": "Motorola",
    "nokia": "Nokia",
    "nothing": "Nothing",
    "oneplus": "OnePlus",
    "oppo": "OPPO",
    "poco": "POCO",
    "realme": "Realme",
    "redmi": "Redmi",
    "samsung": "Samsung",
    "sharp": "Sharp",
    "sony": "Sony",
    "tcl": "TCL",
    "tecno": "Tecno",
    "vivo": "Vivo",
    "xiaomi": "Xiaomi",
    "zte": "ZTE",
    "zte nubia": "ZTE Nubia",
}


def canonicalize_brand(brand: str) -> str:
    b = (brand or "").strip()
    if not b:
        return b
    low = b.lower()
    if low in CANONICAL_BRANDS:
        return CANONICAL_BRANDS[low]
    if b.islower():
        return b.title()
    return b


def make_slug(brand: str, display_name: str) -> str:
    raw = display_name.lower()
    b = brand.lower()
    if not raw.startswith(b):
        raw = f"{b}_{raw}"
    # Preserve "+" variants (e.g. Galaxy S24+ vs Galaxy S24, Pro+ vs Pro) so they never collide
    raw = raw.replace("+", "_plus_")
    slug = re.sub(r"[^a-z0-9]+", "_", raw).strip("_")
    return slug[:64]


def make_short_label(brand: str, display_name: str) -> str:
    name = display_name.strip()
    # Strip leading brand name for concise HUD pill
    for prefix in (brand + " ", "Samsung ", "Xiaomi ", "Google ", "Motorola ", "OnePlus ", "Sony ", "Huawei ", "Honor ", "OPPO ", "Realme ", "Vivo ", "Nokia ", "ASUS ", "ZTE Nubia ", "Lenovo ", "Sharp ", "HTC ", "LG "):
        if name.lower().startswith(prefix.lower()) and len(name) > len(prefix) + 2:
            name = name[len(prefix):].strip()
            break
    name = re.sub(r"\bGalaxy\s+", "", name, flags=re.IGNORECASE)
    name = re.sub(r"\bRedmi\s+", "", name, flags=re.IGNORECASE)
    name = re.sub(r"\bMoto\s+", "", name, flags=re.IGNORECASE)
    name = re.sub(r"\bXperia\s+", "X", name, flags=re.IGNORECASE)
    name = re.sub(r"\s*\([^)]*\)", "", name).strip()
    label = name.upper()
    if len(label) > 12:
        label = label[:12].strip()
    return label or brand.upper()[:10]


def normalize_key(brand: str, model: str) -> str:
    full = model.strip()
    if not full.lower().startswith(brand.lower()):
        full = f"{brand} {full}"
    # Preserve "+" so Galaxy S24+ does not overwrite Galaxy S24 in catalog dict
    full = full.lower().replace("+", "plus")
    k = re.sub(r"[^a-z0-9]+", "", full)
    return k


def compute_physics(height_mm: float, stereo: bool, material: str, weight_g: float):
    if stereo:
        path_m = round(min(0.175, max(0.115, (height_mm - 12.0) / 1000.0)), 3)
    else:
        path_m = 0.032
    rth = RTH_BY_MATERIAL.get(material, 4.3)
    tau = int(round(min(1150.0, max(720.0, 700.0 + (weight_g - 140.0) * 3.0))))
    return path_m, rth, tau


def build_entry(brand: str, display_name: str, height_mm: float, stereo: bool, material: str, weight_g: float, forced_id: str = None):
    brand = canonicalize_brand(brand)
    path_m, rth, tau = compute_physics(height_mm, stereo, material, weight_g)
    pid = forced_id or make_slug(brand, display_name)
    return {
        "id": pid,
        "n": display_name.strip(),
        "s": make_short_label(brand, display_name),
        "b": brand.strip(),
        "l": path_m,
        "r": rth,
        "t": tau,
        "d": 1 if stereo else 0,
    }


def main():
    parser = argparse.ArgumentParser(description="Build hardware/phone_profiles.json from raw CSV datasets.")
    parser.add_argument("--raw-dir", default=DEFAULT_RAW_DIR, help="Directory containing source CSV datasets")
    parser.add_argument("--out", default=OUT_PATH, help="Output JSON path")
    parser.add_argument("--updated", default=date.today().isoformat(), help="ISO date stamp for catalog metadata")
    args = parser.parse_args()

    raw_dir = args.raw_dir
    out_path = args.out
    if not os.path.isdir(raw_dir):
        print(f"ERROR: Raw dataset directory not found: {raw_dir}", file=sys.stderr)
        print("Set --raw-dir or MOBILETHERMO_RAW_DATASETS to the directory containing the source CSVs.", file=sys.stderr)
        sys.exit(1)

    catalog = {}  # norm_key -> entry
    stats = {"foykes": 0, "ishumann": 0, "swarm": 0}

    # 1. Load foykes_gsmarena.csv (10,592 rows)
    foykes_path = os.path.join(raw_dir, "foykes_gsmarena.csv")
    if os.path.exists(foykes_path):
        with open(foykes_path, "r", encoding="utf-8", errors="replace") as f:
            reader = csv.DictReader(f)
            for row in reader:
                brand = unbytes(row.get("Brand", ""))
                model = unbytes(row.get("Model Name", ""))
                os_str = unbytes(row.get("OS", ""))
                dims = unbytes(row.get("Dimensions", ""))
                wt = unbytes(row.get("Weight", ""))
                build = unbytes(row.get("Build", ""))
                spk = unbytes(row.get("Loudspeaker", ""))

                if not brand or not model:
                    continue
                if "android" not in os_str.lower() and "harmonyos" not in os_str.lower():
                    continue
                if EXCLUDE_RE.search(model):
                    continue

                h = parse_height_mm(dims)
                w = parse_weight_g(wt)
                if h is None or w is None:
                    continue

                stereo = ("stereo" in spk.lower()) or ("dual speaker" in spk.lower())
                mat = classify_build(build)
                display = model if model.lower().startswith(brand.lower()) else f"{brand} {model}"
                # Keep Redmi/POCO/Galaxy clean
                if brand.lower() == "xiaomi" and (model.lower().startswith("redmi") or model.lower().startswith("poco")):
                    display = model
                elif brand.lower() == "samsung" and model.lower().startswith("galaxy"):
                    display = model
                elif brand.lower() == "google" and model.lower().startswith("pixel"):
                    display = model

                key = normalize_key(brand, display)
                catalog[key] = build_entry(brand, display, h, stereo, mat, w)
                stats["foykes"] += 1

    # 2. Load ishumann_gsmarena.csv (9,814 rows) — fill any missing models
    ish_path = os.path.join(raw_dir, "ishumann_gsmarena.csv")
    if os.path.exists(ish_path):
        with open(ish_path, "r", encoding="utf-8", errors="replace") as f:
            reader = csv.reader(f)
            header = next(reader, None)
            if header:
                idx_name = header.index("Product Name") if "Product Name" in header else 0
                idx_dim = header.index("Dimensions") if "Dimensions" in header else -1
                idx_wt = header.index("Weight") if "Weight" in header else -1
                idx_bld = header.index("Build") if "Build" in header else -1
                idx_os = header.index("OS") if "OS" in header else -1
                idx_spk = header.index("Loudspeaker") if "Loudspeaker" in header else -1
                for row in reader:
                    if len(row) <= max(idx_name, idx_dim, idx_wt, idx_os, idx_spk):
                        continue
                    full_name = row[idx_name].strip()
                    os_str = row[idx_os].strip() if idx_os >= 0 else ""
                    if not full_name or ("android" not in os_str.lower() and "harmonyos" not in os_str.lower()):
                        continue
                    if EXCLUDE_RE.search(full_name):
                        continue
                    h = parse_height_mm(row[idx_dim])
                    w = parse_weight_g(row[idx_wt])
                    if h is None or w is None:
                        continue
                    parts = full_name.split(None, 1)
                    brand = parts[0]
                    display = full_name
                    if brand.lower() == "samsung" and len(parts) > 1 and parts[1].lower().startswith("galaxy"):
                        display = parts[1]
                    elif brand.lower() == "google" and len(parts) > 1 and parts[1].lower().startswith("pixel"):
                        display = parts[1]
                    elif brand.lower() == "xiaomi" and len(parts) > 1 and (parts[1].lower().startswith("redmi") or parts[1].lower().startswith("poco")):
                        display = parts[1]

                    key = normalize_key(brand, display)
                    if key in catalog:
                        continue
                    spk = row[idx_spk] if idx_spk >= 0 else ""
                    bld = row[idx_bld] if idx_bld >= 0 else ""
                    stereo = ("stereo" in spk.lower()) or ("dual speaker" in spk.lower())
                    mat = classify_build(bld)
                    catalog[key] = build_entry(brand, display, h, stereo, mat, w)
                    stats["ishumann"] += 1

    # 3. Merge curated 2019–2026 CSV (highest priority, overrides older rows)
    swarm_path = os.path.join(raw_dir, "swarm_verified_2025.csv")
    if os.path.exists(swarm_path):
        with open(swarm_path, "r", encoding="utf-8") as f:
            reader = csv.DictReader(f)
            for row in reader:
                brand = row["brand"].strip()
                model = row["model_name"].strip()
                h = float(row["height_mm"])
                stereo = row["stereo_speakers"].strip().lower() == "true"
                mat = row["build_material"].strip()
                w = float(row["weight_g"])

                # Keep display name clean & unambiguous
                if brand in ("Huawei", "Honor", "OPPO", "Realme", "Vivo", "Sony", "Nokia", "HMD", "Tecno", "Infinix", "ASUS", "Motorola", "ZTE Nubia"):
                    if not model.lower().startswith(brand.lower()):
                        display = f"{brand} {model}"
                    else:
                        display = model
                else:
                    display = model

                canon_brand = "Xiaomi" if brand in ("Redmi", "POCO") else brand
                forced_id = "redmi_note_13" if display.lower() == "redmi note 13" else None
                key = normalize_key(canon_brand, display)
                catalog[key] = build_entry(canon_brand, display, h, stereo, mat, w, forced_id=forced_id)
                stats["swarm"] += 1

    # Canonical Redmi Note 13 default exact values
    rn13_key = normalize_key("Xiaomi", "Redmi Note 13")
    catalog[rn13_key] = {
        "id": "redmi_note_13",
        "n": "Redmi Note 13",
        "s": "NOTE 13",
        "b": "Xiaomi",
        "l": 0.150,
        "r": 4.6,
        "t": 920,
        "d": 1,
    }

    # Deduplicate IDs deterministically
    used_ids = set()
    entries = []
    # Put Redmi Note 13 first, then sort by brand & displayName
    all_vals = list(catalog.values())
    all_vals.sort(key=lambda e: (0 if e["id"] == "redmi_note_13" else 1, e["b"].lower(), e["n"].lower()))
    for e in all_vals:
        pid = e["id"]
        if pid in used_ids:
            i = 2
            while f"{pid}_{i}" in used_ids:
                i += 1
            e["id"] = f"{pid}_{i}"
        used_ids.add(e["id"])
        entries.append(e)

    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    payload = {
        "version": 1,
        "updated": args.updated,
        "count": len(entries),
        "profiles": entries,
    }
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(payload, f, separators=(",", ":"), ensure_ascii=False)

    size_kb = os.path.getsize(out_path) / 1024.0
    brands = sorted(set(e["b"] for e in entries))
    stereo_cnt = sum(1 for e in entries if e["d"] == 1)
    print(f"Built {out_path}")
    print(f"Total Android phone presets: {len(entries):,} ({size_kb:.1f} KB)")
    print(f"Brands: {len(brands)} | Stereo: {stereo_cnt:,} | Mono: {len(entries) - stereo_cnt:,}")
    print(f"Source counts: foykes={stats['foykes']:,}, ishumann_added={stats['ishumann']:,}, swarm_2025_override={stats['swarm']:,}")


if __name__ == "__main__":
    main()
