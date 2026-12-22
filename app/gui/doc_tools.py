"""Document tools: Word/Excel <-> PDF, delete pages, offline summary (with listen / save as Word)."""
from __future__ import annotations

import os
import re

import pymupdf as fitz
from PySide6.QtCore import QSize, Qt, Signal
from PySide6.QtWidgets import (QApplication, QDialog, QDialogButtonBox, QFileDialog, QGridLayout, QHBoxLayout,
                               QLabel, QLineEdit, QMessageBox, QPlainTextEdit, QPushButton, QSlider, QVBoxLayout,
                               QWidget)

from ..core import office, settings
from ..core.i18n import is_rtl, tr
from . import theme
from .common import PDF_FILTER, run_with_progress, tile_button

OFFICE_FILTER = tr("مستندات Word وExcel وPowerPoint (*.docx *.doc *.docm *.rtf *.odt *.xlsx *.xls *.xlsm *.csv *.ods *.pptx *.ppt *.pptm *.ppsx *.pps)")


def parse_pages(text: str, count: int) -> list[int]:
    """'1, 3, 5-7' -> zero-based page numbers (Arabic digits and commas accepted)."""
    text = text.translate(str.maketrans("٠١٢٣٤٥٦٧٨٩،", "0123456789,"))
    pages = set()
    for part in re.split(r"[,\s]+", text.strip()):
        if not part:
            continue
        m = re.fullmatch(r"(\d+)\s*[-–]\s*(\d+)", part)
        if m:
            a, b = int(m.group(1)), int(m.group(2))
            if a > b:
                a, b = b, a
            pages.update(range(a, b + 1))
        elif part.isdigit():
            pages.add(int(part))
        else:
            raise ValueError(part)
    return sorted(p - 1 for p in pages if 1 <= p <= count)


def pages_to_text(pages: list[int]) -> str:
    """Zero-based pages -> '1-3, 5'."""
    out, run = [], []
    for p in sorted(pages):
        if run and p == run[-1] + 1:
            run.append(p)
        else:
            if run:
                out.append(str(run[0] + 1) if len(run) == 1 else f"{run[0] + 1}-{run[-1] + 1}")
            run = [p]
    if run:
        out.append(str(run[0] + 1) if len(run) == 1 else f"{run[0] + 1}-{run[-1] + 1}")
    return ", ".join(out)


class DeletePagesDialog(QDialog):
    def __init__(self, parent, count: int, selected: list[int]):
        super().__init__(parent)
        self.count = count
        self.setWindowTitle(tr("حذف صفحات"))
        self.setLayoutDirection(Qt.RightToLeft if is_rtl() else Qt.LeftToRight)
        lay = QVBoxLayout(self)
        lay.addWidget(QLabel(tr("أرقام الصفحات المراد حذفها (عدد صفحات الملف: {n})", n=count)))
        self.edit = QLineEdit(pages_to_text(selected))
        self.edit.setPlaceholderText(tr("مثال: 1، 3، 5-8"))
        self.edit.setLayoutDirection(Qt.LeftToRight)
        lay.addWidget(self.edit)
        tip = QLabel(tr("يمكنك أيضاً تحديد عدة صفحات من المصغرات (Ctrl أو Shift + نقر) ثم الضغط على Delete."))
        tip.setWordWrap(True)
        tip.setObjectName("subtitle")
        lay.addWidget(tip)
        self.info = QLabel()
        lay.addWidget(self.info)
        bb = QDialogButtonBox(QDialogButtonBox.Ok | QDialogButtonBox.Cancel)
        bb.button(QDialogButtonBox.Ok).setText(tr("حذف"))
        bb.button(QDialogButtonBox.Cancel).setText(tr("إلغاء"))
        bb.accepted.connect(self._ok)
        bb.rejected.connect(self.reject)
        lay.addWidget(bb)
        self.edit.textChanged.connect(self._update)
        self._update()
        self.resize(420, 180)

    def _update(self):
        try:
            p = parse_pages(self.edit.text(), self.count)
            self.info.setText(tr("سيتم حذف {n} صفحة", n=len(p)))
        except ValueError:
            self.info.setText(tr("صيغة غير صحيحة"))

    def pages(self) -> list[int]:
        return parse_pages(self.edit.text(), self.count)

    def _ok(self):
        try:
            p = self.pages()
        except ValueError:
            return
        if not p:
            return
        if len(p) >= self.count:
            QMessageBox.information(self, tr("حذف"), tr("لا يمكن حذف كل صفحات الملف"))
            return
        self.accept()


