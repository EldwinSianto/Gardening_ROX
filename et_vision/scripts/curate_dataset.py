"""
Kurasi & deduplikasi screenshot Endless Tower dari et_steps/ ke et_vision/dataset/raw/.
Memfilter frame yang terlalu mirip (MSE < threshold pada thumbnail 64x36) agar dataset
padat, variatif, dan tidak membuang waktu pelabelan.
"""
import argparse
import shutil
from pathlib import Path
import cv2
import numpy as np


def thumb(img_path: Path) -> np.ndarray | None:
    img = cv2.imread(str(img_path))
    if img is None:
        return None
    if img.shape[1] != 1280 or img.shape[0] != 720:
        img = cv2.resize(img, (1280, 720))
    return cv2.resize(img, (64, 36), interpolation=cv2.INTER_AREA).astype(np.float32)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", required=True, help="Folder sumber screenshot PNG")
    ap.add_argument("--dst", default="et_vision/dataset/raw", help="Folder tujuan raw")
    ap.add_argument("--mse-threshold", type=float, default=95.0, help="Batas MSE minimum agar frame dianggap unik")
    args = ap.parse_args()

    src = Path(args.src)
    dst = Path(args.dst)
    dst.mkdir(parents=True, exist_ok=True)

    files = sorted(src.glob("*.png"))
    kept_thumbs: list[np.ndarray] = []
    kept = 0
    skipped = 0

    for f in files:
        t = thumb(f)
        if t is None:
            skipped += 1
            continue
        is_dup = any(float(np.mean((t - kt) ** 2)) < args.mse_threshold for kt in kept_thumbs)
        if is_dup:
            skipped += 1
            continue
        kept_thumbs.append(t)
        out_name = f"et_{kept:04d}_{f.stem}.png"
        shutil.copy2(f, dst / out_name)
        kept += 1

    print(f"CURATE_DONE total={len(files)} kept={kept} skipped_dup={skipped} dst={dst.resolve()}")


if __name__ == "__main__":
    main()
