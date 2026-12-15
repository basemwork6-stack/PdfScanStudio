"""PowerPoint (.pptx) -> PDF without PowerPoint: one PDF page per slide with the slide's
background, pictures, filled shapes, tables and text (Arabic included). Used when Microsoft
PowerPoint is not installed; PowerPoint itself gives the exact look."""
from __future__ import annotations

import html
import os
import posixpath
import shutil
import tempfile
import zipfile
from xml.etree import ElementTree as ET

import pymupdf as fitz

A = "{http://schemas.openxmlformats.org/drawingml/2006/main}"
P = "{http://schemas.openxmlformats.org/presentationml/2006/main}"
R = "{http://schemas.openxmlformats.org/officeDocument/2006/relationships}"
PR = "{http://schemas.openxmlformats.org/package/2006/relationships}"
EMU = 12700.0


def _rels(z: zipfile.ZipFile, part: str) -> dict:
    d, n = posixpath.split(part)
    rp = posixpath.join(d, "_rels", n + ".rels")
    out = {}
    try:
        root = ET.fromstring(z.read(rp))
    except KeyError:
        return out
    for r in root.iter(PR + "Relationship"):
        if r.get("TargetMode") == "External":
            continue
        out[r.get("Id")] = posixpath.normpath(posixpath.join(d, r.get("Target")))
    return out


def _rel_of_type(z, part, kind) -> str | None:
    d, n = posixpath.split(part)
    try:
        root = ET.fromstring(z.read(posixpath.join(d, "_rels", n + ".rels")))
    except KeyError:
        return None
    for r in root.iter(PR + "Relationship"):
        if r.get("Type", "").endswith("/" + kind):
            return posixpath.normpath(posixpath.join(d, r.get("Target")))
    return None


_SCHEME = {"tx1": "000000", "bg1": "FFFFFF", "dk1": "000000", "lt1": "FFFFFF", "tx2": "1F497D", "bg2": "EEECE1",
           "dk2": "1F497D", "lt2": "EEECE1", "accent1": "4F81BD", "accent2": "C0504D", "accent3": "9BBB59",
           "accent4": "8064A2", "accent5": "4BACC6", "accent6": "F79646"}


def _color(el, theme: dict) -> str | None:
    if el is None:
        return None
    s = el.find(A + "srgbClr")
    if s is not None:
        return s.get("val")
    s = el.find(A + "schemeClr")
    if s is not None:
        return theme.get(s.get("val"), _SCHEME.get(s.get("val")))
    s = el.find(A + "sysClr")
    if s is not None:
        return s.get("lastClr") or "000000"
    return None


def _theme_colors(z, master_part) -> dict:
    out = dict(_SCHEME)
    tp = _rel_of_type(z, master_part, "theme") if master_part else None
    if not tp:
        return out
    try:
        root = ET.fromstring(z.read(tp))
    except KeyError:
        return out
    cs = root.find(f".//{A}clrScheme")
    if cs is not None:
        for ch in cs:
            name = ch.tag.replace(A, "")
            c = _color(ch, {})
            if c:
                out[name] = c
    out["tx1"], out["bg1"] = out.get("dk1", "000000"), out.get("lt1", "FFFFFF")
    out["tx2"], out["bg2"] = out.get("dk2", "1F497D"), out.get("lt2", "EEECE1")
    return out


def _xfrm(sp):
    x = sp.find(f"{P}spPr/{A}xfrm")
    if x is None:
        x = sp.find(f"{P}xfrm")
    if x is None:
        x = sp.find(f"{P}grpSpPr/{A}xfrm")
    if x is None:
        return None
    off, ext = x.find(A + "off"), x.find(A + "ext")
    if off is None or ext is None:
        return None
    return (int(off.get("x", 0)), int(off.get("y", 0)), int(ext.get("cx", 0)), int(ext.get("cy", 0)))


def _ph_key(sp):
    ph = sp.find(f".//{P}nvPr/{P}ph")
    if ph is None:
        return None
    return ph.get("idx"), ph.get("type") or "body"


