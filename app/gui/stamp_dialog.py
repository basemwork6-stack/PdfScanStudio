"""Makes a stamp (approved, paid, the name of an office around a circle...) as a picture to place on the page."""
from __future__ import annotations

import datetime
import math

from PySide6.QtCore import QPointF, QRectF, Qt
from PySide6.QtGui import QColor, QFont, QFontMetricsF, QImage, QPainter, QPainterPath, QPen, QPixmap
from PySide6.QtWidgets import (QButtonGroup, QCheckBox, QDialog, QDialogButtonBox, QFormLayout, QGridLayout, QHBoxLayout,
                               QLabel, QLineEdit, QPushButton, QRadioButton, QVBoxLayout)

from ..core import settings
from ..core.i18n import is_rtl, tr
from . import theme

WORDS = ["معتمد", "مدفوع", "تم الاستلام", "عاجل", "سري", "نسخة", "مسودة", "مرفوض"]
COLORS = ["#c62828", "#1a3f9c", "#1b7a3d", "#222222"]


def draw_stamp(text: str, ring: str, shape: str, color: str, date: bool) -> QImage:
    """shape: box, circle or plain."""
    ink = QColor(color)
    today = datetime.date.today().strftime("%Y/%m/%d") if date else ""
    font = QFont("Cairo")
    font.setBold(True)
    small = QFont("Cairo")
    if shape == "circle":
        side = 640
        img = QImage(side, side, QImage.Format_ARGB32)
        img.fill(Qt.transparent)
        p = QPainter(img)
        p.setRenderHints(QPainter.Antialiasing | QPainter.TextAntialiasing)
        p.setPen(QPen(ink, 14))
        p.drawEllipse(QRectF(12, 12, side - 24, side - 24))
        inner = 130 if ring else 40
        p.setPen(QPen(ink, 6))
        p.drawEllipse(QRectF(inner, inner, side - 2 * inner, side - 2 * inner))
        room = (side - 2 * inner) * 0.8
        size = 130
        while size > 20:
            font.setPixelSize(size)
            if QFontMetricsF(font).horizontalAdvance(text) <= room:
                break
            size -= 4
        p.setFont(font)
        p.drawText(QRectF(inner, side / 2 - 110 - (30 if today else 0), side - 2 * inner, 220), Qt.AlignCenter, text)
        if today:
            small.setPixelSize(44)
            p.setFont(small)
            p.drawText(QRectF(inner, side / 2 + 50, side - 2 * inner, 70), Qt.AlignCenter, today)
        if ring:
            _around(p, ring, side / 2, (side / 2 - 12 + side / 2 - inner) / 2, ink)
    else:
        font.setPixelSize(150)
        small.setPixelSize(56)
        w = max(QFontMetricsF(font).horizontalAdvance(text), QFontMetricsF(small).horizontalAdvance(today)) + 140
        h = 270 + (80 if today else 0)
        img = QImage(int(w), int(h), QImage.Format_ARGB32)
        img.fill(Qt.transparent)
        p = QPainter(img)
        p.setRenderHints(QPainter.Antialiasing | QPainter.TextAntialiasing)
        if shape == "box":
            p.setPen(QPen(ink, 14))
            p.drawRoundedRect(QRectF(10, 10, w - 20, h - 20), 30, 30)
            p.setPen(QPen(ink, 5))
            p.drawRoundedRect(QRectF(28, 28, w - 56, h - 56), 20, 20)
        p.setPen(ink)
        p.setFont(font)
        p.drawText(QRectF(0, 20, w, 230), Qt.AlignCenter, text)
        if today:
            p.setFont(small)
            p.drawText(QRectF(0, h - 120, w, 80), Qt.AlignCenter, today)
    p.end()
    return img


def _around(p: QPainter, text: str, middle: float, radius: float, ink: QColor):
    """Writes [text] along the upper part of a circle. The outline of the whole line is bent, so Arabic letters stay joined."""
    font = QFont("Cairo")
    font.setBold(True)
    size = 64
    while True:
        font.setPixelSize(size)
        m = QFontMetricsF(font)
        width = m.horizontalAdvance(text)
        if width <= radius * 4.6 or size <= 22:
            break
        size -= 2
    path = QPainterPath()
    path.addText(QPointF(0, 0), font, text)
    box = path.boundingRect()
    lift = m.capHeight() / 2

    def bend(x, y):
        a = (x - box.center().x()) / radius - math.pi / 2
        r = radius - lift - y
        return QPointF(middle + r * math.cos(a), middle + r * math.sin(a))

    out = QPainterPath()
    i = 0
    while i < path.elementCount():
        e = path.elementAt(i)
        if e.type == QPainterPath.ElementType.MoveToElement:
            out.moveTo(bend(e.x, e.y))
        elif e.type == QPainterPath.ElementType.LineToElement:
            a = path.elementAt(i - 1)
            for k in range(1, 5):   # straight parts are bent in short steps
                out.lineTo(bend(a.x + (e.x - a.x) * k / 4, a.y + (e.y - a.y) * k / 4))
        else:
            out.cubicTo(*(bend(q.x, q.y) for q in (e, path.elementAt(i + 1), path.elementAt(i + 2))))
            i += 2
        i += 1
    out.setFillRule(Qt.WindingFill)
    p.fillPath(out, ink)


