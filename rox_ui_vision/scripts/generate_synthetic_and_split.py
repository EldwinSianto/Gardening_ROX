#!/usr/bin/env python3
"""
Tahap 3 Pilar 2 (`rox_ui_v1.onnx`):
1. Bagi 214 screenshot NYATA menjadi `train` (~85%) & `val` (~15%, 100% NYATA, nol kebocoran sintetis)
   dengan stratifikasi berbasis kelas paling langka.
2. Bangun ~260 gambar augmentasi sintetis hard-case HANYA ke `train/` agar seluruh 18 kelas
   punya sebaran kuat & kebal kondisi sulit:
   - `fly_wing_popup` di berbagai map/pencahayaan/posisi jitter
   - `interact_hand` dengan berbagai label aksi ("Search", "Check", "Explore", "Dig", "Inspect", "Gather", dll.)
     vs `gardening_orb` ("Gardening") di berbagai latar map
   - `gardening_card` dengan level acak `Lv.1` .. `Lv.30` (kebal naik level!)
   - `mission_board_card` + `mission_done_check` di panel Carnival dengan variasi berita/kecerahan
   - `carnival_icon` hard-case: hue-shift balon + dot merah acak + banner berita melintas
   - `auto_fight_on`, `back_arrow_btn`, `close_x_btn` multi-gaya
3. Simpan `qa_synth_01.png` & `qa_synth_02.png` untuk inspeksi visual sebelum training.
"""

from __future__ import annotations

import collections
import random
import shutil
from pathlib import Path
import cv2
import numpy as np
from PIL import Image, ImageDraw, ImageFont

REPO_ROOT = Path(__file__).resolve().parent.parent.parent
UI_ROOT = REPO_ROOT / "rox_ui_vision"
DATASET_DIR = UI_ROOT / "dataset"
REAL_IMG_DIR = DATASET_DIR / "images" / "real"
REAL_LBL_DIR = DATASET_DIR / "labels" / "real"
TRAIN_IMG_DIR = DATASET_DIR / "images" / "train"
TRAIN_LBL_DIR = DATASET_DIR / "labels" / "train"
VAL_IMG_DIR = DATASET_DIR / "images" / "val"
VAL_LBL_DIR = DATASET_DIR / "labels" / "val"
QA_DIR = DATASET_DIR / "qa_sheets"

ARTIFACTS_ROOT = Path(r"C:\Users\user\.gemini\antigravity\brain\7c668c75-7235-4752-9f36-11da9b37fa13")
ASSETS_ICONS = REPO_ROOT / "app" / "src" / "main" / "assets" / "map_icons"

CLASS_NAMES = [
    "toolbar_toggle_open", "toolbar_toggle_closed", "carnival_icon", "panel_switch_arrow",
    "life_icon", "backpack_icon", "auto_fight_on", "auto_fight_off",
    "quest_tab_active", "quest_tab_inactive", "gardening_orb", "fly_wing_popup",
    "interact_hand", "gardening_card", "mission_board_card", "mission_done_check",
    "close_x_btn", "back_arrow_btn",
]
CLASS_COLORS = [
    (0, 220, 255), (90, 140, 255), (255, 80, 200), (80, 255, 180),
    (120, 230, 60), (255, 190, 60), (40, 255, 255), (150, 170, 190),
    (255, 255, 90), (160, 140, 120), (255, 210, 0), (120, 210, 255),
    (255, 120, 40), (255, 140, 180), (60, 180, 255), (50, 255, 70),
    (255, 60, 90), (255, 120, 220),
]
INTERACT_VERBS = ["Search", "Check", "Explore", "Gather", "Inspect", "Dig", "Open", "Collect", "Take", "Pray", "Examine"]
NEWS_TEXTS = [
    "Adventurer [Sapir] is selling Observation Card [Void] in the Auction House!",
    "Eclipse will be spawning on Prontera South Gate soon!",
    "Adventurer [Behemod] obtained Moonlight Flower Card!",
    "World Boss spawning in 5 minutes. Warriors, charge!",
]


def load_bgr(path: Path) -> np.ndarray:
    data = np.fromfile(str(path), dtype=np.uint8)
    img = cv2.imdecode(data, cv2.IMREAD_COLOR)
    if img is None:
        raise RuntimeError(f"Cannot load {path}")
    return img


