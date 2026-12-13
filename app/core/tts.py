"""Read text aloud with the voices built into Windows (SAPI). No download needed."""
from __future__ import annotations

import re
import sys

_voice = None


def available() -> bool:
    return _get() is not None


def _get():
    global _voice
    if _voice is None and sys.platform == "win32":
        try:
            import win32com.client
            _voice = win32com.client.Dispatch("SAPI.SpVoice")
        except Exception:
            _voice = None
    return _voice


def voices() -> list[str]:
    v = _get()
    if v is None:
        return []
    try:
        toks = v.GetVoices()
        return [toks.Item(i).GetDescription() for i in range(toks.Count)]
    except Exception:
        return []


def _pick_voice(text: str) -> bool:
    """Choose an Arabic voice for Arabic text when one is installed. Returns False if Arabic text has no voice."""
    v = _get()
    arabic = bool(re.search("[؀-ۿ]", text))
    try:
        toks = v.GetVoices()
        for i in range(toks.Count):
            t = toks.Item(i)
            desc = t.GetDescription()
            try:
                lang = t.GetAttribute("Language") or ""
            except Exception:
                lang = ""
            is_ar = "arab" in desc.lower() or lang.lower().split(";")[0] in ("401", "801", "c01", "1001", "1401",
                                                                             "3c01", "2c01", "3801", "2001")
            if arabic == is_ar:
                v.Voice = t
                return True
    except Exception:
        pass
    return not arabic


def speak(text: str) -> tuple[bool, str]:
    """Start reading (asynchronously). Returns (ok, message)."""
    v = _get()
    if v is None:
        return False, "no_tts"
    has_voice = _pick_voice(text)
    try:
        v.Speak("", 2)  # purge anything still playing
        v.Speak(text, 1)  # SVSFlagsAsync
    except Exception as e:
        return False, str(e)
    return True, "" if has_voice else "no_arabic_voice"


def stop():
    v = _get()
    if v is not None:
        try:
            v.Speak("", 2)  # SVSFPurgeBeforeSpeak
        except Exception:
            pass
