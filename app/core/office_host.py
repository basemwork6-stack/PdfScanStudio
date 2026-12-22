"""The Word / Excel / PowerPoint editor's file side.

The editor itself is a web page (shared/office, the same one the Android app uses). It is served to a view
inside the program by a tiny server that listens on this computer only and wants a random token in the address.
The page reads the parts of the document (a docx/xlsx/pptx is a zip) and sends back the parts it changed.
"""
from __future__ import annotations

import base64
import csv
import io
import json
import os
import secrets
import tempfile
import threading
import urllib.parse
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from .paths import resource

KINDS = {".docx": "docx", ".docm": "docx", ".xlsx": "xlsx", ".xlsm": "xlsx", ".csv": "xlsx",
         ".pptx": "pptx", ".pptm": "pptx", ".ppsx": "pptx"}
MAX_BODY = 600 * 1024 * 1024
TYPES = {"html": "text/html; charset=utf-8", "css": "text/css; charset=utf-8", "js": "text/javascript; charset=utf-8",
         "ttf": "font/ttf"}


def can_edit(path: str) -> bool:
    return os.path.splitext(path)[1].lower() in KINDS


def page_dir() -> str:
    return resource("shared", "office")


def _csv_to_xlsx(path: str) -> bytes:
    from .office import write_xlsx
    raw = open(path, "rb").read()
    for enc in ("utf-8-sig", "cp1256", "latin-1"):
        try:
            text = raw.decode(enc)
            break
        except UnicodeDecodeError:
            continue
    try:
        dialect = csv.Sniffer().sniff(text[:4096], ",;\t|")
    except csv.Error:
        dialect = csv.excel
    rows = list(csv.reader(io.StringIO(text), dialect))
    tmp = os.path.join(tempfile.mkdtemp(prefix="bsm_csv_"), "t.xlsx")
    write_xlsx(tmp, [("1", rows)])
    with open(tmp, "rb") as f:
        return f.read()


class OfficeFile:
    """One open document. The zip as it was opened stays the base of every save."""

    def __init__(self, path: str | None, data: bytes, kind: str, name: str):
        self.path, self.data, self.kind, self.name = path, data, kind, name
        with zipfile.ZipFile(io.BytesIO(data)) as z:
            self.parts = [n for n in z.namelist() if not n.endswith("/")]
        if "[Content_Types].xml" not in self.parts:
            raise ValueError("not an Office file")

    @classmethod
    def open(cls, path: str) -> "OfficeFile":
        ext = os.path.splitext(path)[1].lower()
        if ext == ".csv":   # saved as a workbook next to it
            return cls(None, _csv_to_xlsx(path), "xlsx", os.path.splitext(os.path.basename(path))[0] + ".xlsx")
        with open(path, "rb") as f:
            data = f.read()
        return cls(path, data, KINDS[ext], os.path.basename(path))

    @classmethod
    def new(cls, kind: str, arabic: bool, name: str) -> "OfficeFile":
        src = os.path.join(page_dir(), f"blank-ar.{kind}" if arabic else f"blank.{kind}")
        if not os.path.isfile(src):
            src = os.path.join(page_dir(), f"blank.{kind}")
        with open(src, "rb") as f:
            return cls(None, f.read(), kind, name)

    def part(self, name: str) -> bytes | None:
        with zipfile.ZipFile(io.BytesIO(self.data)) as z:
            try:
                return z.read(name)
            except KeyError:
                return None

    def pack(self, changes: dict) -> bytes:
        """The document with the page's changes (always counted from the file as it was opened)."""
        new = {k: v.encode("utf-8") for k, v in (changes.get("files") or {}).items()}
        new.update({k: base64.b64decode(v) for k, v in (changes.get("bin") or {}).items()})
        gone = set(changes.get("del") or ())
        out = io.BytesIO()
        with zipfile.ZipFile(io.BytesIO(self.data)) as src, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as dst:
            for info in src.infolist():
                if info.filename in gone or info.filename.endswith("/"):
                    continue
                body = new.pop(info.filename) if info.filename in new else src.read(info.filename)
                dst.writestr(info.filename, body, info.compress_type if info.compress_type in (0, 8) else 8)
            for name, body in new.items():
                dst.writestr(name, body)
        return out.getvalue()

    def write(self, changes: dict, path: str):
        """Writes through a temporary file, so a failure never leaves a damaged document."""
        data = self.pack(changes)
        folder = os.path.dirname(os.path.abspath(path))
        fd, tmp = tempfile.mkstemp(prefix=".bsm_", dir=folder)
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(data)
            os.replace(tmp, path)
        except BaseException:
            try:
                os.remove(tmp)
            except OSError:
                pass
            raise


class Call:
    """A request of the page that the program answers with reply()."""

    def __init__(self, what: str, body: bytes):
        self.what, self.body = what, body
        self._done = threading.Event()
        self._answer: dict = {}

    def reply(self, **answer):
        self._answer = answer
        self._done.set()

    def wait(self) -> dict:
        self._done.wait()
        return self._answer


class EditorServer:
    """Serves one document. [on_call] gets a Call on a server thread."""

    def __init__(self, doc: OfficeFile, info: dict, on_call):
        self.doc, self.info, self.on_call = doc, info, on_call
        self.token = secrets.token_urlsafe(18)
        self._httpd: ThreadingHTTPServer | None = None

    def start(self) -> str:
        srv = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *a):
                pass

            def _send(self, data: bytes, ctype="application/octet-stream", code=200):
                self.send_response(code)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(data)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(data)

            def _path(self) -> str | None:
                p = urllib.parse.unquote(self.path.split("?")[0])
                head = f"/{srv.token}/"
                if not p.startswith(head):
                    self._send(b"", code=404)
                    return None
                return p[len(head):]

            def do_GET(self):
                p = self._path()
                if p is None:
                    return
                if p == "info.json":
                    data = {**srv.info, "name": srv.doc.name, "kind": srv.doc.kind, "parts": srv.doc.parts, "desktop": True}
                    return self._send(json.dumps(data).encode(), "application/json")
                if p.startswith("part/"):
                    body = srv.doc.part(p[5:])
                    return self._send(body or b"", code=200 if body is not None else 404)
                name = p or "index.html"
                if name in ("font.ttf", "font-bold.ttf"):
                    f = resource("assets", "fonts", "MarkaziText-Bold.ttf" if "bold" in name else "MarkaziText-Regular.ttf")
                elif "/" in name or "\\" in name or name.startswith("."):
                    return self._send(b"", code=404)
                else:
                    f = os.path.join(page_dir(), name)
                if not os.path.isfile(f):
                    return self._send(b"", code=404)
                with open(f, "rb") as fh:
                    self._send(fh.read(), TYPES.get(name.rsplit(".", 1)[-1], "application/octet-stream"))

            def do_POST(self):
                n = int(self.headers.get("Content-Length") or 0)
                if n > MAX_BODY:
                    self.close_connection = True
                    return self._send(b"", code=413)
                body = self.rfile.read(n)
                p = self._path()
                if p is None:
                    return
                call = Call(p.split("/")[-1], body)
                srv.on_call(call)
                self._send(json.dumps(call.wait()).encode(), "application/json")

        self._httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self._httpd.daemon_threads = True
        threading.Thread(target=self._httpd.serve_forever, daemon=True).start()
        return f"http://127.0.0.1:{self._httpd.server_port}/{self.token}/"

    def stop(self):
        if self._httpd:
            httpd, self._httpd = self._httpd, None
            httpd.shutdown()
            httpd.server_close()
