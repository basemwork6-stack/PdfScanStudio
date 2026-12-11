"""Scanner tab: scan as a document (PDF) or as a photo (image) from any WIA scanner, with saved defaults."""
from __future__ import annotations

import os
import shutil
import tempfile

import cv2
from PySide6.QtCore import Qt, Signal
from PySide6.QtWidgets import (QApplication, QButtonGroup, QCheckBox, QComboBox, QFileDialog, QFormLayout,
                               QGroupBox, QHBoxLayout, QLabel, QMessageBox, QPushButton, QRadioButton,
                               QVBoxLayout, QWidget)

from ..core import enhance, pdf_ops, scanner, settings
from ..core.i18n import tr
from . import theme
from .common import IMAGE_FILTER, PDF_FILTER, FileListWidget, print_files, run_with_progress

DPIS = (100, 150, 200, 300, 400, 600, 1200)


class ScanTab(QWidget):
    open_in_editor = Signal(str)
    status = Signal(str)

    def __init__(self):
        super().__init__()
        self.setObjectName("page")

        prof_box = QGroupBox(tr("نوع المسح"))
        pl = QHBoxLayout(prof_box)
        self.rb_doc = QRadioButton(tr("مستند (يُحفظ PDF)"))
        self.rb_doc.setIcon(theme.icon("mdi6.file-document-outline"))
        self.rb_photo = QRadioButton(tr("صورة (تُحفظ JPG/PNG)"))
        self.rb_photo.setIcon(theme.icon("mdi6.image-outline"))
        grp = QButtonGroup(self)
        grp.addButton(self.rb_doc)
        grp.addButton(self.rb_photo)
        pl.addWidget(self.rb_doc)
        pl.addWidget(self.rb_photo)
        pl.addStretch()

        box = QGroupBox(tr("إعدادات الماسح الضوئي"))
        form = QFormLayout(box)
        row = QHBoxLayout()
        self.devices = QComboBox()
        self.devices.setMinimumWidth(320)
        refresh = QPushButton(theme.icon("mdi6.refresh"), tr("تحديث"))
        refresh.clicked.connect(self.refresh_devices)
        row.addWidget(self.devices, 1)
        row.addWidget(refresh)
        form.addRow(tr("الماسح:"), row)
        self.dpi = QComboBox()
        for d in DPIS:
            self.dpi.addItem(f"{d} DPI", d)
        form.addRow(tr("الدقة:"), self.dpi)
        self.mode = QComboBox()
        for label, key in [(tr("ملوّن"), "color"), (tr("رمادي"), "gray"), (tr("أبيض وأسود"), "bw")]:
            self.mode.addItem(label, key)
        form.addRow(tr("الألوان:"), self.mode)
        self.fmt = QComboBox()
        self.fmt.addItem("JPG", "jpg")
        self.fmt.addItem("PNG", "png")
        self.fmt_lbl = QLabel(tr("صيغة الصورة:"))
        form.addRow(self.fmt_lbl, self.fmt)
        self.feeder = QCheckBox(tr("مسح عدة صفحات من وحدة التغذية (ADF)"))
        self.native_ui = QCheckBox(tr("استخدام نافذة الماسح الأصلية (معاينة وقص)"))
        self.continuous = QCheckBox(tr("مسح متتابع: يسألك عن الصفحة التالية ثم يحفظ كل الصفحات في ملف واحد"))
        self.auto_enh = QCheckBox(tr("تحسين المستند تلقائياً بعد المسح (تبييض الخلفية وتوضيح الكتابة)"))
        form.addRow(self.feeder)
        form.addRow(self.native_ui)
        form.addRow(self.continuous)
        form.addRow(self.auto_enh)
        save_def = QPushButton(theme.icon("mdi6.content-save-cog-outline"), tr("حفظ كإعدادات افتراضية"))
        save_def.clicked.connect(self.save_defaults)
        form.addRow(save_def)

        scan_btn = QPushButton(theme.icon("mdi6.scanner", color="white"), "  " + tr("مسح الآن"))
        scan_btn.setObjectName("primary")
        scan_btn.setMinimumHeight(54)
        scan_btn.clicked.connect(self.do_scan)
        import_btn = QPushButton(theme.icon("mdi6.image-multiple-outline"), tr("استيراد صور"))
        import_btn.clicked.connect(self.import_images)

        self.list = FileListWidget(accept_pdf=False)

        bottom = QHBoxLayout()
        for icon_name, text, slot in [
                ("mdi6.arrow-up", tr("تقديم"), lambda: self.list.move_selected(-1)),
                ("mdi6.arrow-down", tr("تأخير"), lambda: self.list.move_selected(1)),
                ("mdi6.delete-outline", tr("حذف المحدد"), self.list.remove_selected),
                ("mdi6.notification-clear-all", tr("مسح الكل"), self.list.clear)]:
            b = QPushButton(theme.icon(icon_name), text)
            b.clicked.connect(slot)
            bottom.addWidget(b)
        bottom.addStretch()
        for icon_name, text, slot in [
                ("mdi6.image-move", tr("حفظ كصور"), self.save_images),
                ("mdi6.printer-outline", tr("طباعة"), lambda: print_files(self, self.list.files())),
                ("mdi6.pencil-outline", tr("فتح في المحرر"), self.to_editor)]:
            b = QPushButton(theme.icon(icon_name), text)
            b.clicked.connect(slot)
            bottom.addWidget(b)
        save_pdf = QPushButton(theme.icon("mdi6.file-pdf-box", color="white"), tr("حفظ الكل كملف PDF واحد"))
        save_pdf.setObjectName("primary")
        save_pdf.clicked.connect(self.save_pdf)
        bottom.addWidget(save_pdf)

        top = QHBoxLayout()
        left = QVBoxLayout()
        left.addWidget(prof_box)
        left.addWidget(box)
        top.addLayout(left, 1)
        side = QVBoxLayout()
        side.addWidget(scan_btn)
        side.addWidget(import_btn)
        side.addStretch()
        top.addLayout(side)

        lay = QVBoxLayout(self)
        lay.setContentsMargins(12, 12, 12, 12)
        lay.addLayout(top)
        lay.addWidget(QLabel(tr("الصفحات الممسوحة (يمكن ترتيبها بالسحب):")))
        lay.addWidget(self.list, 1)
        lay.addLayout(bottom)
        self._loaded = False

        self.rb_doc.toggled.connect(self._profile_changed)
        self.load_defaults()

    # ---------------------------------------------------------- profiles / defaults
    def profile(self) -> str:
        return "photo" if self.rb_photo.isChecked() else "document"

    def _select(self, combo, value):
        i = combo.findData(value)
        if i >= 0:
            combo.setCurrentIndex(i)

    def _profile_changed(self, *a):
        p = self.profile()
        if p == "photo":
            self._select(self.dpi, settings.get("scan/photo_dpi"))
            self._select(self.mode, settings.get("scan/photo_mode"))
            self._select(self.fmt, settings.get("scan/photo_format"))
        else:
            self._select(self.dpi, settings.get("scan/doc_dpi"))
            self._select(self.mode, settings.get("scan/doc_mode"))
            self.auto_enh.setChecked(settings.get("scan/doc_enhance"))
        self.fmt.setVisible(p == "photo")
        self.fmt_lbl.setVisible(p == "photo")
        self.auto_enh.setVisible(p == "document")

    def load_defaults(self):
        prof = settings.get("scan/profile")
        (self.rb_photo if prof == "photo" else self.rb_doc).setChecked(True)
        self.feeder.setChecked(settings.get("scan/feeder"))
        self.continuous.setChecked(settings.get("scan/continuous"))
        self.native_ui.setChecked(settings.get("scan/native_ui"))
        self._profile_changed()

    def save_defaults(self):
        p = self.profile()
        settings.set("scan/profile", p)
        settings.set("scan/feeder", self.feeder.isChecked())
        settings.set("scan/continuous", self.continuous.isChecked())
        settings.set("scan/native_ui", self.native_ui.isChecked())
        if self.devices.currentData():
            settings.set("scan/device", self.devices.currentData())
        if p == "photo":
            settings.set("scan/photo_dpi", self.dpi.currentData())
            settings.set("scan/photo_mode", self.mode.currentData())
            settings.set("scan/photo_format", self.fmt.currentData())
        else:
            settings.set("scan/doc_dpi", self.dpi.currentData())
            settings.set("scan/doc_mode", self.mode.currentData())
            settings.set("scan/doc_enhance", self.auto_enh.isChecked())
        self.status.emit(tr("تم حفظ إعدادات المسح الافتراضية"))
        QMessageBox.information(self, tr("المسح الضوئي"), tr("تم حفظ الإعدادات، وستُستخدم تلقائياً في كل مرة."))

    # ---------------------------------------------------------- devices
    def showEvent(self, e):
        super().showEvent(e)
        if not self._loaded:
            self._loaded = True
            self.refresh_devices()

    def refresh_devices(self):
        self.devices.clear()
        if not scanner.available():
            self.devices.addItem(tr("المسح الضوئي متاح على ويندوز فقط"), None)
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
            self.devices.addItem(tr("لم يتم العثور على ماسح — سيتم سؤالك عند المسح"), None)
        for dev_id, name in devs:
            self.devices.addItem(name, dev_id)
        self._select(self.devices, settings.get("scan/device"))

    # ---------------------------------------------------------- scanning
    def do_scan(self):
        if not scanner.available():
            QMessageBox.information(self, tr("المسح الضوئي"), tr("المسح الضوئي يعمل على نظام ويندوز فقط."))
            return
        QApplication.setOverrideCursor(Qt.WaitCursor)
        try:
            paths = scanner.scan(self.devices.currentData(), dpi=self.dpi.currentData(),
                                 mode=self.mode.currentData(), use_feeder=self.feeder.isChecked(),
                                 show_ui=self.native_ui.isChecked())
        except scanner.ScannerError as e:
            QApplication.restoreOverrideCursor()
            QMessageBox.warning(self, tr("المسح الضوئي"), str(e))
            return
        QApplication.restoreOverrideCursor()
        if not paths:
            return
        if self.auto_enh.isChecked() and self.profile() == "document":
            opt = enhance.EnhanceOptions(scale=1, use_ai=False, denoise=1, sharpen=1, auto_contrast=False,
                                         document_mode=True, grayscale=self.mode.currentData() != "color")
            for p in paths:
                try:
                    enhance.enhance_image_file(p, p, opt)
                except Exception:
                    pass
        self.list.add_files(paths)
        self.status.emit(tr("تم مسح {n} صفحة", n=len(paths)))
        if self.continuous.isChecked():
            box = QMessageBox(self)
            box.setWindowTitle(tr("المسح الضوئي"))
            box.setText(tr("تم مسح {n} صفحة حتى الآن. ضع الصفحة التالية في الماسح.", n=self.list.count()))
            nxt = box.addButton(tr("مسح الصفحة التالية"), QMessageBox.AcceptRole)
            fin = box.addButton(tr("إنهاء وحفظ في ملف واحد"), QMessageBox.AcceptRole)
            box.addButton(tr("إنهاء بدون حفظ"), QMessageBox.RejectRole)
            box.exec()
            if box.clickedButton() is nxt:
                self.do_scan()
            elif box.clickedButton() is fin:
                if self.profile() == "photo":
                    self.save_images()
                else:
                    self.save_pdf()

    def _save_photo(self, paths):
        ext = "." + (self.fmt.currentData() or "jpg")
        filt = "JPEG (*.jpg)" if ext == ".jpg" else "PNG (*.png)"
        dst, _ = QFileDialog.getSaveFileName(self, tr("حفظ الصورة الممسوحة"), "scan" + ext, filt)
        if not dst:
            self.list.add_files(paths)  # keep them in the list so nothing is lost
            return
        if not dst.lower().endswith(ext):
            dst += ext
        base = os.path.splitext(dst)[0]
        saved = []
        for i, p in enumerate(paths):
            out = dst if len(paths) == 1 else f"{base}_{i + 1:03d}{ext}"
            enhance.write_image(out, enhance.read_image(p), quality=95)
            saved.append(out)
        self.list.add_files(saved)
        self.status.emit(tr("تم حفظ الصورة:") + f" {dst}")

    def import_images(self):
        paths, _ = QFileDialog.getOpenFileNames(self, tr("استيراد صور"), "", IMAGE_FILTER)
        self.list.add_files(paths)

    def _need_pages(self):
        if not self.list.count():
            QMessageBox.information(self, tr("المسح الضوئي"), tr("لا توجد صفحات ممسوحة بعد"))
            return False
        return True

    def save_pdf(self):
        if not self._need_pages():
            return
        dst, _ = QFileDialog.getSaveFileName(self, tr("حفظ PDF"), "scan.pdf", PDF_FILTER)
        if not dst:
            return
        if not dst.lower().endswith(".pdf"):
            dst += ".pdf"
        files = self.list.files()
        dpi = self.dpi.currentData() or 300

        def job(progress=None):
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
            settings.add_recent(dst)
            self.status.emit(tr("تم الحفظ:") + f" {dst}")
            if QMessageBox.question(self, tr("تم"),
                                    tr("تم حفظ ملف PDF ({n} صفحة). هل تريد فتحه في المحرر؟", n=n)) == QMessageBox.Yes:
                self.open_in_editor.emit(dst)

        run_with_progress(self, tr("جارٍ حفظ ملف PDF..."), job, on_done=done)

    def save_images(self):
        if not self._need_pages():
            return
        out = QFileDialog.getExistingDirectory(self, tr("اختر مجلد الحفظ"))
        if not out:
            return
        ext = "." + (self.fmt.currentData() or "jpg") if self.profile() == "photo" else None
        for i, p in enumerate(self.list.files(), 1):
            if ext:
                enhance.write_image(os.path.join(out, f"scan_{i:03d}{ext}"), enhance.read_image(p), quality=95)
            else:
                shutil.copy(p, os.path.join(out, f"scan_{i:03d}{os.path.splitext(p)[1]}"))
        QMessageBox.information(self, tr("تم"), tr("تم حفظ {n} صورة", n=self.list.count()))

    def to_editor(self):
        if not self._need_pages():
            return
        tmp = os.path.join(tempfile.gettempdir(), "pdf_scan_studio_scan.pdf")
        pdf_ops.merge_to_pdf(self.list.files(), tmp, page_size="A4")
        self.open_in_editor.emit(tmp)
