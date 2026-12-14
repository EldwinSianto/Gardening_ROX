#!/usr/bin/env python3
"""
Tahap 4 Pilar 2: Train `YOLO11n` (detection-only, 18 kelas UI ROX) di RTX 5060 Ti,
export ke `app/src/main/assets/rox_ui/rox_ui_v1.onnx`, verifikasi mAP pada val NYATA,
benchmark latensi ONNX CPU, dan uji smoke test pada screenshot referensi asli.
"""

from __future__ import annotations

import shutil
import statistics
import time
from pathlib import Path
import onnxruntime as ort
import numpy as np
import cv2
from ultralytics import YOLO

REPO_ROOT = Path(__file__).resolve().parent.parent.parent
UI_ROOT = REPO_ROOT / "rox_ui_vision"
DATASET_DIR = UI_ROOT / "dataset"
RUNS_DIR = UI_ROOT / "runs"
DEPLOY_ONNX = REPO_ROOT / "app" / "src" / "main" / "assets" / "rox_ui" / "rox_ui_v1.onnx"
ARTIFACTS_ROOT = Path(r"C:\Users\user\.gemini\antigravity\brain\7c668c75-7235-4752-9f36-11da9b37fa13")

CLASS_NAMES = [
    "toolbar_toggle_open",    # 0
    "toolbar_toggle_closed",  # 1
    "carnival_icon",          # 2
    "panel_switch_arrow",     # 3
    "life_icon",              # 4
    "backpack_icon",          # 5
    "auto_fight_on",          # 6
    "auto_fight_off",         # 7
    "quest_tab_active",       # 8
    "quest_tab_inactive",     # 9
    "gardening_orb",          # 10
    "fly_wing_popup",         # 11
    "interact_hand",          # 12
    "gardening_card",         # 13
    "mission_board_card",     # 14
    "mission_done_check",     # 15
    "close_x_btn",            # 16
    "back_arrow_btn",         # 17
]


def write_runtime_yaml() -> Path:
    yaml_path = DATASET_DIR / "dataset_runtime.yaml"
    abs_path = DATASET_DIR.resolve().as_posix()
    lines = [
        f"path: {abs_path}",
        "train: images/train",
        "val: images/val",
        f"nc: {len(CLASS_NAMES)}",
        "names:",
    ]
    for i, name in enumerate(CLASS_NAMES):
        lines.append(f"  {i}: {name}")
    yaml_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return yaml_path


def benchmark_onnx_cpu(onnx_path: Path, runs: int = 25) -> None:
    sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    inp = sess.get_inputs()[0]
    out = sess.get_outputs()[0]
    print(f"\nONNX tensor contract: input={inp.name} {inp.shape} ({inp.type}) -> output={out.name} {out.shape} ({out.type})")
    dummy = np.random.rand(1, 3, 640, 640).astype(np.float32)
    for _ in range(3):
        sess.run(None, {inp.name: dummy})
    times = []
    for _ in range(runs):
        t0 = time.perf_counter()
        sess.run(None, {inp.name: dummy})
        times.append((time.perf_counter() - t0) * 1000.0)
    print(
        f"ONNX CPU latency ({runs} runs): median={statistics.median(times):.1f} ms, "
        f"p90={sorted(times)[int(runs * 0.9)]:.1f} ms, min={min(times):.1f} ms, "
        f"size={onnx_path.stat().st_size / (1024 * 1024):.2f} MB"
    )


def smoke_test_real_screens(onnx_path: Path) -> None:
    model = YOLO(str(onnx_path), task="detect")
    checks = [
        ("Rachel toolbar OPEN (mb_16416)", ARTIFACTS_ROOT / "et_steps" / "mb_16416.png"),
        ("HUD toolbar CLOSED + Gardening Orb", ARTIFACTS_ROOT / "scratch" / "ui_crawl" / "hud_base.png"),
        ("Party tab active (quest_tab_inactive)", ARTIFACTS_ROOT / "scratch" / "ui_crawl" / "party_open.png"),
        ("Auto-Fight ON", ARTIFACTS_ROOT / "scratch" / "auto_on.png"),
        ("Ro Life (gardening_card Lv.11 + close_x)", ARTIFACTS_ROOT / "scratch" / "ui_crawl" / "life_open.png"),
        ("Gardening Encyc (back_arrow_btn)", ARTIFACTS_ROOT / "scratch" / "_harv_screen.png"),
        ("Carnival + green checkmarks", ARTIFACTS_ROOT / "coc_steps" / "step_14_carnival_after_1_order.png"),
        ("Fly Wing popup (stuck)", ARTIFACTS_ROOT / "scratch" / "stuck.png"),
    ]
    print("\n=== ONNX CPU Smoke Test on Real ROX Screenshots ===")
    for title, path in checks:
        if not path.is_file():
            continue
        res = model.predict(source=str(path), imgsz=640, conf=0.35, device="cpu", verbose=False)[0]
        found = []
        for box in res.boxes:
            cid = int(box.cls[0])
            conf = float(box.conf[0])
            found.append(f"{CLASS_NAMES[cid]}({conf:.2f})")
        print(f"  [{title}] -> {', '.join(found) if found else 'NONE'}")


def main() -> None:
    yaml_path = write_runtime_yaml()
    # Pastikan weight dasar ada di folder rox_ui_vision (gitignored)
    base_pt = UI_ROOT / "yolo11n.pt"
    model = YOLO(str(base_pt))

    print(f"Starting YOLO11n training on RTX 5060 Ti with {yaml_path} ...")
    results = model.train(
        data=str(yaml_path),
        epochs=100,
        imgsz=640,
        batch=16,
        device=0,
        workers=4,
        project=str(RUNS_DIR),
        name="rox_ui_v1",
        exist_ok=True,
        pretrained=True,
        optimizer="AdamW",
        lr0=0.002,
        lrf=0.01,
        patience=25,
        # KRITIS untuk UI game: JANGAN flip kiri-kanan / atas-bawah atau rotasi!
        fliplr=0.0,
        flipud=0.0,
        degrees=0.0,
        perspective=0.0,
        shear=0.0,
        mosaic=0.4,
        close_mosaic=15,
        scale=0.25,
        translate=0.10,
        hsv_h=0.025,
        hsv_s=0.40,
        hsv_v=0.35,
        verbose=True,
    )

    best_pt = RUNS_DIR / "rox_ui_v1" / "weights" / "best.pt"
    if not best_pt.is_file():
        raise FileNotFoundError(f"Training did not produce {best_pt}")

    print("\n=== Evaluating best.pt on 100% REAL Validation Set ===")
    best_model = YOLO(str(best_pt))
    metrics = best_model.val(data=str(yaml_path), imgsz=640, device=0, verbose=True)
    print(
        f"\nVAL METRICS (REAL-ONLY): mAP50={metrics.box.map50:.4f}, "
        f"mAP50-95={metrics.box.map:.4f}, P={metrics.box.mp:.4f}, R={metrics.box.mr:.4f}"
    )

    print("\n=== Exporting ONNX (opset=12, simplify=True, imgsz=640) ===")
    exported = Path(best_model.export(format="onnx", imgsz=640, opset=12, simplify=True, dynamic=False))
    DEPLOY_ONNX.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(exported, DEPLOY_ONNX)
    print(f"Deployed ONNX -> {DEPLOY_ONNX}")

    benchmark_onnx_cpu(DEPLOY_ONNX)
    smoke_test_real_screens(DEPLOY_ONNX)


if __name__ == "__main__":
    main()
