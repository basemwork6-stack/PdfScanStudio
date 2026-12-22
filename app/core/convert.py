"""PDF -> Word / PowerPoint that look like the original ("exact layout").

Every page is rebuilt as:
* a background picture of the page with its text taken out (lines, tables, shapes, photos and
  colours stay exactly where they were), and
* the text itself as real, editable text placed at the same position, with the same size,
  colour, weight and font name.

Scanned pages (pictures without text) are read with OCR; the ink of the recognised lines is
cleaned off the picture and the text is put on top, so the page stays editable.
Nothing extra is bundled: the files are written directly (the PowerPoint file starts from a
small empty template in assets/templates).
"""
from __future__ import annotations

import html
import re
import unicodedata
import zipfile
from dataclasses import dataclass, field

import numpy as np
import pymupdf as fitz

from .paths import resource

_AR = re.compile("[؀-ۿݐ-ݿﭐ-﷿ﹰ-﻿]")


def _has_ar(t: str) -> bool:
    return bool(_AR.search(t or ""))


def _clean(t: str) -> str:
    return unicodedata.normalize("NFKC", t).replace("\xa0", " ")


def _x(t: str) -> str:
    t = "".join(ch for ch in t if ch in "\t" or ord(ch) >= 32)
    return html.escape(t, quote=False)


# ============================================================== page model
@dataclass
class Span:
    text: str
    size: float
    bold: bool = False
    italic: bool = False
    color: str = "000000"
    font: str = ""
    x0: float = 0.0
    x1: float = 0.0


@dataclass
class Line:
    bbox: tuple
    spans: list
    rtl: bool = False


@dataclass
class Block:
    bbox: tuple
    lines: list
    rtl: bool = False
    align: str = "start"  # start | center | end | justify (start = right for RTL, left for LTR)

    @property
    def pitch(self) -> float:
        if len(self.lines) > 1:
            ys = [ln.bbox[1] for ln in self.lines]
            return max(1.0, (ys[-1] - ys[0]) / (len(ys) - 1))
        return max(1.0, self.lines[0].bbox[3] - self.lines[0].bbox[1])

    @property
    def size(self) -> float:
        sizes = [s.size for ln in self.lines for s in ln.spans if s.text.strip()]
        return max(sizes) if sizes else 11.0


@dataclass
class PageModel:
    width: float
    height: float
    background: bytes | None = None
    bg_ext: str = "png"
    blocks: list = field(default_factory=list)
    scanned: bool = False


_KNOWN = {
    "arialmt": "Arial", "arial": "Arial", "timesnewromanpsmt": "Times New Roman", "timesnewroman": "Times New Roman",
    "times": "Times New Roman", "helvetica": "Arial", "courier": "Courier New", "couriernewpsmt": "Courier New",
    "couriernew": "Courier New", "calibri": "Calibri", "cambria": "Cambria", "tahoma": "Tahoma", "verdana": "Verdana",
    "segoeui": "Segoe UI", "traditionalarabic": "Traditional Arabic", "simplifiedarabic": "Simplified Arabic",
    "arabictypesetting": "Arabic Typesetting", "sakkalmajalla": "Sakkal Majalla", "andalus": "Andalus",
    "georgia": "Georgia", "garamond": "Garamond", "symbolmt": "Symbol", "symbol": "Symbol",
}


def font_family(name: str) -> str:
    """'ABCDEF+TimesNewRomanPS-BoldMT' -> 'Times New Roman'."""
    n = (name or "").split("+", 1)[-1]
    n = re.split(r"[-,]", n)[0]
    key = re.sub(r"[^a-z]", "", n.lower())
    for suffix in ("bolditalic", "bold", "italic", "oblique", "regular", "mt", "ps"):
        if key in _KNOWN:
            break
        if key.endswith(suffix):
            key = key[: -len(suffix)]
    if key in _KNOWN:
        return _KNOWN[key]
    if " " not in n:
        n = re.sub(r"(?<=[a-z])(?=(Sans|Serif|Mono|Arabic|Naskh|Kufi|Text|Display|Condensed|Roman|New|Gothic|"
                   r"Book|Typesetting|Majalla|Medium|Light|Semi|Extra|UI)(?![a-z]))", " ", n)
    n = re.sub(r"(PSMT|MT|PS)$", "", n).strip()
    return n or "Arial"


def _align(lines: list, rtl: bool, pw: float) -> str:
    """Guess the alignment of a block from where its lines start and end."""
    if not lines:
        return "start"
    x0s = [ln.bbox[0] for ln in lines]
    x1s = [ln.bbox[2] for ln in lines]
    bx0, bx1 = min(x0s), max(x1s)
    size = max((s.size for ln in lines for s in ln.spans), default=11)
    tol = max(2.0, size * 0.4)
    if len(lines) == 1:
        cx = (bx0 + bx1) / 2
        if abs(cx - pw / 2) < pw * 0.04 and (bx1 - bx0) < pw * 0.75:
            return "center"
        return "start"
    left_same = max(x0s) - min(x0s) < tol
    right_same = max(x1s) - min(x1s) < tol
    body = lines[:-1]
    if left_same and right_same and (bx1 - bx0) > pw * 0.35:
        return "justify"
    if all(abs((ln.bbox[0] + ln.bbox[2]) / 2 - (bx0 + bx1) / 2) < tol for ln in lines) and not left_same:
        return "center"
    if rtl:
        return "start" if right_same or len(body) == 0 else ("end" if left_same else "start")
    return "start" if left_same else ("end" if right_same else "start")