# ---------------------------------------------------------------- summary
def document_text(path_or_doc, progress=None) -> str:
    """All text of a PDF; scanned pages are read with Windows OCR when available."""
    from ..core import ocr
    import numpy as np
    doc = fitz.open(path_or_doc) if isinstance(path_or_doc, str) else path_or_doc
    parts = []
    for i, page in enumerate(doc):
        t = page.get_text("text")
        if not t.strip():
            pix = page.get_pixmap(dpi=200, alpha=False)
            arr = np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, pix.n)
            t = ocr.recognize(arr[:, :, ::-1].copy()) or ""
        parts.append(t)
        if progress:
            progress(i + 1, len(doc))
    return "\n\n".join(parts)


def _tidy_point(s: str) -> str:
    """One clear point: no leading joiners ('و', 'كما أن', 'However,'), ends with a full stop."""
    s = " ".join(s.split()).strip(" -–•*")
    s = re.sub(r"^(وكذلك|كما أن|كما|ولكن|لكن|ثم|أيضا|أيضاً|However,?|Also,?|And|But|So)\s+", "", s, flags=re.I)
    if s and s[-1] not in ".!?؟:" :
        s += "."
    return s


class TextResultDialog(QDialog):
    """Shows recognised text (OCR, QR codes) with copy / open-link buttons."""

    def __init__(self, parent, title: str, text: str, links=None):
        super().__init__(parent)
        self.setWindowTitle(title)
        self.setLayoutDirection(Qt.RightToLeft if is_rtl() else Qt.LeftToRight)
        self.edit = QPlainTextEdit(text)
        lay = QVBoxLayout(self)
        if not text.strip():
            lay.addWidget(QLabel(tr("لم يُعثر على نص")))
        lay.addWidget(self.edit, 1)
        row = QHBoxLayout()
        copy = QPushButton(theme.icon("mdi6.content-copy"), tr("نسخ الكل"))
        copy.clicked.connect(lambda: QApplication.clipboard().setText(self.edit.toPlainText()))
        row.addWidget(copy)
        translate = QPushButton(theme.icon("mdi6.translate"), tr("ترجمة Google"))
        translate.setToolTip(tr("يفتح موقع ترجمة Google في المتصفح ويرسل إليه هذا النص"))
        translate.clicked.connect(self._translate)
        row.addWidget(translate)
        for url in (links or [])[:3]:
            b = QPushButton(theme.icon("mdi6.open-in-new"), tr("فتح الرابط"))
            b.setToolTip(url)

            def go(_=False, u=url):
                from PySide6.QtCore import QUrl
                from PySide6.QtGui import QDesktopServices
                QDesktopServices.openUrl(QUrl(u))
            b.clicked.connect(go)
            row.addWidget(b)
        row.addStretch()
        close = QPushButton(tr("إغلاق"))
        close.clicked.connect(self.accept)
        row.addWidget(close)
        lay.addLayout(row)
        self.resize(560, 420)


    def _translate(self):
        from urllib.parse import quote
        from PySide6.QtCore import QUrl
        from PySide6.QtGui import QDesktopServices
        text = self.edit.toPlainText().strip()
        arabic = sum("\u0600" <= c <= "\u06ff" for c in text)
        to = "en" if arabic * 2 > sum(c.isalpha() for c in text) else "ar"
        QApplication.clipboard().setText(text)   # a long text is pasted there by hand
        QDesktopServices.openUrl(QUrl.fromEncoded(
            f"https://translate.google.com/?sl=auto&tl={to}&op=translate&text={quote(text[:1500])}".encode()))


