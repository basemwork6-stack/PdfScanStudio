"""Scanner tab: scan as a document (PDF) or as a photo (image) from any WIA scanner, with saved defaults."""
from __future__ import annotations

import os
import shutil
import tempfile

from ..core.lazy import cv2
import numpy as np
from PySide6.QtCore import QRectF, QSize, Qt, Signal
from PySide6.QtGui import QAction, QColor, QKeySequence, QPen, QPixmap, QBrush, QImage
from PySide6.QtWidgets import (QApplication, QButtonGroup, QDialog, QDialogButtonBox, QCheckBox, QComboBox, QFileDialog, QFormLayout, QFrame,
                               QGraphicsPixmapItem, QGraphicsRectItem, QGraphicsScene, QGraphicsView, QGroupBox,
                               QHBoxLayout, QLabel, QListWidget, QMessageBox, QPushButton, QRadioButton, QScrollArea,
                               QSlider, QSplitter, QToolBar, QToolButton, QVBoxLayout, QWidget)

from PySide6.QtWidgets import QMenu

from ..core import enhance, paper_scan, pdf_ops, scan_tools, scanner, settings
from ..core.i18n import tr
from . import theme
from .common import (OPEN_FILTER_ALL, IMAGE_FILTER, PDF_FILTER, FileListWidget, bgr_to_qimage, print_files, run_with_progress,
                     thumbnail_for)

DPIS = (100, 150, 200, 300, 400, 600, 1200)


def save_pages(files, target, fmt, single, dpi=300, progress=None) -> int:
    """Save page images as one file (PDF / multi-page TIFF / one long image) or as separate files."""
    import pymupdf as fitz

    def load(p):
        img = enhance.read_image(p)
        if img.ndim == 2:
            img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
        elif img.shape[2] == 4:
            img = cv2.cvtColor(img, cv2.COLOR_BGRA2BGR)
        return img

    def pdf_page(doc, img):
        ok, buf = cv2.imencode(".jpg", img, [cv2.IMWRITE_JPEG_QUALITY, 90])
        h, w = img.shape[:2]
        page = doc.new_page(width=w * 72 / dpi, height=h * 72 / dpi)
        page.insert_image(page.rect, stream=buf.tobytes())

    total = len(files)
    if single:
        if fmt == "pdf":
            doc = fitz.open()
            for i, p in enumerate(files):
                pdf_page(doc, load(p))
                if progress:
                    progress(i + 1, total)
            doc.save(target, garbage=3, deflate=True)
        elif fmt == "tif":
            imgs = [load(p) for p in files]
            ok, buf = cv2.imencodemulti(".tif", imgs) if hasattr(cv2, "imencodemulti") else (False, None)
            if ok:
                buf.tofile(target)
            else:  # fallback via a temporary path (cv2 can't write unicode paths on Windows)
                tmp = os.path.join(tempfile.gettempdir(), "bsm_multi.tif")
                cv2.imwritemulti(tmp, imgs)
                shutil.move(tmp, target)
        else:  # one long image, pages stacked vertically
            imgs = [load(p) for p in files]
            w = max(i.shape[1] for i in imgs)
            imgs = [cv2.copyMakeBorder(i, 0, 10, 0, w - i.shape[1], cv2.BORDER_CONSTANT, value=(255, 255, 255))
                    for i in imgs]
            enhance.write_image(target, np.vstack(imgs), quality=92)
        return total
    for i, p in enumerate(files, 1):
        name = os.path.join(target, f"scan_{i:03d}")
        if fmt == "pdf":
            doc = fitz.open()
            pdf_page(doc, load(p))
            doc.save(name + ".pdf", garbage=3, deflate=True)
        else:
            enhance.write_image(name + "." + fmt, load(p), quality=95)
        if progress:
            progress(i, total)
    return total


