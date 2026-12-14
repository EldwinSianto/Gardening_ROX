#!/usr/bin/env python3
"""
Tahap 1 & 2 Pilar 2 (`rox_ui_v1.onnx`):
1. Kurasi & deduplikasi screenshot nyata 1280x720 dari arsip sesi ROX (ui_crawl, coc_steps, scratch, et_steps).
2. Auto-label 18 kelas UI universal memakai Multi-Prototype ZNCC (`cv2.TM_CCOEFF_NORMED`)
   + verifikasi warna/luminance + NMS ketat.
3. Simpan dataset YOLO detection (`rox_ui_vision/dataset/images/real`, `labels/real`)
   dan bangun contact sheet QA visual (`rox_ui_vision/dataset/qa_sheets/`) untuk audit manual.
"""

from __future__ import annotations

import collections
import json
import os
import shutil
from pathlib import Path
import cv2
import numpy as np
from PIL import Image, ImageDraw

REPO_ROOT = Path(__file__).resolve().parent.parent.parent
UI_ROOT = REPO_ROOT / "rox_ui_vision"
DATASET_DIR = UI_ROOT / "dataset"
REAL_IMG_DIR = DATASET_DIR / "images" / "real"
REAL_LBL_DIR = DATASET_DIR / "labels" / "real"
QA_DIR = DATASET_DIR / "qa_sheets"
PROTO_DIR = DATASET_DIR / "prototypes"

ARTIFACTS_ROOT = Path(r"C:\Users\user\.gemini\antigravity\brain\7c668c75-7235-4752-9f36-11da9b37fa13")
ASSETS_ICONS = REPO_ROOT / "app" / "src" / "main" / "assets" / "map_icons"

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

CLASS_COLORS = [
    (0, 220, 255), (90, 140, 255), (255, 80, 200), (80, 255, 180),
    (120, 230, 60), (255, 190, 60), (40, 255, 255), (150, 170, 190),
    (255, 255, 90), (160, 140, 120), (255, 210, 0), (120, 210, 255),
    (255, 120, 40), (255, 140, 180), (60, 180, 255), (50, 255, 70),
    (255, 60, 90), (255, 120, 220),
]


def load_bgr(path: Path) -> np.ndarray:
    data = np.fromfile(str(path), dtype=np.uint8)
    img = cv2.imdecode(data, cv2.IMREAD_COLOR)
    if img is None:
        raise RuntimeError(f"Failed to read image: {path}")
    return img


def save_png(path: Path, bgr: np.ndarray) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    ok, buf = cv2.imencode(".png", bgr)
    if not ok:
        raise RuntimeError(f"Failed to encode {path}")
    buf.tofile(str(path))


def img_signature(bgr: np.ndarray) -> np.ndarray:
    small = cv2.resize(bgr, (32, 18), interpolation=cv2.INTER_AREA)
    return small.astype(np.float32)


def curate_sources() -> list[tuple[str, Path]]:
    """Kumpulkan & deduplikasi screenshot nyata 1280x720 dari seluruh folder arsip."""
    pools: list[tuple[str, Path, float]] = []

    ui_crawl = ARTIFACTS_ROOT / "scratch" / "ui_crawl"
    if ui_crawl.is_dir():
        for p in sorted(ui_crawl.glob("*.png")):
            # Keep every _open, top_bar, hud_base, gardening_back, world_map_back, and distinct _after_back
            pools.append(("uicrawl", p, 4.5 if "_after_back" in p.name else 1.0))

    coc_dir = ARTIFACTS_ROOT / "coc_steps"
    if coc_dir.is_dir():
        for p in sorted(coc_dir.glob("*.png")):
            pools.append(("coc", p, 2.5))

    scratch = ARTIFACTS_ROOT / "scratch"
    if scratch.is_dir():
        for p in sorted(scratch.glob("*.png")):
            if p.name.startswith("_ocr") or p.name.startswith("f25_zoom") or "crop" in p.name:
                continue
            pools.append(("scratch", p, 4.5))

    et_dir = ARTIFACTS_ROOT / "et_steps"
    if et_dir.is_dir():
        # Prioritaskan screenshot HUD / modal / store / map / debug non-repetitif
        priority_kw = ("mb_", "dbg_", "p1_check", "floor10", "floor20", "floor21", "shop", "store", "map", "sundries", "climb_1", "climb_14", "bless", "death", "buykey")
        et_files = sorted(et_dir.glob("*.png"))
        for p in et_files:
            if any(k in p.name.lower() for k in priority_kw):
                pools.append(("et", p, 5.0))
        # Tambah sampel beragam dari sisanya (ambil tiap ke-4 dengan dedup agak ketat)
        for p in et_files[::4]:
            pools.append(("et", p, 8.0))

    selected: list[tuple[str, Path]] = []
    seen_sigs: list[np.ndarray] = []
    seen_paths: set[Path] = set()

    for prefix, path, min_diff in pools:
        if path in seen_paths:
            continue
        seen_paths.add(path)
        try:
            bgr = load_bgr(path)
        except Exception:
            continue
        if bgr.shape[0] != 720 or bgr.shape[1] != 1280:
            continue
        sig = img_signature(bgr)
        if any(float(np.mean(np.abs(sig - s))) < min_diff for s in seen_sigs):
            continue
        seen_sigs.append(sig)
        selected.append((f"{prefix}_{path.stem}", path))

    return selected


