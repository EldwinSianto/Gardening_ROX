"""
Pipeline training + export ONNX satu perintah untuk YOLO11n-seg (Endless Tower ROX).
  1. Split otomatis seluruh gambar berlabel di dataset/raw/ -> images/{train,val} & labels/{train,val} (85/15)
  2. Training YOLO11n-seg di GPU (RTX 5060 Ti CUDA)
  3. Export model ke ONNX (opset=17, simplify=True, imgsz=640) + benchmark CPU ONNX Runtime
  4. Opsional --deploy langsung menyalin et_seg_v1.onnx ke app/src/main/assets/et_vision/

Contoh pakai:
  et_vision\.venv\Scripts\python.exe et_vision\scripts\train_and_export.py --epochs 120 --deploy
"""
import argparse
import random
import shutil
import time
from pathlib import Path
import numpy as np
import onnxruntime as ort
import torch
from ultralytics import YOLO


def prepare_split(raw_dir: Path, dataset_dir: Path, val_ratio: float = 0.15, seed: int = 42) -> tuple[int, int]:
    labeled_pairs = []
    for img_p in sorted(raw_dir.glob("*.png")):
        lbl_p = img_p.with_suffix(".txt")
        if lbl_p.exists() and lbl_p.stat().st_size > 0:
            labeled_pairs.append((img_p, lbl_p))

    if len(labeled_pairs) < 10:
        raise RuntimeError(
            f"Baru ada {len(labeled_pairs)} gambar berlabel di {raw_dir}. "
            "Minimal labeli 30-60 gambar dulu (ideal 100+) lewat annotator.py sebelum training!"
        )

    rng = random.Random(seed)
    rng.shuffle(labeled_pairs)
    val_n = max(2, int(round(len(labeled_pairs) * val_ratio)))
    val_pairs = labeled_pairs[:val_n]
    train_pairs = labeled_pairs[val_n:]

    for split in ("train", "val"):
        for sub in ("images", "labels"):
            d = dataset_dir / sub / split
            if d.exists():
                shutil.rmtree(d)
            d.mkdir(parents=True, exist_ok=True)

    for split, pairs in (("train", train_pairs), ("val", val_pairs)):
        for img_p, lbl_p in pairs:
            shutil.copy2(img_p, dataset_dir / "images" / split / img_p.name)
            shutil.copy2(lbl_p, dataset_dir / "labels" / split / lbl_p.name)

    return len(train_pairs), len(val_pairs)


def benchmark_onnx_cpu(onnx_path: Path, imgsz: int) -> float:
    sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    inp = sess.get_inputs()[0]
    dummy = np.random.rand(1, 3, imgsz, imgsz).astype(np.float32)
    # Warmup
    sess.run(None, {inp.name: dummy})
    times = []
    for _ in range(10):
        t0 = time.perf_counter()
        sess.run(None, {inp.name: dummy})
        times.append((time.perf_counter() - t0) * 1000.0)
    return float(np.median(times))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default="et_vision")
    ap.add_argument("--base-model", default="yolo11n-seg.pt")
    ap.add_argument("--epochs", type=int, default=120)
    ap.add_argument("--imgsz", type=int, default=640)
    ap.add_argument("--batch", type=int, default=16)
    ap.add_argument("--deploy", action="store_true", help="Salin model ONNX final ke app/src/main/assets/et_vision/")
    args = ap.parse_args()

    root = Path(args.root).resolve()
    raw_dir = root / "dataset" / "raw"
    dataset_dir = root / "dataset"
    yaml_path = root / "dataset.yaml"
    models_dir = root / "models"
    models_dir.mkdir(parents=True, exist_ok=True)

    n_train, n_val = prepare_split(raw_dir, dataset_dir)
    print(f"Split dataset siap: train={n_train}, val={n_val}")

    device = 0 if torch.cuda.is_available() else "cpu"
    print(f"Training YOLO11n-seg pada device={device} (CUDA={torch.cuda.is_available()})...")
    model = YOLO(args.base_model)
    results = model.train(
        data=str(yaml_path),
        epochs=args.epochs,
        imgsz=args.imgsz,
        batch=args.batch,
        device=device,
        project=str(root / "runs"),
        name="et_seg",
        exist_ok=True,
        patience=30,
        hsv_h=0.015,
        hsv_s=0.5,
        hsv_v=0.4,
        fliplr=0.5,
        mosaic=0.8,
        workers=2,
    )

    best_pt = Path(results.save_dir) / "weights" / "best.pt"
    print(f"Best weights: {best_pt}")

    best_model = YOLO(str(best_pt))
    exported = Path(best_model.export(format="onnx", imgsz=args.imgsz, opset=17, simplify=True))
    out_onnx = models_dir / "et_seg_v1.onnx"
    shutil.copy2(exported, out_onnx)
    size_mb = out_onnx.stat().st_size / (1024 * 1024)
    med_ms = benchmark_onnx_cpu(out_onnx, args.imgsz)
    print(f"ONNX export OK -> {out_onnx} ({size_mb:.2f} MB, CPU median={med_ms:.1f} ms)")

    if args.deploy:
        assets_dir = root.parent / "app" / "src" / "main" / "assets" / "et_vision"
        assets_dir.mkdir(parents=True, exist_ok=True)
        shutil.copy2(out_onnx, assets_dir / "et_seg_v1.onnx")
        print(f"DEPLOYED -> {assets_dir / 'et_seg_v1.onnx'}")


if __name__ == "__main__":
    main()
