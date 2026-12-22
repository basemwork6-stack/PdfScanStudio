"""Changing what is already on a page: its text lines, and hiding a part of it behind a mosaic."""
from __future__ import annotations

from dataclasses import dataclass

import pymupdf as fitz
import numpy as np

from . import pdf_ops
from .lazy import cv2


@dataclass
class PageLine:
    """A line of text on the page, with the look it has now."""
    rect: tuple       # (x0, y0, x1, y1) in unrotated PDF coordinates
    text: str
    family: str
    size: float
    color: tuple      # r, g, b as 0..1
    bold: bool
    scanned: bool     # the text is only a picture (read with OCR)


def _line(ln, scanned: bool) -> PageLine | None:
    text = "".join(s.text for s in ln.spans).strip()
    spans = [s for s in ln.spans if s.text.strip()]
    if not spans or not any(c.isalnum() for c in text):
        return None
    main = max(spans, key=lambda s: len(s.text))
    color = tuple(int(main.color[i:i + 2], 16) / 255 for i in (0, 2, 4))
    return PageLine(tuple(ln.bbox), " ".join(text.split()), main.font or "Arial", main.size, color, main.bold, scanned)


def lines_of(page: fitz.Page) -> list[PageLine]:
    """The lines of the page's own text. Empty for a scanned page."""
    from . import convert
    if convert._invisible_share(page) > 0.5:
        return []   # a scan with a hidden text layer: the letters that are seen belong to the picture
    out = [_line(ln, False) for b in convert._blocks_from_dict(page) for ln in b.lines]
    return [x for x in out if x]


def scan_lines(data: bytes, pno: int, dpi: int = 200) -> list[PageLine] | None:
    """The lines of a scanned page, read with Windows OCR. None when it is not available. For a worker thread."""
    from . import convert, ocr
    if not ocr.available():
        return None
    with fitz.open("pdf", data) as doc:
        model = convert._scanned_page(doc[pno], dpi, ocr.recognize_lines)
    out = [_line(ln, True) for b in model.blocks for ln in b.lines]
    return [x for x in out if x]


def _picture(page: fitz.Page, clip: fitz.Rect, zoom: float) -> np.ndarray:
    pix = page.get_pixmap(matrix=fitz.Matrix(zoom, zoom), clip=clip, alpha=False, colorspace=fitz.csRGB)
    return np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, 3)


def _ink_box(marks: np.ndarray) -> tuple | None:
    ys, xs = np.nonzero(marks)
    return (xs.min(), ys.min(), xs.max() + 1, ys.max() + 1) if len(xs) else None


def _paper(rgb: np.ndarray) -> np.ndarray:
    edge = np.concatenate([rgb[0], rgb[-1], rgb[:, 0], rgb[:, -1]])
    return np.median(edge, axis=0)


def text_box(page: fitz.Page, line: PageLine) -> tuple[tuple, float]:
    """The rectangle and font size of a text box whose letters fall on the letters of [line]."""
    zoom = 4.0
    clip = fitz.Rect(line.rect) + (-2, -1, 2, 1)
    seen = _picture(page, clip, zoom)
    old = _ink_box(np.abs(seen.astype(np.int16) - _paper(seen)).max(axis=2) > 60)
    size = line.size
    pad = size * 3
    for turn in range(2):   # the second time with the corrected size
        wide = fitz.Rect(0, 0, clip.width + 2 * pad, size * 3)
        pix, (_, height) = pdf_ops.text_preview(wide, line.text, size, line.color, line.bold, line.family, zoom)
        alpha = np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, pix.n)[:, :, pix.n - 1]
        new = _ink_box(alpha > 90)
        if old is None or new is None:
            return (line.rect[0], line.rect[1], line.rect[0] + wide.width, line.rect[1] + height), size
        fit = (old[2] - old[0]) / max(1, new[2] - new[0])
        if abs(fit - 1) < 0.01:
            break
        size *= min(1.3, max(0.75, fit)) if turn == 0 else 1
    rtl = pdf_ops._has_arabic(line.text)
    dx = clip.x0 + ((old[2] - new[2]) if rtl else (old[0] - new[0])) / zoom
    dy = clip.y0 + ((old[1] + old[3]) - (new[1] + new[3])) / 2 / zoom
    # the empty side of the box is cut, the letters keep their place
    x0, x1 = (dx + new[0] / zoom - size, dx + wide.width) if rtl else (dx, dx + new[2] / zoom + size)
    return (x0, dy, x1, dy + height), size


