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
            if os.path.isfile(path) and (not path.lower().endswith(".ttc")
                                         or key in [n.lower() for n in font_names(path)[:1]]):
                result = path
                break
    if result is None:
        # match by the names stored inside the font files (covers .ttc and odd file names)
        result = _pick_face(_name_index().get(key) or [], False)
    _cache[key] = result
    return result


def font_info(path: str) -> tuple[list[str], str]:
    """(family names, style name) stored in a font file. For a .ttc only the first face is read,
    since only it can be embedded. Typographic names (ids 16/17) come before legacy ones (1/2)."""
    import struct
    try:
        with open(path, "rb") as f:
            base = 0
            if f.read(4) == b"ttcf":
                f.seek(12)
                base = struct.unpack(">I", f.read(4))[0]
            f.seek(base)
            num = struct.unpack(">H", f.read(12)[4:6])[0]
            table = f.read(16 * num)
            off = None
            for i in range(num):
                tag, _, o, _ = struct.unpack(">4sIII", table[16 * i:16 * i + 16])
                if tag == b"name":
                    off = o
                    break
            if off is None:
                return [], ""
            f.seek(off)
            _, count, strings = struct.unpack(">HHH", f.read(6))
            recs = f.read(12 * count)
            found: dict[int, list[str]] = {}
            for i in range(count):
                pid, eid, lang, nid, length, so = struct.unpack(">HHHHHH", recs[12 * i:12 * i + 12])
                if nid not in (1, 2, 16, 17):
                    continue
                f.seek(off + strings + so)
                raw = f.read(length)
                try:
                    txt = raw.decode("utf-16-be") if pid in (0, 3) else raw.decode("latin-1")
                except UnicodeDecodeError:
                    continue
                txt = txt.strip("\x00 ").strip()
                if txt and txt not in found.setdefault(nid, []):
                    found[nid].append(txt)
            fams = found.get(16, []) + [n for n in found.get(1, []) if n not in found.get(16, [])]
            style = (found.get(17) or found.get(2) or [""])[0]
            return fams, style
    except (OSError, struct.error, IndexError):
        return [], ""


def font_names(path: str) -> list[str]:
    return font_info(path)[0]


_names: dict[str, list[tuple[str, str]]] | None = None


def _name_index() -> dict[str, list[tuple[str, str]]]:
    """{family_lower: [(style, file)]} for every font in the font folders."""
    global _names
    if _names is not None:
        return _names
    _names = {}
    for d in _font_dirs():
        for root, _, files in os.walk(d):
            for f in files:
                if f.lower().endswith((".ttf", ".otf", ".ttc")):
                    p = os.path.join(root, f)
                    fams, style = font_info(p)
                    for n in fams:
                        _names.setdefault(n.lower(), []).append((style, p))
    return _names


def _pick_face(faces: list[tuple[str, str]], bold: bool) -> str | None:
    def rank(e):
        st = e[0].lower()
        is_bold = "bold" in st and "semi" not in st and "extra" not in st
        other = any(w in st for w in ("italic", "oblique", "light", "thin", "black", "medium",
                                      "condensed", "narrow", "semi", "extra", "heavy"))
        return (is_bold != bold, other, st not in ("regular", "normal", "roman", "bold", "book"), len(e[1]))
    faces = [e for e in faces if os.path.isfile(e[1])]
    return min(faces, key=rank)[1] if faces else None


def styled_font_file(family: str, bold: bool = False) -> str | None:
    """Font file for a family in the wanted weight; a bold request falls back to the regular face."""
    if bold:
        p = font_file(family + " Bold")
        if p:
            return p
    if family.lower() not in BUNDLED:
        faces = _name_index().get(family.lower())
        if faces:
            p = _pick_face(faces, bold)
            if p:
                return p
    return font_file(family)
