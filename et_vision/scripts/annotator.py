"""
Local HTML5 Polygon Annotator untuk dataset YOLO11-seg (Endless Tower ROX).
Zero dependency eksternal (cukup Python stdlib).

Jalankan:
  et_vision\.venv\Scripts\python.exe et_vision\scripts\annotator.py
Lalu buka:
  http://127.0.0.1:8765

Shortcut Keyboard:
  1-8          : Pilih kelas (0..7)
  Klik Kiri    : Tambah titik poligon
  Klik Kanan / Enter / Space : Tutup & simpan poligon
  Esc          : Batal poligon yang sedang digambar
  Z            : Undo titik terakhir (atau hapus poligon terakhir)
  A / Left     : Gambar sebelumnya
  D / Right    : Gambar berikutnya
  U            : Lompat ke gambar berikutnya yang belum dilabeli
  X            : Pindahkan gambar tidak relevan (menu/loading) ke dataset/skipped/
"""
import argparse
import json
import shutil
import urllib.parse
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

CLASSES = [
    {"id": 0, "name": "portal",         "color": "#00d4ff"},
    {"id": 1, "name": "totem",          "color": "#ff9f1c"},
    {"id": 2, "name": "chest_closed",   "color": "#ffd60a"},
    {"id": 3, "name": "npc_merchant",   "color": "#c77dff"},
    {"id": 4, "name": "npc_sundries",   "color": "#ff4d6d"},
    {"id": 5, "name": "endless_stone",  "color": "#a8dadc"},
    {"id": 6, "name": "blue_barrier",   "color": "#4361ee"},
    {"id": 7, "name": "walkable_floor", "color": "#2ec4b6"},
]

