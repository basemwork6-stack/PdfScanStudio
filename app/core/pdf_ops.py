"""PDF operations: merge images/PDFs, write text, draw, insert images, page tools."""
from __future__ import annotations

import os
import re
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


def _is_office(path: str) -> bool:
    return os.path.splitext(path)[1].lower() in {".docx", ".doc", ".docm", ".rtf", ".odt", ".xlsx", ".xls",
                                                 ".xlsm", ".csv", ".ods"}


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
        elif path.lower().endswith(".pdf") or _is_office(path):
            if _is_office(path):  # Word / Excel -> PDF first
                from . import office
                import tempfile
                tmp = os.path.join(tempfile.mkdtemp(prefix="bsm_merge_"), "doc.pdf")
                office.office_to_pdf(path, tmp)
                src = fitz.open("pdf", open(tmp, "rb").read())
            else:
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


def _has_arabic(text: str) -> bool:
    return any("\u0600" <= ch <= "\u06FF" or "\u0750" <= ch <= "\u077F" or "\uFB50" <= ch <= "\uFEFF" for ch in text)


_glyph_cache: dict[str, "fitz.Font | None"] = {}


def _font_obj(path: str):
    if path not in _glyph_cache:
        try:
            _glyph_cache[path] = fitz.Font(fontfile=path)
        except Exception:
            _glyph_cache[path] = None
    return _glyph_cache[path]


def _font_supports(path: str, text: str) -> bool:
    f = _font_obj(path)
    return f is not None and all(f.has_glyph(ord(ch)) for ch in set(text) if not ch.isspace())


def resolve_font(family: str | None, text: str, bold: bool = False) -> tuple[str | None, bool]:
    """Font file of the chosen family. Returns (path, covers_all_text). When the chosen font lacks some
    letters (e.g. a Latin-only font for Arabic) only those words get a fallback font."""
    from .fonts import styled_font_file
    if family:
        path = styled_font_file(family, bold)
        if path:
            return path, _font_supports(path, text)
        return find_arabic_font(), False
    return find_arabic_font(), True


def _font_html(text: str, font_path: str | None, fallback: str | None) -> str:
    """Escaped HTML for the text; words the main font can't draw get the fallback font."""
    def esc(line):
        if not font_path or not fallback or fallback == font_path:
            return html.escape(line)
        out = []
        for part in re.split(r"(\s+)", line):
            if part and not part.isspace() and not _font_supports(font_path, part):
                out.append('<span class="fb">%s</span>' % html.escape(part))
            else:
                out.append(html.escape(part))
        return "".join(out)
    return "<br>".join(esc(line) for line in text.split("\n"))


def insert_text_ex(page: fitz.Page, rect: fitz.Rect, text: str, fontsize: float = 14,
                   color=(0, 0, 0), bold: bool = False, align: str = "auto", family: str | None = None):
    """Insert (Arabic or Latin) text into a box with the chosen font. Returns (fitted, final_rect)."""
    font_path, complete = resolve_font(family, text, bold)
    fallback = None if complete else find_arabic_font()
    css, archive = "", None
    if font_path:
        archive = fitz.Archive()
        archive.add(os.path.dirname(font_path))
        css = "@font-face {font-family: appfont; src: url(%s);} * {font-family: appfont;}" % os.path.basename(font_path)
        if fallback and fallback != font_path:
            if os.path.dirname(fallback) != os.path.dirname(font_path):
                archive.add(os.path.dirname(fallback))
            css += (" @font-face {font-family: fbfont; src: url(%s);} .fb {font-family: fbfont;}"
                    % os.path.basename(fallback))
    has_arabic = _has_arabic(text)
    direction = "rtl" if has_arabic else "ltr"
    # Arabic starts at the right by itself; naming a side would be mirrored for right-to-left text
    side = "" if align == "auto" else f" text-align: {align};"
    if align == "auto":
        align = "right" if has_arabic else "left"
    r, g, b = (int(c * 255) for c in color)
    body = _font_html(text, font_path, fallback)
    weight = "bold" if bold else "normal"
    css += (" body {font-size: %.1fpx; color: rgb(%d,%d,%d); %s direction: %s; font-weight: %s; margin:0;}"
            % (fontsize, r, g, b, side, direction, weight))
    html_text = f'<body dir="{direction}">{body}</body>'
    rect = fitz.Rect(rect)
    for _ in range(6):
        try:
            spare, _scale = page.insert_htmlbox(rect, html_text, css=css, archive=archive, scale_low=1)
        except TypeError:
            spare = page.insert_htmlbox(rect, html_text, css=css, archive=archive)
            spare = spare[0] if isinstance(spare, tuple) else spare
        if spare >= 0:
            return True, rect
        rect.y1 = min(page.rect.y1, rect.y1 + max(40, rect.height))
        rect.x0 = max(page.rect.x0, rect.x0 - 20) if align == "right" else rect.x0
    return False, rect


def insert_text(page, rect, text, fontsize=14, color=(0, 0, 0), bold=False, align="auto", family=None) -> bool:
    return insert_text_ex(page, rect, text, fontsize, color, bold, align, family)[0]


def text_preview(rect: fitz.Rect, text: str, fontsize: float, color, bold: bool, family: str | None,
                 zoom: float, page_height: float = 2000):
    """Render a text box on a transparent background. Returns (pixmap, final_rect_size (w, h))."""
    tmp = fitz.open()
    page = tmp.new_page(width=max(rect.width, 10), height=max(page_height, rect.height + 10))
    ok, final = insert_text_ex(page, fitz.Rect(0, 0, rect.width, rect.height), text, fontsize, color, bold,
                               family=family)
    # trim to the area that actually contains text
    bbox = fitz.Rect()
    for b in page.get_text("blocks"):
        bbox |= fitz.Rect(b[:4])
    h = max(final.height if bbox.is_empty else min(final.height, bbox.y1 + 4), fontsize)
    clip = fitz.Rect(0, 0, rect.width, h)
    pix = page.get_pixmap(matrix=fitz.Matrix(zoom, zoom), clip=clip, alpha=True)
    tmp.close()
    return pix, (rect.width, h)


def brush_stroke(page: fitz.Page, points: list[tuple[float, float]], color=(1, 1, 1), width: float = 20.0):
    """Paint a round brush stroke into the page content (covers whatever is below it)."""
    shape = page.new_shape()
    if len(points) == 1:
        x, y = points[0]
        shape.draw_circle(fitz.Point(x, y), width / 2)
        shape.finish(color=None, fill=color, width=0)
    else:
        shape.draw_polyline([fitz.Point(x, y) for x, y in points])
        shape.finish(color=color, fill=None, width=width, closePath=False, lineCap=1, lineJoin=1)
    shape.commit(overlay=True)


def insert_patch(page: fitz.Page, rect: fitz.Rect, png_bytes: bytes, mask: bytes | None = None):
    """Place an image patch exactly over rect (rect in unrotated page coordinates)."""
    page.insert_image(rect, stream=png_bytes, mask=mask, keep_proportion=False, overlay=True,
                      rotate=(-page.rotation) % 360 if page.rotation else 0)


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
