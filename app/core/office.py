"""Word / Excel <-> PDF without extra libraries.

* Word/Excel -> PDF: uses Microsoft Office when it is installed (exact layout), otherwise a
  built-in converter (text, styles, tables, images, right-to-left) that renders with MuPDF.
* PDF -> Word/Excel/PowerPoint: see convert.py / xlsx_exact.py (exact look); below is the
  "flowing text" Word writer. Built-in writer of .docx / .xlsx files (text with sizes/bold/colours,
  images and tables; scanned pages are inserted as pictures, with OCR text when available).
Old binary .doc / .xls files need Microsoft Office.
"""
from __future__ import annotations

import html
import os
import re
import shutil
import sys
import tempfile
import unicodedata
import zipfile
from xml.etree import ElementTree as ET

import pymupdf as fitz

from .paths import find_arabic_font

WORD_EXTS = {".docx", ".doc", ".docm", ".rtf", ".odt"}
EXCEL_EXTS = {".xlsx", ".xls", ".xlsm", ".csv", ".ods"}
POWERPOINT_EXTS = {".pptx", ".ppt", ".pptm", ".ppsx", ".pps", ".odp"}
OFFICE_EXTS = WORD_EXTS | EXCEL_EXTS | POWERPOINT_EXTS

W = "{http://schemas.openxmlformats.org/wordprocessingml/2006/main}"
A = "{http://schemas.openxmlformats.org/drawingml/2006/main}"
R = "{http://schemas.openxmlformats.org/officeDocument/2006/relationships}"
S = "{http://schemas.openxmlformats.org/spreadsheetml/2006/main}"
PR = "{http://schemas.openxmlformats.org/package/2006/relationships}"
_AR = re.compile("[؀-ۿݐ-ݿﭐ-﷿ﹰ-﻿]")


def is_office(path: str) -> bool:
    return os.path.splitext(path)[1].lower() in OFFICE_EXTS


def _has_ar(t: str) -> bool:
    return bool(_AR.search(t or ""))


# ============================================================== Office -> PDF
def _com_export(src: str, dst: str) -> bool:
    """Convert with Microsoft Word / Excel (Windows only). False if Office is not available."""
    if sys.platform != "win32":
        return False
    try:
        import pythoncom
        import win32com.client
    except ImportError:
        return False
    ext = os.path.splitext(src)[1].lower()
    pythoncom.CoInitialize()
    app = None
    try:
        if ext in WORD_EXTS:
            app = win32com.client.DispatchEx("Word.Application")
            app.Visible = False
            app.DisplayAlerts = 0
            doc = app.Documents.Open(os.path.abspath(src), False, True)  # ConfirmConversions, ReadOnly
            doc.ExportAsFixedFormat(os.path.abspath(dst), 17)  # wdExportFormatPDF
            doc.Close(0)
        elif ext in POWERPOINT_EXTS:
            app = win32com.client.DispatchEx("PowerPoint.Application")
            pres = app.Presentations.Open(os.path.abspath(src), True, False, False)  # ReadOnly, Untitled, WithWindow
            pres.SaveAs(os.path.abspath(dst), 32)  # ppSaveAsPDF
            pres.Close()
        else:
            app = win32com.client.DispatchEx("Excel.Application")
            app.Visible = False
            app.DisplayAlerts = False
            wb = app.Workbooks.Open(os.path.abspath(src), 0, True)
            wb.ExportAsFixedFormat(0, os.path.abspath(dst))  # xlTypePDF
            wb.Close(False)
        return os.path.isfile(dst) and os.path.getsize(dst) > 0
    except Exception:
        return False
    finally:
        try:
            if app is not None:
                app.Quit()
        except Exception:
            pass
        pythoncom.CoUninitialize()


def _css(font_file: str | None) -> str:
    face = ""
    fam = "sans-serif"
    if font_file:
        face = "@font-face {font-family: docfont; src: url(%s);}" % os.path.basename(font_file)
        fam = "docfont, sans-serif"
    return face + """
    body {font-family: %s; font-size: 11pt; line-height: 1.35;}
    p {margin: 0 0 6pt 0;}
    h1 {font-size: 18pt; margin: 8pt 0 6pt 0;} h2 {font-size: 15pt; margin: 8pt 0 5pt 0;}
    h3 {font-size: 13pt; margin: 6pt 0 4pt 0;}
    table {border-collapse: collapse; margin: 4pt 0 8pt 0;}
    td, th {border: 0.6pt solid #888; padding: 2pt 4pt; font-size: 9.5pt; vertical-align: top;}
    th {background: #eee; font-weight: bold;}
    """ % fam


def _doc_font() -> str | None:
    """Bundled Markazi Text (Arabic + Latin, text stays copyable), else a system Arabic font."""
    try:
        from .fonts import CLAUDE_FONT, font_file
        f = font_file(CLAUDE_FONT)
        if f and os.path.isfile(f):
            return f
    except Exception:
        pass
    return find_arabic_font()