HTML_PAGE = r"""<!doctype html>
<html lang="id">
<head>
<meta charset="utf-8" />
<title>ROX Endless Tower — YOLO11-seg Polygon Annotator</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; font-family: system-ui, -apple-system, sans-serif; }
  body { background: #11141a; color: #e6edf3; display: flex; height: 100vh; overflow: hidden; }
  #sidebar { width: 280px; background: #161b22; border-right: 1px solid #30363d; display: flex; flex-direction: column; padding: 12px; gap: 10px; overflow-y: auto; }
  h2 { font-size: 15px; color: #58a6ff; }
  .stat { font-size: 12px; color: #8b949e; background: #0d1117; padding: 8px; border-radius: 6px; border: 1px solid #21262d; }
  .cls-btn { display: flex; align-items: center; gap: 8px; width: 100%; padding: 7px 9px; border-radius: 6px; border: 1px solid #30363d; background: #0d1117; color: #e6edf3; cursor: pointer; font-size: 13px; text-align: left; }
  .cls-btn.active { border-color: #fff; background: #21262d; font-weight: 600; }
  .swatch { width: 14px; height: 14px; border-radius: 3px; flex-shrink: 0; }
  .row { display: flex; gap: 6px; }
  button.ctrl { flex: 1; padding: 7px 8px; border-radius: 6px; border: 1px solid #30363d; background: #21262d; color: #e6edf3; cursor: pointer; font-size: 12px; }
  button.ctrl:hover { background: #30363d; }
  button.danger { background: #5a1e24; border-color: #f85149; }
  #poly-list { flex: 1; overflow-y: auto; display: flex; flex-direction: column; gap: 4px; font-size: 12px; }
  .poly-item { display: flex; justify-content: space-between; align-items: center; padding: 5px 8px; background: #0d1117; border-radius: 5px; border: 1px solid #21262d; }
  .poly-item button { background: none; border: none; color: #f85149; cursor: pointer; font-weight: bold; }
  #main { flex: 1; display: flex; flex-direction: column; align-items: center; justify-content: center; position: relative; padding: 12px; }
  #topbar { width: 100%; display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; font-size: 13px; color: #8b949e; }
  #canvas-wrap { position: relative; flex: 1; width: 100%; display: flex; align-items: center; justify-content: center; overflow: hidden; }
  canvas { max-width: 100%; max-height: 100%; cursor: crosshair; border: 1px solid #30363d; border-radius: 6px; background: #000; }
  .hint { font-size: 11px; color: #8b949e; line-height: 1.5; }
  kbd { background: #21262d; padding: 1px 5px; border-radius: 4px; border: 1px solid #30363d; color: #e6edf3; font-size: 11px; }
</style>
</head>
<body>
<div id="sidebar">
  <h2>ROX ET YOLO11-seg</h2>
  <div class="stat" id="stats">Memuat...</div>
  <div id="classes"></div>
  <div class="row">
    <button class="ctrl" onclick="prevImg()">← Prev (A)</button>
    <button class="ctrl" onclick="nextImg()">Next (D) →</button>
  </div>
  <div class="row">
    <button class="ctrl" onclick="nextUnlabeled()">Next Unlabeled (U)</button>
  </div>
  <div class="row">
    <button class="ctrl" onclick="finishPoly()">Tutup Poly (Enter)</button>
    <button class="ctrl" onclick="undoAction()">Undo (Z)</button>
  </div>
  <div class="row">
    <button class="ctrl danger" onclick="skipImg()">Skip/Buang Gambar (X)</button>
  </div>
  <div style="font-size:12px;color:#8b949e;margin-top:4px;">Poligon di gambar ini:</div>
  <div id="poly-list"></div>
  <div class="hint">
    <kbd>1-8</kbd> kelas · <kbd>Klik Kiri</kbd> titik · <kbd>Klik Kanan</kbd>/<kbd>Enter</kbd> tutup · <kbd>Esc</kbd> batal · <kbd>Z</kbd> undo · <kbd>X</kbd> skip
  </div>
</div>
<div id="main">
  <div id="topbar">
    <span id="filename">-</span>
    <span id="status" style="color:#3fb950;">Auto-save aktif</span>
  </div>
  <div id="canvas-wrap"><canvas id="cv"></canvas></div>
</div>
<script>
const CLASSES = __CLASSES_JSON__;
let images = [];
let idx = 0;
let activeCls = 0;
let polygons = []; // [{cls, pts: [[x,y], ...]}] normalized 0..1
let currentPts = [];
let mousePos = null;
const cv = document.getElementById('cv');
const ctx = cv.getContext('2d');
let imgObj = new Image();

function buildClassButtons() {
  const box = document.getElementById('classes');
  box.innerHTML = '';
  CLASSES.forEach((c, i) => {
    const b = document.createElement('button');
    b.className = 'cls-btn' + (i === activeCls ? ' active' : '');
    b.innerHTML = `<span class="swatch" style="background:${c.color}"></span><span>[${i+1}] ${c.name}</span>`;
    b.onclick = () => { activeCls = i; buildClassButtons(); };
    box.appendChild(b);
  });
}

async function fetchList(keepName = null) {
  const r = await fetch('/api/list');
  const d = await r.json();
  images = d.images;
  if (keepName) {
    const found = images.findIndex(x => x.name === keepName);
    idx = found >= 0 ? found : Math.min(idx, Math.max(0, images.length - 1));
  } else {
    idx = Math.min(idx, Math.max(0, images.length - 1));
  }
  updateStats();
  if (images.length > 0) loadImg(idx);
}

function updateStats() {
  const labeled = images.filter(x => x.labeled).length;
  document.getElementById('stats').innerHTML =
    `Gambar: <b>${idx + 1} / ${images.length}</b><br/>Sudah dilabeli: <b style="color:#3fb950">${labeled}</b> / ${images.length}`;
}

async function loadImg(i) {
  if (images.length === 0) return;
  idx = ((i % images.length) + images.length) % images.length;
  const item = images[idx];
  document.getElementById('filename').textContent = item.name;
  currentPts = [];
  const lblRes = await fetch('/api/label?name=' + encodeURIComponent(item.name));
  polygons = (await lblRes.json()).polygons || [];
  imgObj = new Image();
  imgObj.onload = () => {
    cv.width = imgObj.naturalWidth;
    cv.height = imgObj.naturalHeight;
    render();
  };
  imgObj.src = '/img/' + encodeURIComponent(item.name);
  updateStats();
  renderPolyList();
}

async function saveLabels() {
  const item = images[idx];
  if (!item) return;
  await fetch('/api/label', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ name: item.name, polygons })
  });
  item.labeled = polygons.length > 0;
  updateStats();
  renderPolyList();
  document.getElementById('status').textContent = 'Tersimpan (' + polygons.length + ' poly)';
}

function renderPolyList() {
  const box = document.getElementById('poly-list');
  box.innerHTML = '';
  polygons.forEach((p, i) => {
    const c = CLASSES[p.cls] || CLASSES[0];
    const div = document.createElement('div');
    div.className = 'poly-item';
    div.innerHTML = `<span><span class="swatch" style="display:inline-block;vertical-align:middle;background:${c.color};margin-right:6px;"></span>${c.name} (${p.pts.length} pt)</span>`;
    const del = document.createElement('button');
    del.textContent = '×';
    del.onclick = () => { polygons.splice(i, 1); saveLabels(); render(); };
    div.appendChild(del);
    box.appendChild(div);
  });
}

function render() {
  if (!imgObj.complete) return;
  ctx.clearRect(0, 0, cv.width, cv.height);
  ctx.drawImage(imgObj, 0, 0);
  polygons.forEach(p => {
    const c = CLASSES[p.cls] || CLASSES[0];
    ctx.beginPath();
    p.pts.forEach((pt, idxPt) => {
      const x = pt[0] * cv.width, y = pt[1] * cv.height;
      if (idxPt === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
    });
    ctx.closePath();
    ctx.fillStyle = c.color + '44';
    ctx.fill();
    ctx.lineWidth = 2.5;
    ctx.strokeStyle = c.color;
    ctx.stroke();
    // label text
    if (p.pts.length > 0) {
      const lx = p.pts[0][0] * cv.width, ly = p.pts[0][1] * cv.height;
      ctx.fillStyle = '#000a';
      ctx.fillRect(lx, ly - 18, c.name.length * 8 + 10, 18);
      ctx.fillStyle = c.color;
      ctx.font = 'bold 13px sans-serif';
      ctx.fillText(c.name, lx + 4, ly - 4);
    }
  });
  if (currentPts.length > 0) {
    const c = CLASSES[activeCls];
    ctx.beginPath();
    currentPts.forEach((pt, idxPt) => {
      const x = pt[0] * cv.width, y = pt[1] * cv.height;
      if (idxPt === 0) ctx.moveTo(x, y); else ctx.lineTo(x, y);
    });
    if (mousePos) ctx.lineTo(mousePos[0] * cv.width, mousePos[1] * cv.height);
    ctx.lineWidth = 2.5;
    ctx.strokeStyle = c.color;
    ctx.stroke();
    currentPts.forEach(pt => {
      ctx.beginPath();
      ctx.arc(pt[0] * cv.width, pt[1] * cv.height, 4.5, 0, Math.PI * 2);
      ctx.fillStyle = '#fff';
      ctx.fill();
      ctx.strokeStyle = c.color;
      ctx.stroke();
    });
  }
}

function getNormPt(e) {
  const r = cv.getBoundingClientRect();
  const x = Math.max(0, Math.min(1, (e.clientX - r.left) / r.width));
  const y = Math.max(0, Math.min(1, (e.clientY - r.top) / r.height));
  return [Number(x.toFixed(5)), Number(y.toFixed(5))];
}

cv.addEventListener('click', e => {
  const pt = getNormPt(e);
  // Klik dekat titik pertama (>= 3 titik) otomatis menutup poligon
  if (currentPts.length >= 3) {
    const dx = (pt[0] - currentPts[0][0]) * cv.width;
    const dy = (pt[1] - currentPts[0][1]) * cv.height;
    if (Math.hypot(dx, dy) < 14) { finishPoly(); return; }
  }
  currentPts.push(pt);
  render();
});
cv.addEventListener('contextmenu', e => { e.preventDefault(); finishPoly(); });
cv.addEventListener('mousemove', e => { mousePos = getNormPt(e); if (currentPts.length > 0) render(); });

function finishPoly() {
  if (currentPts.length >= 3) {
    polygons.push({ cls: activeCls, pts: currentPts.slice() });
    currentPts = [];
    saveLabels();
    render();
  }
}
function undoAction() {
  if (currentPts.length > 0) { currentPts.pop(); render(); }
  else if (polygons.length > 0) { polygons.pop(); saveLabels(); render(); }
}
function prevImg() { loadImg(idx - 1); }
function nextImg() { loadImg(idx + 1); }
function nextUnlabeled() {
  for (let off = 1; off <= images.length; off++) {
    const j = (idx + off) % images.length;
    if (!images[j].labeled) { loadImg(j); return; }
  }
  alert('Semua gambar sudah dilabeli!');
}
async function skipImg() {
  const item = images[idx];
  if (!item) return;
  await fetch('/api/skip', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ name: item.name })
  });
  await fetchList();
}

window.addEventListener('keydown', e => {
  if (e.key >= '1' && e.key <= '8') { activeCls = parseInt(e.key) - 1; buildClassButtons(); }
  else if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); finishPoly(); }
  else if (e.key === 'Escape') { currentPts = []; render(); }
  else if (e.key.toLowerCase() === 'z') { undoAction(); }
  else if (e.key.toLowerCase() === 'a' || e.key === 'ArrowLeft') { prevImg(); }
  else if (e.key.toLowerCase() === 'd' || e.key === 'ArrowRight') { nextImg(); }
  else if (e.key.toLowerCase() === 'u') { nextUnlabeled(); }
  else if (e.key.toLowerCase() === 'x') { skipImg(); }
});

buildClassButtons();
fetchList();
</script>
</body>
</html>
"""


