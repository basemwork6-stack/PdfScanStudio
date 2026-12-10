from __future__ import annotations

from PySide6.QtCore import Qt
from PySide6.QtWidgets import QMainWindow, QMessageBox, QTabWidget

from .editor_tab import EditorTab
from .enhance_tab import EnhanceTab
from .merge_tab import MergeTab
from .scan_tab import ScanTab

APP_NAME = "برنامج PDF الشامل"
VERSION = "1.0"

STYLE = """
QWidget { font-size: 10pt; }
QTabBar::tab { padding: 10px 22px; font-size: 11pt; }
QTabBar::tab:selected { background: #1565c0; color: white; border-radius: 4px; }
QPushButton { padding: 6px 12px; }
QPushButton#primary { background: #1565c0; color: white; font-weight: bold; border-radius: 4px; padding: 8px 18px; }
QPushButton#primary:hover { background: #0d47a1; }
QToolBar { spacing: 4px; }
QGroupBox { font-weight: bold; }
"""


class MainWindow(QMainWindow):
    def __init__(self, open_path: str | None = None):
        super().__init__()
        self.setWindowTitle(APP_NAME)
        self.setLayoutDirection(Qt.RightToLeft)
        self.resize(1250, 820)
        self.setStyleSheet(STYLE)

        self.tabs = QTabWidget()
        self.editor = EditorTab()
        self.merge = MergeTab()
        self.scan = ScanTab()
        self.enh = EnhanceTab()
        self.tabs.addTab(self.editor, "✎ محرر PDF والكتابة")
        self.tabs.addTab(self.merge, "📄 تحويل ودمج الصور إلى PDF")
        self.tabs.addTab(self.scan, "📠 المسح الضوئي")
        self.tabs.addTab(self.enh, "✨ تحسين الجودة والوضوح")
        self.setCentralWidget(self.tabs)

        for t in (self.editor, self.merge, self.scan, self.enh):
            t.status.connect(lambda msg: self.statusBar().showMessage(msg, 8000))
        self.merge.open_in_editor.connect(self.open_in_editor)
        self.scan.open_in_editor.connect(self.open_in_editor)

        menu = self.menuBar().addMenu("مساعدة")
        menu.addAction("حول البرنامج", self.about)
        self.statusBar().showMessage("مرحباً! اختر من التبويبات بالأعلى.")

        if open_path:
            self.open_in_editor(open_path)

    def open_in_editor(self, path):
        if self.editor.maybe_save():
            self.editor.open_file(path)
            self.tabs.setCurrentWidget(self.editor)

    def about(self):
        QMessageBox.about(self, "حول البرنامج",
                          f"<b>{APP_NAME}</b> — الإصدار {VERSION}<br><br>"
                          "• الطباعة على أي طابعة مثبتة في ويندوز<br>"
                          "• المسح الضوئي من أي ماسح يدعم WIA<br>"
                          "• الكتابة والرسم والتظليل والتوقيع على ملفات PDF<br>"
                          "• تحويل ودمج الصور وملفات PDF<br>"
                          "• تحسين جودة ووضوح الصور والملفات بالذكاء الاصطناعي")

    def closeEvent(self, e):
        if self.editor.maybe_save():
            e.accept()
        else:
            e.ignore()
