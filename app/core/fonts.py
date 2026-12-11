"""Map installed font family names to font files (needed to embed fonts in PDFs)."""
from __future__ import annotations

import os
import re
import sys

_cache: dict[str, str] | None = None
_STYLE_WORDS = re.compile(r"\b(Bold|Italic|Oblique|Light|Semibold|SemiBold|Black|Medium|Thin|Condensed|"
                          r"ExtraBold|ExtraLight|Regular|Narrow|Demibold|Heavy|Book)\b", re.I)


def _font_dirs() -> list[str]:
    dirs = []
    if sys.platform == "win32":
        dirs.append(os.path.join(os.environ.get("WINDIR", r"C:\Windows"), "Fonts"))
        local = os.environ.get("LOCALAPPDATA")
        if local:
            dirs.append(os.path.join(local, "Microsoft", "Windows", "Fonts"))
    else:
        dirs += ["/usr/share/fonts", "/usr/local/share/fonts", os.path.expanduser("~/.fonts")]
    return [d for d in dirs if os.path.isdir(d)]


def _from_registry() -> dict[str, list[tuple[str, str]]]:
    """{family_lower: [(full_name, file)]} from the Windows font registry."""
    out: dict[str, list[tuple[str, str]]] = {}
    if sys.platform != "win32":
        return out
    import winreg
    fonts_dir = os.path.join(os.environ.get("WINDIR", r"C:\Windows"), "Fonts")
    keys = [(winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\Windows NT\CurrentVersion\Fonts"),
            (winreg.HKEY_CURRENT_USER, r"SOFTWARE\Microsoft\Windows NT\CurrentVersion\Fonts")]
    for root, sub in keys:
        try:
            with winreg.OpenKey(root, sub) as k:
                i = 0
                while True:
                    try:
                        name, value, _ = winreg.EnumValue(k, i)
                    except OSError:
                        break
                    i += 1
                    if not isinstance(value, str) or not value.lower().endswith((".ttf", ".otf", ".ttc")):
                        continue
                    path = value if os.path.isabs(value) else os.path.join(fonts_dir, value)
                    full = re.sub(r"\s*\((TrueType|OpenType)\)\s*$", "", name).strip()
                    for part in full.split("&"):
                        part = part.strip()
                        fam = _STYLE_WORDS.sub("", part).strip().lower()
                        fam = re.sub(r"\s+", " ", fam)
                        out.setdefault(fam, []).append((part, path))
        except OSError:
            continue
    return out


BUNDLED = {
    "cairo": "Cairo.ttf",
    "cairo bold": "Cairo.ttf",
    "tajawal": "Tajawal-Regular.ttf",
    "tajawal bold": "Tajawal-Bold.ttf",
    "ibm plex sans arabic": "IBMPlexSansArabic-Regular.ttf",
    "ibm plex sans arabic bold": "IBMPlexSansArabic-Bold.ttf",
    "markazi text": "MarkaziText-Regular.ttf",
    "markazi text bold": "MarkaziText-Bold.ttf",
}

# Closest free match to the font Claude's chat shows (naskh serif, Arabic + Latin).
# Markazi Text (OFL): serif Arabic + Latin, and text written with it can be copied back from the PDF.
CLAUDE_FONT = "Markazi Text"
OLD_CLAUDE_FONTS = ("BSM Naskh",)


def bundled_font_files() -> list[str]:
    from .paths import resource
    d = resource("assets", "fonts")
    return [os.path.join(d, f) for f in sorted(set(BUNDLED.values())) if os.path.isfile(os.path.join(d, f))]


def font_file(family: str) -> str | None:
    """Best (regular-weight) font file for a family name, or None."""
    global _cache
    if family.lower() in BUNDLED:
        from .paths import resource
        p = resource("assets", "fonts", BUNDLED[family.lower()])
        if os.path.isfile(p):
            return p
    if _cache is None:
        _cache = {}
    key = family.lower()
    if key in _cache:
        return _cache[key]
    result = None
    reg = _from_registry()
    entries = reg.get(key) or []
    if entries:
        # prefer the entry whose full name has no style words (the regular face)
        entries.sort(key=lambda e: (bool(_STYLE_WORDS.search(e[0])), len(e[0])))
        for _, path in entries:
            if os.path.isfile(path) and not path.lower().endswith(".ttc"):
                result = path
                break
    if result is None:
        # scan font folders and match by the font's internal name
        try:
            import pymupdf as fitz
            for d in _font_dirs():
                for root, _, files in os.walk(d):
                    for f in files:
                        if not f.lower().endswith((".ttf", ".otf")):
                            continue
                        stem = os.path.splitext(f)[0].lower().replace("-", " ").replace("_", " ")
                        if not stem.startswith(key.split()[0]):
                            continue
                        p = os.path.join(root, f)
                        try:
                            name = fitz.Font(fontfile=p).name.lower()
                        except Exception:
                            continue
                        if name.replace("-", " ").startswith(key) and "bold" not in name and "italic" not in name:
                            result = p
                            break
                    if result:
                        break
                if result:
                    break
        except Exception:
            pass
    _cache[key] = result
    return result