def parse_yolo_seg_file(lbl_path: Path) -> list[dict]:
    if not lbl_path.exists():
        return []
    polys = []
    for line in lbl_path.read_text(encoding="utf-8").splitlines():
        parts = line.strip().split()
        if len(parts) < 7:
            continue
        cls_id = int(parts[0])
        coords = [float(v) for v in parts[1:]]
        pts = [[coords[i], coords[i + 1]] for i in range(0, len(coords) - 1, 2)]
        polys.append({"cls": cls_id, "pts": pts})
    return polys


def write_yolo_seg_file(lbl_path: Path, polygons: list[dict]) -> None:
    if not polygons:
        if lbl_path.exists():
            lbl_path.unlink()
        return
    lines = []
    for p in polygons:
        pts = p.get("pts", [])
        if len(pts) < 3:
            continue
        flat = " ".join(f"{pt[0]:.6f} {pt[1]:.6f}" for pt in pts)
        lines.append(f"{int(p['cls'])} {flat}")
    lbl_path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def make_handler(raw_dir: Path, skipped_dir: Path):
    html_bytes = HTML_PAGE.replace("__CLASSES_JSON__", json.dumps(CLASSES)).encode("utf-8")

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            pass

        def _send(self, code: int, body: bytes, ctype: str = "application/json"):
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            parsed = urllib.parse.urlparse(self.path)
            if parsed.path == "/":
                self._send(200, html_bytes, "text/html; charset=utf-8")
            elif parsed.path == "/api/list":
                imgs = []
                for p in sorted(raw_dir.glob("*.png")):
                    lbl = p.with_suffix(".txt")
                    imgs.append({"name": p.name, "labeled": lbl.exists() and lbl.stat().st_size > 0})
                self._send(200, json.dumps({"images": imgs}).encode("utf-8"))
            elif parsed.path == "/api/label":
                qs = urllib.parse.parse_qs(parsed.query)
                name = Path(qs.get("name", [""])[0]).name
                lbl = raw_dir / Path(name).with_suffix(".txt")
                self._send(200, json.dumps({"polygons": parse_yolo_seg_file(lbl)}).encode("utf-8"))
            elif parsed.path.startswith("/img/"):
                name = Path(urllib.parse.unquote(parsed.path[5:])).name
                img_path = raw_dir / name
                if img_path.exists():
                    self._send(200, img_path.read_bytes(), "image/png")
                else:
                    self._send(404, b"not found", "text/plain")
            else:
                self._send(404, b"not found", "text/plain")

        def do_POST(self):
            length = int(self.headers.get("Content-Length", "0"))
            data = json.loads(self.rfile.read(length).decode("utf-8"))
            name = Path(data.get("name", "")).name
            if self.path == "/api/label":
                lbl = raw_dir / Path(name).with_suffix(".txt")
                write_yolo_seg_file(lbl, data.get("polygons", []))
                self._send(200, b'{"ok":true}')
            elif self.path == "/api/skip":
                skipped_dir.mkdir(parents=True, exist_ok=True)
                img_p = raw_dir / name
                lbl_p = img_p.with_suffix(".txt")
                if img_p.exists():
                    shutil.move(str(img_p), str(skipped_dir / img_p.name))
                if lbl_p.exists():
                    shutil.move(str(lbl_p), str(skipped_dir / lbl_p.name))
                self._send(200, b'{"ok":true}')
            else:
                self._send(404, b'{"ok":false}')

    return Handler


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--raw", default="et_vision/dataset/raw")
    ap.add_argument("--port", type=int, default=8765)
    args = ap.parse_args()

    raw_dir = Path(args.raw)
    skipped_dir = raw_dir.parent / "skipped"
    raw_dir.mkdir(parents=True, exist_ok=True)

    server = HTTPServer(("127.0.0.1", args.port), make_handler(raw_dir, skipped_dir))
    print(f"Annotator aktif di: http://127.0.0.1:{args.port}")
    print(f"Folder gambar: {raw_dir.resolve()}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nAnnotator dihentikan.")


if __name__ == "__main__":
    main()