def _ph_map(z, part) -> dict:
    out = {}
    if not part:
        return out
    try:
        root = ET.fromstring(z.read(part))
    except KeyError:
        return out
    for sp in root.iter(P + "sp"):
        k = _ph_key(sp)
        xf = _xfrm(sp)
        if k and xf:
            out.setdefault(("idx", k[0]), xf)
            out.setdefault(("type", k[1]), xf)
    return out


def _bg(root, theme):
    bg = root.find(f"{P}cSld/{P}bg/{P}bgPr")
    if bg is None:
        return None, None
    fill = bg.find(A + "solidFill")
    if fill is not None:
        return "color", _color(fill, theme)
    blip = bg.find(f"{A}blipFill/{A}blip")
    if blip is not None:
        return "image", blip.get(R + "embed")
    return None, None


def _rgb(hexc):
    hexc = (hexc or "000000")[:6]
    return tuple(int(hexc[i:i + 2], 16) / 255 for i in (0, 2, 4))


def _para_html(p, theme, default_size) -> str:
    ppr = p.find(A + "pPr")
    algn = ppr.get("algn") if ppr is not None else None
    rtl = ppr is not None and ppr.get("rtl") == "1"
    parts = []
    text_all = ""
    for r in p:
        tag = r.tag.replace(A, "")
        if tag == "br":
            parts.append("<br/>")
            continue
        if tag not in ("r", "fld"):
            continue
        t = r.find(A + "t")
        if t is None or not t.text:
            continue
        text_all += t.text
        rpr = r.find(A + "rPr")
        style = []
        size = default_size
        if rpr is not None:
            if rpr.get("sz"):
                size = int(rpr.get("sz")) / 100
            if rpr.get("b") == "1":
                style.append("font-weight:bold")
            if rpr.get("i") == "1":
                style.append("font-style:italic")
            if rpr.get("u") not in (None, "none"):
                style.append("text-decoration:underline")
            c = _color(rpr.find(A + "solidFill"), theme)
            if c:
                style.append(f"color:#{c}")
        style.append(f"font-size:{size:.1f}pt")
        parts.append(f'<span style="{";".join(style)}">{html.escape(t.text)}</span>')
    if not parts:
        return "<p>&nbsp;</p>"
    from .office import _has_ar
    is_rtl = rtl or _has_ar(text_all)
    css = []
    if algn == "ctr":
        css.append("text-align:center")
    elif algn in ("just", "dist"):
        css.append("text-align:justify")
    elif algn == "r" and not is_rtl:
        css.append("text-align:right")
    elif algn == "l" and is_rtl:
        css.append("text-align:right")  # MuPDF mirrors left/right inside dir=rtl
    d = ' dir="rtl"' if is_rtl else ""
    bullet = ""
    if ppr is not None and ppr.find(A + "buChar") is not None:
        bullet = html.escape(ppr.find(A + "buChar").get("char", "•")) + " "
    return f'<p{d} style="{";".join(css)}">{bullet}{"".join(parts)}</p>'


def _text_html(sp, theme, default_size) -> str:
    body = sp.find(P + "txBody")
    if body is None:
        body = sp.find(A + "txBody")
    if body is None:
        return ""
    paras = [_para_html(p, theme, default_size) for p in body.findall(A + "p")]
    if all(p == "<p>&nbsp;</p>" for p in paras):
        return ""
    return "".join(paras)


class _Ctx:
    def __init__(self, z, page, rels, theme, scale, font_css, archive):
        self.z, self.page, self.rels, self.theme = z, page, rels, theme
        self.scale, self.css, self.archive = scale, font_css, archive


def _rect(ctx, xf, tr):
    """xf in EMU -> page rect, applying the group transform tr = (ox, oy, sx, sy)."""
    x, y, cx, cy = xf
    ox, oy, sx, sy = tr
    x0 = (ox + x * sx) / EMU * ctx.scale
    y0 = (oy + y * sy) / EMU * ctx.scale
    return fitz.Rect(x0, y0, x0 + cx * sx / EMU * ctx.scale, y0 + cy * sy / EMU * ctx.scale)


def _draw_text(ctx, rect, html_body, anchor="t"):
    if not html_body or rect.width < 2 or rect.height < 2:
        return
    try:
        ctx.page.insert_htmlbox(rect, html_body, css=ctx.css, archive=ctx.archive, scale_low=0.3)
    except Exception:
        pass