def save_png(path: Path, bgr: np.ndarray) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    ok, buf = cv2.imencode(".png", bgr)
    if not ok:
        raise RuntimeError(f"Cannot encode {path}")
    buf.tofile(str(path))


def read_yolo_boxes(lbl_path: Path, w: int = 1280, h: int = 720) -> list[tuple[int, int, int, int, int]]:
    out = []
    if not lbl_path.is_file():
        return out
    for line in lbl_path.read_text(encoding="utf-8").splitlines():
        parts = line.strip().split()
        if len(parts) != 5:
            continue
        cid = int(parts[0])
        cx, cy, bw, bh = map(float, parts[1:])
        x0 = int(round((cx - bw / 2.0) * w))
        y0 = int(round((cy - bh / 2.0) * h))
        x1 = int(round((cx + bw / 2.0) * w))
        y1 = int(round((cy + bh / 2.0) * h))
        out.append((cid, max(0, x0), max(0, y0), min(w, x1), min(h, y1)))
    return out


def write_yolo_boxes(lbl_path: Path, boxes: list[tuple[int, int, int, int, int]], w: int = 1280, h: int = 720) -> None:
    lines = []
    for cid, x0, y0, x1, y1 in boxes:
        x0, y0 = max(0, x0), max(0, y0)
        x1, y1 = min(w, x1), min(h, y1)
        if x1 - x0 < 6 or y1 - y0 < 6:
            continue
        cx = ((x0 + x1) / 2.0) / w
        cy = ((y0 + y1) / 2.0) / h
        bw = (x1 - x0) / float(w)
        bh = (y1 - y0) / float(h)
        lines.append(f"{cid} {cx:.6f} {cy:.6f} {bw:.6f} {bh:.6f}")
    lbl_path.parent.mkdir(parents=True, exist_ok=True)
    lbl_path.write_text("\n".join(lines) + ("\n" if lines else ""), encoding="utf-8")


def box_iou(a: tuple[int, int, int, int], b: tuple[int, int, int, int]) -> float:
    ix0, iy0 = max(a[0], b[0]), max(a[1], b[1])
    ix1, iy1 = min(a[2], b[2]), min(a[3], b[3])
    inter = max(0, ix1 - ix0) * max(0, iy1 - iy0)
    if inter <= 0:
        return 0.0
    aa = max(1, (a[2] - a[0]) * (a[3] - a[1]))
    bb = max(1, (b[2] - b[0]) * (b[3] - b[1]))
    return inter / float(aa + bb - inter)


def remove_overlapped(boxes: list[tuple[int, int, int, int, int]], new_rect: tuple[int, int, int, int], thr: float = 0.20) -> list[tuple[int, int, int, int, int]]:
    return [b for b in boxes if box_iou((b[1], b[2], b[3], b[4]), new_rect) < thr]


def jitter_color(bgr: np.ndarray, rng: random.Random) -> np.ndarray:
    alpha = rng.uniform(0.86, 1.14)
    beta = rng.uniform(-14, 14)
    return np.clip(bgr.astype(np.float32) * alpha + beta, 0, 255).astype(np.uint8)


def load_font(size: int) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    for p in (r"C:\Windows\Fonts\segoeuib.ttf", r"C:\Windows\Fonts\arialbd.ttf", r"C:\Windows\Fonts\arial.ttf"):
        if Path(p).is_file():
            return ImageFont.truetype(p, size)
    return ImageFont.load_default()


