"""PDF operations: merge images/PDFs, write text, draw, insert images, page tools."""
from __future__ import annotations

import os
import html

import pymupdf as fitz  # PyMuPDF

from .paths import find_arabic_font

IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".bmp", ".tif", ".tiff", ".gif", ".webp", ".jfif"}
PAGE_SIZES = {
    "A4": fitz.paper_rect("a4"),
    "A3": fitz.paper_rect("a3"),
    "Letter": fitz.paper_rect("letter"),
    "Legal": fitz.paper_rect("legal"),
}


def is_image(path: str) -> bool:
    return os.path.splitext(path)[1].lower() in IMAGE_EXTS


def merge_to_pdf(files: list[str], dst: str, page_size: str = "original",
                 margin: float = 0, image_bytes_hook=None, progress=None) -> int:
    """Merge images and PDFs (in order) into one PDF. Returns the page count.

    page_size: "original" keeps each image/page size, otherwise one of PAGE_SIZES
    (images are fitted and centred, orientation follows the image).
    image_bytes_hook(path) -> bytes|None lets the caller enhance an image first.
    """
    out = fitz.open()
    total = len(files)
    for i, path in enumerate(files):
        if is_image(path):
            data = image_bytes_hook(path) if image_bytes_hook else None
            ftype = "png"
            if data is None:
                with open(path, "rb") as f:
                    data = f.read()
                ftype = os.path.splitext(path)[1][1:].lower().replace("jfif", "jpg")
            # opened as a document so multi-page TIFF files keep all pages
            img_doc = fitz.open(stream=data, filetype=ftype)
            for img_page in img_doc:
                pix_rect = img_page.rect
                if page_size == "original":
                    target = fitz.Rect(0, 0, pix_rect.width, pix_rect.height)
                else:
                    target = fitz.Rect(PAGE_SIZES[page_size])
                    if pix_rect.width > pix_rect.height:  # landscape image -> landscape page
                        target = fitz.Rect(0, 0, target.height, target.width)
                page = out.new_page(width=target.width, height=target.height)
                box = page.rect + (margin, margin, -margin, -margin)
                if len(img_doc) == 1:
                    page.insert_image(box, stream=data, keep_proportion=True)
                else:
                    pdfbytes = img_doc.convert_to_pdf(img_page.number, img_page.number + 1)
                    tmp = fitz.open("pdf", pdfbytes)
                    page.show_pdf_page(box, tmp, 0)
                    tmp.close()
            img_doc.close()
        elif path.lower().endswith(".pdf"):
            src = fitz.open(path)
            if page_size == "original":
                out.insert_pdf(src)
            else:
                for p in src:
                    target = fitz.Rect(PAGE_SIZES[page_size])
                    if p.rect.width > p.rect.height:
                        target = fitz.Rect(0, 0, target.height, target.width)
                    page = out.new_page(width=target.width, height=target.height)
                    page.show_pdf_page(page.rect + (margin, margin, -margin, -margin), src, p.number)
            src.close()
        else:
            # any other document type PyMuPDF understands (xps, epub, svg, txt...)
            src = fitz.open(path)
            out.insert_pdf(fitz.open("pdf", src.convert_to_pdf()))
            src.close()
        if progress:
            progress(i + 1, total)
    n = len(out)
    out.save(dst, garbage=3, deflate=True)
    out.close()
    return n


def _font_css():
    font = find_arabic_font()
    if not font:
        return "", None
    folder, name = os.path.split(font)
    css = "@font-face {font-family: appfont; src: url(%s);} * {font-family: appfont;}" % name
    return css, fitz.Archive(folder)


def insert_text(page: fitz.Page, rect: fitz.Rect, text: str, fontsize: float = 14,
                color=(0, 0, 0), bold: bool = False, align: str = "auto") -> bool:
    """Insert (Arabic or Latin) text into a box. Returns False if the text did not fit."""
    css, archive = _font_css()
    has_arabic = any("؀" <= ch <= "ۿ" or "ݐ" <= ch <= "ݿ" for ch in text)
    direction = "rtl" if has_arabic else "ltr"
    if align == "auto":
        align = "right" if has_arabic else "left"
    r, g, b = (int(c * 255) for c in color)
    body = "<br>".join(html.escape(line) for line in text.split("\n"))
    weight = "bold" if bold else "normal"
    css += (" body {font-size: %.1fpx; color: rgb(%d,%d,%d); text-align: %s; direction: %s; font-weight: %s; margin:0;}"
            % (fontsize, r, g, b, align, direction, weight))
    html_text = f'<body dir="{direction}">{body}</body>'
    rect = fitz.Rect(rect)
    # grow the box downwards until the text fits (up to page bottom)
    for _ in range(6):
        try:
            spare, _scale = page.insert_htmlbox(rect, html_text, css=css, archive=archive, scale_low=1)
        except TypeError:
            spare = page.insert_htmlbox(rect, html_text, css=css, archive=archive)
            spare = spare[0] if isinstance(spare, tuple) else spare
        if spare >= 0:
            return True
        rect.y1 = min(page.rect.y1, rect.y1 + max(40, rect.height))
    return False


def add_ink(page: fitz.Page, points: list[tuple[float, float]], color=(0, 0, 1), width: float = 2.0):
    if len(points) < 2:
        return None
    annot = page.add_ink_annot([points])
    annot.set_colors(stroke=color)
    annot.set_border(width=width)
    annot.update()
    return annot


def add_highlight_rect(page: fitz.Page, rect: fitz.Rect, color=(1, 1, 0)):
    """Highlight the text inside rect; if there is no text, draw a translucent box."""
    words = [fitz.Rect(w[:4]) for w in page.get_text("words") if fitz.Rect(w[:4]).intersects(rect)]
    if words:
        annot = page.add_highlight_annot(quads=[w.quad for w in words])
    else:
        annot = page.add_rect_annot(rect)
        annot.set_colors(stroke=None, fill=color)
        annot.set_border(width=0)
        annot.set_opacity(0.35)
        annot.update()
        return annot
    annot.set_colors(stroke=color)
    annot.update()
    return annot


def add_rect(page: fitz.Page, rect: fitz.Rect, color=(1, 0, 0), width: float = 2.0, fill=None):
    annot = page.add_rect_annot(rect)
    annot.set_colors(stroke=color, fill=fill)
    annot.set_border(width=width)
    annot.update()
    return annot


def add_whiteout(page: fitz.Page, rect: fitz.Rect):
    """Cover an area with white (to hide / replace text)."""
    page.draw_rect(rect, color=None, fill=(1, 1, 1), overlay=True)


def insert_image(page: fitz.Page, rect: fitz.Rect, image_path: str):
    page.insert_image(rect, filename=image_path, keep_proportion=True, overlay=True)


def pdf_to_images(src: str, out_dir: str, dpi: int = 200, fmt: str = "png") -> list[str]:
    doc = fitz.open(src)
    base = os.path.splitext(os.path.basename(src))[0]
    paths = []
    for page in doc:
        pix = page.get_pixmap(dpi=dpi, alpha=False)
        p = os.path.join(out_dir, f"{base}_{page.number + 1:03d}.{fmt}")
        pix.save(p)
        paths.append(p)
    doc.close()
    return paths
