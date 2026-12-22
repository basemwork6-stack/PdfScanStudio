"""Extra tools for scanned pages: magic clean, whiteboard, book split, timestamp, QR/barcode
reading and ID / passport photos. OpenCV only (already part of the app)."""
from __future__ import annotations

import datetime
import os

import numpy as np

from .lazy import cv2
from .paths import resource


def _odd(n: int) -> int:
    n = max(3, int(n))
    return n if n % 2 else n + 1


def flatten_light(img: np.ndarray) -> np.ndarray:
    """Even out shadows / uneven lighting: divide every channel by its estimated paper background."""
    h, w = img.shape[:2]
    k = _odd(max(h, w) / 120)
    planes = cv2.split(img) if img.ndim == 3 else [img]
    out = []
    for p in planes:
        small = cv2.resize(p, (max(1, w // 4), max(1, h // 4)), interpolation=cv2.INTER_AREA)
        bg = cv2.medianBlur(cv2.dilate(small, np.ones((max(3, k // 4), max(3, k // 4)), np.uint8)), _odd(k))
        bg = cv2.resize(bg, (w, h), interpolation=cv2.INTER_LINEAR)
        norm = cv2.divide(p, np.maximum(bg, 1), scale=255)
        out.append(norm)
    return cv2.merge(out) if len(out) > 1 else out[0]


def magic_clean(img: np.ndarray) -> np.ndarray:
    """One tap clean-up: removes shadows and fingers' darkness at the edges, moiré and noise,
    whitens the paper and keeps colours."""
    if img.ndim == 2:
        img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
    # moiré / screen patterns: small smoothing that keeps edges
    sm = cv2.bilateralFilter(img, 7, 40, 7)
    flat = flatten_light(sm)
    # crisp text, white paper
    lab = cv2.cvtColor(flat, cv2.COLOR_BGR2LAB)
    l, a, b = cv2.split(lab)
    l = cv2.createCLAHE(clipLimit=1.6, tileGridSize=(8, 8)).apply(l)
    out = cv2.cvtColor(cv2.merge([l, a, b]), cv2.COLOR_LAB2BGR)
    blur = cv2.GaussianBlur(out, (0, 0), 1.2)
    out = cv2.addWeighted(out, 1.5, blur, -0.5, 0)
    hsv = cv2.cvtColor(out, cv2.COLOR_BGR2HSV)
    paper = (hsv[:, :, 2] > 215) & (hsv[:, :, 1] < 40)
    out[paper] = (255, 255, 255)
    return out


def whiteboard(img: np.ndarray) -> np.ndarray:
    """White board / black board photos: white background, strong marker colours."""
    if img.ndim == 2:
        img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
    flat = flatten_light(img)
    hsv = cv2.cvtColor(flat, cv2.COLOR_BGR2HSV).astype(np.float32)
    hsv[:, :, 1] = np.clip(hsv[:, :, 1] * 1.6, 0, 255)
    hsv[:, :, 2] = np.clip((hsv[:, :, 2] - 40) * 255 / 215, 0, 255)
    out = cv2.cvtColor(hsv.astype(np.uint8), cv2.COLOR_HSV2BGR)
    paper = (hsv[:, :, 2] > 200) & (hsv[:, :, 1] < 50)
    out[paper] = (255, 255, 255)
    return out


def split_book(img: np.ndarray, right_first: bool = True) -> list[np.ndarray]:
    """Two facing book pages in one picture -> two pictures, split at the fold (the darkest
    column near the middle). right_first: Arabic books read the right page first."""
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY) if img.ndim == 3 else img
    h, w = gray.shape
    cols = cv2.GaussianBlur(gray.mean(axis=0).reshape(1, -1).astype(np.float32), (0, 0), max(2, w / 200)).ravel()
    lo, hi = int(w * 0.4), int(w * 0.6)
    x = lo + int(np.argmin(cols[lo:hi])) if hi > lo else w // 2
    left, right = img[:, :x].copy(), img[:, x:].copy()
    return [right, left] if right_first else [left, right]


def add_timestamp(img: np.ndarray, when: datetime.datetime | None = None, where: str = "br") -> np.ndarray:
    """Stamp the date and time on the picture (bottom right by default)."""
    when = when or datetime.datetime.now()
    text = when.strftime("%Y-%m-%d  %H:%M")
    out = img.copy() if img.ndim == 3 else cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
    h, w = out.shape[:2]
    scale = max(0.5, w / 1400)
    th = max(1, int(round(scale * 2)))
    (tw, tht), base = cv2.getTextSize(text, cv2.FONT_HERSHEY_SIMPLEX, scale, th)
    pad = int(12 * scale)
    x = w - tw - 2 * pad if "r" in where else 2 * pad
    y = h - 2 * pad if "b" in where else tht + 2 * pad
    box = out[max(0, y - tht - pad):min(h, y + base + pad), max(0, x - pad):min(w, x + tw + pad)]
    box[:] = (box * 0.35 + np.array([255, 255, 255]) * 0.65).astype(np.uint8)
    cv2.putText(out, text, (x, y), cv2.FONT_HERSHEY_SIMPLEX, scale, (0, 90, 230), th, cv2.LINE_AA)
    return out


def read_codes(img: np.ndarray) -> list[tuple[str, str]]:
    """Find QR codes and barcodes. Returns [(kind, text)]."""
    found = []
    seen = set()
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY) if img.ndim == 3 else img
    tries = [gray]
    h, w = gray.shape
    if max(h, w) > 2000:
        f = 2000 / max(h, w)
        tries.append(cv2.resize(gray, (int(w * f), int(h * f)), interpolation=cv2.INTER_AREA))
    for g in tries:
        try:
            ok, texts, _, _ = cv2.QRCodeDetector().detectAndDecodeMulti(g)
            if ok:
                for t in texts:
                    if t and t not in seen:
                        seen.add(t)
                        found.append(("QR", t))
        except Exception:
            pass
        if hasattr(cv2, "barcode"):
            try:
                res = cv2.barcode.BarcodeDetector().detectAndDecodeWithType(g)
                ok, texts, types = res[0], res[1], res[2]
                if ok:
                    for t, k in zip(texts, types):
                        if t and t not in seen:
                            seen.add(t)
                            found.append((k or "Barcode", t))
            except Exception:
                pass
    return found


# ------------------------------------------------------------------ ID photos
ID_SIZES = [  # (label, width mm, height mm)
    ("4×6 سم (جواز السفر والمعاملات)", 40, 60),
    ("3×4 سم", 30, 40),
    ("3.5×4.5 سم (جواز / تأشيرة شنغن)", 35, 45),
    ("جواز سفر أمريكي 5.1×5.1 سم", 51, 51),
    ("2.5×3.5 سم", 25, 35),
    ("3.3×4.8 سم", 33, 48),
    ("3.5×4.9 سم", 35, 49),
    ("5×7 سم", 50, 70),
]
PAPERS = [("A4", 210, 297), ("ورق صور 10×15 سم", 102, 152), ("ورق صور 13×18 سم", 127, 178)]


def detect_face(img: np.ndarray):
    """Largest face (x, y, w, h) or None."""
    path = resource("assets", "templates", "haarcascade_frontalface_default.xml")
    if not os.path.isfile(path):
        try:
            path = os.path.join(cv2.data.haarcascades, "haarcascade_frontalface_default.xml")
        except Exception:
            return None
    det = cv2.CascadeClassifier(path)
    if det.empty():
        return None
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY) if img.ndim == 3 else img
    h, w = gray.shape
    f = min(1.0, 900 / max(h, w))
    small = cv2.resize(gray, (int(w * f), int(h * f))) if f < 1 else gray
    small = cv2.equalizeHist(small)
    faces = det.detectMultiScale(small, 1.1, 5, minSize=(max(30, int(small.shape[1] * 0.08)),) * 2)
    if len(faces) == 0:
        return None
    x, y, fw, fh = max(faces, key=lambda r: r[2] * r[3])
    return int(x / f), int(y / f), int(fw / f), int(fh / f)


def crop_id(img: np.ndarray, w_mm: float, h_mm: float, zoom: float = 1.0, shift: float = 0.0,
            dpi: int = 300) -> np.ndarray:
    """Crop the picture to the photo size with the head placed as in passport rules
    (head about 2/3 of the height, centred). zoom > 1 makes the head bigger; shift moves it up/down."""
    if img.ndim == 2:
        img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
    H, W = img.shape[:2]
    aspect = w_mm / h_mm
    face = detect_face(img)
    if face:
        x, y, fw, fh = face
        head_h = fh * 1.45
        ch = head_h / (0.64 * zoom)
        cw = ch * aspect
        top = (y - fh * 0.38) - ch * 0.10 + shift * ch
        cx = x + fw / 2
    else:
        ch = min(H, W / aspect) / zoom
        cw = ch * aspect
        top = (H - ch) / 2 + shift * ch
        cx = W / 2
    x0, y0 = int(round(cx - cw / 2)), int(round(top))
    x1, y1 = int(round(x0 + cw)), int(round(y0 + ch))
    pad = max(0, -x0, -y0, x1 - W, y1 - H)
    if pad:
        img = cv2.copyMakeBorder(img, pad, pad, pad, pad, cv2.BORDER_REPLICATE)
        x0, y0, x1, y1 = x0 + pad, y0 + pad, x1 + pad, y1 + pad
    crop = img[y0:y1, x0:x1]
    out_w, out_h = int(round(w_mm / 25.4 * dpi)), int(round(h_mm / 25.4 * dpi))
    return cv2.resize(crop, (out_w, out_h), interpolation=cv2.INTER_AREA if crop.shape[1] > out_w else cv2.INTER_CUBIC)


def replace_background(photo: np.ndarray, color=(255, 255, 255)) -> np.ndarray:
    """Put a plain background behind the person (GrabCut from the photo's outer border)."""
    h, w = photo.shape[:2]
    f = min(1.0, 600 / max(h, w))
    small = cv2.resize(photo, (int(w * f), int(h * f)), interpolation=cv2.INTER_AREA) if f < 1 else photo.copy()
    sh, sw = small.shape[:2]
    mask = np.zeros((sh, sw), np.uint8)
    rect = (int(sw * 0.06), int(sh * 0.03), int(sw * 0.88), int(sh * 0.97))
    bgd, fgd = np.zeros((1, 65), np.float64), np.zeros((1, 65), np.float64)
    cv2.grabCut(small, mask, rect, bgd, fgd, 5, cv2.GC_INIT_WITH_RECT)
    fg = np.where((mask == cv2.GC_FGD) | (mask == cv2.GC_PR_FGD), 255, 0).astype(np.uint8)
    fg = cv2.morphologyEx(fg, cv2.MORPH_OPEN, np.ones((3, 3), np.uint8))
    fg = cv2.resize(fg, (w, h), interpolation=cv2.INTER_LINEAR)
    alpha = cv2.GaussianBlur(fg, (0, 0), max(1.0, w / 300)).astype(np.float32)[:, :, None] / 255
    bg = np.empty_like(photo)
    bg[:] = color
    return (photo * alpha + bg * (1 - alpha)).astype(np.uint8)


def id_sheet(photo: np.ndarray, paper_w_mm: float, paper_h_mm: float, copies: int = 0, dpi: int = 300,
             gap_mm: float = 3.0, margin_mm: float = 5.0) -> tuple[np.ndarray, int]:
    """Lay copies of the photo on a sheet with thin cut guides. copies=0 fills the sheet."""
    pw, ph = int(paper_w_mm / 25.4 * dpi), int(paper_h_mm / 25.4 * dpi)
    sheet = np.full((ph, pw, 3), 255, np.uint8)
    h, w = photo.shape[:2]
    gap, margin = int(gap_mm / 25.4 * dpi), int(margin_mm / 25.4 * dpi)
    cols = max(1, (pw - 2 * margin + gap) // (w + gap))
    rows = max(1, (ph - 2 * margin + gap) // (h + gap))
    total = cols * rows if copies <= 0 else min(copies, cols * rows)
    ox = (pw - (cols * w + (cols - 1) * gap)) // 2
    oy = margin
    n = 0
    for r in range(rows):
        for c in range(cols):
            if n >= total:
                break
            x, y = ox + c * (w + gap), oy + r * (h + gap)
            if x + w > pw or y + h > ph:
                continue
            sheet[y:y + h, x:x + w] = photo
            cv2.rectangle(sheet, (x - 1, y - 1), (x + w, y + h), (200, 200, 200), 1)
            n += 1
    return sheet, n


# ------------------------------------------------------------------ scans before OCR
ID_PAPERS = {            # kind: (width of the paper in millimetres, how many sides go on one sheet)
    "card": (85.6, 2),
    "passport": (125.0, 1),
    "certificate": (0, 1),   # as big as the sheet
}


def _cut_out(img: np.ndarray) -> np.ndarray:
    """The card or booklet on the white glass of the scanner, without the empty part around it."""
    if img.ndim == 2:
        img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
    flat = flatten_page(img)
    if flat is not img:
        return flat
    h, w = img.shape[:2]
    f = min(1.0, 900 / max(h, w))
    small = cv2.resize(img, None, fx=f, fy=f, interpolation=cv2.INTER_AREA)
    edge = np.concatenate([small[2], small[-3], small[:, 2], small[:, -3]])
    marks = (np.abs(small.astype(np.int16) - np.median(edge, axis=0)).max(axis=2) > 18).astype(np.uint8)
    marks = cv2.morphologyEx(marks, cv2.MORPH_OPEN, np.ones((3, 3), np.uint8))   # dust
    marks = cv2.dilate(marks, np.ones((15, 15), np.uint8))
    n, _, stats, _ = cv2.connectedComponentsWithStats(marks)
    if n < 2:
        return img
    x, y, bw, bh, _ = stats[1 + int(np.argmax(stats[1:, cv2.CC_STAT_AREA]))]
    if bw * bh < 0.02 * marks.size or bw * bh > 0.9 * marks.size:
        return img
    x0, y0, x1, y1 = (x + 6) / f, (y + 6) / f, (x + bw - 6) / f, (y + bh - 6) / f
    return img[max(0, int(y0)):int(y1), max(0, int(x0)):int(x1)]


def id_page(images: list, kind: str, dpi: int = 300) -> np.ndarray:
    """An A4 sheet with the sides of an ID card in their real size, a passport page, or a whole certificate."""
    mm = dpi / 25.4
    width, sides = ID_PAPERS[kind]
    parts = [_cut_out(i) for i in images[:sides]]
    sheet_w, sheet_h = round(210 * mm), round(297 * mm)
    if width == 0:
        p = parts[0]
        if p.shape[1] > p.shape[0]:
            sheet_w, sheet_h = sheet_h, sheet_w
    sheet = np.full((sheet_h, sheet_w, 3), 255, np.uint8)
    room = sheet_h // len(parts) if len(parts) > 1 else sheet_h
    for i, p in enumerate(parts):
        if width and p.shape[0] > p.shape[1]:
            p = cv2.rotate(p, cv2.ROTATE_90_COUNTERCLOCKWISE)
        k = width * mm / p.shape[1] if width else min(sheet_w * 0.97 / p.shape[1], sheet_h * 0.97 / p.shape[0])
        k = min(k, sheet_h * 0.45 / p.shape[0]) if width else k
        w, h = max(1, round(p.shape[1] * k)), max(1, round(p.shape[0] * k))
        p = cv2.resize(p, (w, h), interpolation=cv2.INTER_AREA if k < 1 else cv2.INTER_CUBIC)
        x, y = (sheet_w - w) // 2, i * room + (room - h) // 2
        sheet[y:y + h, x:x + w] = p
    return sheet


def exam_paper(img: np.ndarray, pencil: bool = False) -> np.ndarray:
    """An answered exam paper made empty again: straight, on clean white paper, without the coloured writing."""
    from .ink import remove_handwriting
    return magic_clean(remove_handwriting(flatten_page(img), pencil))


def find_page(img: np.ndarray):
    """Corners of a sheet of paper photographed on a background, or None."""
    h, w = img.shape[:2]
    f = 800 / max(h, w)
    small = cv2.resize(img, (int(w * f), int(h * f))) if f < 1 else img.copy()
    f = min(f, 1.0)
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY) if small.ndim == 3 else small
    edges = cv2.Canny(cv2.GaussianBlur(gray, (5, 5), 0), 40, 120)
    edges = cv2.dilate(edges, np.ones((3, 3), np.uint8))
    cnts, _ = cv2.findContours(edges, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
    area = small.shape[0] * small.shape[1]
    for c in sorted(cnts, key=cv2.contourArea, reverse=True)[:5]:
        a = cv2.contourArea(c)
        if a < area * 0.3 or a > area * 0.97:
            continue
        approx = cv2.approxPolyDP(c, 0.02 * cv2.arcLength(c, True), True)
        if len(approx) == 4 and cv2.isContourConvex(approx):
            # only a real sheet on a darker background (not a table frame on white paper)
            m = np.zeros(gray.shape, np.uint8)
            cv2.fillConvexPoly(m, approx.reshape(4, 2), 255)
            inside, outside = gray[m > 0].mean(), gray[m == 0].mean() if (m == 0).any() else 255
            if outside < inside - 25:
                return approx.reshape(4, 2).astype(np.float32) / f
            return None
    return None


def flatten_page(img: np.ndarray) -> np.ndarray:
    """Cut a photographed sheet out of its background and straighten its perspective."""
    pts = find_page(img)
    if pts is None:
        return img
    s = pts.sum(axis=1)
    d = np.diff(pts, axis=1).ravel()
    tl, br = pts[np.argmin(s)], pts[np.argmax(s)]
    tr, bl = pts[np.argmin(d)], pts[np.argmax(d)]
    wd = int(max(np.linalg.norm(tr - tl), np.linalg.norm(br - bl)))
    ht = int(max(np.linalg.norm(bl - tl), np.linalg.norm(br - tr)))
    if wd < 100 or ht < 100:
        return img
    m = cv2.getPerspectiveTransform(np.array([tl, tr, br, bl], np.float32),
                                    np.array([[0, 0], [wd - 1, 0], [wd - 1, ht - 1], [0, ht - 1]], np.float32))
    return cv2.warpPerspective(img, m, (wd, ht), flags=cv2.INTER_CUBIC, borderMode=cv2.BORDER_REPLICATE)


def skew_angle(img: np.ndarray) -> float:
    """Tilt of the page in degrees, from its long horizontal lines (table rules) or text rows."""
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY) if img.ndim == 3 else img
    h, w = gray.shape
    bw = cv2.adaptiveThreshold(gray, 255, cv2.ADAPTIVE_THRESH_MEAN_C, cv2.THRESH_BINARY_INV, 25, 12)
    hor = cv2.morphologyEx(bw, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (max(20, w // 20), 1)))
    src = hor if hor.sum() > 255 * w * 0.5 else cv2.dilate(bw, cv2.getStructuringElement(cv2.MORPH_RECT, (max(9, w // 60), 1)))
    lines = cv2.HoughLinesP(src, 1, np.pi / 720, threshold=max(50, w // 8), minLineLength=w // 6, maxLineGap=w // 50)
    if lines is None:
        return 0.0
    angles = []
    for x1, y1, x2, y2 in lines.reshape(-1, 4):
        a = np.degrees(np.arctan2(y2 - y1, x2 - x1))
        if abs(a) < 12:
            angles.append(a)
    return float(np.median(angles)) if angles else 0.0


def deskew(img: np.ndarray) -> np.ndarray:
    a = skew_angle(img)
    if abs(a) < 0.15:
        return img
    h, w = img.shape[:2]
    m = cv2.getRotationMatrix2D((w / 2, h / 2), a, 1.0)
    return cv2.warpAffine(img, m, (w, h), flags=cv2.INTER_CUBIC, borderMode=cv2.BORDER_REPLICATE)


def without_rules(img: np.ndarray) -> np.ndarray:
    """Copy of the page with table lines and rules painted over (OCR reads cells better)."""
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY) if img.ndim == 3 else img
    h, w = gray.shape
    bw = cv2.adaptiveThreshold(gray, 255, cv2.ADAPTIVE_THRESH_MEAN_C, cv2.THRESH_BINARY_INV, 25, 12)
    hor = cv2.morphologyEx(bw, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (max(25, w // 30), 1)))
    ver = cv2.morphologyEx(bw, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (1, max(25, h // 40))))
    mask = cv2.dilate(hor | ver, np.ones((3, 3), np.uint8))
    out = img.copy()
    paper = np.median(img[bw == 0], axis=0) if (bw == 0).any() else 255
    out[mask > 0] = paper
    return out