class StampDialog(QDialog):
    def __init__(self, parent=None):
        super().__init__(parent)
        self.setWindowTitle(tr("ختم"))
        self.setLayoutDirection(Qt.RightToLeft if is_rtl() else Qt.LeftToRight)
        lay = QVBoxLayout(self)
        self.preview = QLabel()
        self.preview.setFixedHeight(190)
        self.preview.setAlignment(Qt.AlignCenter)
        self.preview.setStyleSheet("background: white; border-radius: 8px;")
        lay.addWidget(self.preview)
        words = QGridLayout()
        for i, w in enumerate(WORDS):
            b = QPushButton(tr(w))
            b.clicked.connect(lambda _=False, t=tr(w): self.text.setText(t))
            words.addWidget(b, i // 4, i % 4)
        lay.addLayout(words)
        form = QFormLayout()
        self.text = QLineEdit(settings.get("stamp/text") or tr(WORDS[0]))
        self.ring = QLineEdit(settings.get("stamp/ring") or "")
        form.addRow(tr("نص الختم"), self.text)
        form.addRow(tr("النص حول الدائرة (اسم الجهة)"), self.ring)
        lay.addLayout(form)
        row = QHBoxLayout()
        self.shapes = QButtonGroup(self)
        self._shape_keys = ["box", "circle", "plain"]
        for i, label in enumerate(("مستطيل", "دائرة", "بلا إطار")):
            b = QRadioButton(tr(label))
            self.shapes.addButton(b, i)
            row.addWidget(b)
        shape = settings.get("stamp/shape")
        self.shapes.button(self._shape_keys.index(shape) if shape in self._shape_keys else 0).setChecked(True)
        self.date = QCheckBox(tr("إظهار تاريخ اليوم"))
        row.addWidget(self.date)
        lay.addLayout(row)
        row = QHBoxLayout()
        self.colors = QButtonGroup(self)
        for i, c in enumerate(COLORS):
            b = QPushButton()
            b.setCheckable(True)
            b.setFixedSize(44, 30)
            b.setStyleSheet(f"QPushButton {{ background: {c}; border: 3px solid transparent; border-radius: 6px; }}"
                            f"QPushButton:checked {{ border-color: {theme.colors()['text']}; }}")
            self.colors.addButton(b, i)
            row.addWidget(b)
        row.addStretch()
        color = settings.get("stamp/color")
        self.colors.button(COLORS.index(color) if color in COLORS else 0).setChecked(True)
        lay.addLayout(row)
        box = QDialogButtonBox(QDialogButtonBox.Ok | QDialogButtonBox.Cancel)
        box.button(QDialogButtonBox.Ok).setText(tr("إضافة إلى الصفحة"))
        box.button(QDialogButtonBox.Cancel).setText(tr("إلغاء"))
        box.accepted.connect(self._done)
        box.rejected.connect(self.reject)
        lay.addWidget(box)
        for s in (self.text.textChanged, self.ring.textChanged, self.shapes.idToggled, self.colors.idToggled, self.date.toggled):
            s.connect(self._show)
        self._show()

    def image(self) -> QImage:
        shape = self._shape_keys[self.shapes.checkedId()]
        return draw_stamp(self.text.text().strip(), self.ring.text().strip(), shape, COLORS[self.colors.checkedId()],
                          self.date.isChecked())

    def _show(self, *a):
        self.ring.setEnabled(self.shapes.checkedId() == 1)
        self.preview.setPixmap(QPixmap.fromImage(self.image()).scaled(420, 180, Qt.KeepAspectRatio, Qt.SmoothTransformation))

    def _done(self):
        if not self.text.text().strip() and not self.ring.text().strip():
            return
        settings.set("stamp/text", self.text.text().strip())
        settings.set("stamp/ring", self.ring.text().strip())
        settings.set("stamp/shape", self._shape_keys[self.shapes.checkedId()])
        settings.set("stamp/color", COLORS[self.colors.checkedId()])
        self.accept()
