"""PDF viewer/editor: write Arabic/English text, draw, highlight, shapes, white-out, images/signatures, page tools, print."""
from __future__ import annotations

import os
import tempfile

import pymupdf as fitz  # PyMuPDF
from PySide6.QtCore import QPointF, QRectF, Qt, Signal, QSize
from PySide6.QtGui import (QAction, QActionGroup, QBrush, QColor, QIcon, QKeySequence, QPainterPath,
                           QPen, QPixmap)
from PySide6.QtWidgets import (QCheckBox, QColorDialog, QDialog, QDialogButtonBox, QFileDialog,
                               QFormLayout, QGraphicsPathItem, QGraphicsPixmapItem, QGraphicsRectItem,
                               QGraphicsScene, QGraphicsView, QHBoxLayout, QLabel, QListWidget,
                               QListWidgetItem, QMessageBox, QPlainTextEdit, QSpinBox, QSplitter,
                               QToolBar, QToolButton, QVBoxLayout, QWidget, QDoubleSpinBox)

from ..core import pdf_ops
from .common import OPEN_FILTER_ALL, IMAGE_FILTER, PDF_FILTER, fitz_pixmap_to_qimage, print_pdf

TOOLS = [
    ("browse", "تصفح", "✋"),
    ("text", "كتابة نص", "T"),
    ("pen", "قلم حر", "✎"),
    ("highlight", "تظليل", "▤"),
    ("rect", "مستطيل", "▭"),
    ("whiteout", "تغطية/مسح", "⬜"),
    ("image", "صورة / توقيع", "🖼"),
]


class TextDialog(QDialog):
    def __init__(self, parent, size, color, bold):
        super().__init__(parent)
        self.setWindowTitle("كتابة نص")
        self.setLayoutDirection(Qt.RightToLeft)
        self.edit = QPlainTextEdit()
        self.edit.setPlaceholderText("اكتب النص هنا (عربي أو إنجليزي)...")
        self.size = QDoubleSpinBox()
        self.size.setRange(4, 120)
        self.size.setValue(size)
        self.bold = QCheckBox("غامق")
        self.bold.setChecked(bold)
        self.color = QColor(color)
        self.color_btn = QToolButton()
        self.color_btn.setText("اللون")
        self.color_btn.clicked.connect(self.pick)
        self._paint_btn()
        form = QFormLayout()
        form.addRow("حجم الخط:", self.size)
        form.addRow("", self.bold)
        form.addRow("لون النص:", self.color_btn)
        bb = QDialogButtonBox(QDialogButtonBox.Ok | QDialogButtonBox.Cancel)
        bb.button(QDialogButtonBox.Ok).setText("إدراج")
        bb.button(QDialogButtonBox.Cancel).setText("إلغاء")
        bb.accepted.connect(self.accept)
        bb.rejected.connect(self.reject)
        lay = QVBoxLayout(self)
        lay.addWidget(self.edit)
        lay.addLayout(form)
        lay.addWidget(bb)
        self.resize(420, 300)

    def _paint_btn(self):
        pm = QPixmap(16, 16)
        pm.fill(self.color)
        self.color_btn.setIcon(QIcon(pm))

    def pick(self):
        c = QColorDialog.getColor(self.color, self, "اختر اللون")
        if c.isValid():
            self.color = c
            self._paint_btn()


