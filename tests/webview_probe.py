import ctypes, os, sys, time
from ctypes import wintypes
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from PySide6.QtWebView import QtWebView
QtWebView.initialize()
from PySide6.QtCore import QCoreApplication, QEventLoop, QUrl
from PySide6.QtWidgets import QApplication, QWidget, QVBoxLayout, QStackedWidget, QLabel
app = QApplication(sys.argv)
from app.gui import office_page
u = ctypes.windll.user32


import http.server, threading
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200); self.send_header("Content-Type", "text/html"); self.end_headers()
        self.wfile.write(f"<body style='background:rgb({self.path[1:]})'>x".encode())
    def log_message(self, *a): pass
srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), H); threading.Thread(target=srv.serve_forever, daemon=True).start()
B = f"http://127.0.0.1:{srv.server_port}/"
print("GO")


def wait(s):
    e = time.time() + s
    while time.time() < e:
        QCoreApplication.processEvents(QEventLoop.AllEvents, 50); time.sleep(0.01)


def tree(h):
    out = []
    P = ctypes.WINFUNCTYPE(ctypes.c_bool, wintypes.HWND, wintypes.LPARAM)

    def cb(c, _):
        n = ctypes.create_unicode_buffer(80); u.GetClassNameW(c, n, 80)
        r = wintypes.RECT(); u.GetWindowRect(c, ctypes.byref(r))
        out.append(f"{c}<{u.GetParent(c)} {n.value[:26]} vis={u.IsWindowVisible(c)} style={u.GetWindowLongW(c, -16) & 0x10000000:x} {r.left},{r.top},{r.right},{r.bottom}")
        return True
    u.EnumChildWindows(int(h), P(cb), 0)
    return out


def mk():
    top = QWidget(); top.resize(900, 600); lay = QVBoxLayout(top); st = QStackedWidget(); lay.addWidget(st)
    st.addWidget(QLabel("HOME")); host = QWidget(); hl = QVBoxLayout(host); st.addWidget(host)
    st.setCurrentIndex(1); top.show()
    v = office_page.web_view_class()()
    box = QWidget.createWindowContainer(v, host); hl.addWidget(box)
    v.setUrl(QUrl(B + "255,0,0")); box.show()
    t = time.time()
    while time.time() - t < 20 and colour(top)[1] > 100: wait(0.3)
    print("red after", round(time.time() - t, 1), colour(top)); top.raise_()
    return top, st, v, box


def colour(top):
    i = top.screen().grabWindow(0).toImage(); k = i.devicePixelRatio(); g = top.geometry()
    c = i.pixelColor(int((g.x() + 450) * k), int((g.y() + 300) * k))
    return c.red(), c.green(), c.blue()


def paint(v, c):
    v.runJavaScript(f"document.body.style.background='rgb({c})'", lambda *_: None); wait(0.8)


def resize(st, v, box):
    s = box.size(); box.resize(s.width(), s.height() - 3); wait(0.2); box.resize(s)
def viewhide(st, v, box):
    v.hide(); wait(0.1); v.show()
def boxhide(st, v, box):
    box.hide(); wait(0.1); box.show()
def native(st, v, box):
    P = ctypes.WINFUNCTYPE(ctypes.c_bool, wintypes.HWND, wintypes.LPARAM)
    u.EnumChildWindows(int(v.winId()), P(lambda c, _: (u.ShowWindow(c, 0), u.ShowWindow(c, 5), True)[2]), 0)
def nothing(st, v, box): pass


for f in (nothing, resize, viewhide, boxhide, native):
    top, st, v, box = mk()
    a = colour(top); paint(v, "0,255,0"); b = colour(top)
    if f is nothing: print("\n".join(tree(top.winId())))
    st.setCurrentIndex(0); wait(0.7); home = colour(top); st.setCurrentIndex(1); wait(0.7)
    c0 = colour(top); f(st, v, box); wait(0.5); paint(v, "0,0,255"); c = colour(top)
    if f is nothing: print("after:\n" + "\n".join(tree(top.winId())))
    v.setUrl(QUrl(B + "255,255,0")); wait(1.5); d = colour(top)
    top.resize(1000, 700); wait(1); e = colour(top)
    print(f.__name__, "start", a, "green", b, "home", home, "back", c0, "blue", c, "newurl yellow", d, "resized", e, flush=True)
    top.hide()
os._exit(0)
