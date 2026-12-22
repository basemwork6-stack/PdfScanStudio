"""Shared GUI helpers: background worker, thumbnail list with drag & drop, image conversions, printing."""
from __future__ import annotations

import os
import traceback

import pymupdf as fitz  # PyMuPDF
import numpy as np
from PySide6.QtCore import QObject, QSize, Qt, QThread, Signal, QRectF
from PySide6.QtGui import QIcon, QImage, QPainter, QPixmap
from PySide6.QtPrintSupport import QPrintDialog, QPrinter
from PySide6.QtWidgets import (QAbstractItemView, QListWidget, QListWidgetItem, QMessageBox,
                               QProgressDialog, QSizePolicy, QToolButton, QWidget)

from ..core.i18n import is_rtl, tr
from ..core.pdf_ops import IMAGE_EXTS, is_image
from . import theme

OFFICE_EXTS = {".docx", ".doc", ".docm", ".rtf", ".odt", ".xlsx", ".xls", ".xlsm", ".csv", ".ods",
               ".pptx", ".ppt", ".pptm", ".ppsx", ".pps", ".odp"}

OPEN_FILTER_ALL = tr("الملفات المدعومة (*.pdf *.jpg *.jpeg *.png *.bmp *.tif *.tiff *.gif *.webp *.jfif *.docx *.doc *.xlsx *.xls *.csv *.pptx *.ppt *.ppsx);;PDF (*.pdf);;الصور (*.jpg *.jpeg *.png *.bmp *.tif *.tiff *.gif *.webp);;Word / Excel / PowerPoint (*.docx *.doc *.xlsx *.xls *.csv *.pptx *.ppt *.ppsx);;كل الملفات (*.*)")
IMAGE_FILTER = tr("الصور (*.jpg *.jpeg *.png *.bmp *.tif *.tiff *.gif *.webp *.jfif)")
PDF_FILTER = "PDF (*.pdf)"


# ---------------------------------------------------------------- conversions
def fitz_pixmap_to_qimage(pix: fitz.Pixmap) -> QImage:
    fmt = QImage.Format_RGBA8888 if pix.alpha else QImage.Format_RGB888
    return QImage(pix.samples, pix.width, pix.height, pix.stride, fmt).copy()


def bgr_to_qimage(arr: np.ndarray) -> QImage:
    rgb = np.ascontiguousarray(arr[..., ::-1])
    h, w = rgb.shape[:2]
    return QImage(rgb.data, w, h, 3 * w, QImage.Format_RGB888).copy()


def thumbnail_for(path: str, size: int = 140) -> QIcon:
    try:
        ext = os.path.splitext(path)[1].lower()
        if ext in OFFICE_EXTS:
            from . import theme
            if ext in (".docx", ".doc", ".docm", ".rtf", ".odt"):
                return theme.icon("mdi6.file-word-box", color="#2b579a")
            if ext in (".pptx", ".ppt", ".pptm", ".ppsx", ".pps", ".odp"):
                return theme.icon("mdi6.file-powerpoint-box", color="#c43e1c")
            return theme.icon("mdi6.file-excel-box", color="#217346")
        if is_image(path):
            img = QImage(path)
            if img.isNull():  # formats Qt can't read -> use PyMuPDF
                doc = fitz.open(path)
                img = fitz_pixmap_to_qimage(doc[0].get_pixmap(dpi=40))
                doc.close()
        else:
            doc = fitz.open(path)
            page = doc[0]
            zoom = size / max(page.rect.width, page.rect.height)
            img = fitz_pixmap_to_qimage(page.get_pixmap(matrix=fitz.Matrix(zoom, zoom), alpha=False))
            doc.close()
        return QIcon(QPixmap.fromImage(img.scaled(size, size, Qt.KeepAspectRatio, Qt.SmoothTransformation)))
    except Exception:
        return QIcon()


# ---------------------------------------------------------------- background work
class Worker(QThread):
    progress = Signal(int, int)
    finished_ok = Signal(object)
    failed = Signal(str)

    def __init__(self, fn, *args, **kwargs):
        super().__init__()
        self.fn, self.args, self.kwargs = fn, args, kwargs

    def run(self):
        try:
            result = self.fn(*self.args, progress=self._report, **self.kwargs)
            self.finished_ok.emit(result)
        except Exception as e:  # noqa: BLE001
            traceback.print_exc()
            self.failed.emit(str(e))

    def _report(self, done, total):
        self.progress.emit(done, total)


