"""Text recognition for scanned pages using the OCR engine built into Windows 10/11.

Nothing extra is bundled: the language data comes with Windows (Arabic needs the Arabic
language to be added in Windows settings). Returns None when OCR is unavailable.
"""
from __future__ import annotations

import sys

import numpy as np


def _engine(lang: str | None):
    from winrt.windows.globalization import Language
    from winrt.windows.media.ocr import OcrEngine
    engines = []
    for tag in ([lang] if lang else []) + ["ar", "ar-SA"]:
        try:
            if OcrEngine.is_language_supported(Language(tag)):
                engines.append(OcrEngine.try_create_from_language(Language(tag)))
        except Exception:
            pass
    try:
        engines.append(OcrEngine.try_create_from_user_profile_languages())
    except Exception:
        pass
    return [e for e in engines if e is not None]


def available() -> bool:
    if sys.platform != "win32":
        return False
    try:
        return bool(_engine(None))
    except Exception:
        return False


def languages() -> list[str]:
    try:
        from winrt.windows.media.ocr import OcrEngine
        return [lang.language_tag for lang in OcrEngine.available_recognizer_languages]
    except Exception:
        return []


def _recognize(engine, bgr: np.ndarray):
    import asyncio

    from winrt.windows.graphics.imaging import BitmapAlphaMode, BitmapPixelFormat, SoftwareBitmap
    h, w = bgr.shape[:2]
    bgra = np.dstack([bgr, np.full((h, w), 255, np.uint8)]) if bgr.ndim == 3 else \
        np.dstack([bgr, bgr, bgr, np.full((h, w), 255, np.uint8)])
    bgra = np.ascontiguousarray(bgra)
    bmp = SoftwareBitmap.create_copy_from_buffer(bgra.tobytes(), BitmapPixelFormat.BGRA8, w, h,
                                                 BitmapAlphaMode.PREMULTIPLIED)

    async def run():
        return await engine.recognize_async(bmp)

    return asyncio.run(run())


def recognize(bgr: np.ndarray, lang: str | None = None) -> str | None:
    """OCR an image (numpy BGR/gray). Tries Arabic first, then the user's languages; keeps the
    result with the most recognised characters. None if OCR is not available."""
    if sys.platform != "win32":
        return None
    try:
        engines = _engine(lang)
    except Exception:
        return None
    if not engines:
        return None
    from winrt.windows.media.ocr import OcrEngine
    limit = int(OcrEngine.max_image_dimension or 2600)
    h, w = bgr.shape[:2]
    if max(h, w) > limit:
        import cv2
        f = limit / max(h, w)
        bgr = cv2.resize(bgr, (int(w * f), int(h * f)), interpolation=cv2.INTER_AREA)
    best = ""
    seen = set()
    for eng in engines:
        tag = eng.recognizer_language.language_tag
        if tag in seen:
            continue
        seen.add(tag)
        try:
            res = _recognize(eng, bgr)
        except Exception:
            continue
        text = "\n".join(line.text for line in res.lines).strip()
        letters = [c for c in text if c.isalpha()]
        arabic = sum(1 for c in letters if "\u0600" <= c <= "\u06ff")
        if tag.startswith("ar") and letters and arabic / len(letters) > 0.3:
            return text  # Arabic page read by the Arabic engine
        if len(text.replace(" ", "")) > len(best.replace(" ", "")) and not tag.startswith("ar"):
            best = text
        elif not best and text:
            best = text
    return best


def recognize_lines(bgr: np.ndarray, lang: str | None = None):
    """OCR with positions. Returns a list of (line_text, (x0, y0, x1, y1), [(word, (x0, y0, x1, y1)), ...])
    in pixels of the given image, or None when OCR is not available. Same engine choice as recognize()."""
    if sys.platform != "win32":
        return None
    try:
        engines = _engine(lang)
    except Exception:
        return None
    if not engines:
        return None
    from winrt.windows.media.ocr import OcrEngine
    limit = int(OcrEngine.max_image_dimension or 2600)
    h, w = bgr.shape[:2]
    f = 1.0
    if max(h, w) > limit:
        import cv2
        f = limit / max(h, w)
        bgr = cv2.resize(bgr, (int(w * f), int(h * f)), interpolation=cv2.INTER_AREA)
    best, best_n = None, -1
    seen = set()
    for eng in engines:
        tag = eng.recognizer_language.language_tag
        if tag in seen:
            continue
        seen.add(tag)
        try:
            res = _recognize(eng, bgr)
        except Exception:
            continue
        out = []
        for line in res.lines:
            words = []
            for wd in line.words:
                r = wd.bounding_rect
                words.append((wd.text, (r.x / f, r.y / f, (r.x + r.width) / f, (r.y + r.height) / f)))
            if not words:
                continue
            x0 = min(b[0] for _, b in words)
            y0 = min(b[1] for _, b in words)
            x1 = max(b[2] for _, b in words)
            y1 = max(b[3] for _, b in words)
            out.append((line.text, (x0, y0, x1, y1), words))
        text = "".join(t for t, _, _ in out)
        letters = [c for c in text if c.isalpha()]
        arabic = sum(1 for c in letters if "؀" <= c <= "ۿ")
        if tag.startswith("ar") and letters and arabic / len(letters) > 0.3:
            return out
        n = len(text.replace(" ", ""))
        if n > best_n and not tag.startswith("ar") or best is None:
            best, best_n = out, n
    return best or []
