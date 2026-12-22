from __future__ import annotations

import os
import sys

from PySide6.QtCore import QSize, Qt, QUrl
from PySide6.QtGui import QAction, QKeySequence, QShortcut
from PySide6.QtGui import QDesktopServices, QFont
from PySide6.QtWidgets import (QApplication, QComboBox, QFileDialog, QLineEdit, QScrollArea, QDoubleSpinBox, QFontComboBox, QFormLayout, QFrame, QGridLayout, QGroupBox, QHBoxLayout,
                               QLabel, QListWidget, QListWidgetItem, QMainWindow, QMessageBox, QPushButton,
                               QSlider, QStackedWidget, QToolButton, QVBoxLayout, QWidget)

from ..core import settings, winintegration
from ..core.i18n import is_rtl, language, tr
from .common import file_icon, tile_button
from . import theme
from .devices_page import DevicesPage
from .editor_tab import EditorTab
from .enhance_tab import EnhanceTab
from .merge_tab import MergeTab
from .scan_tab import ScanTab

VERSION = "3.8"

# suggestions and more programs: the developer's contacts
CONTACT_WHATSAPP = "774728689"          # as Basem wrote it
CONTACT_WHATSAPP_INTL = "967774728689"  # with Yemen's country code for wa.me
CONTACT_EMAIL = "bsmsoft8@gmail.com"
DUA_TEXT = "اذكرني بدعوة لي وَلِوَالِدَيَّ في ظهر الغيب"


def open_whatsapp():
    QDesktopServices.openUrl(QUrl(f"https://wa.me/{CONTACT_WHATSAPP_INTL}"))


def open_email():
    QDesktopServices.openUrl(QUrl(f"mailto:{CONTACT_EMAIL}?subject=BSM%20Scanner"))


def contact_box() -> QGroupBox:
    g = QGroupBox(tr("الاقتراحات والمزيد من البرامج"))
    v = QVBoxLayout(g)
    lbl = QLabel(tr("لإرسال اقتراح أو طلب برامج أخرى تواصل معنا:"))
    lbl.setWordWrap(True)
    v.addWidget(lbl)
    row = QHBoxLayout()
    wa = QPushButton(theme.icon("mdi6.whatsapp", color="#25D366"), tr("واتساب") + f"  {CONTACT_WHATSAPP}")
    wa.clicked.connect(open_whatsapp)
    em = QPushButton(theme.icon("mdi6.email-outline"), CONTACT_EMAIL)
    em.clicked.connect(open_email)
    for b in (wa, em):
        b.setCursor(Qt.PointingHandCursor)
        row.addWidget(b)
    row.addStretch()
    v.addLayout(row)
    dua = QLabel(DUA_TEXT)
    dua.setWordWrap(True)
    dua.setStyleSheet("color: #B3121B; font-weight: bold; padding-top: 6px;")
    v.addWidget(dua)
    return g
DEVELOPER_AR = "باسم الحمادي"
DEVELOPER_EN = "Basem Al-Hammadi"


def app_name() -> str:
    return "BSM Scanner"


def developer() -> str:
    return DEVELOPER_AR if language() == "ar" else DEVELOPER_EN