def _render_html(body: str, dst: str, images_dir: str, landscape=False):
    font = _doc_font()
    tmp = tempfile.mkdtemp(prefix="bsm_doc_")
    try:
        if font and os.path.isfile(font):
            shutil.copy(font, os.path.join(tmp, os.path.basename(font)))
        if images_dir and os.path.isdir(images_dir):
            for f in os.listdir(images_dir):
                shutil.copy(os.path.join(images_dir, f), os.path.join(tmp, f))
        story = fitz.Story(html="<body>%s</body>" % body, user_css=_css(font), archive=fitz.Archive(tmp))
        mediabox = fitz.paper_rect("a4-l" if landscape else "a4")
        where = mediabox + (40, 40, -40, -40)
        writer = fitz.DocumentWriter(dst)
        more = 1
        pages = 0
        while more and pages < 2000:
            dev = writer.begin_page(mediabox)
            more, _ = story.place(where)
            story.draw(dev)
            writer.end_page()
            pages += 1
        writer.close()
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def _docx_html(path: str, img_dir: str) -> str:
    z = zipfile.ZipFile(path)
    rels = {}
    try:
        for r in ET.fromstring(z.read("word/_rels/document.xml.rels")):
            rels[r.get("Id")] = r.get("Target")
    except KeyError:
        pass
    root = ET.fromstring(z.read("word/document.xml"))
    body = root.find(W + "body")
    out = []
    counter = [0]

    def image(rid, cx=None):
        target = rels.get(rid)
        if not target:
            return ""
        name = "word/" + target.lstrip("/") if not target.startswith("word/") else target
        name = name.replace("word//", "word/").replace("word/../", "")
        try:
            data = z.read(name)
        except KeyError:
            return ""
        counter[0] += 1
        ext = os.path.splitext(name)[1].lower() or ".png"
        if ext in (".emf", ".wmf"):
            return ""
        fn = f"img{counter[0]}{ext}"
        with open(os.path.join(img_dir, fn), "wb") as f:
            f.write(data)
        width = min(480, int(cx / 12700)) if cx else 400
        return f'<img src="{fn}" style="width:{width}pt"/>'

    def runs(p):
        parts = []
        for el in p.iter():
            if el.tag == W + "r":
                rpr = el.find(W + "rPr")
                style = []
                bold = italic = under = False
                if rpr is not None:
                    def on(tag, off=("0", "false")):
                        e = rpr.find(W + tag)
                        return e is not None and e.get(W + "val") not in off
                    bold, italic, under = on("b"), on("i"), on("u", ("none", "0", "false"))
                    sz = rpr.find(W + "sz")
                    if sz is None:
                        sz = rpr.find(W + "szCs")
                    if sz is not None and sz.get(W + "val", "").isdigit():
                        style.append(f"font-size:{int(sz.get(W + 'val')) / 2}pt")
                    col = rpr.find(W + "color")
                    if col is not None and re.fullmatch(r"[0-9A-Fa-f]{6}", col.get(W + "val", "")):
                        style.append(f"color:#{col.get(W + 'val')}")
                    hl = rpr.find(W + "highlight")
                    if hl is not None and hl.get(W + "val") not in (None, "none"):
                        style.append(f"background-color:{hl.get(W + 'val')}")
                text = []
                for c in el:
                    if c.tag == W + "t":
                        text.append(html.escape(c.text or ""))
                    elif c.tag == W + "tab":
                        text.append("&#160;&#160;&#160;&#160;")
                    elif c.tag in (W + "br", W + "cr"):
                        text.append("<br/>")
                    elif c.tag == W + "drawing":
                        blip = c.find(".//" + A + "blip")
                        ext = c.find(".//{http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing}extent")
                        if blip is not None:
                            text.append(image(blip.get(R + "embed"), int(ext.get("cx")) if ext is not None else None))
                t = "".join(text)
                if not t:
                    continue
                if bold:
                    t = f"<b>{t}</b>"
                if italic:
                    t = f"<i>{t}</i>"
                if under:
                    t = f"<u>{t}</u>"
                parts.append(f'<span style="{";".join(style)}">{t}</span>' if style else t)
        return "".join(parts)

    def para(p):
        ppr = p.find(W + "pPr")
        tag = "p"
        align = None
        rtl = False
        if ppr is not None:
            st = ppr.find(W + "pStyle")
            sv = (st.get(W + "val") or "").lower() if st is not None else ""
            m = re.search(r"heading\s*([1-3])|^title$", sv)
            if m:
                tag = f"h{m.group(1) or 1}"
            jc = ppr.find(W + "jc")
            if jc is not None:
                align = {"center": "center", "right": "right", "end": "right", "both": "justify",
                         "left": "left", "start": "left"}.get(jc.get(W + "val"))
            rtl = ppr.find(W + "bidi") is not None
        content = runs(p)
        plain = re.sub("<[^>]+>", "", content)
        rtl = rtl or _has_ar(plain)
        if rtl:
            # MuPDF: dir=rtl gives the right order and right alignment; it mirrors left/right values
            attrs = ' dir="rtl"'
            style = f' style="text-align:{align}"' if align in ("center", "justify") else ""
        else:
            attrs = ""
            style = f' style="text-align:{align}"' if align else ""
        return f"<{tag}{attrs}{style}>{content or '&#160;'}</{tag}>"

    def table(t):
        rows = []
        for tr in t.findall(W + "tr"):
            cells = []
            for tc in tr.findall(W + "tc"):
                span = tc.find(W + "tcPr/" + W + "gridSpan")
                cs = f' colspan="{span.get(W + "val")}"' if span is not None else ""
                inner = "".join(para(p) for p in tc.findall(W + "p"))
                cells.append(f"<td{cs}>{inner}</td>")
            rows.append(cells)
        txt = "".join(t.itertext())
        rtl_table = _has_ar(txt) and (t.find(W + "tblPr/" + W + "bidiVisual") is not None or _has_ar(txt[:200]))
        if rtl_table:  # right-to-left table: first column on the right
            rows = [r[::-1] for r in rows]
        style = ' style="width:100%"' if rtl_table else ""
        return f"<table{style}>" + "".join("<tr>" + "".join(r) + "</tr>" for r in rows) + "</table>"

    for el in body:
        if el.tag == W + "p":
            out.append(para(el))
        elif el.tag == W + "tbl":
            out.append(table(el))
    return "\n".join(out)


