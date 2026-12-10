"""Persistent user settings (Windows registry: HKCU\\Software\\PdfScanStudio\\PdfScanStudio)."""
from __future__ import annotations

from PySide6.QtCore import QSettings

ORG = "PdfScanStudio"
APP = "PdfScanStudio"

DEFAULTS = {
    "language": "ar",           # ar | en  (the installer writes this value)
    "theme": "light",           # light | dark
    "ui_scale": 100,            # percent
    "recent_files": [],
    # scanning defaults
    "scan/profile": "document",  # document | photo
    "scan/doc_dpi": 300,
    "scan/doc_mode": "gray",
    "scan/doc_enhance": True,
    "scan/photo_dpi": 600,
    "scan/photo_mode": "color",
    "scan/photo_format": "jpg",
    "scan/device": "",
    "scan/feeder": False,
    "scan/native_ui": False,
    # editor defaults
    "editor/font_family": "Tahoma",
    "editor/font_size": 14.0,
    "editor/brush_size": 20,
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


def add_recent(path: str, limit: int = 12) -> None:
    items = [p for p in get("recent_files") if p != path]
    items.insert(0, path)
    set("recent_files", items[:limit])
