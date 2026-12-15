import html
import http.client
import http.server
import io
import os
import queue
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
CHUNK_SIZE = 128 * 1024
SERVICE_TYPE = "_landrop._tcp.local."
DOWNLOAD_DIR = Path.home() / "Downloads" / "LanDrop"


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


class SharedRegistry:
    def __init__(self):
        self.lock = threading.Lock()
        self.files = []
        self.received = []
        self.sharing_screen = False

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


class LanDropHttpHandler(http.server.BaseHTTPRequestHandler):
    registry: SharedRegistry = None
    on_received_callback = None
    on_progress_callback = None

    def log_message(self, format, *args):
        pass

    def do_GET(self):
        if self.path == "/":
            self._serve_portal()
        elif self.path == "/screen":
            self._serve_screen_mjpeg()
        elif self.path.startswith("/download/"):
            file_id = self.path[len("/download/"):]
            self._serve_download(file_id)
        else:
            self._send_text(404, "Ruta no encontrada")

    def do_POST(self):
        if self.path in ("/api/send", "/upload"):
            self._receive_stream()
        else:
            self._send_text(404, "Ruta no encontrada")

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
        if not files:
            files_html = '<p class="empty">La PC aún no seleccionó archivos, pero puedes enviarle archivos desde aquí abajo.</p>'
        else:
            cards = []
            for f in files:
                cards.append(
                    f'<a class="file-card" href="/download/{f["id"]}">'
                    f'<div><div class="fname">{html.escape(f["name"])}</div>'
                    f'<div class="fsize">{format_bytes(f["size"])}</div></div>'
                    f'<span class="btn">Descargar</span></a>'
                )
            files_html = "\n".join(cards)

        screen_html = ""
        if self.registry.sharing_screen:
            screen_html = '<div class="section"><div class="stitle">Pantalla en vivo</div><a class="btn" style="display:inline-block;text-decoration:none;" href="/screen">Ver pantalla de esta PC ahora</a></div>'

        page = f"""<!DOCTYPE html>
<html lang="es">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>LanDrop PC · Transferencia Local</title>
<style>
  body {{ margin:0; font-family: system-ui, -apple-system, sans-serif; background:#0e1015; color:#f3f5f8; padding:24px; }}
  .wrap {{ max-width:560px; margin:0 auto; }}
  h1 {{ font-size:22px; margin:0 0 6px; }}
  .sub {{ color:#8b93a7; font-size:14px; margin-bottom:24px; }}
  .section {{ background:#171a22; border:1px solid rgba(255,255,255,.08); border-radius:16px; padding:18px; margin-bottom:18px; }}
  .stitle {{ font-size:13px; text-transform:uppercase; letter-spacing:1.2px; color:#8b93a7; margin:0 0 12px; }}
  .file-card {{ display:flex; justify-content:space-between; align-items:center; text-decoration:none; color:inherit; background:rgba(255,255,255,.03); padding:12px 14px; border-radius:12px; margin-bottom:8px; }}
  .fname {{ font-weight:600; font-size:15px; word-break:break-all; }}
  .fsize {{ font-size:12px; color:#8b93a7; margin-top:2px; }}
  .btn {{ background:#38bdf8; color:#0e1015; font-weight:700; font-size:13px; padding:8px 14px; border-radius:99px; border:none; cursor:pointer; }}
  .empty {{ color:#8b93a7; font-size:14px; margin:0; }}
  input[type=file] {{ width:100%; margin-bottom:12px; color:#8b93a7; }}
  #status {{ margin-top:10px; font-size:13px; color:#2ed573; }}
</style>
</head>
<body>
<div class="wrap">
  <h1>LanDrop PC</h1>
  <div class="sub">Transferencia directa por red local (LAN / Ethernet / Wi-Fi)</div>
  {screen_html}
  <div class="section">
    <div class="stitle">Archivos de esta PC</div>
    {files_html}
  </div>
  <div class="section">
    <div class="stitle">Enviar archivo a esta PC</div>
    <input type="file" id="picker" multiple>
    <button class="btn" onclick="uploadFiles()">Enviar a la PC</button>
    <div id="status"></div>
  </div>
</div>
<script>
function uploadSingle(file, onProgress) {{
  return new Promise((resolve, reject) => {{
    const xhr = new XMLHttpRequest();
    xhr.open('POST', '/upload', true);
    xhr.setRequestHeader('X-File-Name', encodeURIComponent(file.name));
    xhr.upload.onprogress = (e) => {{
      if (e.lengthComputable) onProgress(Math.round((e.loaded / e.total) * 100));
    }};
    xhr.onload = () => xhr.status >= 200 && xhr.status < 300 ? resolve() : reject();
    xhr.onerror = () => reject();
    xhr.send(file);
  }});
}}
async function uploadFiles() {{
  const input = document.getElementById('picker');
  const status = document.getElementById('status');
  if (!input.files.length) {{ status.textContent = 'Selecciona al menos un archivo.'; return; }}
  for (const file of input.files) {{
    try {{
      await uploadSingle(file, (pct) => {{
        status.textContent = 'Enviando ' + file.name + ' (' + pct + '%)';
      }});
    }} catch {{
      status.textContent = 'Error enviando ' + file.name;
      return;
    }}
  }}
  status.textContent = '¡Enviado (100%) a Descargas/LanDrop!';
  input.value = '';
}}
</script>
</body>
</html>"""
        body = page.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _serve_download(self, file_id):
        item = self.registry.find_file(file_id)
        if not item:
            self._send_text(404, "Archivo no disponible")
            return
        encoded = urllib.parse.quote(item["name"])
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Disposition", f"attachment; filename*=UTF-8''{encoded}")
        self.send_header("Content-Length", str(item["size"]))
        self.end_headers()
        with open(item["path"], "rb") as f:
            while True:
                chunk = f.read(CHUNK_SIZE)
                if not chunk:
                    break
                self.wfile.write(chunk)

    def _receive_stream(self):
        raw_name = self.headers.get("X-File-Name") or f"archivo_{int(time.time())}"
        file_name = urllib.parse.unquote(raw_name)
        safe_name = "".join("_" if c in '\\/:*?"<>|' else c for c in file_name)
        length = int(self.headers.get("Content-Length", "-1"))

        DOWNLOAD_DIR.mkdir(parents=True, exist_ok=True)
        dest = DOWNLOAD_DIR / safe_name
        if dest.exists():
            stem, ext = os.path.splitext(safe_name)
            dest = DOWNLOAD_DIR / f"{stem}_{int(time.time())}{ext}"

        total = 0
        with open(dest, "wb") as out:
            remaining = length
            while remaining != 0:
                to_read = CHUNK_SIZE if remaining < 0 else min(CHUNK_SIZE, remaining)
                chunk = self.rfile.read(to_read)
                if not chunk:
                    break
                out.write(chunk)
                total += len(chunk)
                if remaining > 0:
                    remaining -= len(chunk)
                if self.on_progress_callback and length > 0:
                    pct = int((total / length) * 100)
                    self.on_progress_callback(f"Recibiendo: {safe_name}", pct)

        self.registry.add_received(dest.name, total, dest)
        if self.on_progress_callback:
            self.on_progress_callback(f"✓ Recibido: {dest.name} (100%)", 100)
        if self.on_received_callback:
            self.on_received_callback()
        self._send_text(200, "OK")

    def _send_text(self, code, msg):
        body = msg.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class ThreadedHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