def build_prototypes() -> dict[str, list[tuple[np.ndarray, tuple[int, int, int, int]]]]:
    """
    Ekstrak prototipe piksel eksak dari screenshot referensi terverifikasi + assets/map_icons/.
    Setiap entri: (template_bgr, (pad_l, pad_t, pad_r, pad_b)) untuk memperluas kotak jika prototipe hanya inti.
    """
    ui_crawl = ARTIFACTS_ROOT / "scratch" / "ui_crawl"
    scratch = ARTIFACTS_ROOT / "scratch"
    et_steps = ARTIFACTS_ROOT / "et_steps"

    ref_auto_on = load_bgr(scratch / "auto_on.png")
    ref_auto_off = load_bgr(scratch / "auto_off.png")
    ref_hud = load_bgr(ui_crawl / "hud_base.png")
    ref_party = load_bgr(ui_crawl / "party_open.png")
    ref_life = load_bgr(ui_crawl / "life_open.png")
    ref_carnival = load_bgr(ui_crawl / "carnival_open.png")
    ref_harv = load_bgr(scratch / "_harv_screen.png")
    ref_mb = load_bgr(et_steps / "mb_16416.png")
    ref_exch = load_bgr(ui_crawl / "exchange_center_open.png")
    ref_settings = load_bgr(ui_crawl / "settings_open.png")
    ref_backpack = load_bgr(ui_crawl / "backpack_open.png")
    ref_minimap = load_bgr(ui_crawl / "minimap_open.png")
    ref_shadow = load_bgr(ui_crawl / "shadow_equipment_open.png")
    ref_fly = load_bgr(scratch / "stuck.png")

    def crop(img: np.ndarray, x0: int, y0: int, x1: int, y1: int) -> np.ndarray:
        return img[y0:y1, x0:x1].copy()

    protos: dict[str, list[tuple[np.ndarray, tuple[int, int, int, int]]]] = {
        # Poring biru kanan-atas: inti poring (tanpa pojok kanan-atas yg sering tertutup dot merah)
        "toolbar_toggle_open": [
            (crop(ref_auto_on, 1016, 18, 1068, 70), (4, 6, 6, 4)),
            (crop(ref_mb, 1016, 18, 1068, 70), (4, 6, 6, 4)),
        ],
        "toolbar_toggle_closed": [
            (crop(ref_hud, 1016, 18, 1068, 70), (4, 6, 6, 4)),
            (crop(ref_party, 1016, 18, 1068, 70), (4, 6, 6, 4)),
        ],
        # Ikon Carnival: crop inti badan kucing ungu + banner CARNIVAL (abaikan dot merah pojok kanan-atas)
        "carnival_icon": [
            (crop(ref_auto_on, 860, 16, 922, 66), (4, 4, 12, 16)),
            (crop(ref_mb, 860, 16, 922, 66), (4, 4, 12, 16)),
            (load_bgr(ASSETS_ICONS / "carnival.png"), (2, 2, 2, 14)),
        ],
        # Panah tukar Menu <-> Skill sebelah Backpack
        "panel_switch_arrow": [
            (crop(ref_auto_on, 1208, 240, 1260, 290), (3, 3, 3, 3)),
            (crop(ref_hud, 1208, 240, 1260, 290), (3, 3, 3, 3)),
        ],
        # Ikon Life di panel kanan
        "life_icon": [
            (crop(ref_hud, 902, 448, 968, 514), (6, 4, 6, 6)),
            (crop(ref_mb, 902, 448, 968, 514), (6, 4, 6, 6)),
        ],
        # Ikon Backpack kanan
        "backpack_icon": [
            (crop(ref_hud, 1110, 232, 1178, 300), (4, 4, 4, 6)),
            (crop(ref_auto_on, 1110, 232, 1178, 300), (4, 4, 4, 6)),
        ],
        # Auto-Fight ON vs OFF (pedang silang + label auto)
        "auto_fight_on": [
            (crop(ref_auto_on, 796, 520, 846, 572), (3, 3, 3, 4)),
        ],
        "auto_fight_off": [
            (crop(ref_auto_off, 796, 520, 846, 572), (3, 3, 3, 4)),
            (crop(ref_hud, 796, 520, 846, 572), (3, 3, 3, 4)),
        ],
        # Tab vertikal Quest aktif vs non-aktif (Party sedang aktif)
        "quest_tab_active": [
            (crop(ref_hud, 8, 198, 44, 296), (2, 2, 2, 2)),
            (crop(ref_auto_on, 8, 198, 44, 296), (2, 2, 2, 2)),
        ],
        "quest_tab_inactive": [
            (crop(ref_party, 8, 198, 44, 296), (2, 2, 2, 2)),
        ],
        # Orb panen Gardening (lingkaran tangan emas + label Gardening)
        "gardening_orb": [
            (crop(ref_hud, 764, 252, 834, 322), (4, 4, 4, 16)),
            (load_bgr(ASSETS_ICONS / "gardening_orb.png"), (2, 2, 2, 14)),
        ],
        # Fly Wing popup icon (baik dari template maupun frame asli scratch/stuck.png)
        "fly_wing_popup": [
            (load_bgr(ASSETS_ICONS / "fly_wing.png"), (4, 4, 4, 4)),
            (crop(ref_fly, 826, 265, 904, 343), (4, 4, 4, 4)),
        ],
        # Interact Hand icon (non-Gardening mission button)
        "interact_hand": [
            (load_bgr(ASSETS_ICONS / "interact_hand.png"), (16, 16, 16, 16)),
        ],
        # Kartu Gardening di Ro Life (bagian atas-tengah tanpa tulisan Lv.11 supaya kebal semua level!)
        "gardening_card": [
            (crop(ref_life, 384, 434, 610, 588), (8, 10, 12, 54)),
        ],
        # Kartu Mission Board di dalam panel Carnival
        "mission_board_card": [
            (crop(ref_carnival, 608, 412, 686, 488), (12, 10, 12, 42)),
            (load_bgr(ASSETS_ICONS / "mission_board.png"), (12, 10, 12, 42)),
        ],
        # Centang hijau selesai di dalam panel Carnival
        "mission_done_check": [
            (load_bgr(ASSETS_ICONS / "mission_board_done.png"), (2, 2, 2, 2)),
        ],
        # Semua gaya tombol X tutup panel di ROX
        "close_x_btn": [
            (crop(ref_life, 1148, 36, 1248, 116), (6, 6, 8, 6)),        # pink winged X (Ro Life / Carnival)
            (crop(ref_carnival, 1164, 18, 1262, 100), (4, 4, 4, 4)),   # pink winged X (Carnival top-right)
            (crop(ref_settings, 1146, 22, 1204, 82), (4, 4, 4, 4)),    # pink droplet X (Settings / Blessing)
            (crop(ref_minimap, 1214, 56, 1268, 110), (4, 4, 4, 4)),    # pink droplet X (Region Map)
            (crop(ref_exch, 1138, 12, 1208, 82), (4, 4, 4, 4)),        # round lavender/gray X (Exchange)
            (crop(ref_backpack, 1208, 18, 1264, 74), (4, 4, 4, 4)),    # round white/gray X (Backpack)
            (crop(ref_shadow, 1188, 14, 1244, 70), (4, 4, 4, 4)),      # gold/brown circle X (Shadow Equipment)
        ],
        # Panah pink bersayap kembali (Gardening Encyclopedia / sub-panel Life)
        # Crop hanya inti simbol panah melengkung putih di dalam Poring pink agar tidak tertukar dengan X bersayap!
        "back_arrow_btn": [
            (crop(ref_harv, 1172, 58, 1232, 108), (30, 24, 30, 20)),
        ],
    }

    # Simpan prototipe ke disk untuk synthetic generator!
    PROTO_DIR.mkdir(parents=True, exist_ok=True)
    for cname, plist in protos.items():
        for idx, (tpl, _) in enumerate(plist):
            save_png(PROTO_DIR / f"{cname}_{idx}.png", tpl)
    return protos