def run_with_progress(parent: QWidget, title: str, fn, *args, on_done=None, **kwargs):
    """Run fn(*args, progress=cb, **kwargs) in a thread, showing a progress dialog."""
    dlg = QProgressDialog(title, None, 0, 0, parent)
    dlg.setWindowTitle(tr("يرجى الانتظار"))
    dlg.setWindowModality(Qt.WindowModal)
    dlg.setMinimumDuration(0)
    dlg.setLayoutDirection(Qt.RightToLeft)
    worker = Worker(fn, *args, **kwargs)

    def prog(done, total):
        dlg.setMaximum(total)
        dlg.setValue(done)

    def ok(result):
        dlg.close()
        if on_done:
            on_done(result)

    def fail(msg):
        dlg.close()
        QMessageBox.critical(parent, tr("خطأ"), tr("حدث خطأ:") + f"\n{msg}")

    worker.progress.connect(prog)
    worker.finished_ok.connect(ok)
    worker.failed.connect(fail)
    parent._worker = worker  # keep a reference
    worker.start()
    dlg.show()
    return worker


# ---------------------------------------------------------------- file list
class FileListWidget(QListWidget):
    """Thumbnail list; accepts files dropped from Explorer and can be reordered by dragging."""
    changed = Signal()

    def __init__(self, parent=None, accept_pdf=True):
        super().__init__(parent)
        self.accept_pdf = accept_pdf
        self.setViewMode(QListWidget.IconMode)
        self.setIconSize(QSize(130, 130))
        self.setGridSize(QSize(160, 175))
        self.setResizeMode(QListWidget.Adjust)
        self.setMovement(QListWidget.Snap)
        self.setSelectionMode(QAbstractItemView.ExtendedSelection)
        self.setDragDropMode(QAbstractItemView.DragDrop)
        self.setDefaultDropAction(Qt.MoveAction)
        self.setAcceptDrops(True)
        self.setWordWrap(True)
        self.model().rowsMoved.connect(lambda *a: self.changed.emit())

    copy_dir: str | None = None  # when set, files are copied here first (so edits never touch originals)

    def add_files(self, paths):
        if self.copy_dir:
            import shutil
            import time
            copied = []
            for p in paths:
                if p.lower().endswith(".pdf"):  # documents become editable page images
                    try:
                        doc = fitz.open(p)
                        base = os.path.splitext(os.path.basename(p))[0]
                        for page in doc:
                            dst = os.path.join(self.copy_dir, f"{int(time.time() * 1000)}_{base}_{page.number + 1}.png")
                            page.get_pixmap(dpi=200, alpha=False).save(dst)
                            copied.append(dst)
                        doc.close()
                    except Exception:
                        pass
                    continue
                if os.path.splitext(p)[1].lower() in IMAGE_EXTS and not os.path.abspath(p).startswith(
                        os.path.abspath(self.copy_dir)) and "pdf_scan_studio" not in p:
                    dst = os.path.join(self.copy_dir, f"{int(time.time() * 1000)}_{os.path.basename(p)}")
                    shutil.copy(p, dst)
                    copied.append(dst)
                else:
                    copied.append(p)
            paths = copied
        for p in paths:
            ext = os.path.splitext(p)[1].lower()
            if ext in IMAGE_EXTS or (self.accept_pdf and (ext == ".pdf" or (ext in OFFICE_EXTS and not self.copy_dir))):
                item = QListWidgetItem(thumbnail_for(p), os.path.basename(p))
                item.setData(Qt.UserRole, p)
                item.setToolTip(p)
                self.addItem(item)
        self.changed.emit()

    def files(self) -> list[str]:
        return [self.item(i).data(Qt.UserRole) for i in range(self.count())]

    def remove_selected(self):
        for item in self.selectedItems():
            self.takeItem(self.row(item))
        self.changed.emit()

    def move_selected(self, delta: int):
        rows = sorted(self.row(i) for i in self.selectedItems())
        if not rows:
            return
        if delta > 0:
            rows.reverse()
        for r in rows:
            nr = r + delta
            if 0 <= nr < self.count():
                item = self.takeItem(r)
                self.insertItem(nr, item)
                item.setSelected(True)
        self.changed.emit()

    def sort_by_name(self):
        files = sorted(self.files(), key=lambda p: os.path.basename(p).lower())
        self.clear()
        self.add_files(files)

    # drag & drop from the file manager
    def dragEnterEvent(self, e):
        if e.mimeData().hasUrls():
            e.acceptProposedAction()
        else:
            super().dragEnterEvent(e)

    def dragMoveEvent(self, e):
        if e.mimeData().hasUrls():
            e.acceptProposedAction()
        else:
            super().dragMoveEvent(e)

    def dropEvent(self, e):
        if e.mimeData().hasUrls() and e.source() is not self:
            paths = [u.toLocalFile() for u in e.mimeData().urls() if u.isLocalFile()]
            expanded = []
            for p in paths:
                if os.path.isdir(p):
                    expanded += sorted(os.path.join(p, f) for f in os.listdir(p))
                else:
                    expanded.append(p)
            self.add_files(expanded)
            e.acceptProposedAction()
        else:
            super().dropEvent(e)
            self.changed.emit()


