"""
Rekam frame live dari MuMu (127.0.0.1:16384) otomatis ke et_vision/dataset/raw/
sambil kamu bermain Endless Tower (auto-skip frame yang terlalu mirip dengan frame sebelumnya).

Contoh pakai:
  et_vision\.venv\Scripts\python.exe et_vision\scripts\capture_et_frames.py --interval 2.0 --count 150
"""
import argparse
import subprocess
import time
from pathlib import Path
import cv2
import numpy as np

DEFAULT_ADB = r"C:\Program Files\Netease\MuMuPlayer\nx_device\15.0\shell\adb.exe"


def capture_frame(adb: str, serial: str, tmp_local: Path) -> np.ndarray | None:
    subprocess.run([adb, "-s", serial, "shell", "screencap", "-p", "/sdcard/tmp_cap_et.png"], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    subprocess.run([adb, "-s", serial, "pull", "/sdcard/tmp_cap_et.png", str(tmp_local)], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if not tmp_local.exists():
        return None
    img = cv2.imread(str(tmp_local))
    return img


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--adb", default=DEFAULT_ADB)
    ap.add_argument("--serial", default="127.0.0.1:16384")
    ap.add_argument("--out", default="et_vision/dataset/raw")
    ap.add_argument("--interval", type=float, default=2.0)
    ap.add_argument("--count", type=int, default=150)
    ap.add_argument("--mse-threshold", type=float, default=110.0)
    args = ap.parse_args()

    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    tmp_local = out_dir / ".tmp_live.png"

    subprocess.run([args.adb, "connect", args.serial], check=False, stdout=subprocess.DEVNULL)
    last_thumb: np.ndarray | None = None
    saved = 0
    ts_prefix = time.strftime("%Y%m%d_%H%M%S")

    print(f"Mulai rekam hingga {args.count} frame unik dari {args.serial} ke {out_dir} (Ctrl+C untuk berhenti)...")
    try:
        while saved < args.count:
            img = capture_frame(args.adb, args.serial, tmp_local)
            if img is not None:
                if img.shape[1] != 1280 or img.shape[0] != 720:
                    img = cv2.resize(img, (1280, 720))
                t = cv2.resize(img, (64, 36)).astype(np.float32)
                if last_thumb is None or float(np.mean((t - last_thumb) ** 2)) >= args.mse_threshold:
                    fname = out_dir / f"live_{ts_prefix}_{saved:04d}.png"
                    cv2.imwrite(str(fname), img)
                    last_thumb = t
                    saved += 1
                    print(f"[{saved}/{args.count}] disimpan -> {fname.name}")
            time.sleep(args.interval)
    except KeyboardInterrupt:
        print("\nRekaman dihentikan oleh user.")
    finally:
        if tmp_local.exists():
            tmp_local.unlink(missing_ok=True)
        subprocess.run([args.adb, "-s", args.serial, "shell", "rm", "-f", "/sdcard/tmp_cap_et.png"], check=False)
    print(f"Selesai: {saved} frame baru tersimpan di {out_dir}")


if __name__ == "__main__":
    main()