def match_best(
    img: np.ndarray,
    protos: list[tuple[np.ndarray, tuple[int, int, int, int]]],
    roi: tuple[int, int, int, int],
    min_score: float,
) -> tuple[float, tuple[int, int, int, int]] | None:
    x0, y0, x1, y1 = roi
    sub = img[y0:y1, x0:x1]
    sh, sw = sub.shape[:2]
    best_score = -1.0
    best_box = None
    for tpl, (pl, pt, pr, pb) in protos:
        th, tw = tpl.shape[:2]
        if sh < th or sw < tw:
            continue
        res = cv2.matchTemplate(sub, tpl, cv2.TM_CCOEFF_NORMED)
        _, max_val, _, max_loc = cv2.minMaxLoc(res)
        if max_val > best_score:
            best_score = float(max_val)
            bx0 = max(0, x0 + max_loc[0] - pl)
            by0 = max(0, y0 + max_loc[1] - pt)
            bx1 = min(img.shape[1], x0 + max_loc[0] + tw + pr)
            by1 = min(img.shape[0], y0 + max_loc[1] + th + pb)
            best_box = (bx0, by0, bx1, by1)
    if best_box is not None and best_score >= min_score:
        return best_score, best_box
    return None


def match_all_nms(
    img: np.ndarray,
    protos: list[tuple[np.ndarray, tuple[int, int, int, int]]],
    roi: tuple[int, int, int, int],
    min_score: float,
    iou_thresh: float = 0.25,
) -> list[tuple[float, tuple[int, int, int, int]]]:
    x0, y0, x1, y1 = roi
    sub = img[y0:y1, x0:x1]
    sh, sw = sub.shape[:2]
    cands: list[tuple[float, tuple[int, int, int, int]]] = []
    for tpl, (pl, pt, pr, pb) in protos:
        th, tw = tpl.shape[:2]
        if sh < th or sw < tw:
            continue
        res = cv2.matchTemplate(sub, tpl, cv2.TM_CCOEFF_NORMED)
        ys, xs = np.where(res >= min_score)
        for y, x in zip(ys, xs):
            s = float(res[y, x])
            bx0 = max(0, x0 + int(x) - pl)
            by0 = max(0, y0 + int(y) - pt)
            bx1 = min(img.shape[1], x0 + int(x) + tw + pr)
            by1 = min(img.shape[0], y0 + int(y) + th + pb)
            cands.append((s, (bx0, by0, bx1, by1)))
    cands.sort(key=lambda t: t[0], reverse=True)
    kept: list[tuple[float, tuple[int, int, int, int]]] = []
    for s, box in cands:
        if all(box_iou(box, kb) < iou_thresh for _, kb in kept):
            kept.append((s, box))
    return kept


