"""Merge / convert images and PDFs into a single PDF; PDF to images; print."""
from __future__ import annotations

import os

from ..core.lazy import cv2
from PySide6.QtCore import Qt, Signal
from PySide6.QtWidgets import (QCheckBox, QComboBox, QFileDialog, QGroupBox, QHBoxLayout, QLabel,
                               QMessageBox, QPushButton, QSpinBox, QVBoxLayout, QWidget, QFormLayout)

from ..core.i18n import tr
from . import theme
from ..core import enhance, pdf_ops, settings
from .common import OPEN_FILTER_ALL, PDF_FILTER, FileListWidget, print_files, run_with_progress

SIZE_CHOICES = [(tr("الحجم الأصلي"), "original"), ("A4", "A4"), ("A3", "A3"), ("Letter", "Letter"), ("Legal", "Legal")]


class MergeTab(QWidget):
    open_in_editor = Signal(str)
    status = Signal(str)

    def __init__(self):
        super().__init__()
        self.setObjectName("page")
        self.list = FileListWidget()
        self.list.changed.connect(self._update_count)

        hint = QLabel(tr("اسحب الصور وملفات PDF وWord وExcel وPowerPoint وأفلتها هنا، ثم رتّبها بالسحب أو بالأزرار، واضغط «إنشاء PDF»."))
        hint.setWordWrap(True)

        btns = QHBoxLayout()
        for icon_name, text, slot in [("mdi6.file-plus-outline", tr("إضافة ملفات"), self.add),
                                      ("mdi6.folder-plus-outline", tr("إضافة مجلد"), self.add_folder),
                                      ("mdi6.arrow-up", tr("تقديم"), lambda: self.list.move_selected(-1)),
                                      ("mdi6.arrow-down", tr("تأخير"), lambda: self.list.move_selected(1)),
                                      ("mdi6.sort-alphabetical-ascending", tr("ترتيب بالاسم"), self.list.sort_by_name),
                                      ("mdi6.delete-outline", tr("حذف المحدد"), self.list.remove_selected),
                                      ("mdi6.notification-clear-all", tr("مسح الكل"), self.clear)]:
            b = QPushButton(theme.icon(icon_name), text)
            b.clicked.connect(slot)
            btns.addWidget(b)
        btns.addStretch()

        opts = QGroupBox(tr("خيارات ملف PDF"))
        form = QFormLayout(opts)
        self.size = QComboBox()
        for label, key in SIZE_CHOICES:
            self.size.addItem(label, key)
        self.size.setCurrentIndex(1)
        self.margin = QSpinBox()
        self.margin.setRange(0, 100)
        self.margin.setSuffix(tr(" نقطة"))
        self.enh = QCheckBox(tr("تحسين وضوح الصور قبل الدمج"))
        self.docmode = QCheckBox(tr("وضع المستندات (تبييض الخلفية وتوضيح الكتابة)"))
        form.addRow(tr("حجم الصفحة:"), self.size)
        form.addRow(tr("الهامش:"), self.margin)
        form.addRow(self.enh)
        form.addRow(self.docmode)

        actions = QHBoxLayout()
        self.count_lbl = QLabel(tr("{n} ملف", n=0))
        make = QPushButton(theme.icon("mdi6.file-pdf-box", color="white"), tr("إنشاء PDF"))
        make.setObjectName("primary")
        make.clicked.connect(self.make_pdf)
        prn = QPushButton(theme.icon("mdi6.printer-outline"), tr("طباعة"))
        prn.clicked.connect(lambda: print_files(self, self.list.files()))
        to_img = QPushButton(theme.icon("mdi6.file-image-outline"), tr("تحويل PDF إلى صور"))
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
        self.count_lbl.setText(tr("{n} ملف", n=self.list.count()))

    def add(self):
        paths, _ = QFileDialog.getOpenFileNames(self, tr("إضافة صور أو ملفات PDF"), "", OPEN_FILTER_ALL)
        self.list.add_files(paths)

    def add_folder(self):
        d = QFileDialog.getExistingDirectory(self, tr("اختر مجلداً"), settings.save_dir())
        if d:
            self.list.add_files(sorted(os.path.join(d, f) for f in os.listdir(d)))

    def clear(self):
        self.list.clear()
        self._update_count()

    def make_pdf(self):
        files = self.list.files()
        if not files:
            QMessageBox.information(self, tr("دمج"), tr("أضف صوراً أو ملفات PDF أولاً"))
            return
        default = settings.save_path("merged.pdf")
        dst, _ = QFileDialog.getSaveFileName(self, tr("حفظ ملف PDF"), default, PDF_FILTER)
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
            self.status.emit(tr("تم إنشاء {p} ({n} صفحة)", p=dst, n=n))
            r = QMessageBox.question(self, tr("تم"), tr("تم إنشاء الملف بنجاح ({n} صفحة).\nهل تريد فتحه في المحرر؟", n=n))
            if r == QMessageBox.Yes:
                self.open_in_editor.emit(dst)

        run_with_progress(self, tr("جارٍ إنشاء ملف PDF..."), pdf_ops.merge_to_pdf, files, dst,
                          page_size=self.size.currentData(), margin=self.margin.value(),
                          image_bytes_hook=hook, on_done=done)

    def pdf_to_images(self):
        src, _ = QFileDialog.getOpenFileName(self, tr("اختر ملف PDF"), "", PDF_FILTER)
        if not src:
            return
        out = QFileDialog.getExistingDirectory(self, tr("اختر مجلد حفظ الصور"), settings.save_dir())
        if not out:
            return

        def job(progress=None):
            return pdf_ops.pdf_to_images(src, out, dpi=200)

        run_with_progress(self, tr("جارٍ تحويل الصفحات إلى صور..."), job,
                          on_done=lambda paths: QMessageBox.information(self, tr("تم"), tr("تم حفظ {n} صورة في:\n{p}", n=len(paths), p=out)))
