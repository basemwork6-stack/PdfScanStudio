"""«صانع صور الهوية»: passport / ID photos at standard sizes, plain background, sheet for printing."""
from __future__ import annotations

import os
import tempfile

from PySide6.QtCore import Qt, QTimer, Signal
from PySide6.QtGui import QPixmap
from PySide6.QtWidgets import (QComboBox, QDialog, QDoubleSpinBox, QFileDialog, QFormLayout, QHBoxLayout, QLabel,
                               QMessageBox, QPushButton, QSlider, QSpinBox, QVBoxLayout, QWidget)

from ..core import enhance, scan_tools, settings
from ..core.i18n import is_rtl, tr
from ..core.lazy import cv2
from . import theme
from .common import IMAGE_FILTER, bgr_to_qimage, print_files

BACKGROUNDS = [("كما هي", None), ("أبيض", (255, 255, 255)), ("أزرق فاتح", (235, 200, 140)),
               ("رمادي فاتح", (225, 225, 225)), ("أحمر (للتأشيرات)", (60, 60, 200))]


class IdPhotoDialog(QDialog):
    add_to_scans = Signal(list)  # paths of new pictures

    def __init__(self, parent=None, image_path: str | None = None):
        super().__init__(parent)
        self.setWindowTitle(tr("صانع صور الهوية"))
        self.setLayoutDirection(Qt.RightToLeft if is_rtl() else Qt.LeftToRight)
        self.src = None
        self.photo = None
        self.sheet = None
        self._bg_cache = {}

        self.size_box = QComboBox()
        for label, w, h in scan_tools.ID_SIZES:
            self.size_box.addItem(f"{tr(label)}", (w, h))
        self.size_box.addItem(tr("مقاس مخصص"), None)
        self.cw = QDoubleSpinBox()
        self.ch = QDoubleSpinBox()
        for sp, v in ((self.cw, 35), (self.ch, 45)):
            sp.setRange(10, 150)
            sp.setSuffix(" mm")
            sp.setValue(v)
        custom = QHBoxLayout()
        custom.addWidget(self.cw)
        custom.addWidget(QLabel("×"))
        custom.addWidget(self.ch)
        self.bg_box = QComboBox()
        for label, col in BACKGROUNDS:
            self.bg_box.addItem(tr(label), col)
        self.bg_box.setCurrentIndex(1)
        self.zoom = QSlider(Qt.Horizontal)
        self.zoom.setRange(70, 140)
        self.zoom.setValue(100)
        self.shift = QSlider(Qt.Horizontal)
        self.shift.setRange(-25, 25)
        self.shift.setValue(0)
        self.paper = QComboBox()
        for label, w, h in scan_tools.PAPERS:
            self.paper.addItem(tr(label), (w, h))
        self.copies = QSpinBox()
        self.copies.setRange(0, 60)
        self.copies.setSpecialValueText(tr("املأ الورقة"))
        self.copies.setValue(0)

        form = QFormLayout()
        form.addRow(tr("المقاس:"), self.size_box)
        form.addRow("", custom)
        form.addRow(tr("الخلفية:"), self.bg_box)
        form.addRow(tr("حجم الوجه:"), self.zoom)
        form.addRow(tr("رفع / إنزال:"), self.shift)
        form.addRow(tr("ورق الطباعة:"), self.paper)
        form.addRow(tr("عدد النسخ:"), self.copies)
        pick = QPushButton(theme.icon("mdi6.image-outline"), tr("اختيار صورة أخرى..."))
        pick.clicked.connect(self.pick_image)
        self.info = QLabel()
        self.info.setWordWrap(True)
        self.info.setObjectName("subtitle")

        left = QVBoxLayout()
        left.addWidget(pick)
        left.addLayout(form)
        left.addWidget(self.info)
        left.addStretch()
        btns = [("mdi6.content-save-outline", "حفظ الصورة", self.save_photo),
                ("mdi6.file-pdf-box", "حفظ ورقة الطباعة", self.save_sheet),
                ("mdi6.printer-outline", "طباعة", self.print_sheet),
                ("mdi6.plus-box-multiple-outline", "إضافة إلى الممسوحات", self.add_scans)]
        for icon_name, text, slot in btns:
            b = QPushButton(theme.icon(icon_name), tr(text))
            b.clicked.connect(slot)
            left.addWidget(b)

        self.photo_lbl = QLabel()
        self.photo_lbl.setAlignment(Qt.AlignCenter)
        self.photo_lbl.setMinimumSize(240, 300)
        self.sheet_lbl = QLabel()
        self.sheet_lbl.setAlignment(Qt.AlignCenter)
        self.sheet_lbl.setMinimumSize(260, 360)
        self.photo_lbl.setStyleSheet("background:#ddd;border-radius:6px")
        self.sheet_lbl.setStyleSheet("background:#ddd;border-radius:6px")
        lay = QHBoxLayout(self)
        lw = QWidget()
        lw.setLayout(left)
        lw.setMaximumWidth(380)
        lay.addWidget(lw)
        lay.addWidget(self.photo_lbl, 1)
        lay.addWidget(self.sheet_lbl, 1)
        self.resize(1100, 620)

        self.timer = QTimer(self)
        self.timer.setSingleShot(True)
        self.timer.setInterval(250)
        self.timer.timeout.connect(self.render)
        for w in (self.size_box, self.bg_box, self.paper):
            w.currentIndexChanged.connect(self._changed)
        for w in (self.zoom, self.shift, self.copies, self.cw, self.ch):
            w.valueChanged.connect(self._changed)
        self._changed()
        if image_path:
            self.load(image_path)

    # -------------------------------------------------------------- logic
    def _changed(self, *a):
        custom = self.size_box.currentData() is None
        self.cw.setEnabled(custom)
        self.ch.setEnabled(custom)
        self.timer.start()

    def pick_image(self):
        p, _ = QFileDialog.getOpenFileName(self, tr("اختر صورة"), "", tr(IMAGE_FILTER))
        if p:
            self.load(p)

    def load(self, path: str):
        try:
            img = enhance.read_image(path)
            if img.ndim == 3 and img.shape[2] == 4:
                img = cv2.cvtColor(img, cv2.COLOR_BGRA2BGR)
            self.src = img
            self._bg_cache.clear()
            face = scan_tools.detect_face(img)
            self.info.setText(tr("تم العثور على الوجه، وضُبطت الصورة تلقائياً حسب مقاييس صور الجواز.") if face else
                              tr("لم يُعثر على وجه بوضوح: استخدم «حجم الوجه» و«رفع / إنزال» لضبط القص."))
            self.render()
        except Exception as e:
            QMessageBox.warning(self, tr("خطأ"), str(e))

    def size_mm(self):
        d = self.size_box.currentData()
        return d if d else (self.cw.value(), self.ch.value())

    def render(self):
        if self.src is None:
            self.photo_lbl.setText(tr("اختر صورة شخصية"))
            return
        w, h = self.size_mm()
        photo = scan_tools.crop_id(self.src, w, h, self.zoom.value() / 100, -self.shift.value() / 100)
        col = self.bg_box.currentData()
        if col is not None:
            key = (w, h, self.zoom.value(), self.shift.value(), col)
            if key not in self._bg_cache:
                try:
                    self._bg_cache[key] = scan_tools.replace_background(photo, col)
                except Exception:
                    self._bg_cache[key] = photo
            photo = self._bg_cache[key]
        self.photo = photo
        pw, ph = self.paper.currentData()
        self.sheet, n = scan_tools.id_sheet(photo, pw, ph, self.copies.value())
        self._show(self.photo_lbl, photo)
        self._show(self.sheet_lbl, self.sheet)
        self.sheet_lbl.setToolTip(tr("{n} نسخة على الورقة", n=n))

    def _show(self, lbl, img):
        pm = QPixmap.fromImage(bgr_to_qimage(img))
        lbl.setPixmap(pm.scaled(lbl.width() - 12, lbl.height() - 12, Qt.KeepAspectRatio, Qt.SmoothTransformation))

    def resizeEvent(self, e):
        super().resizeEvent(e)
        if self.photo is not None:
            self._show(self.photo_lbl, self.photo)
            self._show(self.sheet_lbl, self.sheet)

    def _need(self):
        if self.photo is None:
            QMessageBox.information(self, tr("صانع صور الهوية"), tr("اختر صورة شخصية أولاً"))
            return False
        return True

    def save_photo(self):
        if not self._need():
            return
        dst, _ = QFileDialog.getSaveFileName(self, tr("حفظ الصورة"), settings.save_path("id_photo.jpg"), "JPG (*.jpg);;PNG (*.png)")
        if dst:
            enhance.write_image(dst, self.photo, quality=97)

    def _sheet_pdf(self, dst: str):
        import pymupdf as fitz
        pw, ph = self.paper.currentData()
        doc = fitz.open()
        page = doc.new_page(width=pw / 25.4 * 72, height=ph / 25.4 * 72)
        ok, buf = cv2.imencode(".jpg", self.sheet, [cv2.IMWRITE_JPEG_QUALITY, 95])
        page.insert_image(page.rect, stream=buf.tobytes())
        doc.save(dst)
        doc.close()

    def save_sheet(self):
        if not self._need():
            return
        dst, flt = QFileDialog.getSaveFileName(self, tr("حفظ ورقة الطباعة"), settings.save_path("id_photos.pdf"),
                                               "PDF (*.pdf);;JPG (*.jpg)")
        if not dst:
            return
        if dst.lower().endswith(".jpg") or "JPG" in flt and not dst.lower().endswith(".pdf"):
            enhance.write_image(dst if dst.lower().endswith(".jpg") else dst + ".jpg", self.sheet, quality=95)
        else:
            self._sheet_pdf(dst if dst.lower().endswith(".pdf") else dst + ".pdf")

    def print_sheet(self):
        if not self._need():
            return
        tmp = os.path.join(tempfile.gettempdir(), "bsm_id_photos.pdf")
        self._sheet_pdf(tmp)
        print_files(self, [tmp])

    def add_scans(self):
        if not self._need():
            return
        d = tempfile.mkdtemp(prefix="bsm_id_")
        p1 = os.path.join(d, "id_photo_sheet.png")
        enhance.write_image(p1, self.sheet)
        self.add_to_scans.emit([p1])
        QMessageBox.information(self, tr("تم"), tr("أُضيفت ورقة الصور إلى الصفحات الممسوحة"))
