"""PDF -> Excel that keeps the tables as they look: merged cells, column widths, row heights,
borders, bold / size / colour of the text, cell colours and alignment. Scanned tables are found
from their ruling lines and filled with OCR text. One sheet per page."""
from __future__ import annotations

import html
import re
import zipfile
from dataclasses import dataclass, field

import numpy as np
import pymupdf as fitz

from . import convert
from .convert import Span, Line, _has_ar, _clean


@dataclass
class Cell:
    value: str = ""
    bold: bool = False
    italic: bool = False
    size: float = 11.0
    color: str = "000000"
    fill: str | None = None
    border: bool = False
    halign: str | None = None  # left | center | right


@dataclass
class Sheet:
    name: str
    cells: dict = field(default_factory=dict)  # (row, col) -> Cell
    merges: list = field(default_factory=list)  # (r0, c0, r1, c1)
    col_widths: list = field(default_factory=list)  # points
    row_heights: dict = field(default_factory=dict)  # row -> points
    rtl: bool = False


@dataclass
class Grid:
    xs: list
    ys: list
    cells: list  # (r0, c0, r1, c1)
    fills: dict = field(default_factory=dict)  # (r0, c0) -> hex

    @property
    def bbox(self):
        return (self.xs[0], self.ys[0], self.xs[-1], self.ys[-1])


def _cluster(vals, tol):
    vals = sorted(vals)
    out = []
    for v in vals:
        if out and v - out[-1][-1] <= tol:
            out[-1].append(v)
        else:
            out.append([v])
    return [sum(g) / len(g) for g in out]


def _nearest(arr, v):
    return min(range(len(arr)), key=lambda i: abs(arr[i] - v))


# ------------------------------------------------------------------ tables
def _grid_from_table(t) -> Grid | None:
    boxes = [c for c in t.cells if c]
    if len(boxes) < 2:
        return None
    xs = _cluster([b[0] for b in boxes] + [b[2] for b in boxes], 2.0)
    ys = _cluster([b[1] for b in boxes] + [b[3] for b in boxes], 2.0)
    if len(xs) < 2 or len(ys) < 2:
        return None
    cells = set()
    for b in boxes:
        c0, c1 = _nearest(xs, b[0]), _nearest(xs, b[2])
        r0, r1 = _nearest(ys, b[1]), _nearest(ys, b[3])
        if c1 > c0 and r1 > r0:
            cells.add((r0, c0, r1 - 1, c1 - 1))
    return Grid(xs, ys, sorted(cells))


def _fills(page, grid: Grid):
    """Background colours of cells from filled rectangles drawn on the page."""
    try:
        drawings = [d for d in page.get_drawings() if d.get("fill") and d.get("rect")]
    except Exception:
        return
    for (r0, c0, r1, c1) in grid.cells:
        cx = (grid.xs[c0] + grid.xs[c1 + 1]) / 2
        cy = (grid.ys[r0] + grid.ys[r1 + 1]) / 2
        cw = grid.xs[c1 + 1] - grid.xs[c0]
        for d in drawings:
            r = d["rect"]
            if r.x0 - 1 <= cx <= r.x1 + 1 and r.y0 - 1 <= cy <= r.y1 + 1 and r.width < cw * 3 + 50:
                col = d["fill"]
                hexc = "%02X%02X%02X" % tuple(int(max(0, min(1, v)) * 255) for v in col[:3])
                if hexc != "FFFFFF":
                    grid.fills[(r0, c0)] = hexc