# ---------------------------------------------------------------- tiles and file icons
def tile_button(icon_name: str, text: str, color: str, slot) -> QToolButton:
    """A big button with its text under the icon."""
    b = QToolButton()
    b.setObjectName("tile")
    b.setToolButtonStyle(Qt.ToolButtonTextUnderIcon)
    b.setIcon(theme.icon(icon_name, color=color))
    b.setIconSize(QSize(44, 44))
    if len(text) > 26:   # two lines, broken at the space nearest the middle
        cut = min((i for i, c in enumerate(text) if c == " "), key=lambda i: abs(i - len(text) / 2), default=0)
        lines = [text[:cut], text[cut + 1:]] if cut else [text]
    else:
        lines = [text]
    # the marks keep "فتح ملف PDF" in its right order (Qt lays a button's text out left to right)
    b.setText("\n".join(f"\u202b{t}\u202c" if is_rtl() else t for t in lines))
    b.setMinimumHeight(130)
    b.setSizePolicy(QSizePolicy.Ignored, QSizePolicy.Fixed)
    b.setCursor(Qt.PointingHandCursor)
    b.clicked.connect(slot)
    return b


_FILE_ICONS = (({".pdf"}, "file-pdf-box", "#e53935"),
               ({".docx", ".doc", ".docm", ".rtf", ".odt"}, "file-word-outline", "#2b579a"),
               ({".xlsx", ".xls", ".xlsm", ".csv", ".ods"}, "file-excel-outline", "#217346"),
               ({".pptx", ".ppt", ".pptm", ".ppsx", ".pps"}, "file-powerpoint-outline", "#c43e1c"))


def file_icon(path: str) -> QIcon:
    ext = os.path.splitext(path)[1].lower()
    for exts, name, color in _FILE_ICONS:
        if ext in exts:
            return theme.icon("mdi6." + name, color=color)
    return theme.icon("mdi6.file-image-outline", color="#1e88e5")


# ---------------------------------------------------------------- printing
def print_pdf(parent: QWidget, doc: fitz.Document, title: str = tr("مستند")) -> bool:
    """Show the Windows print dialog (any installed printer) and print every page, fitted to paper."""
    if doc is None or len(doc) == 0:
        return False
    printer = QPrinter(QPrinter.HighResolution)
    printer.setDocName(title)
    from ..core import settings
    preferred = settings.get("printer/default")
    if preferred:
        from PySide6.QtPrintSupport import QPrinterInfo
        if preferred in QPrinterInfo.availablePrinterNames():
            printer.setPrinterName(preferred)
    printer.setFromTo(1, len(doc))
    dlg = QPrintDialog(printer, parent)
    dlg.setWindowTitle(tr("طباعة"))
    dlg.setOption(QPrintDialog.PrintPageRange, True)
    dlg.setMinMax(1, len(doc))
    if dlg.exec() != QPrintDialog.Accepted:
        return False

    if printer.printRange() == QPrinter.PageRange:
        pages = list(range(printer.fromPage() - 1, printer.toPage()))
    else:
        pages = list(range(len(doc)))
    copies = 1  # QPrinter handles copies itself
    dpi = min(printer.resolution(), 300)

    painter = QPainter()
    if not painter.begin(printer):
        QMessageBox.critical(parent, tr("خطأ"), tr("تعذر بدء الطباعة على هذه الطابعة"))
        return False
    try:
        first = True
        for _ in range(copies):
            for pno in pages:
                if not first:
                    printer.newPage()
                first = False
                page = doc[pno]
                pix = page.get_pixmap(dpi=dpi, alpha=False)
                img = fitz_pixmap_to_qimage(pix)
                area = painter.viewport()
                # rotate landscape pages on portrait paper (and vice versa) for best fit
                if (img.width() > img.height()) != (area.width() > area.height()):
                    from PySide6.QtGui import QTransform
                    img = img.transformed(QTransform().rotate(90), Qt.SmoothTransformation)
                size = img.size()
                size.scale(area.size(), Qt.KeepAspectRatio)
                x = (area.width() - size.width()) / 2
                y = (area.height() - size.height()) / 2
                painter.drawImage(QRectF(x, y, size.width(), size.height()), img)
    finally:
        painter.end()
    return True


def print_files(parent: QWidget, files: list[str]):
    """Print images and/or PDFs (merged in order)."""
    from ..core.pdf_ops import merge_to_pdf
    import tempfile
    if not files:
        QMessageBox.information(parent, tr("طباعة"), tr("لا توجد ملفات للطباعة"))
        return
    tmp = os.path.join(tempfile.gettempdir(), "pdf_scan_studio_print.pdf")
    merge_to_pdf(files, tmp, page_size="A4", margin=10)
    doc = fitz.open(tmp)
    try:
        print_pdf(parent, doc, tr("طباعة"))
    finally:
        doc.close()