# ============================================================== digital pages
def _invisible_share(page) -> float:
    """Share of the page's characters that are invisible (an OCR text layer over a scan)."""
    try:
        tt = page.get_texttrace()
    except Exception:
        return 0.0
    total = hid = 0
    for s in tt:
        n = len(s.get("chars", ()))
        total += n
        if s.get("type") == 3 or s.get("opacity", 1) == 0:
            hid += n
    return hid / total if total else 0.0


_ALEFS = "اأإآ"


def raw_span_text(span: dict) -> str:
    """Text of a 'rawdict' span with the lam-alef ligature put back in reading order
    (some PDF writers make MuPDF emit it as alef + lam)."""
    chars = list(span.get("chars", ()))
    i = 1
    while i < len(chars) - 1:
        z, prev, nxt = chars[i], chars[i - 1], chars[i + 1]
        if (z["c"] in _ALEFS and nxt["c"] == "ل" and abs(z["origin"][0] - prev["origin"][0]) < 0.3
                and (z["bbox"][2] - z["bbox"][0]) < 0.3):
            chars[i], chars[i + 1] = nxt, z
            i += 2
            continue
        i += 1
    return "".join(c["c"] for c in chars)


def _ch_kind(c: str) -> str:
    if _AR.match(c) and not ("٠" <= c <= "٩" or "۰" <= c <= "۹"):
        return "R"
    if c.isalnum():
        return "L"
    return "N"


_MIRROR = str.maketrans("()[]{}<>«»", ")(][}{><»«")


def _visual_to_logical(chars: list, rtl: bool) -> list:
    """chars sorted left-to-right on the page -> reading order. Items are (char, style)."""
    seq = list(reversed(chars)) if rtl else list(chars)
    flip = "L" if rtl else "R"
    kinds = [_ch_kind(c) for c, _ in seq]
    out = []
    i = 0
    n = len(seq)
    while i < n:
        if kinds[i] == flip:
            j = i
            last = i
            while j < n and kinds[j] in (flip, "N"):
                if kinds[j] == flip:
                    last = j
                j += 1
            out.extend(reversed(seq[i:last + 1]))
            i = last + 1
        else:
            c, st = seq[i]
            if rtl and kinds[i] == "N":
                c = c.translate(_MIRROR)
            out.append((c, st))
            i += 1
    return out


def _seg_chars(span: dict, style) -> list:
    """rawdict span -> [(x_for_sorting, char, style)], keeping marks with their letter and
    putting the second half of a lam-alef ligature on the correct side."""
    out = []
    chars = span.get("chars", ())
    for k, ch in enumerate(chars):
        c = ch["c"]
        x0, x1 = ch["bbox"][0], ch["bbox"][2]
        w = x1 - x0
        if unicodedata.category(c) == "Mn" and w < 0.3 and not (out and _AR.match(out[-1][1][:1])):
            continue  # a stray mark after a number or at the start: it would corrupt the number
        if unicodedata.category(c) == "Mn" and out:
            # harakat stay with their letter
            out[-1] = out[-1][:1] + (out[-1][1] + c,) + out[-1][2:]
            continue
        x = (x0 + x1) / 2
        if w < 0.3 and c in _ALEFS and k + 1 < len(chars) and chars[k + 1]["c"] == "ل":
            # lam-alef ligature: the alef belongs after the lam (left of it on the page)
            lam = chars[k + 1]
            x = lam["bbox"][0] - 0.01
            prev = chars[k - 1]["c"] if k else ""
            after = chars[k + 2]["c"] if k + 2 < len(chars) else ""
            if not _AR.match(prev or " ") and after and _AR.match(after):
                # at the start of a word some writers drop the article's alef: «الاسم» came out «لاسم»
                out.append((lam["bbox"][2] + 0.01, "ا", style, lam["bbox"][2], lam["bbox"][2]))
        elif (w < 0.3 and _AR.match(c) and k + 1 < len(chars) and _AR.match(chars[k + 1]["c"])
              and abs(chars[k + 1]["bbox"][2] - x0) < 0.3 and chars[k + 1]["bbox"][2] - chars[k + 1]["bbox"][0] > 0.3):
            # other ligatures written the same way («ميزان» came out «مزيان»): this letter follows the next one
            x = chars[k + 1]["bbox"][0] - 0.01
        elif w < 0.3 and out:
            out[-1] = out[-1][:1] + (out[-1][1] + c,) + out[-1][2:]
            continue
        out.append((x, c, style, x0, x1))
    return out


def _is_ltr_run(t: str) -> bool:
    return not _has_ar(t) and bool(re.search(r"[A-Za-z0-9]", t))


def _line_dir(text: str) -> bool:
    ar = len(_AR.findall(text))
    lat = len(re.findall(r"[A-Za-z]", text))
    return ar > 0 and ar >= lat * 0.6


def _vrules(page) -> list:
    """Vertical lines drawn on the page (table rules) as (x, y0, y1)."""
    out = []
    try:
        drawings = page.get_drawings()
    except Exception:
        return out
    for d in drawings:
        for it in d.get("items", ()):
            if it[0] == "l":
                a, b = it[1], it[2]
                if abs(a.x - b.x) < 1.0 and abs(a.y - b.y) > 4:
                    out.append(((a.x + b.x) / 2, min(a.y, b.y), max(a.y, b.y)))
            elif it[0] == "re":
                r = it[1]
                if r.width < 2.0 and r.height > 4:
                    out.append(((r.x0 + r.x1) / 2, r.y0, r.y1))
                elif d.get("color") is not None and r.height > 4:  # outlined box: both sides are rules
                    out += [(r.x0, r.y0, r.y1), (r.x1, r.y0, r.y1)]
    return out


