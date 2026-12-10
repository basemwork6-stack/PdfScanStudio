"""Resource path helpers (work both from source and inside a PyInstaller exe)."""
import os
import sys


def base_dir() -> str:
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        return sys._MEIPASS  # type: ignore[attr-defined]
    return os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def resource(*parts: str) -> str:
    return os.path.join(base_dir(), *parts)


def find_arabic_font() -> str | None:
    """Return a TTF file that can render Arabic text, or None."""
    candidates = []
    windir = os.environ.get("WINDIR", r"C:\Windows")
    for name in ("tahoma.ttf", "arial.ttf", "segoeui.ttf", "times.ttf"):
        candidates.append(os.path.join(windir, "Fonts", name))
    candidates += [
        "/usr/share/fonts/truetype/noto/NotoNaskhArabic-Regular.ttf",
        "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
        "/usr/share/fonts/truetype/freefont/FreeSerif.ttf",
    ]
    for c in candidates:
        if os.path.isfile(c):
            return c
    return None