def box_iou(a: tuple[int, int, int, int], b: tuple[int, int, int, int]) -> float:
    ix0 = max(a[0], b[0])
    iy0 = max(a[1], b[1])
    ix1 = min(a[2], b[2])
    iy1 = min(a[3], b[3])
    inter = max(0, ix1 - ix0) * max(0, iy1 - iy0)
    if inter <= 0:
        return 0.0
    area_a = max(1, (a[2] - a[0]) * (a[3] - a[1]))
    area_b = max(1, (b[2] - b[0]) * (b[3] - b[1]))
    return inter / float(area_a + area_b - inter)


def auto_label_image(
    img: np.ndarray,
    protos: dict[str, list[tuple[np.ndarray, tuple[int, int, int, int]]]],
) -> list[tuple[int, tuple[int, int, int, int], float]]:
    """Return list of (cls_id, (x0, y0, x1, y1), score)."""
    dets: list[tuple[int, tuple[int, int, int, int], float]] = []

    # 1. Cek panel full-screen (Carnival / Ro Life / Gardening Encyclopedia) dulu
    m_card = match_best(img, protos["mission_board_card"], (520, 350, 760, 580), 0.72)
    is_carnival_panel = m_card is not None
    if m_card:
        dets.append((14, m_card[1], m_card[0]))
        # Cari semua centang hijau selesai di dalam panel Carnival (neon green ketat, anti rumput!)
        checks = match_all_nms(img, protos["mission_done_check"], (80, 90, 1200, 560), 0.74)
        for cs, cbox in checks:
            patch = img[cbox[1]:cbox[3], cbox[0]:cbox[2]]
            b, g, r = patch[:, :, 0].astype(int), patch[:, :, 1].astype(int), patch[:, :, 2].astype(int)
            neon_green_px = int(np.sum((g > 180) & ((g - r) > 75) & ((g - b) > 75)))
            if neon_green_px >= 40:
                dets.append((15, cbox, cs))

    m_gcard = match_best(img, protos["gardening_card"], (320, 380, 680, 680), 0.76)
    if m_gcard:
        dets.append((13, m_gcard[1], m_gcard[0]))

    # 2. Back arrow bersayap kanan-atas (Gardening Encyclopedia / sub-panel Life)
    # Bedakan ketat dengan pink winged X (life_open / carnival_open) memakai skor inner symbol!
    m_back = match_best(img, protos["back_arrow_btn"], (1090, 0, 1280, 190), 0.84)
    m_wing_x = match_best(img, protos["close_x_btn"][:2], (1090, 0, 1280, 190), 0.78)
    if m_back and m_wing_x and m_wing_x[0] >= m_back[0] - 0.04:
        m_back = None
    if m_back:
        dets.append((17, m_back[1], m_back[0]))

    # 3. Close X button (semua gaya, di separuh kanan atas / sudut modal)
    # Cek Fly Wing popup DULU karena popup mini Fly Wing punya tombol X kecil sendiri
    # namun tidak menutup layar HUD di belakangnya!
    m_fw = match_best(img, protos["fly_wing_popup"], (760, 210, 960, 410), 0.76)
    if m_fw:
        dets.append((11, m_fw[1], m_fw[0]))

    x_hits = match_all_nms(img, protos["close_x_btn"], (700, 0, 1280, 330), 0.80)
    has_blocking_close_x = False
    for xs, xbox in x_hits:
        if m_back and box_iou(xbox, m_back[1]) > 0.20:
            continue
        dets.append((16, xbox, xs))
        # X kecil di dekat popup Fly Wing bukan modal penuh yang menggelapkan HUD
        if not (m_fw and abs(xbox[0] - m_fw[1][2]) < 90 and abs(xbox[1] - m_fw[1][1]) < 90):
            has_blocking_close_x = True

    # PENTING: jika layar sedang menampilkan panel/modal penuh (ada close_x, back_arrow, Ro Life, atau Carnival),
    # JANGAN beri label pada ikon HUD redup yang terlihat di balik overlay gelap modal!
    if is_carnival_panel or m_gcard is not None or m_back is not None or has_blocking_close_x:
        return dets

    # 4. Carnival icon di toolbar atas
    m_carn = match_best(img, protos["carnival_icon"], (780, 0, 990, 115), 0.66)
    if m_carn:
        dets.append((2, m_carn[1], m_carn[0]))

    # 5. Toolbar toggle (open vs closed) — Poring biru di (1012..1074, 12..74)
    m_to = match_best(img, protos["toolbar_toggle_open"], (995, 0, 1095, 95), 0.68)
    m_tc = match_best(img, protos["toolbar_toggle_closed"], (995, 0, 1095, 95), 0.68)
    if m_to or m_tc:
        # Jika Carnival icon terlihat, pasti toolbar OPEN; jika tidak, bandingkan ZNCC + corner badge
        if m_carn is not None:
            box = m_to[1] if m_to else m_tc[1]
            sc = m_to[0] if m_to else m_tc[0]
            dets.append((0, box, sc))
        else:
            s_open = m_to[0] if m_to else -1.0
            s_closed = m_tc[0] if m_tc else -1.0
            if s_open > s_closed + 0.03:
                dets.append((0, m_to[1], s_open))
            elif m_tc is not None:
                dets.append((1, m_tc[1], s_closed))
            else:
                dets.append((0, m_to[1], s_open))

    # 6. Backpack & Panel Switch Arrow & Life icon
    m_bp = match_best(img, protos["backpack_icon"], (1070, 200, 1215, 340), 0.72)
    if m_bp:
        dets.append((5, m_bp[1], m_bp[0]))

    m_arr = match_best(img, protos["panel_switch_arrow"], (1180, 210, 1280, 320), 0.72)
    if m_arr:
        dets.append((3, m_arr[1], m_arr[0]))

    m_life = match_best(img, protos["life_icon"], (865, 415, 1005, 550), 0.70)
    if m_life:
        dets.append((4, m_life[1], m_life[0]))

    # 7. Auto-Fight ON vs OFF (792..850, 518..576)
    m_aon = match_best(img, protos["auto_fight_on"], (765, 495, 880, 600), 0.68)
    m_aoff = match_best(img, protos["auto_fight_off"], (765, 495, 880, 600), 0.68)
    if m_aon or m_aoff:
        best_auto = m_aon if (m_aon and (not m_aoff or m_aon[0] >= m_aoff[0])) else m_aoff
        bx0, by0, bx1, by1 = best_auto[1]
        patch = img[by0 + 6:by1 - 12, bx0 + 6:bx1 - 6]
        if patch.size > 0:
            b, g = patch[:, :, 0], patch[:, :, 1]
            cyan_ratio = float(np.mean((b > 160) & (g > 130)))
            cls_id = 6 if cyan_ratio >= 0.55 else 7
            dets.append((cls_id, best_auto[1], best_auto[0]))

    # 8. Quest tab kiri (active vs inactive)
    m_qa = match_best(img, protos["quest_tab_active"], (0, 175, 65, 325), 0.70)
    m_qi = match_best(img, protos["quest_tab_inactive"], (0, 175, 65, 325), 0.70)
    if m_qa or m_qi:
        best_q = m_qa if (m_qa and (not m_qi or m_qa[0] >= m_qi[0])) else m_qi
        bx0, by0, bx1, by1 = best_q[1]
        gray = cv2.cvtColor(img[by0 + 8:by1 - 8, bx0 + 6:bx1 - 6], cv2.COLOR_BGR2GRAY)
        mean_lum = float(np.mean(gray)) if gray.size > 0 else 0.0
        # Active pill sangat terang (putih-pink ~180-210); inactive/dimmed ~105-135
        cls_id = 8 if mean_lum >= 148.0 else 9
        dets.append((cls_id, best_q[1], best_q[0]))

    # 9. Gardening Orb (lingkaran emas + tangan + label Gardening)
    m_gorb = match_best(img, protos["gardening_orb"], (520, 160, 1080, 490), 0.72)
    if m_gorb:
        dets.append((10, m_gorb[1], m_gorb[0]))

    # 10. Interact Hand (non-Gardening)
    m_ih = match_best(img, protos["interact_hand"], (815, 220, 920, 330), 0.76)
    if m_ih and (not m_gorb or box_iou(m_ih[1], m_gorb[1]) < 0.25):
        dets.append((12, m_ih[1], m_ih[0]))

    return dets


