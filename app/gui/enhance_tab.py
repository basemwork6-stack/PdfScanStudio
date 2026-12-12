"""Enhance tab: upscale / sharpen / clean images and PDFs with before/after preview."""
from __future__ import annotations

import os

import pymupdf as fitz  # PyMuPDF
from PySide6.QtCore import Qt, Signal
from PySide6.QtGui import QPixmap
from PySide6.QtWidgets import (QCheckBox, QComboBox, QFileDialog, QFormLayout, QGroupBox, QHBoxLayout,
                               QLabel, QMessageBox, QPushButton, QScrollArea, QVBoxLayout, QWidget)

from ..core.i18n import tr
from . import theme
from ..core import enhance, settings
from ..core.pdf_ops import is_image
from .common import OPEN_FILTER_ALL, FileListWidget, bgr_to_qimage, run_with_progress


class EnhanceTab(QWidget):
    status = Signal(str)

    def __init__(self):
        super().__init__()
        self.setObjectName("page")
        self.list = FileListWidget()
        self.list.setMaximumHeight(200)
        self.list.currentItemChanged.connect(lambda *a: self.preview())

        add = QPushButton(theme.icon("mdi6.file-plus-outline"), tr("إضافة صور / PDF"))
        add.clicked.connect(self.add)
        rem = QPushButton(theme.icon("mdi6.delete-outline"), tr("حذف المحدد"))
        rem.clicked.connect(self.list.remove_selected)

        box = QGroupBox(tr("إعدادات التحسين"))
        form = QFormLayout(box)
        self.scale = QComboBox()
        for label, v in [(tr("بدون تكبير"), 1), (tr("تكبير ×2"), 2), (tr("تكبير ×3"), 3), (tr("تكبير ×4"), 4)]:
            self.scale.addItem(label, v)
        self.scale.setCurrentIndex(1)
        self.ai = QCheckBox(tr("استخدام الذكاء الاصطناعي للتكبير (FSRCNN)"))
        self.ai.setChecked(enhance.ai_available())
        self.ai.setEnabled(enhance.ai_available())
        self.denoise = QComboBox()
        for label, v in [(tr("بدون"), 0), (tr("خفيف"), 1), (tr("قوي"), 2)]:
            self.denoise.addItem(label, v)
        self.denoise.setCurrentIndex(1)
        self.sharpen = QComboBox()
        for label, v in [(tr("بدون"), 0), (tr("خفيف"), 1), (tr("قوي"), 2)]:
            self.sharpen.addItem(label, v)
        self.sharpen.setCurrentIndex(1)
        self.contrast = QCheckBox(tr("تحسين التباين والإضاءة تلقائياً"))
        self.contrast.setChecked(True)
        self.docmode = QCheckBox(tr("وضع المستندات (خلفية بيضاء وكتابة واضحة)"))
        self.gray = QCheckBox(tr("تحويل إلى رمادي"))
        self.pdf_dpi = QComboBox()
        for d in (150, 200, 300):
            self.pdf_dpi.addItem(f"{d} DPI", d)
        self.pdf_dpi.setCurrentIndex(1)
        form.addRow(tr("التكبير:"), self.scale)
        form.addRow(self.ai)
        form.addRow(tr("إزالة التشويش:"), self.denoise)
        form.addRow(tr("زيادة الحدة:"), self.sharpen)
        form.addRow(self.contrast)
        form.addRow(self.docmode)
        form.addRow(self.gray)
        form.addRow(tr("دقة قراءة صفحات PDF:"), self.pdf_dpi)
        for w in (self.scale, self.denoise, self.sharpen, self.pdf_dpi):
            w.currentIndexChanged.connect(lambda *a: self.preview())
        for w in (self.ai, self.contrast, self.docmode, self.gray):
            w.toggled.connect(lambda *a: self.preview())

        prev_btn = QPushButton(theme.icon("mdi6.eye-outline"), tr("معاينة"))
        prev_btn.clicked.connect(self.preview)
        go = QPushButton(theme.icon("mdi6.creation", color="white"), tr("تحسين وحفظ"))
        go.setObjectName("primary")
        go.clicked.connect(self.run)

        self.before = QLabel(tr("قبل"))
        self.after = QLabel(tr("بعد"))
        previews = QHBoxLayout()
        for title, lbl in ((tr("الأصل"), self.before), (tr("بعد التحسين"), self.after)):
            g = QGroupBox(title)
            sa = QScrollArea()
            sa.setWidgetResizable(True)
            lbl.setAlignment(Qt.AlignCenter)
            sa.setWidget(lbl)
            gl = QVBoxLayout(g)
            gl.addWidget(sa)
            previews.addWidget(g)

        left = QVBoxLayout()
        row = QHBoxLayout()
        row.addWidget(add)
        row.addWidget(rem)
        left.addLayout(row)
        left.addWidget(self.list)
        left.addWidget(box)
        row2 = QHBoxLayout()
        row2.addWidget(prev_btn)
        row2.addWidget(go)
        left.addLayout(row2)
        left.addStretch()

        lay = QHBoxLayout(self)
        lw = QWidget()
        lw.setLayout(left)
        lw.setMaximumWidth(460)
        lay.addWidget(lw)
        lay.addLayout(previews, 1)

    def options(self) -> enhance.EnhanceOptions:
        return enhance.EnhanceOptions(scale=self.scale.currentData(), use_ai=self.ai.isChecked(),
                                      denoise=self.denoise.currentData(), sharpen=self.sharpen.currentData(),
                                      auto_contrast=self.contrast.isChecked(), document_mode=self.docmode.isChecked(),
                                      grayscale=self.gray.isChecked())

    def add(self):
        paths, _ = QFileDialog.getOpenFileNames(self, tr("اختر ملفات"), "", OPEN_FILTER_ALL)
        self.list.add_files(paths)
        if paths and self.list.currentRow() < 0:
            self.list.setCurrentRow(0)

    def _sample(self, path):
        """A crop of the file (first page) used for a fast preview."""
        if is_image(path):
            img = enhance.read_image(path)
        else:
            doc = fitz.open(path)
            img = enhance.pixmap_to_array(doc[0].get_pixmap(dpi=self.pdf_dpi.currentData(), alpha=False))
            doc.close()
        if img.ndim == 2:
            import cv2
            img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
        h, w = img.shape[:2]
        ch, cw = min(h, 400), min(w, 400)
        y, x = (h - ch) // 2, (w - cw) // 2
        return img[y:y + ch, x:x + cw, :3].copy()

    def preview(self):
        item = self.list.currentItem() or (self.list.item(0) if self.list.count() else None)
        if item is None:
            return
        try:
            crop = self._sample(item.data(Qt.UserRole))
            out = enhance.enhance_array(crop, self.options())
        except Exception as e:
            self.status.emit(tr("تعذرت المعاينة:") + f" {e}")
            return
        s = self.options().scale
        b = QPixmap.fromImage(bgr_to_qimage(crop))
        # show the original at the same display size as the result for a fair comparison
        self.before.setPixmap(b.scaled(b.width() * s, b.height() * s, Qt.KeepAspectRatio, Qt.FastTransformation))
        self.after.setPixmap(QPixmap.fromImage(bgr_to_qimage(out)))
        self.status.emit(tr("معاينة لجزء من وسط الصورة/الصفحة الأولى"))

    def run(self):
        files = self.list.files()
        if not files:
            QMessageBox.information(self, tr("تحسين"), tr("أضف ملفاً أولاً"))
            return
        opt = self.options()
        dpi = self.pdf_dpi.currentData()
        if len(files) == 1:
            src = files[0]
            base, ext = os.path.splitext(src)
            if ext.lower() not in (".pdf",) and ext.lower() not in (".png", ".jpg", ".jpeg", ".bmp", ".tif", ".tiff", ".webp"):
                ext = ".png"
            dst, _ = QFileDialog.getSaveFileName(self, tr("حفظ الملف المحسّن"), settings.save_path(f"{os.path.basename(base)}_HQ{ext}"))
            if not dst:
                return
            targets = [(src, dst)]
        else:
            out = QFileDialog.getExistingDirectory(self, tr("اختر مجلد حفظ الملفات المحسّنة"), settings.save_dir())
            if not out:
                return
            targets = []
            for src in files:
                name, ext = os.path.splitext(os.path.basename(src))
                if ext.lower() in (".gif", ".jfif"):
                    ext = ".png"
                targets.append((src, os.path.join(out, f"{name}_HQ{ext}")))

        def job(progress=None):
            for i, (src, dst) in enumerate(targets):
                if src.lower().endswith(".pdf"):
                    enhance.enhance_pdf(src, dst, opt, dpi=dpi)
                else:
                    enhance.enhance_image_file(src, dst, opt)
                if progress:
                    progress(i + 1, len(targets))
            return targets

        def done(t):
            msg = "\n".join(d for _, d in t[:10])
            QMessageBox.information(self, tr("تم"), tr("تم حفظ الملفات المحسّنة:") + f"\n{msg}")
            self.status.emit(tr("اكتمل التحسين"))

        run_with_progress(self, tr("جارٍ تحسين الجودة... قد يستغرق ذلك بعض الوقت"), job, on_done=done)
