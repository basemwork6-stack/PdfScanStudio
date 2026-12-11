"""Share files: send to / receive from a phone over Wi-Fi (QR code), or copy them for other apps."""
from __future__ import annotations

import os
import subprocess
import sys

from PySide6.QtCore import QMimeData, QObject, Qt, QUrl, Signal
from PySide6.QtGui import QDesktopServices, QPixmap
from PySide6.QtWidgets import (QApplication, QDialog, QHBoxLayout, QLabel, QListWidget, QListWidgetItem,
                               QPushButton, QVBoxLayout, QGroupBox)

from ..core import share
from ..core.i18n import is_rtl, tr
from . import theme


class _Relay(QObject):
    received = Signal(str)


def copy_files_to_clipboard(files: list[str]):
    md = QMimeData()
    md.setUrls([QUrl.fromLocalFile(os.path.abspath(f)) for f in files])
    QApplication.clipboard().setMimeData(md)


def show_in_folder(path: str):
    if sys.platform == "win32":
        if os.path.isfile(path):
            subprocess.Popen(["explorer", "/select,", os.path.normpath(path)])
        else:
            os.startfile(path)  # noqa
    else:
        QDesktopServices.openUrl(QUrl.fromLocalFile(path if os.path.isdir(path) else os.path.dirname(path)))


class ShareDialog(QDialog):
    open_file = Signal(str)

    def __init__(self, parent, files: list[str]):
        super().__init__(parent)
        self.setWindowTitle(tr("مشاركة الملفات"))
        self.setLayoutDirection(Qt.RightToLeft if is_rtl() else Qt.LeftToRight)
        self.files = [f for f in files if os.path.isfile(f)]
        self.relay = _Relay()
        self.relay.received.connect(self._on_received)
        texts = {"files": tr("ملفات من الكمبيوتر — اضغط للتنزيل"), "send": tr("إرسال ملفات إلى الكمبيوتر"),
                 "pick": tr("اختر صوراً أو ملفات"), "sending": tr("جارٍ الإرسال"), "done": tr("تم الإرسال"),
                 "fail": tr("فشل الإرسال"), "none": tr("لا توجد ملفات للمشاركة")}
        self.server = share.ShareServer(self.files, on_received=self.relay.received.emit, texts=texts, rtl=is_rtl())
        try:
            url = self.server.start()
            err = None
        except OSError as e:
            url, err = "", str(e)

        # --- phone (QR)
        g1 = QGroupBox(tr("إرسال واستلام عبر الجوال"))
        l1 = QVBoxLayout(g1)
        qr = QLabel()
        qr.setAlignment(Qt.AlignCenter)
        if url:
            pm = QPixmap()
            pm.loadFromData(share.qr_png(url, 6))
            qr.setPixmap(pm)
        else:
            qr.setText(tr("تعذر تشغيل المشاركة:") + f"\n{err}")
        l1.addWidget(qr)
        hint = QLabel(tr("امسح الرمز بكاميرا الجوال أو افتح الرابط في متصفحه. يجب أن يكون الجوال والكمبيوتر على نفس شبكة Wi-Fi. "
                         "من الصفحة يمكنك تنزيل الملفات أو إرسال صور وملفات من الجوال إلى الكمبيوتر."))
        hint.setWordWrap(True)
        l1.addWidget(hint)
        link = QLabel(f'<a href="{url}">{url}</a>' if url else "")
        link.setTextInteractionFlags(Qt.TextBrowserInteraction)
        link.setOpenExternalLinks(True)
        link.setAlignment(Qt.AlignCenter)
        link.setLayoutDirection(Qt.LeftToRight)
        l1.addWidget(link)

        # --- files on this computer
        g2 = QGroupBox(tr("الملفات المشاركة"))
        l2 = QVBoxLayout(g2)
        lst = QListWidget()
        for f in self.files:
            lst.addItem(QListWidgetItem(theme.icon("mdi6.file-outline"), os.path.basename(f)))
        lst.setMaximumHeight(110)
        l2.addWidget(lst)
        row = QHBoxLayout()
        cp = QPushButton(theme.icon("mdi6.content-copy"), tr("نسخ الملفات"))
        cp.setToolTip(tr("انسخ الملفات ثم الصقها (Ctrl+V) في واتساب أو تيليجرام أو البريد أو أي مجلد"))
        cp.clicked.connect(self._copy)
        cp.setEnabled(bool(self.files))
        fo = QPushButton(theme.icon("mdi6.folder-outline"), tr("إظهار في المجلد"))
        fo.clicked.connect(lambda: self.files and show_in_folder(self.files[0]))
        fo.setEnabled(bool(self.files))
        row.addWidget(cp)
        row.addWidget(fo)
        l2.addLayout(row)

        # --- received from phone
        g3 = QGroupBox(tr("الملفات المستلمة من الجوال"))
        l3 = QVBoxLayout(g3)
        self.recv = QListWidget()
        self.recv.setMaximumHeight(110)
        self.recv.itemDoubleClicked.connect(lambda it: self._open(it.data(Qt.UserRole)))
        l3.addWidget(self.recv)
        row3 = QHBoxLayout()
        op = QPushButton(theme.icon("mdi6.file-document-edit-outline"), tr("فتح في البرنامج"))
        op.clicked.connect(lambda: self.recv.currentItem() and self._open(self.recv.currentItem().data(Qt.UserRole)))
        rf = QPushButton(theme.icon("mdi6.folder-download-outline"), tr("مجلد المستلمة"))
        rf.clicked.connect(lambda: show_in_folder(share.received_dir()))
        row3.addWidget(op)
        row3.addWidget(rf)
        l3.addLayout(row3)

        close = QPushButton(tr("إغلاق"))
        close.clicked.connect(self.accept)
        lay = QVBoxLayout(self)
        lay.addWidget(g1)
        lay.addWidget(g2)
        lay.addWidget(g3)
        lay.addWidget(close, 0, Qt.AlignRight if not is_rtl() else Qt.AlignLeft)
        self.resize(460, 720)

    def _copy(self):
        copy_files_to_clipboard(self.files)
        self.setWindowTitle(tr("مشاركة الملفات") + " — " + tr("تم النسخ، الصقها في أي برنامج"))

    def _on_received(self, path: str):
        it = QListWidgetItem(theme.icon("mdi6.download"), os.path.basename(path))
        it.setData(Qt.UserRole, path)
        self.recv.addItem(it)
        self.recv.setCurrentItem(it)

    def _open(self, path):
        if path:
            self.open_file.emit(path)

    def done(self, r):
        self.server.stop()
        super().done(r)
