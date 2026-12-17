"""Crop a picture placed on a page: drag the frame's corners/sides, or drag inside to move it."""
from __future__ import annotations

from PySide6.QtCore import QPointF, QRect, QRectF, Qt
from PySide6.QtGui import QColor, QImage, QPainter, QPainterPath, QPen
from PySide6.QtWidgets import QDialog, QDialogButtonBox, QHBoxLayout, QLabel, QPushButton, QVBoxLayout, QWidget

from ..core.i18n import tr


class _CropArea(QWidget):
    H = 12

    def __init__(self, img: QImage):
        super().__init__()
        self.img = img
        self.sel = QRectF(0, 0, img.width(), img.height())  # in image pixels
        self._drag = None
        self.setMinimumSize(420, 320)
        self.setMouseTracking(True)
        self.setLayoutDirection(Qt.LeftToRight)

    # image <-> widget
    def _frame(self) -> QRectF:
        w, h = self.width() - 2 * self.H, self.height() - 2 * self.H
        s = min(w / max(1, self.img.width()), h / max(1, self.img.height()))
        iw, ih = self.img.width() * s, self.img.height() * s
        return QRectF((self.width() - iw) / 2, (self.height() - ih) / 2, iw, ih)

    def _scale(self):
        return self._frame().width() / max(1, self.img.width())

    def _to_widget(self, r: QRectF) -> QRectF:
        f, s = self._frame(), self._scale()
        return QRectF(f.x() + r.x() * s, f.y() + r.y() * s, r.width() * s, r.height() * s)

    def _handles(self):
        r = self._to_widget(self.sel)
        pts = [r.topLeft(), r.topRight(), r.bottomRight(), r.bottomLeft(),
               QPointF(r.center().x(), r.top()), QPointF(r.right(), r.center().y()),
               QPointF(r.center().x(), r.bottom()), QPointF(r.left(), r.center().y())]
        return [QRectF(p.x() - self.H / 2, p.y() - self.H / 2, self.H, self.H) for p in pts]

    def _hit(self, pos):
        for i, h in enumerate(self._handles()):
            if h.adjusted(-4, -4, 4, 4).contains(pos):
                return i
        return "move" if self._to_widget(self.sel).contains(pos) else None

    def paintEvent(self, e):
        p = QPainter(self)
        p.setRenderHint(QPainter.SmoothPixmapTransform, True)
        p.setRenderHint(QPainter.Antialiasing, True)
        f = self._frame()
        p.drawImage(f, self.img)
        r = self._to_widget(self.sel)
        shade = QPainterPath()
        shade.addRect(f)
        hole = QPainterPath()
        hole.addRect(r)
        p.fillPath(shade.subtracted(hole), QColor(0, 0, 0, 120))
        p.setPen(QPen(QColor("#1e88e5"), 2))
        p.setBrush(Qt.NoBrush)
        p.drawRect(r)
        p.setPen(QPen(QColor(255, 255, 255, 140), 1, Qt.DashLine))
        for i in (1, 2):
            x = r.left() + r.width() * i / 3
            y = r.top() + r.height() * i / 3
            p.drawLine(QPointF(x, r.top()), QPointF(x, r.bottom()))
            p.drawLine(QPointF(r.left(), y), QPointF(r.right(), y))
        p.setPen(QPen(QColor("#1e88e5"), 1.5))
        p.setBrush(QColor("white"))
        for h in self._handles():
            p.drawRect(h)

    def mousePressEvent(self, e):
        hit = self._hit(e.position())
        if hit is None:
            return
        self._drag = (hit, e.position(), QRectF(self.sel))

    def mouseMoveEvent(self, e):
        pos = e.position()
        if self._drag is None:
            hit = self._hit(pos)
            cur = {0: Qt.SizeFDiagCursor, 2: Qt.SizeFDiagCursor, 1: Qt.SizeBDiagCursor, 3: Qt.SizeBDiagCursor,
                   4: Qt.SizeVerCursor, 6: Qt.SizeVerCursor, 5: Qt.SizeHorCursor, 7: Qt.SizeHorCursor,
                   "move": Qt.SizeAllCursor}.get(hit, Qt.ArrowCursor)
            self.setCursor(cur)
            return
        hit, start, r0 = self._drag
        s = self._scale()
        dx, dy = (pos.x() - start.x()) / s, (pos.y() - start.y()) / s
        W, Hh = self.img.width(), self.img.height()
        mn = max(4.0, min(W, Hh) * 0.02)
        x0, y0, x1, y1 = r0.left(), r0.top(), r0.right(), r0.bottom()
        if hit == "move":
            dx = max(-x0, min(W - x1, dx))
            dy = max(-y0, min(Hh - y1, dy))
            x0, x1, y0, y1 = x0 + dx, x1 + dx, y0 + dy, y1 + dy
        else:
            if hit in (0, 3, 7):
                x0 = max(0.0, min(x1 - mn, x0 + dx))
            if hit in (1, 2, 5):
                x1 = min(float(W), max(x0 + mn, x1 + dx))
            if hit in (0, 1, 4):
                y0 = max(0.0, min(y1 - mn, y0 + dy))
            if hit in (2, 3, 6):
                y1 = min(float(Hh), max(y0 + mn, y1 + dy))
        self.sel = QRectF(x0, y0, x1 - x0, y1 - y0)
        self.update()

    def mouseReleaseEvent(self, e):
        self._drag = None

    def reset(self):
        self.sel = QRectF(0, 0, self.img.width(), self.img.height())
        self.update()


class ImageCropDialog(QDialog):
    def __init__(self, parent, img: QImage):
        super().__init__(parent)
        self.setWindowTitle(tr("قص الصورة"))
        self.resize(760, 600)
        self.area = _CropArea(img)
        lay = QVBoxLayout(self)
        lay.addWidget(QLabel(tr("اسحب زوايا الإطار أو أطرافه لتحديد الجزء الذي تريد إبقاءه، واسحب من الداخل لتحريكه.")))
        lay.addWidget(self.area, 1)
        row = QHBoxLayout()
        reset = QPushButton(tr("إعادة"))
        reset.clicked.connect(self.area.reset)
        row.addWidget(reset)
        row.addStretch(1)
        bb = QDialogButtonBox(QDialogButtonBox.Ok | QDialogButtonBox.Cancel)
        bb.button(QDialogButtonBox.Ok).setText(tr("قص"))
        bb.button(QDialogButtonBox.Cancel).setText(tr("إلغاء"))
        bb.accepted.connect(self.accept)
        bb.rejected.connect(self.reject)
        row.addWidget(bb)
        lay.addLayout(row)

    def selection(self) -> QRect:
        """Chosen part in image pixels."""
        return self.area.sel.toAlignedRect().intersected(self.area.img.rect())
