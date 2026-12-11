"""Image / PDF quality enhancement: upscaling (classic or AI), denoise, sharpen, contrast, document cleanup."""
from __future__ import annotations

from .i18n import tr
import os
from dataclasses import dataclass

from .lazy import cv2
import pymupdf as fitz  # PyMuPDF
import numpy as np

from .paths import resource


@dataclass
class EnhanceOptions:
    scale: int = 2              # 1, 2, 3, 4
    use_ai: bool = True         # FSRCNN super resolution when available
    denoise: int = 1            # 0 off, 1 light, 2 strong
    sharpen: int = 1            # 0 off, 1 light, 2 strong
    auto_contrast: bool = True  # CLAHE on luminance
    document_mode: bool = False # whiten paper background (for scanned documents)
    grayscale: bool = False


_sr_cache: dict[int, object] = {}


class _FSRCNN:
    """FSRCNN super-resolution run with the standard cv2.dnn module (no opencv-contrib needed).
    Like OpenCV's dnn_superres: the network upscales the luminance, colour is upscaled bicubically."""

    def __init__(self, path: str, scale: int):
        self.net = cv2.dnn.readNetFromTensorflow(path)
        self.scale = scale

    def upsample(self, img: np.ndarray) -> np.ndarray:
        ycc = cv2.cvtColor(img, cv2.COLOR_BGR2YCrCb)
        y = ycc[..., 0].astype(np.float32) / 255.0
        self.net.setInput(cv2.dnn.blobFromImage(y))
        out = self.net.forward()[0, 0]
        h, w = out.shape
        big = cv2.resize(ycc, (w, h), interpolation=cv2.INTER_CUBIC)
        big[..., 0] = np.clip(out * 255.0, 0, 255).astype(np.uint8)
        return cv2.cvtColor(big, cv2.COLOR_YCrCb2BGR)


def _ai_model(scale: int):
    """Return an FSRCNN x2/x4 model or None if unavailable."""
    if scale not in (2, 4):
        return None
    if scale in _sr_cache:
        return _sr_cache[scale]
    model = None
    try:
        path = resource("models", f"FSRCNN_x{scale}.pb")
        if os.path.isfile(path):
            model = _FSRCNN(path, scale)
    except Exception:
        model = None
    _sr_cache[scale] = model
    return model


def ai_available(load: bool = False) -> bool:
    """True if the AI upscaler model ships with the app (load=True also checks it can be loaded)."""
    if load:
        return _ai_model(2) is not None
    return os.path.isfile(resource("models", "FSRCNN_x2.pb"))


def _upscale(img: np.ndarray, scale: int, use_ai: bool) -> np.ndarray:
    if scale <= 1:
        return img
    h, w = img.shape[:2]
    target = (w * scale, h * scale)
    # AI only up to ~4 MP input to keep memory and time reasonable
    if use_ai and h * w <= 4_000_000:
        model = _ai_model(4 if scale >= 3 else 2)
        if model is not None:
            try:
                out = model.upsample(img)
                if out.shape[1] != target[0] or out.shape[0] != target[1]:
                    out = cv2.resize(out, target, interpolation=cv2.INTER_AREA)
                return out
            except Exception:
                pass
    return cv2.resize(img, target, interpolation=cv2.INTER_LANCZOS4)