class SaveScansDialog(QDialog):
    def __init__(self, parent, n_selected, n_total, default_fmt="pdf"):
        super().__init__(parent)
        self.setWindowTitle(tr("حفظ الصفحات الممسوحة"))
        self.setLayoutDirection(parent.layoutDirection())
        lay = QVBoxLayout(self)
        g1 = QGroupBox(tr("ماذا تريد أن تحفظ؟"))
        l1 = QVBoxLayout(g1)
        self.rb_sel = QRadioButton(tr("الصفحات المحددة فقط ({n})", n=n_selected))
        self.rb_all = QRadioButton(tr("كل الصفحات ({n})", n=n_total))
        self.rb_sel.setEnabled(n_selected > 0)
        (self.rb_sel if n_selected > 1 else self.rb_all).setChecked(True)
        l1.addWidget(self.rb_sel)
        l1.addWidget(self.rb_all)
        g2 = QGroupBox(tr("طريقة الحفظ"))
        l2 = QVBoxLayout(g2)
        self.rb_one = QRadioButton(tr("ملف واحد يجمع كل الصفحات"))
        self.rb_sep = QRadioButton(tr("كل صفحة في ملف منفصل"))
        self.rb_one.setChecked(True)
        l2.addWidget(self.rb_one)
        l2.addWidget(self.rb_sep)
        g3 = QGroupBox(tr("الصيغة"))
        l3 = QVBoxLayout(g3)
        self.fmt_combo = QComboBox()
        for label, key in [(tr("PDF (مستند)"), "pdf"), (tr("JPG (صورة)"), "jpg"), (tr("PNG (صورة بجودة كاملة)"), "png"),
                           (tr("TIFF (صورة متعددة الصفحات)"), "tif")]:
            self.fmt_combo.addItem(label, key)
        i = self.fmt_combo.findData(default_fmt)
        self.fmt_combo.setCurrentIndex(max(0, i))
        self.hint = QLabel()
        self.hint.setWordWrap(True)
        self.hint.setObjectName("subtitle")
        l3.addWidget(self.fmt_combo)
        l3.addWidget(self.hint)
        for w in (self.rb_one, self.rb_sep):
            w.toggled.connect(self._hint)
        self.fmt_combo.currentIndexChanged.connect(self._hint)
        bb = QDialogButtonBox(QDialogButtonBox.Ok | QDialogButtonBox.Cancel)
        bb.button(QDialogButtonBox.Ok).setText(tr("حفظ"))
        bb.button(QDialogButtonBox.Cancel).setText(tr("إلغاء"))
        bb.accepted.connect(self.accept)
        bb.rejected.connect(self.reject)
        for w in (g1, g2, g3, bb):
            lay.addWidget(w)
        self.resize(420, 0)
        self._hint()

    def _hint(self, *a):
        f, one = self.fmt(), self.single()
        if one and f in ("jpg", "png"):
            t = tr("ستُدمج الصفحات في صورة واحدة طويلة (الصفحات تحت بعضها).")
        elif one and f == "tif":
            t = tr("ملف TIFF واحد يحتوي كل الصفحات.")
        elif one:
            t = tr("ملف PDF واحد يحتوي كل الصفحات.")
        else:
            t = tr("ستختار مجلداً، وتُحفظ كل صفحة باسم scan_001، scan_002 ...")
        self.hint.setText(t)

    def only_selected(self):
        return self.rb_sel.isChecked()

    def single(self):
        return self.rb_one.isChecked()

    def fmt(self):
        return self.fmt_combo.currentData()


class PagePreview(QGraphicsView):
    """Large zoomable preview of one scanned page; in crop mode the user draws the area to keep."""
    crop_selected = Signal(QRectF)  # in image pixel coordinates

    def __init__(self):
        super().__init__()
        self.setScene(QGraphicsScene(self))
        self.setBackgroundBrush(QColor(theme.colors()["canvas"]))
        self.setAlignment(Qt.AlignCenter)
        self.setLayoutDirection(Qt.LeftToRight)
        self.setDragMode(QGraphicsView.ScrollHandDrag)
        self.item = None
        self.crop_mode = False
        self._start = None
        self._band = None
        self._fit_mode = True

    def set_image(self, qimg):
        self.scene().clear()
        self._band = None
        if qimg is None:
            self.item = None
            return
        self.item = QGraphicsPixmapItem(QPixmap.fromImage(qimg))
        self.item.setTransformationMode(Qt.SmoothTransformation)
        self.scene().addItem(self.item)
        self.scene().setSceneRect(self.item.boundingRect())
        if self._fit_mode:
            self.fit()

    def fit(self):
        if self.item is not None:
            self._fit_mode = True
            self.fitInView(self.item, Qt.KeepAspectRatio)

    def zoom_by(self, f):
        self._fit_mode = False
        self.scale(f, f)

    def resizeEvent(self, e):
        super().resizeEvent(e)
        if self._fit_mode:
            self.fit()

    def wheelEvent(self, e):
        if e.modifiers() & Qt.ControlModifier:
            self.zoom_by(1.15 if e.angleDelta().y() > 0 else 1 / 1.15)
        else:
            super().wheelEvent(e)

    def set_crop_mode(self, on):
        self.crop_mode = on
        self.setDragMode(QGraphicsView.NoDrag if on else QGraphicsView.ScrollHandDrag)
        self.viewport().setCursor(Qt.CrossCursor if on else Qt.OpenHandCursor)

    def mousePressEvent(self, e):
        if not self.crop_mode or self.item is None or e.button() != Qt.LeftButton:
            return super().mousePressEvent(e)
        self._start = self.mapToScene(e.position().toPoint())
        if self._band is None:
            self._band = QGraphicsRectItem()
            pen = QPen(QColor("#1e88e5"), 2, Qt.DashLine)
            pen.setCosmetic(True)
            self._band.setPen(pen)
            self._band.setBrush(QBrush(QColor(30, 136, 229, 40)))
            self.scene().addItem(self._band)
        self._band.setRect(QRectF(self._start, self._start))

    def mouseMoveEvent(self, e):
        if self._start is None:
            return super().mouseMoveEvent(e)
        self._band.setRect(QRectF(self._start, self.mapToScene(e.position().toPoint())).normalized())

    def mouseReleaseEvent(self, e):
        if self._start is None:
            return super().mouseReleaseEvent(e)
        r = QRectF(self._start, self.mapToScene(e.position().toPoint())).normalized() & self.item.boundingRect()
        self._start = None
        if r.width() > 10 and r.height() > 10:
            self.crop_selected.emit(r)