def _kind(c: str) -> str:
    c = c[:1]
    if c.isdigit():
        return "d"
    if _AR.match(c):
        return "a"
    if c.isalpha():
        return "l"
    return ""


def _glued_cells(a, b, size: float) -> bool:
    """Two neighbouring cells with no rule between them («01120091النقدية», «8,474,336.52SAR»):
    no space, a small gap and a change of script."""
    ka, kb = _kind(a[1]), _kind(b[1])
    if not ka or not kb or ka == kb or {ka, kb} == {"a"}:
        return False
    return b[3] - a[4] > size * 0.1


def _rows(segments: list, rules: list | None = None) -> list:
    """Join pieces of the same visual line and rebuild the text in reading order from the
    position of every character (works whatever order the PDF stored the text in)."""
    segs = sorted(segments, key=lambda l: (l[0][1], l[0][0]))
    rows: list[list] = []
    for sg in segs:
        bb = sg[0]
        h = bb[3] - bb[1]
        size = sg[2]
        hit = None
        for r in rows[-6:]:
            rb = (min(x[0][0] for x in r), min(x[0][1] for x in r), max(x[0][2] for x in r), max(x[0][3] for x in r))
            rh = rb[3] - rb[1]
            vov = min(rb[3], bb[3]) - max(rb[1], bb[1])
            gap = max(bb[0] - rb[2], rb[0] - bb[2])
            if vov > 0.6 * min(h, rh) and gap < size * 1.2:
                hit = r
                break
        if hit is not None:
            hit.append(sg)
        else:
            rows.append([sg])
    out = []
    for r in rows:
        size = max(sg[2] for sg in r)
        chars = sorted((c for sg in r for c in sg[1]), key=lambda t: t[0])
        uniq = []
        for ch in chars:  # some writers draw the same glyph twice
            if uniq and ch[1] == uniq[-1][1] and abs(ch[0] - uniq[-1][0]) < 0.3:
                continue
            uniq.append(ch)
        # split at wide gaps (table cells / columns on the same baseline)
        top = min(x[0][1] for x in r)
        bottom = max(x[0][3] for x in r)
        mid = (top + bottom) / 2
        cuts = sorted(x for x, y0, y1 in (rules or ()) if y0 - 1 <= mid <= y1 + 1)
        pieces, cur = [], []
        for ch in uniq:
            ruled = bool(cur) and (any(cur[-1][0] < x < ch[0] for x in cuts) or _glued_cells(cur[-1], ch, size))
            if cur and (ruled or ch[1].strip() and ch[3] - max(c[4] for c in cur) > size * 2.0):
                pieces.append(cur)
                cur = []
            cur.append(ch)
        if cur:
            pieces.append(cur)
        top = min(x[0][1] for x in r)
        bottom = max(x[0][3] for x in r)
        for piece in pieces:
            ln = _make_line(piece, top, bottom)
            if ln:
                out.append(ln)
    return out


def _fix_brackets(spans: list):
    """Some PDF writers store the bracket shape seen in right-to-left text, others the typed
    character: if the brackets read backwards (a closing one first), swap them."""
    text = "".join(sp.text for sp in spans)
    first = re.search(r"[()\[\]]", text)
    if not first or first.group(0) not in ")]":
        return
    depth = 0
    for ch in text:
        if ch in "([":
            depth += 1
        elif ch in ")]":
            depth -= 1
    swap = str.maketrans("()[]", ")(][")
    for sp in spans:
        sp.text = sp.text.translate(swap)


def _make_line(chars: list, top: float, bottom: float):
    text = "".join(c[1] for c in chars)
    if not text.strip():
        return None
    rtl = _line_dir(text)
    logical = _visual_to_logical([(c[1], c[2]) for c in chars], rtl)
    spans = []
    for c, st in logical:
        if spans and spans[-1][1] == st:
            spans[-1][0].append(c)
        else:
            spans.append(([c], st))
    res = []
    for cs, st in spans:
        t = _clean("".join(cs))
        if t:
            res.append(Span(t, st.size, st.bold, st.italic, st.color, st.font))
    if not res:
        return None
    _fix_brackets(res)
    res[0].text = res[0].text.lstrip() or res[0].text
    res[-1].text = res[-1].text.rstrip() or res[-1].text
    xs = [c[3] for c in chars if c[1].strip()] or [chars[0][3]]
    xe = [c[4] for c in chars if c[1].strip()] or [chars[-1][4]]
    return Line((min(xs), top, max(xe), bottom), res, rtl)


