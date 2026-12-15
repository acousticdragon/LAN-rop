import html
import http.client
import http.server
import io
import json
import os
import queue
import shutil
import subprocess
import string
import socket
import socketserver
import threading
import time
import urllib.parse
import uuid
import webbrowser
from pathlib import Path
import tkinter as tk
from tkinter import filedialog, ttk

import mss
import qrcode
from PIL import Image, ImageTk
from zeroconf import ServiceBrowser, ServiceInfo, ServiceListener, Zeroconf

PORT = 8080
UDP_DISCOVERY_PORT = 8081
CHUNK_SIZE = 128 * 1024
SERVICE_TYPE = "_landrop._tcp.local."
DEFAULT_DOWNLOAD_DIR = Path.home() / "Downloads" / "LanDrop"
PREFS_FILE = Path.home() / ".landrop_prefs.json"
LOG_FILE = Path.home() / "landrop.log"


def log_error(context: str):
    """El .exe se compila con --windowed (sin consola): los errores se guardan en ~/landrop.log"""
    try:
        import traceback
        with open(LOG_FILE, "a", encoding="utf-8") as f:
            f.write(f"[{time.strftime('%Y-%m-%d %H:%M:%S')}] {context}\n{traceback.format_exc()}\n")
    except Exception:
        pass


def bring_to_front(win):
    """Muestra el diálogo por encima de otras ventanas para que no pase desapercibido."""
    try:
        win.attributes("-topmost", True)
        win.lift()
        win.focus_force()
    except Exception:
        pass
    try:
        win.grab_set()
    except Exception:
        pass


def get_best_local_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
    except Exception:
        try:
            return socket.gethostbyname(socket.gethostname())
        except Exception:
            return "127.0.0.1"


def format_bytes(size: int) -> str:
    if size < 0:
        return "Tamaño desconocido"
    if size < 1024:
        return f"{size} B"
    kb = size / 1024.0
    if kb < 1024:
        return f"{kb:.1f} KB"
    mb = kb / 1024.0
    if mb < 1024:
        return f"{mb:.1f} MB"
    return f"{mb / 1024.0:.2f} GB"


class TrustStore:
    def __init__(self):
        self.lock = threading.Lock()
        self.policies = {}  # key -> "TRUSTED" | "BLOCKED"
        self.folders = {}   # key -> str path
        self._load()

    def _load(self):
        if PREFS_FILE.exists():
            try:
                data = json.loads(PREFS_FILE.read_text(encoding="utf-8"))
                self.policies = data.get("policies", {})
                self.folders = data.get("folders", {})
            except Exception:
                pass

    def _save(self):
        try:
            PREFS_FILE.write_text(
                json.dumps({"policies": self.policies, "folders": self.folders}, indent=2),
                encoding="utf-8",
            )
        except Exception:
            pass

    def get_policy(self, key: str) -> str:
        with self.lock:
            return self.policies.get(key, "ASK")

    def set_policy(self, key: str, policy: str):
        with self.lock:
            if policy == "ASK":
                self.policies.pop(key, None)
            else:
                self.policies[key] = policy
            self._save()

    def get_folder(self, key: str) -> Path:
        with self.lock:
            raw = self.folders.get(key)
            return Path(raw) if raw else DEFAULT_DOWNLOAD_DIR

    def set_folder(self, key: str, folder: str):
        with self.lock:
            self.folders[key] = folder
            self._save()

    def clear(self):
        with self.lock:
            self.policies.clear()
            self.folders.clear()
            self._save()


class SharedRegistry:
    def __init__(self):
        self.lock = threading.Lock()
        self.files = []
        self.received = []
        self.sharing_screen = False
        self.approved_tokens = {}        # token -> Path
        # Autorización de exploración: estrictamente en memoria por sesión
        self.session_browse_tokens = {}  # key -> token
        self.valid_browse_tokens = {}    # token -> key

    def set_files(self, paths):
        items = []
        for p in paths:
            path_obj = Path(p)
            if path_obj.is_file():
                items.append({
                    "id": uuid.uuid4().hex[:8],
                    "path": path_obj,
                    "name": path_obj.name,
                    "size": path_obj.stat().st_size,
                })
        with self.lock:
            self.files = items
        return items

    def get_files(self):
        with self.lock:
            return list(self.files)

    def find_file(self, file_id):
        with self.lock:
            for item in self.files:
                if item["id"] == file_id:
                    return item
        return None

    def add_received(self, name, size, path):
        with self.lock:
            self.received.insert(0, {"name": name, "size": size, "path": str(path)})


def get_allowed_roots():
    roots = [
        ("Inicio", Path.home()),
        ("Descargas", Path.home() / "Downloads"),
        ("Documentos", Path.home() / "Documents"),
        ("Escritorio", Path.home() / "Desktop"),
        ("Imágenes", Path.home() / "Pictures"),
    ]
    if os.name == "nt":
        for letter in string.ascii_uppercase:
            drive = Path(f"{letter}:\\")
            if drive.exists():
                roots.append((f"Disco {letter}:", drive))
    return [(label, p) for label, p in roots if p.exists()]


