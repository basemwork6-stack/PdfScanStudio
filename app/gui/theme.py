"""Look & feel: light/dark palettes, scalable stylesheet and icons."""
from __future__ import annotations

from PySide6.QtGui import QColor, QIcon, QPalette
from PySide6.QtWidgets import QApplication

PALETTES = {
    "light": dict(bg="#f4f6fa", panel="#ffffff", side="#0f2747", side_text="#c9d6ea", side_sel="#1e88e5",
                  text="#1c2430", sub="#5b6676", border="#dde3ec", accent="#1e88e5", accent2="#1565c0",
                  hover="#e9f2fd", canvas="#525a66", input="#ffffff"),
    "dark": dict(bg="#161a21", panel="#1f242d", side="#0d1117", side_text="#9fb0c6", side_sel="#2f81f7",
                 text="#e6edf3", sub="#9aa7b6", border="#2f3743", accent="#2f81f7", accent2="#1f6feb",
                 hover="#263040", canvas="#0f1318", input="#262c36"),
}

_current = {"theme": "light", "scale": 100, "font": ""}


def colors() -> dict:
    return PALETTES[_current["theme"]]


def icon(name: str, color: str | None = None, **kw) -> QIcon:
    try:
        import qtawesome as qta
        return qta.icon(name, color=color or colors()["text"], **kw)
    except Exception:
        return QIcon()


def stylesheet() -> str:
    c = colors()
    s = _current["scale"] / 100.0
    fs = round(10 * s, 1)
    from ..core.i18n import is_rtl
    side = "right" if is_rtl() else "left"
    family = f'font-family: "{_current["font"]}";' if _current["font"] else ""
    return f"""
    QWidget {{ font-size: {fs}pt; color: {c['text']}; {family} }}
    QMainWindow, QStackedWidget, QDialog {{ background: {c['bg']}; }}
    QWidget#page {{ background: {c['bg']}; }}
    QFrame#sidebar {{ background: {c['side']}; border: none; }}
    QLabel#brand {{ color: white; font-size: {round(13*s,1)}pt; font-weight: bold; padding: 14px 10px 4px 10px; }}
    QLabel#brandSub {{ color: {c['side_text']}; font-size: {round(8.5*s,1)}pt; padding: 0 10px 14px 10px; }}
    QListWidget#nav {{ background: transparent; border: none; outline: 0; }}
    QListWidget#nav::item {{ color: {c['side_text']}; padding: {int(11*s)}px {int(12*s)}px; margin: 2px 8px; border-radius: 8px; }}
    QListWidget#nav::item:hover {{ background: rgba(255,255,255,0.07); color: white; }}
    QListWidget#nav::item:selected {{ background: {c['side_sel']}; color: white; }}
    QLabel#credit {{ color: {c['side_text']}; font-size: {round(8*s,1)}pt; padding: 10px; }}
    QFrame#header {{ background: {c['panel']}; border-bottom: 1px solid {c['border']}; }}
    QLabel#title {{ font-size: {round(14*s,1)}pt; font-weight: bold; }}
    QLabel#subtitle {{ color: {c['sub']}; }}
    QFrame#card {{ background: {c['panel']}; border: 1px solid {c['border']}; border-radius: 12px; }}
    QPushButton#tile {{ background: {c['panel']}; border: 1px solid {c['border']}; border-radius: 12px;
                        padding: {int(16*s)}px; text-align: center; font-weight: bold; }}
    QPushButton#tile:hover {{ border: 1px solid {c['accent']}; background: {c['hover']}; }}
    QPushButton {{ background: {c['panel']}; border: 1px solid {c['border']}; border-radius: 7px; padding: {int(6*s)}px {int(12*s)}px; }}
    QPushButton:hover {{ background: {c['hover']}; border-color: {c['accent']}; }}
    QPushButton:checked {{ background: {c['accent']}; color: white; border-color: {c['accent']}; }}
    QPushButton#primary {{ background: {c['accent']}; color: white; border: none; font-weight: bold; padding: {int(8*s)}px {int(18*s)}px; }}
    QPushButton#primary:hover {{ background: {c['accent2']}; }}
    QToolBar {{ background: {c['panel']}; border: 1px solid {c['border']}; border-radius: 8px; padding: 3px; spacing: 2px; }}
    QToolButton {{ border: 1px solid transparent; border-radius: 6px; padding: 4px 6px; }}
    QToolButton:hover {{ background: {c['hover']}; border-color: {c['border']}; }}
    QToolButton:checked {{ background: {c['accent']}; color: white; }}
    QGroupBox {{ background: {c['panel']}; border: 1px solid {c['border']}; border-radius: 10px; margin-top: 20px; padding: 12px 10px 10px 10px; font-weight: bold; }}
    QGroupBox::title {{ subcontrol-origin: margin; subcontrol-position: top {side}; padding: 2px 8px; color: {c['accent']}; }}
    QListWidget, QScrollArea, QPlainTextEdit, QLineEdit, QComboBox, QSpinBox, QDoubleSpinBox, QFontComboBox {{
        background: {c['input']}; border: 1px solid {c['border']}; border-radius: 6px; padding: 3px; }}
    QComboBox QAbstractItemView {{ background: {c['input']}; selection-background-color: {c['accent']}; }}
    QListWidget::item:selected {{ background: {c['accent']}; color: white; border-radius: 6px; }}
    QStatusBar {{ background: {c['panel']}; border-top: 1px solid {c['border']}; color: {c['sub']}; }}
    QMenuBar, QMenu {{ background: {c['panel']}; }}
    QMenu::item:selected {{ background: {c['accent']}; color: white; }}
    QProgressBar {{ border: 1px solid {c['border']}; border-radius: 6px; text-align: center; }}
    QProgressBar::chunk {{ background: {c['accent']}; border-radius: 6px; }}
    QRadioButton, QCheckBox {{ spacing: 6px; }}
    QSlider::groove:horizontal {{ height: 6px; background: {c['border']}; border-radius: 3px; }}
    QSlider::handle:horizontal {{ background: {c['accent']}; width: 16px; margin: -6px 0; border-radius: 8px; }}
    """


def apply(app: QApplication, theme: str, scale: int, font: str | None = None) -> None:
    if font is not None:
        _current["font"] = font
    _current["theme"] = theme if theme in PALETTES else "light"
    _current["scale"] = max(70, min(200, int(scale)))
    c = colors()
    pal = app.palette()
    pal.setColor(QPalette.Window, QColor(c["bg"]))
    pal.setColor(QPalette.WindowText, QColor(c["text"]))
    pal.setColor(QPalette.Base, QColor(c["input"]))
    pal.setColor(QPalette.Text, QColor(c["text"]))
    pal.setColor(QPalette.Button, QColor(c["panel"]))
    pal.setColor(QPalette.ButtonText, QColor(c["text"]))
    pal.setColor(QPalette.Highlight, QColor(c["accent"]))
    pal.setColor(QPalette.HighlightedText, QColor("white"))
    pal.setColor(QPalette.ToolTipBase, QColor(c["panel"]))
    pal.setColor(QPalette.ToolTipText, QColor(c["text"]))
    app.setPalette(pal)
    app.setStyleSheet(stylesheet())


def scale() -> int:
    return _current["scale"]


def theme() -> str:
    return _current["theme"]


def font() -> str:
    return _current["font"]