def _shapes(ctx, tree, tr, phs):
    for el in tree:
        tag = el.tag
        if tag == P + "sp":
            xf = _xfrm(el)
            if xf is None:
                k = _ph_key(el)
                if k:
                    xf = phs.get(("idx", k[0])) or phs.get(("type", k[1]))
            if xf is None:
                continue
            rect = _rect(ctx, xf, tr)
            sppr = el.find(P + "spPr")
            if sppr is not None:
                fill = _color(sppr.find(A + "solidFill"), ctx.theme)
                ln = sppr.find(A + "ln")
                line = _color(ln.find(A + "solidFill"), ctx.theme) if ln is not None else None
                geom = sppr.find(A + "prstGeom")
                shape = geom.get("prst") if geom is not None else "rect"
                if fill or line:
                    w = (int(ln.get("w", 12700)) / EMU * ctx.scale) if (ln is not None and line) else 0
                    if shape == "ellipse":
                        ctx.page.draw_oval(rect, color=_rgb(line) if line else None, fill=_rgb(fill) if fill else None, width=w)
                    else:
                        ctx.page.draw_rect(rect, color=_rgb(line) if line else None, fill=_rgb(fill) if fill else None, width=w)
            k = _ph_key(el)
            default = 32 if k and k[1] in ("title", "ctrTitle") else 18
            body = _text_html(el, ctx.theme, default)
            if body:
                bp = el.find(f"{P}txBody/{A}bodyPr")
                ins = [91440, 45720, 91440, 45720]
                if bp is not None:
                    ins = [int(bp.get(a, d)) for a, d in zip(("lIns", "tIns", "rIns", "bIns"), ins)]
                r2 = fitz.Rect(rect.x0 + ins[0] / EMU * ctx.scale, rect.y0 + ins[1] / EMU * ctx.scale,
                               rect.x1 - ins[2] / EMU * ctx.scale, rect.y1 - ins[3] / EMU * ctx.scale)
                if r2.height < 12:
                    r2.y1 = r2.y0 + 400
                _draw_text(ctx, r2, body)
        elif tag == P + "pic":
            xf = _xfrm(el)
            blip = el.find(f".//{A}blip")
            if xf is None or blip is None:
                continue
            part = ctx.rels.get(blip.get(R + "embed"))
            if not part:
                continue
            try:
                data = ctx.z.read(part)
                ctx.page.insert_image(_rect(ctx, xf, tr), stream=data, keep_proportion=False)
            except Exception:
                pass
        elif tag == P + "grpSp":
            x = el.find(f"{P}grpSpPr/{A}xfrm")
            if x is None:
                _shapes(ctx, el, tr, phs)
                continue
            off, ext = x.find(A + "off"), x.find(A + "ext")
            choff, chext = x.find(A + "chOff"), x.find(A + "chExt")
            ox, oy, sx, sy = tr
            gx, gy = int(off.get("x")), int(off.get("y"))
            gcx, gcy = int(ext.get("cx")) or 1, int(ext.get("cy")) or 1
            cx0, cy0 = (int(choff.get("x")), int(choff.get("y"))) if choff is not None else (gx, gy)
            ccx, ccy = (int(chext.get("cx")) or 1, int(chext.get("cy")) or 1) if chext is not None else (gcx, gcy)
            nsx, nsy = sx * gcx / ccx, sy * gcy / ccy
            nox = ox + gx * sx - cx0 * nsx
            noy = oy + gy * sy - cy0 * nsy
            _shapes(ctx, el, (nox, noy, nsx, nsy), phs)
        elif tag == P + "graphicFrame":
            tbl = el.find(f".//{A}tbl")
            xf = _xfrm(el)
            if tbl is None or xf is None:
                continue
            rect = _rect(ctx, xf, tr)
            widths = [int(g.get("w", 0)) for g in tbl.findall(f"{A}tblGrid/{A}gridCol")]
            y = rect.y0
            for row in tbl.findall(A + "tr"):
                h = int(row.get("h", 370840)) / EMU * ctx.scale
                x = rect.x0
                for ci, tc in enumerate(row.findall(A + "tc")):
                    span = int(tc.get("gridSpan", 1))
                    w = sum(widths[ci:ci + span]) / EMU * ctx.scale if widths else rect.width / 3
                    if tc.get("hMerge") != "1" and tc.get("vMerge") != "1":
                        cr = fitz.Rect(x, y, x + w, y + h)
                        tcpr = tc.find(A + "tcPr")
                        fill = _color(tcpr.find(A + "solidFill"), ctx.theme) if tcpr is not None else None
                        ctx.page.draw_rect(cr, color=(0.5, 0.5, 0.5), fill=_rgb(fill) if fill else None, width=0.5)
                        _draw_text(ctx, cr + (3, 2, -3, -2), _text_html(tc, ctx.theme, 14))
                    x += w
                y += h