def _col_index(ref: str) -> int:
    n = 0
    for ch in re.match(r"[A-Z]+", ref).group(0):
        n = n * 26 + ord(ch) - 64
    return n - 1


def read_xlsx(path: str) -> list[tuple[str, list[list[str]]]]:
    """[(sheet name, rows)] with cell values as text."""
    z = zipfile.ZipFile(path)
    shared = []
    if "xl/sharedStrings.xml" in z.namelist():
        for si in ET.fromstring(z.read("xl/sharedStrings.xml")).findall(S + "si"):
            shared.append("".join(t.text or "" for t in si.iter(S + "t")))
    wb = ET.fromstring(z.read("xl/workbook.xml"))
    rels = {r.get("Id"): r.get("Target") for r in ET.fromstring(z.read("xl/_rels/workbook.xml.rels"))}
    sheets = []
    for sh in wb.find(S + "sheets"):
        target = rels.get(sh.get(R + "id"), "")
        name = target.lstrip("/")
        name = name if name.startswith("xl/") else "xl/" + name
        try:
            root = ET.fromstring(z.read(name))
        except KeyError:
            continue
        rows = []
        for row in root.iter(S + "row"):
            vals = {}
            for c in row.findall(S + "c"):
                t = c.get("t")
                v = c.find(S + "v")
                if t == "s" and v is not None:
                    val = shared[int(v.text)] if v.text and v.text.isdigit() and int(v.text) < len(shared) else ""
                elif t == "inlineStr":
                    val = "".join(x.text or "" for x in c.iter(S + "t"))
                elif t == "b" and v is not None:
                    val = "TRUE" if v.text == "1" else "FALSE"
                else:
                    val = v.text if v is not None and v.text else ""
                    try:
                        f = float(val)
                        val = str(int(f)) if f.is_integer() and abs(f) < 1e15 else f"{f:.6g}"
                    except ValueError:
                        pass
                vals[_col_index(c.get("r", "A1"))] = val
            if vals:
                r = [""] * (max(vals) + 1)
                for k, v in vals.items():
                    r[k] = v
                rows.append(r)
        sheets.append((sh.get("name"), rows))
    return sheets


def _xlsx_html(path: str) -> tuple[str, bool]:
    parts = []
    wide = False
    if path.lower().endswith(".csv"):
        import csv
        with open(path, encoding="utf-8-sig", errors="replace", newline="") as f:
            sheets = [(os.path.basename(path), [r for r in csv.reader(f)])]
    else:
        sheets = read_xlsx(path)
    for name, rows in sheets:
        if not rows:
            continue
        # drop empty trailing columns
        ncols = max(len(r) for r in rows)
        while ncols and all((len(r) < ncols or not r[ncols - 1]) for r in rows):
            ncols -= 1
        wide = wide or ncols > 6
        txt = " ".join(" ".join(r) for r in rows)
        rtl = _has_ar(txt)
        parts.append("<h2>" + html.escape(name) + "</h2>" if not rtl
                     else '<h2 dir="rtl">' + html.escape(name) + "</h2>")
        trs = []
        for r in rows:
            cells = [f"<td>{html.escape(r[i]) if i < len(r) else ''}</td>" for i in range(ncols)]
            if rtl:
                cells = cells[::-1]
            trs.append("<tr>" + "".join(cells) + "</tr>")
        tstyle = ' style="width:100%"' if rtl and ncols > 2 else ""
        parts.append(f"<table{tstyle}>" + "".join(trs) + "</table>")
    return "\n".join(parts) or "<p>(empty)</p>", wide


def office_to_pdf(src: str, dst: str, prefer_office: bool = True) -> str:
    """Convert a Word/Excel file to PDF. Returns "office" or "builtin"."""
    ext = os.path.splitext(src)[1].lower()
    if prefer_office and _com_export(src, dst):
        return "office"
    img_dir = tempfile.mkdtemp(prefix="bsm_img_")
    try:
        if ext in (".docx", ".docm"):
            _render_html(_docx_html(src, img_dir), dst, img_dir)
        elif ext in (".xlsx", ".xlsm", ".csv"):
            body, wide = _xlsx_html(src)
            _render_html(body, dst, "", landscape=wide)
        elif ext in (".pptx", ".pptm", ".ppsx"):
            from .pptx_read import pptx_to_pdf
            pptx_to_pdf(src, dst, _doc_font())
        else:
            from .i18n import tr
            raise RuntimeError(tr("هذا النوع من الملفات (الصيغ القديمة doc وxls وppt) يحتاج إلى Microsoft Office مثبتاً. "
                                  "احفظه بصيغة docx أو xlsx أو pptx ثم افتحه."))
    finally:
        shutil.rmtree(img_dir, ignore_errors=True)
    return "builtin"


# ============================================================== PDF -> Word
def _clean(t: str) -> str:
    return unicodedata.normalize("NFKC", t).replace("\xa0", " ")


_LTR_RUN = re.compile(r"[A-Za-z0-9\u0660-\u0669][A-Za-z0-9\u0660-\u0669.,:%/\-+_@#()]*[A-Za-z0-9\u0660-\u0669%)]?|[A-Za-z0-9]")


