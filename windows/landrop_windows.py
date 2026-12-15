import html
import http.server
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

import qrcode
from PIL import ImageTk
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
        self.files = []  # list of dicts: {id, path, name, size}
        self.received = []  # list of dicts: {name, size, path}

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

    def log_message(self, format, *args):
        pass

    def do_GET(self):
        if self.path == "/":
            self._serve_portal()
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
async function uploadFiles() {{
  const input = document.getElementById('picker');
  const status = document.getElementById('status');
  if (!input.files.length) {{ status.textContent = 'Selecciona al menos un archivo.'; return; }}
  for (const file of input.files) {{
    status.textContent = 'Enviando ' + file.name + '...';
    const res = await fetch('/upload', {{
      method: 'POST',
      headers: {{ 'X-File-Name': encodeURIComponent(file.name) }},
      body: file
    }});
    if (!res.ok) {{ status.textContent = 'Error enviando ' + file.name; return; }}
  }}
  status.textContent = '¡Enviado a Descargas/LanDrop!';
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

        self.registry.add_received(dest.name, total, dest)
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
        self.peers = {}  # name -> (host, port)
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


class LanDropApp:
    def __init__(self, root: tk.Tk):
        self.root = root
        self.root.title("LanDrop · PC")
        self.root.geometry("520x680")
        self.root.configure(bg="#0E1015")

        self.registry = SharedRegistry()
        self.ui_queue = queue.Queue()
        self.local_ip = get_best_local_ip()

        self._build_ui()
        self._start_services()
        self.root.after(150, self._poll_queue)
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)

    def _build_ui(self):
        bg = "#0E1015"
        card = "#171A22"
        fg = "#F3F5F8"
        muted = "#8B93A7"
        accent = "#38BDF8"

        header = tk.Frame(self.root, bg=bg)
        header.pack(fill="x", padx=20, pady=(18, 10))
        tk.Label(header, text="LANDROP", fg=fg, bg=bg, font=("Segoe UI", 16, "bold")).pack()
        self.ip_label = tk.Label(
            header,
            text=f"Red local · http://{self.local_ip}:{PORT}",
            fg=accent,
            bg=bg,
            font=("Segoe UI", 10),
        )
        self.ip_label.pack(pady=(2, 0))

        # Archivos a enviar
        send_card = tk.Frame(self.root, bg=card, highlightbackground="#262B38", highlightthickness=1)
        send_card.pack(fill="x", padx=20, pady=8)
        tk.Label(send_card, text="1. ARCHIVOS A ENVIAR", fg=muted, bg=card, font=("Segoe UI", 9, "bold")).pack(
            anchor="w", padx=14, pady=(12, 6)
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
        self.files_label.pack(anchor="w", padx=14, pady=(0, 12))

        # Dispositivos LAN detectados
        peers_card = tk.Frame(self.root, bg=card, highlightbackground="#262B38", highlightthickness=1)
        peers_card.pack(fill="x", padx=20, pady=8)
        tk.Label(
            peers_card,
            text="2. DISPOSITIVOS EN TU WIFI / ETHERNET (NSD)",
            fg=muted,
            bg=card,
            font=("Segoe UI", 9, "bold"),
        ).pack(anchor="w", padx=14, pady=(12, 6))

        self.peers_frame = tk.Frame(peers_card, bg=card)
        self.peers_frame.pack(fill="x", padx=14, pady=(0, 12))
        self._render_peers([])

        self.status_label = tk.Label(self.root, text="", fg="#2ED573", bg=bg, font=("Segoe UI", 10, "bold"))
        self.status_label.pack(pady=(4, 4))

        # QR + Recibidos
        qr_card = tk.Frame(self.root, bg=card, highlightbackground="#262B38", highlightthickness=1)
        qr_card.pack(fill="both", expand=True, padx=20, pady=(8, 16))
        tk.Label(
            qr_card,
            text="3. CÓDIGO QR (ABRIR DESDE CELULAR) Y RECIBIDOS",
            fg=muted,
            bg=card,
            font=("Segoe UI", 9, "bold"),
        ).pack(anchor="w", padx=14, pady=(12, 8))

        bottom_row = tk.Frame(qr_card, bg=card)
        bottom_row.pack(fill="both", expand=True, padx=14, pady=(0, 12))

        qr_img = qrcode.make(f"http://{self.local_ip}:{PORT}").resize((150, 150))
        self.qr_photo = ImageTk.PhotoImage(qr_img)
        tk.Label(bottom_row, image=self.qr_photo, bg="white", bd=6).pack(side="left", anchor="n")

        right_col = tk.Frame(right_parent := bottom_row, bg=card)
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
                elif kind == "status":
                    self.status_label.config(text=payload)
        except queue.Empty:
            pass
        self.root.after(150, self._poll_queue)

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
                text="Buscando dispositivos LanDrop en tu red local...",
                fg="#8B93A7",
                bg="#171A22",
                font=("Segoe UI", 9),
            ).pack(anchor="w")
            return
        for name, host, port in peers:
            row = tk.Frame(self.peers_frame, bg="#202430")
            row.pack(fill="x", pady=3)
            tk.Label(row, text=f"{name} ({host})", fg="#F3F5F8", bg="#202430", font=("Segoe UI", 9, "bold")).pack(
                side="left", padx=10, pady=8
            )
            tk.Button(
                row,
                text="Enviar",
                bg="#38BDF8",
                fg="#0E1015",
                font=("Segoe UI", 9, "bold"),
                relief="flat",
                cursor="hand2",
                command=lambda h=host, p=port, n=name: self._send_to_peer(h, p, n),
            ).pack(side="right", padx=8, pady=5)

    def _send_to_peer(self, host, port, name):
        files = self.registry.get_files()
        if not files:
            self.status_label.config(text="Primero elige al menos un archivo.", fg="#FFA502")
            return

        def worker():
            import urllib.request
            for idx, item in enumerate(files, 1):
                self.ui_queue.put(("status", f"Enviando ({idx}/{len(files)}): {item['name']}..."))
                try:
                    url = f"http://{host}:{port}/api/send"
                    headers = {
                        "Content-Type": "application/octet-stream",
                        "Content-Length": str(item["size"]),
                        "X-File-Name": urllib.parse.quote(item["name"]),
                    }
                    with open(item["path"], "rb") as f:
                        req = urllib.request.Request(url, data=f, headers=headers, method="POST")
                        with urllib.request.urlopen(req, timeout=60) as resp:
                            resp.read()
                except Exception as e:
                    self.ui_queue.put(("status", f"Error enviando a {name}: {e}"))
                    return
            self.ui_queue.put(("status", f"¡Enviado a {name}!"))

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