def _paragraphs(lines: list, pw: float) -> list:
    """Group lines into blocks with an even line pitch, so they can be laid out exactly."""
    groups: list[list] = []
    for ln in sorted(lines, key=lambda l: (round(l.bbox[1], 1), l.bbox[0])):
        h = ln.bbox[3] - ln.bbox[1]
        size = max((s.size for s in ln.spans), default=10)
        placed = False
        for g in reversed(groups[-8:]):
            last = g[-1]
            lsize = max((s.size for s in last.spans), default=10)
            overlap = min(last.bbox[2], ln.bbox[2]) - max(last.bbox[0], ln.bbox[0])
            pitch = ln.bbox[1] - last.bbox[1]
            if overlap <= 0 or not (0.8 < size / lsize < 1.25) or ln.rtl != last.rtl:
                continue
            if len(g) == 1:
                tol = size * 2
                same_edge = (abs(ln.bbox[2] - last.bbox[2]) < tol) if ln.rtl else (abs(ln.bbox[0] - last.bbox[0]) < tol)
                w1, w2 = ln.bbox[2] - ln.bbox[0], last.bbox[2] - last.bbox[0]
                centred = (abs((ln.bbox[0] + ln.bbox[2]) / 2 - (last.bbox[0] + last.bbox[2]) / 2) < tol
                           and max(w1, w2) < 2.0 * max(1.0, min(w1, w2)))
                ok = h * 0.8 < pitch < max(h, size) * 1.7 and (same_edge or centred)
            else:
                gp = (g[-1].bbox[1] - g[0].bbox[1]) / (len(g) - 1)
                ok = abs(pitch - gp) < max(1.5, gp * 0.12)
            if ok:
                g.append(ln)
                placed = True
                break
        if not placed:
            groups.append([ln])
    blocks = []
    for g in groups:
        rtl = g[0].rtl
        bbox = (min(l.bbox[0] for l in g), min(l.bbox[1] for l in g), max(l.bbox[2] for l in g), max(l.bbox[3] for l in g))
        blocks.append(Block(bbox, g, rtl, _align(g, rtl, pw)))
    return blocks


def _blocks_from_dict(page) -> list:
    flags = fitz.TEXTFLAGS_RAWDICT & ~fitz.TEXT_PRESERVE_IMAGES
    d = page.get_text("rawdict", flags=flags)
    segments = []
    for b in d["blocks"]:
        if b.get("type") != 0:
            continue
        for ln in b["lines"]:
            dx, dy = ln.get("dir", (1, 0))
            if abs(dy) > 0.05 or dx < 0:  # rotated / vertical text stays in the picture
                continue
            chars = []
            size = 0.0
            for s in ln["spans"]:
                font = s.get("font", "")
                fl = font.lower()
                bold = bool(s["flags"] & 16) or "bold" in fl or "black" in fl
                italic = bool(s["flags"] & 2) or "italic" in fl or "oblique" in fl
                st = Span("", round(s["size"], 1), bold, italic, "%06X" % (s.get("color", 0) & 0xFFFFFF), font_family(font))
                size = max(size, s["size"])
                chars += _seg_chars(s, st)
            if chars and "".join(c[1] for c in chars).strip():
                segments.append((tuple(ln["bbox"]), chars, size))
    return _paragraphs(_rows(segments, _vrules(page)), page.rect.width)


def _render(page, dpi: int) -> tuple[bytes, str] | tuple[None, None]:
    pix = page.get_pixmap(dpi=dpi, alpha=False)
    if np.frombuffer(pix.samples_mv, np.uint8).min() >= 250:  # blank white page
        return None, None
    if page.get_images():
        return pix.tobytes("jpeg", jpg_quality=85), "jpeg"
    return pix.tobytes("png"), "png"


def _digital_page(page, dpi: int) -> PageModel:
    blocks = _blocks_from_dict(page)
    for b in blocks:
        for ln in b.lines:
            page.add_redact_annot(fitz.Rect(ln.bbox), fill=False)
    try:
        page.apply_redactions(images=fitz.PDF_REDACT_IMAGE_NONE, graphics=fitz.PDF_REDACT_LINE_ART_NONE,
                              text=fitz.PDF_REDACT_TEXT_REMOVE)
    except TypeError:  # older PyMuPDF
        page.apply_redactions(images=fitz.PDF_REDACT_IMAGE_NONE)
    bg, ext = _render(page, dpi)
    return PageModel(page.rect.width, page.rect.height, bg, ext or "png", blocks)


# ============================================================== scanned pages
def _page_bgr(page, dpi: int) -> np.ndarray:
    pix = page.get_pixmap(dpi=dpi, alpha=False, colorspace=fitz.csRGB)
    a = np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, 3)
    return a[:, :, ::-1].copy()


def erase_text(bgr: np.ndarray, boxes) -> tuple[np.ndarray, list[str]]:
    """Clean the ink inside each box (filled with the surrounding paper colour).
    Returns the cleaned picture and the ink colour found in each box (hex)."""
    import cv2
    out = bgr.copy()
    h, w = bgr.shape[:2]
    colors = []
    for (x0, y0, x1, y1) in boxes:
        pad = max(2, int((y1 - y0) * 0.12))
        x0i, y0i = max(0, int(x0) - pad), max(0, int(y0) - pad)
        x1i, y1i = min(w, int(x1) + pad), min(h, int(y1) + pad)
        if x1i - x0i < 3 or y1i - y0i < 3:
            colors.append("000000")
            continue
        roi = out[y0i:y1i, x0i:x1i]
        gray = cv2.cvtColor(roi, cv2.COLOR_BGR2GRAY)
        _, ink = cv2.threshold(gray, 0, 255, cv2.THRESH_BINARY_INV + cv2.THRESH_OTSU)
        if ink.mean() > 127:  # light text on a dark background
            ink = 255 - ink
        rh, rw = ink.shape
        # keep table borders and rules: long straight strokes are not text
        lines = cv2.morphologyEx(ink, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (max(15, int(rw * 0.6)), 1)))
        lines |= cv2.morphologyEx(ink, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (1, max(5, int(rh * 0.95)))))
        lines = cv2.dilate(lines, np.ones((3, 3), np.uint8))
        ink[lines > 0] = 0
        ink_pix = roi[ink > 0]
        paper_pix = roi[(ink == 0) & (lines == 0)]
        if len(ink_pix):
            lum = ink_pix.astype(int).sum(axis=1)
            dark = ink_pix[lum <= np.percentile(lum, 25)]
            c = np.median(dark, axis=0).astype(int)
            colors.append("%02X%02X%02X" % (c[2], c[1], c[0]))
        else:
            colors.append("000000")
        if len(paper_pix):
            paper = np.median(paper_pix, axis=0).astype(np.uint8)
            k = max(1, int((y1 - y0) * 0.08))
            ink = cv2.dilate(ink, np.ones((2 * k + 1, 2 * k + 1), np.uint8))
            ink[lines > 0] = 0
            roi[ink > 0] = paper
    return out, colors