class SummaryDialog(QDialog):
    def __init__(self, parent, text: str, title: str):
        super().__init__(parent)
        self.text = text
        self.doc_title = title
        self.setWindowTitle(tr("ملخص") + " — " + title)
        self.setLayoutDirection(Qt.RightToLeft if is_rtl() else Qt.LeftToRight)
        lay = QVBoxLayout(self)
        row = QHBoxLayout()
        row.addWidget(QLabel(tr("طول الملخص:")))
        self.slider = QSlider(Qt.Horizontal)
        self.slider.setRange(10, 60)
        self.slider.setValue(25)
        self.slider.valueChanged.connect(self._make)
        row.addWidget(self.slider, 1)
        self.pct = QLabel()
        row.addWidget(self.pct)
        lay.addLayout(row)
        self.kw = QLabel()
        self.kw.setWordWrap(True)
        self.kw.setTextInteractionFlags(Qt.TextSelectableByMouse)
        lay.addWidget(self.kw)
        self.out = QPlainTextEdit()
        self.out.setReadOnly(False)
        f = self.out.font()
        f.setPointSizeF(f.pointSizeF() + 1.5)
        self.out.setFont(f)
        lay.addWidget(self.out, 1)
        btns = QHBoxLayout()
        self.listen_btn = QPushButton(theme.icon("mdi6.volume-high"), tr("استماع"))
        self.listen_btn.clicked.connect(self.listen)
        stop = QPushButton(theme.icon("mdi6.stop"), tr("إيقاف"))
        stop.clicked.connect(self.stop)
        cp = QPushButton(theme.icon("mdi6.content-copy"), tr("نسخ الكل"))
        cp.setToolTip(tr("انسخ الكلمات المفتاحية والنقاط لتلصقها في أي برنامج. ويمكنك أيضاً تحديد نقطة واحدة ونسخها"))
        cp.clicked.connect(self.copy_all)
        sw = QPushButton(theme.icon("mdi6.file-word-outline"), tr("حفظ كملف Word"))
        sw.clicked.connect(self.save_word)
        st = QPushButton(theme.icon("mdi6.text-box-outline"), tr("حفظ كنص"))
        st.clicked.connect(self.save_txt)
        for b in (self.listen_btn, stop, cp, sw, st):
            btns.addWidget(b)
        btns.addStretch()
        close = QPushButton(tr("إغلاق"))
        close.clicked.connect(self.accept)
        btns.addWidget(close)
        lay.addLayout(btns)
        self.resize(760, 620)
        self._make()

    def _make(self, *a):
        from ..core.summarize import summarize
        ratio = self.slider.value() / 100
        self.pct.setText(f"{self.slider.value()}%")
        sents, kws = summarize(self.text, ratio=ratio, max_sentences=40)
        self.keywords = kws
        self.points = [_tidy_point(s) for s in sents]
        self.kw.setText("<b>" + tr("الكلمات المفتاحية:") + "</b> " + "، ".join(kws) if kws else "")
        rtl = office._has_ar(" ".join(self.points))
        opt = self.out.document().defaultTextOption()
        opt.setTextDirection(Qt.RightToLeft if rtl else Qt.LeftToRight)
        opt.setAlignment(Qt.AlignRight if rtl else Qt.AlignLeft)
        self.out.document().setDefaultTextOption(opt)
        self.out.setPlainText("\n\n".join(f"{i}. {p}" for i, p in enumerate(self.points, 1)) if self.points
                              else tr("لا يوجد نص في الملف لتلخيصه."))

    def summary_text(self) -> str:
        """Keywords + numbered points, ready to paste anywhere."""
        head = tr("ملخص") + ": " + self.doc_title
        parts = [head, ""]
        if self.keywords:
            parts += [tr("الكلمات المفتاحية:") + " " + "، ".join(self.keywords), ""]
        parts.append(tr("أهم النقاط:"))
        parts += [f"{i}. {p}" for i, p in enumerate(self._content(), 1)]
        return "\n".join(parts)

    def copy_all(self):
        QApplication.clipboard().setText(self.summary_text())
        self.setWindowTitle(tr("ملخص") + " — " + self.doc_title + " — " + tr("تم النسخ ✓"))

    def listen(self):
        from ..core import tts
        ok, msg = tts.speak(". ".join(self._content()))
        if not ok:
            QMessageBox.information(self, tr("استماع"), tr("القراءة الصوتية غير متاحة على هذا الجهاز."))
        elif msg == "no_arabic_voice":
            QMessageBox.information(self, tr("استماع"),
                                    tr("لا يوجد صوت عربي مثبت في ويندوز. أضفه من الإعدادات ← الوقت واللغة ← الكلام."))

    def stop(self):
        from ..core import tts
        tts.stop()

    def done(self, r):
        self.stop()
        super().done(r)

    def _content(self):
        return [re.sub(r"^\s*(\d+[.)]|•)\s*", "", s).strip() for s in self.out.toPlainText().split("\n") if s.strip()]

    def save_word(self):
        name = os.path.splitext(self.doc_title)[0] + " - " + tr("ملخص") + ".docx"
        dst, _ = QFileDialog.getSaveFileName(self, tr("حفظ كملف Word"), settings.save_path(name), "Word (*.docx)")
        if not dst:
            return
        d = office._Docx()
        title = tr("ملخص") + ": " + self.doc_title
        rtl = office._has_ar(title + " ".join(self._content()))
        d.para([(title, 16, True, "8A0303")], rtl=rtl)
        if self.keywords:
            d.para([(tr("الكلمات المفتاحية:") + " " + "، ".join(self.keywords), 11, True, "444444")], rtl=rtl)
        d.para([(tr("أهم النقاط:"), 13, True, None)], rtl=rtl)
        for i, s in enumerate(self._content(), 1):
            d.para([(f"{i}. {s}", 12, False, None)], rtl=office._has_ar(s) or rtl)
        d.save(dst)
        QMessageBox.information(self, tr("تم"), tr("تم الحفظ:") + f"\n{dst}")

    def save_txt(self):
        name = os.path.splitext(self.doc_title)[0] + " - " + tr("ملخص") + ".txt"
        dst, _ = QFileDialog.getSaveFileName(self, tr("حفظ كنص"), settings.save_path(name), "Text (*.txt)")
        if dst:
            with open(dst, "w", encoding="utf-8-sig") as f:
                f.write(self.summary_text())


