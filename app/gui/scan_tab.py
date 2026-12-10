"""Scanner tab: scan pages from any WIA scanner, then save as PDF/images, print or edit."""
from __future__ import annotations

import os
import shutil

import cv2
from PySide6.QtCore import Qt, Signal
from PySide6.QtWidgets import (QApplication, QCheckBox, QComboBox, QFileDialog, QFormLayout, QGroupBox,
                               QHBoxLayout, QLabel, QMessageBox, QPushButton, QVBoxLayout, QWidget)

from ..core import enhance, pdf_ops, scanner
from .common import IMAGE_FILTER, PDF_FILTER, FileListWidget, print_files, run_with_progress


class ScanTab(QWidget):
    open_in_editor = Signal(str)
    status = Signal(str)

    def __init__(self):
        super().__init__()
        box = QGroupBox("إعدادات الماسح الضوئي")
        form = QFormLayout(box)
        row = QHBoxLayout()
        self.devices = QComboBox()
        self.devices.setMinimumWidth(320)
        refresh = QPushButton("🔄 تحديث")
        refresh.clicked.connect(self.refresh_devices)
        row.addWidget(self.devices, 1)
        row.addWidget(refresh)
        form.addRow("الماسح:", row)
        self.dpi = QComboBox()
        for d in (150, 200, 300, 400, 600, 1200):
            self.dpi.addItem(f"{d} DPI", d)
        self.dpi.setCurrentIndex(2)
        form.addRow("الدقة:", self.dpi)
        self.mode = QComboBox()
        for label, key in [("ملوّن", "color"), ("رمادي", "gray"), ("أبيض وأسود", "bw")]:
            self.mode.addItem(label, key)
        form.addRow("الألوان:", self.mode)
        self.feeder = QCheckBox("مسح عدة صفحات من وحدة التغذية (ADF)")
        self.native_ui = QCheckBox("استخدام نافذة الماسح الأصلية (معاينة وقص)")
        self.auto_enh = QCheckBox("تحسين المستند تلقائياً بعد المسح (تبييض الخلفية وتوضيح الكتابة)")
        form.addRow(self.feeder)
        form.addRow(self.native_ui)
        form.addRow(self.auto_enh)

        scan_btn = QPushButton("📠 مسح صفحة")
        scan_btn.setObjectName("primary")
        scan_btn.setMinimumHeight(40)
        scan_btn.clicked.connect(self.do_scan)
        import_btn = QPushButton("استيراد صور")
        import_btn.clicked.connect(self.import_images)

        self.list = FileListWidget(accept_pdf=False)

        bottom = QHBoxLayout()
        for text, slot in [("⬆", lambda: self.list.move_selected(-1)), ("⬇", lambda: self.list.move_selected(1)),
                           ("✖ حذف المحدد", self.list.remove_selected), ("مسح الكل", self.list.clear)]:
            b = QPushButton(text)
            b.clicked.connect(slot)
            bottom.addWidget(b)
        bottom.addStretch()
        for text, slot in [("🖼 حفظ كصور", self.save_images), ("🖨 طباعة", lambda: print_files(self, self.list.files())),
                           ("✎ فتح في المحرر", self.to_editor), ("💾 حفظ PDF", self.save_pdf)]:
            b = QPushButton(text)
            b.clicked.connect(slot)
            bottom.addWidget(b)

        top = QHBoxLayout()
        top.addWidget(box, 1)
        side = QVBoxLayout()
        side.addWidget(scan_btn)
        side.addWidget(import_btn)
        side.addStretch()
        top.addLayout(side)

        lay = QVBoxLayout(self)
        lay.addLayout(top)
        lay.addWidget(QLabel("الصفحات الممسوحة (يمكن ترتيبها بالسحب):"))
        lay.addWidget(self.list, 1)
        lay.addLayout(bottom)
        self._loaded = False

    def showEvent(self, e):
        super().showEvent(e)
        if not self._loaded:
            self._loaded = True
            self.refresh_devices()

    def refresh_devices(self):
        self.devices.clear()
        if not scanner.available():
            self.devices.addItem("المسح الضوئي متاح على ويندوز فقط", None)
            return
        try:
            QApplication.setOverrideCursor(Qt.WaitCursor)
            devs = scanner.list_scanners()
        except scanner.ScannerError as e:
            devs = []
            self.status.emit(str(e))
        finally:
            QApplication.restoreOverrideCursor()
        if not devs:
            self.devices.addItem("لم يتم العثور على ماسح — سيتم سؤالك عند المسح", None)
        for dev_id, name in devs:
            self.devices.addItem(name, dev_id)

    def do_scan(self):
        if not scanner.available():
            QMessageBox.information(self, "المسح الضوئي", "المسح الضوئي يعمل على نظام ويندوز فقط.")
            return
        QApplication.setOverrideCursor(Qt.WaitCursor)
        try:
            paths = scanner.scan(self.devices.currentData(), dpi=self.dpi.currentData(),
                                 mode=self.mode.currentData(), use_feeder=self.feeder.isChecked(),
                                 show_ui=self.native_ui.isChecked())
        except scanner.ScannerError as e:
            QApplication.restoreOverrideCursor()
            QMessageBox.warning(self, "المسح الضوئي", str(e))
            return
        QApplication.restoreOverrideCursor()
        if self.auto_enh.isChecked():
            opt = enhance.EnhanceOptions(scale=1, use_ai=False, denoise=1, sharpen=1, auto_contrast=False,
                                         document_mode=True, grayscale=self.mode.currentData() != "color")
            for p in paths:
                try:
                    enhance.enhance_image_file(p, p, opt)
                except Exception:
                    pass
        self.list.add_files(paths)
        self.status.emit(f"تم مسح {len(paths)} صفحة")

    def import_images(self):
        paths, _ = QFileDialog.getOpenFileNames(self, "استيراد صور", "", IMAGE_FILTER)
        self.list.add_files(paths)

    def _need_pages(self):
        if not self.list.count():
            QMessageBox.information(self, "المسح الضوئي", "لا توجد صفحات ممسوحة بعد")
            return False
        return True

    def save_pdf(self):
        if not self._need_pages():
            return
        dst, _ = QFileDialog.getSaveFileName(self, "حفظ PDF", "scan.pdf", PDF_FILTER)
        if not dst:
            return
        if not dst.lower().endswith(".pdf"):
            dst += ".pdf"
        files = self.list.files()
        dpi = self.dpi.currentData() or 300

        def job(progress=None):
            # scanned images: keep true paper size based on the scan resolution, JPEG-compress for small files
            import pymupdf as fitz
            out = fitz.open()
            for i, p in enumerate(files):
                img = enhance.read_image(p)
                if img.ndim == 3 and img.shape[2] == 4:
                    img = cv2.cvtColor(img, cv2.COLOR_BGRA2BGR)
                ok, buf = cv2.imencode(".jpg", img, [cv2.IMWRITE_JPEG_QUALITY, 90])
                h, w = img.shape[:2]
                page = out.new_page(width=w * 72 / dpi, height=h * 72 / dpi)
                page.insert_image(page.rect, stream=buf.tobytes())
                if progress:
                    progress(i + 1, len(files))
            out.save(dst, garbage=3, deflate=True)
            return len(files)

        def done(n):
            self.status.emit(f"تم حفظ {dst}")
            QMessageBox.information(self, "تم", f"تم حفظ ملف PDF ({n} صفحة)")

        run_with_progress(self, "جارٍ حفظ ملف PDF...", job, on_done=done)

    def save_images(self):
        if not self._need_pages():
            return
        out = QFileDialog.getExistingDirectory(self, "اختر مجلد الحفظ")
        if not out:
            return
        for i, p in enumerate(self.list.files(), 1):
            shutil.copy(p, os.path.join(out, f"scan_{i:03d}{os.path.splitext(p)[1]}"))
        QMessageBox.information(self, "تم", f"تم حفظ {self.list.count()} صورة")

    def to_editor(self):
        if not self._need_pages():
            return
        import tempfile
        tmp = os.path.join(tempfile.gettempdir(), "pdf_scan_studio_scan.pdf")
        pdf_ops.merge_to_pdf(self.list.files(), tmp, page_size="A4")
        self.open_in_editor.emit(tmp)