_MEASURE = None


def _fit_size(text: str, b) -> float:
    """Font size that makes the text as wide as the recognised line (Arial metrics)."""
    global _MEASURE
    by_height = (b[3] - b[1]) * 0.8
    try:
        if _MEASURE is None:
            from .paths import find_arabic_font
            ff = find_arabic_font()
            _MEASURE = fitz.Font(fontfile=ff) if ff else fitz.Font("helv")
        w1 = _MEASURE.text_length(text, fontsize=1)
        if w1 > 0:
            by_width = (b[2] - b[0]) / w1
            return round(max(4.0, min(by_height * 1.4, max(by_height * 0.6, by_width))), 1)
    except Exception:
        pass
    return round(max(4.0, by_height), 1)


def _group_ocr_lines(lines: list, pw: float) -> list:
    """OCR lines (already in points) -> paragraphs."""
    blocks: list[list] = []
    for ln in sorted(lines, key=lambda l: l.bbox[1]):
        h = ln.bbox[3] - ln.bbox[1]
        placed = False
        for g in reversed(blocks[-4:]):
            last = g[-1]
            lh = last.bbox[3] - last.bbox[1]
            gap = ln.bbox[1] - last.bbox[3]
            overlap = min(last.bbox[2], ln.bbox[2]) - max(last.bbox[0], ln.bbox[0])
            if -lh * 0.3 < gap < lh * 0.9 and 0.7 < h / max(lh, 1) < 1.4 and overlap > 0.4 * min(
                    ln.bbox[2] - ln.bbox[0], last.bbox[2] - last.bbox[0]):
                g.append(ln)
                placed = True
                break
        if not placed:
            blocks.append([ln])
    out = []
    for g in blocks:
        text = "".join(s.text for ln in g for s in ln.spans)
        rtl = _has_ar(text)
        bbox = (min(l.bbox[0] for l in g), min(l.bbox[1] for l in g), max(l.bbox[2] for l in g), max(l.bbox[3] for l in g))
        out.append(Block(bbox, g, rtl, _align(g, rtl, pw)))
    return out


def prepare_scan(bgr):
    """Photographed / scanned page: cut out of its background, straightened, same pixel size."""
    from . import scan_tools
    import cv2
    h, w = bgr.shape[:2]
    try:
        out = scan_tools.deskew(scan_tools.flatten_page(bgr))
    except Exception:
        return bgr
    if out.shape[:2] != (h, w):
        out = cv2.resize(out, (w, h), interpolation=cv2.INTER_AREA)
    return out


def ocr_for_tables(ocr_lines, bgr):
    """OCR on a copy without table rules (they confuse the reader into joining cells)."""
    if not ocr_lines:
        return None
    from . import scan_tools
    try:
        return ocr_lines(scan_tools.without_rules(bgr))
    except Exception:
        return ocr_lines(bgr)


def _scanned_page(page, dpi: int, ocr_lines, text_lines=None) -> PageModel:
    """text_lines: [(text, bbox_pt)] from an invisible text layer (no OCR needed)."""
    bgr = _page_bgr(page, dpi)
    f = dpi / 72.0
    pw, ph = page.rect.width, page.rect.height
    if text_lines is None:
        bgr = prepare_scan(bgr)
        res = ocr_for_tables(ocr_lines, bgr)
        text_lines = [(t, (b[0] / f, b[1] / f, b[2] / f, b[3] / f)) for t, b, *_ in (res or []) if t.strip()]
    lines = []
    if text_lines:
        cleaned, colors = erase_text(bgr, [(b[0] * f, b[1] * f, b[2] * f, b[3] * f) for _, b in text_lines])
        for (t, b), col in zip(text_lines, colors):
            size = _fit_size(_clean(t), b)
            lines.append(Line(tuple(b), [Span(_clean(t), size, False, False, col, "Arial")]))
        bgr = cleaned
    import cv2
    ok, buf = cv2.imencode(".jpg", bgr, [cv2.IMWRITE_JPEG_QUALITY, 82])
    return PageModel(pw, ph, buf.tobytes(), "jpeg", _group_ocr_lines(lines, pw), scanned=True)


def page_models(src: str, dpi: int = 200, ocr_lines=None, progress=None, pages=None):
    """Yield a PageModel for every page of the PDF."""
    doc = fitz.open(src)
    idx = list(range(len(doc))) if pages is None else pages
    try:
        for k, pno in enumerate(idx):
            one = fitz.open()
            one.insert_pdf(doc, from_page=pno, to_page=pno)
            page = one[0]
            if page.rotation:
                try:
                    page.remove_rotation()
                except Exception:
                    pass
            words = page.get_text("words")
            if words and _invisible_share(page) > 0.5:
                tl = []
                for b in _blocks_from_dict(page):
                    for ln in b.lines:
                        tl.append(("".join(s.text for s in ln.spans), ln.bbox))
                pm = _scanned_page(page, dpi, None, tl)
            elif words:
                pm = _digital_page(page, dpi)
            else:
                pm = _scanned_page(page, dpi, ocr_lines)
            one.close()
            if progress:
                progress(k + 1, len(idx))
            yield pm
    finally:
        doc.close()