def pptx_to_pdf(src: str, dst: str, font_file: str | None = None):
    with zipfile.ZipFile(src) as z:
        pres = ET.fromstring(z.read("ppt/presentation.xml"))
        sz = pres.find(P + "sldSz")
        sw, sh = (int(sz.get("cx")), int(sz.get("cy"))) if sz is not None else (9144000, 6858000)
        prels = _rels(z, "ppt/presentation.xml")
        slides = [prels.get(s.get(R + "id")) for s in pres.iter(P + "sldId")]
        slides = [s for s in slides if s]
        tmp = tempfile.mkdtemp(prefix="bsm_pptx_")
        css = "* {font-family: sans-serif;} p {margin:0 0 2pt 0;}"
        if font_file and os.path.isfile(font_file):
            shutil.copy(font_file, os.path.join(tmp, os.path.basename(font_file)))
            css = ("@font-face {font-family: docfont; src: url(%s);} * {font-family: docfont, sans-serif;} "
                   "p {margin:0 0 2pt 0;}" % os.path.basename(font_file))
        archive = fitz.Archive(tmp)
        out = fitz.open()
        try:
            for part in slides:
                root = ET.fromstring(z.read(part))
                if root.get("show") == "0":
                    continue
                layout = _rel_of_type(z, part, "slideLayout")
                master = _rel_of_type(z, layout, "slideMaster") if layout else None
                theme = _theme_colors(z, master)
                page = out.new_page(width=sw / EMU, height=sh / EMU)
                ctx = _Ctx(z, page, _rels(z, part), theme, 1.0, css, archive)
                # background: slide, else layout, else master
                for src_part in (part, layout, master):
                    if not src_part:
                        continue
                    kind, val = _bg(ET.fromstring(z.read(src_part)), theme)
                    if kind == "color" and val:
                        page.draw_rect(page.rect, fill=_rgb(val), color=None)
                        break
                    if kind == "image":
                        p2 = _rels(z, src_part).get(val)
                        if p2:
                            try:
                                page.insert_image(page.rect, stream=z.read(p2), keep_proportion=False)
                            except Exception:
                                pass
                        break
                phs = _ph_map(z, layout)
                for k, v in _ph_map(z, master).items():
                    phs.setdefault(k, v)
                # shapes drawn on the master/layout (logos, bars) that are not placeholders
                for deco in (master, layout):
                    if not deco:
                        continue
                    droot = ET.fromstring(z.read(deco))
                    dtree = droot.find(f"{P}cSld/{P}spTree")
                    if dtree is None:
                        continue
                    keep = [e for e in dtree if e.tag in (P + "pic", P + "sp") and _ph_key(e) is None]
                    dctx = _Ctx(z, page, _rels(z, deco), theme, 1.0, css, archive)
                    holder = ET.Element("x")
                    holder.extend(keep)
                    _shapes(dctx, holder, (0, 0, 1, 1), {})
                tree = root.find(f"{P}cSld/{P}spTree")
                if tree is not None:
                    _shapes(ctx, tree, (0, 0, 1, 1), phs)
            if not len(out):
                out.new_page(width=sw / EMU, height=sh / EMU)
            out.save(dst, garbage=3, deflate=True)
        finally:
            out.close()
            shutil.rmtree(tmp, ignore_errors=True)
