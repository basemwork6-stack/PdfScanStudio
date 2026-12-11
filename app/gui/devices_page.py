"""Devices page: lists the printers and scanners Windows knows about, and picks the app's defaults."""
from __future__ import annotations

import os

from PySide6.QtCore import QSize, Qt, Signal
from PySide6.QtPrintSupport import QPrinterInfo
from PySide6.QtWidgets import (QApplication, QGroupBox, QHBoxLayout, QLabel, QListWidget, QListWidgetItem,
                               QMessageBox, QPushButton, QVBoxLayout, QWidget)

from ..core import scanner, settings
from ..core.i18n import tr
from . import theme


def _open_settings(uri: str):
    try:
        os.startfile(uri)  # type: ignore[attr-defined]
    except Exception:
        pass


class DevicesPage(QWidget):
    status = Signal(str)
    go_scan = Signal()

    def __init__(self):
        super().__init__()
        self.setObjectName("page")

        gp = QGroupBox(tr("الطابعات المثبتة"))
        lp = QVBoxLayout(gp)
        self.printers = QListWidget()
        self.printers.setIconSize(QSize(28, 28))
        lp.addWidget(self.printers)
        rp = QHBoxLayout()
        for icon_name, text, slot in [
                ("mdi6.check-circle-outline", tr("استخدامها افتراضياً في البرنامج"), self.set_default_printer),
                ("mdi6.file-document-outline", tr("طباعة صفحة اختبار"), self.test_print),
                ("mdi6.cog-outline", tr("إعدادات الطابعات في ويندوز"), lambda: _open_settings("ms-settings:printers"))]:
            b = QPushButton(theme.icon(icon_name), text)
            b.clicked.connect(slot)
            rp.addWidget(b)
        rp.addStretch()
        lp.addLayout(rp)

        gs = QGroupBox(tr("الماسحات الضوئية"))
        ls = QVBoxLayout(gs)
        self.scanners = QListWidget()
        self.scanners.setIconSize(QSize(28, 28))
        ls.addWidget(self.scanners)
        rs = QHBoxLayout()
        for icon_name, text, slot in [
                ("mdi6.check-circle-outline", tr("استخدامه افتراضياً في البرنامج"), self.set_default_scanner),
                ("mdi6.scanner", tr("مسح الآن"), self.go_scan.emit),
                ("mdi6.cog-outline", tr("إضافة جهاز في ويندوز"), lambda: _open_settings("ms-settings:printers"))]:
            b = QPushButton(theme.icon(icon_name), text)
            b.clicked.connect(slot)
            rs.addWidget(b)
        rs.addStretch()
        ls.addLayout(rs)
        self.scan_hint = QLabel()
        self.scan_hint.setWordWrap(True)
        self.scan_hint.setObjectName("subtitle")
        ls.addWidget(self.scan_hint)

        refresh = QPushButton(theme.icon("mdi6.refresh"), tr("البحث عن الأجهزة مجدداً"))
        refresh.clicked.connect(self.refresh)
        top = QHBoxLayout()
        info = QLabel(tr("يتعرف البرنامج تلقائياً على كل طابعة أو ماسح مثبت في ويندوز (USB أو شبكة أو Wi-Fi)."))
        info.setWordWrap(True)
        top.addWidget(info, 1)
        top.addWidget(refresh)

        lay = QVBoxLayout(self)
        lay.setContentsMargins(24, 18, 24, 18)
        lay.addLayout(top)
        lay.addWidget(gp, 1)
        lay.addWidget(gs, 1)

    def showEvent(self, e):
        super().showEvent(e)
        self.refresh()

    # ------------------------------------------------------------------ listing
    def refresh(self):
        QApplication.setOverrideCursor(Qt.WaitCursor)
        try:
            self._list_printers()
            self._list_scanners()
        finally:
            QApplication.restoreOverrideCursor()

    def _list_printers(self):
        self.printers.clear()
        app_default = settings.get("printer/default")
        sys_default = QPrinterInfo.defaultPrinterName()
        for info in QPrinterInfo.availablePrinters():
            name = info.printerName()
            tags = []
            if name == sys_default:
                tags.append(tr("افتراضية في ويندوز"))
            if name == app_default:
                tags.append(tr("افتراضية في البرنامج"))
            if info.isRemote():
                tags.append(tr("شبكة"))
            text = name + (f"   —   {'، '.join(tags)}" if tags else "")
            it = QListWidgetItem(theme.icon("mdi6.printer", color=theme.colors()["accent"]), text)
            it.setData(Qt.UserRole, name)
            self.printers.addItem(it)
            if name == (app_default or sys_default):
                self.printers.setCurrentItem(it)
        if not self.printers.count():
            it = QListWidgetItem(tr("لم يتم العثور على طابعات. أضف طابعتك من إعدادات ويندوز."))
            it.setFlags(Qt.NoItemFlags)
            self.printers.addItem(it)

    def _list_scanners(self):
        self.scanners.clear()
        if not scanner.available():
            self.scan_hint.setText(tr("المسح الضوئي متاح على ويندوز فقط"))
            return
        try:
            devs = scanner.list_scanners()
        except scanner.ScannerError as e:
            devs = []
            self.scan_hint.setText(str(e))
        app_default = settings.get("scan/device")
        for dev_id, name in devs:
            text = name + ("   —   " + tr("افتراضي في البرنامج") if dev_id == app_default else "")
            it = QListWidgetItem(theme.icon("mdi6.scanner", color="#43a047"), text)
            it.setData(Qt.UserRole, dev_id)
            self.scanners.addItem(it)
            if dev_id == app_default:
                self.scanners.setCurrentItem(it)
        if devs:
            self.scan_hint.setText(tr("تم العثور على {n} ماسح.", n=len(devs)))
        else:
            self.scan_hint.setText(tr("لم يتم العثور على ماسح. تأكد من تشغيله وتوصيله وتثبيت تعريفه من موقع الشركة المصنعة، "
                                      "ثم اضغط «البحث عن الأجهزة مجدداً». الطابعات متعددة الوظائف تحتاج تعريف الماسح (WIA)."))

    # ------------------------------------------------------------------ actions
    def set_default_printer(self):
        it = self.printers.currentItem()
        if it and it.data(Qt.UserRole):
            settings.set("printer/default", it.data(Qt.UserRole))
            self._list_printers()
            self.status.emit(tr("تم تعيين الطابعة الافتراضية للبرنامج"))

    def set_default_scanner(self):
        it = self.scanners.currentItem()
        if it and it.data(Qt.UserRole):
            settings.set("scan/device", it.data(Qt.UserRole))
            self._list_scanners()
            self.status.emit(tr("تم تعيين الماسح الافتراضي للبرنامج"))

    def test_print(self):
        import pymupdf as fitz
        from .common import print_pdf
        doc = fitz.open()
        page = doc.new_page()
        from ..core.pdf_ops import insert_text
        insert_text(page, fitz.Rect(60, 80, 540, 300),
                    "BSM Scanner\n" + tr("صفحة اختبار الطباعة"), fontsize=22)
        page.draw_rect(fitz.Rect(40, 40, 555, 802), color=(0.1, 0.5, 0.9), width=2)
        print_pdf(self, doc, "BSM Scanner test page")
        doc.close()