# ------------------------------------------------------------------ home page
class HomePage(QWidget):
    def __init__(self, win: "MainWindow"):
        super().__init__()
        self.setObjectName("page")
        self.win = win
        title = QLabel(tr("مرحباً بك في {name}", name=app_name()))
        title.setObjectName("title")
        sub = QLabel(tr("كل ما تحتاجه لملفات PDF في مكان واحد: تحرير، مسح ضوئي، طباعة، دمج، تحسين، وإزالة بالذكاء الاصطناعي."))
        sub.setObjectName("subtitle")
        sub.setWordWrap(True)

        grid = QGridLayout()
        grid.setSpacing(14)
        tiles = [
            ("mdi6.folder-open-outline", "فتح ملف PDF", "#1e88e5", win.editor.open_dialog_and_show),
            ("mdi6.scanner", "مسح ضوئي", "#43a047", lambda: win.go("scan")),
            ("mdi6.microsoft-office", "تحرير Word وExcel وPowerPoint", "#d84315", lambda: win.go("office")),
            ("mdi6.file-image-plus-outline", "تحويل الصور إلى PDF", "#fb8c00", lambda: win.go("merge")),
            ("mdi6.image-auto-adjust", "تحسين الجودة والوضوح", "#8e24aa", lambda: win.go("enhance")),
            ("mdi6.auto-fix", "إزالة الأشياء بالذكاء الاصطناعي", "#e53935", win.start_ai_erase),
            ("mdi6.printer-outline", "طباعة ملف", "#546e7a", win.quick_print),
        ]
        for i, (icon_name, text, color, slot) in enumerate(tiles):
            b = tile_button(icon_name, tr(text), color, slot)
            grid.addWidget(b, i // 4, i % 4)

        recent_box = QGroupBox(tr("الملفات الأخيرة"))
        rl = QVBoxLayout(recent_box)
        self.recent = QListWidget()
        self.recent.itemActivated.connect(lambda it: win.open_in_editor(it.data(Qt.UserRole)))
        rl.addWidget(self.recent)

        self.default_box = QFrame()
        self.default_box.setObjectName("card")
        dl = QHBoxLayout(self.default_box)
        star = QLabel()
        star.setPixmap(theme.icon("mdi6.star-circle-outline", color=theme.colors()["accent"]).pixmap(30, 30))
        dl.addWidget(star)
        info = QLabel(tr("اجعل البرنامج عارض PDF الافتراضي لتفتح ملفاتك بنقرة مزدوجة مباشرة."))
        info.setWordWrap(True)
        dl.addWidget(info, 1)
        mk = QPushButton(theme.icon("mdi6.check-decagram", color="white"), tr("تعيين كبرنامج افتراضي"))
        mk.setObjectName("primary")
        mk.clicked.connect(win.make_default)
        dl.addWidget(mk)
        self.default_box.setVisible(sys.platform == "win32")

        lay = QVBoxLayout(self)
        lay.setContentsMargins(28, 22, 28, 22)
        lay.addWidget(title)
        lay.addWidget(sub)
        lay.addSpacing(10)
        lay.addLayout(grid)
        lay.addSpacing(8)
        lay.addWidget(self.default_box)
        lay.addWidget(recent_box, 1)

    def showEvent(self, e):
        super().showEvent(e)
        self.refresh()

    def refresh(self):
        self.recent.clear()
        for p in settings.get("recent_files"):
            if os.path.isfile(p):
                icon = file_icon(p)
                it = QListWidgetItem(icon, f"{os.path.basename(p)}    —    {os.path.dirname(p)}")
                it.setData(Qt.UserRole, p)
                self.recent.addItem(it)
        if not self.recent.count():
            it = QListWidgetItem(tr("لا توجد ملفات حديثة بعد"))
            it.setFlags(Qt.NoItemFlags)
            self.recent.addItem(it)


# ------------------------------------------------------------------ settings page
class SettingsPage(QWidget):
    def __init__(self, win: "MainWindow"):
        super().__init__()
        self.setObjectName("page")
        self.win = win

        g1 = QGroupBox(tr("المظهر واللغة"))
        f1 = QFormLayout(g1)
        self.lang = QComboBox()
        self.lang.addItem("العربية", "ar")
        self.lang.addItem("English", "en")
        self.lang.setCurrentIndex(0 if language() == "ar" else 1)
        self.lang.currentIndexChanged.connect(self.change_language)
        f1.addRow(tr("لغة البرنامج:"), self.lang)
        self.theme = QComboBox()
        self.theme.addItem(tr("فاتح"), "light")
        self.theme.addItem(tr("داكن"), "dark")
        self.theme.setCurrentIndex(0 if theme.theme() == "light" else 1)
        self.theme.currentIndexChanged.connect(lambda: win.set_theme(self.theme.currentData()))
        f1.addRow(tr("المظهر:"), self.theme)
        row = QHBoxLayout()
        self.scale = QSlider(Qt.Horizontal)
        self.scale.setRange(70, 200)
        self.scale.setSingleStep(10)
        self.scale.setPageStep(10)
        self.scale.setValue(theme.scale())
        self.scale_lbl = QLabel(f"{theme.scale()}%")
        self.scale.valueChanged.connect(lambda v: self.scale_lbl.setText(f"{v}%"))
        self.scale.sliderReleased.connect(lambda: win.set_ui_scale(self.scale.value()))
        row.addWidget(self.scale, 1)
        row.addWidget(self.scale_lbl)
        f1.addRow(tr("حجم الواجهة (تكبير/تصغير):"), row)

        gf = QGroupBox(tr("الخطوط"))
        ff = QFormLayout(gf)
        self.ui_font = QFontComboBox()
        if theme.font():
            self.ui_font.setCurrentFont(QFont(theme.font()))
        else:
            self.ui_font.setCurrentFont(QApplication.font())
        self.ui_font.currentFontChanged.connect(lambda f: win.set_ui_font(f.family()))
        reset = QPushButton(theme.icon("mdi6.restore"), tr("الافتراضي"))
        reset.clicked.connect(lambda: win.set_ui_font(""))
        r1 = QHBoxLayout()
        r1.addWidget(self.ui_font, 1)
        r1.addWidget(reset)
        claude_btn = QPushButton(theme.icon("mdi6.format-font"), tr("خط كلاود"))
        claude_btn.setToolTip(tr("خط نسخ عربي مشابه للخط الذي تقرأ به في Claude، للواجهة والكتابة"))
        claude_btn.clicked.connect(self._use_claude_font)
        r1.addWidget(claude_btn)
        ff.addRow(tr("خط واجهة البرنامج:"), r1)
        self.write_font = QFontComboBox()
        self.write_font.setCurrentFont(QFont(settings.get("editor/font_family")))
        self.write_font.currentFontChanged.connect(self._write_font_changed)
        self.write_size = QDoubleSpinBox()
        self.write_size.setRange(4, 200)
        self.write_size.setValue(settings.get("editor/font_size"))
        self.write_size.valueChanged.connect(self._write_font_changed)
        r2 = QHBoxLayout()
        r2.addWidget(self.write_font, 1)
        r2.addWidget(QLabel(tr("الحجم:")))
        r2.addWidget(self.write_size)
        ff.addRow(tr("خط الكتابة الافتراضي على الملفات:"), r2)

        gs = QGroupBox(tr("مجلد الحفظ الافتراضي"))
        fs = QVBoxLayout(gs)
        fs.addWidget(QLabel(tr("تفتح نوافذ الحفظ في هذا المجلد دائماً، وتُحفظ فيه الملفات المستلمة من الجوال.")))
        rs = QHBoxLayout()
        self.save_dir_edit = QLineEdit(settings.save_dir())
        self.save_dir_edit.setReadOnly(True)
        self.save_dir_edit.setLayoutDirection(Qt.LeftToRight)
        rs.addWidget(self.save_dir_edit, 1)
        ch = QPushButton(theme.icon("mdi6.folder-edit-outline"), tr("تغيير..."))
        ch.clicked.connect(self._choose_save_dir)
        op = QPushButton(theme.icon("mdi6.folder-open-outline"), tr("فتح المجلد"))
        op.clicked.connect(lambda: QDesktopServices.openUrl(QUrl.fromLocalFile(settings.save_dir())))
        rs_reset = QPushButton(theme.icon("mdi6.restore"), tr("الافتراضي"))
        rs_reset.clicked.connect(lambda: self._set_save_dir(""))
        rs.addWidget(ch)
        rs.addWidget(op)
        rs.addWidget(rs_reset)
        fs.addLayout(rs)

        g2 = QGroupBox(tr("ملفات PDF"))
        f2 = QVBoxLayout(g2)
        f2.addWidget(QLabel(tr("سجّل البرنامج كعارض PDF الافتراضي في ويندوز ليفتح الملفات بنقرة مزدوجة.")))
        mk = QPushButton(theme.icon("mdi6.check-decagram"), tr("تعيين كبرنامج افتراضي لملفات PDF"))
        mk.clicked.connect(win.make_default)
        f2.addWidget(mk)

        g3 = QGroupBox(tr("حول البرنامج"))
        f3 = QVBoxLayout(g3)
        about = QLabel(win.about_html())
        about.setWordWrap(True)
        about.setTextFormat(Qt.RichText)
        f3.addWidget(about)

        lay = QVBoxLayout(self)
        lay.setContentsMargins(28, 22, 28, 22)
        lay.addWidget(g1)
        lay.addWidget(gf)
        lay.addWidget(gs)
        lay.addWidget(g2)
        lay.addWidget(contact_box())
        lay.addWidget(g3)
        lay.addStretch()

    def _use_claude_font(self):
        from app.core.fonts import CLAUDE_FONT
        self.ui_font.setCurrentFont(QFont(CLAUDE_FONT))   # triggers set_ui_font
        self.win.set_ui_font(CLAUDE_FONT)
        self.write_font.setCurrentFont(QFont(CLAUDE_FONT))
        self._write_font_changed()

    def _choose_save_dir(self):
        d = QFileDialog.getExistingDirectory(self, tr("اختر مجلد الحفظ الافتراضي"), settings.save_dir())
        if d:
            self._set_save_dir(d)

    def _set_save_dir(self, d: str):
        settings.set("save_dir", d)
        self.save_dir_edit.setText(settings.save_dir())
        self.win.statusBar().showMessage(tr("مجلد الحفظ الافتراضي:") + " " + settings.save_dir(), 6000)

    def _write_font_changed(self, *a):
        family = self.write_font.currentFont().family()
        settings.set("editor/font_family", family)
        settings.set("editor/font_size", self.write_size.value())
        self.win.editor.font_family = family
        self.win.editor.font_size = self.write_size.value()

    def change_language(self):
        lang = self.lang.currentData()
        if lang == language():
            return
        settings.set("language", lang)
        QMessageBox.information(self, "Language / اللغة",
                                "سيتم تطبيق اللغة عند إعادة تشغيل البرنامج.\nThe language will change after restarting the app.")


# ------------------------------------------------------------------ main window
class MainWindow(QMainWindow):
    PAGES = [
        ("home", "الرئيسية", "mdi6.home-outline"),
        ("editor", "محرر PDF", "mdi6.file-document-edit-outline"),
        ("office", "محرر Office", "mdi6.microsoft-office"),
        ("merge", "تحويل ودمج", "mdi6.file-multiple-outline"),
        ("tools", "أدوات المستندات", "mdi6.toolbox-outline"),
        ("scan", "المسح الضوئي", "mdi6.scanner"),
        ("enhance", "تحسين الجودة", "mdi6.image-auto-adjust"),
        ("devices", "الطابعات والماسحات", "mdi6.printer-check"),
        ("settings", "الإعدادات", "mdi6.cog-outline"),
    ]

    def __init__(self, open_path: str | None = None):
        super().__init__()
        self.setWindowTitle(app_name())
        self.setLayoutDirection(Qt.RightToLeft if is_rtl() else Qt.LeftToRight)
        self.resize(1320, 860)
        self.setMinimumSize(900, 600)

        self.editor = EditorTab()
        self.editor.open_dialog_and_show = self._open_and_show
        self.merge = MergeTab()
        self.scan = ScanTab()
        self.enh = EnhanceTab()
        self.devices = DevicesPage()
        self.devices.go_scan.connect(lambda: (self.go("scan"), self.scan.do_scan()))
        self.editor.scan_provider = self.scan.scan_pages
        from .doc_tools import ToolsPage
        self.tools = ToolsPage()
        self.tools.open_pdf.connect(self.open_in_editor)
        self.tools.go_merge.connect(lambda: self.go("merge"))
        self.tools.delete_pages_in.connect(self._delete_pages_in)
        from .office_page import OfficePage
        self.office = OfficePage()
        self.office.open_pdf.connect(self.open_in_editor)
        self.office.status.connect(lambda msg: self.statusBar().showMessage(msg, 8000))
        self.editor.office_opener = self.open_office
        self.home = HomePage(self)
        self.settings_page = SettingsPage(self)
        self.pages = {"home": self.home, "editor": self.editor, "merge": self.merge, "scan": self.scan,
                      "enhance": self.enh, "devices": self.devices, "tools": self.tools, "office": self.office,
                      "settings": self.settings_page}

        self.stack = QStackedWidget()
        self._stack_widget = {}
        for key, _, _ in self.PAGES:
            w = self.pages[key]
            if key == "settings":  # long page: scroll on small screens
                sa = QScrollArea()
                sa.setWidget(w)
                sa.setWidgetResizable(True)
                sa.setFrameShape(QFrame.NoFrame)
                w = sa
            self._stack_widget[key] = w
            self.stack.addWidget(w)

        # sidebar
        side = QFrame()
        self.side = side
        side.setObjectName("sidebar")
        side.setFixedWidth(230)
        sl = QVBoxLayout(side)
        sl.setContentsMargins(0, 0, 0, 0)
        brand = QLabel("BSM Scanner")
        brand.setObjectName("brand")
        brand_sub = QLabel(tr("الماسح والمحرر الشامل لملفات PDF"))
        brand_sub.setObjectName("brandSub")
        sl.addWidget(brand)
        sl.addWidget(brand_sub)
        self.brand, self.brand_sub = brand, brand_sub
        self.nav = QListWidget()
        self.nav.setObjectName("nav")
        self.nav.setIconSize(QSize(22, 22))
        for key, label, icon_name in self.PAGES:
            it = QListWidgetItem(theme.icon(icon_name, color="#c9d6ea"), "  " + tr(label))
            it.setData(Qt.UserRole, key)
            self.nav.addItem(it)
        self.nav.currentRowChanged.connect(self._nav_changed)
        sl.addWidget(self.nav, 1)
        credit = QLabel(tr("برمجة: {name}", name=developer()) + f"\n{tr('الإصدار')} {VERSION}")
        credit.setObjectName("credit")
        sl.addWidget(credit)
        self.credit = credit

        # header
        header = QFrame()
        header.setObjectName("header")
        hl = QHBoxLayout(header)
        hl.setContentsMargins(18, 8, 18, 8)
        menu_btn = QToolButton()
        menu_btn.setIcon(theme.icon("mdi6.menu"))
        menu_btn.setIconSize(QSize(24, 24))
        menu_btn.setToolTip(tr("تصغير/تكبير القائمة الجانبية"))
        menu_btn.clicked.connect(self.toggle_sidebar)
        hl.addWidget(menu_btn)
        self.title = QLabel()
        self.title.setObjectName("title")
        hl.addWidget(self.title)
        hl.addStretch()
        for icon_name, tip, slot in [
                ("mdi6.format-font-size-decrease", "تصغير الواجهة", lambda: self.set_ui_scale(theme.scale() - 10)),
                ("mdi6.format-font-size-increase", "تكبير الواجهة", lambda: self.set_ui_scale(theme.scale() + 10)),
                ("mdi6.theme-light-dark", "الوضع الداكن / الفاتح", self.toggle_theme),
                ("mdi6.message-text-outline", "الاقتراحات والمزيد من البرامج", self.contact),
                ("mdi6.information-outline", "حول البرنامج", self.about)]:
            b = QToolButton()
            b.setIcon(theme.icon(icon_name))
            b.setIconSize(QSize(22, 22))
            b.setToolTip(tr(tip))
            b.clicked.connect(slot)
            hl.addWidget(b)
        self.header_buttons = header

        right = QWidget()
        rl = QVBoxLayout(right)
        rl.setContentsMargins(0, 0, 0, 0)
        rl.setSpacing(0)
        rl.addWidget(header)
        rl.addWidget(self.stack, 1)

        central = QWidget()
        cl = QHBoxLayout(central)
        cl.setContentsMargins(0, 0, 0, 0)
        cl.setSpacing(0)
        cl.addWidget(side)
        cl.addWidget(right, 1)
        self.setCentralWidget(central)

        for t in (self.editor, self.merge, self.scan, self.enh, self.devices):
            t.status.connect(lambda msg: self.statusBar().showMessage(msg, 8000))
        self.merge.open_in_editor.connect(self.open_in_editor)
        self.editor.reading_requested.connect(self.toggle_reading)
        self.scan.open_in_editor.connect(self.open_in_editor)

        # window-level shortcuts for interface zoom & full screen
        for seq, slot in [("Ctrl+Shift+=", lambda: self.set_ui_scale(theme.scale() + 10)),
                          ("Ctrl+Shift+-", lambda: self.set_ui_scale(theme.scale() - 10)),
                          ("F11", self.toggle_reading)]:
            a = QAction(self)
            a.setShortcut(QKeySequence(seq))
            a.triggered.connect(slot)
            self.addAction(a)

        self.setAcceptDrops(True)
        self.set_sidebar_compact(settings.get("sidebar_compact"))
        self.statusBar().showMessage(tr("جاهز") + "   —   " + tr("يمكنك سحب الملفات وإفلاتها في أي مكان داخل البرنامج"))
        self.nav.setCurrentRow(0)
        if open_path:
            self.open_in_editor(open_path)

    # ---------------------------------------------------------- navigation
    def _nav_changed(self, row):
        key, label, _ = self.PAGES[row]
        self.stack.setCurrentWidget(self._stack_widget[key])
        self.title.setText(tr(label))

    def go(self, key):
        for i, (k, _, _) in enumerate(self.PAGES):
            if k == key:
                self.nav.setCurrentRow(i)

    def _open_and_show(self):
        self.go("editor")
        self.editor.open_dialog()

    def open_office(self, path):
        """Word, Excel and PowerPoint files open in their own editor."""
        self.go("office")
        self.office.open_path(path)

    def open_in_editor(self, path):
        from ..core import office_host
        if office_host.can_edit(path):
            return self.open_office(path)
        if self.editor.maybe_save():
            self.go("editor")
            self.editor.open_file(path)

    def start_ai_erase(self):
        self.go("editor")
        if self.editor.doc is None:
            self.editor.open_dialog()
        if self.editor.doc is not None:
            self.editor.set_tool("ai_erase")

    def quick_print(self):
        self.go("editor")
        if self.editor.doc is None:
            self.editor.open_dialog()
        if self.editor.doc is not None:
            self.editor.print_doc()

    # ---------------------------------------------------------- sidebar
    def set_sidebar_compact(self, compact: bool):
        settings.set("sidebar_compact", compact)
        self.side.setFixedWidth(68 if compact else 230)
        for w in (self.brand_sub, self.credit):
            w.setVisible(not compact)
        self.brand.setText("BSM" if compact else "BSM Scanner")
        for i, (key, label, _) in enumerate(self.PAGES):
            it = self.nav.item(i)
            it.setText("" if compact else "  " + tr(label))
            it.setToolTip(tr(label))
        self._compact = compact

    def _delete_pages_in(self, path):
        self.open_in_editor(path)
        if self.editor.doc is not None:
            self.editor.delete_pages_dialog()

    def toggle_sidebar(self):
        self.set_sidebar_compact(not getattr(self, "_compact", False))

    # ---------------------------------------------------------- drag & drop anywhere
    def dragEnterEvent(self, e):
        if e.mimeData().hasUrls():
            e.acceptProposedAction()

    def dragMoveEvent(self, e):
        if e.mimeData().hasUrls():
            e.acceptProposedAction()

    def dropEvent(self, e):
        from ..core.pdf_ops import IMAGE_EXTS
        paths = []
        for u in e.mimeData().urls():
            p = u.toLocalFile()
            if os.path.isdir(p):
                paths += sorted(os.path.join(p, f) for f in os.listdir(p))
            elif p:
                paths.append(p)
        from .common import OFFICE_EXTS
        paths = [p for p in paths if os.path.splitext(p)[1].lower() in IMAGE_EXTS | {".pdf"} | OFFICE_EXTS]
        if not paths:
            self.statusBar().showMessage(tr("نوع الملف غير مدعوم"), 5000)
            return
        e.acceptProposedAction()
        current = self.stack.currentWidget()
        if current is self.enh:
            self.enh.list.add_files(paths)
        elif current is self.scan:
            self.scan.list.add_files(paths)
        elif current is self.editor and self.editor.doc is not None:
            self.editor.handle_dropped(paths)
        elif len(paths) == 1:
            self.open_in_editor(paths[0])
        else:
            self.merge.list.add_files(paths)
            self.go("merge")
            self.statusBar().showMessage(tr("أُضيفت {n} ملفات إلى قائمة الدمج", n=len(paths)), 6000)

    # ---------------------------------------------------------- appearance
    def set_ui_font(self, family: str):
        settings.set("ui_font", family)
        theme.apply(QApplication.instance(), theme.theme(), theme.scale(), family)
        f = QApplication.font()
        if family:
            f.setFamily(family)
        QApplication.setFont(f)

    def set_theme(self, name):
        settings.set("theme", name)
        theme.apply(QApplication.instance(), name, theme.scale())
        self.editor.view.setBackgroundBrush(Qt.GlobalColor.transparent)
        from PySide6.QtGui import QColor
        self.editor.view.setBackgroundBrush(QColor(theme.colors()["canvas"]))

    def toggle_theme(self):
        name = "dark" if theme.theme() == "light" else "light"
        self.set_theme(name)
        i = self.settings_page.theme.findData(name)
        self.settings_page.theme.blockSignals(True)
        self.settings_page.theme.setCurrentIndex(i)
        self.settings_page.theme.blockSignals(False)

    def set_ui_scale(self, value):
        value = max(70, min(200, int(value)))
        settings.set("ui_scale", value)
        theme.apply(QApplication.instance(), theme.theme(), value)
        self.settings_page.scale.setValue(value)
        self.statusBar().showMessage(tr("حجم الواجهة") + f" {value}%", 3000)

    def toggle_reading(self):
        """F11: in the editor with a file open = reading mode (only the page, full screen);
        elsewhere plain full screen."""
        if getattr(self, "_reading", None) is not None:
            return self.exit_reading()
        if self.stack.currentWidget() is not self.editor or not self.editor.doc:
            return self.toggle_fullscreen()
        self._reading = {"max": self.isMaximized(), "full": self.isFullScreen()}
        self.side.hide()
        self.header_buttons.hide()
        self.statusBar().hide()
        self.editor.set_reading(True)
        self.showFullScreen()
        if not hasattr(self, "_reading_exit"):
            b = QToolButton(self.editor.view)
            b.setIcon(theme.icon("mdi6.fullscreen-exit"))
            b.setIconSize(QSize(26, 26))
            b.setToolTip(tr("خروج من وضع القراءة (Esc)"))
            b.setStyleSheet("QToolButton {background: rgba(60,60,60,150); border-radius: 6px; padding: 4px;}"
                            "QToolButton:hover {background: rgba(179,18,27,200);}")
            b.setIcon(theme.icon("mdi6.fullscreen-exit", color="white"))
            b.clicked.connect(self.exit_reading)
            self._reading_exit = b
            self._reading_esc = QShortcut(QKeySequence(Qt.Key_Escape), self)
            self._reading_esc.activated.connect(self.exit_reading)
        self._reading_esc.setEnabled(True)
        self._reading_exit.move(8, 8)
        self._reading_exit.show()
        self._reading_exit.raise_()
        self.statusBar().showMessage(tr("وضع القراءة: Esc للخروج"), 4000)

    def exit_reading(self):
        state = getattr(self, "_reading", None)
        if state is None:
            return
        self._reading = None
        self._reading_esc.setEnabled(False)
        self._reading_exit.hide()
        self.side.show()
        self.header_buttons.show()
        self.statusBar().show()
        self.editor.set_reading(False)
        if state["full"]:
            return
        self.showMaximized() if state["max"] else self.showNormal()

    def toggle_fullscreen(self):
        self.showNormal() if self.isFullScreen() else self.showFullScreen()

    # ---------------------------------------------------------- windows integration
    def make_default(self):
        if sys.platform != "win32":
            QMessageBox.information(self, tr("عارض PDF الافتراضي"), tr("هذه الميزة متاحة على ويندوز فقط."))
            return
        try:
            winintegration.make_default_pdf_app()
            QMessageBox.information(self, tr("عارض PDF الافتراضي"),
                                    tr("فُتحت إعدادات ويندوز. اختر «BSM Scanner» لنوع الملف ‎.pdf لإتمام التعيين."))
        except Exception as e:
            QMessageBox.warning(self, tr("خطأ"), str(e))

    # ---------------------------------------------------------- about
    def about_html(self) -> str:
        return (f"<h3>{app_name()} — {tr('الإصدار')} {VERSION}</h3>"
                f"<p><b>{tr('برمجة وتطوير:')}</b> {developer()}</p>"
                f"<p>• {tr('الطباعة على أي طابعة مثبتة في ويندوز')}<br>"
                f"• {tr('المسح الضوئي كصورة أو كمستند من أي ماسح يدعم WIA')}<br>"
                f"• {tr('الكتابة بأي خط في الجهاز، والرسم والتظليل والتوقيع على ملفات PDF')}<br>"
                f"• {tr('فرشاة تغطية بأحجام مختلفة مع أخذ اللون من الملف')}<br>"
                f"• {tr('إزالة الأشياء من الصور والملفات بالذكاء الاصطناعي')}<br>"
                f"• {tr('تحويل ودمج الصور وملفات PDF، وتحسين الجودة والوضوح')}</p>"
                f"<p><b>{tr('الاقتراحات والمزيد من البرامج:')}</b><br>"
                f"{tr('واتساب')}: {CONTACT_WHATSAPP}<br>{tr('البريد')}: {CONTACT_EMAIL}</p>"
                f"<p style='color:#B3121B'><b>{DUA_TEXT}</b></p>"
                f"<p style='color:gray'>© {developer()}</p>")

    def contact(self):
        box = QMessageBox(self)
        box.setWindowTitle(tr("الاقتراحات والمزيد من البرامج"))
        box.setText(tr("لإرسال اقتراح أو طلب برامج أخرى تواصل معنا:") +
                    f"\n\n{tr('واتساب')}: {CONTACT_WHATSAPP}\n{tr('البريد')}: {CONTACT_EMAIL}\n\n{DUA_TEXT}")
        wa = box.addButton(tr("واتساب"), QMessageBox.ActionRole)
        wa.setIcon(theme.icon("mdi6.whatsapp", color="#25D366"))
        em = box.addButton(tr("البريد"), QMessageBox.ActionRole)
        em.setIcon(theme.icon("mdi6.email-outline"))
        box.addButton(tr("إغلاق"), QMessageBox.RejectRole)
        box.exec()
        if box.clickedButton() is wa:
            open_whatsapp()
        elif box.clickedButton() is em:
            open_email()

    def about(self):
        QMessageBox.about(self, tr("حول البرنامج"), self.about_html())

    def closeEvent(self, e):
        if self.editor.maybe_save() and self.office.maybe_save():
            e.accept()
        else:
            e.ignore()