def write_yolo_label(lbl_path: Path, dets: list[tuple[int, tuple[int, int, int, int], float]], w: int, h: int) -> None:
    lines = []
    for cls_id, (x0, y0, x1, y1), _ in dets:
        cx = ((x0 + x1) / 2.0) / w
        cy = ((y0 + y1) / 2.0) / h
        bw = (x1 - x0) / float(w)
        bh = (y1 - y0) / float(h)
        lines.append(f"{cls_id} {cx:.6f} {cy:.6f} {bw:.6f} {bh:.6f}")
    lbl_path.parent.mkdir(parents=True, exist_ok=True)
    lbl_path.write_text("\n".join(lines) + ("\n" if lines else ""), encoding="utf-8")


def draw_qa_sheets(items: list[tuple[str, Path, list[tuple[int, tuple[int, int, int, int], float]]]]) -> None:
    QA_DIR.mkdir(parents=True, exist_ok=True)
    for old in QA_DIR.glob("*.png"):
        old.unlink()
    cols, rows = 3, 3
    per_sheet = cols * rows
    tw, th = 480, 270
    # Ambil sampel merata max 4 sheet (36 frame) untuk audit cepat
    step = max(1, len(items) // 36)
    sample = items[::step][:36]
    for s_idx in range(0, len(sample), per_sheet):
        chunk = sample[s_idx:s_idx + per_sheet]
        sheet = Image.new("RGB", (cols * tw, rows * th), (20, 20, 24))
        for i, (stem, img_path, dets) in enumerate(chunk):
            im = Image.open(img_path).convert("RGB")
            draw = ImageDraw.Draw(im)
            for cls_id, (x0, y0, x1, y1), sc in dets:
                col = CLASS_COLORS[cls_id % len(CLASS_COLORS)]
                draw.rectangle([x0, y0, x1, y1], outline=col, width=3)
                tag = f"{cls_id}:{CLASS_NAMES[cls_id][:12]} {sc:.2f}"
                draw.rectangle([x0, max(0, y0 - 16), min(1280, x0 + len(tag) * 7), y0], fill=col)
                draw.text((x0 + 2, max(0, y0 - 15)), tag, fill=(0, 0, 0))
            draw.rectangle([0, 0, 420, 22], fill=(0, 0, 0))
            draw.text((4, 4), f"{stem} ({len(dets)} boxes)", fill=(255, 255, 255))
            thumb = im.resize((tw, th), Image.Resampling.BILINEAR)
            r, c = divmod(i, cols)
            sheet.paste(thumb, (c * tw, r * th))
        sheet.save(QA_DIR / f"qa_real_{s_idx // per_sheet + 1:02d}.png")


def main() -> None:
    if REAL_IMG_DIR.exists():
        shutil.rmtree(REAL_IMG_DIR)
    if REAL_LBL_DIR.exists():
        shutil.rmtree(REAL_LBL_DIR)
    REAL_IMG_DIR.mkdir(parents=True, exist_ok=True)
    REAL_LBL_DIR.mkdir(parents=True, exist_ok=True)

    protos = build_prototypes()
    sources = curate_sources()
    print(f"Curated {len(sources)} diverse real 1280x720 screenshots")

    counts = collections.Counter()
    qa_items = []
    manifest = []

    for stem, src_path in sources:
        img = load_bgr(src_path)
        dets = auto_label_image(img, protos)
        dst_img = REAL_IMG_DIR / f"{stem}.png"
        dst_lbl = REAL_LBL_DIR / f"{stem}.txt"
        shutil.copy2(src_path, dst_img)
        write_yolo_label(dst_lbl, dets, img.shape[1], img.shape[0])
        for cls_id, _, _ in dets:
            counts[cls_id] += 1
        qa_items.append((stem, dst_img, dets))
        manifest.append({"stem": stem, "source": str(src_path), "boxes": len(dets)})

    (DATASET_DIR / "real_manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    draw_qa_sheets(qa_items)

    print("\n=== Auto-Label Class Distribution (REAL screenshots) ===")
    for cid, cname in enumerate(CLASS_NAMES):
        print(f"  {cid:2d} {cname:24s}: {counts[cid]:4d}")
    print(f"Total boxes across {len(sources)} real images: {sum(counts.values())}")
    print(f"QA sheets saved in: {QA_DIR}")


if __name__ == "__main__":
    main()
