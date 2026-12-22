"""Persistent user settings (Windows registry: HKCU\\Software\\BSMScanner\\BSMScanner)."""
from __future__ import annotations

from PySide6.QtCore import QSettings

ORG = "BSMScanner"
APP = "BSMScanner"

DEFAULTS = {
    "language": "ar",           # ar | en  (the installer writes this value)
    "theme": "light",           # light | dark
    "ui_scale": 100,            # percent
    "ui_font": "Markazi Text",  # interface font family ("" = Windows default)
    "sidebar_compact": False,
    "printer/default": "",
    "recent_files": [],
    "save_dir": "",             # default folder for saved files ("" = Documents\\BSM Scanner)
    # scanning defaults
    "scan/profile": "document",  # document | photo
    "scan/doc_dpi": 300,
    "scan/doc_mode": "gray",
    "scan/doc_enhance": True,
    "scan/photo_scan": True,
    "scan/photo_dpi": 600,
    "scan/photo_mode": "color",
    "scan/photo_format": "jpg",
    "scan/device": "",
    "scan/feeder": False,
    "scan/continuous": False,
    "scan/native_ui": False,
    # editor defaults
    "editor/font_family": "Tahoma",
    "editor/font_size": 14.0,
    "editor/brush_size": 20,
    "editor/pin_tools": False,
    "convert/word_mode": "exact",  # exact | flow | word
}


def _qs() -> QSettings:
    return QSettings(ORG, APP)


def get(key: str):
    default = DEFAULTS.get(key)
    value = _qs().value(key, default)
    # QSettings on Windows returns strings for everything -> coerce to default's type
    if isinstance(default, bool):
        return value in (True, "true", "True", "1", 1)
    if isinstance(default, int) and not isinstance(default, bool):
        try:
            return int(value)
        except (TypeError, ValueError):
            return default
    if isinstance(default, float):
        try:
            return float(value)
        except (TypeError, ValueError):
            return default
    if isinstance(default, list):
        if value in (None, ""):
            return []
        return list(value) if isinstance(value, (list, tuple)) else [value]
    return value


def set(key: str, value) -> None:  # noqa: A001
    s = _qs()
    s.setValue(key, value)
    s.sync()


def default_save_dir() -> str:
    import os
    home = os.path.expanduser("~")
    docs = os.path.join(home, "Documents")
    return os.path.join(docs if os.path.isdir(docs) else home, "BSM Scanner")


def save_dir() -> str:
    """The folder where files are saved by default (created if missing)."""
    import os
    d = get("save_dir") or default_save_dir()
    try:
        os.makedirs(d, exist_ok=True)
    except OSError:
        d = default_save_dir()
        os.makedirs(d, exist_ok=True)
    return d


def save_path(name: str) -> str:
    """Suggested path for saving `name` (only its file name is kept) in the default folder."""
    import os
    return os.path.join(save_dir(), os.path.basename(name) or "document.pdf")


def add_recent(path: str, limit: int = 12) -> None:
    items = [p for p in get("recent_files") if p != path]
    items.insert(0, path)
    set("recent_files", items[:limit])


def migrate_from_old() -> None:
    """Copy settings saved by the previous name (PdfScanStudio) once."""
    new = _qs()
    # v2.3-2.5 "BSM Naskh" font was replaced by Markazi Text (its text copies correctly from PDFs)
    for key in ("ui_font", "editor/font_family"):
        if new.value(key) == "BSM Naskh":
            new.setValue(key, "Markazi Text")
    if new.value("migrated_v21", False) in (True, "true"):
        return
    old = QSettings("PdfScanStudio", "PdfScanStudio")
    for key in old.allKeys():
        if key != "language" and not new.contains(key):
            new.setValue(key, old.value(key))
    new.setValue("migrated_v21", True)
    new.sync()