# ============================================================== Word (exact layout)
_DOC_NS = ('xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" '
           'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" '
           'xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" '
           'xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" '
           'xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"')


def _tw(pt: float) -> int:
    return int(round(pt * 20))


def _emu(pt: float) -> int:
    return int(round(pt * 12700))


def _run_xml(s: Span, para_rtl: bool) -> str:
    rp = []
    fam = _x(s.font or "Arial")
    rp.append(f'<w:rFonts w:ascii="{fam}" w:hAnsi="{fam}" w:cs="{fam}"/>')
    if s.bold:
        rp.append("<w:b/><w:bCs/>")
    if s.italic:
        rp.append("<w:i/><w:iCs/>")
    if s.color and s.color != "000000":
        rp.append(f'<w:color w:val="{s.color}"/>')
    hs = max(2, int(round(s.size * 2)))
    rp.append(f'<w:sz w:val="{hs}"/><w:szCs w:val="{hs}"/>')
    if _has_ar(s.text):
        rp.append("<w:rtl/>")
    return f'<w:r><w:rPr>{"".join(rp)}</w:rPr><w:t xml:space="preserve">{_x(s.text)}</w:t></w:r>'


class LayoutDocx:
    def __init__(self):
        self.body: list[str] = []
        self.media: list[tuple[str, bytes]] = []
        self.pages: list[PageModel] = []
        self._id = 0

    def _nid(self) -> int:
        self._id += 1
        return self._id

    def _sect(self, pm: PageModel) -> str:
        orient = ' w:orient="landscape"' if pm.width > pm.height else ""
        return (f'<w:sectPr><w:pgSz w:w="{_tw(pm.width)}" w:h="{_tw(pm.height)}"{orient}/>'
                '<w:pgMar w:top="0" w:right="0" w:bottom="0" w:left="0" w:header="0" w:footer="0" w:gutter="0"/>'
                '</w:sectPr>')

    def _background(self, pm: PageModel) -> str:
        n = len(self.media) + 1
        name = f"page{n}.{'jpg' if pm.bg_ext == 'jpeg' else pm.bg_ext}"
        self.media.append((name, pm.background))
        cx, cy = _emu(pm.width), _emu(pm.height)
        i = self._nid()
        return (
            '<w:r><w:rPr><w:noProof/></w:rPr><w:drawing>'
            '<wp:anchor distT="0" distB="0" distL="0" distR="0" simplePos="0" relativeHeight="0" behindDoc="1" '
            'locked="1" layoutInCell="1" allowOverlap="1"><wp:simplePos x="0" y="0"/>'
            '<wp:positionH relativeFrom="page"><wp:posOffset>0</wp:posOffset></wp:positionH>'
            '<wp:positionV relativeFrom="page"><wp:posOffset>0</wp:posOffset></wp:positionV>'
            f'<wp:extent cx="{cx}" cy="{cy}"/><wp:effectExtent l="0" t="0" r="0" b="0"/><wp:wrapNone/>'
            f'<wp:docPr id="{i}" name="Page background {n}"/><wp:cNvGraphicFramePr/>'
            '<a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture">'
            f'<pic:pic><pic:nvPicPr><pic:cNvPr id="{i}" name="{name}"/><pic:cNvPicPr/></pic:nvPicPr>'
            f'<pic:blipFill><a:blip r:embed="rIdImg{n}"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>'
            f'<pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="{cx}" cy="{cy}"/></a:xfrm>'
            '<a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic>'
            '</a:graphicData></a:graphic></wp:anchor></w:drawing></w:r>')

    def _frame(self, b: Block, pm: PageModel) -> str:
        x0, y0, x1, y1 = b.bbox
        w = x1 - x0
        slack = w * 0.25 + b.size * 1.5  # room for a slightly wider substitute font
        # the slack stops at the page edges, so the text keeps its anchored side
        if b.align == "center":
            half = max(0.0, min(slack / 2, x0, pm.width - x1))
            fx, fw = x0 - half, w + 2 * half
        elif b.rtl:
            fx = max(0.0, x0 - slack)
            fw = x1 - fx
        else:
            fx = max(0.0, x0)
            fw = min(pm.width - fx, w + slack)
        pitch = b.pitch
        line = max(pitch, b.size * 1.05)
        y = max(0.0, y0 - max(0.0, line - (b.lines[0].bbox[3] - b.lines[0].bbox[1])) / 2)
        jc = ""
        if b.align == "center":
            jc = '<w:jc w:val="center"/>'
        elif b.align == "justify" and len(b.lines) > 1:
            jc = '<w:jc w:val="both"/>'
        elif not b.rtl and b.align == "end":
            jc = '<w:jc w:val="right"/>'
        ppr = (f'<w:pPr><w:framePr w:w="{_tw(fw)}" w:hRule="atLeast" w:h="{_tw(max(1, y1 - y0))}" w:wrap="none" '
               f'w:hAnchor="page" w:vAnchor="page" w:x="{_tw(fx)}" w:y="{_tw(y)}"/>'
               + ("<w:bidi/>" if b.rtl else "")
               + f'<w:spacing w:before="0" w:after="0" w:line="{_tw(line)}" w:lineRule="exact"/>'
               '<w:ind w:left="0" w:right="0" w:firstLine="0"/>' + jc + '</w:pPr>')
        runs = []
        for k, ln in enumerate(b.lines):
            if k:
                runs.append("<w:r><w:br/></w:r>")
            for s in ln.spans:
                runs.append(_run_xml(s, b.rtl))
        return f"<w:p>{ppr}{''.join(runs)}</w:p>"

    def add_page(self, pm: PageModel):
        if self.pages:  # close the previous page's section
            self.body.append(f"<w:p><w:pPr>{self._sect(self.pages[-1])}</w:pPr></w:p>")
        self.pages.append(pm)
        first = '<w:p><w:pPr><w:spacing w:before="0" w:after="0" w:line="20" w:lineRule="exact"/></w:pPr>'
        first += (self._background(pm) if pm.background else "") + "</w:p>"
        self.body.append(first)
        for b in pm.blocks:
            self.body.append(self._frame(b, pm))

    def save(self, path: str):
        last = self._sect(self.pages[-1]) if self.pages else ""
        doc = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
               f'<w:document {_DOC_NS}><w:body>' + "".join(self.body) + last + '</w:body></w:document>')
        exts = sorted({n.rsplit(".", 1)[1] for n, _ in self.media})
        ct = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
              '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
              '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
              '<Default Extension="xml" ContentType="application/xml"/>'
              + "".join(f'<Default Extension="{e}" ContentType="image/{"jpeg" if e == "jpg" else e}"/>' for e in exts) +
              '<Override PartName="/word/document.xml" '
              'ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>'
              '<Override PartName="/word/styles.xml" '
              'ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>'
              '<Override PartName="/word/settings.xml" '
              'ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.settings+xml"/>'
              '</Types>')
        rels = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" '
                'Target="word/document.xml"/></Relationships>')
        drels = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                 '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                 '<Relationship Id="rIdStyles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>'
                 '<Relationship Id="rIdSettings" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/settings" Target="settings.xml"/>'
                 + "".join(f'<Relationship Id="rIdImg{i + 1}" '
                           'Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" '
                           f'Target="media/{n}"/>' for i, (n, _) in enumerate(self.media)) +
                 '</Relationships>')
        styles = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                  '<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">'
                  '<w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Arial" w:hAnsi="Arial" w:cs="Arial"/>'
                  '<w:sz w:val="22"/><w:szCs w:val="22"/></w:rPr></w:rPrDefault>'
                  '<w:pPrDefault><w:pPr><w:spacing w:after="0" w:line="240" w:lineRule="auto"/></w:pPr></w:pPrDefault>'
                  '</w:docDefaults></w:styles>')
        sett = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                '<w:settings xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">'
                '<w:defaultTabStop w:val="720"/><w:compat>'
                '<w:compatSetting w:name="compatibilityMode" w:uri="http://schemas.microsoft.com/office/word" w:val="15"/>'
                '</w:compat></w:settings>')
        with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
            z.writestr("[Content_Types].xml", ct)
            z.writestr("_rels/.rels", rels)
            z.writestr("word/document.xml", doc)
            z.writestr("word/_rels/document.xml.rels", drels)
            z.writestr("word/styles.xml", styles)
            z.writestr("word/settings.xml", sett)
            for n, data in self.media:
                z.writestr("word/media/" + n, data)