class PageView(QGraphicsView):
    """Displays one page; reports drawn shapes in page (PDF) coordinates."""
    rect_drawn = Signal(QRectF)
    path_drawn = Signal(list)
    clicked = Signal(QPointF)
    wheel_zoom = Signal(int)

    def __init__(self):
        super().__init__()
        self.setScene(QGraphicsScene(self))
        self.setBackgroundBrush(QColor("#5a5f66"))
        self.setAlignment(Qt.AlignCenter)
        self.setLayoutDirection(Qt.LeftToRight)
        self.tool = "browse"
        self.pen_color = QColor("blue")
        self._start = None
        self._temp = None
        self._points = []
        self.page_item = None
        self.setDragMode(QGraphicsView.ScrollHandDrag)

    def set_image(self, img):
        self.scene().clear()
        self.page_item = QGraphicsPixmapItem(QPixmap.fromImage(img))
        self.scene().addItem(self.page_item)
        self.scene().setSceneRect(QRectF(img.rect()))
        self._temp = None

    def set_tool(self, tool):
        self.tool = tool
        self.setDragMode(QGraphicsView.ScrollHandDrag if tool == "browse" else QGraphicsView.NoDrag)
        self.viewport().setCursor(Qt.OpenHandCursor if tool == "browse" else Qt.CrossCursor)

    def wheelEvent(self, e):
        if e.modifiers() & Qt.ControlModifier:
            self.wheel_zoom.emit(1 if e.angleDelta().y() > 0 else -1)
        else:
            super().wheelEvent(e)

    def mousePressEvent(self, e):
        if self.tool == "browse" or self.page_item is None or e.button() != Qt.LeftButton:
            return super().mousePressEvent(e)
        p = self.mapToScene(e.position().toPoint())
        self._start = p
        if self.tool == "pen":
            self._points = [p]
            path = QPainterPath(p)
            self._temp = QGraphicsPathItem(path)
            self._temp.setPen(QPen(self.pen_color, 2))
        else:
            self._temp = QGraphicsRectItem(QRectF(p, p))
            self._temp.setPen(QPen(QColor("#d32f2f"), 1, Qt.DashLine))
            self._temp.setBrush(QBrush(QColor(255, 235, 59, 60)))
        self.scene().addItem(self._temp)

    def mouseMoveEvent(self, e):
        if self._start is None or self._temp is None:
            return super().mouseMoveEvent(e)
        p = self.mapToScene(e.position().toPoint())
        if self.tool == "pen":
            self._points.append(p)
            path = self._temp.path()
            path.lineTo(p)
            self._temp.setPath(path)
        else:
            self._temp.setRect(QRectF(self._start, p).normalized())

    def mouseReleaseEvent(self, e):
        if self._start is None:
            return super().mouseReleaseEvent(e)
        p = self.mapToScene(e.position().toPoint())
        start = self._start
        self._start = None
        if self._temp is not None:
            self.scene().removeItem(self._temp)
            self._temp = None
        if self.tool == "pen":
            pts = self._points
            self._points = []
            if len(pts) > 1:
                self.path_drawn.emit(pts)
            return
        r = QRectF(start, p).normalized()
        if r.width() < 5 and r.height() < 5:
            self.clicked.emit(p)
        else:
            self.rect_drawn.emit(r)


