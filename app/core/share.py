"""Share files with a phone (or any device) on the same Wi-Fi / network.

A tiny HTTP server runs only while the share window is open. The phone scans a QR code,
downloads the shared files and can send files back to the computer. A random token in the
URL keeps other devices on the network out.
"""
from __future__ import annotations

import html
import os
import secrets
import socket
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MAX_UPLOAD = 1024 * 1024 * 1024  # 1 GB


def local_ip() -> str:
    """The computer's address on the local network (no traffic is sent)."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def received_dir() -> str:
    base = os.path.join(os.path.expanduser("~"), "Documents")
    if not os.path.isdir(base):
        base = os.path.expanduser("~")
    d = os.path.join(base, "BSM Scanner", "Received")
    os.makedirs(d, exist_ok=True)
    return d


def _safe_name(name: str) -> str:
    name = os.path.basename(name.replace("\\", "/")).strip() or "file"
    for ch in '<>:"/\\|?*':
        name = name.replace(ch, "_")
    return name[:150]


def _unique(path: str) -> str:
    root, ext = os.path.splitext(path)
    n = 1
    while os.path.exists(path):
        path = f"{root} ({n}){ext}"
        n += 1
    return path


PAGE = """<!doctype html><html dir="{dir}" lang="{lang}"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>BSM Scanner</title>
<style>
body{{font-family:system-ui,-apple-system,"Segoe UI",Tahoma,sans-serif;margin:0;background:#f4f6fb;color:#1c2330}}
header{{background:#0f2847;color:#fff;padding:16px 18px;font-size:20px;font-weight:700}}
main{{padding:14px;max-width:640px;margin:auto}}
.card{{background:#fff;border-radius:14px;padding:14px;margin-bottom:14px;box-shadow:0 1px 4px #0001}}
h2{{font-size:17px;margin:0 0 10px}}
a.f{{display:flex;align-items:center;gap:10px;padding:12px;border:1px solid #dde3ee;border-radius:10px;
margin:8px 0;text-decoration:none;color:#0d47a1;font-weight:600;word-break:break-all}}
a.f span{{color:#667;font-weight:400;font-size:13px;margin-inline-start:auto;white-space:nowrap}}
label.b{{display:block;text-align:center;background:#1e88e5;color:#fff;padding:14px;border-radius:10px;font-weight:700}}
input[type=file]{{display:none}}#st{{margin-top:10px;color:#2e7d32;font-weight:600}}
</style></head><body><header>BSM Scanner</header><main>
<div class="card"><h2>{t_files}</h2>{files}</div>
<div class="card"><h2>{t_send}</h2>
<label class="b">{t_pick}<input id="u" type="file" multiple></label><div id="st"></div></div>
</main><script>
const st=document.getElementById('st');
document.getElementById('u').onchange=async e=>{{
 for(const f of e.target.files){{
  st.textContent='{t_sending} '+f.name+' ...';
  const r=await fetch('upload?name='+encodeURIComponent(f.name),{{method:'POST',body:f}});
  st.textContent=r.ok?'{t_done} ✓ '+f.name:'{t_fail} '+f.name;
 }}
 e.target.value='';
}};
</script></body></html>"""


class ShareServer:
    """Serves `files` and accepts uploads until stop() is called."""

    def __init__(self, files: list[str], on_received=None, texts: dict | None = None, rtl=True):
        self.files = [f for f in files if os.path.isfile(f)]
        self.on_received = on_received
        self.token = secrets.token_urlsafe(6)
        self.texts = texts or {}
        self.rtl = rtl
        self.httpd = None
        self.thread = None

    # --------------------------------------------------------------- page
    def _page(self) -> bytes:
        t = self.texts
        if self.files:
            rows = []
            for i, f in enumerate(self.files):
                size = os.path.getsize(f)
                s = f"{size / 1048576:.1f} MB" if size > 1048576 else f"{max(1, size // 1024)} KB"
                rows.append(f'<a class="f" href="f/{i}/{urllib.parse.quote(os.path.basename(f))}">'
                            f'📄 {html.escape(os.path.basename(f))}<span>{s}</span></a>')
            files = "".join(rows)
        else:
            files = f"<p>{html.escape(t.get('none', 'No files'))}</p>"
        return PAGE.format(dir="rtl" if self.rtl else "ltr", lang="ar" if self.rtl else "en", files=files,
                           t_files=html.escape(t.get("files", "Files")), t_send=html.escape(t.get("send", "Send")),
                           t_pick=html.escape(t.get("pick", "Choose files")),
                           t_sending=t.get("sending", "Sending"), t_done=t.get("done", "Sent"),
                           t_fail=t.get("fail", "Failed")).encode("utf-8")

    # --------------------------------------------------------------- server
    def start(self, port: int = 0) -> str:
        server = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def _check(self):
                parts = urllib.parse.urlparse(self.path).path.split("/")
                if len(parts) < 2 or parts[1] != server.token:
                    self.send_error(404)
                    return None
                return parts[2:]

            def do_GET(self):
                rest = self._check()
                if rest is None:
                    return
                if rest in ([], [""]):
                    body = server._page()
                    self.send_response(200)
                    self.send_header("Content-Type", "text/html; charset=utf-8")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                if len(rest) >= 2 and rest[0] == "f" and rest[1].isdigit() and int(rest[1]) < len(server.files):
                    path = server.files[int(rest[1])]
                    name = os.path.basename(path)
                    self.send_response(200)
                    self.send_header("Content-Type", "application/octet-stream")
                    self.send_header("Content-Length", str(os.path.getsize(path)))
                    self.send_header("Content-Disposition",
                                     "attachment; filename*=UTF-8''" + urllib.parse.quote(name))
                    self.end_headers()
                    with open(path, "rb") as fh:
                        while chunk := fh.read(1 << 16):
                            self.wfile.write(chunk)
                    return
                self.send_error(404)

            def do_POST(self):
                rest = self._check()
                if rest is None:
                    return
                if not rest or rest[0] != "upload":
                    return self.send_error(404)
                length = int(self.headers.get("Content-Length") or 0)
                if length <= 0 or length > MAX_UPLOAD:
                    return self.send_error(413)
                q = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
                name = _safe_name(q.get("name", ["file"])[0])
                target = _unique(os.path.join(received_dir(), name))
                remaining = length
                with open(target, "wb") as fh:
                    while remaining > 0:
                        chunk = self.rfile.read(min(1 << 16, remaining))
                        if not chunk:
                            break
                        fh.write(chunk)
                        remaining -= len(chunk)
                if remaining:
                    os.remove(target)
                    return self.send_error(400)
                self.send_response(200)
                self.send_header("Content-Length", "2")
                self.end_headers()
                self.wfile.write(b"ok")
                if server.on_received:
                    server.on_received(target)

        last_err = None
        for p in ([port] if port else [8765, 8766, 8767, 8780, 0]):
            try:
                self.httpd = ThreadingHTTPServer(("0.0.0.0", p), Handler)
                break
            except OSError as e:
                last_err = e
        if self.httpd is None:
            raise last_err
        self.httpd.daemon_threads = True
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()
        return self.url()

    def url(self, host: str | None = None) -> str:
        return f"http://{host or local_ip()}:{self.httpd.server_address[1]}/{self.token}/"

    def stop(self):
        if self.httpd:
            self.httpd.shutdown()
            self.httpd.server_close()
            self.httpd = None


def qr_png(text: str, scale: int = 6) -> bytes:
    import io

    import segno
    buf = io.BytesIO()
    segno.make(text, error="m").save(buf, kind="png", scale=scale, border=2)
    return buf.getvalue()