def pdf_to_docx_exact(src: str, dst: str, progress=None, ocr_lines=None, dpi: int = 200) -> int:
    out = LayoutDocx()
    for pm in page_models(src, dpi, ocr_lines, progress):
        out.add_page(pm)
    if not out.pages:
        raise RuntimeError("empty document")
    out.save(dst)
    return len(out.pages)


# ============================================================== PowerPoint
_P_NS = ('xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" '
         'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" '
         'xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"')


def _slide_xml(pm: PageModel, scale: float, ox: float, oy: float, has_bg: bool) -> str:
    def e(v):
        return _emu(v)

    shapes = []
    sid = 2
    if has_bg:
        shapes.append(
            f'<p:pic><p:nvPicPr><p:cNvPr id="{sid}" name="Page picture"/><p:cNvPicPr><a:picLocks noChangeAspect="1"/>'
            '</p:cNvPicPr><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed="rId2"/><a:stretch><a:fillRect/></a:stretch>'
            f'</p:blipFill><p:spPr><a:xfrm><a:off x="{e(ox)}" y="{e(oy)}"/><a:ext cx="{e(pm.width * scale)}" '
            f'cy="{e(pm.height * scale)}"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr></p:pic>')
        sid += 1
    for b in pm.blocks:
        x0, y0, x1, y1 = b.bbox
        w = x1 - x0
        slack = w * 0.25 + b.size * 1.5
        # the slack stops at the page edges, so the text keeps its anchored side
        if b.align == "center":
            half = max(0.0, min(slack / 2, x0, pm.width - x1))
            fx, fw = x0 - half, w + 2 * half
        elif b.rtl:
            fx = max(0.0, x0 - slack)
            fw = x1 - fx
        else:
            fx = max(0.0, x0)
            fw = min(pm.width - fx, w + slack)
        pitch = max(b.pitch, b.size * 1.05)
        if b.align == "center":
            algn = "ctr"
        elif b.rtl:
            algn = "r" if b.align != "end" else "l"
        else:
            algn = "r" if b.align == "end" else "l"
        paras = []
        for li, ln in enumerate(b.lines):
            la = "dist" if b.align == "justify" and li < len(b.lines) - 1 else algn
            runs = []
            for s in ln.spans:
                sz = max(100, min(400000, int(round(s.size * scale * 100))))
                fam = _x(s.font or "Arial")
                attrs = f'lang="{"ar-SA" if _has_ar(s.text) else "en-US"}" sz="{sz}"'
                if s.bold:
                    attrs += ' b="1"'
                if s.italic:
                    attrs += ' i="1"'
                runs.append(f'<a:r><a:rPr {attrs} dirty="0"><a:solidFill><a:srgbClr val="{s.color or "000000"}"/>'
                            f'</a:solidFill><a:latin typeface="{fam}"/><a:cs typeface="{fam}"/></a:rPr>'
                            f'<a:t>{_x(s.text)}</a:t></a:r>')
            rtl_attr = ' rtl="1"' if b.rtl else ""
            paras.append(f'<a:p><a:pPr algn="{la}"{rtl_attr}><a:lnSpc><a:spcPts val="{int(pitch * scale * 100)}"/>'
                         '</a:lnSpc><a:spcBef><a:spcPts val="0"/></a:spcBef><a:spcAft><a:spcPts val="0"/></a:spcAft></a:pPr>'
                         + "".join(runs) + "</a:p>")
        shapes.append(
            f'<p:sp><p:nvSpPr><p:cNvPr id="{sid}" name="Text {sid}"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr>'
            f'<p:spPr><a:xfrm><a:off x="{e(ox + fx * scale)}" y="{e(oy + y0 * scale)}"/>'
            f'<a:ext cx="{e(fw * scale)}" cy="{e(max(1, y1 - y0) * scale)}"/></a:xfrm>'
            '<a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/></p:spPr>'
            '<p:txBody><a:bodyPr wrap="none" lIns="0" tIns="0" rIns="0" bIns="0" rtlCol="0" anchor="t"><a:noAutofit/>'
            '</a:bodyPr><a:lstStyle/>' + "".join(paras) + '</p:txBody></p:sp>')
        sid += 1
    return ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
            f'<p:sld {_P_NS}><p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/>'
            '</p:nvGrpSpPr><p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/>'
            '<a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>' + "".join(shapes) +
            '</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>')