def visual_to_logical(t: str) -> str:
    """Table cells come out in visual (left-to-right) order; put Arabic back in reading order."""
    if not _has_ar(t):
        return t
    out = []
    for line in t.split("\n"):
        rev = line[::-1]
        rev = _LTR_RUN.sub(lambda m: m.group(0)[::-1], rev)
        rev = rev.translate(str.maketrans("()[]{}<>", ")(][}{><"))
        out.append(rev)
    return "\n".join(out)


def _x(t: str) -> str:
    t = "".join(ch for ch in t if ch in "\t\n\r" or ord(ch) >= 32)
    return html.escape(t, quote=False)


# an empty cell paragraph that doesn't make the row taller than the PDF's row
_EMPTY_P = ('<w:p><w:pPr><w:spacing w:before="0" w:after="0" w:line="240" w:lineRule="auto"/>'
            '<w:rPr><w:sz w:val="2"/><w:szCs w:val="2"/></w:rPr></w:pPr></w:p>')


class _Docx:
    def __init__(self):
        self.page = (11906, 16838)  # page size in twips (A4 portrait unless the PDF says otherwise)
        self.body = []
        self.media = []  # (name, bytes)

    def para(self, runs, rtl=False, align=None, size=None, page_break_before=False):
        ppr = []
        if page_break_before:
            ppr.append("<w:pageBreakBefore/>")
        if rtl:
            ppr.append("<w:bidi/>")
        if align:
            ppr.append(f'<w:jc w:val="{align}"/>')
        xml_runs = []
        for text, sz, bold, color in runs:
            rp = []
            if bold:
                rp.append("<w:b/><w:bCs/>")
            if color and color != "000000":
                rp.append(f'<w:color w:val="{color}"/>')
            if sz:
                hs = max(8, int(round(sz * 2)))
                rp.append(f'<w:sz w:val="{hs}"/><w:szCs w:val="{hs}"/>')
            if rtl:
                rp.append("<w:rtl/>")
            xml_runs.append(f'<w:r><w:rPr>{"".join(rp)}</w:rPr><w:t xml:space="preserve">{_x(text)}</w:t></w:r>')
        self.body.append(f'<w:p><w:pPr>{"".join(ppr)}</w:pPr>{"".join(xml_runs)}</w:p>')

    def image(self, data: bytes, ext: str, width_pt: float, height_pt: float, page_break_before=False):
        n = len(self.media) + 1
        name = f"image{n}.{ext}"
        self.media.append((name, data))
        maxw = self.page[0] / 20.0 - 124.7  # page text width (2.2 cm margins)
        if width_pt > maxw:
            height_pt *= maxw / width_pt
            width_pt = maxw
        cx, cy = int(width_pt * 12700), int(height_pt * 12700)
        rid = f"rIdImg{n}"
        pb = "<w:pageBreakBefore/>" if page_break_before else ""
        self.body.append(
            f'<w:p><w:pPr>{pb}<w:jc w:val="center"/></w:pPr><w:r><w:drawing>'
            f'<wp:inline distT="0" distB="0" distL="0" distR="0"><wp:extent cx="{cx}" cy="{cy}"/>'
            f'<wp:docPr id="{n}" name="Picture {n}"/>'
            '<a:graphic xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">'
            '<a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture">'
            '<pic:pic xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture">'
            f'<pic:nvPicPr><pic:cNvPr id="{n}" name="{name}"/><pic:cNvPicPr/></pic:nvPicPr>'
            f'<pic:blipFill><a:blip r:embed="{rid}"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>'
            f'<pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="{cx}" cy="{cy}"/></a:xfrm>'
            '<a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic>'
            '</a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>')

    def table(self, rows, rtl=False):
        ncols = max((len(r) for r in rows), default=0)
        if not ncols:
            return
        grid = "".join('<w:gridCol w:w="%d"/>' % (9000 // ncols) for _ in range(ncols))
        trs = []
        for r in rows:
            tcs = []
            for i in range(ncols):
                v = _clean(r[i] if i < len(r) and r[i] is not None else "")
                bidi = "<w:bidi/>" if _has_ar(v) else ""
                rr = "<w:rPr><w:rtl/></w:rPr>" if _has_ar(v) else ""
                tcs.append(f'<w:tc><w:tcPr><w:tcW w:w="{9000 // ncols}" w:type="dxa"/></w:tcPr>'
                           f'<w:p><w:pPr>{bidi}</w:pPr><w:r>{rr}<w:t xml:space="preserve">{_x(v)}</w:t></w:r></w:p></w:tc>')
            trs.append("<w:tr>" + "".join(tcs) + "</w:tr>")
        borders = "".join(f'<w:{b} w:val="single" w:sz="4" w:space="0" w:color="888888"/>'
                          for b in ("top", "left", "bottom", "right", "insideH", "insideV"))
        vis = "<w:bidiVisual/>" if rtl else ""
        self.body.append(f'<w:tbl><w:tblPr>{vis}<w:tblW w:w="0" w:type="auto"/><w:tblBorders>{borders}</w:tblBorders>'
                         f'</w:tblPr><w:tblGrid>{grid}</w:tblGrid>{"".join(trs)}</w:tbl>')

    def grid_table(self, g, lines, page_break_before=False):
        """A ruled table as it looks on the page: columns left-to-right as printed (so every
        viewer shows it the same), exact row heights and widths, merged cells, fills."""
        xs, ys = g.xs, g.ys
        nr, nc = len(ys) - 1, len(xs) - 1
        widths = [max(1, int(round((xs[i + 1] - xs[i]) * 20))) for i in range(nc)]
        anchor = {}
        cover = {}
        for cell in g.cells:
            r0, c0, r1, c1 = cell
            anchor[(r0, c0)] = cell
            for rr in range(r0, r1 + 1):
                for cc in range(c0, c1 + 1):
                    cover[(rr, cc)] = cell

        def cell_lines(cell):
            r0, c0, r1, c1 = cell
            x0, y0, x1, y1 = xs[c0], ys[r0], xs[c1 + 1], ys[r1 + 1]
            return sorted([l for l in lines if x0 - 1 <= (l.bbox[0] + l.bbox[2]) / 2 <= x1 + 1
                           and y0 - 1 <= (l.bbox[1] + l.bbox[3]) / 2 <= y1 + 1], key=lambda l: (l.bbox[1], l.bbox[0]))

        borders = "".join(f'<w:{b} w:val="single" w:sz="4" w:space="0" w:color="000000"/>'
                          for b in ("top", "left", "bottom", "right"))
        trs = []
        for r in range(nr):
            h = max(1, int(round((ys[r + 1] - ys[r]) * 20)))
            tcs = []
            c = 0
            while c < nc:
                cell = cover.get((r, c))
                if cell is None:
                    tcs.append(f'<w:tc><w:tcPr><w:tcW w:w="{widths[c]}" w:type="dxa"/></w:tcPr>{_EMPTY_P}</w:tc>')
                    c += 1
                    continue
                r0, c0, r1, c1 = cell
                span = c1 - c0 + 1
                w = sum(widths[c0:c1 + 1])
                gs = f'<w:gridSpan w:val="{span}"/>' if span > 1 else ""
                fill = g.fills.get((r0, c0))
                shd = f'<w:shd w:val="clear" w:color="auto" w:fill="{fill}"/>' if fill else ""
                if r0 < r:
                    tcs.append(f'<w:tc><w:tcPr><w:tcW w:w="{w}" w:type="dxa"/>{gs}<w:vMerge/>'
                               f'<w:tcBorders>{borders}</w:tcBorders>{shd}</w:tcPr>{_EMPTY_P}</w:tc>')
                else:
                    vm = '<w:vMerge w:val="restart"/>' if r1 > r0 else ""
                    paras = []
                    box = (xs[c0], ys[r0], xs[c1 + 1], ys[r1 + 1])
                    for ln in cell_lines(cell):
                        lx0, lx1 = ln.bbox[0], ln.bbox[2]
                        # Word's font may be wider than the PDF's: shrink lines that nearly fill the cell
                        # so they stay on one line instead of wrapping out of sight
                        avail = max(1.0, box[2] - box[0] - 3.0)
                        shrink = min(1.0, 0.88 * avail / max(1.0, lx1 - lx0))
                        lm, rm = lx0 - box[0], box[2] - lx1
                        jc = ""
                        if abs(lm - rm) < max(3.0, (box[2] - box[0]) * 0.12) and lm > 3:
                            jc = '<w:jc w:val="center"/>'
                        elif not ln.rtl and rm < lm:
                            jc = '<w:jc w:val="right"/>'
                        elif ln.rtl and lm < rm and lm < 4:
                            jc = '<w:jc w:val="right"/>'  # mirrored in a bidi paragraph: left
                        runs = []
                        for sp in ln.spans:
                            rp = ""
                            if sp.bold:
                                rp += "<w:b/><w:bCs/>"
                            if sp.color and sp.color != "000000":
                                rp += f'<w:color w:val="{sp.color}"/>'
                            hs = max(2, int(round(sp.size * 2 * shrink)))
                            rp += f'<w:sz w:val="{hs}"/><w:szCs w:val="{hs}"/>'
                            if _has_ar(sp.text):
                                rp += "<w:rtl/>"
                            runs.append(f'<w:r><w:rPr>{rp}</w:rPr><w:t xml:space="preserve">{_x(sp.text)}</w:t></w:r>')
                        paras.append(f'<w:p><w:pPr>{"<w:bidi/>" if ln.rtl else ""}'
                                     f'<w:spacing w:before="0" w:after="0" w:line="240" w:lineRule="auto"/>{jc}</w:pPr>'
                                     + "".join(runs) + "</w:p>")
                    tcs.append(f'<w:tc><w:tcPr><w:tcW w:w="{w}" w:type="dxa"/>{gs}{vm}<w:tcBorders>{borders}</w:tcBorders>'
                               f'{shd}<w:tcMar><w:top w:w="0" w:type="dxa"/><w:left w:w="30" w:type="dxa"/>'
                               f'<w:bottom w:w="0" w:type="dxa"/><w:right w:w="30" w:type="dxa"/></w:tcMar>'
                               f'<w:vAlign w:val="center"/></w:tcPr>{"".join(paras) or _EMPTY_P}</w:tc>')
                c = c1 + 1
            trs.append(f'<w:tr><w:trPr><w:trHeight w:val="{h}" w:hRule="atLeast"/><w:cantSplit/></w:trPr>{"".join(tcs)}</w:tr>')
        if page_break_before:
            self.body.append('<w:p><w:pPr><w:pageBreakBefore/></w:pPr></w:p>')
        total = sum(widths)
        ind = int(round((xs[0] - 62.35) * 20))
        grid = "".join(f'<w:gridCol w:w="{w}"/>' for w in widths)
        self.body.append(f'<w:tbl><w:tblPr><w:tblW w:w="{total}" w:type="dxa"/><w:tblInd w:w="{ind}" w:type="dxa"/>'
                         '<w:tblLayout w:type="fixed"/><w:tblCellMar><w:left w:w="30" w:type="dxa"/><w:right w:w="30" w:type="dxa"/>'
                         f'</w:tblCellMar></w:tblPr><w:tblGrid>{grid}</w:tblGrid>{"".join(trs)}</w:tbl>')
        self.body.append('<w:p><w:pPr><w:spacing w:before="0" w:after="0"/></w:pPr></w:p>')

    def save(self, path: str):
        doc = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
               '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" '
               'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" '
               'xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" '
               'xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" '
               'xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"><w:body>'
               + "".join(self.body) +
               '<w:p/><w:sectPr><w:pgSz w:w="%d" w:h="%d"%s/>' % (self.page[0], self.page[1],
                                                                   ' w:orient="landscape"' if self.page[0] > self.page[1] else "") +
               '<w:pgMar w:top="1134" w:right="1247" w:bottom="1134" w:left="1247" w:header="708" w:footer="708" w:gutter="0"/>'
               '</w:sectPr></w:body></w:document>')
        exts = sorted({n.rsplit(".", 1)[1] for n, _ in self.media})
        ct = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
              '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
              '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
              '<Default Extension="xml" ContentType="application/xml"/>'
              + "".join(f'<Default Extension="{e}" ContentType="image/{"jpeg" if e in ("jpg", "jpeg") else e}"/>' for e in exts) +
              '<Override PartName="/word/document.xml" '
              'ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>'
              '<Override PartName="/word/styles.xml" '
              'ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>'
              '</Types>')
        rels = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" '
                'Target="word/document.xml"/></Relationships>')
        drels = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                 '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                 '<Relationship Id="rIdStyles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>'
                 + "".join(f'<Relationship Id="rIdImg{i + 1}" '
                           'Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" '
                           f'Target="media/{n}"/>' for i, (n, _) in enumerate(self.media)) +
                 '</Relationships>')
        styles = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                  '<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">'
                  '<w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:cs="Arial"/>'
                  '<w:sz w:val="22"/><w:szCs w:val="22"/></w:rPr></w:rPrDefault>'
                  '<w:pPrDefault><w:pPr><w:spacing w:after="80" w:line="276" w:lineRule="auto"/></w:pPr></w:pPrDefault>'
                  '</w:docDefaults></w:styles>')
        with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
            z.writestr("[Content_Types].xml", ct)
            z.writestr("_rels/.rels", rels)
            z.writestr("word/document.xml", doc)
            z.writestr("word/_rels/document.xml.rels", drels)
            z.writestr("word/styles.xml", styles)
            for n, data in self.media:
                z.writestr("word/media/" + n, data)