class PeerListener(ServiceListener):
    def __init__(self, on_change):
        self.on_change = on_change
        self.peers = {}
        self.lock = threading.Lock()

    def add_service(self, zc, type_, name):
        info = zc.get_service_info(type_, name)
        if info and info.addresses:
            host = socket.inet_ntoa(info.addresses[0])
            short_name = name.replace(f".{type_}", "")
            if not short_name.startswith(f"LanDrop-{socket.gethostname()[:14]}"):
                with self.lock:
                    self.peers[short_name] = (host, info.port)
                self.on_change()

    def update_service(self, zc, type_, name):
        self.add_service(zc, type_, name)

    def remove_service(self, zc, type_, name):
        short_name = name.replace(f".{type_}", "")
        with self.lock:
            self.peers.pop(short_name, None)
        self.on_change()

    def list_peers(self):
        with self.lock:
            return [(k, v[0], v[1]) for k, v in self.peers.items()]


class ScreenViewerWindow:
    def __init__(self, parent: tk.Tk, host: str, port: int):
        self.win = tk.Toplevel(parent)
        self.win.title(f"Pantalla en vivo · {host}:{port}")
        self.win.geometry("960x560")
        self.win.configure(bg="black")
        self.running = True
        self.photo = None
        self.label = tk.Label(self.win, bg="black", text=f"Conectando a {host}:{port}...", fg="#8B93A7")
        self.label.pack(fill="both", expand=True)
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


