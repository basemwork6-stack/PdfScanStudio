"""Opens the Word/Excel/PowerPoint editor in the real window (WebView2 on Windows), types, saves and reads the file back.

Usage: python tests/office_view_test.py [folder for screenshots]
"""
import os
import sys
import tempfile
import time
import zipfile

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
try:
    from PySide6.QtWebView import QtWebView
    QtWebView.initialize()
except ImportError:
    pass
from PySide6.QtCore import QCoreApplication, QEventLoop
from PySide6.QtWidgets import QApplication

app = QApplication(sys.argv)
from app.core import i18n, settings
from app.gui import office_page

i18n.set_language("ar")
shots = sys.argv[1] if len(sys.argv) > 1 else None


def wait(cond, secs=60):
    end = time.time() + secs
    while time.time() < end:
        QCoreApplication.processEvents(QEventLoop.AllEvents, 50)
        if cond():
            return True
        time.sleep(0.01)
    return False


assert office_page.web_view_class() is not None, "no web view class"
page = office_page.OfficePage()
page.resize(1280, 800)
page.show()
EDIT = {
    "docx": "document.querySelector('.region.body').focus();"
            "document.execCommand('insertText', false, 'BSMTEST');",
}
for kind in ("docx", "xlsx", "pptx"):
    t0 = time.time()
    page.new(kind)
    assert page.view is not None
    assert wait(lambda: page.ready), f"{kind}: the editor did not start"
    print(kind, "ready in", round(time.time() - t0, 2), "s")
    out = os.path.join(tempfile.mkdtemp(), "t." + kind)
    page.doc.path = out
    if kind in EDIT:
        page.view.runJavaScript(EDIT[kind], lambda *_: None)
        assert wait(lambda: page.dirty, 15), "typing was not noticed"
    page.view.runJavaScript("window.bsmSave('save')", lambda *_: None)
    assert wait(lambda: os.path.isfile(out), 30), f"{kind}: not saved"
    with zipfile.ZipFile(out) as z:
        assert z.testzip() is None
        if kind in EDIT:
            assert "BSMTEST" in z.read("word/document.xml").decode("utf-8")
    if shots:
        wait(lambda: False, 1.5)
        page.screen().grabWindow(page.winId()).save(os.path.join(shots, kind + ".png"))
        if kind == "docx":   # hidden and shown again, as when another page of the program is visited
            page.hide()
            wait(lambda: False, 1)
            page.show()
            wait(lambda: False, 1.5)
            page.screen().grabWindow(page.winId()).save(os.path.join(shots, "back.png"))
        if kind == "xlsx":   # the view must follow the window when it moves inside it
            page.layout().setContentsMargins(160, 60, 0, 0)
            wait(lambda: False, 1.5)
            page.screen().grabWindow(page.winId()).save(os.path.join(shots, "moved.png"))
            page.layout().setContentsMargins(0, 0, 0, 0)
    page.dirty = False
    page.close_doc()
print("OK")
os._exit(0)
