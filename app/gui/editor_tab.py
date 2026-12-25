"""PDF viewer/editor: text with any installed font, pen, highlight, shapes, cover brush with colour picker,
AI object removal, images/signatures, page tools, zoom, print."""
from __future__ import annotations

import copy
import os
import tempfile
from dataclasses import dataclass

from ..core.lazy import cv2
import numpy as np
import pymupdf as fitz  # PyMuPDF
from PySide6.QtCore import QBuffer, QEvent, QEventLoop, QIODevice, QPointF, QRectF, QSize, Qt, QTimer, Signal
from PySide6.QtGui import (QAction, QActionGroup, QBrush, QColor, QFont, QIcon, QImage, QKeySequence, QPainter, QPainterPath,
                           QPen, QPixmap, QShortcut)
from PySide6.QtWidgets import (QApplication, QGraphicsItem, QStyle, QCheckBox, QColorDialog, QDialog, QDialogButtonBox, QDoubleSpinBox, QFileDialog,
                               QFontComboBox, QFormLayout, QHBoxLayout, QGraphicsEllipseItem, QGraphicsPathItem,
                               QGraphicsPixmapItem, QGraphicsRectItem, QGraphicsScene, QGraphicsTextItem, QGraphicsView,
                               QInputDialog, QLabel, QLineEdit, QListWidget, QListWidgetItem, QMessageBox,
                               QMenu, QPlainTextEdit, QSlider, QSpinBox, QSplitter, QToolBar, QToolButton, QVBoxLayout,
                               QWidget)

from ..core import inpaint, page_edit, pdf_ops, settings
from ..core.i18n import is_rtl, tr
from ..core.version import TITLE
from . import theme
from .common import (IMAGE_FILTER, OPEN_FILTER_ALL, PDF_FILTER, fitz_pixmap_to_qimage, print_pdf,
                     run_with_progress)

IMAGE_EXTS = (".jpg", ".jpeg", ".png", ".bmp", ".tif", ".tiff", ".gif", ".webp", ".jfif")

# key, label, icon
TOOLS = [
    ("browse", "تصفح", "mdi6.hand-back-right-outline"),
    ("select_text", "تحديد ونسخ نص", "mdi6.cursor-text"),
    ("text", "كتابة نص", "mdi6.format-text"),
    ("edit_text", "تعديل نص موجود", "mdi6.text-box-edit-outline"),
    ("pen", "قلم حر", "mdi6.draw"),
    ("highlight", "تظليل", "mdi6.marker"),
    ("rect", "مستطيل", "mdi6.rectangle-outline"),
    ("brush", "فرشاة تغطية", "mdi6.brush"),
    ("cover", "تغطية مستطيلة", "mdi6.square-rounded"),
    ("mosaic", "فسيفساء (إخفاء)", "mdi6.blur"),
    ("picker", "قطارة الألوان", "mdi6.eyedropper"),
    ("ai_erase", "إزالة بالذكاء الاصطناعي", "mdi6.auto-fix"),
    ("image", "إدراج صورة / توقيع", "mdi6.image-plus"),
    ("crop", "قص", "mdi6.crop"),
]


@dataclass
class TextObj:
    """A text box that stays movable/editable until the file is saved (it is burned into the saved copy)."""
    page: int
    rect: tuple  # (x0, y0, x1, y1) in unrotated PDF coordinates
    text: str
    family: str
    size: float
    color: tuple
    bold: bool


class TextItem(QGraphicsPixmapItem):
    def __init__(self, obj: TextObj, editor: "EditorTab", pixmap):
        super().__init__(pixmap)
        self.obj = obj
        self.editor = editor
        self.setFlags(QGraphicsItem.ItemIsMovable | QGraphicsItem.ItemIsSelectable | QGraphicsItem.ItemIsFocusable)
        self.setCursor(Qt.SizeAllCursor)
        self.setZValue(50)
        # grab anywhere inside the box (not only on the letters) and keep dragging cheap
        self.setShapeMode(QGraphicsPixmapItem.ShapeMode.BoundingRectShape)
        self.setCacheMode(QGraphicsItem.DeviceCoordinateCache)
        self.setTransformationMode(Qt.SmoothTransformation)
        self._press_pos = None
        self.setToolTip(tr("اسحب لتحريك النص — الأسهم للتحريك الدقيق — انقر مرتين للتعديل — Delete للحذف"))

    def paint(self, painter, option, widget=None):
        super().paint(painter, option, widget)
        if self.isSelected() or (option.state & QStyle.StateFlag.State_MouseOver):
            painter.setPen(QPen(QColor("#1e88e5"), 1, Qt.DashLine))
            painter.drawRect(self.boundingRect().adjusted(0, 0, -1, -1))

    def hoverEnterEvent(self, e):
        self.update()
        super().hoverEnterEvent(e)

    def mousePressEvent(self, e):
        self._press_pos = self.pos()
        self.setCursor(Qt.ClosedHandCursor)
        super().mousePressEvent(e)

    def mouseMoveEvent(self, e):
        super().mouseMoveEvent(e)
        # keep the page in view while dragging near the edges
        view = self.editor.view
        view.ensureVisible(QRectF(e.scenePos(), e.scenePos()).adjusted(-20, -20, 20, 20), 10, 10)

    def mouseReleaseEvent(self, e):
        super().mouseReleaseEvent(e)
        self.setCursor(Qt.SizeAllCursor)
        self.editor.text_moved(self)

    def mouseDoubleClickEvent(self, e):
        self.editor.edit_text_obj(self.obj)

    def keyPressEvent(self, e):
        if e.key() in (Qt.Key_Delete, Qt.Key_Backspace):
            self.editor.delete_text_obj(self.obj)
        elif e.key() in (Qt.Key_Left, Qt.Key_Right, Qt.Key_Up, Qt.Key_Down):
            step = (10 if e.modifiers() & Qt.ShiftModifier else 1) * self.editor.zoom
            dx = {Qt.Key_Left: -step, Qt.Key_Right: step}.get(e.key(), 0)
            dy = {Qt.Key_Up: -step, Qt.Key_Down: step}.get(e.key(), 0)
            self.moveBy(dx, dy)
            self.editor.text_moved(self)
        else:
            super().keyPressEvent(e)

    def contextMenuEvent(self, e):
        m = QMenu()
        m.addAction(theme.icon("mdi6.pencil-outline"), tr("تعديل النص"), lambda: self.editor.edit_text_obj(self.obj))
        m.addAction(theme.icon("mdi6.format-font"), tr("خيارات النص..."), lambda: self.editor.edit_text_dialog(self.obj))
        m.addAction(theme.icon("mdi6.content-copy"), tr("نسخ"),
                    lambda: QApplication.clipboard().setText(self.obj.text))
        m.addAction(theme.icon("mdi6.eyedropper"), tr("لون النص من الملف (قطارة)"),
                    lambda: self.editor.recolor_text_from_page(self.obj))
        m.addAction(theme.icon("mdi6.palette-outline"), tr("لون النص..."), lambda: self.editor.recolor_text_dialog(self.obj))
        m.addAction(theme.icon("mdi6.delete-outline"), tr("حذف النص"), lambda: self.editor.delete_text_obj(self.obj))
        m.exec(e.screenPos())


@dataclass
class ImageObj:
    """A picture / signature that stays movable and resizable until the file is saved (burned into the saved copy)."""
    page: int
    rect: tuple  # (x0, y0, x1, y1) in PDF coordinates of the page
    data: bytes  # PNG or JPEG bytes


_IMG_CACHE: dict = {}


def _image_pixmap(data: bytes) -> QPixmap:
    """Decoded preview of an image object (cached; big photos are shown at a lighter size)."""
    key = id(data)
    hit = _IMG_CACHE.get(key)
    if hit is not None and hit[0] is data:
        return hit[1]
    img = QImage.fromData(data)
    if max(img.width(), img.height()) > 1800:
        img = img.scaled(1800, 1800, Qt.KeepAspectRatio, Qt.SmoothTransformation)
    pm = QPixmap.fromImage(img)
    if len(_IMG_CACHE) > 30:
        _IMG_CACHE.clear()
    _IMG_CACHE[key] = (data, pm)
    return pm


def prepare_image_bytes(img: QImage) -> bytes:
    """Image bytes to keep in the document: very large photos are reduced, photos without transparency are
    stored as JPEG so the PDF stays small."""
    if max(img.width(), img.height()) > 2400:
        img = img.scaled(2400, 2400, Qt.KeepAspectRatio, Qt.SmoothTransformation)
    buf = QBuffer()
    buf.open(QIODevice.WriteOnly)
    if img.hasAlphaChannel():
        img.save(buf, "PNG")
    else:
        img.convertToFormat(QImage.Format_RGB888).save(buf, "JPEG", 90)
    return bytes(buf.data())


class ImageItem(QGraphicsItem):
    """A placed image: drag to move, drag a corner to resize (keeps the shape; Shift = free),
    drag a side to stretch, double click to crop. Arrow keys nudge, Delete removes."""
    H = 10  # handle size in screen pixels
    CURSORS = [Qt.SizeFDiagCursor, Qt.SizeBDiagCursor, Qt.SizeFDiagCursor, Qt.SizeBDiagCursor,
               Qt.SizeVerCursor, Qt.SizeHorCursor, Qt.SizeVerCursor, Qt.SizeHorCursor]

    def __init__(self, obj: ImageObj, editor: "EditorTab", pixmap: QPixmap, w: float, h: float):
        super().__init__()
        self.obj, self.editor, self.pix = obj, editor, pixmap
        self.w, self.h = max(4.0, w), max(4.0, h)
        self.setFlags(QGraphicsItem.ItemIsSelectable | QGraphicsItem.ItemIsFocusable)
        self.setAcceptHoverEvents(True)
        self.setZValue(49)
        self.setCursor(Qt.SizeAllCursor)
        self._drag = None
        self.setToolTip(tr("اسحب لتحريك الصورة — اسحب الزوايا لتغيير الحجم — انقر مرتين للقص — Delete للحذف"))

    def boundingRect(self):
        m = self.H
        return QRectF(-m, -m, self.w + 2 * m, self.h + 2 * m)

    def shape(self):
        p = QPainterPath()
        p.addRect(self.boundingRect() if self.isSelected() else QRectF(0, 0, self.w, self.h))
        return p

    def _handles(self):
        w, h = self.w, self.h
        pts = [QPointF(0, 0), QPointF(w, 0), QPointF(w, h), QPointF(0, h),
               QPointF(w / 2, 0), QPointF(w, h / 2), QPointF(w / 2, h), QPointF(0, h / 2)]
        s = self.H
        return [QRectF(p.x() - s / 2, p.y() - s / 2, s, s) for p in pts]

    def _handle_at(self, pos):
        if not self.isSelected():
            return None
        for i, r in enumerate(self._handles()):
            if r.adjusted(-3, -3, 3, 3).contains(pos):
                return i
        return None

    def paint(self, painter, option, widget=None):
        painter.setRenderHint(QPainter.SmoothPixmapTransform, True)
        painter.drawPixmap(QRectF(0, 0, self.w, self.h), self.pix, QRectF(self.pix.rect()))
        sel = self.isSelected()
        if sel or (option.state & QStyle.StateFlag.State_MouseOver):
            painter.setBrush(Qt.NoBrush)
            painter.setPen(QPen(QColor("#1e88e5"), 1, Qt.DashLine))
            painter.drawRect(QRectF(0, 0, self.w, self.h))
        if sel:
            painter.setPen(QPen(QColor("#1e88e5"), 1.2))
            painter.setBrush(QColor("white"))
            for r in self._handles():
                painter.drawRect(r)

    def hoverMoveEvent(self, e):
        i = self._handle_at(e.pos())
        self.setCursor(self.CURSORS[i] if i is not None else Qt.SizeAllCursor)
        super().hoverMoveEvent(e)

    def hoverEnterEvent(self, e):
        self.update()
        super().hoverEnterEvent(e)

    def hoverLeaveEvent(self, e):
        self.update()
        super().hoverLeaveEvent(e)

    def itemChange(self, change, value):
        if change == QGraphicsItem.ItemSelectedChange:
            self.prepareGeometryChange()
        return super().itemChange(change, value)

    def mousePressEvent(self, e):
        if e.button() != Qt.LeftButton:
            return super().mousePressEvent(e)
        handle = self._handle_at(e.pos())
        if not self.isSelected():
            self.scene().clearSelection()
            self.setSelected(True)
        self.setFocus()
        self._drag = (handle, e.scenePos(), QRectF(self.pos().x(), self.pos().y(), self.w, self.h))
        if handle is None:
            self.setCursor(Qt.ClosedHandCursor)
        e.accept()

    def mouseMoveEvent(self, e):
        if self._drag is None:
            return
        handle, start, r0 = self._drag
        d = e.scenePos() - start
        if handle is None:
            self.setPos(r0.topLeft() + d)
        else:
            self._resize(handle, r0, d, not (e.modifiers() & Qt.ShiftModifier))
        view = self.editor.view
        view.ensureVisible(QRectF(e.scenePos(), e.scenePos()).adjusted(-20, -20, 20, 20), 10, 10)

    def _resize(self, handle, r0: QRectF, d: QPointF, keep_ratio: bool):
        mn = 8.0
        x0, y0, x1, y1 = r0.left(), r0.top(), r0.right(), r0.bottom()
        if handle < 4:  # corners
            if handle in (0, 3):
                x0 = min(x1 - mn, x0 + d.x())
            else:
                x1 = max(x0 + mn, x1 + d.x())
            if handle in (0, 1):
                y0 = min(y1 - mn, y0 + d.y())
            else:
                y1 = max(y0 + mn, y1 + d.y())
            if keep_ratio and r0.height() > 0:
                ratio = r0.width() / r0.height()
                w, h = x1 - x0, y1 - y0
                if w / ratio >= h:
                    h = w / ratio
                else:
                    w = h * ratio
                if handle in (0, 3):
                    x0 = x1 - w
                else:
                    x1 = x0 + w
                if handle in (0, 1):
                    y0 = y1 - h
                else:
                    y1 = y0 + h
        elif handle == 4:
            y0 = min(y1 - mn, y0 + d.y())
        elif handle == 6:
            y1 = max(y0 + mn, y1 + d.y())
        elif handle == 5:
            x1 = max(x0 + mn, x1 + d.x())
        elif handle == 7:
            x0 = min(x1 - mn, x0 + d.x())
        self.prepareGeometryChange()
        self.setPos(x0, y0)
        self.w, self.h = x1 - x0, y1 - y0
        self.update()

    def mouseDoubleClickEvent(self, e):
        self._drag = None
        self.editor.crop_image(self.obj)

    def mouseReleaseEvent(self, e):
        if self._drag is None:
            return super().mouseReleaseEvent(e)
        self._drag = None
        self.setCursor(Qt.SizeAllCursor)
        self.editor.image_changed(self)

    def keyPressEvent(self, e):
        k = e.key()
        if k in (Qt.Key_Delete, Qt.Key_Backspace):
            self.editor.delete_text_obj(self.obj)
        elif k in (Qt.Key_Left, Qt.Key_Right, Qt.Key_Up, Qt.Key_Down):
            step = (10 if e.modifiers() & Qt.ShiftModifier else 1) * self.editor.zoom
            dx = {Qt.Key_Left: -step, Qt.Key_Right: step}.get(k, 0)
            dy = {Qt.Key_Up: -step, Qt.Key_Down: step}.get(k, 0)
            self.moveBy(dx, dy)
            self.editor.image_changed(self)
        elif k in (Qt.Key_Plus, Qt.Key_Equal, Qt.Key_Minus):
            f = 1.05 if k != Qt.Key_Minus else 1 / 1.05
            self.editor.scale_image(self.obj, f)
        else:
            super().keyPressEvent(e)

    def contextMenuEvent(self, e):
        ed = self.editor
        m = QMenu()
        m.addAction(theme.icon("mdi6.crop"), tr("قص الصورة..."), lambda: ed.crop_image(self.obj))
        m.addAction(theme.icon("mdi6.image-edit-outline"), tr("استبدال الصورة..."), lambda: ed.replace_image(self.obj))
        m.addAction(theme.icon("mdi6.content-duplicate"), tr("تكرار الصورة"), lambda: ed.duplicate_image(self.obj))
        m.addAction(theme.icon("mdi6.aspect-ratio"), tr("إعادة الشكل الأصلي (بدون تمطيط)"),
                    lambda: ed.reset_image_ratio(self.obj))
        m.addAction(theme.icon("mdi6.arrow-expand-horizontal"), tr("بعرض الصفحة"), lambda: ed.image_full_width(self.obj))
        m.addAction(theme.icon("mdi6.content-copy"), tr("نسخ"), lambda: ed.copy_image(self.obj))
        m.addSeparator()
        m.addAction(theme.icon("mdi6.delete-outline"), tr("حذف الصورة"), lambda: ed.delete_text_obj(self.obj))
        m.exec(e.screenPos())


