"""AI object removal (inpainting) with the LaMa model (ONNX). Falls back to OpenCV inpainting.

The model file models/lama_fp32.onnx (Carve/LaMa-ONNX, Apache-2.0) is downloaded by the build.
"""
from __future__ import annotations

import os

from .lazy import cv2
import numpy as np

from .paths import resource

LAMA_SIZE = 512
_session = None
_session_failed = False


MODEL_NAME = "lama_fp32.onnx"
MODEL_URL = "https://huggingface.co/Carve/LaMa-ONNX/resolve/main/lama_fp32.onnx"
MODEL_SIZE_MB = 200


def user_model_dir() -> str:
    base = os.environ.get("LOCALAPPDATA") or os.path.expanduser("~/.local/share")
    return os.path.join(base, "BSMScanner", "models")


def model_path() -> str:
    """The model is not shipped with the installer (keeps it small); it is downloaded once on first use."""
    for p in (os.path.join(user_model_dir(), MODEL_NAME), resource("models", MODEL_NAME)):
        if os.path.isfile(p):
            return p
    return os.path.join(user_model_dir(), MODEL_NAME)


def ai_available() -> bool:
    return os.path.isfile(model_path())


def download_model(progress=None) -> str:
    """Download the LaMa model into the user's folder. progress(done_mb, total_mb)."""
    import ssl
    import urllib.request
    os.makedirs(user_model_dir(), exist_ok=True)
    dst = os.path.join(user_model_dir(), MODEL_NAME)
    tmp = dst + ".part"
    ctx = ssl.create_default_context()  # uses the Windows certificate store
    req = urllib.request.Request(MODEL_URL, headers={"User-Agent": "BSMScanner"})
    with urllib.request.urlopen(req, context=ctx, timeout=60) as r, open(tmp, "wb") as f:
        total = int(r.headers.get("Content-Length") or MODEL_SIZE_MB * 1024 * 1024)
        done = 0
        while True:
            chunk = r.read(1024 * 256)
            if not chunk:
                break
            f.write(chunk)
            done += len(chunk)
            if progress:
                progress(done // (1024 * 1024), max(1, total // (1024 * 1024)))
    if os.path.getsize(tmp) < 50 * 1024 * 1024:
        os.remove(tmp)
        raise RuntimeError("download incomplete")
    os.replace(tmp, dst)
    global _session, _session_failed
    _session, _session_failed = None, False
    return dst


def _get_session():
    global _session, _session_failed
    if _session is not None or _session_failed:
        return _session
    try:
        import onnxruntime as ort
        opts = ort.SessionOptions()
        opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
        _session = ort.InferenceSession(model_path(), opts, providers=["CPUExecutionProvider"])
    except Exception:
        _session_failed = True
        _session = None
    return _session


def _lama(img: np.ndarray, mask: np.ndarray) -> np.ndarray:
    """img BGR uint8 (512x512), mask uint8 (512x512, 255=remove). Returns BGR uint8."""
    sess = _get_session()
    if sess is None:
        raise RuntimeError("model unavailable")
    rgb = cv2.cvtColor(img, cv2.COLOR_BGR2RGB).astype(np.float32) / 255.0
    m = (mask > 127).astype(np.float32)
    feeds = {}
    for inp in sess.get_inputs():
        if "mask" in inp.name.lower():
            feeds[inp.name] = m[None, None]
        else:
            feeds[inp.name] = rgb.transpose(2, 0, 1)[None]
    out = sess.run(None, feeds)[0][0].transpose(1, 2, 0)
    if out.max() <= 1.5:
        out = out * 255.0
    return cv2.cvtColor(np.clip(out, 0, 255).astype(np.uint8), cv2.COLOR_RGB2BGR)


def remove_objects(img: np.ndarray, mask: np.ndarray, use_ai: bool = True) -> np.ndarray:
    """Remove the masked areas from img. img: BGR uint8 any size, mask: uint8 same HxW (non-zero = remove)."""
    if img.ndim == 2:
        img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
    mask = (mask > 0).astype(np.uint8) * 255
    if not mask.any():
        return img.copy()
    # grow the mask a little so object edges/shadows are covered
    mask = cv2.dilate(mask, np.ones((7, 7), np.uint8), iterations=1)
    result = img.copy()

    ys, xs = np.nonzero(mask)
    y0, y1, x0, x1 = ys.min(), ys.max() + 1, xs.min(), xs.max() + 1
    h, w = img.shape[:2]
    # crop a context window around the mask (LaMa works best with surrounding context)
    bw, bh = x1 - x0, y1 - y0
    side = int(max(bw, bh) * 2.2) + 32
    side = min(max(side, 256), max(h, w))
    cx, cy = (x0 + x1) // 2, (y0 + y1) // 2
    cx0 = int(np.clip(cx - side // 2, 0, max(0, w - side)))
    cy0 = int(np.clip(cy - side // 2, 0, max(0, h - side)))
    cx1, cy1 = min(w, cx0 + side), min(h, cy0 + side)
    crop = img[cy0:cy1, cx0:cx1]
    cmask = mask[cy0:cy1, cx0:cx1]

    filled = None
    if use_ai and ai_available():
        try:
            ch, cw = crop.shape[:2]
            small = cv2.resize(crop, (LAMA_SIZE, LAMA_SIZE), interpolation=cv2.INTER_AREA)
            smask = cv2.resize(cmask, (LAMA_SIZE, LAMA_SIZE), interpolation=cv2.INTER_NEAREST)
            out = _lama(small, smask)
            filled = cv2.resize(out, (cw, ch), interpolation=cv2.INTER_CUBIC)
            # keep the model's low-res result only inside the mask; sharpen it slightly
            blur = cv2.GaussianBlur(filled, (0, 0), 1.0)
            filled = cv2.addWeighted(filled, 1.4, blur, -0.4, 0)
        except Exception:
            filled = None
    if filled is None:
        filled = cv2.inpaint(crop, cmask, 7, cv2.INPAINT_TELEA)

    # feathered blend so the patch has no hard edge
    soft = cv2.GaussianBlur(cmask.astype(np.float32) / 255.0, (0, 0), 2.0)
    soft = np.maximum(soft, (cmask > 0).astype(np.float32))[..., None]
    blended = (filled.astype(np.float32) * soft + crop.astype(np.float32) * (1 - soft)).astype(np.uint8)
    result[cy0:cy1, cx0:cx1] = blended
    return result
