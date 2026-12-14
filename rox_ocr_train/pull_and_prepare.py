#!/usr/bin/env python3
"""
Tarik potongan teks OCR ber-confidence rendah dari emulator MuMu dan siapkan dataset
fine-tuning PaddleOCR khusus UI Ragnarok X (`assets/ocr_rox_ui/{rec.onnx, dict.txt}`).

Contoh pakai:
  # 1. Tarik crop dari device 16416 dan lihat ringkasan teks ter-rawan:
  python rox_ocr_train/pull_and_prepare.py --serial 127.0.0.1:16416

  # 2. Tarik dari semua device ADB yang terhubung:
  python rox_ocr_train/pull_and_prepare.py --all

  # 3. Setelah mengoreksi kolom label di rox_ocr_train/crops/labels_review.tsv, bangun GT PaddleOCR:
  python rox_ocr_train/pull_and_prepare.py --build-gt
"""

from __future__ import annotations

import argparse
import collections
import os
import random
import shutil
import subprocess
import sys
from pathlib import Path

DEFAULT_ADB_CANDIDATES = [
    r"C:\Program Files\Netease\MuMuPlayer\nx_device\15.0\shell\adb.exe",
    "adb",
]
REMOTE_CROP_DIR = "/sdcard/Android/data/com.roxgarden/files/rox_ocr_crops"
REPO_ROOT = Path(__file__).resolve().parent.parent
CROPS_ROOT = REPO_ROOT / "rox_ocr_train" / "crops"
REVIEW_TSV = CROPS_ROOT / "labels_review.tsv"


def resolve_adb(explicit: str | None) -> str:
    if explicit:
        return explicit
    for cand in DEFAULT_ADB_CANDIDATES:
        if os.path.isfile(cand) or shutil.which(cand):
            return cand
    return "adb"


def list_connected_serials(adb: str) -> list[str]:
    out = subprocess.check_output([adb, "devices"], text=True, encoding="utf-8", errors="replace")
    serials: list[str] = []
    for line in out.splitlines()[1:]:
        parts = line.strip().split()
        if len(parts) >= 2 and parts[1] == "device":
            serials.append(parts[0])
    return serials


def pull_from_serial(adb: str, serial: str) -> Path | None:
    safe_name = serial.replace(":", "_").replace("/", "_")
    dest_dir = CROPS_ROOT / safe_name
    dest_dir.mkdir(parents=True, exist_ok=True)

    check = subprocess.run(
        [adb, "-s", serial, "shell", f"ls {REMOTE_CROP_DIR}/crops_meta.tsv 2>/dev/null"],
        capture_output=True,
        text=True,
    )
    if "crops_meta.tsv" not in check.stdout:
        print(f"[{serial}] Belum ada crops_meta.tsv di {REMOTE_CROP_DIR}")
        return None

    res = subprocess.run(
        [adb, "-s", serial, "pull", f"{REMOTE_CROP_DIR}/.", str(dest_dir)],
        capture_output=True,
        text=True,
    )
    if res.returncode != 0:
        print(f"[{serial}] adb pull gagal: {res.stderr.strip()}", file=sys.stderr)
        return None
    print(f"[{serial}] Tarik selesai -> {dest_dir}")
    return dest_dir


def load_existing_reviews() -> dict[str, str]:
    existing: dict[str, str] = {}
    if not REVIEW_TSV.is_file():
        return existing
    for line in REVIEW_TSV.read_text(encoding="utf-8", errors="replace").splitlines():
        if not line.strip() or line.startswith("rel_path\t"):
            continue
        parts = line.split("\t")
        if len(parts) >= 2:
            existing[parts[0]] = parts[1]
    return existing