def paste_circular_orb(
    bg: np.ndarray,
    orb_patch: np.ndarray,
    cx: int,
    cy: int,
    label_text: str,
    scale: float,
) -> tuple[int, int, int, int]:
    """Tempelkan orb tangan emas secara mulus (mask lingkaran halus) + teks label putih ber-outline."""
    oh, ow = orb_patch.shape[:2]
    nw = max(24, int(round(ow * scale)))
    nh = max(24, int(round(oh * scale)))
    resized = cv2.resize(orb_patch, (nw, nh), interpolation=cv2.INTER_AREA)

    # Mask lingkaran lembut agar latar belakang asli orb tidak kotak kaku
    yy, xx = np.ogrid[:nh, :nw]
    dist = np.sqrt(((xx - nw / 2.0) / (nw * 0.46)) ** 2 + ((yy - nh / 2.0) / (nh * 0.46)) ** 2)
    alpha = np.clip((1.05 - dist) / 0.16, 0.0, 1.0).astype(np.float32)[..., None]

    x0 = max(4, min(bg.shape[1] - nw - 4, cx - nw // 2))
    y0 = max(4, min(bg.shape[0] - nh - 28, cy - nh // 2))
    roi = bg[y0:y0 + nh, x0:x0 + nw].astype(np.float32)
    blended = roi * (1.0 - alpha) + resized.astype(np.float32) * alpha
    bg[y0:y0 + nh, x0:x0 + nw] = np.clip(blended, 0, 255).astype(np.uint8)

    # Gambar label aksi di bawah orb memakai PIL (outline gelap + teks putih)
    pil = Image.fromarray(cv2.cvtColor(bg, cv2.COLOR_BGR2RGB))
    draw = ImageDraw.Draw(pil)
    font = load_font(max(13, int(round(17 * scale))))
    bbox = draw.textbbox((0, 0), label_text, font=font)
    tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
    tx = int(x0 + nw / 2 - tw / 2)
    ty = int(y0 + nh - 2)
    for dx in (-2, -1, 0, 1, 2):
        for dy in (-2, -1, 0, 1, 2):
            if dx or dy:
                draw.text((tx + dx, ty + dy), label_text, font=font, fill=(25, 22, 20))
    draw.text((tx, ty), label_text, font=font, fill=(255, 255, 255))
    bg[:] = cv2.cvtColor(np.array(pil), cv2.COLOR_RGB2BGR)

    bx0 = max(0, min(x0, tx - 3))
    by0 = max(0, y0)
    bx1 = min(bg.shape[1], max(x0 + nw, tx + tw + 3))
    by1 = min(bg.shape[0], ty + th + 4)
    return bx0, by0, bx1, by1


def draw_red_notif_dot(bg: np.ndarray, cx: int, cy: int, radius: int = 10) -> None:
    """Gambar dot notifikasi Poring pink-merah khas ROX di pojok ikon."""
    cv2.circle(bg, (cx, cy), radius + 2, (255, 255, 255), -1, cv2.LINE_AA)
    cv2.circle(bg, (cx, cy), radius, (125, 110, 255), -1, cv2.LINE_AA)
    cv2.circle(bg, (cx, cy - radius - 2), 3, (125, 110, 255), -1, cv2.LINE_AA)


def draw_news_ticker(bg: np.ndarray, rng: random.Random) -> None:
    """Gambar banner teks berjalan semi-transparan di pita atas (seperti kasus Rachel 16:34)."""
    y0 = rng.randint(52, 128)
    y1 = y0 + 28
    x0 = rng.randint(280, 460)
    x1 = min(1240, x0 + rng.randint(520, 720))
    overlay = bg.copy()
    cv2.rectangle(overlay, (x0, y0), (x1, y1), (24, 24, 30), -1)
    cv2.addWeighted(overlay, 0.55, bg, 0.45, 0, bg)
    pil = Image.fromarray(cv2.cvtColor(bg, cv2.COLOR_BGR2RGB))
    draw = ImageDraw.Draw(pil)
    font = load_font(17)
    txt = rng.choice(NEWS_TEXTS)
    draw.text((x0 + 8, y0 + 4), txt, font=font, fill=(255, 255, 255))
    bg[:] = cv2.cvtColor(np.array(pil), cv2.COLOR_RGB2BGR)


def paste_green_check(bg: np.ndarray, check_bgr: np.ndarray, cx: int, cy: int, scale: float = 1.0) -> tuple[int, int, int, int]:
    ch, cw = check_bgr.shape[:2]
    nw, nh = max(20, int(round(cw * scale))), max(20, int(round(ch * scale)))
    res = cv2.resize(check_bgr, (nw, nh), interpolation=cv2.INTER_AREA)
    b, g, r = res[:, :, 0].astype(int), res[:, :, 1].astype(int), res[:, :, 2].astype(int)
    # Ekstrak mask centang hijau neon saja agar menyatu natural di ikon Carnival mana pun!
    mask = ((g > 140) & ((g - r) > 45) & ((g - b) > 35)).astype(np.float32)
    mask = cv2.GaussianBlur(mask, (3, 3), 0)[..., None]
    x0 = max(0, min(bg.shape[1] - nw, cx - nw // 2))
    y0 = max(0, min(bg.shape[0] - nh, cy - nh // 2))
    roi = bg[y0:y0 + nh, x0:x0 + nw].astype(np.float32)
    bg[y0:y0 + nh, x0:x0 + nw] = np.clip(roi * (1.0 - mask) + res.astype(np.float32) * mask, 0, 255).astype(np.uint8)
    return x0, y0, x0 + nw, y0 + nh


def stratified_real_split(seed: int = 42, val_ratio: float = 0.16) -> tuple[list[str], list[str]]:
    rng = random.Random(seed)
    stems = sorted(p.stem for p in REAL_IMG_DIR.glob("*.png"))
    img_classes: dict[str, list[int]] = {}
    cls_freq = collections.Counter()
    for s in stems:
        boxes = read_yolo_boxes(REAL_LBL_DIR / f"{s}.txt")
        cids = sorted(set(b[0] for b in boxes))
        img_classes[s] = cids
        for c in cids:
            cls_freq[c] += 1

    # Urutkan dari gambar dengan kelas paling langka terlebih dahulu
    by_rarest: dict[int, list[str]] = collections.defaultdict(list)
    for s in stems:
        cids = img_classes[s]
        rarest = min(cids, key=lambda c: cls_freq[c]) if cids else -1
        by_rarest[rarest].append(s)

    train_stems, val_stems = [], []
    for rarest, group in sorted(by_rarest.items(), key=lambda kv: cls_freq.get(kv[0], 9999)):
        rng.shuffle(group)
        if len(group) == 1:
            # Kelas super langka (1 frame nyata) masuk train agar model melihat aslinya; sintetis menambah variasi train
            train_stems.extend(group)
        else:
            n_val = max(1, int(round(len(group) * val_ratio)))
            n_val = min(n_val, len(group) - 1)
            val_stems.extend(group[:n_val])
            train_stems.extend(group[n_val:])

    return sorted(train_stems), sorted(val_stems)


def draw_synth_qa(items: list[tuple[str, Path, list[tuple[int, int, int, int, int]]]]) -> None:
    cols, rows = 3, 3
    per_sheet = cols * rows
    tw, th = 480, 270
    step = max(1, len(items) // 18)
    sample = items[::step][:18]
    for s_idx in range(0, len(sample), per_sheet):
        chunk = sample[s_idx:s_idx + per_sheet]
        sheet = Image.new("RGB", (cols * tw, rows * th), (20, 20, 24))
        for i, (stem, img_path, boxes) in enumerate(chunk):
            im = Image.open(img_path).convert("RGB")
            draw = ImageDraw.Draw(im)
            for cid, x0, y0, x1, y1 in boxes:
                col = CLASS_COLORS[cid % len(CLASS_COLORS)]
                draw.rectangle([x0, y0, x1, y1], outline=col, width=3)
                tag = f"{cid}:{CLASS_NAMES[cid][:12]}"
                draw.rectangle([x0, max(0, y0 - 16), min(1280, x0 + len(tag) * 7), y0], fill=col)
                draw.text((x0 + 2, max(0, y0 - 15)), tag, fill=(0, 0, 0))
            draw.rectangle([0, 0, 420, 22], fill=(0, 0, 0))
            draw.text((4, 4), f"{stem} ({len(boxes)} boxes)", fill=(255, 255, 255))
            thumb = im.resize((tw, th), Image.Resampling.BILINEAR)
            r, c = divmod(i, cols)
            sheet.paste(thumb, (c * tw, r * th))
        sheet.save(QA_DIR / f"qa_synth_{s_idx // per_sheet + 1:02d}.png")


def main() -> None:
    rng = random.Random(2026)

    for d in (TRAIN_IMG_DIR, TRAIN_LBL_DIR, VAL_IMG_DIR, VAL_LBL_DIR):
        if d.exists():
            shutil.rmtree(d)
        d.mkdir(parents=True, exist_ok=True)

    train_stems, val_stems = stratified_real_split()
    print(f"Real split: train={len(train_stems)}, val={len(val_stems)} (val is 100% REAL)")

    for s in train_stems:
        shutil.copy2(REAL_IMG_DIR / f"{s}.png", TRAIN_IMG_DIR / f"{s}.png")
        shutil.copy2(REAL_LBL_DIR / f"{s}.txt", TRAIN_LBL_DIR / f"{s}.txt")
    for s in val_stems:
        shutil.copy2(REAL_IMG_DIR / f"{s}.png", VAL_IMG_DIR / f"{s}.png")
        shutil.copy2(REAL_LBL_DIR / f"{s}.txt", VAL_LBL_DIR / f"{s}.txt")

    # Kumpulkan pool background HUD dari train_stems SAJA (zero leakage!)
    hud_train = []
    toolbar_open_train = []
    carnival_train = []
    auto_on_train = []
    back_arrow_train = []
    for s in train_stems:
        boxes = read_yolo_boxes(TRAIN_LBL_DIR / f"{s}.txt")
        cids = {b[0] for b in boxes}
        if 5 in cids and 16 not in cids and 17 not in cids:
            hud_train.append(s)
        if 2 in cids and 0 in cids:
            toolbar_open_train.append(s)
        if 14 in cids:
            carnival_train.append(s)
        if 6 in cids:
            auto_on_train.append(s)
        if 17 in cids:
            back_arrow_train.append(s)

    # Aset potong bersih dari screenshot referensi (scratch/stuck.png punya popup Use Fly Wings asli!)
    ref_fly = load_bgr(ARTIFACTS_ROOT / "scratch" / "stuck.png")
    fly_card = ref_fly[228:428, 796:950].copy()  # kartu popup Fly Wing utuh (termasuk tombol Use & X kecil)
    # Posisi relatif icon fly_wing di dalam fly_card:
    # icon fly_wing di stuck.png: (823, 262, 905, 344) -> rel (27, 34, 109, 116)

    ref_hud = load_bgr(ARTIFACTS_ROOT / "scratch" / "ui_crawl" / "hud_base.png")
    orb_circle = ref_hud[252:322, 764:834].copy()  # 70x70 lingkaran emas + tangan putih murni

    ref_life = load_bgr(ARTIFACTS_ROOT / "scratch" / "ui_crawl" / "life_open.png")
    life_boxes_base = read_yolo_boxes(REAL_LBL_DIR / "uicrawl_life_open.txt")

    check_bgr = load_bgr(ASSETS_ICONS / "mission_board_done.png")

    synth_qa = []
    synth_idx = 0

    def save_synth(tag: str, img: np.ndarray, boxes: list[tuple[int, int, int, int, int]]) -> None:
        nonlocal synth_idx
        synth_idx += 1
        stem = f"synth_{synth_idx:03d}_{tag}"
        ip = TRAIN_IMG_DIR / f"{stem}.png"
        lp = TRAIN_LBL_DIR / f"{stem}.txt"
        save_png(ip, img)
        write_yolo_boxes(lp, boxes)
        synth_qa.append((stem, ip, boxes))

    # ── A. 55x Fly Wing popup hard cases ──
    for _ in range(55):
        base_s = rng.choice(hud_train)
        img = jitter_color(load_bgr(TRAIN_IMG_DIR / f"{base_s}.png"), rng)
        boxes = read_yolo_boxes(TRAIN_LBL_DIR / f"{base_s}.txt")
        sc = rng.uniform(0.92, 1.08)
        fh, fw = fly_card.shape[:2]
        nw, nh = int(round(fw * sc)), int(round(fh * sc))
        card_r = cv2.resize(jitter_color(fly_card, rng), (nw, nh), interpolation=cv2.INTER_AREA)
        px = rng.randint(740, 920)
        py = rng.randint(200, 320)
        px = min(px, 1280 - nw - 2)
        py = min(py, 720 - nh - 2)
        img[py:py + nh, px:px + nw] = card_r
        boxes = remove_overlapped(boxes, (px, py, px + nw, py + nh), 0.15)
        fw_box = (
            11,
            px + int(round(24 * sc)),
            py + int(round(31 * sc)),
            px + int(round(106 * sc)),
            py + int(round(113 * sc)),
        )
        boxes.append(fw_box)
        if rng.random() < 0.35:
            draw_news_ticker(img, rng)
        save_synth("flywing", img, boxes)

    # ── B. 65x Interact Hand (non-Gardening) + 25x Gardening Orb hard cases ──
    for _ in range(65):
        base_s = rng.choice(hud_train)
        img = jitter_color(load_bgr(TRAIN_IMG_DIR / f"{base_s}.png"), rng)
        boxes = read_yolo_boxes(TRAIN_LBL_DIR / f"{base_s}.txt")
        # Hindari frame yang sudah punya gardening_orb di lokasi tumpang tindih
        cx = rng.randint(600, 940)
        cy = rng.randint(220, 390)
        sc = rng.uniform(0.88, 1.12)
        verb = rng.choice(INTERACT_VERBS)
        orb_j = jitter_color(orb_circle, rng)
        bx0, by0, bx1, by1 = paste_circular_orb(img, orb_j, cx, cy, verb, sc)
        boxes = remove_overlapped(boxes, (bx0, by0, bx1, by1), 0.15)
        boxes.append((12, bx0, by0, bx1, by1))
        save_synth("interact", img, boxes)

    for _ in range(25):
        base_s = rng.choice(hud_train)
        img = jitter_color(load_bgr(TRAIN_IMG_DIR / f"{base_s}.png"), rng)
        boxes = read_yolo_boxes(TRAIN_LBL_DIR / f"{base_s}.txt")
        cx = rng.randint(640, 920)
        cy = rng.randint(240, 390)
        sc = rng.uniform(0.90, 1.10)
        orb_j = jitter_color(orb_circle, rng)
        bx0, by0, bx1, by1 = paste_circular_orb(img, orb_j, cx, cy, "Gardening", sc)
        boxes = remove_overlapped(boxes, (bx0, by0, bx1, by1), 0.15)
        boxes.append((10, bx0, by0, bx1, by1))
        save_synth("gorb", img, boxes)

    # ── C. 50x Gardening Card level-invariant (Lv.1 .. Lv.30) + Ro Life variations ──
    for _ in range(50):
        img = jitter_color(ref_life.copy(), rng)
        boxes = list(life_boxes_base)
        # Timpa angka "Lv.11" pada kartu Gardening (x:505..612, y:604..640) dengan Lv.1..Lv.30 acak!
        lv = rng.randint(1, 30)
        strip_col = (145 + rng.randint(-15, 15), 100 + rng.randint(-15, 15), 135 + rng.randint(-15, 15))
        cv2.rectangle(img, (504, 604), (612, 640), strip_col, -1)
        pil = Image.fromarray(cv2.cvtColor(img, cv2.COLOR_BGR2RGB))
        draw = ImageDraw.Draw(pil)
        font = load_font(24)
        txt = f"Lv.{lv}"
        draw.text((532, 608), txt, font=font, fill=(255, 245, 180))
        img = cv2.cvtColor(np.array(pil), cv2.COLOR_RGB2BGR)
        # Random sedikit shift/zoom seluruh layar (simulasi margin layar berbeda)
        dx, dy = rng.randint(-18, 18), rng.randint(-14, 14)
        M = np.float32([[1, 0, dx], [0, 1, dy]])
        img = cv2.warpAffine(img, M, (1280, 720), borderMode=cv2.BORDER_REPLICATE)
        shifted = [(cid, x0 + dx, y0 + dy, x1 + dx, y1 + dy) for cid, x0, y0, x1, y1 in boxes]
        if rng.random() < 0.45:
            draw_news_ticker(img, rng)
        save_synth(f"gcard_lv{lv}", img, shifted)

    # ── D. 45x Carnival panel: Mission Board card + neon-green checkmarks ──
    # Koordinat pusat ikon aktivitas di dalam panel Carnival (1280x720)
    carnival_slots = [
        (648, 488),  # Mission Board
        (182, 315),  # CoC Mission
        (1058, 396), # Guild Orders
        (1018, 168), # Daily Instance
        (615, 224),  # Tavern Minigame
        (1148, 286), # Retro Vote
    ]
    for _ in range(45):
        base_s = rng.choice(carnival_train)
        img = jitter_color(load_bgr(TRAIN_IMG_DIR / f"{base_s}.png"), rng)
        boxes = read_yolo_boxes(TRAIN_LBL_DIR / f"{base_s}.txt")
        # Tambahkan 1-3 centang hijau pada slot Carnival yang belum punya centang
        n_checks = rng.randint(1, 3)
        for sx, sy in rng.sample(carnival_slots, n_checks):
            sc = rng.uniform(0.90, 1.12)
            cx = sx + rng.randint(-8, 8)
            cy = sy + rng.randint(-8, 8)
            cbox = paste_green_check(img, check_bgr, cx, cy, sc)
            if all(box_iou((b[1], b[2], b[3], b[4]), cbox) < 0.30 for b in boxes if b[0] == 15):
                boxes.append((15, cbox[0], cbox[1], cbox[2], cbox[3]))
        if rng.random() < 0.45:
            draw_news_ticker(img, rng)
        save_synth("carnival", img, boxes)

    # ── E. 45x Hard Carnival Icon + Toolbar Open (hue-shifted balloons, random pink dots, news banner) ──
    for _ in range(45):
        base_s = rng.choice(toolbar_open_train)
        img = jitter_color(load_bgr(TRAIN_IMG_DIR / f"{base_s}.png"), rng)
        boxes = read_yolo_boxes(TRAIN_LBL_DIR / f"{base_s}.txt")
        # Hue shift area ikon Carnival (simulasi animasi balon ganti warna!)
        for cid, x0, y0, x1, y1 in boxes:
            if cid == 2:
                patch = img[y0:y1, x0:x1]
                hsv = cv2.cvtColor(patch, cv2.COLOR_BGR2HSV)
                hsv[:, :, 0] = (hsv[:, :, 0].astype(int) + rng.randint(-28, 28)) % 180
                img[y0:y1, x0:x1] = cv2.cvtColor(hsv, cv2.COLOR_HSV2BGR)
                if rng.random() < 0.7:
                    draw_red_notif_dot(img, x1 - rng.randint(6, 16), y0 + rng.randint(8, 20), rng.randint(8, 12))
            elif cid == 0 and rng.random() < 0.6:
                draw_red_notif_dot(img, x1 - rng.randint(4, 12), y0 + rng.randint(6, 14), rng.randint(8, 12))
        if rng.random() < 0.75:
            draw_news_ticker(img, rng)
        save_synth("hardcarn", img, boxes)

    # ── F. 25x Auto-Fight ON + 20x Back Arrow boosts (warna & shift) ──
    for _ in range(25):
        base_s = rng.choice(auto_on_train)
        img = jitter_color(load_bgr(TRAIN_IMG_DIR / f"{base_s}.png"), rng)
        boxes = read_yolo_boxes(TRAIN_LBL_DIR / f"{base_s}.txt")
        if rng.random() < 0.5:
            draw_news_ticker(img, rng)
        save_synth("autoon", img, boxes)

    for _ in range(20):
        base_s = rng.choice(back_arrow_train)
        img = jitter_color(load_bgr(TRAIN_IMG_DIR / f"{base_s}.png"), rng)
        boxes = read_yolo_boxes(TRAIN_LBL_DIR / f"{base_s}.txt")
        dx, dy = rng.randint(-12, 12), rng.randint(-10, 10)
        M = np.float32([[1, 0, dx], [0, 1, dy]])
        img = cv2.warpAffine(img, M, (1280, 720), borderMode=cv2.BORDER_REPLICATE)
        shifted = [(cid, x0 + dx, y0 + dy, x1 + dx, y1 + dy) for cid, x0, y0, x1, y1 in boxes]
        save_synth("backarr", img, shifted)

    draw_synth_qa(synth_qa)

    # Hitung distribusi akhir train & val
    train_cnt = collections.Counter()
    val_cnt = collections.Counter()
    for p in TRAIN_LBL_DIR.glob("*.txt"):
        for b in read_yolo_boxes(p):
            train_cnt[b[0]] += 1
    for p in VAL_LBL_DIR.glob("*.txt"):
        for b in read_yolo_boxes(p):
            val_cnt[b[0]] += 1

    print(f"\nGenerated {synth_idx} synthetic hard-case images -> total train={len(list(TRAIN_IMG_DIR.glob('*.png')))}, val={len(list(VAL_IMG_DIR.glob('*.png')))}")
    print("\n=== Final Class Distribution (TRAIN vs REAL-ONLY VAL) ===")
    for cid, cname in enumerate(CLASS_NAMES):
        print(f"  {cid:2d} {cname:24s}: train={train_cnt[cid]:4d}  val(real)={val_cnt[cid]:3d}")


if __name__ == "__main__":
    main()
