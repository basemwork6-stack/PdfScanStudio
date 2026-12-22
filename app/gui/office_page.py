"""«محرر Office»: reads and edits Word, Excel and PowerPoint files inside the program."""
from __future__ import annotations

import json
import os
import sys
import tempfile

import pymupdf as fitz
from PySide6.QtCore import QEventLoop, QObject, Qt, QTimer, QUrl, Signal
from PySide6.QtGui import QDesktopServices
from PySide6.QtWidgets import (QApplication, QFileDialog, QGridLayout, QHBoxLayout, QLabel, QMessageBox, QPushButton,
                               QStackedWidget, QVBoxLayout, QWidget)

from ..core import office, office_host, settings
from ..core.i18n import is_rtl, language, tr
from . import theme
from .common import print_pdf, run_with_progress, tile_button

SAVE_FILTER = {"docx": "Word (*.docx)", "xlsx": "Excel (*.xlsx)", "pptx": "PowerPoint (*.pptx)"}
NEW_NAME = {"docx": "مستند جديد", "xlsx": "جدول جديد", "pptx": "عرض جديد"}


def web_view_class():
    """Windows' own web view (WebView2) through Qt, or None where it is missing."""
    if sys.platform != "win32" and not os.environ.get("BSM_WEBVIEW"):
        return None
    try:
        from PySide6.QtWebView import QWebView
        return QWebView
    except Exception:
        return None


class _Relay(QObject):
    call = Signal(object)