def take_out(page: fitz.Page, line: PageLine):
    """Removes [line] from the page and leaves what is behind it."""
    r = fitz.Rect(line.rect)
    if line.scanned:
        zoom = 2.0
        clip = r + (-2, -2, 2, 2)
        paper = _paper(_picture(page, clip, zoom)) / 255
        page.draw_rect(r + (-1, -1, 1, 1), color=None, fill=tuple(float(v) for v in paper), overlay=True)
        return
    # a strip through the middle of the letters, so the lines above and below are not touched
    third = r.height * 0.35
    page.add_redact_annot(fitz.Rect(r.x0, r.y0 + third, r.x1, r.y1 - third), fill=False)
    page.apply_redactions(images=fitz.PDF_REDACT_IMAGE_NONE, graphics=fitz.PDF_REDACT_LINE_ART_NONE,
                          text=fitz.PDF_REDACT_TEXT_REMOVE)


def mosaic(page: fitz.Page, rect: fitz.Rect, dpi: int = 150):
    """Hides [rect] (unrotated coordinates) behind a mosaic. What was there is really removed from the file."""
    rect = fitz.Rect(rect) & (page.rect * page.derotation_matrix).normalize()
    if rect.is_empty or rect.width < 2 or rect.height < 2:
        return False
    # letters that are cut by the edge disappear whole, so the mosaic covers them whole
    area = fitz.Rect(rect)
    for block in page.get_text("rawdict", flags=fitz.TEXTFLAGS_RAWDICT & ~fitz.TEXT_PRESERVE_IMAGES)["blocks"]:
        for ln in block.get("lines", []):
            for s in ln["spans"]:
                for c in s["chars"]:
                    b = fitz.Rect(c["bbox"])
                    if b.intersects(rect):
                        area |= b
    for a in list(page.annots() or []):
        if a.type[0] != fitz.PDF_ANNOT_REDACT and a.rect.intersects(area):
            area |= a.rect & page.rect
    shown = (area * page.rotation_matrix).normalize()
    img = _picture(page, shown, dpi / 72)
    h, w = img.shape[:2]
    block = max(6, round(max(page.rect.width, page.rect.height) * dpi / 72 / 110))
    small = cv2.resize(img, (max(1, round(w / block)), max(1, round(h / block))), interpolation=cv2.INTER_AREA)
    out = cv2.resize(small, (w, h), interpolation=cv2.INTER_NEAREST)
    ok, buf = cv2.imencode(".png", out[:, :, ::-1])
    for a in list(page.annots() or []):
        if a.type[0] != fitz.PDF_ANNOT_REDACT and a.rect.intersects(area):
            page.delete_annot(a)
    page.add_redact_annot(rect, fill=False)
    page.apply_redactions(images=fitz.PDF_REDACT_IMAGE_PIXELS, graphics=fitz.PDF_REDACT_LINE_ART_REMOVE_IF_COVERED,
                          text=fitz.PDF_REDACT_TEXT_REMOVE)
    pdf_ops.insert_patch(page, area, buf.tobytes())
    return True


def ink_patch(data: bytes, pno: int, pencil: bool, dpi: int = 200) -> tuple[bytes, bytes] | None:
    """A picture as big as the page without its handwriting, and the mask of what changed, or None. For a worker thread."""
    from . import ink
    with fitz.open("pdf", data) as doc:
        page = doc[pno]
        img = _picture(page, page.rect, min(dpi / 72, 5000 / max(page.rect.width, page.rect.height)))[:, :, ::-1].copy()
    out = ink.remove_handwriting(img, pencil)
    changed = np.any(out != img, axis=2)
    if not changed.any():
        return None
    # a little wider, so no outline of the ink shines through at the edge of the patch
    changed = cv2.dilate(changed.astype(np.uint8), np.ones((5, 5), np.uint8))
    return (cv2.imencode(".jpg", out, [cv2.IMWRITE_JPEG_QUALITY, 92])[1].tobytes(),
            cv2.imencode(".png", changed * 255)[1].tobytes())