def summarize_pdf(parent, path_or_doc, title: str):
    def done(text):
        if not text.strip():
            QMessageBox.information(parent, tr("تلخيص"), tr("لا يوجد نص في الملف لتلخيصه."))
            return
        SummaryDialog(parent, text, title).exec()
    if isinstance(path_or_doc, str):
        run_with_progress(parent, tr("جارٍ قراءة النص..."), document_text, path_or_doc, on_done=done)
    else:  # an open document: copy so the worker thread has its own
        data = path_or_doc.tobytes()
        run_with_progress(parent, tr("جارٍ قراءة النص..."),
                          lambda progress=None: document_text(fitz.open("pdf", data), progress), on_done=done)


# ---------------------------------------------------------------- conversions
def _ocr_page(page):
    import numpy as np
    from ..core import ocr
    pix = page.get_pixmap(dpi=200, alpha=False)
    arr = np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, pix.n)
    return ocr.recognize(arr[:, :, ::-1].copy())


class WordModeDialog(QDialog):
    """How to build the Word file: exact look, flowing text, or Microsoft Word's own converter."""

    def __init__(self, parent=None):
        super().__init__(parent)
        self.setWindowTitle(tr("تحويل PDF إلى Word"))
        self.setLayoutDirection(Qt.RightToLeft if is_rtl() else Qt.LeftToRight)
        from PySide6.QtWidgets import QRadioButton
        lay = QVBoxLayout(self)
        self.opts = []
        items = [("exact", tr("مطابق للأصل (موصى به)"),
                  tr("كل صفحة تبدو كالأصل تماماً: الجداول والصور والألوان في مكانها، والنص قابل للتعديل فوقها.")),
                 ("flow", tr("نص متدفق سهل التعديل"),
                  tr("فقرات وجداول عادية يسهل تعديلها وإعادة ترتيبها، لكن الشكل قد يختلف قليلاً."))]
        if office.word_available():
            items.append(("word", tr("باستخدام Microsoft Word"),
                          tr("يستخدم محوّل Word المثبت في جهازك.")))
        last = settings.get("convert/word_mode") or "exact"
        for key, label, hint in items:
            rb = QRadioButton(label)
            rb.setChecked(key == last)
            h = QLabel(hint)
            h.setWordWrap(True)
            h.setObjectName("subtitle")
            h.setContentsMargins(24, 0, 0, 6)
            lay.addWidget(rb)
            lay.addWidget(h)
            self.opts.append((key, rb))
        if not any(rb.isChecked() for _, rb in self.opts):
            self.opts[0][1].setChecked(True)
        bb = QDialogButtonBox(QDialogButtonBox.Ok | QDialogButtonBox.Cancel)
        bb.button(QDialogButtonBox.Ok).setText(tr("تحويل"))
        bb.button(QDialogButtonBox.Cancel).setText(tr("إلغاء"))
        bb.accepted.connect(self.accept)
        bb.rejected.connect(self.reject)
        lay.addWidget(bb)
        self.setMinimumWidth(460)

    def mode(self) -> str:
        for key, rb in self.opts:
            if rb.isChecked():
                return key
        return "exact"