class InlineText(QGraphicsTextItem):
    """Type directly on the page; committed into a movable text box when done."""

    def __init__(self, editor: "EditorTab", scene_pt: QPointF, obj: TextObj | None = None):
        super().__init__()
        self.editor = editor
        self.obj = obj
        self.anchor = QPointF(scene_pt)
        self.setTextInteractionFlags(Qt.TextEditorInteraction)
        self.document().setDocumentMargin(2)
        self.setZValue(60)
        if obj is not None:
            self.setPlainText(obj.text)
        self.apply_style()
        self.document().contentsChanged.connect(self._reposition)
        self._reposition()

    def apply_style(self):
        e = self.editor
        fam, size, bold = e.font_family, e.font_size, e.bold
        color = QColor.fromRgbF(*self.obj.color) if self.obj is not None else e.color
        f = QFont(fam)
        f.setPixelSize(max(4, round(size * e.zoom)))
        f.setBold(bold)
        self.setFont(f)
        self.setDefaultTextColor(color)
        self._reposition()

    def is_rtl_text(self):
        t = self.toPlainText()
        return pdf_ops._has_arabic(t) if t.strip() else is_rtl()

    def _reposition(self):
        if self.obj is not None:
            return  # editing an existing box: keep its place
        w = self.boundingRect().width()
        h = self.font().pixelSize()
        y = self.anchor.y() - h * 0.8
        self.setPos(self.anchor.x() - w if self.is_rtl_text() else self.anchor.x(), y)

    def paint(self, painter, option, widget=None):
        painter.setPen(QPen(QColor("#1e88e5"), 1, Qt.DashLine))
        painter.drawRect(self.boundingRect().adjusted(0, 0, -1, -1))
        super().paint(painter, option, widget)

    def keyPressEvent(self, e):
        if e.key() == Qt.Key_Escape:
            self.editor.cancel_inline()
            return
        if e.key() in (Qt.Key_Return, Qt.Key_Enter) and e.modifiers() & Qt.ControlModifier:
            self.editor.commit_inline()
            return
        super().keyPressEvent(e)


def _clean_text(text: str) -> str:
    """PDF text -> normal text: Arabic presentation forms/ligatures back to letters, no odd spaces."""
    import unicodedata
    text = unicodedata.normalize("NFKC", text).replace("\xa0", " ")
    lines = [" ".join(line.split()) for line in text.splitlines()]
    return "\n".join(line for line in lines if line).strip()


def _swatch(color: QColor) -> QIcon:
    pm = QPixmap(18, 18)
    pm.fill(color)
    return QIcon(pm)


class TextDialog(QDialog):
    def __init__(self, parent, family, size, color, bold):
        super().__init__(parent)
        self.editor = parent
        self.setWindowTitle(tr("كتابة نص"))
        self.setLayoutDirection(Qt.RightToLeft if is_rtl() else Qt.LeftToRight)
        self.edit = QPlainTextEdit()
        self.edit.setPlaceholderText(tr("اكتب النص هنا (عربي أو إنجليزي)..."))
        self.font = QFontComboBox()
        self.font.setCurrentFont(QFont(family))
        self.size = QDoubleSpinBox()
        self.size.setRange(4, 200)
        self.size.setValue(size)
        self.bold = QCheckBox(tr("غامق"))
        self.bold.setChecked(bold)
        self.color = QColor(color)
        self.color_btn = QToolButton()
        self.color_btn.setText(tr("اللون"))
        self.color_btn.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        self.color_btn.setIcon(_swatch(self.color))
        self.color_btn.clicked.connect(self.pick)
        self.drop_btn = QToolButton()
        self.drop_btn.setIcon(theme.icon("mdi6.eyedropper"))
        self.drop_btn.setText(tr("من الملف"))
        self.drop_btn.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        self.drop_btn.setToolTip(tr("خذ لون النص من أي مكان في الملف بالقطارة"))
        self.drop_btn.clicked.connect(self.pick_from_page)
        self.drop_btn.setVisible(hasattr(parent, "pick_from_page"))
        color_row = QHBoxLayout()
        color_row.addWidget(self.color_btn)
        color_row.addWidget(self.drop_btn)
        color_row.addStretch()
        self.font.currentFontChanged.connect(self._preview)
        self.size.valueChanged.connect(self._preview)
        self.bold.toggled.connect(self._preview)
        form = QFormLayout()
        form.addRow(tr("نوع الخط:"), self.font)
        form.addRow(tr("حجم الخط:"), self.size)
        form.addRow("", self.bold)
        form.addRow(tr("لون النص:"), color_row)
        bb = QDialogButtonBox(QDialogButtonBox.Ok | QDialogButtonBox.Cancel)
        bb.button(QDialogButtonBox.Ok).setText(tr("إدراج"))
        bb.button(QDialogButtonBox.Cancel).setText(tr("إلغاء"))
        bb.accepted.connect(self.accept)
        bb.rejected.connect(self.reject)
        lay = QVBoxLayout(self)
        lay.addWidget(self.edit)
        lay.addLayout(form)
        lay.addWidget(bb)
        self.resize(480, 340)
        self._preview()

    def _preview(self, *a):
        f = QFont(self.font.currentFont())
        f.setPointSizeF(min(28.0, self.size.value()))
        f.setBold(self.bold.isChecked())
        self.edit.setFont(f)
        self.edit.setStyleSheet(f"color: {self.color.name()};")

    def pick(self):
        c = QColorDialog.getColor(self.color, self, tr("اختر اللون"))
        if c.isValid():
            self._set_color(c)

    def _set_color(self, c):
        self.color = c
        self.color_btn.setIcon(_swatch(c))
        self._preview()

    def pick_from_page(self):
        self.hide()
        c = self.editor.pick_from_page()
        self.show()
        self.raise_()
        self.activateWindow()
        if c is not None:
            self._set_color(c)


class PageView(QGraphicsView):
    """Displays one page; reports drawn shapes in view (scene) coordinates."""
    rect_drawn = Signal(QRectF)
    path_drawn = Signal(list)
    clicked = Signal(QPointF)
    wheel_zoom = Signal(int)
    stroke_started = Signal(QPointF)
    page_step = Signal(int)  # scrolling past the end of a page: +1 next page, -1 previous page
    pinch_zoom = Signal(float)  # finished two-finger zoom: total factor

    def __init__(self):
        super().__init__()
        self.setScene(QGraphicsScene(self))
        self.setAlignment(Qt.AlignCenter)
        self.setLayoutDirection(Qt.LeftToRight)
        self.tool = "browse"
        self.pen_color = QColor("blue")
        self.stroke_width = 2.0  # in scene pixels
        self.stroke_alpha = 255
        self._start = None
        self._temp = None
        self._points = []
        self._cursor_ring = None
        self.page_item = None
        self.setDragMode(QGraphicsView.ScrollHandDrag)
        self.setMouseTracking(True)
        self.setViewportUpdateMode(QGraphicsView.SmartViewportUpdate)
        self.setOptimizationFlag(QGraphicsView.DontSavePainterState, True)
        self.setRenderHint(QPainter.SmoothPixmapTransform, True)
        self.pick_once = None  # callback(QPointF) for a one-shot eyedropper
        self.inline_active = None  # callables set by the editor
        self.finish_inline = None
        # zoom with two fingers: touch screen (pinch gesture) or precision touchpad (native gesture)
        self.viewport().setAttribute(Qt.WA_AcceptTouchEvents, True)
        self.viewport().grabGesture(Qt.PinchGesture)
        self._pinch = 1.0
        self._pinch_timer = QTimer(self)
        self._pinch_timer.setSingleShot(True)
        self._pinch_timer.setInterval(250)
        self._pinch_timer.timeout.connect(self._end_pinch)

    def _pinch_by(self, f):
        if not (0.2 < f < 5):
            return
        total = max(0.1, min(10.0, self._pinch * f))
        f = total / self._pinch
        self._pinch = total
        self.setTransformationAnchor(QGraphicsView.AnchorUnderMouse)
        self.scale(f, f)  # instant feedback; the page is redrawn sharp when the fingers stop
        self._pinch_timer.start()

    def _end_pinch(self):
        total, self._pinch = self._pinch, 1.0
        self.resetTransform()
        if abs(total - 1.0) > 0.01:
            self.pinch_zoom.emit(total)

    def viewportEvent(self, e):
        t = e.type()
        if t == QEvent.Gesture:
            g = e.gesture(Qt.PinchGesture)
            if g is not None:
                self._pinch_by(g.scaleFactor())
                e.accept()
                return True
        elif t == QEvent.NativeGesture and e.gestureType() == Qt.ZoomNativeGesture:
            self._pinch_by(1.0 + e.value())
            e.accept()
            return True
        return super().viewportEvent(e)

    def set_image(self, img):
        self.scene().clear()
        self._cursor_ring = None
        self.page_item = QGraphicsPixmapItem(QPixmap.fromImage(img))
        self.page_item.setTransformationMode(Qt.SmoothTransformation)
        self.scene().addItem(self.page_item)
        self._temp = None

    def set_tool(self, tool):
        self.tool = tool
        self.setDragMode(QGraphicsView.ScrollHandDrag if tool == "browse" else QGraphicsView.NoDrag)
        cur = {"browse": Qt.OpenHandCursor, "text": Qt.IBeamCursor, "select_text": Qt.IBeamCursor, "edit_text": Qt.IBeamCursor, "picker": Qt.PointingHandCursor}
        self.viewport().setCursor(cur.get(tool, Qt.CrossCursor))
        if self._cursor_ring is not None:
            self._cursor_ring.setVisible(False)

    def _is_stroke_tool(self):
        return self.tool in ("pen", "brush", "ai_erase")

    def wheelEvent(self, e):
        if e.modifiers() & Qt.ControlModifier:
            self.wheel_zoom.emit(1 if e.angleDelta().y() > 0 else -1)
            return
        dy = e.angleDelta().y()
        bar = self.verticalScrollBar()
        down = dy < 0
        at_edge = dy != 0 and (bar.value() >= bar.maximum() if down else bar.value() <= bar.minimum())
        if not at_edge or e.modifiers() & Qt.ShiftModifier:
            self._edge_push = 0
            return super().wheelEvent(e)
        # continuous scrolling: keep turning the wheel at the page edge to move to the next/previous page
        self._edge_push = getattr(self, "_edge_push", 0) + abs(dy)
        if self._edge_push >= (120 if bar.maximum() == 0 else 240):
            self._edge_push = 0
            self.page_step.emit(1 if down else -1)

    def _update_ring(self, p):
        if self.tool not in ("brush", "ai_erase") or self.page_item is None:
            if self._cursor_ring is not None:
                self._cursor_ring.setVisible(False)
            return
        r = self.stroke_width / 2
        if self._cursor_ring is None:
            self._cursor_ring = QGraphicsEllipseItem()
            self._cursor_ring.setZValue(100)
            self.scene().addItem(self._cursor_ring)
        self._cursor_ring.setPen(QPen(QColor("#e53935") if self.tool == "ai_erase" else QColor("#1e88e5"), 1.5))
        self._cursor_ring.setRect(QRectF(p.x() - r, p.y() - r, 2 * r, 2 * r))
        self._cursor_ring.setVisible(True)

    def mousePressEvent(self, e):
        if self.pick_once is not None and e.button() == Qt.LeftButton:
            cb, self.pick_once = self.pick_once, None
            cb(self.mapToScene(e.position().toPoint()))
            return
        hit = self.itemAt(e.position().toPoint())
        if isinstance(hit, InlineText):
            return super().mousePressEvent(e)
        if self.inline_active is not None and self.inline_active():
            self.finish_inline()
            if self.tool in ("text", "edit_text"):
                return  # the click only ends the current text
        if not self._is_stroke_tool() and isinstance(hit, (TextItem, ImageItem)):
            return super().mousePressEvent(e)
        if self.scene() is not None:
            self.scene().clearSelection()
        if self.tool == "browse" or self.page_item is None or e.button() != Qt.LeftButton:
            return super().mousePressEvent(e)
        p = self.mapToScene(e.position().toPoint())
        self._start = p
        if self.tool == "picker":
            return
        if self._is_stroke_tool():
            self.stroke_started.emit(p)
            self._points = [p]
            path = QPainterPath(p)
            path.lineTo(p + QPointF(0.01, 0.01))
            self._temp = QGraphicsPathItem(path)
            c = QColor(self.pen_color)
            c.setAlpha(self.stroke_alpha)
            self._temp.setPen(QPen(c, self.stroke_width, Qt.SolidLine, Qt.RoundCap, Qt.RoundJoin))
        else:
            self._temp = QGraphicsRectItem(QRectF(p, p))
            self._temp.setPen(QPen(QColor("#d32f2f"), 1, Qt.DashLine))
            self._temp.setBrush(QBrush(QColor(255, 235, 59, 60)))
        self.scene().addItem(self._temp)

    def mouseMoveEvent(self, e):
        p = self.mapToScene(e.position().toPoint())
        self._update_ring(p)
        if self._start is None or self._temp is None:
            return super().mouseMoveEvent(e)
        if self._is_stroke_tool():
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
        keep_overlay = self.tool == "ai_erase"
        if self._temp is not None and not keep_overlay:
            self.scene().removeItem(self._temp)
        self._temp = None
        if self._is_stroke_tool():
            pts = self._points
            self._points = []
            self.path_drawn.emit(pts)
            return
        r = QRectF(start, p).normalized()
        if r.width() < 5 and r.height() < 5:
            self.clicked.emit(p)
        else:
            self.rect_drawn.emit(r)

    def leaveEvent(self, e):
        if self._cursor_ring is not None:
            self._cursor_ring.setVisible(False)
        super().leaveEvent(e)