def merge_and_summarize() -> None:
    CROPS_ROOT.mkdir(parents=True, exist_ok=True)
    existing_labels = load_existing_reviews()

    rows: list[tuple[str, str, float, str, str]] = []
    seen_rel: set[str] = set()
    for meta_path in sorted(CROPS_ROOT.glob("*/crops_meta.tsv")):
        dev_folder = meta_path.parent.name
        for line in meta_path.read_text(encoding="utf-8", errors="replace").splitlines():
            parts = line.split("\t")
            if len(parts) < 5:
                continue
            fname, pred, score_s, tag, ts = parts[:5]
            img_path = meta_path.parent / fname
            if not img_path.is_file():
                continue
            rel = f"{dev_folder}/{fname}"
            if rel in seen_rel:
                continue
            seen_rel.add(rel)
            try:
                score = float(score_s)
            except ValueError:
                score = 0.0
            rows.append((rel, pred, score, tag, ts))

    rows.sort(key=lambda r: r[2])
    by_tag = collections.Counter(r[3] for r in rows)
    print(f"\nTotal potongan unik terkumpul: {len(rows)}")
    if by_tag:
        print("Distribusi per ROI/tag:")
        for tag, cnt in by_tag.most_common():
            print(f"  - {tag}: {cnt}")

    if rows:
        print("\nTop 20 skor terendah (kandidat prioritas fine-tuning):")
        for rel, pred, score, tag, _ in rows[:20]:
            print(f"  [{score:.3f}] ({tag}) {pred!r}  <- {rel}")

    with REVIEW_TSV.open("w", encoding="utf-8", newline="\n") as f:
        f.write("rel_path\tcorrected_label\tpredicted_text\tscore\tcontext_tag\n")
        for rel, pred, score, tag, _ in rows:
            corrected = existing_labels.get(rel, pred)
            f.write(f"{rel}\t{corrected}\t{pred}\t{score:.3f}\t{tag}\n")
    print(f"\nFile review ditulis: {REVIEW_TSV}")


def build_paddle_gt(val_ratio: float = 0.15, seed: int = 42) -> None:
    if not REVIEW_TSV.is_file():
        print(f"File {REVIEW_TSV} belum ada. Jalankan pull terlebih dahulu.", file=sys.stderr)
        sys.exit(1)

    samples: list[tuple[str, str, str]] = []
    for line in REVIEW_TSV.read_text(encoding="utf-8", errors="replace").splitlines():
        if not line.strip() or line.startswith("rel_path\t"):
            continue
        parts = line.split("\t")
        if len(parts) < 5:
            continue
        rel, label, _, _, tag = parts[:5]
        label = label.strip()
        if not label or label.upper() == "SKIP":
            continue
        if (CROPS_ROOT / rel).is_file():
            samples.append((rel, label, tag))

    if len(samples) < 10:
        print(f"Sampel valid baru {len(samples)} (< 10); kumpulkan lebih banyak crop dulu.")
        sys.exit(1)

    rng = random.Random(seed)
    by_tag: dict[str, list[tuple[str, str]]] = collections.defaultdict(list)
    for rel, label, tag in samples:
        by_tag[tag].append((rel, label))

    train, val = [], []
    for tag, items in by_tag.items():
        rng.shuffle(items)
        n_val = max(1, int(round(len(items) * val_ratio))) if len(items) >= 4 else 0
        val.extend(items[:n_val])
        train.extend(items[n_val:])

    rng.shuffle(train)
    rng.shuffle(val)

    (CROPS_ROOT / "rec_gt_train.txt").write_text(
        "".join(f"{p}\t{l}\n" for p, l in train), encoding="utf-8"
    )
    (CROPS_ROOT / "rec_gt_val.txt").write_text(
        "".join(f"{p}\t{l}\n" for p, l in val), encoding="utf-8"
    )
    print(f"Dataset PaddleOCR siap: train={len(train)}, val={len(val)} di {CROPS_ROOT}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Pull & prepare low-confidence ROX UI OCR crops")
    parser.add_argument("--adb", default=None, help="Path adb.exe (otomatis cari MuMu adb)")
    parser.add_argument("--serial", default="127.0.0.1:16416", help="ADB device serial")
    parser.add_argument("--all", action="store_true", help="Tarik dari seluruh device ADB aktif")
    parser.add_argument("--build-gt", action="store_true", help="Bangun rec_gt_train/val.txt dari labels_review.tsv")
    args = parser.parse_args()

    if args.build_gt:
        build_paddle_gt()
        return

    adb = resolve_adb(args.adb)
    serials = list_connected_serials(adb) if args.all else [args.serial]
    if not serials:
        print("Tidak ada emulator ADB yang terhubung.")
        return

    for s in serials:
        pull_from_serial(adb, s)
    merge_and_summarize()


if __name__ == "__main__":
    main()
