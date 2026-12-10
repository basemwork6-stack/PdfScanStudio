"""Merge / convert images and PDFs into a single PDF; PDF to images; print."""
from __future__ import annotations

import os

import cv2
from PySide6.QtCore import Qt, Signal
from PySide6.QtWidgets import (QCheckBox, QComboBox, QFileDialog, QGroupBox, QHBoxLayout, QLabel,
                               QMessageBox, QPushButton, QSpinBox, QVBoxLayout, QWidget, QFormLayout)

from ..core import enhance, pdf_ops
from .common import OPEN_FILTER_ALL, PDF_FILTER, FileListWidget, print_files, run_with_progress

SIZE_CHOICES = [("الحجم الأصلي", "original"), ("A4", "A4"), ("A3", "A3"), ("Letter", "Letter"), ("Legal", "Legal")]


class MergeTab(QWidget):
    open_in_editor = Signal(str)
    status = Signal(str)

    def __init__(self):
        super().__init__()
        self.list = FileListWidget()
        self.list.changed.connect(self._update_count)

        hint = QLabel("اسحب الصور وملفات PDF وأفلتها هنا، ثم رتّبها بالسحب أو بالأزرار، واضغط «إنشاء PDF».")
        hint.setWordWrap(True)

        btns = QHBoxLayout()
        for text, slot in [("➕ إضافة ملفات", self.add), ("📁 إضافة مجلد", self.add_folder),
                           ("⬆ تقديم", lambda: self.list.move_selected(-1)),
                           ("⬇ تأخير", lambda: self.list.move_selected(1)),
                           ("ترتيب بالاسم", self.list.sort_by_name),
                           ("✖ حذف المحدد", self.list.remove_selected),
                           ("مسح الكل", self.clear)]:
            b = QPushButton(text)
            b.clicked.connect(slot)
            btns.addWidget(b)
        btns.addStretch()

        opts = QGroupBox("خيارات ملف PDF")
        form = QFormLayout(opts)
        self.size = QComboBox()
        for label, key in SIZE_CHOICES:
            self.size.addItem(label, key)
        self.size.setCurrentIndex(1)
        self.margin = QSpinBox()
        self.margin.setRange(0, 100)
        self.margin.setSuffix(" نقطة")
        self.enh = QCheckBox("تحسين وضوح الصور قبل الدمج")
        self.docmode = QCheckBox("وضع المستندات (تبييض الخلفية وتوضيح الكتابة)")
        form.addRow("حجم الصفحة:", self.size)
        form.addRow("الهامش:", self.margin)
        form.addRow(self.enh)
        form.addRow(self.docmode)

        actions = QHBoxLayout()
        self.count_lbl = QLabel("0 ملف")
        make = QPushButton("📄 إنشاء PDF")
        make.setObjectName("primary")
        make.clicked.connect(self.make_pdf)
        prn = QPushButton("🖨 طباعة")
        prn.clicked.connect(lambda: print_files(self, self.list.files()))
        to_img = QPushButton("تحويل PDF إلى صور")
        to_img.clicked.connect(self.pdf_to_images)
        actions.addWidget(self.count_lbl)
        actions.addStretch()
        actions.addWidget(to_img)
        actions.addWidget(prn)
        actions.addWidget(make)

        lay = QVBoxLayout(self)
        lay.addWidget(hint)
        lay.addLayout(btns)
        lay.addWidget(self.list, 1)
        lay.addWidget(opts)
        lay.addLayout(actions)

    def _update_count(self):
        self.count_lbl.setText(f"{self.list.count()} ملف")

    def add(self):
        paths, _ = QFileDialog.getOpenFileNames(self, "إضافة صور أو ملفات PDF", "", OPEN_FILTER_ALL)
        self.list.add_files(paths)

    def add_folder(self):
        d = QFileDialog.getExistingDirectory(self, "اختر مجلداً")
        if d:
            self.list.add_files(sorted(os.path.join(d, f) for f in os.listdir(d)))

    def clear(self):
        self.list.clear()
        self._update_count()

    def make_pdf(self):
        files = self.list.files()
        if not files:
            QMessageBox.information(self, "دمج", "أضف صوراً أو ملفات PDF أولاً")
            return
        default = os.path.join(os.path.dirname(files[0]), "merged.pdf")
        dst, _ = QFileDialog.getSaveFileName(self, "حفظ ملف PDF", default, PDF_FILTER)
        if not dst:
            return
        if not dst.lower().endswith(".pdf"):
            dst += ".pdf"
        hook = None
        if self.enh.isChecked() or self.docmode.isChecked():
            opt = enhance.EnhanceOptions(scale=1, use_ai=False, denoise=1 if self.enh.isChecked() else 0,
                                         sharpen=1, auto_contrast=self.enh.isChecked(),
                                         document_mode=self.docmode.isChecked())

            def hook(path):
                arr = enhance.enhance_array(enhance.read_image(path), opt)
                ok, buf = cv2.imencode(".png", arr)
                return buf.tobytes() if ok else None

        def done(n):
            self.status.emit(f"تم إنشاء {dst} ({n} صفحة)")
            r = QMessageBox.question(self, "تم", f"تم إنشاء الملف بنجاح ({n} صفحة).\nهل تريد فتحه في المحرر؟")
            if r == QMessageBox.Yes:
                self.open_in_editor.emit(dst)

        run_with_progress(self, "جارٍ إنشاء ملف PDF...", pdf_ops.merge_to_pdf, files, dst,
                          page_size=self.size.currentData(), margin=self.margin.value(),
                          image_bytes_hook=hook, on_done=done)

    def pdf_to_images(self):
        src, _ = QFileDialog.getOpenFileName(self, "اختر ملف PDF", "", PDF_FILTER)
        if not src:
            return
        out = QFileDialog.getExistingDirectory(self, "اختر مجلد حفظ الصور", os.path.dirname(src))
        if not out:
            return

        def job(progress=None):
            return pdf_ops.pdf_to_images(src, out, dpi=200)

        run_with_progress(self, "جارٍ تحويل الصفحات إلى صور...", job,
                          on_done=lambda paths: QMessageBox.information(self, "تم", f"تم حفظ {len(paths)} صورة في:\n{out}"))