def enhance_array(img: np.ndarray, opt: EnhanceOptions) -> np.ndarray:
    """img is BGR uint8. Returns BGR uint8 (or 3-channel gray)."""
    if img.ndim == 2:
        img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
    elif img.shape[2] == 4:
        img = cv2.cvtColor(img, cv2.COLOR_BGRA2BGR)

    if opt.denoise:
        h = 5 if opt.denoise == 1 else 10
        img = cv2.fastNlMeansDenoisingColored(img, None, h, h, 7, 21)

    img = _upscale(img, opt.scale, opt.use_ai)

    if opt.auto_contrast:
        lab = cv2.cvtColor(img, cv2.COLOR_BGR2LAB)
        l, a, b = cv2.split(lab)
        clahe = cv2.createCLAHE(clipLimit=2.0, tileGridSize=(8, 8))
        l = clahe.apply(l)
        img = cv2.cvtColor(cv2.merge((l, a, b)), cv2.COLOR_LAB2BGR)

    if opt.document_mode:
        gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
        # estimate background (paper) and divide it out -> white paper, crisp ink
        k = max(15, (min(gray.shape) // 30) | 1)
        bg = cv2.morphologyEx(gray, cv2.MORPH_CLOSE, cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (k, k)))
        bg = cv2.medianBlur(bg, 21)
        norm = cv2.divide(gray, bg, scale=255)
        if opt.grayscale:
            img = cv2.cvtColor(norm, cv2.COLOR_GRAY2BGR)
        else:
            # apply the same correction to each colour channel
            factor = (norm.astype(np.float32) + 1) / (gray.astype(np.float32) + 1)
            img = np.clip(img.astype(np.float32) * factor[..., None], 0, 255).astype(np.uint8)

    if opt.sharpen:
        amount = 0.6 if opt.sharpen == 1 else 1.2
        blur = cv2.GaussianBlur(img, (0, 0), 1.2)
        img = cv2.addWeighted(img, 1 + amount, blur, -amount, 0)

    if opt.grayscale and not opt.document_mode:
        img = cv2.cvtColor(cv2.cvtColor(img, cv2.COLOR_BGR2GRAY), cv2.COLOR_GRAY2BGR)
    return img


def read_image(path: str) -> np.ndarray:
    data = np.fromfile(path, dtype=np.uint8)  # works with Arabic/unicode paths on Windows
    img = cv2.imdecode(data, cv2.IMREAD_UNCHANGED)
    if img is None:
        raise ValueError(tr("تعذر قراءة الصورة:") + f" {path}")
    if img.dtype != np.uint8:
        img = cv2.convertScaleAbs(img, alpha=255.0 / max(1, img.max()))
    return img


def write_image(path: str, img: np.ndarray, quality: int = 95) -> None:
    ext = os.path.splitext(path)[1].lower() or ".png"
    params = [cv2.IMWRITE_JPEG_QUALITY, quality] if ext in (".jpg", ".jpeg") else []
    ok, buf = cv2.imencode(ext, img, params)
    if not ok:
        raise ValueError("تعذر حفظ الصورة")
    buf.tofile(path)


def enhance_image_file(src: str, dst: str, opt: EnhanceOptions) -> None:
    write_image(dst, enhance_array(read_image(src), opt))


def pixmap_to_array(pix: fitz.Pixmap) -> np.ndarray:
    arr = np.frombuffer(pix.samples, dtype=np.uint8).reshape(pix.height, pix.width, pix.n)
    if pix.n == 3:
        return cv2.cvtColor(arr, cv2.COLOR_RGB2BGR)
    if pix.n == 4:
        return cv2.cvtColor(arr, cv2.COLOR_RGBA2BGR)
    return cv2.cvtColor(arr, cv2.COLOR_GRAY2BGR)


def enhance_pdf(src: str, dst: str, opt: EnhanceOptions, dpi: int = 200, progress=None) -> None:
    """Render each page, enhance it and rebuild a high quality PDF with the original page sizes."""
    doc = fitz.open(src)
    out = fitz.open()
    total = len(doc)
    for i, page in enumerate(doc):
        pix = page.get_pixmap(dpi=dpi, alpha=False)
        arr = enhance_array(pixmap_to_array(pix), opt)
        ok, buf = cv2.imencode(".jpg", arr, [cv2.IMWRITE_JPEG_QUALITY, 92])
        if not ok:
            raise ValueError("encode failed")
        rect = page.rect
        new_page = out.new_page(width=rect.width, height=rect.height)
        new_page.insert_image(new_page.rect, stream=buf.tobytes())
        if progress:
            progress(i + 1, total)
    out.save(dst, garbage=3, deflate=True)
    out.close()
    doc.close()