def _page_image(page, dpi=150) -> tuple[bytes, float, float]:
    pix = page.get_pixmap(dpi=dpi, alpha=False)
    return pix.tobytes("jpeg", jpg_quality=85), page.rect.width, page.rect.height


def word_available() -> bool:
    """True when Microsoft Word is installed (it can open PDFs and save them as .docx)."""
    if sys.platform != "win32":
        return False
    try:
        import winreg
        winreg.CloseKey(winreg.OpenKey(winreg.HKEY_CLASSES_ROOT, r"Word.Application\CLSID"))
        return True
    except Exception:
        return False


def word_pdf_to_docx(src: str, dst: str) -> bool:
    """Let Microsoft Word convert the PDF (its own 'PDF reflow'). False if Word is not available."""
    if sys.platform != "win32":
        return False
    try:
        import pythoncom
        import win32com.client
    except ImportError:
        return False
    pythoncom.CoInitialize()
    app = None
    try:
        app = win32com.client.DispatchEx("Word.Application")
        app.Visible = False
        app.DisplayAlerts = 0
        doc = app.Documents.Open(os.path.abspath(src), False, True, False)  # ConfirmConversions, ReadOnly, AddToRecent
        doc.SaveAs2(os.path.abspath(dst), 16)  # wdFormatDocumentDefault
        doc.Close(0)
        return os.path.isfile(dst) and os.path.getsize(dst) > 0
    except Exception:
        return False
    finally:
        try:
            if app is not None:
                app.Quit()
        except Exception:
            pass
        pythoncom.CoUninitialize()