class LanDropHttpHandler(http.server.BaseHTTPRequestHandler):
    registry: SharedRegistry = None
    trust_store: TrustStore = None
    ask_approval_callback = None
    ask_browse_callback = None
    on_received_callback = None
    on_progress_callback = None

    def setup(self):
        super().setup()
        try:
            self.connection.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 256 * 1024)
            self.connection.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 256 * 1024)
        except Exception:
            pass

    def log_message(self, format, *args):
        pass

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        query = urllib.parse.parse_qs(parsed.query)

        if path == "/":
            self._serve_portal()
        elif path == "/screen":
            self._serve_screen_mjpeg()
        elif path.startswith("/download/"):
            file_id = path[len("/download/"):]
            self._serve_download(file_id)
        elif path == "/api/browse/list":
            token = self.headers.get("X-Browse-Token", "")
            with self.registry.lock:
                authorized = token in self.registry.valid_browse_tokens
            if not authorized:
                self._send_text(403, "Sesión de exploración no autorizada")
                return
            req_path = query.get("path", [None])[0]
            self._serve_browse_list(req_path)
        elif path == "/api/browse/download":
            token = self.headers.get("X-Browse-Token", "")
            with self.registry.lock:
                authorized = token in self.registry.valid_browse_tokens
            if not authorized:
                self._send_text(403, "Sesión de exploración no autorizada")
                return
            req_path = query.get("path", [None])[0]
            self._serve_browse_download(req_path)
        elif path == "/api/browse/thumb":
            token = self.headers.get("X-Browse-Token", "")
            with self.registry.lock:
                authorized = token in self.registry.valid_browse_tokens
            if not authorized:
                self._send_text(403, "Sesión de exploración no autorizada")
                return
            req_path = query.get("path", [None])[0]
            self._serve_browse_thumb(req_path)
        else:
            self._send_text(404, "Ruta no encontrada")

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        if path == "/api/request":
            self._handle_approval_request()
        elif path == "/api/browse/request":
            self._handle_browse_request()
        elif path in ("/api/send", "/upload"):
            self._receive_stream()
        else:
            self._send_text(404, "Ruta no encontrada")

    def _handle_browse_request(self):
        sender_ip = self.client_address[0]
        device_name = urllib.parse.unquote(self.headers.get("X-Device-Name") or sender_ip)
        key = f"{sender_ip}_{device_name}"

        with self.registry.lock:
            existing = self.registry.session_browse_tokens.get(key)
            if existing and existing in self.registry.valid_browse_tokens:
                self._send_text(200, existing)
                return

        accepted = self.ask_browse_callback(sender_ip, device_name)
        if accepted:
            token = uuid.uuid4().hex
            with self.registry.lock:
                self.registry.session_browse_tokens[key] = token
                self.registry.valid_browse_tokens[token] = key
            self._send_text(200, token)
        else:
            self._send_text(403, "Acceso a archivos rechazado")

    def _resolve_browse_path(self, raw_path):
        if not raw_path:
            return Path.home().resolve()
        try:
            target = Path(raw_path).resolve()
            if os.name == "nt":
                return target
            home = Path.home().resolve()
            if target == home or home in target.parents:
                return target
            return home
        except Exception:
            return Path.home().resolve()

    def _serve_browse_list(self, raw_path):
        target = self._resolve_browse_path(raw_path)
        if not target.exists() or not target.is_dir():
            self._send_text(404, "Carpeta no encontrada")
            return

        roots_json = [
            {"name": label, "path": str(p.resolve()), "isDir": True, "size": 0}
            for label, p in get_allowed_roots()
        ]

        entries = []
        try:
            items = list(target.iterdir())
            items = [x for x in items if not x.name.startswith(".")]
            items.sort(key=lambda x: (not x.is_dir(), x.name.lower()))
            for x in items:
                try:
                    is_dir = x.is_dir()
                    size = 0 if is_dir else x.stat().st_size
                    entries.append({
                        "name": x.name,
                        "path": str(x.resolve()),
                        "isDir": is_dir,
                        "size": size,
                    })
                except Exception:
                    pass
        except Exception:
            pass

        parent_path = str(target.parent) if target.parent != target else None
        payload = json.dumps({
            "currentPath": str(target),
            "parentPath": parent_path,
            "roots": roots_json,
            "entries": entries,
        }).encode("utf-8")

        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(payload)

    def _serve_browse_thumb(self, raw_path):
        if not raw_path:
            self._send_text(404, "Ruta inválida")
            return
        target = self._resolve_browse_path(raw_path)
        if not target.exists() or not target.is_file():
            self._send_text(404, "Archivo no accesible")
            return
        ext = target.suffix.lower()
        img_exts = {".jpg", ".jpeg", ".png", ".webp", ".bmp", ".gif"}
        vid_exts = {".mp4", ".mkv", ".mov", ".avi", ".webm", ".wmv", ".m4v"}
        jpg = None
        if ext in img_exts:
            try:
                with Image.open(target) as im:
                    im = im.convert("RGB")
                    im.thumbnail((240, 240), Image.BILINEAR)
                    buf = io.BytesIO()
                    im.save(buf, format="JPEG", quality=72)
                    jpg = buf.getvalue()
            except Exception:
                jpg = None
        elif ext in vid_exts:
            ffmpeg = shutil.which("ffmpeg")
            if ffmpeg:
                try:
                    proc = subprocess.run(
                        [ffmpeg, "-y", "-ss", "00:00:01", "-i", str(target), "-vframes", "1", "-vf", "scale=240:-1", "-f", "image2pipe", "-vcodec", "mjpeg", "pipe:1"],
                        stdout=subprocess.PIPE,
                        stderr=subprocess.DEVNULL,
                        timeout=6,
                    )
                    if proc.returncode == 0 and proc.stdout:
                        jpg = proc.stdout
                except Exception:
                    jpg = None
        if not jpg:
            self._send_text(404, "Sin vista previa")
            return
        self.send_response(200)
        self.send_header("Content-Type", "image/jpeg")
        self.send_header("Content-Length", str(len(jpg)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(jpg)

    def _serve_browse_download(self, raw_path):
        if not raw_path:
            self._send_text(404, "Ruta inválida")
            return
        target = self._resolve_browse_path(raw_path)
        if not target.exists() or not target.is_file():
            self._send_text(404, "Archivo no accesible")
            return
        size = target.stat().st_size
        encoded_name = urllib.parse.quote(target.name)
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Disposition", f"attachment; filename*=UTF-8''{encoded_name}")
        self.send_header("Content-Length", str(size))
        self.send_header("Connection", "close")
        self.end_headers()
        with open(target, "rb") as f:
            while True:
                chunk = f.read(CHUNK_SIZE)
                if not chunk:
                    break
                self.wfile.write(chunk)

    def _handle_approval_request(self):
        sender_ip = self.client_address[0]
        device_name = urllib.parse.unquote(self.headers.get("X-Device-Name") or sender_ip)
        file_name = urllib.parse.unquote(self.headers.get("X-File-Name") or "archivo")
        file_size = int(self.headers.get("X-File-Size", "-1"))
        key = f"{sender_ip}_{device_name}"

        policy = self.trust_store.get_policy(key)
        if policy == "BLOCKED":
            self._send_text(403, "Dispositivo bloqueado")
            return
        if policy == "TRUSTED":
            token = uuid.uuid4().hex
            with self.registry.lock:
                self.registry.approved_tokens[token] = self.trust_store.get_folder(key)
            self._send_text(200, token)
            return

        accepted, chosen_folder, new_policy = self.ask_approval_callback(
            sender_ip, device_name, file_name, file_size
        )
        if new_policy != "ASK":
            self.trust_store.set_policy(key, new_policy)
        if accepted:
            self.trust_store.set_folder(key, str(chosen_folder))
            token = uuid.uuid4().hex
            with self.registry.lock:
                self.registry.approved_tokens[token] = Path(chosen_folder)
            self._send_text(200, token)
        else:
            self._send_text(403, "Rechazado por el usuario")

    def _serve_screen_mjpeg(self):
        if not self.registry.sharing_screen:
            self._send_text(503, "Pantalla no compartida")
            return
        try:
            self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except Exception:
            pass

        self.send_response(200)
        self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
        self.send_header("Cache-Control", "no-cache, no-store, must-revalidate")
        self.end_headers()

        with mss.mss() as sct:
            monitor = sct.monitors[1]
            while self.registry.sharing_screen:
                t0 = time.monotonic()
                raw = sct.grab(monitor)
                img = Image.frombytes("RGB", raw.size, raw.bgra, "raw", "BGRX")
                if img.width > 1280:
                    ratio = 1280.0 / img.width
                    img = img.resize((1280, int(img.height * ratio)), Image.BILINEAR)
                buf = io.BytesIO()
                img.save(buf, format="JPEG", quality=68)
                jpg = buf.getvalue()

                try:
                    self.wfile.write(
                        f"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: {len(jpg)}\r\n\r\n".encode("ascii")
                    )
                    self.wfile.write(jpg)
                    self.wfile.write(b"\r\n")
                    self.wfile.flush()
                except Exception:
                    break

                elapsed = time.monotonic() - t0
                if elapsed < 0.030:
                    time.sleep(0.030 - elapsed)

    def _serve_portal(self):
        files = self.registry.get_files()
        if files:
            cards = "\n".join(
                f'<a class="file-card" href="/download/{item["id"]}">'
                f'<div><div class="fname">{html.escape(item["name"])}</div>'
                f'<div class="fsize">{format_bytes(item["size"])}</div></div>'
                f'<span class="btn">Descargar</span></a>'
                for item in files
            )
        else:
            cards = '<p class="empty">La PC no seleccionó archivos para compartir, pero puedes enviarle archivos desde abajo.</p>'

        screen_section = ""
        if self.registry.sharing_screen:
            screen_section = (
                '<div class="section"><div class="stitle">Pantalla en vivo</div>'
                '<a class="btn" style="display:inline-block;text-decoration:none;" href="/screen">Ver pantalla de la PC</a></div>'
            )

        page = f"""<!DOCTYPE html>
<html lang="es">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>LanDrop PC</title>
<style>
  body {{ margin:0; font-family: system-ui, sans-serif; background:#0e1015; color:#f3f5f8; padding:24px; }}
  .wrap {{ max-width:560px; margin:0 auto; }}
  h1 {{ font-size:22px; margin:0 0 6px; }}
  .sub {{ color:#8b93a7; font-size:14px; margin-bottom:24px; }}
  .section {{ background:#171a22; border:1px solid rgba(255,255,255,.08); border-radius:16px; padding:18px; margin-bottom:18px; }}
  .stitle {{ font-size:13px; text-transform:uppercase; letter-spacing:1.2px; color:#8b93a7; margin:0 0 12px; }}
  .file-card {{ display:flex; justify-content:space-between; align-items:center; text-decoration:none; color:inherit; background:rgba(255,255,255,.03); padding:12px 14px; border-radius:12px; margin-bottom:8px; }}
  .fname {{ font-weight:600; font-size:15px; }}
  .fsize {{ font-size:12px; color:#8b93a7; }}
  .btn {{ background:#38bdf8; color:#0e1015; font-weight:700; font-size:13px; padding:8px 14px; border-radius:99px; border:none; cursor:pointer; }}
  .empty {{ color:#8b93a7; font-size:14px; margin:0; }}
  #status {{ margin-top:10px; font-size:13px; color:#2ed573; }}
</style>
</head>
<body>
<div class="wrap">
  <h1>LanDrop · PC</h1>
  <div class="sub">Transferencia directa en red local</div>
  {screen_section}
  <div class="section">
    <div class="stitle">Archivos disponibles</div>
    {cards}
  </div>
  <div class="section">
    <div class="stitle">Enviar archivo a la PC</div>
    <input type="file" id="picker" multiple><br><br>
    <button class="btn" onclick="uploadFiles()">Enviar a la PC</button>
    <div id="status"></div>
  </div>
</div>
<script>
function uploadSingle(file, token, onProgress) {{
  return new Promise((resolve, reject) => {{
    const xhr = new XMLHttpRequest();
    xhr.open('POST', '/upload', true);
    xhr.setRequestHeader('X-File-Name', encodeURIComponent(file.name));
    xhr.setRequestHeader('X-Transfer-Token', token);
    xhr.upload.onprogress = (e) => {{
      if (e.lengthComputable) onProgress(Math.round((e.loaded / e.total) * 100));
    }};
    xhr.onload = () => xhr.status >= 200 && xhr.status < 300
      ? resolve()
      : reject(new Error('HTTP ' + xhr.status + ' ' + (xhr.responseText || '')));
    xhr.onerror = () => reject(new Error('Error de red en subida'));
    xhr.ontimeout = () => reject(new Error('Tiempo de espera agotado'));
    xhr.send(file);
  }});
}}
async function uploadFiles() {{
  const input = document.getElementById('picker');
  const status = document.getElementById('status');
  if (!input.files.length) {{ status.textContent = 'Selecciona al menos un archivo.'; return; }}
  for (const f of input.files) {{
    status.textContent = 'Esperando confirmación en la PC para ' + f.name + '...';
    let req;
    try {{
      req = await fetch('/api/request', {{
        method: 'POST',
        headers: {{
          'X-Device-Name': encodeURIComponent('Navegador Web'),
          'X-File-Name': encodeURIComponent(f.name),
          'X-File-Size': String(f.size)
        }}
      }});
    }} catch (e) {{
      status.textContent = 'Error conectando /api/request: ' + (e && e.message ? e.message : e);
      return;
    }}
    if (!req.ok) {{
      const msg = await req.text().catch(() => '');
      status.textContent = 'Rechazado en la PC (HTTP ' + req.status + '): ' + msg;
      return;
    }}
    const token = (await req.text()).trim();
    try {{
      await uploadSingle(f, token, (pct) => {{
        status.textContent = 'Enviando ' + f.name + ' (' + pct + '%)';
      }});
    }} catch (e) {{
      status.textContent = 'Error enviando ' + f.name + ': ' + (e && e.message ? e.message : e);
      return;
    }}
  }}
  status.textContent = '¡Enviado correctamente (100%)!';
  input.value = '';
}}
</script>
</body>
</html>"""
        data = page.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _serve_download(self, file_id):
        item = self.registry.find_file(file_id)
        if not item:
            self._send_text(404, "Archivo no disponible")
            return
        p: Path = item["path"]
        encoded = urllib.parse.quote(item["name"])
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Disposition", f"attachment; filename*=UTF-8''{encoded}")
        self.send_header("Content-Length", str(item["size"]))
        self.end_headers()
        with open(p, "rb") as f:
            while True:
                chunk = f.read(CHUNK_SIZE)
                if not chunk:
                    break
                self.wfile.write(chunk)

    def _receive_stream(self):
        token = self.headers.get("X-Transfer-Token")
        with self.registry.lock:
            target_dir = self.registry.approved_tokens.pop(token, None) if token else None
        if target_dir is None:
            self._send_text(403, "Transferencia no autorizada")
            return

        raw_name = self.headers.get("X-File-Name") or f"archivo_{int(time.time())}"
        decoded_name = urllib.parse.unquote_plus(raw_name)
        safe_name = "".join("_" if (c in '\\/:*?"<>|' or ord(c) < 32) else c for c in decoded_name)
        safe_name = safe_name.strip().rstrip(". ") or f"archivo_{int(time.time())}"

        try:
            target_dir = Path(target_dir)
            target_dir.mkdir(parents=True, exist_ok=True)
            length = int(self.headers.get("Content-Length", "-1"))
        except Exception:
            log_error(f"No se pudo preparar la carpeta de destino: {target_dir}")
            try:
                self._send_text(500, "No se pudo preparar la carpeta de destino")
            except Exception:
                pass
            return

        part_dest = target_dir / f".{safe_name}.{uuid.uuid4().hex[:6]}.part"
        total = 0
        last_pct = -1
        completed = False
        try:
            with open(part_dest, "wb") as out:
                if length >= 0:
                    remaining = length
                    while remaining > 0:
                        chunk = self.rfile.read(min(CHUNK_SIZE, remaining))
                        if not chunk:
                            break
                        out.write(chunk)
                        total += len(chunk)
                        remaining -= len(chunk)
                        if self.on_progress_callback and length > 0:
                            pct = int((total / length) * 100)
                            if pct != last_pct:
                                last_pct = pct
                                try:
                                    self.on_progress_callback(f"Recibiendo: {safe_name}", pct)
                                except Exception:
                                    log_error("callback de progreso")
                    completed = (total == length)
                else:
                    while True:
                        chunk = self.rfile.read(CHUNK_SIZE)
                        if not chunk:
                            break
                        out.write(chunk)
                        total += len(chunk)
                    completed = True
        except Exception:
            log_error(f"Error recibiendo {safe_name}")
            completed = False

        if not completed:
            try:
                part_dest.unlink(missing_ok=True)
            except Exception:
                pass
            try:
                self._send_text(400, "Transferencia incompleta")
            except Exception:
                pass
            return

        dest = target_dir / safe_name
        if dest.exists():
            dest = target_dir / f"{dest.stem}_{int(time.time())}{dest.suffix}"
        part_dest.replace(dest)

        self.registry.add_received(dest.name, total, dest)
        if self.on_received_callback:
            try:
                self.on_received_callback(dest.name, total)
            except Exception:
                log_error("callback de recepción")
        self._send_text(200, "OK")

    def _send_text(self, code, text):
        data = text.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


class ThreadedHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


class PeerDiscoveryListener(ServiceListener):
    def __init__(self, on_change):
        self.on_change = on_change
        self.peers = {}

    def add_service(self, zc, type_, name):
        info = zc.get_service_info(type_, name)
        if info and info.addresses:
            ip = socket.inet_ntoa(info.addresses[0])
            self.peers[name] = {
                "name": name.replace(f".{SERVICE_TYPE}", ""),
                "host": ip,
                "port": info.port,
            }
            self.on_change(list(self.peers.values()))

    def remove_service(self, zc, type_, name):
        if name in self.peers:
            del self.peers[name]
            self.on_change(list(self.peers.values()))

    def update_service(self, zc, type_, name):
        self.add_service(zc, type_, name)


class ScreenViewerWindow:
    def __init__(self, parent, host: str, port: int):
        self.win = tk.Toplevel(parent)
        self.win.title(f"LanDrop · Pantalla de {host}")
        self.win.geometry("900x540")
        self.win.configure(bg="#000000")
        self.running = True
        self.label = tk.Label(self.win, bg="#000000", fg="#8B93A7", text="Conectando a pantalla en vivo...")
        self.label.pack(fill="both", expand=True)
        self.photo = None
        self.win.protocol("WM_DELETE_WINDOW", self._close)
        threading.Thread(target=self._stream_loop, args=(host, port), daemon=True).start()

    def _stream_loop(self, host: str, port: int):
        try:
            conn = http.client.HTTPConnection(host, port, timeout=10)
            conn.request("GET", "/screen")
            resp = conn.getresponse()
            if resp.status != 200:
                self.win.after(0, lambda: self.label.config(text="El equipo remoto no está transmitiendo su pantalla."))
                return

            while self.running:
                content_length = -1
                while self.running:
                    line = resp.fp.readline().decode("ascii", errors="ignore").strip()
                    if not line:
                        if content_length > 0:
                            break
                        continue
                    if line.lower().startswith("content-length:"):
                        try:
                            content_length = int(line.split(":", 1)[1].strip())
                        except ValueError:
                            content_length = -1

                if content_length <= 0 or content_length > 8_000_000:
                    continue
                jpg = resp.fp.read(content_length)
                if len(jpg) != content_length:
                    break
                img = Image.open(io.BytesIO(jpg))
                self.win.after(0, lambda im=img: self._update_frame(im))
        except Exception as e:
            if self.running:
                self.win.after(0, lambda: self.label.config(text=f"Desconectado: {e}"))

    def _update_frame(self, img: Image.Image):
        if not self.running:
            return
        w = max(self.win.winfo_width(), 320)
        h = max(self.win.winfo_height(), 240)
        img.thumbnail((w, h), Image.BILINEAR)
        self.photo = ImageTk.PhotoImage(img)
        self.label.config(image=self.photo, text="")

    def _close(self):
        self.running = False
        self.win.destroy()


class RemoteBrowserWindow:
    def __init__(self, parent, host: str, port: int, label: str, session_tokens: dict):
        self.host = host
        self.port = port
        self.label = label
        self.session_tokens = session_tokens
        self.key = f"{host}:{port}"
        self.current_entries = []
        self.parent_path = None

        self.win = tk.Toplevel(parent)
        self.win.title(f"LanDrop · Explorar archivos de {label}")
        self.win.geometry("820x560")
        self.win.configure(bg="#0E1015")
        self.preview_photo = None

        top = tk.Frame(self.win, bg="#171A22")
        top.pack(fill="x", padx=12, pady=(12, 6))
        self.path_label = tk.Label(top, text="Solicitando autorización...", fg="#38BDF8", bg="#171A22", font=("Segoe UI", 9, "bold"))
        self.path_label.pack(side="left", fill="x", expand=True, padx=10, pady=8)
        self.up_btn = tk.Button(top, text="⬆ Subir", bg="#252A36", fg="#F3F5F8", relief="flat", command=self._go_up)
        self.up_btn.pack(side="right", padx=8, pady=6)

        self.roots_frame = tk.Frame(self.win, bg="#0E1015")
        self.roots_frame.pack(fill="x", padx=12, pady=(0, 6))

        main_split = tk.Frame(self.win, bg="#0E1015")
        main_split.pack(fill="both", expand=True, padx=12, pady=4)

        list_frame = tk.Frame(main_split, bg="#171A22")
        list_frame.pack(side="left", fill="both", expand=True, padx=(0, 8))
        self.listbox = tk.Listbox(
            list_frame,
            selectmode="extended",
            bg="#171A22",
            fg="#F3F5F8",
            selectbackground="#38BDF8",
            selectforeground="#0E1015",
            font=("Segoe UI", 10),
            relief="flat",
        )
        self.listbox.pack(side="left", fill="both", expand=True, padx=6, pady=6)
        sb = tk.Scrollbar(list_frame, command=self.listbox.yview)
        sb.pack(side="right", fill="y")
        self.listbox.config(yscrollcommand=sb.set)
        self.listbox.bind("<Double-Button-1>", self._on_double_click)
        self.listbox.bind("<<ListboxSelect>>", self._on_select_entry)

        preview_frame = tk.Frame(main_split, bg="#171A22", width=230)
        preview_frame.pack(side="right", fill="y")
        preview_frame.pack_propagate(False)
        tk.Label(preview_frame, text="VISTA PREVIA", fg="#8B93A7", bg="#171A22", font=("Segoe UI", 8, "bold")).pack(
            anchor="w", padx=10, pady=(10, 6)
        )
        self.preview_img_lbl = tk.Label(
            preview_frame,
            text="Selecciona una imagen o video",
            fg="#8B93A7",
            bg="#0E1015",
            font=("Segoe UI", 9),
            wraplength=190,
        )
        self.preview_img_lbl.pack(fill="both", expand=True, padx=10, pady=(0, 6))
        self.preview_meta_lbl = tk.Label(preview_frame, text="", fg="#F3F5F8", bg="#171A22", font=("Segoe UI", 8), wraplength=200)
        self.preview_meta_lbl.pack(anchor="w", padx=10, pady=(0, 10))

        bottom = tk.Frame(self.win, bg="#0E1015")
        bottom.pack(fill="x", padx=12, pady=(6, 12))
        self.status_lbl = tk.Label(bottom, text="", fg="#2ED573", bg="#0E1015", font=("Segoe UI", 9))
        self.status_lbl.pack(anchor="w")
        self.pbar = ttk.Progressbar(bottom, mode="determinate", maximum=100)
        self.pbar.pack(fill="x", pady=(4, 8))
        tk.Button(
            bottom,
            text="Copiar seleccionados a esta PC...",
            bg="#2ED573",
            fg="#0E1015",
            font=("Segoe UI", 10, "bold"),
            relief="flat",
            cursor="hand2",
            command=self._copy_selected,
        ).pack(fill="x", ipady=4)

        threading.Thread(target=self._connect_and_load, args=(None,), daemon=True).start()

    def _request_token(self):
        conn = http.client.HTTPConnection(self.host, self.port, timeout=65)
        headers = {
            "X-Device-Name": urllib.parse.quote(socket.gethostname()),
            "Connection": "close",
        }
        conn.request("POST", "/api/browse/request", headers=headers)
        resp = conn.getresponse()
        body = resp.read().decode("utf-8", errors="ignore").strip()
        conn.close()
        return body if 200 <= resp.status < 300 else None

    def _connect_and_load(self, path):
        try:
            token = self.session_tokens.get(self.key)
            if not token:
                self.win.after(0, lambda: self.path_label.config(text=f"Esperando autorización en {self.label}..."))
                token = self._request_token()
                if not token:
                    self.win.after(0, lambda: self.path_label.config(text="Acceso rechazado por el equipo remoto.", fg="#FF4757"))
                    return
                self.session_tokens[self.key] = token

            q = f"?path={urllib.parse.quote(path)}" if path else ""
            conn = http.client.HTTPConnection(self.host, self.port, timeout=20)
            conn.request("GET", f"/api/browse/list{q}", headers={"X-Browse-Token": token, "Connection": "close"})
            resp = conn.getresponse()
            if resp.status == 403:
                conn.close()
                self.session_tokens.pop(self.key, None)
                token = self._request_token()
                if not token:
                    self.win.after(0, lambda: self.path_label.config(text="Acceso rechazado.", fg="#FF4757"))
                    return
                self.session_tokens[self.key] = token
                conn = http.client.HTTPConnection(self.host, self.port, timeout=20)
                conn.request("GET", f"/api/browse/list{q}", headers={"X-Browse-Token": token, "Connection": "close"})
                resp = conn.getresponse()

            data = json.loads(resp.read().decode("utf-8"))
            conn.close()
            self.win.after(0, lambda: self._render_listing(data))
        except Exception as e:
            self.win.after(0, lambda: self.path_label.config(text=f"Error: {e}", fg="#FF4757"))

    def _render_listing(self, data):
        self.path_label.config(text=data.get("currentPath", ""), fg="#38BDF8")
        self.parent_path = data.get("parentPath")
        self.up_btn.config(state="normal" if self.parent_path else "disabled")

        for w in self.roots_frame.winfo_children():
            w.destroy()
        for r in data.get("roots", []):
            tk.Button(
                self.roots_frame,
                text=r["name"],
                bg="#252A36",
                fg="#F3F5F8",
                font=("Segoe UI", 8),
                relief="flat",
                command=lambda p=r["path"]: threading.Thread(target=self._connect_and_load, args=(p,), daemon=True).start(),
            ).pack(side="left", padx=(0, 4))

        self.current_entries = data.get("entries", [])
        self.listbox.delete(0, "end")
        for entry in self.current_entries:
            icon = "📁" if entry["isDir"] else "📄"
            size_txt = "" if entry["isDir"] else f"  ({format_bytes(entry.get('size', 0))})"
            self.listbox.insert("end", f"{icon} {entry['name']}{size_txt}")

    def _go_up(self):
        if self.parent_path:
            threading.Thread(target=self._connect_and_load, args=(self.parent_path,), daemon=True).start()

    def _on_select_entry(self, _event):
        sel = self.listbox.curselection()
        if not sel:
            return
        entry = self.current_entries[sel[-1]]
        if entry["isDir"]:
            self.preview_img_lbl.config(image="", text="Carpeta")
            self.preview_meta_lbl.config(text=entry["name"])
            return
        self.preview_meta_lbl.config(text=f"{entry['name']}\n{format_bytes(entry.get('size', 0))}")
        ext = os.path.splitext(entry["name"])[1].lower()
        if ext in {".jpg", ".jpeg", ".png", ".webp", ".bmp", ".gif", ".heic", ".mp4", ".mkv", ".mov", ".avi", ".webm", ".3gp", ".m4v"}:
            self.preview_img_lbl.config(image="", text="Cargando miniatura...")
            threading.Thread(target=self._load_preview, args=(entry["path"],), daemon=True).start()
        else:
            self.preview_img_lbl.config(image="", text="Sin vista previa")

    def _load_preview(self, remote_path):
        token = self.session_tokens.get(self.key)
        if not token:
            return
        try:
            q = urllib.parse.quote(remote_path)
            conn = http.client.HTTPConnection(self.host, self.port, timeout=8)
            conn.request("GET", f"/api/browse/thumb?path={q}", headers={"X-Browse-Token": token, "Connection": "close"})
            resp = conn.getresponse()
            data = resp.read()
            conn.close()
            if not (200 <= resp.status < 300) or not data:
                self.win.after(0, lambda: self.preview_img_lbl.config(image="", text="Sin vista previa"))
                return
            im = Image.open(io.BytesIO(data))
            im.thumbnail((200, 200), Image.BILINEAR)
            self.win.after(0, lambda img=im: self._show_preview_image(img))
        except Exception:
            self.win.after(0, lambda: self.preview_img_lbl.config(image="", text="Sin vista previa"))

    def _show_preview_image(self, img):
        self.preview_photo = ImageTk.PhotoImage(img)
        self.preview_img_lbl.config(image=self.preview_photo, text="")

    def _on_double_click(self, _event):
        sel = self.listbox.curselection()
        if not sel:
            return
        entry = self.current_entries[sel[0]]
        if entry["isDir"]:
            threading.Thread(target=self._connect_and_load, args=(entry["path"],), daemon=True).start()

    def _copy_selected(self):
        indices = self.listbox.curselection()
        files = [self.current_entries[i] for i in indices if not self.current_entries[i]["isDir"]]
        if not files:
            self.status_lbl.config(text="Selecciona uno o más archivos (no carpetas).", fg="#FBBF24")
            return
        dest_dir = filedialog.askdirectory(initialdir=str(DEFAULT_DOWNLOAD_DIR), title="Elegir carpeta donde guardar")
        if not dest_dir:
            return
        threading.Thread(target=self._download_worker, args=(files, Path(dest_dir)), daemon=True).start()

    def _download_worker(self, files, dest_dir: Path):
        token = self.session_tokens.get(self.key)
        if not token:
            return
        dest_dir.mkdir(parents=True, exist_ok=True)
        for idx, f in enumerate(files, start=1):
            name = f["name"]
            self.win.after(0, lambda n=name, i=idx, tot=len(files): self.status_lbl.config(
                text=f"Copiando ({i}/{tot}): {n}", fg="#38BDF8"
            ))
            try:
                q = urllib.parse.quote(f["path"])
                conn = http.client.HTTPConnection(self.host, self.port, timeout=300)
                conn.request("GET", f"/api/browse/download?path={q}", headers={"X-Browse-Token": token, "Connection": "close"})
                resp = conn.getresponse()
                if not (200 <= resp.status < 300):
                    conn.close()
                    continue
                total = int(resp.getheader("Content-Length") or f.get("size", 0))
                out_path = dest_dir / name
                if out_path.exists():
                    out_path = dest_dir / f"{out_path.stem}_{int(time.time())}{out_path.suffix}"
                got = 0
                with open(out_path, "wb") as out:
                    while True:
                        chunk = resp.read(CHUNK_SIZE)
                        if not chunk:
                            break
                        out.write(chunk)
                        got += len(chunk)
                        if total > 0:
                            pct = int((got / total) * 100)
                            self.win.after(0, lambda p=pct: self.pbar.config(value=p))
                conn.close()
            except Exception as e:
                self.win.after(0, lambda err=e: self.status_lbl.config(text=f"Error: {err}", fg="#FF4757"))
                return
        self.win.after(0, lambda: (
            self.pbar.config(value=100),
            self.status_lbl.config(text=f"✓ {len(files)} archivo(s) copiados en {dest_dir}", fg="#2ED573"),
        ))


class LanDropApp:
    def __init__(self, root: tk.Tk):
        self.root = root
        self.root.title("LanDrop · PC")
        self.root.geometry("580x860")
        self.root.configure(bg="#0E1015")

        self.registry = SharedRegistry()
        self.trust_store = TrustStore()
        self.ui_queue = queue.Queue()
        self.local_ip = get_best_local_ip()
        self.client_browse_tokens = {}  # "host:port" -> token (en memoria por sesión)
        self.cancel_transfer = threading.Event()

        self._build_ui()
        self._start_services()
        self.root.after(100, self._poll_queue)
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)

    def _build_ui(self):
        bg = "#0E1015"
        card = "#171A22"
        fg = "#F3F5F8"
        muted = "#8B93A7"
        accent = "#38BDF8"

        header = tk.Frame(self.root, bg=bg)
        header.pack(fill="x", padx=20, pady=(14, 6))
        tk.Label(header, text="LANDROP", fg=fg, bg=bg, font=("Segoe UI", 16, "bold")).pack()
        tk.Label(
            header,
            text=f"Red local · http://{self.local_ip}:{PORT}",
            fg=accent,
            bg=bg,
            font=("Segoe UI", 10),
        ).pack(pady=(2, 0))

        send_card = tk.Frame(self.root, bg=card, highlightbackground="#262B38", highlightthickness=1)
        send_card.pack(fill="x", padx=20, pady=5)
        tk.Label(send_card, text="1. ARCHIVOS A ENVIAR", fg=muted, bg=card, font=("Segoe UI", 9, "bold")).pack(
            anchor="w", padx=14, pady=(10, 6)
        )
        tk.Button(
            send_card,
            text="Elegir archivos",
            bg=accent,
            fg=bg,
            font=("Segoe UI", 10, "bold"),
            relief="flat",
            cursor="hand2",
            command=self._pick_files,
        ).pack(fill="x", padx=14, pady=(0, 8))
        self.files_label = tk.Label(
            send_card, text="Ningún archivo seleccionado", fg=muted, bg=card, font=("Segoe UI", 9), justify="left"
        )
        self.files_label.pack(anchor="w", padx=14, pady=(0, 10))

        peers_card = tk.Frame(self.root, bg=card, highlightbackground="#262B38", highlightthickness=1)
        peers_card.pack(fill="x", padx=20, pady=5)
        tk.Label(
            peers_card,
            text="2. CONEXIÓN POR IP MANUAL O DETECTADOS",
            fg=muted,
            bg=card,
            font=("Segoe UI", 9, "bold"),
        ).pack(anchor="w", padx=14, pady=(10, 6))

        ip_row = tk.Frame(peers_card, bg=card)
        ip_row.pack(fill="x", padx=14, pady=(0, 8))
        self.manual_ip_var = tk.StringVar()
        ip_entry = tk.Entry(
            ip_row,
            textvariable=self.manual_ip_var,
            bg="#0E1015",
            fg=fg,
            insertbackground=fg,
            relief="flat",
            font=("Segoe UI", 10),
        )
        ip_entry.pack(side="left", fill="x", expand=True, ipady=6, padx=(0, 6))
        tk.Button(
            ip_row,
            text="Enviar",
            bg=accent,
            fg=bg,
            font=("Segoe UI", 9, "bold"),
            relief="flat",
            cursor="hand2",
            command=self._send_to_manual_ip,
        ).pack(side="left", padx=(0, 4))
        tk.Button(
            ip_row,
            text="Explorar",
            bg="#2ED573",
            fg=bg,
            font=("Segoe UI", 9, "bold"),
            relief="flat",
            cursor="hand2",
            command=self._browse_manual_ip,
        ).pack(side="left", padx=(0, 4))
        tk.Button(
            ip_row,
            text="Pantalla",
            bg="#252A36",
            fg=fg,
            font=("Segoe UI", 9, "bold"),
            relief="flat",
            cursor="hand2",
            command=self._watch_manual_ip,
        ).pack(side="left")

        self.peers_frame = tk.Frame(peers_card, bg=card)
        self.peers_frame.pack(fill="x", padx=14, pady=(0, 10))
        self._render_peers([])

        screen_card = tk.Frame(self.root, bg=card, highlightbackground="#262B38", highlightthickness=1)
        screen_card.pack(fill="x", padx=20, pady=5)
        tk.Label(
            screen_card,
            text="3. TRANSMITIR PANTALLA DE ESTA PC (SIN INTERNET)",
            fg=muted,
            bg=card,
            font=("Segoe UI", 9, "bold"),
        ).pack(anchor="w", padx=14, pady=(10, 6))
        self.share_screen_btn = tk.Button(
            screen_card,
            text="Compartir mi pantalla",
            bg="#252A36",
            fg=fg,
            font=("Segoe UI", 10, "bold"),
            relief="flat",
            cursor="hand2",
            command=self._toggle_share_screen,
        )
        self.share_screen_btn.pack(fill="x", padx=14, pady=(0, 10))

        prog_card = tk.Frame(self.root, bg=bg)
        prog_card.pack(fill="x", padx=20, pady=4)
        prog_top = tk.Frame(prog_card, bg=bg)
        prog_top.pack(fill="x")
        self.status_label = tk.Label(prog_top, text="", fg="#2ED573", bg=bg, font=("Segoe UI", 10, "bold"))
        self.status_label.pack(side="left", anchor="w")
        self.cancel_btn = tk.Button(
            prog_top,
            text="Cancelar",
            bg="#FF4757",
            fg="#FFFFFF",
            font=("Segoe UI", 8, "bold"),
            relief="flat",
            cursor="hand2",
            command=self._cancel_transfer,
            state="disabled",
        )
        self.cancel_btn.pack(side="right")
        self.progress_bar = ttk.Progressbar(prog_card, mode="determinate", maximum=100)
        self.progress_bar.pack(fill="x", pady=(4, 2))

        qr_card = tk.Frame(self.root, bg=card, highlightbackground="#262B38", highlightthickness=1)
        qr_card.pack(fill="both", expand=True, padx=20, pady=(5, 14))
        tk.Label(
            qr_card,
            text="4. CÓDIGO QR Y ARCHIVOS RECIBIDOS",
            fg=muted,
            bg=card,
            font=("Segoe UI", 9, "bold"),
        ).pack(anchor="w", padx=14, pady=(10, 8))

        bottom_row = tk.Frame(qr_card, bg=card)
        bottom_row.pack(fill="both", expand=True, padx=14, pady=(0, 10))

        qr_img = qrcode.make(f"http://{self.local_ip}:{PORT}").resize((150, 150))
        self.qr_photo = ImageTk.PhotoImage(qr_img)
        tk.Label(bottom_row, image=self.qr_photo, bg="white", bd=6).pack(side="left", anchor="n")

        right_col = tk.Frame(bottom_row, bg=card)
        right_col.pack(side="left", fill="both", expand=True, padx=(14, 0))
        tk.Label(
            right_col,
            text="Recibidos:",
            fg=fg,
            bg=card,
            font=("Segoe UI", 9, "bold"),
        ).pack(anchor="w")
        self.received_list = tk.Label(
            right_col,
            text="Ninguno aún",
            fg=muted,
            bg=card,
            font=("Segoe UI", 9),
            justify="left",
            anchor="nw",
        )
        self.received_list.pack(fill="both", expand=True, pady=(4, 6))

        btn_row = tk.Frame(right_col, bg=card)
        btn_row.pack(anchor="w")
        tk.Button(
            btn_row,
            text="Abrir carpeta",
            bg="#252A36",
            fg=fg,
            font=("Segoe UI", 9),
            relief="flat",
            cursor="hand2",
            command=self._open_downloads,
        ).pack(side="left", padx=(0, 6))
        tk.Button(
            btn_row,
            text="Limpiar permisos",
            bg="#252A36",
            fg=muted,
            font=("Segoe UI", 9),
            relief="flat",
            cursor="hand2",
            command=self._clear_trust,
        ).pack(side="left")

    def _ask_browse_sync(self, sender_ip, device_name):
        event = threading.Event()
        result_box = {"accepted": False}

        def show_dialog():
            dlg = tk.Toplevel(self.root)
            dlg.title("Autorizar acceso a archivos")
            dlg.geometry("420x210")
            dlg.configure(bg="#171A22")
            bring_to_front(dlg)

            tk.Label(dlg, text="¿Autorizar acceso a tus archivos?", fg="#F3F5F8", bg="#171A22", font=("Segoe UI", 12, "bold")).pack(
                anchor="w", padx=18, pady=(16, 6)
            )
            tk.Label(dlg, text=f"Equipo: {device_name} ({sender_ip})", fg="#38BDF8", bg="#171A22", font=("Segoe UI", 9, "bold")).pack(
                anchor="w", padx=18
            )
            tk.Label(
                dlg,
                text="Podrá explorar tus carpetas y elegir archivos para copiar.\nEste permiso queda activo solo mientras LanDrop siga abierto.",
                fg="#8B93A7",
                bg="#171A22",
                font=("Segoe UI", 9),
                justify="left",
            ).pack(anchor="w", padx=18, pady=(6, 14))

            actions = tk.Frame(dlg, bg="#171A22")
            actions.pack(fill="x", padx=18, pady=(0, 14))

            def finish(acc):
                result_box["accepted"] = acc
                dlg.destroy()
                event.set()

            tk.Button(
                actions, text="Rechazar", bg="#252A36", fg="#8B93A7", relief="flat", command=lambda: finish(False)
            ).pack(side="left")
            tk.Button(
                actions,
                text="Autorizar sesión",
                bg="#2ED573",
                fg="#0E1015",
                font=("Segoe UI", 9, "bold"),
                relief="flat",
                command=lambda: finish(True),
            ).pack(side="right", ipadx=10)

            dlg.protocol("WM_DELETE_WINDOW", lambda: finish(False))

        self.root.after(0, show_dialog)
        event.wait(timeout=60)
        return result_box["accepted"]

    def _ask_approval_sync(self, sender_ip, device_name, file_name, file_size):
        event = threading.Event()
        result_box = {"accepted": False, "folder": str(DEFAULT_DOWNLOAD_DIR), "policy": "ASK"}

        def show_dialog():
            dlg = tk.Toplevel(self.root)
            dlg.title("Confirmar archivo entrante")
            dlg.geometry("420x290")
            dlg.configure(bg="#171A22")
            bring_to_front(dlg)

            tk.Label(dlg, text="¿Aceptar archivo entrante?", fg="#F3F5F8", bg="#171A22", font=("Segoe UI", 12, "bold")).pack(
                anchor="w", padx=18, pady=(16, 6)
            )
            tk.Label(dlg, text=f"De: {device_name} ({sender_ip})", fg="#38BDF8", bg="#171A22", font=("Segoe UI", 9, "bold")).pack(
                anchor="w", padx=18
            )
            tk.Label(
                dlg,
                text=f"{file_name} · {format_bytes(file_size)}",
                fg="#F3F5F8",
                bg="#171A22",
                font=("Segoe UI", 10),
            ).pack(anchor="w", padx=18, pady=(4, 10))

            folder_var = tk.StringVar(value=str(DEFAULT_DOWNLOAD_DIR))
            frow = tk.Frame(dlg, bg="#171A22")
            frow.pack(fill="x", padx=18, pady=(0, 8))
            tk.Label(frow, textvariable=folder_var, fg="#8B93A7", bg="#0E1015", font=("Segoe UI", 8), anchor="w").pack(
                side="left", fill="x", expand=True, ipady=5, padx=(0, 6)
            )

            def pick_folder():
                d = filedialog.askdirectory(initialdir=folder_var.get())
                if d:
                    folder_var.set(d)

            tk.Button(frow, text="Carpeta...", bg="#252A36", fg="#F3F5F8", relief="flat", command=pick_folder).pack(side="right")

            trust_var = tk.BooleanVar(value=False)
            tk.Checkbutton(
                dlg,
                text="Confiar siempre en este dispositivo (no volver a preguntar)",
                variable=trust_var,
                bg="#171A22",
                fg="#F3F5F8",
                selectcolor="#0E1015",
                activebackground="#171A22",
                activeforeground="#F3F5F8",
                font=("Segoe UI", 9),
            ).pack(anchor="w", padx=14, pady=(2, 10))

            actions = tk.Frame(dlg, bg="#171A22")
            actions.pack(fill="x", padx=18, pady=(4, 14))

            def finish(acc, pol):
                result_box["accepted"] = acc
                result_box["folder"] = folder_var.get()
                result_box["policy"] = pol
                dlg.destroy()
                event.set()

            tk.Button(
                actions, text="Bloquear", bg="#FF4757", fg="white", relief="flat", command=lambda: finish(False, "BLOCKED")
            ).pack(side="left")
            tk.Button(
                actions, text="Rechazar", bg="#252A36", fg="#8B93A7", relief="flat", command=lambda: finish(False, "ASK")
            ).pack(side="left", padx=8)
            tk.Button(
                actions,
                text="Aceptar",
                bg="#2ED573",
                fg="#0E1015",
                font=("Segoe UI", 9, "bold"),
                relief="flat",
                command=lambda: finish(True, "TRUSTED" if trust_var.get() else "ASK"),
            ).pack(side="right", ipadx=12)

            dlg.protocol("WM_DELETE_WINDOW", lambda: finish(False, "ASK"))

        self.root.after(0, show_dialog)
        event.wait(timeout=60)
        return result_box["accepted"], result_box["folder"], result_box["policy"]

    def _start_services(self):
        LanDropHttpHandler.registry = self.registry
        LanDropHttpHandler.trust_store = self.trust_store
        LanDropHttpHandler.ask_approval_callback = self._ask_approval_sync
        LanDropHttpHandler.ask_browse_callback = self._ask_browse_sync
        # IMPORTANTE: staticmethod. Una lambda asignada como atributo de clase se convierte en
        # método ligado (recibe 'self' extra) y fallaba con TypeError al recibir archivos.
        LanDropHttpHandler.on_received_callback = staticmethod(lambda n, s: self.ui_queue.put(("received", n, s)))
        LanDropHttpHandler.on_progress_callback = staticmethod(lambda lbl, pct: self.ui_queue.put(("progress", lbl, pct)))
        self.httpd = ThreadedHTTPServer(("0.0.0.0", PORT), LanDropHttpHandler)
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

        self.zc = Zeroconf()
        hostname = socket.gethostname().split(".")[0] or "PC-Windows"
        info = ServiceInfo(
            SERVICE_TYPE,
            f"LanDrop-{hostname}.{SERVICE_TYPE}",
            addresses=[socket.inet_aton(self.local_ip)],
            port=PORT,
            properties={"platform": "windows"},
        )
        self.zc.register_service(info)
        self.service_info = info
        self.mdns_peers = {}
        self.udp_peers = {}
        self.listener = PeerDiscoveryListener(self._on_mdns_peers)
        self.browser = ServiceBrowser(self.zc, SERVICE_TYPE, self.listener)
        self.udp_running = True
        threading.Thread(target=self._udp_listen_loop, daemon=True).start()
        threading.Thread(target=self._udp_broadcast_loop, args=(f"LanDrop-{hostname}",), daemon=True).start()

    def _on_mdns_peers(self, peers):
        self.mdns_peers = {f"{p['host']}:{p['port']}": p for p in peers}
        self._emit_merged_peers()

    def _emit_merged_peers(self):
        now = time.monotonic()
        merged = dict(self.mdns_peers)
        for k, (p, ts) in list(self.udp_peers.items()):
            if now - ts > 25:
                self.udp_peers.pop(k, None)
            elif k not in merged:
                merged[k] = p
        self.ui_queue.put(("peers", list(merged.values())))

    def _udp_listen_loop(self):
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.bind(("", UDP_DISCOVERY_PORT))
            sock.settimeout(2.0)
            self.udp_sock = sock
            while self.udp_running:
                try:
                    data, addr = sock.recvfrom(1024)
                    msg = data.decode("utf-8", errors="ignore").strip()
                    if msg.startswith("LANDROP_HELLO|"):
                        parts = msg.split("|")
                        name = parts[1] if len(parts) > 1 and parts[1] else addr[0]
                        port = int(parts[2]) if len(parts) > 2 and parts[2].isdigit() else PORT
                        ip = addr[0]
                        if ip != self.local_ip:
                            self.udp_peers[f"{ip}:{port}"] = ({"name": name, "host": ip, "port": port}, time.monotonic())
                            self._emit_merged_peers()
                except socket.timeout:
                    continue
                except Exception:
                    break
        except Exception:
            pass

    def _udp_broadcast_loop(self, name):
        payload = f"LANDROP_HELLO|{name}|{PORT}".encode("utf-8")
        while self.udp_running:
            try:
                sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                sock.sendto(payload, ("255.255.255.255", UDP_DISCOVERY_PORT))
                parts = self.local_ip.split(".")
                if len(parts) == 4:
                    sock.sendto(payload, (f"{parts[0]}.{parts[1]}.{parts[2]}.255", UDP_DISCOVERY_PORT))
                sock.close()
            except Exception:
                pass
            time.sleep(3)

    def _poll_queue(self):
        try:
            while True:
                msg = self.ui_queue.get_nowait()
                if msg[0] == "peers":
                    self._render_peers(msg[1])
                elif msg[0] == "received":
                    self._refresh_received()
                    self.status_label.config(text=f"✓ Recibido: {msg[1]} (100%)", fg="#2ED573")
                    self.progress_bar["value"] = 100
                elif msg[0] == "progress":
                    self.status_label.config(text=f"{msg[1]} ({msg[2]}%)", fg="#38BDF8")
                    self.progress_bar["value"] = msg[2]
                elif msg[0] == "status":
                    self.status_label.config(text=msg[1], fg=msg[2])
        except queue.Empty:
            pass
        self.root.after(100, self._poll_queue)

    def _render_peers(self, peers):
        for w in self.peers_frame.winfo_children():
            w.destroy()
        filtered = [p for p in peers if p["host"] != self.local_ip]
        if not filtered:
            tk.Label(
                self.peers_frame,
                text="Si no aparece automático, escribe arriba la IP del equipo.",
                fg="#8B93A7",
                bg="#171A22",
                font=("Segoe UI", 9),
            ).pack(anchor="w")
            return
        for peer in filtered:
            row = tk.Frame(self.peers_frame, bg="#1F2430")
            row.pack(fill="x", pady=3)
            tk.Label(
                row,
                text=f"{peer['name']} ({peer['host']})",
                fg="#F3F5F8",
                bg="#1F2430",
                font=("Segoe UI", 9, "bold"),
            ).pack(side="left", padx=8, pady=6)
            tk.Button(
                row,
                text="Ver pantalla",
                bg="#252A36",
                fg="#F3F5F8",
                font=("Segoe UI", 8, "bold"),
                relief="flat",
                cursor="hand2",
                command=lambda p=peer: ScreenViewerWindow(self.root, p["host"], p["port"]),
            ).pack(side="right", padx=(0, 6), pady=4)
            tk.Button(
                row,
                text="Explorar",
                bg="#38BDF8",
                fg="#0E1015",
                font=("Segoe UI", 8, "bold"),
                relief="flat",
                cursor="hand2",
                command=lambda p=peer: RemoteBrowserWindow(self.root, p["host"], p["port"], p["name"], self.client_browse_tokens),
            ).pack(side="right", padx=(0, 4), pady=4)
            tk.Button(
                row,
                text="Enviar →",
                bg="#2ED573",
                fg="#0E1015",
                font=("Segoe UI", 8, "bold"),
                relief="flat",
                cursor="hand2",
                command=lambda p=peer: self._send_to_peer(p),
            ).pack(side="right", padx=6, pady=4)

    def _parse_manual_host(self):
        raw = self.manual_ip_var.get().strip().replace("http://", "").replace("https://", "").split("/")[0]
        if not raw:
            return None
        parts = raw.split(":")
        host = parts[0].strip()
        port = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else PORT
        return host, port

    def _send_to_manual_ip(self):
        parsed = self._parse_manual_host()
        if not parsed:
            self.status_label.config(text="Escribe una IP válida primero.", fg="#FBBF24")
            return
        self._send_to_peer({"name": parsed[0], "host": parsed[0], "port": parsed[1]})

    def _browse_manual_ip(self):
        parsed = self._parse_manual_host()
        if not parsed:
            self.status_label.config(text="Escribe una IP válida primero.", fg="#FBBF24")
            return
        RemoteBrowserWindow(self.root, parsed[0], parsed[1], parsed[0], self.client_browse_tokens)

    def _watch_manual_ip(self):
        parsed = self._parse_manual_host()
        if not parsed:
            self.status_label.config(text="Escribe una IP válida primero.", fg="#FBBF24")
            return
        ScreenViewerWindow(self.root, parsed[0], parsed[1])

    def _toggle_share_screen(self):
        self.registry.sharing_screen = not self.registry.sharing_screen
        if self.registry.sharing_screen:
            self.share_screen_btn.config(text="Detener transmisión de pantalla", bg="#FF4757", fg="#FFFFFF")
            self.status_label.config(text=f"Transmitiendo pantalla en {self.local_ip}:{PORT}", fg="#2ED573")
        else:
            self.share_screen_btn.config(text="Compartir mi pantalla", bg="#252A36", fg="#F3F5F8")
            self.status_label.config(text="Transmisión detenida", fg="#8B93A7")

    def _pick_files(self):
        paths = filedialog.askopenfilenames(title="Selecciona archivos para enviar")
        if paths:
            items = self.registry.set_files(paths)
            names = "\n".join(f"• {i['name']} ({format_bytes(i['size'])})" for i in items[:4])
            if len(items) > 4:
                names += f"\n... y {len(items) - 4} más"
            self.files_label.config(text=names, fg="#F3F5F8")

    def _cancel_transfer(self):
        self.cancel_transfer.set()
        self.cancel_btn.config(state="disabled")
        self.status_label.config(text="Envío cancelado", fg="#FF4757")

    def _send_to_peer(self, peer):
        files = self.registry.get_files()
        if not files:
            self.status_label.config(text="Primero elige al menos un archivo.", fg="#FBBF24")
            return
        self.cancel_transfer.clear()
        self.cancel_btn.config(state="normal")
        self.progress_bar["value"] = 0
        threading.Thread(target=self._send_worker, args=(peer, files), daemon=True).start()

    def _send_worker(self, peer, files):
        try:
            for idx, item in enumerate(files, start=1):
                sent_ok = False
                attempt = 0
                while not self.cancel_transfer.is_set() and not sent_ok:
                    attempt += 1
                    try:
                        msg_wait = (
                            f"Esperando confirmación en {peer['name']} ({item['name']})..."
                            if attempt == 1
                            else f"Reconectando con {peer['name']} (intento {attempt}): {item['name']}"
                        )
                        self.ui_queue.put(("status", msg_wait, "#38BDF8"))
                        req_conn = http.client.HTTPConnection(peer["host"], peer["port"], timeout=65)
                        req_headers = {
                            "X-Device-Name": urllib.parse.quote(socket.gethostname()),
                            "X-File-Name": urllib.parse.quote(item["name"]),
                            "X-File-Size": str(item["size"]),
                            "Connection": "close",
                        }
                        req_conn.request("POST", "/api/request", body=b"", headers=req_headers)
                        req_resp = req_conn.getresponse()
                        token = req_resp.read().decode("utf-8", errors="ignore").strip()
                        req_conn.close()

                        if req_resp.status == 403:
                            self.ui_queue.put(("status", f"Envío rechazado por {peer['name']}", "#FF4757"))
                            return
                        if not (200 <= req_resp.status < 300):
                            raise RuntimeError(f"HTTP {req_resp.status}")

                        self.ui_queue.put(("progress", f"Enviando ({idx}/{len(files)}): {item['name']}", 0))
                        conn = http.client.HTTPConnection(peer["host"], peer["port"], timeout=300)
                        headers = {
                            "Content-Type": "application/octet-stream",
                            "Content-Length": str(item["size"]),
                            "X-File-Name": urllib.parse.quote(item["name"]),
                            "X-Transfer-Token": token,
                            "Connection": "close",
                        }
                        conn.putrequest("POST", "/api/send")
                        for k, v in headers.items():
                            conn.putheader(k, v)
                        conn.endheaders()

                        sent = 0
                        last_pct = -1
                        total = max(item["size"], 1)
                        with open(item["path"], "rb") as f:
                            while not self.cancel_transfer.is_set():
                                chunk = f.read(CHUNK_SIZE)
                                if not chunk:
                                    break
                                conn.send(chunk)
                                sent += len(chunk)
                                pct = int((sent / total) * 100)
                                if pct != last_pct:
                                    last_pct = pct
                                    self.ui_queue.put(("progress", f"Enviando: {item['name']}", pct))

                        if self.cancel_transfer.is_set():
                            conn.close()
                            self.ui_queue.put(("status", "Envío cancelado", "#FF4757"))
                            return

                        resp = conn.getresponse()
                        resp.read()
                        conn.close()
                        if not (200 <= resp.status < 300):
                            raise RuntimeError(f"HTTP {resp.status}")
                        sent_ok = True
                    except Exception as e:
                        log_error(f"Error enviando {item['name']}")
                        if self.cancel_transfer.is_set():
                            self.ui_queue.put(("status", "Envío cancelado", "#FF4757"))
                            return
                        self.ui_queue.put(("status", f"Reconectando {item['name']} ({type(e).__name__}: {e})...", "#FBBF24"))
                        self.cancel_transfer.wait(2.5)

            if not self.cancel_transfer.is_set():
                self.ui_queue.put(("progress", f"¡Enviado a {peer['name']}!", 100))
                self.ui_queue.put(("status", f"✓ Enviado (100%) a {peer['name']}", "#2ED573"))
        finally:
            self.root.after(0, lambda: self.cancel_btn.config(state="disabled"))

    def _refresh_received(self):
        with self.registry.lock:
            items = list(self.registry.received[:6])
        txt = "\n".join(f"• {i['name']} ({format_bytes(i['size'])})" for i in items) or "Ninguno aún"
        self.received_list.config(text=txt, fg="#2ED573" if items else "#8B93A7")

    def _open_downloads(self):
        DEFAULT_DOWNLOAD_DIR.mkdir(parents=True, exist_ok=True)
        if os.name == "nt":
            os.startfile(DEFAULT_DOWNLOAD_DIR)
        else:
            webbrowser.open(DEFAULT_DOWNLOAD_DIR.as_uri())

    def _clear_trust(self):
        self.trust_store.clear()
        with self.registry.lock:
            self.registry.session_browse_tokens.clear()
            self.registry.valid_browse_tokens.clear()
        self.client_browse_tokens.clear()
        self.status_label.config(text="Permisos de dispositivos y sesiones restablecidos", fg="#38BDF8")

    def _on_close(self):
        self.registry.sharing_screen = False
        self.udp_running = False
        try:
            self.udp_sock.close()
        except Exception:
            pass
        try:
            self.zc.unregister_service(self.service_info)
            self.zc.close()
        except Exception:
            pass
        try:
            self.httpd.shutdown()
        except Exception:
            pass
        self.root.destroy()


if __name__ == "__main__":
    root = tk.Tk()
    LanDropApp(root)
    root.mainloop()