class EditorTab(QWidget):
    reading_requested = Signal()
    status = Signal(str)
    document_opened = Signal(str)

    def __init__(self):
        super().__init__()
        self.setObjectName("page")
        self.doc: fitz.Document | None = None
        self.office_opener = None   # set by the main window: Word, Excel and PowerPoint open in their own editor
        self.path: str | None = None
        self.source_image: str | None = None
        self.page_no = 0
        self.zoom = 1.25
        self.undo_stack: list[bytes] = []
        self.redo_stack: list[bytes] = []
        self.dirty = False
        self.color = QColor("#0d47a1")
        self.cover_color = QColor("#ffffff")
        self.font_family = settings.get("editor/font_family")
        self.font_size = settings.get("editor/font_size")
        self.bold = False
        self.ai_strokes: list[tuple[list[tuple[float, float]], float]] = []  # zoom-1 pixel coords
        self.text_objs: list[TextObj] = []
        self._last_pix = None
        self._page_lines = {}     # page -> its text lines, for changing them
        self._replacing = None    # (text box, its first text and look, undo length) while a line of the page is changed

        self.view = PageView()
        self.view.setBackgroundBrush(QColor(theme.colors()["canvas"]))
        self.view.rect_drawn.connect(self.on_rect)
        self.view.path_drawn.connect(self.on_path)
        self.view.clicked.connect(self.on_click)
        self.view.stroke_started.connect(self.on_stroke_start)
        self._inline = None
        self.view.inline_active = lambda: self._inline is not None
        self.view.finish_inline = self.commit_inline
        self.view.page_step.connect(self._scroll_page)
        self.view.pinch_zoom.connect(lambda f: self.set_zoom(self.zoom * f))
        self.view.wheel_zoom.connect(lambda d: self.set_zoom(self.zoom * (1.15 if d > 0 else 1 / 1.15)))

        self.thumbs = QListWidget()
        self.thumbs.setViewMode(QListWidget.ListMode)
        self.thumbs.setIconSize(QSize(110, 140))
        self.thumbs.setSpacing(4)
        # drag a thumbnail to reorder pages
        self.thumbs.setDragDropMode(QListWidget.InternalMove)
        self.thumbs.setDefaultDropAction(Qt.MoveAction)
        self.thumbs.model().rowsMoved.connect(lambda *a: QTimer.singleShot(0, self._pages_reordered))
        self.thumbs.setSelectionMode(QListWidget.ExtendedSelection)
        QShortcut(QKeySequence(Qt.Key_Delete), self.thumbs, self.delete_page, context=Qt.WidgetShortcut)
        self.thumbs.setMinimumWidth(90)
        self.thumbs.setMaximumWidth(420)
        self.thumbs.currentRowChanged.connect(self.go_to)

        tb = self._build_toolbar()
        tb2 = self._build_tool_toolbar()
        tb3 = self.props_bar
        self.ai_bar = self._build_ai_bar()
        self.ai_bar.setVisible(False)

        splitter = QSplitter()
        self.splitter = splitter
        splitter.addWidget(self.thumbs)
        splitter.addWidget(self.view)
        splitter.setStretchFactor(1, 1)

        self.page_label = QLabel(tr("لا يوجد ملف مفتوح — افتح ملف PDF أو صورة للبدء، أو اسحبه إلى هنا"))
        self.page_label.setObjectName("subtitle")
        self.page_label.setCursor(Qt.PointingHandCursor)
        self.page_label.setToolTip(tr("انقر للانتقال إلى صفحة معيّنة (Ctrl+G)"))
        self.page_label.mousePressEvent = lambda e: self.ask_page()
        lay = QVBoxLayout(self)
        lay.setContentsMargins(8, 8, 8, 4)
        lay.addWidget(tb)
        lay.addWidget(tb2)
        lay.addWidget(tb3)
        lay.addWidget(self.ai_bar)
        lay.addWidget(splitter, 1)
        lay.addWidget(self.page_label)
        self.setAcceptDrops(True)
        self._update_stroke_view()

    # ------------------------------------------------------------ toolbars
    def _act(self, tb, text, icon_name, slot, shortcut=None):
        a = QAction(theme.icon(icon_name), tr(text), self)
        a.triggered.connect(slot)
        if shortcut:
            a.setShortcut(QKeySequence(shortcut))
            a.setToolTip(f"{tr(text)}  ({shortcut})")
        tb.addAction(a)
        return a

    def _build_toolbar(self):
        tb = QToolBar()
        tb.setIconSize(QSize(20, 20))
        tb.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        self._act(tb, "فتح", "mdi6.folder-open-outline", self.open_dialog, "Ctrl+O")
        self._act(tb, "حفظ", "mdi6.content-save-outline", self.save, "Ctrl+S")
        self._act(tb, "حفظ باسم", "mdi6.content-save-edit-outline", self.save_as, "Ctrl+Shift+S")
        self._act(tb, "طباعة", "mdi6.printer-outline", self.print_doc, "Ctrl+P")
        self._act(tb, "مشاركة", "mdi6.share-variant-outline", self.share)
        tb.addSeparator()
        self._act(tb, "تراجع", "mdi6.undo", self.undo, "Ctrl+Z")
        self._act(tb, "إعادة", "mdi6.redo", self.redo, "Ctrl+Y")
        for a in (self._act(tb, "نسخ", "mdi6.content-copy", self.copy_text, "Ctrl+C"),
                  self._act(tb, "لصق", "mdi6.content-paste", self.paste, "Ctrl+V")):
            w = tb.widgetForAction(a)
            if w is not None:
                w.setToolButtonStyle(Qt.ToolButtonIconOnly)
        tb.addSeparator()
        prev_icon, next_icon = (("mdi6.chevron-right", "mdi6.chevron-left") if is_rtl()
                                else ("mdi6.chevron-left", "mdi6.chevron-right"))
        self._act(tb, "السابقة", prev_icon, lambda: self.go_to(self.page_no - 1), "PgUp")
        self._act(tb, "التالية", next_icon, lambda: self.go_to(self.page_no + 1), "PgDown")
        self._act(tb, "انتقال إلى صفحة", "mdi6.book-arrow-right-outline", self.ask_page, "Ctrl+G")
        a = self._act(tb, "وضع القراءة", "mdi6.book-open-page-variant-outline", self.reading_requested.emit)
        a.setToolTip(tr("ملء الشاشة لقراءة الملف بوضوح (F11، والخروج بـ Esc)"))
        tb.addSeparator()
        self._act(tb, "تصغير", "mdi6.magnify-minus-outline", lambda: self.set_zoom(self.zoom / 1.2), "Ctrl+-")
        self.zoom_slider = QSlider(Qt.Horizontal)
        self.zoom_slider.setRange(20, 600)
        self.zoom_slider.setFixedWidth(120)
        self.zoom_slider.setValue(125)
        self.zoom_slider.sliderReleased.connect(lambda: self.set_zoom(self.zoom_slider.value() / 100))
        tb.addWidget(self.zoom_slider)
        self._act(tb, "تكبير", "mdi6.magnify-plus-outline", lambda: self.set_zoom(self.zoom * 1.2), "Ctrl+=")
        self.zoom_lbl = QLabel(" 125% ")
        tb.addWidget(self.zoom_lbl)
        self._act(tb, "إظهار/إخفاء الصفحات", "mdi6.page-layout-sidebar-right" if is_rtl() else "mdi6.page-layout-sidebar-left",
                  lambda: self.thumbs.setVisible(not self.thumbs.isVisible()), "F4")
        self._act(tb, "ملاءمة العرض", "mdi6.arrow-expand-horizontal", self.fit_width, "Ctrl+1")
        self._act(tb, "الصفحة كاملة", "mdi6.fit-to-page-outline", self.fit_page, "Ctrl+0")
        tb.addSeparator()
        # page tools in a drop-down button (also on the thumbnails' right-click menu)
        self.page_menu = QMenu(self)
        for text, icon_name, slot in [("تدوير الصفحة", "mdi6.rotate-right", self.rotate_page),
                                      ("حذف الصفحة", "mdi6.file-remove-outline", self.delete_page),
                                      ("إضافة صفحة فارغة", "mdi6.file-plus-outline", self.add_blank),
                                      ("إلحاق ملفات أو صور", "mdi6.paperclip", self.append_files),
                                      ("استخراج صفحات", "mdi6.file-export-outline", self.extract_pages),
                                      ("حذف عدة صفحات...", "mdi6.file-remove", self.delete_pages_dialog),
                                      ("نسخ نص الصفحة كاملة", "mdi6.content-copy", self.copy_page_text)]:
            self.page_menu.addAction(theme.icon(icon_name), tr(text), slot)
        pb = QToolButton()
        pb.setText(tr("الصفحات"))
        pb.setIcon(theme.icon("mdi6.file-cog-outline"))
        pb.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        pb.setPopupMode(QToolButton.InstantPopup)
        pb.setMenu(self.page_menu)
        self._page_btn = pb  # shown on the options row (more room there)
        self.doc_menu = QMenu(self)
        for text, icon_name, slot in [("تحويل إلى Word", "mdi6.file-word-outline", lambda: self.convert_to("docx")),
                                      ("تحويل إلى Excel", "mdi6.file-excel-outline", lambda: self.convert_to("xlsx")),
                                      ("تحويل إلى PowerPoint", "mdi6.file-powerpoint-outline", lambda: self.convert_to("pptx")),
                                      ("إزالة الكتابة اليدوية...", "mdi6.eraser-variant", self.remove_handwriting),
                                      ("ختم...", "mdi6.stamper", self.add_stamp),
                                      ("تلخيص الملف", "mdi6.text-box-search-outline", self.summarize),
                                      ("حذف عدة صفحات...", "mdi6.file-remove", self.delete_pages_dialog)]:
            self.doc_menu.addAction(theme.icon(icon_name), tr(text), slot)
        db = QToolButton()
        db.setText(tr("أدوات"))
        db.setIcon(theme.icon("mdi6.toolbox-outline"))
        db.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        db.setPopupMode(QToolButton.InstantPopup)
        db.setMenu(self.doc_menu)
        self._doc_btn = db
        self.add_menu = QMenu(self)
        for text, icon_name, slot in [("مسح ضوئي وإضافة إلى هذا الملف", "mdi6.scanner", self.scan_into),
                                      ("إدراج ملفات (PDF، Word، Excel، صور)", "mdi6.file-plus-outline",
                                       self.insert_files_dialog),
                                      ("إضافة صفحة فارغة", "mdi6.file-outline", self.add_blank)]:
            self.add_menu.addAction(theme.icon(icon_name), tr(text), slot)
        ab = QToolButton()
        ab.setText(tr("إضافة صفحات"))
        ab.setIcon(theme.icon("mdi6.plus-box-multiple-outline", color="#2e7d32"))
        ab.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        ab.setPopupMode(QToolButton.InstantPopup)
        ab.setMenu(self.add_menu)
        self._add_btn = ab
        # keep the bar on one row: secondary buttons show only their icon (name in the tooltip)
        icon_only = {tr(t) for t in ("تراجع", "إعادة", "السابقة", "التالية", "تصغير", "تكبير", "إظهار/إخفاء الصفحات",
                                     "ملاءمة العرض", "الصفحة كاملة")}
        for a in tb.actions():
            w = tb.widgetForAction(a)
            if isinstance(w, QToolButton) and a.text() in icon_only:
                w.setToolButtonStyle(Qt.ToolButtonIconOnly)
        self.thumbs.setContextMenuPolicy(Qt.CustomContextMenu)
        self.thumbs.customContextMenuRequested.connect(lambda pos: self.page_menu.exec(self.thumbs.mapToGlobal(pos)))
        return tb

    def _build_tool_toolbar(self):
        tools_tb = tb = QToolBar()
        tb.setIconSize(QSize(20, 20))
        tb.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        group = QActionGroup(self)
        group.setExclusive(True)
        self.tool_actions = {}
        for key, label, icon_name in TOOLS:
            a = QAction(theme.icon(icon_name), tr(label), self)
            a.setCheckable(True)
            a.triggered.connect(lambda checked, k=key: self.set_tool(k))
            group.addAction(a)
            tb.addAction(a)
            self.tool_actions[key] = a
        self.tool_actions["browse"].setChecked(True)
        self.tool_actions["ai_erase"].setIcon(theme.icon("mdi6.auto-fix", color="#e53935"))
        self.tools_bar = tools_tb
        tools_tb.installEventFilter(self)
        self.props_bar = tb = QToolBar()
        tb.setIconSize(QSize(20, 20))
        tb.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        self._prop_groups: dict[str, list] = {}

        def add(group, w):
            self._prop_groups.setdefault(group, []).append(tb.addWidget(w))
            return w

        # tools as a drop-down + pin button (pinned = full tools row always shown)
        self.tool_menu_btn = QToolButton()
        self.tool_menu_btn.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        self.tool_menu_btn.setPopupMode(QToolButton.InstantPopup)
        self.tool_menu_btn.setObjectName("toolMenu")
        menu = QMenu(self)
        for key, _, _ in TOOLS:
            menu.addAction(self.tool_actions[key])
        self.tool_menu_btn.setMenu(menu)
        self._tool_menu_action = tb.addWidget(self.tool_menu_btn)
        self.pin_btn = QToolButton()
        self.pin_btn.setCheckable(True)
        self.pin_btn.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        self.pin_btn.setToolTip(tr("تثبيت شريط الأدوات كاملاً أو طيّه في قائمة منسدلة"))
        self.pin_btn.toggled.connect(self.set_tools_pinned)
        tb.addWidget(self.pin_btn)
        tb.addSeparator()
        tb.addWidget(self._add_btn)
        # always in sight: insert a picture (the full tools row can be cut off on narrow screens)
        self.insert_img_btn = QToolButton()
        self.insert_img_btn.setIcon(theme.icon("mdi6.image-plus", color="#1e88e5"))
        self.insert_img_btn.setText(tr("إدراج صورة"))
        self.insert_img_btn.setToolTip(tr("أضف صورة أو توقيعاً إلى الصفحة ثم اسحبها لمكانها وغيّر حجمها أو قصها"))
        self.insert_img_btn.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        self.insert_img_btn.clicked.connect(lambda: self.insert_image_dialog())
        tb.addWidget(self.insert_img_btn)
        tb.addWidget(self._page_btn)
        tb.addWidget(self._doc_btn)
        tb.addSeparator()

        # colour (text / pen)
        self.color_btn = add("color", QToolButton())
        self.color_btn.setText(tr("اللون"))
        self.color_btn.setToolTip(tr("لون الكتابة الجديدة والقلم، ويتغير لون النص المحدد أيضاً"))
        self.color_btn.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        self.color_btn.clicked.connect(self.pick_color)
        self.text_drop_btn = add("color", QToolButton())
        self.text_drop_btn.setIcon(theme.icon("mdi6.eyedropper"))
        self.text_drop_btn.setText(tr("قطارة"))
        self.text_drop_btn.setToolTip(tr("خذ لون النص من أي مكان في الملف. إذا كان هناك نص محدد يتغير لونه مباشرة"))
        self.text_drop_btn.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        self.text_drop_btn.clicked.connect(self.pick_text_color_from_page)

        # font (text tool)
        self.font_box = add("font", QFontComboBox())
        self.font_box.setCurrentFont(QFont(self.font_family))
        self.font_box.setMaximumWidth(200)
        self.font_box.currentFontChanged.connect(self._font_props_changed)
        self.size_box = add("font", QDoubleSpinBox())
        self.size_box.setRange(4, 200)
        self.size_box.setValue(self.font_size)
        self.size_box.setSuffix(" pt")
        self.size_box.valueChanged.connect(self._font_props_changed)
        self.bold_btn = add("font", QToolButton())
        self.bold_btn.setIcon(theme.icon("mdi6.format-bold"))
        self.bold_btn.setCheckable(True)
        self.bold_btn.setToolTip(tr("غامق"))
        self.bold_btn.toggled.connect(self._font_props_changed)

        # cover / brush
        self.cover_btn = add("cover", QToolButton())
        self.cover_btn.setText(tr("لون التغطية"))
        self.cover_btn.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        self.cover_btn.clicked.connect(self.pick_cover_color)
        self.auto_color = add("auto", QCheckBox(tr("لون تلقائي من الملف")))
        self.auto_color.setToolTip(tr("تأخذ الفرشاة لون المكان الذي تبدأ منه الرسم تلقائياً"))
        self.auto_color.setChecked(True)
        add("brush", QLabel("  " + tr("حجم الفرشاة:") + " "))
        self.brush_size = add("brush", QSpinBox())
        self.brush_size.setRange(2, 200)
        self.brush_size.setValue(settings.get("editor/brush_size"))
        self.brush_size.setSuffix(" pt")
        self.brush_size.valueChanged.connect(self._update_stroke_view)
        for size in (5, 10, 20, 40, 80):
            b = add("brush", QToolButton())
            b.setText(str(size))
            b.setToolTip(tr("حجم الفرشاة") + f" {size}")
            b.clicked.connect(lambda _=False, s=size: self.brush_size.setValue(s))
        add("width", QLabel("  " + tr("سُمك القلم:") + " "))
        self.width_spin = add("width", QDoubleSpinBox())
        self.width_spin.setRange(0.5, 20)
        self.width_spin.setValue(2)
        self.width_spin.valueChanged.connect(self._update_stroke_view)
        # selected picture: crop / replace / delete
        for icon, label, slot in (("mdi6.crop", "قص الصورة", "crop_image"),
                                  ("mdi6.image-edit-outline", "استبدال", "replace_image"),
                                  ("mdi6.delete-outline", "حذف الصورة", "delete_text_obj")):
            b = add("imgsel", QToolButton())
            b.setIcon(theme.icon(icon))
            b.setText(tr(label))
            b.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
            b.clicked.connect(lambda _=False, fn=slot: (o := self._selected_image_obj()) is not None
                              and getattr(self, fn)(o))
        self.view.scene().selectionChanged.connect(self._selection_changed)
        self.hint_lbl = add("hint", QLabel())
        self.hint_lbl.setObjectName("subtitle")
        self._paint_colors()
        self.pin_btn.setChecked(bool(settings.get("editor/pin_tools")))
        self.set_tools_pinned(self.pin_btn.isChecked())
        self._update_props("browse")
        return tools_tb

    PROPS_FOR_TOOL = {
        "browse": [], "select_text": [], "text": ["font", "color"], "pen": ["color", "width"],
        "edit_text": ["font", "color"], "mosaic": [], "highlight": [], "rect": ["color", "width"], "brush": ["cover", "auto", "brush"],
        "cover": ["cover"], "picker": ["color", "cover"], "ai_erase": ["brush"], "image": [], "crop": [],
    }

    def _selection_changed(self):
        try:
            self._update_props(self.view.tool)
        except RuntimeError:  # window closing
            pass

    def _update_props(self, tool):
        show = set(self.PROPS_FOR_TOOL.get(tool, [])) | {"hint"}
        try:
            if self._selected_image_obj() is not None:
                show = {"imgsel"}
        except RuntimeError:
            pass
        for group, actions in self._prop_groups.items():
            for a in actions:
                a.setVisible(group in show)
        a = self.tool_actions.get(tool)
        if a is not None:
            self.tool_menu_btn.setIcon(a.icon())
            self.tool_menu_btn.setText(a.text())

    def eventFilter(self, obj, e):
        # pinned tools row: drop the labels when it doesn't fit, so no tool is hidden off screen
        if obj is getattr(self, "tools_bar", None) and e.type() == QEvent.Resize:
            QTimer.singleShot(0, self._fit_tools_bar)
        return super().eventFilter(obj, e)

    def _fit_tools_bar(self):
        tb = self.tools_bar
        if getattr(self, "_tools_full_w", None) is None:
            if tb.toolButtonStyle() != Qt.ToolButtonTextBesideIcon:
                return
            ws = [tb.widgetForAction(a) for a in tb.actions()]
            self._tools_full_w = sum(w.sizeHint().width() for w in ws if w is not None) + 24
        style = Qt.ToolButtonTextBesideIcon if self._tools_full_w <= tb.width() else Qt.ToolButtonIconOnly
        if tb.toolButtonStyle() != style:
            tb.setToolButtonStyle(style)

    def set_tools_pinned(self, pinned: bool):
        settings.set("editor/pin_tools", bool(pinned))
        self.tools_bar.setVisible(pinned)
        self._tool_menu_action.setVisible(not pinned)
        self.pin_btn.setIcon(theme.icon("mdi6.pin" if pinned else "mdi6.pin-outline"))
        self.pin_btn.setText(tr("مثبّت") if pinned else tr("تثبيت"))

    def _font_props_changed(self, *a):
        if not hasattr(self, "bold_btn"):
            return
        self.font_family = self.font_box.currentFont().family()
        self.font_size = self.size_box.value()
        self.bold = self.bold_btn.isChecked()
        settings.set("editor/font_family", self.font_family)
        settings.set("editor/font_size", self.font_size)
        if getattr(self, "_inline", None) is not None:
            self._inline.apply_style()
            return
        sel = self._selected_text_obj() if self.doc else None
        if sel is not None and (sel.family, sel.size, sel.bold) != (self.font_family, self.font_size, self.bold):
            self._snapshot(doc_changes=False)
            sel.family, sel.size, sel.bold = self.font_family, self.font_size, self.bold
            self._fit_obj(sel)
            self.dirty = True
            self.render()

    def _build_ai_bar(self):
        bar = QToolBar()
        bar.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        bar.addWidget(QLabel("  " + tr("لوّن فوق العنصر المراد إزالته بالفرشاة الحمراء، ثم اضغط «تطبيق الإزالة».") + "  "))
        a = QAction(theme.icon("mdi6.auto-fix", color="#e53935"), tr("تطبيق الإزالة"), self)
        a.triggered.connect(self.apply_ai_erase)
        a.setShortcut(QKeySequence("Return"))
        bar.addAction(a)
        b = QAction(theme.icon("mdi6.selection-remove"), tr("مسح التحديد"), self)
        b.triggered.connect(self.clear_ai_mask)
        bar.addAction(b)
        self.ai_mode_lbl = QLabel()
        bar.addWidget(self.ai_mode_lbl)
        self.ai_dl_action = QAction(theme.icon("mdi6.download"), tr("تنزيل نموذج الذكاء الاصطناعي"), self)
        self.ai_dl_action.triggered.connect(lambda: self.download_ai_model())
        bar.addAction(self.ai_dl_action)
        self._update_ai_label()
        return bar

    def _update_ai_label(self):
        ready = inpaint.ai_available()
        self.ai_mode_lbl.setText("   ✦ " + (tr("نموذج LaMa للذكاء الاصطناعي جاهز") if ready
                                          else tr("النموذج غير مُنزَّل — تُستخدم الإزالة العادية")))
        self.ai_dl_action.setVisible(not ready)

    def download_ai_model(self, then=None):
        """Download the AI model once (about 200 MB) into the user's folder."""
        def job(progress=None):
            return inpaint.download_model(progress)

        def done(_):
            self._update_ai_label()
            self.status.emit(tr("تم تنزيل نموذج الذكاء الاصطناعي"))
            if then:
                then()

        run_with_progress(self, tr("جارٍ تنزيل نموذج الذكاء الاصطناعي (مرة واحدة فقط، حوالي {n} ميغابايت)...",
                                   n=inpaint.MODEL_SIZE_MB), job, on_done=done)

    def _paint_colors(self):
        self.color_btn.setIcon(_swatch(self.color))
        self.cover_btn.setIcon(_swatch(self.cover_color))
        self._update_stroke_view()

    def _update_stroke_view(self, *a):
        if not hasattr(self, "brush_size"):
            return
        tool = self.view.tool
        if tool == "brush":
            self.view.pen_color = self.cover_color
            self.view.stroke_width = self.brush_size.value() * self.zoom
            self.view.stroke_alpha = 255
        elif tool == "ai_erase":
            self.view.pen_color = QColor("#e53935")
            self.view.stroke_width = self.brush_size.value() * self.zoom
            self.view.stroke_alpha = 120
        else:
            self.view.pen_color = self.color
            self.view.stroke_width = self.width_spin.value() * self.zoom
            self.view.stroke_alpha = 255

    def pick_color(self):
        sel = self._selected_text_obj()
        c = QColorDialog.getColor(self.color, self, tr("اختر اللون"))
        if c.isValid():
            self.color = c
            self._paint_colors()
            if self._inline_color(c):
                return
            if sel is not None:
                self._apply_text_color(sel, c)

    def pick_text_color_from_page(self):
        sel = self._selected_text_obj()
        c = self.pick_from_page()
        if c is None:
            return
        self.color = c
        self._paint_colors()
        if self._inline_color(c):
            return
        if sel is not None:
            self._apply_text_color(sel, c)
        else:
            self.status.emit(tr("لون النص الجديد") + f" {c.name()} — " + tr("اكتب نصاً أو حدد نصاً لتلوينه"))

    def pick_cover_color(self):
        c = QColorDialog.getColor(self.cover_color, self, tr("اختر لون التغطية"))
        if c.isValid():
            self.cover_color = c
            self.auto_color.setChecked(False)
            self._paint_colors()

    def set_tool(self, key):
        if key == "picker" and self.view.tool != "picker":
            self._tool_before_picker = self.view.tool
        if key != "select_text":
            self._clear_text_selection()
        if key in self.tool_actions:
            self.tool_actions[key].setChecked(True)
        lines_shown = self.view.tool == "edit_text"
        self.view.set_tool(key)
        if lines_shown != (key == "edit_text") and self.doc:
            self.render()
        self.ai_bar.setVisible(key == "ai_erase")
        if key != "ai_erase" and self.ai_strokes:
            self.clear_ai_mask()
        self._update_stroke_view()
        hints = {
            "browse": "اسحب للتنقل داخل الصفحة. Ctrl + عجلة الفأرة للتكبير والتصغير.",
            "text": "انقر في أي مكان واكتب مباشرة. انقر خارج النص أو Ctrl+Enter للإنهاء، Esc للإلغاء.",
            "edit_text": "انقر على سطر من نص الصفحة لتعديله. انقر خارجه أو Ctrl+Enter للإنهاء، Esc للإلغاء.",
            "mosaic": "ارسم مربعاً حول ما تريد إخفاءه. يُحذف ما تحته من الملف نهائياً عند الحفظ.",
            "pen": "ارسم بالفأرة مباشرة على الصفحة.",
            "highlight": "ارسم مربعاً حول النص المراد تظليله.",
            "rect": "ارسم مستطيلاً.",
            "brush": "امسح أو غطِّ بالفرشاة. اللون يُؤخذ تلقائياً من مكان البدء، أو اختره بالقطارة.",
            "cover": "ارسم مربعاً لتغطيته بلون التغطية.",
            "picker": "انقر على أي مكان في الملف لأخذ لونه للنص والتغطية. لتلوين نص موجود: حدده أولاً ثم انقر على اللون.",
            "select_text": "اسحب فوق نص الملف لتحديده ونسخه (Ctrl+C). Ctrl+V يلصق نصاً أو صورة.",
            "ai_erase": "لوّن فوق العنصر المراد إزالته بالفرشاة الحمراء، ثم اضغط «تطبيق الإزالة».",
            "image": "انقر في الصفحة (أو ارسم مربعاً) لإدراج صورة، ثم اسحبها لتحريكها واسحب زواياها لتغيير حجمها. انقر عليها مرتين لقصها.",
            "crop": "ارسم مربعاً حول الجزء الذي تريد الاحتفاظ به.",
        }
        self.status.emit(tr(hints.get(key, "")))
        if hasattr(self, "hint_lbl"):
            self._update_props(key)
            self.hint_lbl.setText("  " + tr(hints.get(key, "")))

    # ------------------------------------------------------------ drag & drop to open
    def dragEnterEvent(self, e):
        if e.mimeData().hasUrls():
            e.acceptProposedAction()

    def dropEvent(self, e):
        urls = [u.toLocalFile() for u in e.mimeData().urls() if u.isLocalFile()]
        self.handle_dropped(urls)

    def handle_dropped(self, paths: list[str]):
        """Files dropped while a document is open can be added to it instead of replacing it."""
        if not paths:
            return
        if self.doc is not None:
            box = QMessageBox(self)
            box.setWindowTitle(tr("إضافة ملفات"))
            box.setText(tr("ماذا تريد أن تفعل بالملفات ({n})؟", n=len(paths)))
            all_images = all(os.path.splitext(p)[1].lower() in IMAGE_EXTS for p in paths)
            place = box.addButton(tr("وضع الصورة داخل الصفحة"), QMessageBox.AcceptRole) if all_images else None
            ins = box.addButton(tr("إضافة إلى الملف الحالي"), QMessageBox.AcceptRole)
            opn = box.addButton(tr("فتح كملف جديد"), QMessageBox.AcceptRole)
            box.addButton(tr("إلغاء"), QMessageBox.RejectRole)
            box.exec()
            if place is not None and box.clickedButton() is place:
                c = self._view_center_pdf()
                for i, p in enumerate(paths[:20]):
                    img = QImage(p)
                    if not img.isNull():
                        self.add_image(img, center=fitz.Point(c.x + 15 * i, c.y + 15 * i))
                return
            if box.clickedButton() is ins:
                self.insert_files(paths)
                return
            if box.clickedButton() is not opn:
                return
        if len(paths) > 1:
            if self.maybe_save():
                self.doc and self.doc.close()
                self.doc = None
                self.insert_files(paths)
            return
        if self.maybe_save():
            self.open_file(paths[0])

    # ------------------------------------------------------------ file handling
    def open_dialog(self):
        if not self.maybe_save():
            return
        path, _ = QFileDialog.getOpenFileName(self, tr("فتح ملف"), "", tr(OPEN_FILTER_ALL))
        if path:
            self.open_file(path)

    def open_file(self, path):
        from .common import OFFICE_EXTS
        if os.path.splitext(path)[1].lower() in OFFICE_EXTS:
            from ..core.office_host import can_edit
            if self.office_opener is not None and can_edit(path):
                return self.office_opener(path)
            return self._open_office(path)
        try:
            # read into memory so the same file can be overwritten when saving
            with open(path, "rb") as fh:
                data = fh.read()
            ext = os.path.splitext(path)[1].lower().lstrip(".").replace("jfif", "jpg") or "pdf"
            doc = fitz.open(stream=data, filetype=ext)
            if doc.needs_pass:
                pw, ok = QInputDialog.getText(self, tr("ملف محمي"), tr("أدخل كلمة المرور:"), QLineEdit.Password)
                if not ok or not doc.authenticate(pw):
                    QMessageBox.warning(self, tr("خطأ"), tr("كلمة المرور غير صحيحة"))
                    return
            original = path
            if not doc.is_pdf:  # image or other format -> convert to PDF in memory
                pdf = fitz.open("pdf", doc.convert_to_pdf())
                doc.close()
                doc = pdf
                source_image = path
                path = os.path.splitext(path)[0] + ".pdf"
                dirty = True
            else:
                source_image = None
                dirty = False
        except Exception as e:
            QMessageBox.critical(self, tr("خطأ"), tr("تعذر فتح الملف:") + f"\n{e}")
            return
        self.load_doc(doc, path, dirty=dirty)
        self.source_image = source_image
        settings.add_recent(original)
        self.document_opened.emit(original)

    def _open_office(self, path):
        """Word / Excel: convert to PDF, then edit it (saving asks for a PDF name)."""
        from ..core import office
        from .common import run_with_progress
        tmp = os.path.join(tempfile.mkdtemp(prefix="bsm_office_"), "doc.pdf")

        def done(_):
            doc = fitz.open("pdf", open(tmp, "rb").read())
            self.load_doc(doc, os.path.splitext(path)[0] + ".pdf", dirty=True)
            self.source_image = path
            settings.add_recent(path)
            self.document_opened.emit(path)

        run_with_progress(self, tr("جارٍ تحويل المستند إلى PDF..."),
                          lambda progress=None: office.office_to_pdf(path, tmp), on_done=done)

    def load_doc(self, doc, path, dirty=None):
        self._page_lines = {}
        self._replacing = None
        if self.doc is not None and self.doc is not doc:
            self.doc.close()
        self.doc = doc
        self.path = path
        self.source_image = None
        if dirty is not None:
            self.dirty = dirty
        self.undo_stack.clear()
        self.redo_stack.clear()
        self.ai_strokes.clear()
        self.text_objs.clear()
        self.page_no = 0
        self.refresh_thumbs()
        self.fit_width()
        window = self.window()
        if window:
            window.setWindowTitle(f"{os.path.basename(path)} — {TITLE}")

    def maybe_save(self) -> bool:
        if self.doc is None or not self.dirty:
            return True
        r = QMessageBox.question(self, tr("حفظ التغييرات"), tr("هل تريد حفظ التغييرات على الملف الحالي؟"),
                                 QMessageBox.Yes | QMessageBox.No | QMessageBox.Cancel)
        if r == QMessageBox.Cancel:
            return False
        if r == QMessageBox.Yes:
            return self.save()
        return True

    def save(self) -> bool:
        if self.doc is None:
            return False
        if not self.path or self.source_image or not os.path.isdir(os.path.dirname(self.path) or "."):
            return self.save_as()
        return self._write(self.path)

    def save_as(self) -> bool:
        if self.doc is None:
            return False
        filt = f"{tr(PDF_FILTER)};;PNG (*.png);;JPEG (*.jpg)"
        path, chosen = QFileDialog.getSaveFileName(self, tr("حفظ باسم"),
                                                    settings.save_path(self.path or "document.pdf"), filt)
        if not path:
            return False
        ext = os.path.splitext(path)[1].lower()
        if ext in (".png", ".jpg", ".jpeg") or "PNG" in chosen or "JPEG" in chosen:
            return self._write_images(path, chosen)
        if not path.lower().endswith(".pdf"):
            path += ".pdf"
        return self._write(path)

    def _write_images(self, path, chosen) -> bool:
        ext = os.path.splitext(path)[1].lower()
        if ext not in (".png", ".jpg", ".jpeg"):
            ext = ".jpg" if "JPEG" in chosen else ".png"
            path += ext
        base = os.path.splitext(path)[0]
        try:
            src = self.burned_copy()
            for page in src:
                pix = page.get_pixmap(dpi=300, alpha=False)
                out = path if len(src) == 1 else f"{base}_{page.number + 1:03d}{ext}"
                if ext == ".png":
                    pix.save(out)
                else:
                    pix.save(out, jpg_quality=95)
            self.dirty = False
            self.status.emit(tr("تم الحفظ:") + f" {path}")
            return True
        except Exception as e:
            QMessageBox.critical(self, tr("خطأ"), tr("تعذر الحفظ:") + f"\n{e}")
            return False

    def _write(self, path) -> bool:
        try:
            burned = self.burned_copy()
            data = burned.tobytes(garbage=3, deflate=True)
            burned.close()
            with open(path, "wb") as f:
                f.write(data)
            self.path = path
            self.source_image = None
            self.dirty = False
            self.render()
            settings.add_recent(path)
            self.status.emit(tr("تم الحفظ:") + f" {path}")
            return True
        except Exception as e:
            QMessageBox.critical(self, tr("خطأ"), tr("تعذر الحفظ:") + f"\n{e}")
            return False

    def print_doc(self):
        if self.doc is None:
            QMessageBox.information(self, tr("طباعة"), tr("افتح ملفاً أولاً"))
            return
        doc = self.burned_copy()
        try:
            print_pdf(self, doc, os.path.basename(self.path or "document"))
        finally:
            doc.close()

    # ------------------------------------------------------------ rendering
    def _thumb(self, page):
        z = 100 / max(page.rect.width, page.rect.height)
        return QIcon(QPixmap.fromImage(fitz_pixmap_to_qimage(page.get_pixmap(matrix=fitz.Matrix(z, z), alpha=False))))

    def refresh_thumbs(self):
        self.thumbs.blockSignals(True)
        self.thumbs.clear()
        if self.doc:
            for page in self.doc:
                it = QListWidgetItem(self._thumb(page), str(page.number + 1))
                it.setData(Qt.UserRole, page.number)
                it.setToolTip(tr("اسحب لتغيير ترتيب الصفحة"))
                self.thumbs.addItem(it)
            self.thumbs.setCurrentRow(self.page_no)
        self.thumbs.blockSignals(False)

    def update_thumb(self, pno):
        if self.doc and pno < self.thumbs.count():
            self.thumbs.item(pno).setIcon(self._thumb(self.doc[pno]))

    def render(self):
        if not self.doc:
            return
        if getattr(self, "_inline", None) is not None:
            self.commit_inline(rerender=False)
        self.page_no = max(0, min(self.page_no, len(self.doc) - 1))
        page = self.doc[self.page_no]
        dpr = self.devicePixelRatioF()
        pix = page.get_pixmap(matrix=fitz.Matrix(self.zoom * dpr, self.zoom * dpr), alpha=False)
        self._last_pix = pix
        img = fitz_pixmap_to_qimage(pix)
        img.setDevicePixelRatio(dpr)
        self.view.set_image(img)
        self.view.scene().setSceneRect(QRectF(0, 0, pix.width / dpr, pix.height / dpr))
        self._draw_text_overlay()
        if self.view.tool == "edit_text":
            self._draw_lines()
        self._draw_ai_overlay()
        self.zoom_lbl.setText(f" {int(self.zoom * 100)}% ")
        self.zoom_slider.blockSignals(True)
        self.zoom_slider.setValue(int(self.zoom * 100))
        self.zoom_slider.blockSignals(False)
        self.page_label.setText(tr("صفحة {a} من {b}", a=self.page_no + 1, b=len(self.doc))
                                + ("   |   " + tr("(تغييرات غير محفوظة)") if self.dirty else ""))
        self._update_stroke_view()

    def go_to(self, n):
        if not self.doc or not (0 <= n < len(self.doc)):
            return
        self.ai_strokes.clear()
        self.page_no = n
        self.thumbs.blockSignals(True)
        self.thumbs.setCurrentRow(n)
        self.thumbs.blockSignals(False)
        self.render()

    def set_reading(self, on: bool):
        """Reading mode: only the page on the screen (toolbars, thumbnails and status hidden)."""
        if on:
            self._reading_hidden = [w for w in self.findChildren(QToolBar) if w.isVisible() and w.parent() is self]
            self._reading_hidden += [w for w in (self.thumbs, self.page_label) if w.isVisible()]
            for w in self._reading_hidden:
                w.hide()
            self.layout().setContentsMargins(0, 0, 0, 0)
            if self.doc:
                self.set_tool("browse")
                QTimer.singleShot(50, self.fit_width)
        else:
            for w in getattr(self, "_reading_hidden", []):
                w.show()
            self._reading_hidden = []
            self.layout().setContentsMargins(8, 8, 8, 4)
            if self.doc:
                QTimer.singleShot(50, self.fit_width)

    def _scroll_page(self, step):
        n = self.page_no + step
        if not self.doc or not (0 <= n < len(self.doc)):
            return
        self.go_to(n)
        bar = self.view.verticalScrollBar()
        bar.setValue(bar.minimum() if step > 0 else bar.maximum())

    def ask_page(self):
        if not self.doc or len(self.doc) < 2:
            return
        n, ok = QInputDialog.getInt(self, tr("انتقال إلى صفحة"),
                                    tr("رقم الصفحة (1 - {n}):", n=len(self.doc)),
                                    self.page_no + 1, 1, len(self.doc))
        if ok:
            self.go_to(n - 1)
            bar = self.view.verticalScrollBar()
            bar.setValue(bar.minimum())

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

    def fit_page(self):
        if not self.doc:
            return
        page = self.doc[self.page_no]
        vp = self.view.viewport()
        if vp.width() > 100 and vp.height() > 100:
            self.zoom = max(0.2, min(6.0, min((vp.width() - 30) / page.rect.width,
                                              (vp.height() - 30) / page.rect.height)))
        self.render()

    # ------------------------------------------------------------ coordinates
    def _to_pdf_point(self, p: QPointF) -> fitz.Point:
        page = self.doc[self.page_no]
        return fitz.Point(p.x() / self.zoom, p.y() / self.zoom) * page.derotation_matrix

    def _to_pdf_rect(self, r: QRectF) -> fitz.Rect:
        a = self._to_pdf_point(r.topLeft())
        b = self._to_pdf_point(r.bottomRight())
        return fitz.Rect(a, b).normalize()

    def _rgb(self, c: QColor | None = None):
        c = c or self.color
        return (c.redF(), c.greenF(), c.blueF())

    def _sample_color(self, p: QPointF) -> QColor | None:
        """Median colour of a few pixels around a scene point of the rendered page."""
        pix = self._last_pix
        if pix is None:
            return None
        dpr = self.devicePixelRatioF()
        x, y = int(p.x() * dpr), int(p.y() * dpr)
        if not (0 <= x < pix.width and 0 <= y < pix.height):
            return None
        arr = np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n)
        patch = arr[max(0, y - 2):y + 3, max(0, x - 2):x + 3, :3].reshape(-1, 3)
        r, g, b = (int(v) for v in np.median(patch, axis=0))
        return QColor(r, g, b)

    # ------------------------------------------------------------ editing
    def _snapshot(self, doc_changes=True):
        """Remember the current state. Text-only changes don't copy the document (undo is LIFO, so the
        document is unchanged when such an entry is restored)."""
        self.undo_stack.append((self.doc.tobytes() if doc_changes else None, copy.deepcopy(self.text_objs)))
        self.redo_stack.clear()
        if len(self.undo_stack) > 40:
            self.undo_stack.pop(0)

    def _changed(self, all_pages=False):
        self.dirty = True
        if all_pages:
            self.refresh_thumbs()
        else:
            self.update_thumb(self.page_no)
        self.render()

    def _restore(self, entry):
        data, texts = entry
        if data is not None:
            self.doc.close()
            self.doc = fitz.open("pdf", data)
        self.text_objs = texts
        self._changed(all_pages=data is not None)

    def undo(self):
        if not self.doc or not self.undo_stack:
            self.status.emit(tr("لا يوجد ما يمكن التراجع عنه"))
            return
        entry = self.undo_stack.pop()
        self.redo_stack.append((self.doc.tobytes() if entry[0] is not None else None, copy.deepcopy(self.text_objs)))
        self._restore(entry)

    def redo(self):
        if not self.doc or not self.redo_stack:
            return
        entry = self.redo_stack.pop()
        self.undo_stack.append((self.doc.tobytes() if entry[0] is not None else None, copy.deepcopy(self.text_objs)))
        self._restore(entry)

    # ------------------------------------------------------------ movable text boxes
    def _draw_text_overlay(self):
        if not self.doc:
            return
        page = self.doc[self.page_no]
        for obj in self.text_objs:
            if obj.page != self.page_no:
                continue
            r = fitz.Rect(obj.rect)
            if isinstance(obj, ImageObj):
                item = ImageItem(obj, self, _image_pixmap(obj.data), r.width * self.zoom, r.height * self.zoom)
                item.setPos(r.x0 * self.zoom, r.y0 * self.zoom)
                self.view.scene().addItem(item)
                if obj is getattr(self, "_select_after_render", None):
                    item.setSelected(True)
                    item.setFocus()
                continue
            dpr = self.devicePixelRatioF()
            pix, _ = pdf_ops.text_preview(r, obj.text, obj.size, obj.color, obj.bold, obj.family,
                                          self.zoom * dpr, page.rect.height)
            img = fitz_pixmap_to_qimage(pix)
            img.setDevicePixelRatio(dpr)
            item = TextItem(obj, self, QPixmap.fromImage(img))
            item.setAcceptHoverEvents(True)
            item.setPos(r.x0 * self.zoom, r.y0 * self.zoom)
            self.view.scene().addItem(item)

    def text_moved(self, item: TextItem):
        obj = item.obj
        x0, y0 = item.pos().x() / self.zoom, item.pos().y() / self.zoom
        old = fitz.Rect(obj.rect)
        if abs(x0 - old.x0) < 0.3 and abs(y0 - old.y0) < 0.3:
            return
        self._snapshot(doc_changes=False)
        obj.rect = (x0, y0, x0 + old.width, y0 + old.height)
        self.dirty = True
        self.status.emit(tr("تم تحريك النص"))

    # ------------------------------------------------------------ changing the text of the page
    def _line_key(self):
        page = self.doc[self.page_no]
        return page.xref, tuple(page.rect)

    def _lines(self) -> list | None:
        """The text lines of the current page that are still seen, or None before they were read."""
        lines = self._page_lines.get(self._line_key())
        if lines is None or not lines or not lines[0].scanned:
            lines = page_edit.lines_of(self.doc[self.page_no]) or lines
        if not lines or not lines[0].scanned:
            return lines
        pix = self._last_pix   # a line of a scan that was painted over is gone
        arr = np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n)
        k = self.zoom * self.devicePixelRatioF()

        def seen(r):
            part = arr[max(0, int(r[1] * k)):int(r[3] * k) + 1, max(0, int(r[0] * k)):int(r[2] * k) + 1]
            return part.size and int(part.max()) - int(part.min()) > 50
        return [ln for ln in lines if seen(ln.rect)]

    def _draw_lines(self):
        if self.doc[self.page_no].rotation:
            return
        lines = self._lines()
        if lines is None:
            QTimer.singleShot(0, self._read_lines)
            return
        z = self.zoom
        for ln in lines:
            x0, y0, x1, y1 = ln.rect
            item = QGraphicsRectItem(QRectF(x0 * z - 2, y0 * z - 1, (x1 - x0) * z + 4, (y1 - y0) * z + 2))
            pen = QPen(QColor(30, 136, 229, 170), 1, Qt.DashLine)
            item.setPen(pen)
            item.setBrush(QBrush(QColor(30, 136, 229, 18)))
            item.setZValue(30)
            self.view.scene().addItem(item)

    def _read_lines(self):
        """A scanned page: its lines are read with Windows OCR, once."""
        if not self.doc or self.view.tool != "edit_text" or getattr(self, "_reading_lines", False):
            return
        key = self._line_key()
        self._reading_lines = True

        def done(lines):
            self._reading_lines = False
            self._page_lines[key] = lines or []
            if lines is None:
                self._toast(tr("هذه الصفحة صورة ممسوحة ولا تحتوي نصاً. التعرف على النص (OCR) يحتاج ويندوز 10 أو 11."))
            elif not lines:
                self._toast(tr("لم يُعثر على نص"))
            self.render()

        data, pno = self.doc.tobytes(), self.page_no
        run_with_progress(self, tr("جارٍ التعرف على النص..."), lambda progress=None: page_edit.scan_lines(data, pno), on_done=done)

    def edit_line_at(self, p: QPointF):
        page = self.doc[self.page_no]
        if page.rotation:
            self._toast(tr("لا يمكن تعديل نص صفحة مُدارة"))
            return
        pt = self._to_pdf_point(p)
        near = [ln for ln in self._lines() or [] if fitz.Rect(ln.rect) + (-4, -4, 4, 4) & fitz.Rect(pt, pt + (0.1, 0.1))]
        if not near:
            self._toast(tr("انقر على سطر محاط بإطار أزرق"))
            return
        ln = min(near, key=lambda n: abs((n.rect[1] + n.rect[3]) / 2 - pt.y))
        rect, size = page_edit.text_box(page, ln)
        self._snapshot()
        page_edit.take_out(page, ln)
        obj = TextObj(self.page_no, rect, ln.text, ln.family, round(size, 1), ln.color, ln.bold)
        self.text_objs.append(obj)
        self._changed()
        self.start_inline(p, obj)
        # the look as the options bar gives it back, so an untouched line is recognised
        self._replacing = (obj, (ln.text, self.font_family, self.font_size, self.bold), len(self.undo_stack))
        obj.family, obj.size, obj.bold = self.font_family, self.font_size, self.bold

    def _put_line_back(self, obj) -> bool:
        """A line that was opened and not changed becomes the page's own text again."""
        was, self._replacing = self._replacing, None
        if was is None or was[0] is not obj or was[1] != (obj.text, obj.family, obj.size, obj.bold) \
                or len(self.undo_stack) != was[2]:
            return False
        self._restore(self.undo_stack.pop())
        return True

    def remove_handwriting(self):
        if not self.doc:
            return
        box = QMessageBox(self)
        box.setWindowTitle(tr("إزالة الكتابة اليدوية"))
        box.setText(tr("ما الذي تريد إزالته من هذه الصفحة؟"))
        box.setInformativeText(tr("يبقى الحبر الأسود الداكن لأنه يشبه الطباعة؛ امسحه بأداة «إزالة بالذكاء الاصطناعي»."
                                  " وقد يُزال المطبوع الملوّن أيضاً."))
        pen = box.addButton(tr("القلم الملوّن"), QMessageBox.AcceptRole)
        both = box.addButton(tr("الملوّن وقلم الرصاص"), QMessageBox.AcceptRole)
        box.addButton(tr("إلغاء"), QMessageBox.RejectRole)
        box.exec()
        if box.clickedButton() not in (pen, both):
            return
        self.commit_inline()
        data, pno, pencil = self.doc.tobytes(), self.page_no, box.clickedButton() is both

        def done(patch):
            if patch is None:
                self._toast(tr("لم يُعثر على كتابة يدوية"))
                return
            page = self.doc[pno]
            self._snapshot()
            pdf_ops.insert_patch(page, (page.rect * page.derotation_matrix).normalize(), *patch)
            self._changed()
            self.status.emit(tr("تمت إزالة الكتابة. يمكنك التراجع بـ Ctrl+Z"))

        run_with_progress(self, tr("جارٍ إزالة الكتابة اليدوية..."),
                          lambda progress=None: page_edit.ink_patch(data, pno, pencil), on_done=done)

    def add_stamp(self):
        if not self.doc:
            return
        from .stamp_dialog import StampDialog
        dlg = StampDialog(self)
        if dlg.exec() == QDialog.Accepted:
            self.set_tool("browse")
            self.add_image(dlg.image())

    def hide_area(self, rect: fitz.Rect):
        self._snapshot()
        page = self.doc[self.page_no]
        # text boxes and pictures under the mosaic are written into the page first, so they are hidden too
        under = [o for o in self.text_objs if o.page == self.page_no and fitz.Rect(o.rect).intersects(rect)]
        for obj in under:
            self._burn(page, obj)
            self.text_objs.remove(obj)
        page_edit.mosaic(page, rect)
        self._changed()
        self.status.emit(tr("أُخفيت المنطقة. يمكنك التراجع بـ Ctrl+Z"))

    # ------------------------------------------------------------ direct (inline) typing
    def start_inline(self, scene_pt: QPointF, obj: TextObj | None = None):
        self.commit_inline()
        item = InlineText(self, scene_pt, obj)
        if obj is not None:
            item.setPos(obj.rect[0] * self.zoom, obj.rect[1] * self.zoom)
            for it in self.view.scene().items():
                if isinstance(it, TextItem) and it.obj is obj:
                    it.setVisible(False)
            self.font_box.blockSignals(True)
            self.size_box.blockSignals(True)
            self.bold_btn.blockSignals(True)
            self.font_box.setCurrentFont(QFont(obj.family))
            self.size_box.setValue(obj.size)
            self.bold_btn.setChecked(obj.bold)
            self.font_box.blockSignals(False)
            self.size_box.blockSignals(False)
            self.bold_btn.blockSignals(False)
            self.font_family, self.font_size, self.bold = obj.family, obj.size, obj.bold
            item.apply_style()
        self.view.scene().addItem(item)
        self._inline = item
        item.setFocus()
        self.view.setFocus()
        if obj is not None:
            cur = item.textCursor()
            cur.movePosition(cur.MoveOperation.End)
            item.setTextCursor(cur)

    def cancel_inline(self):
        item, self._inline = getattr(self, "_inline", None), None
        if item is not None:
            try:
                self.view.scene().removeItem(item)
            except RuntimeError:
                pass
            if item.obj is not None and not self._put_line_back(item.obj):
                self.render()

    def commit_inline(self, rerender=True):
        item, self._inline = getattr(self, "_inline", None), None
        if item is None:
            return
        try:
            text = item.toPlainText().strip()
            rtl = item.is_rtl_text()
            pos, width = item.pos(), item.boundingRect().width()
            fsize = item.font().pixelSize()
            self.view.scene().removeItem(item)
        except RuntimeError:  # the scene was cleared under us
            return
        obj = item.obj
        if obj is not None:
            if text != obj.text or (obj.family, obj.size, obj.bold) != (self.font_family, self.font_size, self.bold):
                self._snapshot(doc_changes=False)
                if text:
                    obj.text = text
                    obj.family, obj.size, obj.bold = self.font_family, self.font_size, self.bold
                    x0, y0, x1, y1 = obj.rect
                    page_w = self.doc[obj.page].rect.width
                    need = min(page_w - 10, width / self.zoom + obj.size * 1.5)
                    if need > x1 - x0:
                        if rtl:
                            x0 = max(5, x1 - need)
                        else:
                            x1 = min(page_w - 5, x0 + need)
                    obj.rect = (x0, y0, x1, y1)
                    self._fit_obj(obj)
                else:
                    self.text_objs.remove(obj)
                self.dirty = True
            if not self._put_line_back(obj) and rerender:
                self.render()
            return
        if not text:
            return
        x = (pos.x() + width) if rtl else pos.x()
        y = pos.y() + fsize * 0.8
        self.insert_text_at(None, text, anchor_click=self._to_pdf_point(QPointF(x, y)))

    def edit_text_obj(self, obj: TextObj):
        if obj.page == self.page_no and not self.doc[obj.page].rotation:
            self.start_inline(QPointF(obj.rect[0] * self.zoom, obj.rect[1] * self.zoom), obj)
        else:
            self.edit_text_dialog(obj)

    def edit_text_dialog(self, obj: TextObj):
        dlg = TextDialog(self, obj.family, obj.size, QColor.fromRgbF(*obj.color), obj.bold)
        dlg.edit.setPlainText(obj.text)
        dlg.setWindowTitle(tr("تعديل النص"))
        if dlg.exec() != QDialog.Accepted:
            return
        text = dlg.edit.toPlainText().strip()
        self._snapshot(doc_changes=False)
        if not text:
            self.text_objs.remove(obj)
        else:
            c = dlg.color
            obj.text, obj.family, obj.size, obj.bold = text, dlg.font.currentFont().family(), dlg.size.value(), dlg.bold.isChecked()
            obj.color = (c.redF(), c.greenF(), c.blueF())
            self._fit_obj(obj)
        self.dirty = True
        self.render()

    def delete_text_obj(self, obj: TextObj):
        if obj in self.text_objs:
            self._snapshot(doc_changes=False)
            self.text_objs.remove(obj)
            self.dirty = True
            self.render()

    def _fit_obj(self, obj: TextObj):
        """Grow the box height to its content so the move handle matches the text."""
        r = fitz.Rect(obj.rect)
        _, (w, h) = pdf_ops.text_preview(r, obj.text, obj.size, obj.color, obj.bold, obj.family, 0.2,
                                         self.doc[obj.page].rect.height)
        obj.rect = (r.x0, r.y0, r.x0 + w, r.y0 + h)

    def burned_copy(self) -> fitz.Document:
        """A copy of the document with the movable text boxes written into the pages."""
        self.commit_inline()
        out = fitz.open("pdf", self.doc.tobytes())
        for obj in self.text_objs:
            if 0 <= obj.page < len(out):
                self._burn(out[obj.page], obj)
        return out

    @staticmethod
    def _burn(page, obj):
        if isinstance(obj, ImageObj):
            page.insert_image(fitz.Rect(obj.rect), stream=obj.data, keep_proportion=False, overlay=True)
        else:
            pdf_ops.insert_text(page, fitz.Rect(obj.rect), obj.text, fontsize=obj.size, color=obj.color,
                                bold=obj.bold, family=obj.family)

    # ------------------------------------------------------------ movable images
    def insert_image_dialog(self, center: fitz.Point | None = None, box: fitz.Rect | None = None):
        if not self.doc:
            return
        path, _ = QFileDialog.getOpenFileName(self, tr("اختر صورة أو توقيع"), "", tr(IMAGE_FILTER))
        if not path:
            return
        img = QImage(path)
        if img.isNull():
            QMessageBox.critical(self, tr("خطأ"), tr("تعذر إدراج الصورة:") + f"\n{os.path.basename(path)}")
            return
        self.add_image(img, center=center, box=box)
        if self.view.tool == "image":
            self.set_tool("browse")
        self.status.emit(tr("اسحب الصورة لتحريكها واسحب زواياها لتغيير حجمها، وانقر عليها مرتين لقصها. تُثبَّت في الملف عند الحفظ."))

    def add_image(self, img: QImage, center: fitz.Point | None = None, box: fitz.Rect | None = None):
        """Place an image on the current page as a movable / resizable object."""
        page = self.doc[self.page_no]
        if page.rotation:  # rotated pages: write it straight into the page
            tmp = os.path.join(tempfile.gettempdir(), "bsm_insert.png")
            img.save(tmp, "PNG")
            if box is None:
                c = center or self._view_center_pdf()
                w = min(page.mediabox.width * 0.4, img.width() * 0.75)
                h = w * img.height() / max(1, img.width())
                box = fitz.Rect(c.x - w / 2, c.y - h / 2, c.x + w / 2, c.y + h / 2)
            self._snapshot()
            pdf_ops.insert_image(page, box, tmp)
            self._changed()
            return
        pw, ph = page.rect.width, page.rect.height
        ratio = img.width() / max(1, img.height())
        if box is not None and box.width > 10 and box.height > 10:
            w = min(box.width, box.height * ratio)
            h = w / ratio
            c = (box.tl + box.br) / 2
        else:
            w = min(pw * 0.4, img.width() * 0.75)
            h = w / ratio
            if h > ph * 0.5:
                h = ph * 0.5
                w = h * ratio
            c = center or self._view_center_pdf()
        x0 = max(0.0, min(pw - w, c.x - w / 2)) if w < pw else 0.0
        y0 = max(0.0, min(ph - h, c.y - h / 2)) if h < ph else 0.0
        obj = ImageObj(self.page_no, (x0, y0, x0 + w, y0 + h), prepare_image_bytes(img))
        self._snapshot(doc_changes=False)
        self.text_objs.append(obj)
        self.dirty = True
        self._select_after_render = obj
        self.render()
        self._select_after_render = None

    def image_changed(self, item: "ImageItem"):
        obj = item.obj
        z = self.zoom
        new = (item.pos().x() / z, item.pos().y() / z, (item.pos().x() + item.w) / z, (item.pos().y() + item.h) / z)
        if all(abs(a - b) < 0.3 for a, b in zip(new, obj.rect)):
            return
        self._snapshot(doc_changes=False)
        obj.rect = new
        self.dirty = True
        self.status.emit(tr("تم تحريك الصورة"))

    def _image_update(self, obj: ImageObj, rect):
        self._snapshot(doc_changes=False)
        obj.rect = tuple(rect)
        self.dirty = True
        self._select_after_render = obj
        self.render()
        self._select_after_render = None

    def scale_image(self, obj: ImageObj, f: float):
        r = fitz.Rect(obj.rect)
        c = (r.tl + r.br) / 2
        w, h = r.width * f, r.height * f
        self._image_update(obj, (c.x - w / 2, c.y - h / 2, c.x + w / 2, c.y + h / 2))

    def reset_image_ratio(self, obj: ImageObj):
        img = QImage.fromData(obj.data)
        r = fitz.Rect(obj.rect)
        h = r.width * img.height() / max(1, img.width())
        self._image_update(obj, (r.x0, r.y0, r.x1, r.y0 + h))

    def image_full_width(self, obj: ImageObj):
        r = fitz.Rect(obj.rect)
        pw = self.doc[obj.page].rect.width
        m = 20
        w = pw - 2 * m
        h = w * r.height / max(1, r.width)
        self._image_update(obj, (m, r.y0, m + w, r.y0 + h))

    def replace_image(self, obj: ImageObj):
        path, _ = QFileDialog.getOpenFileName(self, tr("اختر صورة أو توقيع"), "", tr(IMAGE_FILTER))
        img = QImage(path) if path else QImage()
        if img.isNull():
            return
        self._snapshot(doc_changes=False)
        obj.data = prepare_image_bytes(img)
        r = fitz.Rect(obj.rect)
        obj.rect = (r.x0, r.y0, r.x1, r.y0 + r.width * img.height() / max(1, img.width()))
        self.dirty = True
        self._select_after_render = obj
        self.render()
        self._select_after_render = None

    def crop_image(self, obj: ImageObj):
        from .image_crop import ImageCropDialog
        img = QImage.fromData(obj.data)
        if img.isNull():
            return
        dlg = ImageCropDialog(self, img)
        if dlg.exec() != QDialog.Accepted:
            return
        sel = dlg.selection()
        if sel.isEmpty() or sel == img.rect():
            return
        # the kept part stays exactly where it was on the page
        r = fitz.Rect(obj.rect)
        sx, sy = r.width / img.width(), r.height / img.height()
        new_rect = (r.x0 + sel.x() * sx, r.y0 + sel.y() * sy,
                    r.x0 + (sel.x() + sel.width()) * sx, r.y0 + (sel.y() + sel.height()) * sy)
        self._snapshot(doc_changes=False)
        obj.data = prepare_image_bytes(img.copy(sel))
        obj.rect = new_rect
        self.dirty = True
        self._select_after_render = obj
        self.render()
        self._select_after_render = None
        self.status.emit(tr("تم قص الصورة"))

    def duplicate_image(self, obj: ImageObj):
        r = fitz.Rect(obj.rect) + (15, 15, 15, 15)
        new = ImageObj(obj.page, tuple(r), obj.data)
        self._snapshot(doc_changes=False)
        self.text_objs.append(new)
        self.dirty = True
        self._select_after_render = new
        self.render()
        self._select_after_render = None

    def copy_image(self, obj: ImageObj):
        QApplication.clipboard().setImage(QImage.fromData(obj.data))
        self.status.emit(tr("تم نسخ الصورة"))

    def _selected_image_obj(self):
        for it in self.view.scene().selectedItems():
            if isinstance(it, ImageItem):
                return it.obj
        return None

    def on_stroke_start(self, p: QPointF):
        if self.view.tool == "brush" and self.auto_color.isChecked():
            c = self._sample_color(p)
            if c is not None:
                self.cover_color = c
                self._paint_colors()

    # ------------------------------------------------------------ eyedropper for text colour
    def pick_from_page(self) -> QColor | None:
        """Let the user click anywhere on the page and return that colour (Esc cancels)."""
        if not self.doc:
            return None
        result = {"c": None}
        loop = QEventLoop()
        old_cursor = self.view.viewport().cursor()
        self.view.viewport().setCursor(Qt.CrossCursor)
        self.status.emit(tr("انقر على أي مكان في الملف لأخذ لونه (Esc للإلغاء)"))

        def done(p):
            result["c"] = self._sample_color(p)
            loop.quit()

        esc = QShortcut(QKeySequence(Qt.Key_Escape), self.window())
        esc.activated.connect(lambda: (setattr(self.view, "pick_once", None), loop.quit()))
        self.view.pick_once = done
        self.window().raise_()
        self.window().activateWindow()
        loop.exec()
        esc.setEnabled(False)
        esc.deleteLater()
        self.view.pick_once = None
        self.view.viewport().setCursor(old_cursor)
        return result["c"]

    def _inline_color(self, c: QColor) -> bool:
        """While typing, a new colour applies to the text being typed."""
        item = getattr(self, "_inline", None)
        if item is None:
            return False
        if item.obj is not None:
            self._snapshot(doc_changes=False)
            item.obj.color = (c.redF(), c.greenF(), c.blueF())
            self.dirty = True
        item.apply_style()
        item.setFocus()
        return True

    def _apply_text_color(self, obj: TextObj, c: QColor):
        self._snapshot(doc_changes=False)
        obj.color = (c.redF(), c.greenF(), c.blueF())
        self.dirty = True
        self.render()
        self.status.emit(tr("تم تغيير لون النص") + f" {c.name()}")

    def recolor_text_from_page(self, obj: TextObj):
        c = self.pick_from_page()
        if c is not None:
            self._apply_text_color(obj, c)

    def recolor_text_dialog(self, obj: TextObj):
        c = QColorDialog.getColor(QColor.fromRgbF(*obj.color), self, tr("لون النص..."))
        if c.isValid():
            self._apply_text_color(obj, c)

    # ------------------------------------------------------------ copy / paste / share
    def _clear_text_selection(self):
        for it in getattr(self, "_sel_items", []):
            try:
                if it.scene() is not None:
                    it.scene().removeItem(it)
            except RuntimeError:  # already deleted with the page
                pass
        self._sel_items = []
        self._sel_text = ""

    def select_text_in(self, rect: fitz.Rect):
        """Select the words of the page inside `rect`, highlight them and copy them."""
        self._clear_text_selection()
        page = self.doc[self.page_no]
        words = [w for w in page.get_text("words") if fitz.Rect(w[:4]).intersects(rect)]
        if not words:
            self._ocr_copy(rect)
            return
        clip = fitz.Rect()
        for w in words:
            clip |= fitz.Rect(w[:4])
        text = _clean_text(page.get_text("text", clip=clip + (-1, -1, 1, 1)))
        mat = page.rotation_matrix * fitz.Matrix(self.zoom, self.zoom)
        for w in words:
            r = fitz.Rect(w[:4]) * mat
            item = QGraphicsRectItem(QRectF(r.x0, r.y0, r.width, r.height))
            item.setPen(QPen(Qt.NoPen))
            item.setBrush(QBrush(QColor(30, 136, 229, 70)))
            item.setZValue(40)
            self.view.scene().addItem(item)
            self._sel_items.append(item)
        self._sel_text = text
        QApplication.clipboard().setText(text)
        self._toast(tr("تم نسخ النص ({n} حرف) — الصقه في أي مكان بـ Ctrl+V", n=len(text)))

    def _ocr_copy(self, rect: fitz.Rect | None = None):
        """No text layer (scanned page): read the area with Windows OCR and copy the result."""
        from ..core import ocr
        page = self.doc[self.page_no]
        clip = (rect & page.rect) if rect is not None else page.rect
        if clip.is_empty:
            return
        QApplication.setOverrideCursor(Qt.WaitCursor)
        try:
            zoom = min(4.0, max(2.0, 1200 / max(1.0, max(clip.width, clip.height))))
            pix = page.get_pixmap(matrix=fitz.Matrix(zoom, zoom), clip=clip, alpha=False)
            arr = np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n)
            text = ocr.recognize(arr[:, :, ::-1].copy() if pix.n >= 3 else arr.copy())
        finally:
            QApplication.restoreOverrideCursor()
        if text is None:
            self._toast(tr("هذه الصفحة صورة ممسوحة ولا تحتوي نصاً. التعرف على النص (OCR) يحتاج ويندوز 10 أو 11."))
            return
        if not text.strip():
            self._toast(tr("لم يتم التعرف على نص في هذه المنطقة. للعربية أضف اللغة العربية من إعدادات ويندوز ← الوقت واللغة."))
            return
        QApplication.clipboard().setText(text)
        self._sel_text = text
        if rect is not None:
            r = rect * page.rotation_matrix * fitz.Matrix(self.zoom, self.zoom)
            item = QGraphicsRectItem(QRectF(r.x0, r.y0, r.width, r.height))
            item.setPen(QPen(QColor("#1e88e5"), 1, Qt.DashLine))
            item.setBrush(QBrush(QColor(30, 136, 229, 50)))
            item.setZValue(40)
            self.view.scene().addItem(item)
            self._sel_items.append(item)
        self._toast(tr("تم التعرف على النص ونسخه ({n} حرف) — الصقه بـ Ctrl+V", n=len(text)))

    def _toast(self, msg: str):
        """Show a message near the mouse (and in the status bar) so it is not missed."""
        from PySide6.QtGui import QCursor
        from PySide6.QtWidgets import QToolTip
        self.status.emit(msg)
        QToolTip.showText(QCursor.pos(), msg, self.view, self.view.rect(), 4000)

    def copy_text(self):
        img = self._selected_image_obj()
        if img is not None:
            self.copy_image(img)
            return
        sel = self._selected_text_obj()
        if sel is not None:
            QApplication.clipboard().setText(sel.text)
            self.status.emit(tr("تم نسخ النص"))
        elif getattr(self, "_sel_text", ""):
            QApplication.clipboard().setText(self._sel_text)
            self.status.emit(tr("تم نسخ النص"))
        else:
            self.status.emit(tr("اختر أداة «تحديد ونسخ نص» واسحب فوق النص لنسخه"))

    def copy_page_text(self):
        if not self.doc:
            return
        text = _clean_text(self.doc[self.page_no].get_text("text"))
        if not text:
            self._sel_items = getattr(self, "_sel_items", [])
            self._ocr_copy(None)
            return
        QApplication.clipboard().setText(text)
        self.status.emit(tr("تم نسخ النص ({n} حرف) — الصقه في أي مكان بـ Ctrl+V", n=len(text)) if text
                         else tr("لا يوجد نص قابل للنسخ هنا (قد تكون الصفحة صورة ممسوحة)"))

    def _view_center_pdf(self) -> fitz.Point:
        c = self.view.mapToScene(self.view.viewport().rect().center())
        return self._to_pdf_point(c)

    def paste(self):
        if not self.doc:
            return
        md = QApplication.clipboard().mimeData()
        page = self.doc[self.page_no]
        center = self._view_center_pdf()
        if md.hasImage():
            img = QApplication.clipboard().image()
            if img.isNull():
                return
            self.add_image(img, center=center)
            self.status.emit(tr("تم لصق الصورة — اسحبها إلى المكان المطلوب واسحب زواياها لتغيير الحجم"))
        elif md.hasText() and md.text().strip():
            text = md.text().strip()
            pdf_ops_has_ar = pdf_ops._has_arabic(text)
            x = center.x + 100 if pdf_ops_has_ar else center.x - 100
            self.insert_text_at(None, text, anchor_click=fitz.Point(x, center.y))
            self.status.emit(tr("تم لصق النص — اسحبه إلى المكان المطلوب"))

    def share(self):
        from .share_dialog import ShareDialog
        files = []
        if self.doc:
            name = os.path.splitext(os.path.basename(self.path or "document"))[0] or "document"
            d = tempfile.mkdtemp(prefix="bsm_share_")
            out = os.path.join(d, name + ".pdf")
            try:
                doc = self.burned_copy()
                doc.save(out, garbage=3, deflate=True)
                doc.close()
                files.append(out)
            except Exception as e:
                QMessageBox.warning(self, tr("تنبيه"), str(e))
        dlg = ShareDialog(self, files)
        dlg.open_file.connect(self.open_file)
        dlg.exec()

    def _selected_text_obj(self):
        for it in self.view.scene().selectedItems():
            if isinstance(it, TextItem):
                return it.obj
        return None

    def on_click(self, p: QPointF):
        if not self.doc:
            return
        if self.view.tool == "image":
            self.insert_image_dialog(center=self._to_pdf_point(p))
            return
        if self.view.tool == "edit_text":
            self.edit_line_at(p)
        elif self.view.tool == "text":
            if self.doc[self.page_no].rotation:
                pt = self._to_pdf_point(p)
                self.write_text(fitz.Rect(pt.x, pt.y, pt.x + 200, pt.y + 60), anchor_click=pt)
            else:
                self.start_inline(p)
        elif self.view.tool == "picker":
            c = self._sample_color(p)
            sel = self._selected_text_obj()
            if c is not None and sel is not None:
                self._apply_text_color(sel, c)
                return
            if c is not None:
                self.color = c  # also the text / pen colour
                self.cover_color = c
                self.auto_color.setChecked(False)
                self._paint_colors()
                back = getattr(self, "_tool_before_picker", "text")
                self.set_tool(back if back not in ("picker", "browse", "select_text") else "text")
                self.status.emit(tr("تم اختيار اللون") + f" {c.name()}")

    def on_rect(self, r: QRectF):
        if not self.doc:
            return
        tool = self.view.tool
        rect = self._to_pdf_rect(r)
        page = self.doc[self.page_no]
        if tool == "text":
            if self.doc[self.page_no].rotation:
                self.write_text(rect)
            else:
                self.start_inline(r.topLeft() if not is_rtl() else r.topRight())
        elif tool == "select_text":
            self.select_text_in(rect)
        elif tool == "highlight":
            self._snapshot()
            pdf_ops.add_highlight_rect(page, rect, color=(1, 1, 0))
            self._changed()
        elif tool == "rect":
            self._snapshot()
            pdf_ops.add_rect(page, rect, color=self._rgb(), width=self.width_spin.value())
            self._changed()
        elif tool == "cover":
            self._snapshot()
            page.draw_rect(rect, color=None, fill=self._rgb(self.cover_color), overlay=True)
            self._changed()
        elif tool == "picker":
            self.on_click(r.center())
        elif tool == "edit_text":
            self.edit_line_at(r.center())
        elif tool == "mosaic":
            self.hide_area(rect)
        elif tool == "crop":
            self.crop_to(rect)
        elif tool == "image":
            self.insert_image_dialog(box=rect)

    def write_text(self, rect: fitz.Rect, anchor_click=None):
        dlg = TextDialog(self, self.font_family, self.font_size, self.color, self.bold)
        if dlg.exec() != QDialog.Accepted:
            return
        text = dlg.edit.toPlainText().strip()
        if not text:
            return
        self.font_family = dlg.font.currentFont().family()
        self.font_size = dlg.size.value()
        self.bold = dlg.bold.isChecked()
        self.color = dlg.color
        settings.set("editor/font_family", self.font_family)
        settings.set("editor/font_size", self.font_size)
        self._paint_colors()
        self.insert_text_at(rect, text, anchor_click)

    def insert_text_at(self, rect, text, anchor_click=None):
        page = self.doc[self.page_no]
        if anchor_click is not None:
            has_arabic = pdf_ops._has_arabic(text)
            longest = max(len(line) for line in text.split("\n"))
            width = min(page.rect.width - 10, max(60, longest * self.font_size * 0.62 + 20))
            lines = text.count("\n") + 1
            height = lines * self.font_size * 1.6 + 10
            x, y = anchor_click.x, anchor_click.y - self.font_size * 0.8
            if has_arabic:
                rect = fitz.Rect(max(5, x - width), y, x, y + height)
            else:
                rect = fitz.Rect(x, y, min(page.rect.width - 5, x + width), y + height)
        _, used = pdf_ops.resolve_font(self.font_family, text, self.bold)
        if not used:
            self.status.emit(tr("الخط المختار لا يدعم كل الحروف، فاستُخدم خط بديل"))
        if page.rotation:  # rotated pages: write directly into the page
            self._snapshot()
            ok = pdf_ops.insert_text(page, rect, text, fontsize=self.font_size, color=self._rgb(),
                                     bold=self.bold, family=self.font_family)
            if not ok:
                QMessageBox.warning(self, tr("تنبيه"), tr("النص أكبر من المساحة المتاحة، جرّب مربعاً أكبر أو خطاً أصغر."))
            self._changed()
            return
        self._snapshot(doc_changes=False)
        obj = TextObj(self.page_no, tuple(rect), text, self.font_family, self.font_size, self._rgb(), self.bold)
        self._fit_obj(obj)
        self.text_objs.append(obj)
        self.dirty = True
        self.render()
        self.status.emit(tr("يمكنك سحب النص لتحريكه، والنقر عليه مرتين لتعديله"))

    def on_path(self, pts):
        if not self.doc or not pts:
            return
        tool = self.view.tool
        if tool == "ai_erase":
            self.ai_strokes.append(([(p.x() / self.zoom, p.y() / self.zoom) for p in pts],
                                    float(self.brush_size.value())))
            return
        points = [tuple(self._to_pdf_point(p)) for p in pts]
        page = self.doc[self.page_no]
        if tool == "pen" and len(points) < 2:
            return
        self._snapshot()
        if tool == "brush":
            pdf_ops.brush_stroke(page, points, color=self._rgb(self.cover_color), width=self.brush_size.value())
        else:
            pdf_ops.add_ink(page, points, color=self._rgb(), width=self.width_spin.value())
        self._changed()

    # ------------------------------------------------------------ AI object removal
    def _draw_ai_overlay(self):
        for pts, width in self.ai_strokes:
            path = QPainterPath(QPointF(pts[0][0] * self.zoom, pts[0][1] * self.zoom))
            path.lineTo(QPointF(pts[0][0] * self.zoom + 0.01, pts[0][1] * self.zoom + 0.01))
            for x, y in pts[1:]:
                path.lineTo(QPointF(x * self.zoom, y * self.zoom))
            item = QGraphicsPathItem(path)
            c = QColor("#e53935")
            c.setAlpha(120)
            item.setPen(QPen(c, width * self.zoom, Qt.SolidLine, Qt.RoundCap, Qt.RoundJoin))
            self.view.scene().addItem(item)

    def clear_ai_mask(self):
        self.ai_strokes.clear()
        if self.doc:
            self.render()

    def build_ai_job(self):
        """Prepare (job, done) for removing the painted areas of the current page."""
        page = self.doc[self.page_no]
        scale = min(200 / 72, 5000 / max(page.rect.width, page.rect.height))
        pix = page.get_pixmap(matrix=fitz.Matrix(scale, scale), alpha=False)
        from ..core.enhance import pixmap_to_array
        img = pixmap_to_array(pix)
        mask = np.zeros(img.shape[:2], np.uint8)
        for pts, width in self.ai_strokes:
            arr = np.array([[x * scale, y * scale] for x, y in pts], np.int32)
            w = max(1, int(width * scale))
            if len(arr) > 1:
                cv2.polylines(mask, [arr], False, 255, w, lineType=cv2.LINE_AA)
            for pt in (arr[0], arr[-1]):
                cv2.circle(mask, (int(pt[0]), int(pt[1])), w // 2, 255, -1)
        pno = self.page_no

        def job(progress=None):
            out = inpaint.remove_objects(img, mask, use_ai=True)
            changed = np.any(out != img, axis=2)
            ys, xs = np.nonzero(changed)
            if len(ys) == 0:
                return None
            y0, y1 = max(0, ys.min() - 2), min(img.shape[0], ys.max() + 3)
            x0, x1 = max(0, xs.min() - 2), min(img.shape[1], xs.max() + 3)
            ok, buf = cv2.imencode(".png", out[y0:y1, x0:x1])
            return (x0, y0, x1, y1, buf.tobytes())

        def done(res):
            if res is None:
                return
            x0, y0, x1, y1, data = res
            pg = self.doc[pno]
            a = fitz.Point(x0 / scale, y0 / scale) * pg.derotation_matrix
            b = fitz.Point(x1 / scale, y1 / scale) * pg.derotation_matrix
            self._snapshot()
            pdf_ops.insert_patch(pg, fitz.Rect(a, b).normalize(), data)
            self.ai_strokes.clear()
            self._changed()
            self.status.emit(tr("تمت إزالة العنصر. يمكنك التراجع بـ Ctrl+Z"))

        return job, done

    def apply_ai_erase(self):
        if not self.doc or not self.ai_strokes:
            self.status.emit(tr("لوّن فوق العنصر المراد إزالته أولاً"))
            return
        if not inpaint.ai_available() and not getattr(self, "_ai_declined", False):
            r = QMessageBox.question(
                self, tr("إزالة بالذكاء الاصطناعي"),
                tr("لأفضل نتيجة يحتاج البرنامج إلى تنزيل نموذج الذكاء الاصطناعي مرة واحدة (حوالي {n} ميغابايت).\n"
                   "هل تريد تنزيله الآن؟ (اختر «لا» لاستخدام الإزالة العادية)", n=inpaint.MODEL_SIZE_MB))
            if r == QMessageBox.Yes:
                self.download_ai_model(then=self.apply_ai_erase)
                return
            self._ai_declined = True
        job, done = self.build_ai_job()
        run_with_progress(self, tr("جارٍ إزالة العنصر بالذكاء الاصطناعي..."), job, on_done=done)

    # ------------------------------------------------------------ crop
    def crop_to(self, rect: fitz.Rect):
        page = self.doc[self.page_no]
        box = QMessageBox(self)
        box.setWindowTitle(tr("قص"))
        box.setText(tr("قص الصفحة إلى الجزء المحدد؟"))
        this_btn = box.addButton(tr("هذه الصفحة"), QMessageBox.AcceptRole)
        all_btn = box.addButton(tr("كل الصفحات"), QMessageBox.AcceptRole) if len(self.doc) > 1 else None
        box.addButton(tr("إلغاء"), QMessageBox.RejectRole)
        box.exec()
        clicked = box.clickedButton()
        if clicked not in (this_btn, all_btn) or clicked is None:
            return
        pages = range(len(self.doc)) if clicked is all_btn else [self.page_no]
        self._snapshot()
        for pno in pages:
            pg = self.doc[pno]
            # rect is relative to the visible (cropped) page; convert to mediabox coordinates
            off = fitz.Point(pg.cropbox.x0, pg.cropbox.y0) - fitz.Point(pg.mediabox.x0, pg.mediabox.y0)
            new = (fitz.Rect(rect) + (off.x, off.y, off.x, off.y)) & pg.mediabox
            if new.is_empty or new.width < 5 or new.height < 5:
                continue
            pg.set_cropbox(new)
            for obj in self.text_objs:  # keep movable texts where they were
                if obj.page == pno:
                    r = fitz.Rect(obj.rect)
                    obj.rect = tuple(r - (rect.x0, rect.y0, rect.x0, rect.y0))
        self._changed(all_pages=True)
        self.fit_page()
        self.set_tool("browse")
        self.status.emit(tr("تم القص. يمكنك التراجع بـ Ctrl+Z"))

    # ------------------------------------------------------------ page tools
    def rotate_page(self):
        if not self.doc:
            return
        sel = self.selected_pages()
        pages = sel if len(sel) > 1 else [self.page_no]
        self._snapshot()
        for p in pages:
            page = self.doc[p]
            page.set_rotation((page.rotation + 90) % 360)
        if len(pages) > 1:
            self._changed(all_pages=True)
        else:
            self._changed()

    # ------------------------------------------------------------ one workspace: add / reorder pages
    def _pages_reordered(self):
        if not self.doc or self.thumbs.count() != len(self.doc):
            return
        order = [self.thumbs.item(i).data(Qt.UserRole) for i in range(self.thumbs.count())]
        if order == list(range(len(order))) or sorted(order) != list(range(len(order))):
            return
        self._snapshot()
        current = order.index(self.page_no) if self.page_no in order else 0
        self.doc.select(order)
        for obj in self.text_objs:
            if obj.page in order:
                obj.page = order.index(obj.page)
        self.page_no = current
        self._changed(all_pages=True)
        self.status.emit(tr("تم تغيير ترتيب الصفحات"))

    def insert_files(self, paths: list[str], at: int | None = None):
        """Insert PDFs / Word / Excel / images after the current page (or at `at`)."""
        paths = [p for p in paths if p]
        if not paths:
            return
        from .common import run_with_progress
        tmp = os.path.join(tempfile.mkdtemp(prefix="bsm_insert_"), "add.pdf")

        def job(progress=None):
            return pdf_ops.merge_to_pdf(paths, tmp, progress=progress)

        def done(_):
            src = fitz.open("pdf", open(tmp, "rb").read())
            if self.doc is None:
                self.load_doc(src, settings.save_path(os.path.splitext(os.path.basename(paths[0]))[0] + ".pdf"),
                              dirty=True)
                return
            pos = (self.page_no + 1) if at is None else at
            self._snapshot()
            self.doc.insert_pdf(src, start_at=pos)
            n = len(src)
            src.close()
            for obj in self.text_objs:
                if obj.page >= pos:
                    obj.page += n
            self.page_no = pos
            self._changed(all_pages=True)
            self.status.emit(tr("أُضيفت {n} صفحة بعد الصفحة {p}", n=n, p=pos))

        run_with_progress(self, tr("جارٍ إضافة الصفحات..."), job, on_done=done)

    def insert_files_dialog(self):
        paths, _ = QFileDialog.getOpenFileNames(self, tr("إدراج ملفات في هذا الملف"), settings.save_dir(),
                                                tr(OPEN_FILTER_ALL))
        self.insert_files(paths)

    scan_provider = None  # set by the main window: returns scanned image paths

    def scan_into(self):
        """Scan pages and add them right after the current page, without leaving the editor."""
        if self.scan_provider is None:
            return
        while True:
            paths = self.scan_provider()
            if not paths:
                return
            self._insert_images_now(paths)
            box = QMessageBox(self)
            box.setWindowTitle(tr("المسح الضوئي"))
            box.setText(tr("أُضيفت الصفحات الممسوحة إلى الملف. هل تريد مسح صفحة أخرى؟"))
            more = box.addButton(tr("مسح صفحة أخرى"), QMessageBox.AcceptRole)
            box.addButton(tr("انتهيت"), QMessageBox.RejectRole)
            box.exec()
            if box.clickedButton() is not more:
                return

    def _insert_images_now(self, paths):
        tmp = os.path.join(tempfile.mkdtemp(prefix="bsm_scan_"), "scan.pdf")
        pdf_ops.merge_to_pdf(paths, tmp, page_size="A4")
        src = fitz.open("pdf", open(tmp, "rb").read())
        if self.doc is None:
            self.load_doc(src, settings.save_path("scan.pdf"), dirty=True)
            return
        pos = self.page_no + 1
        self._snapshot()
        self.doc.insert_pdf(src, start_at=pos)
        n = len(src)
        for obj in self.text_objs:
            if obj.page >= pos:
                obj.page += n
        self.page_no = pos + n - 1
        self._changed(all_pages=True)
        self.status.emit(tr("أُضيفت {n} صفحة ممسوحة", n=n))

    def selected_pages(self) -> list[int]:
        return sorted(self.thumbs.row(i) for i in self.thumbs.selectedItems())

    def delete_pages(self, pages: list[int]):
        pages = sorted(set(p for p in pages if 0 <= p < len(self.doc)))
        if not pages:
            return
        if len(pages) >= len(self.doc):
            QMessageBox.information(self, tr("حذف"), tr("لا يمكن حذف كل صفحات الملف"))
            return
        self._snapshot()
        self.doc.delete_pages(pages)
        for obj in list(self.text_objs):  # movable text boxes follow their pages
            if obj.page in pages:
                self.text_objs.remove(obj)
            else:
                obj.page -= sum(1 for p in pages if p < obj.page)
        self.page_no = min(self.page_no - sum(1 for p in pages if p < self.page_no), len(self.doc) - 1)
        self.page_no = max(0, self.page_no)
        self._changed(all_pages=True)
        self.status.emit(tr("تم حذف {n} صفحة", n=len(pages)))

    def delete_pages_dialog(self):
        if not self.doc:
            return
        from .doc_tools import DeletePagesDialog
        sel = self.selected_pages()
        dlg = DeletePagesDialog(self, len(self.doc), sel if len(sel) > 1 else [])
        if dlg.exec() == QDialog.Accepted:
            self.delete_pages(dlg.pages())

    def _temp_pdf(self) -> str:
        d = tempfile.mkdtemp(prefix="bsm_conv_")
        out = os.path.join(d, os.path.splitext(os.path.basename(self.path or "document"))[0] + ".pdf")
        doc = self.burned_copy()
        doc.save(out, garbage=3, deflate=True)
        doc.close()
        return out

    def convert_to(self, kind: str):
        if not self.doc:
            return
        from .doc_tools import convert_pdf
        convert_pdf(self, self._temp_pdf(), kind, title=self.path or "document.pdf")

    def summarize(self):
        if not self.doc:
            return
        from .doc_tools import summarize_pdf
        summarize_pdf(self, self.burned_copy(), os.path.basename(self.path or "document.pdf"))

    def delete_page(self):
        if not self.doc:
            return
        sel = self.selected_pages()
        if len(sel) > 1:
            if QMessageBox.question(self, tr("حذف"), tr("حذف الصفحات المحددة ({n})؟", n=len(sel))) == QMessageBox.Yes:
                self.delete_pages(sel)
            return
        if len(self.doc) == 1:
            QMessageBox.information(self, tr("حذف"), tr("لا يمكن حذف الصفحة الوحيدة في الملف"))
            return
        if QMessageBox.question(self, tr("حذف"), tr("حذف الصفحة {n}؟", n=self.page_no + 1)) != QMessageBox.Yes:
            return
        self.delete_pages([self.page_no])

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
        paths, _ = QFileDialog.getOpenFileNames(self, tr("إلحاق ملفات أو صور"), "", tr(OPEN_FILTER_ALL))
        if not paths:
            return
        tmp = os.path.join(tempfile.gettempdir(), "pdf_scan_studio_append.pdf")
        pdf_ops.merge_to_pdf(paths, tmp)
        data = open(tmp, "rb").read()
        if self.doc is None:
            self.load_doc(fitz.open("pdf", data), os.path.splitext(paths[0])[0] + ".pdf", dirty=True)
            return
        self._snapshot()
        src = fitz.open("pdf", data)
        self.doc.insert_pdf(src)
        src.close()
        self._changed(all_pages=True)

    def extract_pages(self):
        if not self.doc:
            return
        text, ok = QInputDialog.getText(self, tr("استخراج صفحات"),
                                        tr("أرقام الصفحات (مثال: 1-3,5) من 1 إلى {n}:", n=len(self.doc)))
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
            QMessageBox.warning(self, tr("خطأ"), tr("صيغة غير صحيحة"))
            return
        if not pages:
            return
        path, _ = QFileDialog.getSaveFileName(self, tr("حفظ الصفحات المستخرجة"), settings.save_path("extract.pdf"), tr(PDF_FILTER))
        if not path:
            return
        out = fitz.open()
        for p in pages:
            out.insert_pdf(self.doc, from_page=p, to_page=p)
        out.save(path)
        out.close()
        self.status.emit(tr("تم حفظ {n} صفحة في {p}", n=len(pages), p=path))