def _ocr_lines_func():
    try:
        from . import ocr
        return ocr.recognize_lines if ocr.available() else None
    except Exception:
        return None


def convert_pdf_to(src: str, dst: str, kind: str, mode: str = "exact", progress=None, ocr_func=None) -> str:
    """kind: docx | xlsx | pptx. mode (Word only): exact | flow | word. Returns the mode used."""
    lines = _ocr_lines_func()
    if kind == "pptx":
        from .convert import pdf_to_pptx
        pdf_to_pptx(src, dst, progress=progress, ocr_lines=lines)
        return "exact"
    if kind == "xlsx":
        pdf_to_xlsx(src, dst, progress=progress, ocr_lines=lines)
        return "exact"
    if mode == "word":
        if word_pdf_to_docx(src, dst):
            return "word"
        mode = "exact"
    if mode == "exact":
        from .convert import pdf_to_docx_exact
        pdf_to_docx_exact(src, dst, progress=progress, ocr_lines=lines)
        return "exact"
    pdf_to_docx(src, dst, progress=progress, ocr_func=ocr_func)
    return "flow"


def pdf_to_docx(src: str, dst: str, progress=None, ocr_func=None) -> int:
    """Write the PDF's text (with sizes, bold, colours), images and tables into a .docx.
    Pages without text (scans) are inserted as pictures, plus OCR text when ocr_func is given."""
    doc = fitz.open(src)
    out = _Docx()
    if len(doc):
        out.page = (int(round(doc[0].rect.width * 20)), int(round(doc[0].rect.height * 20)))
    for pno, page in enumerate(doc):
        first = True
        tables = []
        try:
            tables = [t for t in page.find_tables().tables if t.row_count >= 2 and t.col_count >= 2]
        except Exception:
            tables = []
        from .convert import _blocks_from_dict
        from .xlsx_exact import _fills, _grid_from_table, refine_grid
        page_blocks = _blocks_from_dict(page)
        page_lines = [ln for blk in page_blocks for ln in blk.lines]
        grids = []
        for t in tables:
            g = _grid_from_table(t)
            if g:
                _fills(page, g)
                grids.append(refine_grid(g, page_lines))
        t_rects = [fitz.Rect(g.bbox) for g in grids]
        items = []  # (y, kind, payload)
        for g in grids:
            items.append((g.bbox[1], "table", g))
        d = page.get_text("dict", sort=True)
        text_found = False
        for b in d["blocks"]:  # pictures
            if b.get("type") != 1:
                continue
            r = fitz.Rect(b["bbox"])
            if any(r.intersects(tr) and (r & tr).get_area() > 0.5 * max(1, r.get_area()) for tr in t_rects):
                continue
            items.append((b["bbox"][1], "block", b))
        for blk in page_blocks:  # text in reading order, whatever order the PDF stored it
            r = fitz.Rect(blk.bbox)
            if any(r.intersects(tr) and (r & tr).get_area() > 0.5 * max(1, r.get_area()) for tr in t_rects):
                continue
            items.append((blk.bbox[1], "text", blk))
            text_found = True
        if not text_found and not tables:
            data, w, h = _page_image(page)
            out.image(data, "jpeg", w, h, page_break_before=pno > 0)
            if ocr_func:
                txt = ocr_func(page)
                for line in (txt or "").splitlines():
                    if line.strip():
                        out.para([(line, 11, False, None)], rtl=_has_ar(line))
            if progress:
                progress(pno + 1, len(doc))
            continue
        items.sort(key=lambda x: x[0])
        for _, kind, payload in items:
            pb = first and pno > 0
            if kind == "table":
                out.grid_table(payload, page_lines, page_break_before=pb)
            elif kind == "block" and payload.get("type") == 1:
                img = payload.get("image")
                if img:
                    ext = payload.get("ext", "png").lower()
                    if ext not in ("png", "jpeg", "jpg", "gif", "bmp"):
                        try:
                            img = fitz.Pixmap(img).tobytes("png")
                            ext = "png"
                        except Exception:
                            continue
                    bw, bh = payload["bbox"][2] - payload["bbox"][0], payload["bbox"][3] - payload["bbox"][1]
                    if bw > 4 and bh > 4:
                        out.image(img, "jpeg" if ext == "jpg" else ext, bw, bh, page_break_before=pb)
                    else:
                        continue
            elif kind == "text":
                runs = []
                for li, ln in enumerate(payload.lines):
                    for sp in ln.spans:
                        runs.append((sp.text, sp.size, sp.bold, sp.color))
                    if li < len(payload.lines) - 1 and runs and not runs[-1][0].endswith(" "):
                        last = runs[-1]
                        runs[-1] = (last[0] + " ", last[1], last[2], last[3])
                if not runs:
                    continue
                align = "center" if payload.align == "center" else ("both" if payload.align == "justify" else None)
                if align is None and payload.align == "end" and not payload.rtl:
                    align = "right"
                out.para(runs, rtl=payload.rtl, align=align, page_break_before=pb)
            else:
                runs = []
                for li, ln in enumerate(payload["lines"]):
                    for s in ln["spans"]:
                        t = _clean(s["text"])
                        if not t:
                            continue
                        color = "%06X" % s.get("color", 0)
                        runs.append((t, s["size"], bool(s["flags"] & 16) or "Bold" in s.get("font", ""), color))
                    if li < len(payload["lines"]) - 1 and runs and not runs[-1][0].endswith(" "):
                        last = runs[-1]
                        runs[-1] = (last[0] + " ", last[1], last[2], last[3])
                if not runs or not "".join(r[0] for r in runs).strip():
                    continue
                text = "".join(r[0] for r in runs)
                rtl = _has_ar(text)
                bx0, bx1 = payload["bbox"][0], payload["bbox"][2]
                pw = page.rect.width
                center = abs((bx0 + bx1) / 2 - pw / 2) < pw * 0.08 and (bx1 - bx0) < pw * 0.7
                align = "center" if center else None  # right-to-left paragraphs start on the right
                out.para(runs, rtl=rtl, align=align, page_break_before=pb)
            first = False
        if progress:
            progress(pno + 1, len(doc))
    out.save(dst)
    n = len(doc)
    doc.close()
    return n