def grids_from_image(bgr: np.ndarray, scale: float) -> list[Grid]:
    """Find ruled tables in a scanned page. scale = points per pixel."""
    import cv2
    gray = cv2.cvtColor(bgr, cv2.COLOR_BGR2GRAY) if bgr.ndim == 3 else bgr
    bw = cv2.adaptiveThreshold(gray, 255, cv2.ADAPTIVE_THRESH_MEAN_C, cv2.THRESH_BINARY_INV, 25, 12)
    h, w = bw.shape
    hor = cv2.morphologyEx(bw, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (max(20, w // 25), 1)))
    ver = cv2.morphologyEx(bw, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (1, max(15, h // 50))))
    hor = cv2.dilate(hor, np.ones((3, 3), np.uint8))
    ver = cv2.dilate(ver, np.ones((3, 3), np.uint8))
    both = cv2.bitwise_or(hor, ver)
    n, labels, stats, _ = cv2.connectedComponentsWithStats(both)
    grids = []
    for i in range(1, n):
        x, y, ww, hh, area = stats[i]
        if ww < w * 0.15 or hh < h * 0.03:
            continue
        sub_h = hor[y:y + hh, x:x + ww]
        sub_v = ver[y:y + hh, x:x + ww]
        row_cov = (sub_h > 0).sum(axis=1)
        col_cov = (sub_v > 0).sum(axis=0)
        ys = _runs(np.where(row_cov > ww * 0.12)[0])
        xs = _runs(np.where(col_cov > hh * 0.12)[0])
        if len(ys) < 2 or len(xs) < 2:
            continue
        cells = _merge_cells(sub_h, sub_v, xs, ys)
        grids.append(Grid([(x + v) * scale for v in xs], [(y + v) * scale for v in ys], cells))
    return grids


def _runs(idx) -> list:
    if len(idx) == 0:
        return []
    out, start, prev = [], idx[0], idx[0]
    for v in idx[1:]:
        if v - prev > 3:
            out.append((start + prev) / 2)
            start = v
        prev = v
    out.append((start + prev) / 2)
    return out


def _merge_cells(hor, ver, xs, ys) -> list:
    """Neighbouring grid cells with no ruling line between them belong to one merged cell."""
    nr, nc = len(ys) - 1, len(xs) - 1
    parent = list(range(nr * nc))

    def find(a):
        while parent[a] != a:
            parent[a] = parent[parent[a]]
            a = parent[a]
        return a

    def union(a, b):
        parent[find(a)] = find(b)

    for r in range(nr):
        y0, y1 = int(ys[r]), int(ys[r + 1])
        for c in range(nc - 1):
            x = int(xs[c + 1])
            seg = ver[y0 + (y1 - y0) // 4: y1 - (y1 - y0) // 4, max(0, x - 2): x + 3]
            if seg.size and (seg.max(axis=1) > 0).mean() < 0.5:
                union(r * nc + c, r * nc + c + 1)
    for c in range(nc):
        x0, x1 = int(xs[c]), int(xs[c + 1])
        for r in range(nr - 1):
            y = int(ys[r + 1])
            seg = hor[max(0, y - 2): y + 3, x0 + (x1 - x0) // 4: x1 - (x1 - x0) // 4]
            if seg.size and (seg.max(axis=0) > 0).mean() < 0.5:
                union(r * nc + c, (r + 1) * nc + c)
    groups: dict[int, list] = {}
    for r in range(nr):
        for c in range(nc):
            groups.setdefault(find(r * nc + c), []).append((r, c))
    cells = []
    for g in groups.values():
        rs = [a for a, _ in g]
        cs = [b for _, b in g]
        cells.append((min(rs), min(cs), max(rs), max(cs)))
    return sorted(cells)


def _gaps(intervals, lo, hi, min_gap):
    """Free stretches between lo..hi not covered by any interval (centres of gaps >= min_gap)."""
    iv = sorted((max(lo, a), min(hi, b)) for a, b in intervals if b > lo and a < hi)
    out = []
    cur = None
    for a, b in iv:
        if cur is None:
            cur = b
            continue
        if a - cur >= min_gap:
            out.append(((cur + a) / 2, cur, a))
        cur = max(cur, b)
    return out


def refine_grid(g: Grid, lines: list) -> Grid:
    return complete_grid(_refine_grid(g, lines))


def complete_grid(g: Grid) -> Grid:
    """Where a table has a missing border the detector leaves holes with no cell; text there
    would be lost, so every hole becomes a cell of its own."""
    cover = set()
    for r0, c0, r1, c1 in g.cells:
        for rr in range(r0, r1 + 1):
            for cc in range(c0, c1 + 1):
                cover.add((rr, cc))
    holes = [(r, c, r, c) for r in range(len(g.ys) - 1) for c in range(len(g.xs) - 1) if (r, c) not in cover]
    if holes:
        g.cells = sorted(list(g.cells) + holes)
    return g


def _refine_grid(g: Grid, lines: list) -> Grid:
    """Ruled tables often have no line between data rows (or between two columns, e.g. account
    number and name): split such cells where the text clearly forms rows / columns."""
    def centre(l):
        return (l.bbox[0] + l.bbox[2]) / 2, (l.bbox[1] + l.bbox[3]) / 2

    mine = [l for l in lines if g.xs[0] - 1 <= centre(l)[0] <= g.xs[-1] + 1 and g.ys[0] - 1 <= centre(l)[1] <= g.ys[-1] + 1]
    if not mine:
        return g
    new_x, new_y = set(), set()
    # columns: a gap inside one grid column with text on both sides in several rows
    for c in range(len(g.xs) - 1):
        a, b = g.xs[c], g.xs[c + 1]
        col = [l for l in mine if a - 1 <= l.bbox[0] and l.bbox[2] <= b + 1]
        for mid, ga, gb in _gaps([(l.bbox[0], l.bbox[2]) for l in col], a, b, 4.0):
            left = sum(1 for l in col if l.bbox[2] <= ga + 0.5)
            right = sum(1 for l in col if l.bbox[0] >= gb - 0.5)
            if left >= 2 and right >= 2:
                new_x.add(mid)
    # rows: several text rows inside one grid row, seen in at least two columns
    for r in range(len(g.ys) - 1):
        a, b = g.ys[r], g.ys[r + 1]
        band = [l for l in mine if a - 1 <= centre(l)[1] <= b + 1]
        for mid, ga, gb in _gaps([(l.bbox[1], l.bbox[3]) for l in band], a, b, 0.6):
            above = {round(centre(l)[0]) // 20 for l in band if l.bbox[3] <= ga + 0.3}
            below = {round(centre(l)[0]) // 20 for l in band if l.bbox[1] >= gb - 0.3}
            if len(above) >= 2 and len(below) >= 2:
                new_y.add(mid)
    if not new_x and not new_y:
        return g
    xs = sorted(set(g.xs) | new_x)
    ys = sorted(set(g.ys) | new_y)
    xi = {x: i for i, x in enumerate(xs)}
    yi = {y: i for i, y in enumerate(ys)}
    cells = []
    fills = {}
    for (r0, c0, r1, c1) in g.cells:
        R0, R1 = yi[g.ys[r0]], yi[g.ys[r1 + 1]] - 1
        C0, C1 = xi[g.xs[c0]], xi[g.xs[c1 + 1]] - 1
        box_lines = [l for l in mine if g.xs[c0] - 1 <= centre(l)[0] <= g.xs[c1 + 1] + 1
                     and g.ys[r0] - 1 <= centre(l)[1] <= g.ys[r1 + 1] + 1]
        # a new boundary splits this cell only if no text crosses it
        def cuts(lo, hi, pos, a, b, tol, new):
            out = []
            for i in range(lo, hi):
                v = pos[i]
                if not box_lines:
                    if v in new:  # empty cells follow the rows / columns found in the text
                        out.append(i)
                    continue
                if any(l.bbox[a] < v - tol and l.bbox[b] > v + tol for l in box_lines):
                    continue
                if any(l.bbox[b] <= v + tol for l in box_lines) and any(l.bbox[a] >= v - tol for l in box_lines):
                    out.append(i)
            return out
        # a boundary splits this cell only if no text crosses it and there is text on both sides
        cut_x = cuts(C0 + 1, C1 + 1, xs, 0, 2, 0.5, new_x)
        cut_y = cuts(R0 + 1, R1 + 1, ys, 1, 3, 0.3, new_y)
        bx = [C0] + cut_x + [C1 + 1]
        by = [R0] + cut_y + [R1 + 1]
        col = g.fills.get((r0, c0))
        for i in range(len(by) - 1):
            for j in range(len(bx) - 1):
                cells.append((by[i], bx[j], by[i + 1] - 1, bx[j + 1] - 1))
                if col:
                    fills[(by[i], bx[j])] = col
    return Grid(xs, ys, sorted(cells), fills)


# ------------------------------------------------------------------ page -> sheet
def _line_text(ln: Line) -> str:
    return "".join(s.text for s in ln.spans).strip()


def _cell_from_lines(lines: list, box) -> Cell:
    lines = sorted(lines, key=lambda l: (l.bbox[1], -l.bbox[0] if l.rtl else l.bbox[0]))
    text = "\n".join(_line_text(l) for l in lines if _line_text(l))
    if not lines:
        return Cell()
    sp = max((s for l in lines for s in l.spans if s.text.strip()), key=lambda s: len(s.text), default=None)
    c = Cell(text)
    if sp:
        c.bold, c.italic, c.size, c.color = sp.bold, sp.italic, sp.size, sp.color
    x0 = min(l.bbox[0] for l in lines)
    x1 = max(l.bbox[2] for l in lines)
    lm, rm = x0 - box[0], box[2] - x1
    if abs(lm - rm) < max(3.0, (box[2] - box[0]) * 0.12) and lm > 3:
        c.halign = "center"
    elif rm < lm:
        c.halign = "right"
    else:
        c.halign = "left"
    return c


_LOOKS_ZERO = {"ه", "٥", "o", "O", "ہ", "ة", "°", "0"}


def _fix_number_columns(sh: Sheet):
    """In a column of numbers, OCR sometimes reads 0 as an Arabic letter (ه / ٥): read it back."""
    cols: dict[int, list] = {}
    for (r, c), cell in sh.cells.items():
        if cell.value and cell.value.strip():
            cols.setdefault(c, []).append(cell)
    for cells in cols.values():
        nums = sum(1 for cl in cells if as_number(cl.value)[0] is not None)
        if len(cells) >= 3 and nums >= 0.6 * len(cells):
            for cl in cells:
                if cl.value.strip() in _LOOKS_ZERO:
                    cl.value = "0"


def _fit_rows(sh: Sheet):
    """Rows tall enough for cells with several lines, so no line is hidden."""
    spans = {(r0, c0): r1 for r0, c0, r1, c1 in sh.merges}
    for (r, c), cell in list(sh.cells.items()):
        n = str(cell.value or "").count("\n") + 1
        if n < 2:
            continue
        r1 = spans.get((r, c), r)
        need = n * cell.size * 1.3 + 2
        have = sum(sh.row_heights.get(rr, 15) for rr in range(r, r1 + 1))
        if have < need:
            sh.row_heights[r1] = min(409, sh.row_heights.get(r1, 15) + need - have)


def page_to_sheet(name: str, lines: list, grids: list, pw: float) -> Sheet:
    sh = Sheet(name)
    all_text = " ".join(_line_text(l) for l in lines)
    sh.rtl = len(convert._AR.findall(all_text)) > len(re.findall(r"[A-Za-z]", all_text))

    def inside(ln, g):
        cx, cy = (ln.bbox[0] + ln.bbox[2]) / 2, (ln.bbox[1] + ln.bbox[3]) / 2
        x0, y0, x1, y1 = g.bbox
        return x0 - 1 <= cx <= x1 + 1 and y0 - 1 <= cy <= y1 + 1

    free = [l for l in lines if not any(inside(l, g) for g in grids)]
    # column boundaries
    if grids:
        xs = _cluster([x for g in grids for x in g.xs], 4.0)
    else:
        anchors = [l.bbox[2] if l.rtl else l.bbox[0] for l in free]
        cols = _cluster(anchors, 14.0)
        xs = sorted(set([0.0, pw] + [a for a in cols]))
        xs = _cluster(xs, 6.0)
    if len(xs) < 2:
        xs = [0.0, pw]
    ncol = len(xs) - 1

    def col_of(x):
        return max(0, min(ncol - 1, _nearest(xs, x) if True else 0))

    items = [("grid", g.bbox[1], g) for g in grids]
    # free lines grouped into visual rows
    rows: list[list] = []
    for l in sorted(free, key=lambda l: l.bbox[1]):
        if rows and min(rows[-1][-1].bbox[3], l.bbox[3]) - max(rows[-1][-1].bbox[1], l.bbox[1]) > 0.5 * (l.bbox[3] - l.bbox[1]):
            rows[-1].append(l)
        else:
            rows.append([l])
    items += [("row", min(x.bbox[1] for x in r), r) for r in rows]
    items.sort(key=lambda t: t[1])

    r = 0
    last_bottom = None
    for kind, top, obj in items:
        if last_bottom is not None and top - last_bottom > 6:
            sh.row_heights[r] = min(409, top - last_bottom)
            r += 1
        if kind == "row":
            for ln in obj:
                if grids:
                    c0 = max(0, min(ncol - 1, max([i for i, x in enumerate(xs[:-1]) if x <= ln.bbox[0] + 2] or [0])))
                    c1 = max(c0, min(ncol - 1, min([i - 1 for i, x in enumerate(xs) if i > 0 and x >= ln.bbox[2] - 2] or [ncol - 1])))
                else:
                    if ln.rtl:
                        c1 = max(0, _nearest(xs, ln.bbox[2]) - 1)
                        c0 = c1
                    else:
                        c0 = min(ncol - 1, _nearest(xs, ln.bbox[0]))
                        c1 = c0
                cell = _cell_from_lines([ln], (xs[c0], ln.bbox[1], xs[c1 + 1], ln.bbox[3]))
                if not grids:
                    cell.halign = "right" if ln.rtl else None
                prev = sh.cells.get((r, c0))
                if prev and prev.value:
                    prev.value += " " + cell.value
                else:
                    sh.cells[(r, c0)] = cell
                if c1 > c0:
                    sh.merges.append((r, c0, r, c1))
            h = max(l.bbox[3] for l in obj) - min(l.bbox[1] for l in obj)
            sh.row_heights[r] = min(409, max(12, h * 1.2))
            last_bottom = max(l.bbox[3] for l in obj)
            r += 1
        else:
            g = obj
            cmap = [_nearest(xs, x) for x in g.xs]
            for k in range(len(g.ys) - 1):
                sh.row_heights[r + k] = min(409, max(8, g.ys[k + 1] - g.ys[k]))
            mine = [l for l in lines if inside(l, g)]
            for (r0, c0, r1, c1) in g.cells:
                box = (g.xs[c0], g.ys[r0], g.xs[c1 + 1], g.ys[r1 + 1])
                cl = [l for l in mine if box[0] - 1 <= (l.bbox[0] + l.bbox[2]) / 2 <= box[2] + 1
                      and box[1] - 1 <= (l.bbox[1] + l.bbox[3]) / 2 <= box[3] + 1]
                cell = _cell_from_lines(cl, box)
                cell.border = True
                cell.fill = g.fills.get((r0, c0))
                sc0, sc1 = cmap[c0], cmap[c1 + 1] - 1
                sc1 = max(sc0, sc1)
                prev = sh.cells.get((r + r0, sc0))
                if prev is not None and prev.value and cell.value:  # two narrow cells fell on one column
                    prev.value = (str(prev.value) + " " + str(cell.value)).strip()
                    continue
                sh.cells[(r + r0, sc0)] = cell
                for rr in range(r + r0, r + r1 + 1):  # border on every cell of a merged range
                    for cc in range(sc0, sc1 + 1):
                        if (rr, cc) != (r + r0, sc0):
                            sh.cells.setdefault((rr, cc), Cell(border=True, fill=cell.fill))
                if r1 > r0 or sc1 > sc0:
                    sh.merges.append((r + r0, sc0, r + r1, sc1))
            r += len(g.ys) - 1
            last_bottom = g.ys[-1]
    _fix_number_columns(sh)
    _fit_rows(sh)
    sh.col_widths = [max(4.0, xs[i + 1] - xs[i]) for i in range(ncol)]
    if sh.rtl:  # in a right-to-left sheet column A is on the right
        flip = lambda c: ncol - 1 - c  # noqa: E731
        anchor = {(a, c): d for a, c, b, d in sh.merges}  # top-left cell moves to the other end
        cells = {}
        for (rr, cc), v in sh.cells.items():
            if (rr, cc) in anchor:
                cells.setdefault((rr, flip(cc)), Cell(border=v.border, fill=v.fill))
            else:
                cells[(rr, flip(cc))] = v
        for (rr, cc), d in anchor.items():
            if (rr, cc) in sh.cells:
                cells[(rr, flip(d))] = sh.cells[(rr, cc)]
        sh.cells = cells
        sh.merges = [(a, flip(d), b, flip(c)) for a, c, b, d in sh.merges]
        sh.col_widths = sh.col_widths[::-1]
    return sh


# ------------------------------------------------------------------ writer
def _col_name(i: int) -> str:
    s = ""
    i += 1
    while i:
        i, rem = divmod(i - 1, 26)
        s = chr(65 + rem) + s
    return s


def _esc(t: str) -> str:
    t = "".join(ch for ch in t if ch in "\t\n" or ord(ch) >= 32)
    return html.escape(t, quote=True)


_NUM = re.compile(r"-?\d+(\.\d+)?")
_DIGITS = str.maketrans("٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹٫٬", "01234567890123456789.,")


def as_number(v: str):
    """'310,504.45' / '310.504,45' / '٣١٠٫٥' -> ('310504.45', number format id) or (None, 0).
    Keeps codes with leading zeros as text."""
    t = (v or "").strip().translate(_DIGITS).replace(" ", "")
    if not t or len(t) > 20:
        return None, 0
    neg = False
    if t.startswith("(") and t.endswith(")"):
        neg, t = True, t[1:-1]
    if t.startswith("-"):
        neg, t = True, t[1:]
    if not re.fullmatch(r"[\d.,]+", t) or not t[0].isdigit() or not t[-1].isdigit():
        return None, 0
    m = re.fullmatch(r"(\d{1,3}(?:[.,]\d{3})*)[.,](\d{1,2})", t)
    if m and (len(m.group(1)) > 3 or len(m.group(2)) == 2):
        whole = re.sub(r"[.,]", "", m.group(1))
        num, fmt = f"{whole}.{m.group(2)}", 4 if len(m.group(2)) == 2 else 0
    elif re.fullmatch(r"\d{1,3}(,\d{3})+", t):
        num, fmt = t.replace(",", ""), 3
    elif re.fullmatch(r"\d+(\.\d+)?", t):
        num, fmt = t, 0
    else:
        return None, 0
    if len(num) > 1 and num.startswith("0") and not num.startswith("0."):
        return None, 0
    if len(num.split(".")[0]) > 15:
        return None, 0
    return ("-" + num) if neg else num, fmt


def write_sheets(path: str, sheets: list[Sheet]):
    fonts, fills, xfs = [("000000", 11.0, False, False)], [None], [(0, 0, 0, None, 0, False)]
    font_ix, fill_ix, xf_ix = {fonts[0]: 0}, {None: 0}, {xfs[0]: 0}

    def style(c: Cell, numfmt: int = 0) -> int:
        fk = (c.color or "000000", round(c.size, 1), c.bold, c.italic)
        if fk not in font_ix:
            font_ix[fk] = len(fonts)
            fonts.append(fk)
        if c.fill not in fill_ix:
            fill_ix[c.fill] = len(fills)
            fills.append(c.fill)
        # several lines wrap; one line shrinks to fit so nothing is cut off or shown as ####
        xk = (font_ix[fk], fill_ix[c.fill], 1 if c.border else 0, c.halign, numfmt, "\n" in str(c.value or ""))
        if xk not in xf_ix:
            xf_ix[xk] = len(xfs)
            xfs.append(xk)
        return xf_ix[xk]

    used = set()
    sheet_xml = []
    for sh in sheets:
        n = re.sub(r"[\[\]:*?/\\]", " ", sh.name)[:31] or "Sheet"
        base, k = n, 2
        while n.lower() in used:
            n = f"{base[:28]} {k}"
            k += 1
        used.add(n.lower())
        rows: dict[int, list] = {}
        for (r, c), cell in sh.cells.items():
            rows.setdefault(r, []).append((c, cell))
        all_rows = sorted(set(rows) | set(sh.row_heights))
        xml_rows = []
        for r in all_rows:
            ht = sh.row_heights.get(r)
            attrs = f' ht="{ht:.1f}" customHeight="1"' if ht else ""
            cells = []
            for c, cell in sorted(rows.get(r, []), key=lambda t: t[0]):
                ref = f"{_col_name(c)}{r + 1}"
                v = (cell.value or "").strip()
                num, fmt = as_number(v)
                s = style(cell, fmt)
                if not v:
                    cells.append(f'<c r="{ref}" s="{s}"/>')
                elif num is not None:
                    cells.append(f'<c r="{ref}" s="{s}"><v>{num}</v></c>')
                else:
                    cells.append(f'<c r="{ref}" s="{s}" t="inlineStr"><is><t xml:space="preserve">{_esc(v)}</t></is></c>')
            xml_rows.append(f'<row r="{r + 1}"{attrs}>{"".join(cells)}</row>')
        cols = "".join(f'<col min="{i + 1}" max="{i + 1}" width="{min(255, w / 5.25 + 0.7):.2f}" customWidth="1"/>'
                       for i, w in enumerate(sh.col_widths))
        merges = ""
        if sh.merges:
            taken = set()
            ms = []
            for (r0, c0, r1, c1) in sh.merges:
                a, b = min(c0, c1), max(c0, c1)
                if r0 == r1 and a == b:
                    continue
                area = {(rr, cc) for rr in range(r0, r1 + 1) for cc in range(a, b + 1)}
                if area & taken:  # Excel refuses overlapping merged ranges
                    continue
                taken |= area
                ms.append(f'<mergeCell ref="{_col_name(a)}{r0 + 1}:{_col_name(b)}{r1 + 1}"/>')
            if ms:
                merges = f'<mergeCells count="{len(ms)}">{"".join(ms)}</mergeCells>'
        view = '<sheetView workbookViewId="0"' + (' rightToLeft="1"' if sh.rtl else "") + ' showGridLines="0"/>'
        sheet_xml.append((n, '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                          '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
                          '<sheetPr><pageSetUpPr fitToPage="1"/></sheetPr>'
                          f'<sheetViews>{view}</sheetViews><sheetFormatPr defaultRowHeight="15"/>'
                          + (f"<cols>{cols}</cols>" if cols else "")
                          + "<sheetData>" + "".join(xml_rows) + "</sheetData>" + merges
                          + '<pageMargins left="0.4" right="0.4" top="0.4" bottom="0.4" header="0.2" footer="0.2"/>'
                          '<pageSetup paperSize="9" orientation="portrait" fitToWidth="1" fitToHeight="0"/>'
                          '</worksheet>'))
    if not sheet_xml:
        sheet_xml = [("Sheet1", '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                      '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData/></worksheet>')]
    font_xml = "".join(
        f'<font>{"<b/>" if b else ""}{"<i/>" if it else ""}<sz val="{max(1, sz):.1f}"/><color rgb="FF{col}"/><name val="Arial"/></font>'
        for col, sz, b, it in fonts)
    fill_xml = '<fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill>' + "".join(
        f'<fill><patternFill patternType="solid"><fgColor rgb="FF{f}"/><bgColor indexed="64"/></patternFill></fill>'
        for f in fills[1:])
    border_xml = ('<border><left/><right/><top/><bottom/><diagonal/></border>'
                  '<border>' + "".join(f'<{s} style="thin"><color rgb="FF000000"/></{s}>' for s in ("left", "right", "top", "bottom"))
                  + '<diagonal/></border>')
    xf_xml = ""
    for fo, fi, bo, ha, nf, wr in xfs:
        fill_id = 0 if fi == 0 else fi + 1
        al = f' horizontal="{ha}"' if ha else ""
        xf_xml += (f'<xf numFmtId="{nf}" applyNumberFormat="1" fontId="{fo}" fillId="{fill_id}" borderId="{bo}" xfId="0" applyFont="1" applyFill="1" '
                   f'applyBorder="1" applyAlignment="1"><alignment{al} vertical="center" '
                   f'{"wrapText" if wr else "shrinkToFit"}="1"/></xf>')
    styles = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
              '<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">'
              f'<fonts count="{len(fonts)}">{font_xml}</fonts><fills count="{len(fills) + 1}">{fill_xml}</fills>'
              f'<borders count="2">{border_xml}</borders>'
              '<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>'
              f'<cellXfs count="{len(xfs)}">{xf_xml}</cellXfs>'
              '<cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles></styleSheet>')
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
                             for i in range(len(sheet_xml))) + '</Types>')
        z.writestr("_rels/.rels",
                   '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                   '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                   '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>'
                   '</Relationships>')
        z.writestr("xl/workbook.xml",
                   '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                   '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" '
                   'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>'
                   + "".join(f'<sheet name="{_esc(n)}" sheetId="{i + 1}" r:id="rId{i + 1}"/>' for i, (n, _) in enumerate(sheet_xml))
                   + '</sheets></workbook>')
        z.writestr("xl/_rels/workbook.xml.rels",
                   '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                   '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                   + "".join(f'<Relationship Id="rId{i + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" '
                             f'Target="worksheets/sheet{i + 1}.xml"/>' for i in range(len(sheet_xml)))
                   + f'<Relationship Id="rId{len(sheet_xml) + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>'
                   '</Relationships>')
        z.writestr("xl/styles.xml", styles)
        for i, (_, xml) in enumerate(sheet_xml):
            z.writestr(f"xl/worksheets/sheet{i + 1}.xml", xml)


# ------------------------------------------------------------------ entry point
def pdf_to_xlsx_exact(src: str, dst: str, progress=None, ocr_lines=None, dpi: int = 200, one_sheet: bool = True) -> int:
    doc = fitz.open(src)
    sheets = []
    try:
        for pno in range(len(doc)):
            page = doc[pno]
            words = page.get_text("words")
            grids = []
            lines = []
            if words and convert._invisible_share(page) <= 0.5:
                try:
                    for t in page.find_tables().tables:
                        g = _grid_from_table(t)
                        if g:
                            _fills(page, g)
                            grids.append(g)
                except Exception:
                    pass
                lines = [ln for b in convert._blocks_from_dict(page) for ln in b.lines]
            else:
                bgr = convert._page_bgr(page, dpi)
                f = 72.0 / dpi
                if not words:
                    bgr = convert.prepare_scan(bgr)
                grids = grids_from_image(bgr, f)
                if words:
                    lines = [ln for b in convert._blocks_from_dict(page) for ln in b.lines]
                elif ocr_lines:
                    pieces_all = []
                    for t, b, wl in (convert.ocr_for_tables(ocr_lines, bgr) or []):
                        # split OCR lines at table rulings and wide gaps: use the words
                        pieces_all += _split_words(wl, grids, f) if wl else [(t, b)]
                    if pieces_all:
                        _, colors = convert.erase_text(bgr, [pb for _, pb in pieces_all])
                    for (pt, pb), col in zip(pieces_all, colors if pieces_all else []):
                        bb = (pb[0] * f, pb[1] * f, pb[2] * f, pb[3] * f)
                        txt = _clean(pt)
                        lines.append(Line(bb, [Span(txt, convert._fit_size(txt, bb), color=_ink(col))], _has_ar(txt)))
            grids = [refine_grid(g, lines) for g in grids]
            sheets.append(page_to_sheet(f"{pno + 1}", lines, grids, page.rect.width))
            if progress:
                progress(pno + 1, len(doc))
    finally:
        doc.close()
    if one_sheet and len(sheets) > 1:
        sheets = [join_sheets(sheets)]
    write_sheets(dst, sheets)
    return len(sheets)


def _sig(sh: Sheet, r: int):
    return tuple(sorted((c, (v.value or "").strip()) for (rr, c), v in sh.cells.items() if rr == r and (v.value or "").strip()))


def join_sheets(sheets: list[Sheet]) -> Sheet:
    """All pages in one continuous sheet; the page header repeated on every page is kept once."""
    first = sheets[0]
    out = Sheet("1", dict(first.cells), list(first.merges), list(first.col_widths), dict(first.row_heights), first.rtl)
    rows = sorted({r for r, _ in first.cells} | set(first.row_heights))
    header = set()
    for r in rows:
        vals = [v.value for (rr, _), v in first.cells.items() if rr == r and v.value]
        if sum(1 for v in vals if _NUM.fullmatch(str(v).replace(",", "").strip())) >= 2:
            break
        sig = _sig(first, r)
        if sig:
            header.add(sig)
    offset = (max(rows) + 1) if rows else 0
    for sh in sheets[1:]:
        srows = sorted({r for r, _ in sh.cells} | set(sh.row_heights))
        skip = set()
        for r in srows:  # leading rows that repeat the first page's header
            sig = _sig(sh, r)
            if not sig or sig in header:
                skip.add(r)
            else:
                break
        keep = [r for r in srows if r not in skip]
        if not keep:
            continue
        base = min(keep)
        for (r, c), v in sh.cells.items():
            if r not in skip:
                out.cells[(r - base + offset, c)] = v
        for r, h in sh.row_heights.items():
            if r not in skip:
                out.row_heights[r - base + offset] = h
        for (r0, c0, r1, c1) in sh.merges:
            if r0 not in skip:
                out.merges.append((r0 - base + offset, c0, r1 - base + offset, c1))
        if len(sh.col_widths) > len(out.col_widths):
            out.col_widths += sh.col_widths[len(out.col_widths):]
        offset += max(keep) - base + 1
    return out


def _ink(col: str) -> str:
    """Keep real colours (red SAR, blue headings); dark greys become black."""
    try:
        r, g, b = int(col[0:2], 16), int(col[2:4], 16), int(col[4:6], 16)
    except Exception:
        return "000000"
    if max(r, g, b) - min(r, g, b) < 60:
        return "000000"
    return col


def _split_words(words, grids, f):
    """Group the words of one OCR line by the table cell they fall in (or at wide gaps)."""
    groups: dict = {}
    order = []
    ws = sorted(words, key=lambda t: t[1][0])
    gap_id = 0
    prev = None
    gap_of = {}
    for w, b in ws:
        h = b[3] - b[1]
        if prev is not None and b[0] - prev[2] > max(h * 1.5, 12):
            gap_id += 1
        gap_of[id(b)] = gap_id
        prev = b
    for w, b in words:
        cx, cy = (b[0] + b[2]) / 2 * f, (b[1] + b[3]) / 2 * f
        key = ("gap", gap_of.get(id(b), 0))
        for gi, g in enumerate(grids):
            if g.xs[0] <= cx <= g.xs[-1] and g.ys[0] <= cy <= g.ys[-1]:
                key = (gi, max(i for i, x in enumerate(g.xs) if x <= cx), gap_of.get(id(b), 0))
                break
        if key not in groups:
            groups[key] = []
            order.append(key)
        groups[key].append((w, b))
    out = []
    for k in order:
        ws = groups[k]
        rtl = _has_ar(" ".join(w for w, _ in ws))
        ws = sorted(ws, key=lambda t: t[1][0], reverse=rtl)
        out.append((" ".join(w for w, _ in ws), (min(b[0] for _, b in ws), min(b[1] for _, b in ws),
                                                  max(b[2] for _, b in ws), max(b[3] for _, b in ws))))
    return out