class LanDropApp:
    def __init__(self, root: tk.Tk):
        self.root = root
        self.root.title("LanDrop · PC")
        self.root.geometry("560x820")
        self.root.configure(bg="#0E1015")

        self.registry = SharedRegistry()
        self.ui_queue = queue.Queue()
        self.local_ip = get_best_local_ip()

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

        # 1. Archivos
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

        # 2. IP manual + Pantalla + Detectados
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
            text="Enviar a IP",
            bg=accent,
            fg=bg,
            font=("Segoe UI", 9, "bold"),
            relief="flat",
            cursor="hand2",
            command=self._send_to_manual_ip,
        ).pack(side="left", padx=(0, 6))
        tk.Button(
            ip_row,
            text="Ver pantalla",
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

        # 3. Transmisión de pantalla de esta PC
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

        # Progreso + porcentaje
        prog_card = tk.Frame(self.root, bg=bg)
        prog_card.pack(fill="x", padx=20, pady=4)
        self.status_label = tk.Label(prog_card, text="", fg="#2ED573", bg=bg, font=("Segoe UI", 10, "bold"))
        self.status_label.pack(anchor="w")
        self.progress_bar = ttk.Progressbar(prog_card, mode="determinate", maximum=100)
        self.progress_bar.pack(fill="x", pady=(4, 2))

        # 4. QR + Recibidos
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
            text="Recibidos en Descargas/LanDrop:",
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
        tk.Button(
            right_col,
            text="Abrir carpeta LanDrop",
            bg="#252A36",
            fg=fg,
            font=("Segoe UI", 9),
            relief="flat",
            cursor="hand2",
            command=self._open_downloads,
        ).pack(anchor="w")

    def _start_services(self):
        LanDropHttpHandler.registry = self.registry
        LanDropHttpHandler.on_received_callback = lambda: self.ui_queue.put(("received", None))
        LanDropHttpHandler.on_progress_callback = lambda lbl, pct: self.ui_queue.put(("progress", (lbl, pct)))
        self.httpd = ThreadedHTTPServer(("0.0.0.0", PORT), LanDropHttpHandler)
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

        self.zeroconf = Zeroconf()
        host_short = socket.gethostname()[:14]
        info = ServiceInfo(
            SERVICE_TYPE,
            f"LanDrop-{host_short}.{SERVICE_TYPE}",
            addresses=[socket.inet_aton(self.local_ip)],
            port=PORT,
        )
        try:
            self.zeroconf.register_service(info)
        except Exception:
            pass
        self.listener = PeerListener(lambda: self.ui_queue.put(("peers", None)))
        self.browser = ServiceBrowser(self.zeroconf, SERVICE_TYPE, self.listener)

    def _poll_queue(self):
        try:
            while True:
                kind, payload = self.ui_queue.get_nowait()
                if kind == "peers":
                    self._render_peers(self.listener.list_peers())
                elif kind == "received":
                    self._render_received()
                elif kind == "progress":
                    label, pct = payload
                    self.status_label.config(text=f"{label} · {pct}%", fg="#2ED573")
                    self.progress_bar["value"] = pct
                elif kind == "error":
                    self.status_label.config(text=payload, fg="#FF4757")
        except queue.Empty:
            pass
        self.root.after(100, self._poll_queue)

    def _toggle_share_screen(self):
        self.registry.sharing_screen = not self.registry.sharing_screen
        if self.registry.sharing_screen:
            self.share_screen_btn.config(text="Detener transmisión de pantalla", bg="#FF4757", fg="#0E1015")
            self.status_label.config(text=f"Transmitiendo pantalla en http://{self.local_ip}:{PORT}/screen", fg="#38BDF8")
        else:
            self.share_screen_btn.config(text="Compartir mi pantalla", bg="#252A36", fg="#F3F5F8")
            self.status_label.config(text="Transmisión detenida", fg="#8B93A7")

    def _parse_manual_host(self):
        raw = self.manual_ip_var.get().strip()
        raw = raw.replace("http://", "").replace("https://", "").split("/")[0]
        if not raw:
            return None
        if ":" in raw:
            host, port_str = raw.split(":", 1)
            port = int(port_str) if port_str.isdigit() else PORT
        else:
            host, port = raw, PORT
        return host, port

    def _watch_manual_ip(self):
        parsed = self._parse_manual_host()
        if not parsed:
            self.status_label.config(text="Escribe la IP del equipo a ver", fg="#FFA502")
            return
        ScreenViewerWindow(self.root, parsed[0], parsed[1])

    def _pick_files(self):
        paths = filedialog.askopenfilenames(title="Seleccionar archivos para enviar")
        if not paths:
            return
        items = self.registry.set_files(paths)
        preview = "\n".join(f"• {x['name']} ({format_bytes(x['size'])})" for x in items[:4])
        if len(items) > 4:
            preview += f"\n... y {len(items) - 4} más"
        self.files_label.config(text=preview, fg="#F3F5F8")

    def _render_peers(self, peers):
        for w in self.peers_frame.winfo_children():
            w.destroy()
        if not peers:
            tk.Label(
                self.peers_frame,
                text="Si no aparece automático, escribe arriba la IP del otro equipo.",
                fg="#8B93A7",
                bg="#171A22",
                font=("Segoe UI", 9),
            ).pack(anchor="w")
            return
        for name, host, port in peers:
            row = tk.Frame(self.peers_frame, bg="#202430")
            row.pack(fill="x", pady=3)
            tk.Label(row, text=f"{name} ({host})", fg="#F3F5F8", bg="#202430", font=("Segoe UI", 9, "bold")).pack(
                side="left", padx=10, pady=7
            )
            tk.Button(
                row,
                text="Ver pantalla",
                bg="#252A36",
                fg="#F3F5F8",
                font=("Segoe UI", 9),
                relief="flat",
                cursor="hand2",
                command=lambda h=host, p=port: ScreenViewerWindow(self.root, h, p),
            ).pack(side="right", padx=(0, 6), pady=5)
            tk.Button(
                row,
                text="Enviar",
                bg="#38BDF8",
                fg="#0E1015",
                font=("Segoe UI", 9, "bold"),
                relief="flat",
                cursor="hand2",
                command=lambda h=host, p=port, n=name: self._send_to_peer(h, p, n),
            ).pack(side="right", padx=6, pady=5)

    def _send_to_manual_ip(self):
        parsed = self._parse_manual_host()
        if not parsed:
            self.status_label.config(text="Escribe la IP del destino (ej: 192.168.1.45)", fg="#FFA502")
            return
        self._send_to_peer(parsed[0], parsed[1], parsed[0])

    def _send_to_peer(self, host, port, name):
        files = self.registry.get_files()
        if not files:
            self.status_label.config(text="Primero elige al menos un archivo.", fg="#FFA502")
            return

        def worker():
            for idx, item in enumerate(files, 1):
                total_size = item["size"]
                self.ui_queue.put(("progress", (f"Enviando ({idx}/{len(files)}): {item['name']}", 0)))
                try:
                    conn = http.client.HTTPConnection(host, port, timeout=60)
                    conn.putrequest("POST", "/api/send")
                    conn.putheader("Content-Type", "application/octet-stream")
                    conn.putheader("Content-Length", str(total_size))
                    conn.putheader("X-File-Name", urllib.parse.quote(item["name"]))
                    conn.endheaders()

                    sent = 0
                    with open(item["path"], "rb") as f:
                        while True:
                            chunk = f.read(CHUNK_SIZE)
                            if not chunk:
                                break
                            conn.send(chunk)
                            sent += len(chunk)
                            pct = int((sent / total_size) * 100) if total_size > 0 else 100
                            self.ui_queue.put(("progress", (f"Enviando ({idx}/{len(files)}): {item['name']}", pct)))

                    resp = conn.getresponse()
                    resp.read()
                    conn.close()
                except Exception as e:
                    self.ui_queue.put(("error", f"Error enviando a {name}: {e}"))
                    return
            self.ui_queue.put(("progress", (f"✓ Completado hacia {name}", 100)))

        threading.Thread(target=worker, daemon=True).start()

    def _render_received(self):
        with self.registry.lock:
            items = list(self.registry.received)[:5]
        if not items:
            return
        text = "\n".join(f"✓ {x['name']} ({format_bytes(x['size'])})" for x in items)
        self.received_list.config(text=text, fg="#2ED573")

    def _open_downloads(self):
        DOWNLOAD_DIR.mkdir(parents=True, exist_ok=True)
        try:
            os.startfile(str(DOWNLOAD_DIR))
        except Exception:
            webbrowser.open(str(DOWNLOAD_DIR))

    def _on_close(self):
        self.registry.sharing_screen = False
        try:
            self.httpd.shutdown()
            self.zeroconf.unregister_all_services()
            self.zeroconf.close()
        except Exception:
            pass
        self.root.destroy()


if __name__ == "__main__":
    root = tk.Tk()
    LanDropApp(root)
    root.mainloop()