def convert_pdf(parent, src: str, kind: str, title: str | None = None, on_saved=None, mode: str | None = None):
    """kind: 'docx', 'xlsx' or 'pptx'. src: a PDF path."""
    base = os.path.splitext(os.path.basename(title or src))[0]
    if kind == "docx" and mode is None:
        dlg = WordModeDialog(parent)
        if dlg.exec() != QDialog.Accepted:
            return
        mode = dlg.mode()
        settings.set("convert/word_mode", mode)
    filt = {"docx": "Word (*.docx)", "xlsx": "Excel (*.xlsx)", "pptx": "PowerPoint (*.pptx)"}[kind]
    dst, _ = QFileDialog.getSaveFileName(parent, tr("حفظ باسم"), settings.save_path(f"{base}.{kind}"), filt)
    if not dst:
        return
    if not dst.lower().endswith("." + kind):
        dst += "." + kind

    def job(progress=None):
        return office.convert_pdf_to(src, dst, kind, mode or "exact", progress=progress, ocr_func=_ocr_page)

    run_with_progress(parent, tr("جارٍ التحويل..."), job, on_done=lambda _: _saved(parent, dst, on_saved))


def _saved(parent, path, on_saved=None):
    m = QMessageBox(parent)
    m.setWindowTitle(tr("تم"))
    m.setText(tr("تم الحفظ:") + f"\n{path}")
    open_btn = m.addButton(tr("فتح الملف"), QMessageBox.AcceptRole)
    m.addButton(tr("إغلاق"), QMessageBox.RejectRole)
    m.exec()
    if m.clickedButton() is open_btn:
        if on_saved and path.lower().endswith(".pdf"):
            on_saved(path)
        else:
            from PySide6.QtCore import QUrl
            from PySide6.QtGui import QDesktopServices
            QDesktopServices.openUrl(QUrl.fromLocalFile(path))


def office_files_to_pdf(parent, files: list[str], on_saved=None):
    if not files:
        return
    if len(files) == 1:
        base = os.path.splitext(os.path.basename(files[0]))[0]
        dst, _ = QFileDialog.getSaveFileName(parent, tr("حفظ PDF"), settings.save_path(base + ".pdf"), PDF_FILTER)
        if not dst:
            return
        targets = [(files[0], dst)]
    else:
        out = QFileDialog.getExistingDirectory(parent, tr("اختر مجلد الحفظ"), settings.save_dir())
        if not out:
            return
        targets = [(f, os.path.join(out, os.path.splitext(os.path.basename(f))[0] + ".pdf")) for f in files]

    def job(progress=None):
        errors = []
        for i, (s, d) in enumerate(targets):
            try:
                office.office_to_pdf(s, d)
            except Exception as e:
                errors.append(f"{os.path.basename(s)}: {e}")
            if progress:
                progress(i + 1, len(targets))
        return errors

    def done(errors):
        if errors:
            QMessageBox.warning(parent, tr("تنبيه"), tr("تعذر تحويل بعض الملفات (الملفات القديمة .doc و.xls تحتاج Microsoft Office):")
                                + "\n" + "\n".join(errors))
        ok = [d for s, d in targets if os.path.isfile(d)]
        if len(ok) == 1:
            _saved(parent, ok[0], on_saved)
        elif ok:
            QMessageBox.information(parent, tr("تم"), tr("تم تحويل {n} ملفات إلى:", n=len(ok)) + f"\n{os.path.dirname(ok[0])}")

    run_with_progress(parent, tr("جارٍ التحويل..."), job, on_done=done)