class ScanTab(QWidget):
    open_in_editor = Signal(str)
    status = Signal(str)

    def __init__(self):
        super().__init__()
        self.setObjectName("page")

        prof_box = QGroupBox(tr("نوع المسح"))
        pl = QVBoxLayout(prof_box)
        prof_box.setSizePolicy(prof_box.sizePolicy().horizontalPolicy(), prof_box.sizePolicy().Policy.Maximum)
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
        form.setRowWrapPolicy(QFormLayout.WrapLongRows)
        row = QHBoxLayout()
        self.devices = QComboBox()
        self.devices.setMinimumWidth(180)
        refresh = QToolButton()
        refresh.setIcon(theme.icon("mdi6.refresh"))
        refresh.setToolTip(tr("تحديث"))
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
        self.feeder = QCheckBox(tr("وحدة التغذية ADF (عدة صفحات)"))
        self.feeder.setToolTip(tr("مسح عدة صفحات من وحدة التغذية (ADF)"))
        self.native_ui = QCheckBox(tr("نافذة الماسح الأصلية"))
        self.native_ui.setToolTip(tr("استخدام نافذة الماسح الأصلية (معاينة وقص)"))
        self.continuous = QCheckBox(tr("مسح متتابع في ملف واحد"))
        self.continuous.setToolTip(tr("مسح متتابع: يسألك عن الصفحة التالية ثم يحفظ كل الصفحات في ملف واحد"))
        self.auto_enh = QCheckBox(tr("تحسين تلقائي بعد المسح"))
        self.auto_enh.setToolTip(tr("تحسين المستند تلقائياً بعد المسح (تبييض الخلفية وتوضيح الكتابة)"))
        form.addRow(self.feeder)
        form.addRow(self.native_ui)
        form.addRow(self.continuous)
        form.addRow(self.auto_enh)
        self.photo_scan = QCheckBox(tr("مسح الصور المستوردة كالطابعة"))
        self.photo_scan.setToolTip(tr("صور الأوراق (من الهاتف أو واتساب): قص الورقة وتعديل ميلها وإزالة الظلال، لتبدو ممسوحة بماسح الطابعة. زر «تراجع» يعيد الصورة الأصلية"))
        self.photo_scan.setChecked(settings.get("scan/photo_scan"))
        self.photo_scan.toggled.connect(lambda on: settings.set("scan/photo_scan", on))
        form.addRow(self.photo_scan)
        save_def = QPushButton(theme.icon("mdi6.content-save-cog-outline"), tr("حفظ كإعدادات افتراضية"))
        save_def.clicked.connect(self.save_defaults)
        form.addRow(save_def)

        scan_btn = QPushButton(theme.icon("mdi6.scanner", color="white"), "  " + tr("مسح الآن"))
        scan_btn.setObjectName("primary")
        scan_btn.setMinimumHeight(54)
        scan_btn.clicked.connect(self.do_scan)
        import_btn = QPushButton(theme.icon("mdi6.file-import-outline"), tr("استيراد صور أو PDF"))
        import_btn.clicked.connect(self.import_images)

        self.list = FileListWidget(accept_pdf=True)
        # vertical strip of pages next to a large preview
        self.list.setFlow(QListWidget.TopToBottom)
        self.list.setWrapping(False)
        self.list.setMinimumWidth(150)
        self.list.setIconSize(QSize(130, 165))
        self.list.setGridSize(QSize(155, 195))
        self.list.currentItemChanged.connect(lambda *a: self.show_current())
        self.list.itemDoubleClicked.connect(lambda it: self.open_page_in_editor())
        self.list.changed.connect(self._update_count)

        self.preview = PagePreview()
        self.preview.crop_selected.connect(self.crop_current)

        ptb = QToolBar()
        ptb.setIconSize(QSize(20, 20))
        ptb.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)

        def act(text, icon_name, slot, shortcut=None, checkable=False, icon_only=False):
            a = QAction(theme.icon(icon_name), tr(text), self)
            if icon_only:
                a.setToolTip(tr(text))
                a.setIconText("")
            a.triggered.connect(slot)
            a.setCheckable(checkable)
            if shortcut:
                a.setShortcut(QKeySequence(shortcut))
            ptb.addAction(a)
            return a

        act("تدوير لليسار", "mdi6.rotate-left", lambda: self.rotate_current(-90), icon_only=True)
        act("تدوير لليمين", "mdi6.rotate-right", lambda: self.rotate_current(90), icon_only=True)
        self.crop_act = act("قص", "mdi6.crop", self.toggle_crop, checkable=True)
        act("تحسين المستند", "mdi6.auto-fix", self.enhance_current)
        paper_btn = QToolButton()
        paper_btn.setText(tr("مسح كالطابعة"))
        paper_btn.setIcon(theme.icon("mdi6.scanner"))
        paper_btn.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        paper_btn.setPopupMode(QToolButton.InstantPopup)
        paper_btn.setToolTip(tr("تحويل صورة ورقة إلى صفحة كأنها مُسحت بماسح الطابعة"))
        paper_menu = QMenu(self)
        for text, look in [("مسح ملوّن", "color"), ("مسح رمادي", "gray"), ("أبيض وأسود", "bw")]:
            paper_menu.addAction(tr(text), lambda k=look: self.apply_selected(lambda img: paper_scan.scan(img, k)))
        paper_btn.setMenu(paper_menu)
        ptb.addWidget(paper_btn)
        tools_btn = QToolButton()
        tools_btn.setText(tr("أدوات"))
        tools_btn.setIcon(theme.icon("mdi6.magic-staff"))
        tools_btn.setToolButtonStyle(Qt.ToolButtonTextBesideIcon)
        tools_btn.setPopupMode(QToolButton.InstantPopup)
        tools_btn.setToolTip(tr("أدوات الماسح: التنظيف السحري، السبورة، الكتاب، الطابع الزمني، صور الهوية، قراءة الرموز"))
        self.tools_menu = QMenu(self)
        for text, icon_name, slot in [
                ("تنظيف سحري (إزالة الظلال والتموج والبقع)", "mdi6.auto-fix", lambda: self.apply_selected(scan_tools.magic_clean)),
                ("فلتر السبورة البيضاء", "mdi6.presentation", lambda: self.apply_selected(scan_tools.whiteboard)),
                ("إضافة الطابع الزمني (التاريخ والوقت)", "mdi6.clock-outline", lambda: self.apply_selected(scan_tools.add_timestamp)),
                (None, None, None),
                ("تقسيم صفحتي الكتاب (اليمنى أولاً)", "mdi6.book-open-page-variant-outline", lambda: self.split_book(True)),
                ("تقسيم صفحتي الكتاب (اليسرى أولاً)", "mdi6.book-open-variant", lambda: self.split_book(False)),
                (None, None, None),
                ("ورقة امتحان: إزالة الكتابة الملوّنة", "mdi6.school-outline", lambda: self.apply_selected(scan_tools.exam_paper)),
                ("ورقة امتحان: إزالة الملوّن وقلم الرصاص", "mdi6.eraser-variant",
                 lambda: self.apply_selected(lambda img: scan_tools.exam_paper(img, pencil=True))),
                (None, None, None),
                ("صفحة بطاقة: هوية، رخصة، بطاقة بنك (الوجهان)", "mdi6.card-bulleted-outline", lambda: self.id_page("card")),
                ("صفحة جواز السفر", "mdi6.passport", lambda: self.id_page("passport")),
                ("صفحة شهادة", "mdi6.certificate-outline", lambda: self.id_page("certificate")),
                ("صانع صور الهوية والجواز", "mdi6.card-account-details-outline", self.id_photo),
                ("قراءة رمز QR أو الباركود", "mdi6.qrcode-scan", self.read_codes),
                ("استخراج النص من الصورة", "mdi6.text-recognition", self.extract_text)]:
            if text is None:
                self.tools_menu.addSeparator()
            else:
                self.tools_menu.addAction(theme.icon(icon_name), tr(text), slot)
        tools_btn.setMenu(self.tools_menu)
        ptb.addWidget(tools_btn)
        act("تراجع", "mdi6.undo", self.undo_current, "Ctrl+Z")
        ptb.addSeparator()
        act("تصغير", "mdi6.magnify-minus-outline", lambda: self.preview.zoom_by(1 / 1.25), icon_only=True)
        act("تكبير", "mdi6.magnify-plus-outline", lambda: self.preview.zoom_by(1.25), icon_only=True)
        act("ملاءمة", "mdi6.fit-to-page-outline", self.preview.fit, icon_only=True)
        ptb.addSeparator()
        act("فتح في المحرر", "mdi6.pencil-outline", self.open_page_in_editor)
        act("حذف الصفحة", "mdi6.delete-outline", self.delete_current, "Delete")
        self.page_lbl = QLabel()
        self.page_lbl.setObjectName("subtitle")

        prev_box = QWidget()
        pv = QVBoxLayout(prev_box)
        pv.setContentsMargins(0, 0, 0, 0)
        pv.addWidget(ptb)
        pv.addWidget(self.preview, 1)
        pv.addWidget(self.page_lbl)

        strip = QWidget()
        sv = QVBoxLayout(strip)
        sv.setContentsMargins(0, 0, 0, 0)
        sv.addWidget(QLabel(tr("الصفحات الممسوحة (اسحب للترتيب):")))
        sv.addWidget(self.list, 1)
        row = QHBoxLayout()
        for icon_name, tip, slot in [("mdi6.arrow-up", "تقديم", lambda: self.list.move_selected(-1)),
                                     ("mdi6.arrow-down", "تأخير", lambda: self.list.move_selected(1)),
                                     ("mdi6.notification-clear-all", "مسح الكل", self.clear_all)]:
            b = QToolButton()
            b.setIcon(theme.icon(icon_name))
            b.setToolTip(tr(tip))
            b.clicked.connect(slot)
            row.addWidget(b)
        self.thumb_size = QSlider(Qt.Horizontal)
        self.thumb_size.setRange(80, 300)
        self.thumb_size.setValue(130)
        self.thumb_size.setToolTip(tr("حجم الصور المصغرة"))
        self.thumb_size.valueChanged.connect(self._thumb_size_changed)
        row.addWidget(self.thumb_size, 1)
        sv.addLayout(row)

        work = QSplitter()
        work.addWidget(strip)
        work.addWidget(prev_box)
        work.setStretchFactor(1, 1)
        work.setSizes([210, 1000])

        # settings side panel (collapsible)
        self.settings_panel = QWidget()
        sp = QVBoxLayout(self.settings_panel)
        sp.setContentsMargins(0, 0, 0, 0)
        sp.addWidget(prof_box)
        sp.addWidget(box)
        sp.addStretch()
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setWidget(self.settings_panel)
        scroll.setFrameShape(QFrame.NoFrame)
        scroll.setFixedWidth(330)
        self.settings_panel.setMaximumWidth(312)
        scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        self.settings_scroll = scroll

        # ---- action bar above the scanned pages
        toggle = QPushButton(theme.icon("mdi6.tune-vertical"), tr("الإعدادات"))
        toggle.setCheckable(True)
        toggle.setChecked(True)
        toggle.setToolTip(tr("إظهار/إخفاء الإعدادات"))
        toggle.toggled.connect(scroll.setVisible)
        scan_btn.setMinimumHeight(40)
        scan_btn.setMinimumWidth(150)
        top = QHBoxLayout()
        top.addWidget(scan_btn)
        top.addWidget(import_btn)
        top.addSpacing(12)
        for icon_name, text, slot in [("mdi6.select-all", tr("تحديد الكل"), self.list.selectAll),
                                      ("mdi6.select-off", tr("إلغاء التحديد"), self.list.clearSelection)]:
            b = QPushButton(theme.icon(icon_name), text)
            b.clicked.connect(slot)
            top.addWidget(b)
        self.sel_lbl = QLabel()
        self.sel_lbl.setObjectName("subtitle")
        top.addWidget(self.sel_lbl)
        top.addStretch()
        conv = QPushButton(theme.icon("mdi6.file-swap-outline"), tr("تحويل إلى"))
        conv.setToolTip(tr("تحويل الصفحات المحددة أو كلها إلى Word أو Excel أو PowerPoint بنفس الشكل مع نص قابل للتعديل"))
        conv_menu = QMenu(self)
        for text, icon_name, kind in [("Word", "mdi6.file-word-outline", "docx"), ("Excel", "mdi6.file-excel-outline", "xlsx"),
                                      ("PowerPoint", "mdi6.file-powerpoint-outline", "pptx")]:
            conv_menu.addAction(theme.icon(icon_name), text, lambda k=kind: self.convert_scans(k))
        conv.setMenu(conv_menu)
        top.addWidget(conv)
        for icon_name, text, slot in [
                ("mdi6.printer-outline", tr("طباعة"), self.print_selected),
                ("mdi6.share-variant-outline", tr("مشاركة"), self.share_selected),
                ("mdi6.file-document-edit-outline", tr("فتح في المحرر"), self.to_editor)]:
            b = QPushButton(theme.icon(icon_name), text)
            b.clicked.connect(slot)
            top.addWidget(b)
        save_btn = QPushButton(theme.icon("mdi6.content-save-all-outline", color="white"), tr("حفظ..."))
        save_btn.setObjectName("primary")
        save_btn.setToolTip(tr("حفظ المحدد أو الكل: ملف واحد أو ملفات منفصلة، PDF أو صور"))
        save_btn.clicked.connect(self.save_dialog)
        top.addWidget(save_btn)
        top.addWidget(toggle)
        self.count_lbl = QLabel()
        self.list.itemSelectionChanged.connect(self._update_selection)

        main = QHBoxLayout()
        main.addWidget(scroll)
        main.addWidget(work, 1)

        lay = QVBoxLayout(self)
        lay.setContentsMargins(10, 10, 10, 8)
        lay.addLayout(top)
        lay.addLayout(main, 1)
        self._loaded = False
        self._history: dict[str, list[bytes]] = {}
        self.work_dir = os.path.join(tempfile.gettempdir(), "bsm_scanner_scans")
        os.makedirs(self.work_dir, exist_ok=True)
        self.list.copy_dir = self.work_dir
        self._update_count()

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
    def scan_pages(self) -> list[str]:
        """Scan with the settings of this page (device, profile, DPI, auto-clean). Used by the editor too."""
        if not scanner.available():
            QMessageBox.information(self, tr("المسح الضوئي"), tr("المسح الضوئي يعمل على نظام ويندوز فقط."))
            return []
        QApplication.setOverrideCursor(Qt.WaitCursor)
        try:
            paths = scanner.scan(self.devices.currentData(), dpi=self.dpi.currentData(),
                                 mode=self.mode.currentData(), use_feeder=self.feeder.isChecked(),
                                 show_ui=self.native_ui.isChecked())
        except scanner.ScannerError as e:
            QApplication.restoreOverrideCursor()
            QMessageBox.warning(self, tr("المسح الضوئي"), str(e))
            return []
        QApplication.restoreOverrideCursor()
        if paths and self.auto_enh.isChecked() and self.profile() == "document":
            opt = enhance.EnhanceOptions(scale=1, use_ai=False, denoise=1, sharpen=1, auto_contrast=False,
                                         document_mode=True, grayscale=self.mode.currentData() != "color")
            for p in paths:
                try:
                    enhance.enhance_image_file(p, p, opt)
                except Exception:
                    pass
        return paths or []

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
        self.list.setCurrentRow(self.list.count() - 1)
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
        dst, _ = QFileDialog.getSaveFileName(self, tr("حفظ الصورة الممسوحة"), settings.save_path("scan" + ext), filt)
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

    # ---------------------------------------------------------- selection & saving
    def _update_selection(self):
        n = len(self.list.selectedItems())
        self.sel_lbl.setText(tr("محدد: {n} من {t}", n=n, t=self.list.count()) if self.list.count() else "")

    def selected_files(self) -> list[str]:
        rows = sorted(self.list.row(i) for i in self.list.selectedItems())
        return [self.list.item(r).data(Qt.UserRole) for r in rows]

    def print_selected(self):
        files = self.selected_files() if len(self.list.selectedItems()) > 1 else self.list.files()
        print_files(self, files)

    def share_selected(self):
        """Share the selected scans (or all) with a phone / other apps: one PDF plus the page images."""
        import tempfile
        from .share_dialog import ShareDialog
        files = self.selected_files() if self.list.selectedItems() else self.list.files()
        shared = []
        if files:
            d = tempfile.mkdtemp(prefix="bsm_share_")
            pdf = os.path.join(d, "scans.pdf")
            try:
                save_pages(files, pdf, "pdf", True)
                shared.append(pdf)
            except Exception:
                pass
            shared += files
        dlg = ShareDialog(self, shared)
        dlg.open_file.connect(lambda p: self.list.add_files([p]))
        dlg.exec()

    def save_dialog(self):
        if not self._need_pages():
            return
        dlg = SaveScansDialog(self, len(self.list.selectedItems()), self.list.count(),
                              default_fmt="pdf" if self.profile() == "document" else (self.fmt.currentData() or "jpg"))
        if dlg.exec() != QDialog.Accepted:
            return
        files = self.selected_files() if dlg.only_selected() else self.list.files()
        if not files:
            return
        fmt, single = dlg.fmt(), dlg.single()
        if single:
            ext = {"pdf": ".pdf", "jpg": ".jpg", "png": ".png", "tif": ".tif"}[fmt]
            filters = {"pdf": "PDF (*.pdf)", "jpg": "JPEG (*.jpg)", "png": "PNG (*.png)", "tif": "TIFF (*.tif)"}
            dst, _ = QFileDialog.getSaveFileName(self, tr("حفظ"), settings.save_path("scan" + ext), filters[fmt])
            if not dst:
                return
            if not dst.lower().endswith(ext):
                dst += ext
            target = dst
        else:
            target = QFileDialog.getExistingDirectory(self, tr("اختر مجلد الحفظ"), settings.save_dir())
            if not target:
                return
        dpi = self.dpi.currentData() or 300

        def job(progress=None):
            return save_pages(files, target, fmt, single, dpi, progress)

        def done(n):
            if single:
                settings.add_recent(target)
            self.status.emit(tr("تم الحفظ:") + f" {target}")
            msg = tr("تم حفظ {n} صفحة في:", n=len(files)) + f"\n{target}"
            if single and fmt == "pdf":
                if QMessageBox.question(self, tr("تم"), msg + "\n\n" + tr("هل تريد فتحه في المحرر؟")) == QMessageBox.Yes:
                    self.open_in_editor.emit(target)
            else:
                QMessageBox.information(self, tr("تم"), msg)

        run_with_progress(self, tr("جارٍ الحفظ..."), job, on_done=done)

    # ---------------------------------------------------------- page preview & editing
    def _update_count(self):
        n = self.list.count()
        if hasattr(self, "sel_lbl"):
            self._update_selection()
        for i in range(n):  # show page numbers instead of temporary file names
            self.list.item(i).setText(str(i + 1))
        self.count_lbl.setText(tr("{n} صفحة", n=n))
        if n == 0:
            self.preview.set_image(None)
            self.page_lbl.setText(tr("امسح صفحة أو استورد صوراً لتظهر هنا بحجم كبير"))
        elif self.list.currentRow() < 0:
            self.list.setCurrentRow(n - 1)

    def _thumb_size_changed(self, v):
        self.list.setIconSize(QSize(v, int(v * 1.27)))
        self.list.setGridSize(QSize(v + 25, int(v * 1.27) + 35))
        self.list.setMinimumWidth(v + 45)

    def current_path(self):
        it = self.list.currentItem()
        return it.data(Qt.UserRole) if it else None

    def show_current(self):
        p = self.current_path()
        if not p:
            self.preview.set_image(None)
            return
        try:
            img = enhance.read_image(p)
            if img.ndim == 2:
                img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
            elif img.shape[2] == 4:
                img = cv2.cvtColor(img, cv2.COLOR_BGRA2BGR)
        except Exception as e:
            self.page_lbl.setText(str(e))
            return
        self.preview.set_image(bgr_to_qimage(img))
        h, w = img.shape[:2]
        self.page_lbl.setText(tr("صفحة {a} من {b}", a=self.list.currentRow() + 1, b=self.list.count())
                              + f"   |   {w} × {h} px   |   " + tr("Ctrl + عجلة الفأرة للتكبير"))

    def _refresh_current(self):
        it = self.list.currentItem()
        if it:
            it.setIcon(thumbnail_for(it.data(Qt.UserRole), self.thumb_size.value()))
        self.show_current()

    def _edit(self, fn):
        """Apply fn(img) -> img to the current page, keeping a copy for undo."""
        p = self.current_path()
        if not p:
            return
        with open(p, "rb") as f:
            self._history.setdefault(p, []).append(f.read())
        img = enhance.read_image(p)
        enhance.write_image(p, fn(img), quality=95)
        self._refresh_current()

    def rotate_current(self, deg):
        code = cv2.ROTATE_90_CLOCKWISE if deg > 0 else cv2.ROTATE_90_COUNTERCLOCKWISE
        self._edit(lambda img: cv2.rotate(img, code))

    def toggle_crop(self):
        on = self.crop_act.isChecked()
        self.preview.set_crop_mode(on)
        if on:
            self.status.emit(tr("ارسم مربعاً حول الجزء الذي تريد الاحتفاظ به."))

    def crop_current(self, r: QRectF):
        x0, y0, x1, y1 = int(r.left()), int(r.top()), int(r.right()), int(r.bottom())
        self._edit(lambda img: img[y0:y1, x0:x1].copy())
        self.crop_act.setChecked(False)
        self.preview.set_crop_mode(False)
        self.preview.fit()

    def enhance_current(self):
        opt = enhance.EnhanceOptions(scale=1, use_ai=False, denoise=1, sharpen=1, auto_contrast=False,
                                     document_mode=True, grayscale=self.mode.currentData() != "color")
        self._edit(lambda img: enhance.enhance_array(img, opt))

    # ---------------------------------------------------------- scanner tools
    def _targets(self) -> list[str]:
        sel = self.selected_files()
        if len(sel) > 1:
            return sel
        p = self.current_path()
        return [p] if p else []

    def apply_selected(self, fn, paths=None):
        """Apply fn(img) -> img to the selected pages (or the current one, or paths), with undo."""
        paths = paths or self._targets()
        if not paths:
            if self._need_pages():
                pass
            return
        QApplication.setOverrideCursor(Qt.WaitCursor)
        try:
            for p in paths:
                with open(p, "rb") as f:
                    self._history.setdefault(p, []).append(f.read())
                img = enhance.read_image(p)
                if img.ndim == 3 and img.shape[2] == 4:
                    img = cv2.cvtColor(img, cv2.COLOR_BGRA2BGR)
                enhance.write_image(p, fn(img), quality=95)
            for i in range(self.list.count()):
                it = self.list.item(i)
                if it.data(Qt.UserRole) in paths:
                    it.setIcon(thumbnail_for(it.data(Qt.UserRole), self.thumb_size.value()))
            self.show_current()
        finally:
            QApplication.restoreOverrideCursor()
        self.status.emit(tr("تم تطبيق الأداة على {n} صفحة", n=len(paths)))

    def split_book(self, right_first: bool):
        p = self.current_path()
        if not p:
            self._need_pages()
            return
        import time
        img = enhance.read_image(p)
        row = self.list.currentRow()
        new = []
        for k, part in enumerate(scan_tools.split_book(img, right_first)):
            dst = os.path.join(self.work_dir, f"{int(time.time() * 1000)}_book_{k + 1}.png")
            enhance.write_image(dst, part)
            new.append(dst)
        self.list.takeItem(row)
        self.list.add_files(new)
        for k in range(len(new)):  # put the two halves where the spread was
            it = self.list.takeItem(self.list.count() - len(new) + k)
            self.list.insertItem(row + k, it)
        self.list.setCurrentRow(row)
        self._update_count()

    def id_page(self, kind: str):
        """One A4 page from the selected scans: both sides of a card, a passport page or a certificate."""
        paths = self._targets()
        if not paths:
            self._need_pages()
            return
        import time
        sides = scan_tools.ID_PAPERS[kind][1]
        if sides == 2 and len(paths) == 1:
            self.status.emit(tr("لوضع وجهي البطاقة في صفحة واحدة حدد صورتيهما معاً (Ctrl + نقر)"))
        new = []
        for i in range(0, len(paths), sides):
            page = scan_tools.id_page([enhance.read_image(p) for p in paths[i:i + sides]], kind)
            dst = os.path.join(self.work_dir, f"{int(time.time() * 1000)}_{kind}_{i}.png")
            enhance.write_image(dst, page)
            new.append(dst)
        self.list.add_files(new)
        self.list.setCurrentRow(self.list.count() - 1)
        self._update_count()

    def id_photo(self):
        from .id_photo import IdPhotoDialog
        dlg = IdPhotoDialog(self, self.current_path())
        dlg.add_to_scans.connect(lambda paths: (self.list.add_files(paths), self.list.setCurrentRow(self.list.count() - 1)))
        dlg.exec()

    def read_codes(self):
        p = self.current_path()
        if not p:
            self._need_pages()
            return
        codes = scan_tools.read_codes(enhance.read_image(p))
        if not codes:
            QMessageBox.information(self, tr("قراءة الرموز"), tr("لم يُعثر على رمز QR أو باركود في هذه الصفحة"))
            return
        from .doc_tools import TextResultDialog
        TextResultDialog(self, tr("قراءة الرموز"), "\n".join(f"[{k}] {t}" for k, t in codes),
                         links=[t for _, t in codes if t.startswith(("http://", "https://"))]).exec()

    def extract_text(self):
        p = self.current_path()
        if not p:
            self._need_pages()
            return
        from ..core import ocr
        img = enhance.read_image(p)

        def job(progress=None):
            return ocr.recognize(img if img.ndim == 3 else cv2.cvtColor(img, cv2.COLOR_GRAY2BGR))

        def done(text):
            if text is None:
                QMessageBox.information(self, tr("استخراج النص"), tr("خاصية التعرف على النص غير متاحة في هذا الجهاز"))
                return
            from .doc_tools import TextResultDialog
            TextResultDialog(self, tr("استخراج النص"), text or "").exec()

        run_with_progress(self, tr("جارٍ التعرف على النص..."), job, on_done=done)

    def convert_scans(self, kind: str):
        if not self._need_pages():
            return
        files = self.selected_files() if len(self.list.selectedItems()) > 1 else self.list.files()
        tmp = os.path.join(tempfile.mkdtemp(prefix="bsm_conv_"), "scan.pdf")
        pdf_ops.merge_to_pdf(files, tmp, page_size="A4")
        from .doc_tools import convert_pdf
        convert_pdf(self, tmp, kind, title="scan.pdf", mode="exact" if kind == "docx" else None)

    def undo_current(self):
        p = self.current_path()
        if p and self._history.get(p):
            with open(p, "wb") as f:
                f.write(self._history[p].pop())
            self._refresh_current()

    def delete_current(self):
        it = self.list.currentItem()
        if it:
            self.list.takeItem(self.list.row(it))
            self._update_count()

    def clear_all(self):
        if self.list.count() and QMessageBox.question(self, tr("مسح الكل"), tr("حذف كل الصفحات الممسوحة من القائمة؟")) == QMessageBox.Yes:
            self.list.clear()
            self._update_count()

    def open_page_in_editor(self):
        p = self.current_path()
        if p:
            self.open_in_editor.emit(p)

    def import_images(self):
        paths, _ = QFileDialog.getOpenFileNames(self, tr("استيراد صور أو PDF"), "", OPEN_FILTER_ALL)
        if paths:
            before = set(self.list.files())
            self.list.add_files(paths)
            self.list.setCurrentRow(self.list.count() - 1)
            # photos of paper; pages of a PDF file (saved as PNG by the list) are clean already
            pdfs = tuple("_" + os.path.splitext(os.path.basename(p))[0] + "_" for p in paths if p.lower().endswith(".pdf"))
            photos = [p for p in self.list.files() if p not in before and not (p.endswith(".png") and any(n in p for n in pdfs))]
            if photos and self.photo_scan.isChecked() and self.profile() == "document":
                self.apply_selected(paper_scan.scan, photos)

    def _need_pages(self):
        if not self.list.count():
            QMessageBox.information(self, tr("المسح الضوئي"), tr("لا توجد صفحات ممسوحة بعد"))
            return False
        return True

    def save_pdf(self):
        if not self._need_pages():
            return
        dst, _ = QFileDialog.getSaveFileName(self, tr("حفظ PDF"), settings.save_path("scan.pdf"), PDF_FILTER)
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
        out = QFileDialog.getExistingDirectory(self, tr("اختر مجلد الحفظ"), settings.save_dir())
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
        files = self.selected_files() if len(self.list.selectedItems()) > 1 else self.list.files()
        pdf_ops.merge_to_pdf(files, tmp, page_size="A4")
        self.open_in_editor.emit(tmp)