# ============================================================== PDF -> Excel
def _cell_xml(ref: str, value) -> str:
    if value is None or value == "":
        return ""
    v = str(value).strip()
    num = v.replace(",", "")
    if re.fullmatch(r"-?\d+(\.\d+)?", num) and len(num) < 16 and not (len(num) > 1 and num.startswith("0") and "." not in num):
        return f'<c r="{ref}"><v>{num}</v></c>'
    return f'<c r="{ref}" t="inlineStr"><is><t xml:space="preserve">{_x(v)}</t></is></c>'


def _col_name(i: int) -> str:
    s = ""
    i += 1
    while i:
        i, r = divmod(i - 1, 26)
        s = chr(65 + r) + s
    return s


def write_xlsx(path: str, sheets: list[tuple[str, list[list]]]):
    used = set()
    clean_sheets = []
    for name, rows in sheets:
        n = re.sub(r"[\[\]:*?/\\]", " ", name)[:31] or "Sheet"
        base, k = n, 2
        while n.lower() in used:
            n = f"{base[:28]} {k}"
            k += 1
        used.add(n.lower())
        clean_sheets.append((n, rows))
    if not clean_sheets:
        clean_sheets = [("Sheet1", [])]
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("[Content_Types].xml",
                   '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                   '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
                   '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
                   '<Default Extension="xml" ContentType="application/xml"/>'
                   '<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>'
                   '<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>'
                   + "".join(f'<Override PartName="/xl/worksheets/sheet{i + 1}.xml" '
                             'ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>'
                             for i in range(len(clean_sheets))) + '</Types>')
        z.writestr("_rels/.rels",
                   '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                   '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                   '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>'
                   '</Relationships>')
        z.writestr("xl/workbook.xml",
                   '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                   '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" '
                   'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>'
                   + "".join(f'<sheet name="{html.escape(n)}" sheetId="{i + 1}" r:id="rId{i + 1}"/>'
                             for i, (n, _) in enumerate(clean_sheets)) + '</sheets></workbook>')
        z.writestr("xl/_rels/workbook.xml.rels",
                   '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                   '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                   + "".join(f'<Relationship Id="rId{i + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" '
                             f'Target="worksheets/sheet{i + 1}.xml"/>' for i in range(len(clean_sheets)))
                   + f'<Relationship Id="rId{len(clean_sheets) + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>'
                   '</Relationships>')
        z.writestr("xl/styles.xml",
                   '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                   '<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
                   '<fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts>'
                   '<fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills>'
                   '<borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>'
                   '<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>'
                   '<cellXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/></cellXfs>'
                   '</styleSheet>')
        for i, (_, rows) in enumerate(clean_sheets):
            rtl = any(_has_ar(" ".join(str(c or "") for c in r)) for r in rows[:50])
            ncols = max((len(r) for r in rows), default=1)
            widths = []
            for c in range(ncols):
                m = max((len(str(r[c] or "")) for r in rows if c < len(r)), default=8)
                widths.append(min(60, max(8, m * 1.1)))
            cols = "<cols>" + "".join(f'<col min="{c + 1}" max="{c + 1}" width="{w:.1f}" customWidth="1"/>'
                                      for c, w in enumerate(widths)) + "</cols>"
            xml_rows = []
            for ri, r in enumerate(rows):
                cells = "".join(_cell_xml(f"{_col_name(ci)}{ri + 1}", v) for ci, v in enumerate(r))
                xml_rows.append(f'<row r="{ri + 1}">{cells}</row>')
            z.writestr(f"xl/worksheets/sheet{i + 1}.xml",
                       '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                       '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
                       + ('<sheetViews><sheetView workbookViewId="0" rightToLeft="1"/></sheetViews>' if rtl
                          else '<sheetViews><sheetView workbookViewId="0"/></sheetViews>')
                       + cols + "<sheetData>" + "".join(xml_rows) + "</sheetData></worksheet>")