class EditorTab(QWidget):
    status = Signal(str)

    def __init__(self):
        super().__init__()
        self.doc: fitz.Document | None = None
        self.path: str | None = None
        self.page_no = 0
        self.zoom = 1.25
        self.undo_stack: list[bytes] = []
        self.dirty = False
        self.color = QColor("#0d47a1")
        self.font_size = 14.0
        self.bold = False

        self.view = PageView()
        self.view.rect_drawn.connect(self.on_rect)
        self.view.path_drawn.connect(self.on_path)
        self.view.clicked.connect(self.on_click)
        self.view.wheel_zoom.connect(lambda d: self.set_zoom(self.zoom * (1.15 if d > 0 else 1 / 1.15)))

        self.thumbs = QListWidget()
        self.thumbs.setViewMode(QListWidget.IconMode)
        self.thumbs.setIconSize(QSize(110, 140))
        self.thumbs.setFlow(QListWidget.TopToBottom)
        self.thumbs.setWrapping(False)
        self.thumbs.setMovement(QListWidget.Static)
        self.thumbs.setFixedWidth(150)
        self.thumbs.currentRowChanged.connect(self.go_to)

        tb = self._build_toolbar()
        tb2 = self._build_tool_toolbar()

        splitter = QSplitter()
        splitter.addWidget(self.thumbs)
        splitter.addWidget(self.view)
        splitter.setStretchFactor(1, 1)

        self.page_label = QLabel("لا يوجد ملف مفتوح — افتح ملف PDF أو صورة للبدء")
        lay = QVBoxLayout(self)
        lay.setContentsMargins(4, 4, 4, 4)
        lay.addWidget(tb)
        lay.addWidget(tb2)
        lay.addWidget(splitter, 1)
        lay.addWidget(self.page_label)

    # ------------------------------------------------------------ toolbars
    def _act(self, tb, text, slot, shortcut=None, tip=None):
        a = QAction(text, self)
        a.triggered.connect(slot)
        if shortcut:
            a.setShortcut(QKeySequence(shortcut))
        if tip:
            a.setToolTip(tip)
        tb.addAction(a)
        return a

    def _build_toolbar(self):
        tb = QToolBar()
        tb.setToolButtonStyle(Qt.ToolButtonTextOnly)
        self._act(tb, "📂 فتح", self.open_dialog, "Ctrl+O")
        self._act(tb, "💾 حفظ", self.save, "Ctrl+S")
        self._act(tb, "حفظ باسم", self.save_as, "Ctrl+Shift+S")
        self._act(tb, "🖨 طباعة", self.print_doc, "Ctrl+P")
        tb.addSeparator()
        self._act(tb, "↶ تراجع", self.undo, "Ctrl+Z")
        tb.addSeparator()
        self._act(tb, "◀ السابقة", lambda: self.go_to(self.page_no - 1), "PgUp")
        self._act(tb, "التالية ▶", lambda: self.go_to(self.page_no + 1), "PgDown")
        self._act(tb, "＋ تكبير", lambda: self.set_zoom(self.zoom * 1.2), "Ctrl++")
        self._act(tb, "－ تصغير", lambda: self.set_zoom(self.zoom / 1.2), "Ctrl+-")
        self._act(tb, "ملاءمة", self.fit_width)
        tb.addSeparator()
        self._act(tb, "⟳ تدوير الصفحة", self.rotate_page)
        self._act(tb, "🗑 حذف الصفحة", self.delete_page)
        self._act(tb, "➕ صفحة فارغة", self.add_blank)
        self._act(tb, "📎 إلحاق ملفات/صور", self.append_files)
        self._act(tb, "استخراج صفحات", self.extract_pages)
        return tb

    def _build_tool_toolbar(self):
        tb = QToolBar()
        tb.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        tb.addWidget(QLabel(" الأداة: "))
        group = QActionGroup(self)
        group.setExclusive(True)
        self.tool_actions = {}
        for key, label, icon in TOOLS:
            a = QAction(f"{icon} {label}", self)
            a.setCheckable(True)
            a.triggered.connect(lambda checked, k=key: self.set_tool(k))
            group.addAction(a)
            tb.addAction(a)
            self.tool_actions[key] = a
        self.tool_actions["browse"].setChecked(True)
        tb.addSeparator()
        self.color_btn = QToolButton()
        self.color_btn.setText("اللون")
        self.color_btn.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        self.color_btn.clicked.connect(self.pick_color)
        tb.addWidget(self.color_btn)
        tb.addWidget(QLabel(" سُمك القلم: "))
        self.width_spin = QDoubleSpinBox()
        self.width_spin.setRange(0.5, 20)
        self.width_spin.setValue(2)
        tb.addWidget(self.width_spin)
        self._paint_color()
        return tb

    def _paint_color(self):
        pm = QPixmap(16, 16)
        pm.fill(self.color)
        self.color_btn.setIcon(QIcon(pm))
        self.view.pen_color = self.color

    def pick_color(self):
        c = QColorDialog.getColor(self.color, self, "اختر اللون")
        if c.isValid():
            self.color = c
            self._paint_color()

    def set_tool(self, key):
        self.view.set_tool(key)
        hints = {
            "browse": "اسحب للتنقل داخل الصفحة. Ctrl + عجلة الفأرة للتكبير.",
            "text": "انقر في مكان الكتابة أو ارسم مربعاً للنص.",
            "pen": "ارسم بالفأرة مباشرة على الصفحة.",
            "highlight": "ارسم مربعاً حول النص المراد تظليله.",
            "rect": "ارسم مستطيلاً.",
            "whiteout": "ارسم مربعاً لتغطيته باللون الأبيض (لإخفاء أو استبدال نص).",
            "image": "ارسم مربعاً لوضع صورة أو توقيع فيه.",
        }
        self.status.emit(hints.get(key, ""))

    # ------------------------------------------------------------ file handling
    def open_dialog(self):
        if not self.maybe_save():
            return
        path, _ = QFileDialog.getOpenFileName(self, "فتح ملف", "", OPEN_FILTER_ALL)
        if path:
            self.open_file(path)

    def open_file(self, path):
        try:
            doc = fitz.open(path)
            if not doc.is_pdf:  # image or other format -> convert to PDF in memory
                pdf = fitz.open("pdf", doc.convert_to_pdf())
                doc.close()
                doc = pdf
                path = os.path.splitext(path)[0] + ".pdf"
                self.dirty = True
            else:
                self.dirty = False
            if doc.needs_pass:
                from PySide6.QtWidgets import QInputDialog, QLineEdit
                pw, ok = QInputDialog.getText(self, "ملف محمي", "أدخل كلمة المرور:", QLineEdit.Password)
                if not ok or not doc.authenticate(pw):
                    QMessageBox.warning(self, "خطأ", "كلمة المرور غير صحيحة")
                    return
        except Exception as e:
            QMessageBox.critical(self, "خطأ", f"تعذر فتح الملف:\n{e}")
            return
        self.load_doc(doc, path)

    def load_doc(self, doc, path, dirty=None):
        if self.doc is not None and self.doc is not doc:
            self.doc.close()
        self.doc = doc
        self.path = path
        if dirty is not None:
            self.dirty = dirty
        self.undo_stack.clear()
        self.page_no = 0
        self.refresh_thumbs()
        self.fit_width()
        window = self.window()
        if window:
            window.setWindowTitle(f"{os.path.basename(path)} — برنامج PDF الشامل")

    def open_bytes(self, data: bytes, suggested_path: str):
        self.load_doc(fitz.open("pdf", data), suggested_path, dirty=True)

    def maybe_save(self) -> bool:
        if self.doc is None or not self.dirty:
            return True
        r = QMessageBox.question(self, "حفظ التغييرات", "هل تريد حفظ التغييرات على الملف الحالي؟",
                                 QMessageBox.Yes | QMessageBox.No | QMessageBox.Cancel)
        if r == QMessageBox.Cancel:
            return False
        if r == QMessageBox.Yes:
            return self.save()
        return True

    def save(self) -> bool:
        if self.doc is None:
            return False
        if not self.path or not os.path.exists(os.path.dirname(self.path) or "."):
            return self.save_as()
        return self._write(self.path)

    def save_as(self) -> bool:
        if self.doc is None:
            return False
        path, _ = QFileDialog.getSaveFileName(self, "حفظ باسم", self.path or "document.pdf", PDF_FILTER)
        if not path:
            return False
        if not path.lower().endswith(".pdf"):
            path += ".pdf"
        return self._write(path)

    def _write(self, path) -> bool:
        try:
            tmp = os.path.join(tempfile.gettempdir(), "pdf_scan_studio_save.pdf")
            self.doc.save(tmp, garbage=3, deflate=True)
            data = open(tmp, "rb").read()
            # the original may be open by us -> reopen from memory, then overwrite
            self.doc.close()
            with open(path, "wb") as f:
                f.write(data)
            self.doc = fitz.open("pdf", data)
            self.path = path
            self.dirty = False
            self.render()
            self.status.emit(f"تم الحفظ: {path}")
            return True
        except Exception as e:
            QMessageBox.critical(self, "خطأ", f"تعذر الحفظ:\n{e}")
            return False

    def print_doc(self):
        if self.doc is None:
            QMessageBox.information(self, "طباعة", "افتح ملفاً أولاً")
            return
        print_pdf(self, self.doc, os.path.basename(self.path or "document"))

    # ------------------------------------------------------------ rendering
    def refresh_thumbs(self):
        self.thumbs.blockSignals(True)
        self.thumbs.clear()
        if self.doc:
            for page in self.doc:
                z = 100 / max(page.rect.width, page.rect.height)
                img = fitz_pixmap_to_qimage(page.get_pixmap(matrix=fitz.Matrix(z, z), alpha=False))
                item = QListWidgetItem(QIcon(QPixmap.fromImage(img)), str(page.number + 1))
                self.thumbs.addItem(item)
            self.thumbs.setCurrentRow(self.page_no)
        self.thumbs.blockSignals(False)

    def update_thumb(self, pno):
        if not self.doc or pno >= self.thumbs.count():
            return
        page = self.doc[pno]
        z = 100 / max(page.rect.width, page.rect.height)
        img = fitz_pixmap_to_qimage(page.get_pixmap(matrix=fitz.Matrix(z, z), alpha=False))
        self.thumbs.item(pno).setIcon(QIcon(QPixmap.fromImage(img)))

    def render(self):
        if not self.doc:
            return
        self.page_no = max(0, min(self.page_no, len(self.doc) - 1))
        page = self.doc[self.page_no]
        dpr = self.devicePixelRatioF()
        pix = page.get_pixmap(matrix=fitz.Matrix(self.zoom * dpr, self.zoom * dpr), alpha=False)
        img = fitz_pixmap_to_qimage(pix)
        img.setDevicePixelRatio(dpr)
        self.view.set_image(img)
        self.view.scene().setSceneRect(QRectF(0, 0, pix.width / dpr, pix.height / dpr))
        self.page_label.setText(f"صفحة {self.page_no + 1} من {len(self.doc)}   |   تكبير {int(self.zoom * 100)}%"
                                + ("   |   (تغييرات غير محفوظة)" if self.dirty else ""))

    def go_to(self, n):
        if not self.doc or not (0 <= n < len(self.doc)):
            return
        self.page_no = n
        self.thumbs.blockSignals(True)
        self.thumbs.setCurrentRow(n)
        self.thumbs.blockSignals(False)
        self.render()

    def set_zoom(self, z):
        self.zoom = max(0.2, min(6.0, z))
        self.render()

    def fit_width(self):
        if not self.doc:
            return
        page = self.doc[self.page_no]
        w = self.view.viewport().width() - 30
        self.zoom = max(0.2, min(6.0, w / page.rect.width)) if w > 100 else 1.25
        self.render()

    # ------------------------------------------------------------ coordinates
    def _to_pdf_point(self, p: QPointF) -> fitz.Point:
        page = self.doc[self.page_no]
        return fitz.Point(p.x() / self.zoom, p.y() / self.zoom) * page.derotation_matrix

    def _to_pdf_rect(self, r: QRectF) -> fitz.Rect:
        a = self._to_pdf_point(r.topLeft())
        b = self._to_pdf_point(r.bottomRight())
        return fitz.Rect(a, b).normalize()

    def _rgb(self):
        return (self.color.redF(), self.color.greenF(), self.color.blueF())

    # ------------------------------------------------------------ editing
    def _snapshot(self):
        self.undo_stack.append(self.doc.tobytes())
        if len(self.undo_stack) > 25:
            self.undo_stack.pop(0)

    def _changed(self, all_pages=False):
        self.dirty = True
        if all_pages:
            self.refresh_thumbs()
        else:
            self.update_thumb(self.page_no)
        self.render()

    def undo(self):
        if not self.undo_stack:
            self.status.emit("لا يوجد ما يمكن التراجع عنه")
            return
        data = self.undo_stack.pop()
        self.doc.close()
        self.doc = fitz.open("pdf", data)
        self._changed(all_pages=True)

    def on_click(self, p: QPointF):
        if not self.doc:
            return
        if self.view.tool == "text":
            pt = self._to_pdf_point(p)
            self.write_text(fitz.Rect(pt.x, pt.y, pt.x + 200, pt.y + 60), anchor_click=pt)

    def on_rect(self, r: QRectF):
        if not self.doc:
            return
        tool = self.view.tool
        rect = self._to_pdf_rect(r)
        page = self.doc[self.page_no]
        if tool == "text":
            self.write_text(rect)
        elif tool == "highlight":
            self._snapshot()
            pdf_ops.add_highlight_rect(page, rect, color=self._rgb() if self.color != QColor("#0d47a1") else (1, 1, 0))
            self._changed()
        elif tool == "rect":
            self._snapshot()
            pdf_ops.add_rect(page, rect, color=self._rgb(), width=self.width_spin.value())
            self._changed()
        elif tool == "whiteout":
            self._snapshot()
            pdf_ops.add_whiteout(page, rect)
            self._changed()
        elif tool == "image":
            path, _ = QFileDialog.getOpenFileName(self, "اختر صورة أو توقيع", "", IMAGE_FILTER)
            if path:
                self._snapshot()
                try:
                    pdf_ops.insert_image(page, rect, path)
                    self._changed()
                except Exception as e:
                    self.undo_stack.pop()
                    QMessageBox.critical(self, "خطأ", f"تعذر إدراج الصورة:\n{e}")

    def write_text(self, rect: fitz.Rect, anchor_click=None):
        dlg = TextDialog(self, self.font_size, self.color, self.bold)
        if dlg.exec() != QDialog.Accepted:
            return
        text = dlg.edit.toPlainText().strip()
        if not text:
            return
        self.font_size = dlg.size.value()
        self.bold = dlg.bold.isChecked()
        self.color = dlg.color
        self._paint_color()
        page = self.doc[self.page_no]
        if anchor_click is not None:
            has_arabic = any("؀" <= ch <= "ۿ" for ch in text)
            longest = max(len(line) for line in text.split("\n"))
            width = min(page.rect.width - 10, max(60, longest * self.font_size * 0.62 + 20))
            lines = text.count("\n") + 1
            height = lines * self.font_size * 1.6 + 10
            x, y = anchor_click.x, anchor_click.y - self.font_size * 0.8
            if has_arabic:
                rect = fitz.Rect(max(5, x - width), y, x, y + height)
            else:
                rect = fitz.Rect(x, y, min(page.rect.width - 5, x + width), y + height)
        self._snapshot()
        c = self.color
        ok = pdf_ops.insert_text(page, rect, text, fontsize=self.font_size,
                                 color=(c.redF(), c.greenF(), c.blueF()), bold=self.bold)
        if not ok:
            QMessageBox.warning(self, "تنبيه", "النص أكبر من المساحة المتاحة، جرّب مربعاً أكبر أو خطاً أصغر.")
        self._changed()

    def on_path(self, pts):
        if not self.doc:
            return
        points = [tuple(self._to_pdf_point(p)) for p in pts]
        self._snapshot()
        pdf_ops.add_ink(self.doc[self.page_no], points, color=self._rgb(), width=self.width_spin.value())
        self._changed()

    # ------------------------------------------------------------ page tools
    def rotate_page(self):
        if not self.doc:
            return
        self._snapshot()
        page = self.doc[self.page_no]
        page.set_rotation((page.rotation + 90) % 360)
        self._changed()

    def delete_page(self):
        if not self.doc:
            return
        if len(self.doc) == 1:
            QMessageBox.information(self, "حذف", "لا يمكن حذف الصفحة الوحيدة في الملف")
            return
        if QMessageBox.question(self, "حذف", f"حذف الصفحة {self.page_no + 1}؟") != QMessageBox.Yes:
            return
        self._snapshot()
        self.doc.delete_page(self.page_no)
        self.page_no = min(self.page_no, len(self.doc) - 1)
        self._changed(all_pages=True)

    def add_blank(self):
        if not self.doc:
            self.doc = fitz.open()
            self.path = None
        else:
            self._snapshot()
        ref = self.doc[self.page_no].rect if len(self.doc) else fitz.paper_rect("a4")
        self.doc.new_page(self.page_no + 1 if len(self.doc) else 0, width=ref.width, height=ref.height)
        if len(self.doc) > 1:
            self.page_no += 1
        self._changed(all_pages=True)

    def append_files(self):
        paths, _ = QFileDialog.getOpenFileNames(self, "إلحاق ملفات أو صور", "", OPEN_FILTER_ALL)
        if not paths:
            return
        tmp = os.path.join(tempfile.gettempdir(), "pdf_scan_studio_append.pdf")
        pdf_ops.merge_to_pdf(paths, tmp)
        if self.doc is None:
            self.load_doc(fitz.open("pdf", open(tmp, "rb").read()), os.path.splitext(paths[0])[0] + ".pdf", dirty=True)
            return
        self._snapshot()
        src = fitz.open(tmp)
        self.doc.insert_pdf(src)
        src.close()
        self._changed(all_pages=True)

    def extract_pages(self):
        if not self.doc:
            return
        from PySide6.QtWidgets import QInputDialog
        text, ok = QInputDialog.getText(self, "استخراج صفحات",
                                        f"أرقام الصفحات (مثال: 1-3,5) من 1 إلى {len(self.doc)}:")
        if not ok or not text.strip():
            return
        pages = []
        try:
            for part in text.replace("،", ",").split(","):
                part = part.strip()
                if "-" in part:
                    a, b = part.split("-")
                    pages += list(range(int(a), int(b) + 1))
                elif part:
                    pages.append(int(part))
            pages = [p - 1 for p in pages if 1 <= p <= len(self.doc)]
        except ValueError:
            QMessageBox.warning(self, "خطأ", "صيغة غير صحيحة")
            return
        if not pages:
            return
        path, _ = QFileDialog.getSaveFileName(self, "حفظ الصفحات المستخرجة", "extract.pdf", PDF_FILTER)
        if not path:
            return
        out = fitz.open()
        for p in pages:
            out.insert_pdf(self.doc, from_page=p, to_page=p)
        out.save(path)
        out.close()
        self.status.emit(f"تم حفظ {len(pages)} صفحة في {path}")