def write_pptx(path: str, pages: list[PageModel]):
    """Write slides (one per page) into a copy of the bundled empty template."""
    if not pages:
        raise RuntimeError("empty document")
    tpl = resource("assets", "templates", "blank.pptx")
    sw, sh = pages[0].width, pages[0].height
    # PowerPoint allows 1..56 inch slides
    k = 1.0
    if max(sw, sh) > 4032:
        k = 4032 / max(sw, sh)
    if min(sw, sh) * k < 72:
        k = 72 / min(sw, sh)
    sw, sh = sw * k, sh * k
    with zipfile.ZipFile(tpl) as zin, zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
        names = zin.namelist()
        ct = zin.read("[Content_Types].xml").decode("utf-8")
        pres = zin.read("ppt/presentation.xml").decode("utf-8")
        prels = zin.read("ppt/_rels/presentation.xml.rels").decode("utf-8")
        for n in names:
            if n in ("[Content_Types].xml", "ppt/presentation.xml", "ppt/_rels/presentation.xml.rels"):
                continue
            z.writestr(n, zin.read(n))
        overrides = []
        ids = []
        rels = []
        for i, pm in enumerate(pages, 1):
            scale = min(sw / pm.width, sh / pm.height)
            ox, oy = (sw - pm.width * scale) / 2, (sh - pm.height * scale) / 2
            has_bg = pm.background is not None
            z.writestr(f"ppt/slides/slide{i}.xml", _slide_xml(pm, scale, ox, oy, has_bg))
            srels = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                     '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                     '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" '
                     'Target="../slideLayouts/slideLayout7.xml"/>')
            if has_bg:
                ext = "jpeg" if pm.bg_ext == "jpeg" else "png"
                z.writestr(f"ppt/media/page{i}.{ext}", pm.background)
                srels += ('<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" '
                          f'Target="../media/page{i}.{ext}"/>')
            z.writestr(f"ppt/slides/_rels/slide{i}.xml.rels", srels + "</Relationships>")
            overrides.append(f'<Override PartName="/ppt/slides/slide{i}.xml" '
                             'ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>')
            ids.append(f'<p:sldId id="{255 + i}" r:id="rIdS{i}"/>')
            rels.append(f'<Relationship Id="rIdS{i}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" '
                        f'Target="slides/slide{i}.xml"/>')
        if 'Extension="png"' not in ct:
            ct = ct.replace('<Default Extension="xml"', '<Default Extension="png" ContentType="image/png"/><Default Extension="xml"')
        ct = ct.replace("</Types>", "".join(overrides) + "</Types>")
        pres = re.sub(r'<p:sldSz [^>]*/>', f'<p:sldSz cx="{_emu(sw)}" cy="{_emu(sh)}"/>', pres)
        pres = pres.replace("</p:sldMasterIdLst>", "</p:sldMasterIdLst><p:sldIdLst>" + "".join(ids) + "</p:sldIdLst>", 1)
        prels = prels.replace("</Relationships>", "".join(rels) + "</Relationships>")
        z.writestr("[Content_Types].xml", ct)
        z.writestr("ppt/presentation.xml", pres)
        z.writestr("ppt/_rels/presentation.xml.rels", prels)


def pdf_to_pptx(src: str, dst: str, progress=None, ocr_lines=None, dpi: int = 200) -> int:
    pages = list(page_models(src, dpi, ocr_lines, progress))
    write_pptx(dst, pages)
    return len(pages)