# ---------------------------------------------------------------- page
class ToolsPage(QWidget):
    """«أدوات المستندات»: one place for the conversion and document tools."""
    open_pdf = Signal(str)        # open a file in the editor
    go_merge = Signal()
    delete_pages_in = Signal(str)  # open in editor, then the delete-pages dialog

    def __init__(self):
        super().__init__()
        self.setObjectName("page")
        title = QLabel(tr("أدوات المستندات"))
        title.setObjectName("title")
        sub = QLabel(tr("تحويل ودمج وتلخيص المستندات، تعمل كلها بدون إنترنت."))
        sub.setObjectName("subtitle")
        grid = QGridLayout()
        grid.setSpacing(14)
        tiles = [
            ("mdi6.file-multiple-outline", "دمج ملفات PDF وOffice والصور في PDF واحد", "#1e88e5", self.go_merge.emit),
            ("mdi6.file-word-outline", "تحويل PDF إلى Word", "#2b579a", lambda: self._pick_pdf("docx")),
            ("mdi6.file-excel-outline", "تحويل PDF إلى Excel", "#217346", lambda: self._pick_pdf("xlsx")),
            ("mdi6.file-powerpoint-outline", "تحويل PDF إلى PowerPoint", "#c43e1c", lambda: self._pick_pdf("pptx")),
            ("mdi6.file-pdf-box", "تحويل Word أو Excel أو PowerPoint إلى PDF", "#8A0303", self._office_to_pdf),
            ("mdi6.folder-open-outline", "فتح ملف Word أو Excel أو PowerPoint", "#6d4c41", self._open_office),
            ("mdi6.file-remove-outline", "حذف عدة صفحات من PDF", "#e53935", self._delete_pages),
            ("mdi6.text-box-search-outline", "تلخيص ملف PDF", "#8e24aa", self._summary),
        ]
        for i, (icon_name, text, color, slot) in enumerate(tiles):
            b = tile_button(icon_name, tr(text), color, slot)
            grid.addWidget(b, i // 3, i % 3)
        note = QLabel(tr("التحويل من PDF يحافظ على شكل الصفحة كما هو (الجداول والصور والألوان) مع نص قابل للتعديل، "
                         "والصفحات الممسوحة تُقرأ بخاصية التعرف على النص في ويندوز. إذا كان Microsoft Office مثبتاً "
                         "يُستخدم لفتح ملفات Word وExcel وPowerPoint بنفس تنسيقها تماماً، وإلا يستخدم البرنامج محوّله الداخلي."))
        note.setWordWrap(True)
        note.setObjectName("subtitle")
        lay = QVBoxLayout(self)
        lay.setContentsMargins(28, 22, 28, 22)
        lay.addWidget(title)
        lay.addWidget(sub)
        lay.addSpacing(10)
        lay.addLayout(grid)
        lay.addSpacing(10)
        lay.addWidget(note)
        lay.addStretch()

    def _ask_pdf(self):
        p, _ = QFileDialog.getOpenFileName(self, tr("اختر ملف PDF"), settings.save_dir(), PDF_FILTER)
        return p

    def _pick_pdf(self, kind):
        p = self._ask_pdf()
        if p:
            convert_pdf(self, p, kind)

    def _office_to_pdf(self):
        files, _ = QFileDialog.getOpenFileNames(self, tr("اختر ملفات Word أو Excel أو PowerPoint"), settings.save_dir(), OFFICE_FILTER)
        office_files_to_pdf(self, files, on_saved=self.open_pdf.emit)

    def _open_office(self):
        p, _ = QFileDialog.getOpenFileName(self, tr("فتح ملف Word أو Excel أو PowerPoint"), settings.save_dir(), OFFICE_FILTER)
        if p:
            self.open_pdf.emit(p)

    def _delete_pages(self):
        p = self._ask_pdf()
        if p:
            self.delete_pages_in.emit(p)

    def _summary(self):
        p = self._ask_pdf()
        if p:
            summarize_pdf(self, p, os.path.basename(p))