class OfficePage(QWidget):
    open_pdf = Signal(str)
    status = Signal(str)

    def __init__(self):
        super().__init__()
        self.setObjectName("page")
        self.doc: office_host.OfficeFile | None = None
        self.server: office_host.EditorServer | None = None
        self.dirty = False
        self.view = None
        self.ready = False
        self._saved_loop: QEventLoop | None = None
        self.relay = _Relay()
        self.relay.call.connect(self._on_call)

        self.stack = QStackedWidget()
        self.stack.addWidget(self._welcome())
        self.host = QWidget()
        self.host_lay = QVBoxLayout(self.host)
        self.host_lay.setContentsMargins(0, 0, 0, 0)
        bar = QHBoxLayout()
        bar.setContentsMargins(10, 6, 10, 6)
        for icon, text, slot in (("mdi6.folder-open-outline", "فتح ملف آخر", self.open_dialog),
                                 ("mdi6.close", "إغلاق الملف", self.close_doc)):
            b = QPushButton(theme.icon(icon), tr(text))
            b.clicked.connect(slot)
            bar.addWidget(b)
        bar.addStretch()
        self.host_lay.addLayout(bar)
        self.note = QLabel()
        self.note.setAlignment(Qt.AlignCenter)
        self.note.setWordWrap(True)
        self.host_lay.addWidget(self.note, 1)
        self.stack.addWidget(self.host)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.addWidget(self.stack)

    def _welcome(self) -> QWidget:
        w = QWidget()
        title = QLabel(tr("تحرير Word وExcel وPowerPoint"))
        title.setObjectName("title")
        sub = QLabel(tr("افتح ملفاً أو أنشئ ملفاً جديداً، واكتب فيه ونسّقه واحفظه بالصيغة نفسها، دون الحاجة إلى Microsoft Office."))
        sub.setObjectName("subtitle")
        sub.setWordWrap(True)
        grid = QGridLayout()
        grid.setSpacing(14)
        tiles = [("mdi6.folder-open-outline", "فتح ملف Word أو Excel أو PowerPoint", "#6d4c41", self.open_dialog),
                 ("mdi6.file-word-outline", "مستند Word جديد", "#2b579a", lambda: self.new("docx")),
                 ("mdi6.file-excel-outline", "جدول Excel جديد", "#217346", lambda: self.new("xlsx")),
                 ("mdi6.file-powerpoint-outline", "عرض PowerPoint جديد", "#c43e1c", lambda: self.new("pptx"))]
        for i, (icon, text, color, slot) in enumerate(tiles):
            b = tile_button(icon, tr(text), color, slot)
            grid.addWidget(b, i // 2, i % 2)
        note = QLabel(tr("يبقى كل ما لم تعدله في الملف كما هو. الرسوم البيانية تُحفظ دون تغيير ولا تُعدل هنا، "
                         "والصيغ القديمة doc وxls وppt تُفتح للقراءة فقط بعد تحويلها إلى PDF."))
        note.setObjectName("subtitle")
        note.setWordWrap(True)
        lay = QVBoxLayout(w)
        lay.setContentsMargins(28, 22, 28, 22)
        lay.addWidget(title)
        lay.addWidget(sub)
        lay.addSpacing(10)
        lay.addLayout(grid)
        lay.addSpacing(10)
        lay.addWidget(note)
        lay.addStretch()
        return w

    # ---------------------------------------------------------- opening
    def open_dialog(self):
        flt = "Word / Excel / PowerPoint (" + " ".join("*" + e for e in office_host.KINDS) + ")"
        p, _ = QFileDialog.getOpenFileName(self, tr("فتح ملف Word أو Excel أو PowerPoint"), settings.save_dir(), flt)
        if p:
            self.open_path(p)

    def open_path(self, path: str):
        if not self.maybe_save():
            return
        try:
            doc = office_host.OfficeFile.open(path)
        except Exception as e:  # a password-protected file is not a zip
            QMessageBox.critical(self, tr("خطأ"), tr("تعذر فتح الملف. قد يكون تالفاً أو محمياً بكلمة مرور.") + f"\n{e}")
            return
        settings.add_recent(path)
        self._show(doc)

    def new(self, kind: str):
        if self.maybe_save():
            self._show(office_host.OfficeFile.new(kind, language() == "ar", tr(NEW_NAME[kind]) + "." + kind))

    def _show(self, doc):
        self._drop()
        self.doc = doc
        self.server = office_host.EditorServer(doc, {"lang": language(), "dark": theme.theme() == "dark"}, self.relay.call.emit)
        self.url = self.server.start()
        self.stack.setCurrentWidget(self.host)
        cls = web_view_class()
        if cls is None:
            self._external()
        else:
            self.note.hide()
            if self.view is None:   # one view serves every document: the next one opens at once
                self.view = cls()
                self.box = QWidget.createWindowContainer(self.view, self.host)
                self.box.setFocusPolicy(Qt.StrongFocus)
                self.host_lay.addWidget(self.box, 10)
            self.view.setUrl(QUrl(self.url))
            self.box.show()
            QTimer.singleShot(12000, lambda: self._late(doc))
            QTimer.singleShot(0, self._wake)
        self._title()

    def _late(self, doc):
        """The view stayed empty: WebView2 is missing or broken on this computer."""
        if self.doc is doc and self.view is not None and not self.ready:
            self.host_lay.removeWidget(self.box)
            self.box.hide()
            self.box.deleteLater()   # owns the view
            self.view = self.box = None
            self._external()

    def showEvent(self, e):
        super().showEvent(e)
        QTimer.singleShot(0, self._wake)

    def _wake(self):
        """Makes Windows draw the web view again after its page was hidden."""
        if self.view is not None and self.box.isVisible():
            size = self.box.size()
            self.box.resize(size.width(), size.height() - 1)
            self.box.resize(size)

    def _external(self):
        self.note.setText(tr("فُتح المحرر في متصفح الإنترنت لأن مكوّن العرض WebView2 غير متوفر على هذا الجهاز. "
                             "عدّل الملف واحفظه هناك، وأبقِ البرنامج مفتوحاً."))
        self.note.show()
        QDesktopServices.openUrl(QUrl(self.url))

    def _drop(self):
        if self.view is not None:
            self.view.setUrl(QUrl("about:blank"))
        if self.server:
            self.server.stop()
        self.server = self.doc = None
        self.dirty = self.ready = False

    def close_doc(self):
        if self.maybe_save():
            self._drop()
            self.stack.setCurrentIndex(0)
            self._title()

    def _title(self):
        w = self.window()
        if w:
            w.setWindowTitle(f"{self.doc.name} — BSM Scanner" if self.doc else "BSM Scanner")

    # ---------------------------------------------------------- answers to the page
    def _on_call(self, call: office_host.Call):
        try:
            fn = getattr(self, "_do_" + call.what, None)
            if fn is None:
                call.reply(ok=False, msg=call.what)
            else:
                fn(call)
        except Exception as e:  # noqa: BLE001 - the page must always get an answer
            call.reply(ok=False, saved=False, msg=tr("حدث خطأ:") + f" {e}")
            self._end_wait()

    def _do_ready(self, call):
        self.ready = True
        call.reply(ok=True)

    def _do_failed(self, call):
        self._do_ready(call)

    def _do_dirty(self, call):
        self.dirty = call.body == b"1"
        call.reply(ok=True)

    def _do_close(self, call):
        call.reply(ok=True)
        self.close_doc()

    def _do_getclip(self, call):
        call.reply(ok=True, text=QApplication.clipboard().text())

    def _do_save(self, call, ask=False):
        doc, changes = self.doc, json.loads(call.body)
        path = doc.path
        if ask or not path:
            start = path or settings.save_path(doc.name)
            path, _ = QFileDialog.getSaveFileName(self, tr("حفظ الملف"), start, self._filter(doc))
            if not path:
                call.reply(ok=False, saved=False, msg="")
                return self._end_wait()
        try:
            doc.write(changes, path)
        except PermissionError:
            call.reply(ok=False, saved=False, msg=tr("تعذر الحفظ: الملف مفتوح في برنامج آخر أو للقراءة فقط"))
            return self._end_wait()
        doc.path, doc.name = path, os.path.basename(path)
        self.dirty = False
        settings.add_recent(path)
        self._title()
        call.reply(ok=True, saved=True, name=doc.name, msg=tr("تم الحفظ"))
        self.status.emit(tr("تم الحفظ:") + " " + path)
        self._end_wait()

    @staticmethod
    def _filter(doc):
        ext = os.path.splitext(doc.path or doc.name)[1].lower()
        if ext in (".docm", ".xlsm", ".pptm", ".ppsx"):   # the content decides the type: keep it
            return f"*{ext} (*{ext})"
        return SAVE_FILTER[doc.kind]

    def _do_saveas(self, call):
        self._do_save(call, ask=True)

    def _temp(self, call) -> str:
        """The document as it is on the screen now, in a temporary file."""
        p = os.path.join(tempfile.mkdtemp(prefix="bsm_office_"), self.doc.name)
        with open(p, "wb") as f:
            f.write(self.doc.pack(json.loads(call.body)))
        return p

    def _do_pdf(self, call):
        src = self._temp(call)
        call.reply(ok=True, saved=False)
        name = os.path.splitext(self.doc.name)[0] + ".pdf"
        dst, _ = QFileDialog.getSaveFileName(self, tr("حفظ PDF"), settings.save_path(name), "PDF (*.pdf)")
        if dst:
            run_with_progress(self, tr("جارٍ التحويل..."), lambda progress=None: office.office_to_pdf(src, dst),
                              on_done=lambda _: self.open_pdf.emit(dst))

    def _do_print(self, call):
        src = self._temp(call)
        call.reply(ok=True, saved=False)
        out, name = src + ".pdf", self.doc.name

        def done(_):
            d = fitz.open(out)
            try:
                print_pdf(self, d, name)
            finally:
                d.close()
        run_with_progress(self, tr("جارٍ تجهيز الطباعة..."), lambda progress=None: office.office_to_pdf(src, out), on_done=done)

    def _do_share(self, call):
        src = self._temp(call)
        call.reply(ok=True, saved=False)
        from .share_dialog import ShareDialog
        ShareDialog(self, [src]).exec()

    # ---------------------------------------------------------- leaving
    def _end_wait(self):
        if self._saved_loop:
            self._saved_loop.quit()

    def maybe_save(self) -> bool:
        if self.doc is None or not self.dirty:
            return True
        r = QMessageBox.question(self, tr("حفظ التغييرات"), tr("هل تريد حفظ التغييرات على الملف الحالي؟") + f"\n{self.doc.name}",
                                 QMessageBox.Yes | QMessageBox.No | QMessageBox.Cancel)
        if r == QMessageBox.Cancel:
            return False
        if r == QMessageBox.No:
            return True
        if self.view is None:
            QMessageBox.information(self, tr("حفظ التغييرات"), tr("اضغط زر الحفظ في صفحة المحرر المفتوحة في المتصفح، ثم أغلق الملف هنا."))
            return False
        self._saved_loop = QEventLoop()
        self.view.runJavaScript("window.bsmSave('save')", lambda *_: None)
        QTimer.singleShot(120000, self._end_wait)
        self._saved_loop.exec()
        self._saved_loop = None
        return not self.dirty