def _lines_to_rows(page) -> list[list[str]]:
    """No ruled table: one row per text line, cells split at wide gaps (reading order for RTL)."""
    words = page.get_text("words", sort=True)
    lines: dict[tuple, list] = {}
    for w in words:
        lines.setdefault((w[5], w[6]), []).append(w)
    rows = []
    for key in sorted(lines, key=lambda k: (min(w[1] for w in lines[k]), k)):
        ws = sorted(lines[key], key=lambda w: w[0])
        txt = " ".join(w[4] for w in ws)
        rtl = _has_ar(txt)
        h = max(w[3] - w[1] for w in ws)
        cells, cur = [], [ws[0]]
        for a, b in zip(ws, ws[1:]):
            if b[0] - a[2] > h * 1.6:
                cells.append(cur)
                cur = [b]
            else:
                cur.append(b)
        cells.append(cur)
        texts = [_clean(" ".join(w[4] for w in (reversed(c) if rtl else c))) for c in cells]
        if rtl:
            texts = texts[::-1]
        rows.append(texts)
    return rows


def pdf_to_xlsx(src: str, dst: str, progress=None, ocr_lines=None) -> int:
    """One sheet per page that keeps the tables' look (merged cells, widths, borders, colours);
    scanned tables are read with OCR. Falls back to the simple table export on any error."""
    try:
        from .xlsx_exact import pdf_to_xlsx_exact
        return pdf_to_xlsx_exact(src, dst, progress=progress, ocr_lines=ocr_lines)
    except Exception:
        return pdf_to_xlsx_simple(src, dst, progress=progress)


def pdf_to_xlsx_simple(src: str, dst: str, progress=None) -> int:
    """Tables of the PDF to Excel sheets (one per table; pages without a table give their lines)."""
    doc = fitz.open(src)
    sheets = []
    for pno, page in enumerate(doc):
        found = []
        try:
            found = [t for t in page.find_tables().tables if t.row_count >= 2 and t.col_count >= 2]
        except Exception:
            pass
        if found:
            for k, t in enumerate(found):
                rows = [[visual_to_logical(_clean(c)) if c else "" for c in r] for r in t.extract()]
                sheets.append((f"P{pno + 1}" + (f"-{k + 1}" if len(found) > 1 else ""), rows))
        else:
            rows = _lines_to_rows(page)
            if rows:
                sheets.append((f"P{pno + 1}", rows))
        if progress:
            progress(pno + 1, len(doc))
    write_xlsx(dst, sheets)
    n = len(sheets)
    doc.close()
    return n
