"""Tiny translation layer. Source strings are Arabic; English comes from translations_en.EN."""
from __future__ import annotations

_lang = "ar"


def set_language(lang: str) -> None:
    global _lang
    _lang = "en" if str(lang).lower().startswith("en") else "ar"


def language() -> str:
    return _lang


def is_rtl() -> bool:
    return _lang == "ar"


def tr(text: str, **kw) -> str:
    if _lang == "en":
        from .translations_en import EN
        text = EN.get(text, text)
    return text.format(**kw) if kw else text
