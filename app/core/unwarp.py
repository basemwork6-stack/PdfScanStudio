"""Flattens the photo of a sheet that is bent, curled or creased, so that its edges, its rows of text and
the lines of its tables come out straight.

The edges of the sheet, printed lines and rows of text are followed along their curves. A smooth shift of
the page is then looked for that makes each of them straight (least squares, wrong ones lose their weight),
first roughly and then, on the nearly flat page, finely. At last the sheet is laid out in space from the way
its width shrinks with the distance, which gives rows that lean away from the camera their true height.
The same steps as Unwarp.kt of the Android app."""
from __future__ import annotations

import math
from bisect import bisect_left
from dataclasses import dataclass

import numpy as np

from .lazy import cv2

NX, NY = 43, 61     # points of the mesh
CELL = 40           # of the grid the shifts are kept on
LUM = np.array([0.114, 0.587, 0.299], np.float32)   # blue, green, red


@dataclass
class Mesh:
    at: np.ndarray      # NY x NX x 2: where the points of the flat page lie on the photo
    ratio: float        # height / width of the page
    bend: float         # how far from flat it was, as a part of its size
    edges: bool         # the edges of the sheet were seen, so the page ends there
    cut_off: bool = False   # the photo cuts off a whole side of the sheet


def find(photo: np.ndarray, corners: np.ndarray | None = None) -> Mesh | None:
    """photo: BGR, 1200 to 1800 px long. corners: the sheet as it was found some other way (clockwise from
    the top left), used when its curved edges cannot be followed. None when there is nothing to go by."""
    h, w = photo.shape[:2]
    # a sheet on a table as white as itself has faint edges
    sheet = _sheet(photo, 0.08) or _sheet(photo, 0.025)
    framed = sheet is not None or corners is not None
    if sheet is not None:
        quad = sheet[0]
    elif corners is not None:
        quad = np.array(corners, np.float64)
    else:
        # the paper fills the photo, or cannot be told from the table: only what is printed on it can help.
        # A little more than the photo, so that nothing at its border is lost when it moves
        x, y = 0.03 * w, 0.03 * h
        quad = np.array([[-x, -y], [w + x, -y], [w + x, h + y], [-x, h + y]])
    if framed:
        d = [math.dist(quad[i], quad[(i + 1) % 4]) for i in range(4)]
        wide = d[0] + d[2] > d[1] + d[3]
    else:
        wide = w > h
    long = 1188
    short = 840 if framed else max(300, long * min(w, h) // max(w, h))
    s = _Space(long if wide else short, short if wide else long, 0.08 if framed else 0)
    to_photo = cv2.getPerspectiveTransform(s.corners().astype(np.float32), quad.astype(np.float32))
    to_page = np.linalg.inv(to_photo)

    mesh = _map(to_photo, s.points())
    sides = []
    if sheet is not None:
        # left, bottom, right, top
        for c, goal in zip(sheet[1], (s.mx, s.my + s.h, s.mx + s.w, s.my)):
            sides.append((_map(to_page, c) if len(c) else c, 1.5, float(goal)))
    grey = photo.astype(np.float32) @ LUM
    bend, sure = 0.0, 1.0
    for step in range(2):
        yy, xx = np.mgrid[0:s.fh, 0:s.fw] + 0.5
        at = np.stack([xx, yy], -1)
        at = (_map(to_photo, at) if step == 0 else s.look(mesh, at)).astype(np.float32) - 0.5
        page = cv2.remap(grey, at[..., 0], at[..., 1], cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT, borderValue=-1e4)
        page[page < 0] = -1
        rows, cols = _curves(page, s, framed)
        # a picture without edges must hold enough rows that agree, or it is no page
        if not framed and (step == 0 and sum(len(c[0]) for c in rows) * 8 < 5 * s.w or sure < 0.75):
            return None
        if len(rows) + len(sides) // 2 < 4 and not sides:
            return None
        stiff = 2.0 if step == 0 else 0.8
        dy = _solve(s, rows + [c for c in sides[1::2] if len(c[0])], 1, stiff, sheet is None, None)
        if step == 0:
            sure = _straight(s, rows, dy)
        dx = _solve(s, cols + [c for c in sides[0::2] if len(c[0])], 0, stiff, sheet is None, dy)
        # where each point of the page came from
        goal = s.points()
        p = goal.copy()
        for _ in range(40):
            e = goal - p - np.stack([s.value(dx, p), s.value(dy, p)], -1)
            p += 0.7 * e
            if np.abs(e).max() < 0.02:
                break
        if np.abs(e).max() > 3:
            return None     # folded over: not to be trusted
        bend = max(bend, float(np.linalg.norm(p - goal, axis=-1).max()))
        mesh = _map(to_photo, p) if step == 0 else s.look(mesh, p)
        sides = [(c + np.stack([s.value(dx, c), s.value(dy, c)], -1) if len(c) else c, wt, goal) for c, wt, goal in sides]
    a, b = mesh[:-1, 1:] - mesh[:-1, :-1], mesh[1:, :-1] - mesh[:-1, :-1]
    if (a[..., 0] * b[..., 1] - a[..., 1] * b[..., 0] <= 0).any():
        return None
    ratio = s.h / s.w
    if framed:
        down, across = _lengths(mesh, w, h), _lengths(mesh.swapaxes(0, 1), w, h)
        if down is not None:
            mesh, ratio = _respace(mesh, down), float(down.sum())
        if across is not None:
            mesh = _respace(mesh.swapaxes(0, 1), across).swapaxes(0, 1)
    cut_off = sheet is not None and not all(len(c) for c in sheet[1])
    if cut_off:
        mesh, high, wide = _trimmed(mesh, w, h)
        ratio *= high / wide
    return Mesh(mesh, ratio, bend / long, framed, cut_off)


def _trimmed(mesh, w, h):
    """mesh without the rows and columns that lie beyond the photo altogether, and the parts of its height and width that stay."""
    ny, nx = mesh.shape[:2]
    shown = ((mesh >= 0) & (mesh < [w, h])).all(-1)
    rows, cols = np.flatnonzero(shown.any(1)), np.flatnonzero(shown.any(0))
    if len(rows) < ny // 3 or len(cols) < nx // 3:
        return mesh, 1.0, 1.0
    b, a = np.linspace(rows[0], rows[-1], ny), np.linspace(cols[0], cols[-1], nx)
    y, x = np.minimum(b.astype(int), ny - 2), np.minimum(a.astype(int), nx - 2)
    q, p = (b - y)[:, None, None], (a - x)[None, :, None]
    m = mesh[y] * (1 - q) + mesh[y + 1] * q
    m = m[:, x] * (1 - p) + m[:, x + 1] * p
    return m, (rows[-1] - rows[0]) / (ny - 1), (cols[-1] - cols[0]) / (nx - 1)


def flatten(img: np.ndarray, m: Mesh, scale: float, w: int, h: int) -> np.ndarray:
    """The flat page, w x h, out of the photo img; the mesh belongs to a copy of it scale times as large."""
    at = (m.at / scale).astype(np.float32)
    u = ((np.arange(w, dtype=np.float32) + 0.5) / w * (NX - 1))[None]
    v = ((np.arange(h, dtype=np.float32) + 0.5) / h * (NY - 1))[:, None]
    out = np.empty((h, w, 3), np.uint8)
    blank, top = 0, None        # rows at the top that the photo does not show at all
    paper = [None, None]        # its colour beside the last row, on the left and on the right
    for y0 in range(0, h, 400):         # in bands: little memory for big photos
        n = min(400, h - y0)
        a, b = np.repeat(u, n, 0), np.repeat(v[y0:y0 + n], w, 1)
        x = cv2.remap(at[..., 0], a, b, cv2.INTER_LINEAR) - 0.5
        y = cv2.remap(at[..., 1], a, b, cv2.INTER_LINEAR) - 0.5
        band = cv2.remap(img, x, y, cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)
        off = (x < 0) | (y < 0) | (x > img.shape[1] - 1) | (y > img.shape[0] - 1)
        # what the photo does not show is empty paper
        for r in np.flatnonzero(off.any(1)):
            gap = off[r]
            edge = np.flatnonzero(np.diff(np.r_[False, gap, False].astype(np.int8)))
            for x0, x1 in zip(edge[::2], edge[1::2]):
                side = int(x0 + x1 > w)
                near = np.concatenate([band[r, max(0, x0 - 60):x0], band[r, x1:x1 + 60][~gap[x1:x1 + 60]]])
                if len(near) >= 20:
                    l = near @ LUM
                    best = near[np.argsort(-l)[len(l) // 10:len(l) // 2]].mean(0)
                    # it changes slowly, so that a printed line that runs out of the photo leaves no trace
                    old = paper[side]
                    paper[side] = best if old is None or best @ LUM > 1.07 * (old @ LUM) else old + np.clip(best - old, -0.4, 0.4)
                    if y0 + r > 0 and blank == y0 + r:
                        top = best
                if paper[side] is not None:
                    band[r, x0:x1] = paper[side]
                elif x1 - x0 == w and blank == y0 + r:
                    blank = y0 + r + 1
                else:
                    band[r, x0:x1] = 255
        out[y0:y0 + n] = band
    if blank:
        out[:blank] = 255 if top is None else top
    return out


# ------------------------------------------------------------------ the page the work is done on
class _Space:
    """A page of w x h pixels with a margin around it, and the coarse grid its shifts are kept on."""

    def __init__(self, w, h, margin):
        self.w, self.h = w, h
        self.mx, self.my = int(w * margin), int(h * margin)
        self.fw, self.fh = w + 2 * self.mx, h + 2 * self.my
        self.gw, self.gh = self.fw // CELL + 2, self.fh // CELL + 2

    def corners(self):
        a, b, c, d = self.mx, self.my, self.mx + self.w, self.my + self.h
        return np.array([[a, b], [c, b], [c, d], [a, d]], np.float64)

    def points(self):
        x, y = np.meshgrid(self.mx + self.w * np.arange(NX) / (NX - 1), self.my + self.h * np.arange(NY) / (NY - 1))
        return np.stack([x, y], -1)

    def nodes(self, p):
        """The first of the four nodes around the points p, and the parts of the four."""
        a = np.clip(p[..., 0] / CELL, 0, self.gw - 1.001)
        b = np.clip(p[..., 1] / CELL, 0, self.gh - 1.001)
        i, j = a.astype(int), b.astype(int)
        f, g = a - i, b - j
        return j * self.gw + i, np.stack([(1 - f) * (1 - g), f * (1 - g), (1 - f) * g, f * g], -1)

    def value(self, d, p):
        n, k = self.nodes(p)
        return d[n] * k[..., 0] + d[n + 1] * k[..., 1] + d[n + self.gw] * k[..., 2] + d[n + self.gw + 1] * k[..., 3]

    def look(self, mesh, p):
        """The place on the photo of the points p by the mesh; goes on straight in the margin."""
        a, b = (p[..., 0] - self.mx) / self.w * (NX - 1), (p[..., 1] - self.my) / self.h * (NY - 1)
        i, j = np.clip(a.astype(int), 0, NX - 2), np.clip(b.astype(int), 0, NY - 2)
        f, g = (a - i)[..., None], (b - j)[..., None]
        return (mesh[j, i] * (1 - f) + mesh[j, i + 1] * f) * (1 - g) + (mesh[j + 1, i] * (1 - f) + mesh[j + 1, i + 1] * f) * g


def _map(m, p):
    x, y = p[..., 0], p[..., 1]
    z = m[2, 0] * x + m[2, 1] * y + m[2, 2]
    return np.stack([(m[0, 0] * x + m[0, 1] * y + m[0, 2]) / z, (m[1, 0] * x + m[1, 1] * y + m[1, 2]) / z], -1)


def _blur(a, r):
    for _ in range(3):
        a = cv2.blur(a, (2 * r + 1, 2 * r + 1), borderType=cv2.BORDER_REPLICATE)
    return a


# ------------------------------------------------------------------ the sheet on the photo
def _sheet(photo, jump):
    """Corners from the top left clockwise, also outside the photo, and what is seen of the left, bottom, right
    and top side; nothing for a side the photo cuts off."""
    ph, pw = photo.shape[:2]
    k = min(1.0, 640 / max(pw, ph))
    w, h = int(pw * k), int(ph * k)
    if w < 100 or h < 100:
        return None
    c = cv2.resize(photo, (w, h), interpolation=cv2.INTER_AREA).astype(np.float32)
    l = c @ LUM
    lg = _blur(np.log(l + 6), 1)
    # the colour of the paper: that of the brighter part of the middle
    mid = np.zeros((h, w), bool)
    mid[h // 5:h - h // 5, w // 5:w - w // 5] = True
    light = mid & (l >= np.quantile(l[mid], 0.7))
    tint = c[..., [2, 0]] / np.maximum(l, 1)[..., None]
    gx, gy = np.zeros_like(lg), np.zeros_like(lg)
    gx[:, 1:-1] = lg[:, 2:] - lg[:, :-2]
    gy[1:-1] = lg[2:] - lg[:-2]
    # everything like it up to the next edge
    ok = (l > 0.3 * np.median(l[light])) & (np.abs(tint - np.median(tint[light], axis=0)) < 0.13).all(-1) & (np.hypot(gx, gy) < jump)
    gap = 2 if jump < 0.05 else 0       # faint edges have gaps: they are closed
    if gap:
        ok = _grow(ok, gap, False)
    # the largest area may be the table around the sheet
    for a in _areas(ok, w * h // 30):
        got = _shape(_grow(a, gap, True) if gap else a, lg, jump)
        if got:
            size = np.array([pw / w, ph / h])
            return got[0] * size, [s[::4] * size for s in got[1]]
    return None


def _areas(ok, least):
    n, lab, st, _ = cv2.connectedComponentsWithStats(ok.astype(np.uint8), connectivity=4)
    order = sorted((i for i in range(1, n) if st[i, 4] >= least), key=lambda i: -st[i, 4])[:4]
    return [lab == i for i in order]


def _grow(a, r, more):
    """a made larger or smaller by r pixels; the border of the photo does not count as an edge."""
    k = np.ones((2 * r + 1, 2 * r + 1), np.uint8)
    f = cv2.dilate if more else cv2.erode
    return f(a.astype(np.uint8), k, borderType=cv2.BORDER_REPLICATE) > 0


def _filled(a):
    b = cv2.copyMakeBorder(a.astype(np.uint8), 1, 1, 1, 1, cv2.BORDER_CONSTANT, value=0)
    cv2.floodFill(b, None, (0, 0), 2)
    return b[1:-1, 1:-1] != 2


def _shape(area, lg, jump):
    """The sheet whose paper is this area, when that has four sides with something darker beyond them."""
    h, w = area.shape
    # what is printed on it belongs to it, also when it runs out of the photo; thin strips outside do not
    a = _filled(_grow(_grow(_filled(area), 4, True), 4, False))
    a = _areas(_grow(_grow(a, 4, False), 4, True), 1)
    if not a or not w * h * 0.12 <= a[0].sum() <= w * h * 0.985:
        return None
    # its outline: down on the left, to the right along the bottom, up, and back along the top
    found, _ = cv2.findContours(a[0].astype(np.uint8), cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)
    c = max(found, key=len)[:, 0].astype(np.float32) + 0.5
    n, far = len(c), max(6, int(0.035 * max(w, h)))
    if n < 8 * far:
        return None
    c = np.mean([np.roll(c, i, 0) for i in (-1, 0, 1)], axis=0)
    d1, d2 = c - np.roll(c, far, 0), np.roll(c, -far, 0) - c
    turn = np.degrees(np.abs(np.arctan2(d1[:, 0] * d2[:, 1] - d1[:, 1] * d2[:, 0], (d1 * d2).sum(1))))
    split = (c < 3).any(1) | (c[:, 0] > w - 3) | (c[:, 1] > h - 3)
    for i in np.flatnonzero((turn > 38) & ~split):
        if turn[np.arange(i - far, i + far + 1) % n].max() <= turn[i]:
            split[np.arange(i - 2, i + 3) % n] = True
    if not split.any():
        return None
    # the pieces between the corners go to the side they run along
    first = int(np.argmax(split))
    c, split = np.roll(c, -first, 0), np.roll(split, -first)
    stops = np.r_[np.flatnonzero(split), n]
    parts = [[], [], [], []]
    for i, j in zip(stops[:-1] + 1, stops[1:]):
        if j - i <= far:
            continue
        d = c[j - 1] - c[i]
        deg = math.degrees(math.atan2(d[1], d[0]))
        for side, to in enumerate((90, 0, -90, 180)):
            if abs((deg - to + 540) % 360 - 180) < 42:
                parts[side].append(c[i:j])
                break
    rim = (c[:, 0] < 3, c[:, 1] > h - 3, c[:, 0] > w - 3, c[:, 1] < 3)
    cut_off = []
    for i, p in enumerate(parts):
        if sum(map(len, p)) < 0.3 * (w if i % 2 else h):
            # the photo ends before the sheet does
            at = np.flatnonzero(rim[i])
            if cut_off or not len(at):
                return None
            # the outline may start in the middle of it
            gap = np.diff(np.r_[at, at[0] + n])
            first = at[(int(np.argmax(gap)) + 1) % len(at)]
            last = at[int(np.argmax(gap))]
            parts[i] = [np.roll(c, -first, 0)[:(last - first) % n + 1]]
            cut_off.append(i)
    axis, sign = (1, 0, 1, 0), (1, 1, -1, -1)
    whole = [np.concatenate(sorted(p, key=lambda q: q[0][axis[i]] * sign[i])) for i, p in enumerate(parts)]
    sides = [s if i in cut_off else _true_ends(s) for i, s in enumerate(whole)]
    for i, s in enumerate(sides):
        if math.dist(s[0], s[-1]) < 0.3 * (w if i % 2 else h) or i not in cut_off and not _edge(s, lg, 0.75 * jump, 4 if jump < 0.05 else 6):
            return None

    def corner(p, q):
        part = 0.08 if math.dist(whole[p][-1], whole[q][0]) < 0.04 * max(w, h) else 0.2
        return _cross(_tail(sides[p], True, part), _tail(sides[q], False, part))
    quad = [corner(3, 0), corner(2, 3), corner(1, 2), corner(0, 1)]
    if any(q is None for q in quad):
        return None
    quad = np.array(quad)
    if (quad < [-0.35 * w, -0.35 * h]).any() or (quad > [1.35 * w, 1.35 * h]).any() or not cv2.isContourConvex(quad.astype(np.float32)):
        return None
    # where the photo cuts off a side, the page goes on a little, so that nothing is lost when it is straightened
    wide = quad.copy()
    for i in cut_off:
        for a, b in ((0, 1), (3, 2)) if i == 0 else ((3, 0), (2, 1)) if i == 1 else ((1, 0), (2, 3)) if i == 2 else ((0, 3), (1, 2)):
            wide[a] += 0.03 * (quad[a] - quad[b])
    return wide, [np.empty((0, 2)) if i in cut_off else s for i, s in enumerate(sides)]


def _true_ends(s):
    """The side s without steps near its ends: something white beside a corner of the sheet, or a corner that is
    folded, leads the outline away from the line the edge runs along."""
    n = len(s)
    if n < 40:
        return s

    def cut(q):
        a, b = int(0.6 * n), int(0.8 * n)
        d, i = q[b] - q[a], np.arange(b, n - 3)
        u = q[i + 3] - q[i - 3]
        off = np.flatnonzero(u @ d < 0.766 * np.linalg.norm(d) * np.linalg.norm(u, axis=1))    # more than 40 degrees
        return b + off[0] - 3 if len(off) else n - 1
    return s[n - 1 - cut(s[::-1]):cut(s) + 1]


def _edge(s, lg, least, near):
    """True when it is darker on the outer side along most of s."""
    h, w = lg.shape
    i = np.arange(6, len(s) - 6, 4)
    if not len(i):
        return True
    d = s[i + 6] - s[i - 6]
    k = np.stack([-d[:, 1], d[:, 0]], 1) / np.maximum(np.hypot(d[:, 0], d[:, 1]), 1e-6)[:, None]    # out of the sheet

    def at(r):
        p = (s[i] + k * r).astype(int)
        ok = (p >= 0).all(1) & (p[:, 0] < w) & (p[:, 1] < h)
        v = np.full(len(i), -1.0)
        v[ok] = lg[p[ok, 1], p[ok, 0]]
        return v
    o1, o2 = at(near), at(near + 2.5)
    seen = (o1 >= 0) & (o2 >= 0)
    good = np.maximum(at(-6), at(-9)) - np.maximum(o1, o2) > least
    return seen.sum() < 5 or good[seen].mean() > 0.6


def _tail(s, end, part):
    """The line along the end (or the start) of s: a point and a direction."""
    n = len(s)
    m = min(n - 4, max(8, int(n * part)))
    p = s[n - 2 - m:n - 2] if end else s[2:2 + m]
    mid = p.mean(0)
    x, y = (p - mid).T
    a = 0.5 * math.atan2(2 * (x * y).sum(), (x * x).sum() - (y * y).sum())
    return mid[0], mid[1], math.cos(a), math.sin(a)


def _cross(a, b):
    det = a[2] * b[3] - a[3] * b[2]
    if abs(det) < 0.4:
        return None
    t = ((b[0] - a[0]) * b[3] - (b[1] - a[1]) * b[2]) / det
    return a[0] + a[2] * t, a[1] + a[3] * t


# ------------------------------------------------------------------ what is straight on the page
def _curves(page, s, framed):
    """Printed lines and rows of text: those across, and those down. Each is (points, weight, None)."""
    h, w = page.shape
    # ink: how much darker than the paper around it
    k = np.ones((9, 9), np.uint8)
    small = _blur(page, 1)[1::3, 1::3]
    even = _blur(cv2.erode(cv2.dilate(small, k), k), 4)
    paper = np.repeat(np.repeat(even, 3, 0), 3, 1)
    paper = cv2.copyMakeBorder(paper, 0, max(0, h - paper.shape[0]), 0, max(0, w - paper.shape[1]), cv2.BORDER_REPLICATE)[:h, :w]
    v = np.where(page < 0, 0, np.clip(1 - page / np.maximum(paper, 1), 0, 1)).astype(np.float32)
    # nothing from beside the sheet, nor its edge
    v[~_grow((page >= 0) & (paper > 40), 5, False)] = 0
    if framed:
        a, b = s.mx // 2, s.my // 2
        v[:b] = v[h - b:] = 0
        v[:, :a] = v[:, w - a:] = 0

    def rows(r, least, length, weight, turned=False):
        out = []
        for x, y in _follow(r, least, length):
            p = np.array([x[::8], y[::8]]).T + 0.5
            out.append((p[:, ::-1] if turned else p, weight, None))
        return out
    band = v
    for _ in range(3):      # rows of text run together into bands
        band = cv2.blur(band, (29, 5), borderType=cv2.BORDER_CONSTANT)
    turned = np.ascontiguousarray(v.T)
    return rows(_rule(v), 0.05, 60, 1.0) + rows(band, 0.06, 50, 0.25), rows(_rule(turned), 0.05, 60, 1.0, True)


def _rule(v):
    """Strong where a thin line runs across: dark along the row and light above and below."""
    b = cv2.blur(v, (15, 1), borderType=cv2.BORDER_CONSTANT)
    o = np.zeros_like(b)
    o[3:-3] = b[3:-3] - np.maximum(b[:-6], b[6:])
    out = np.zeros_like(b)
    out[1:-1] = 0.25 * (o[:-2] + o[2:]) + 0.5 * o[1:-1]
    return out


def _follow(r, least, length):
    """Follows the ridges of r from left to right."""
    a, c, b = r[1:-3], r[2:-2], r[3:-1]
    peak = (c > least) & (c >= a) & (c > b)
    d = a - 2 * c + b
    shift = np.clip(np.where(d < 0, 0.5 * (a - b) / np.where(d < 0, d, 1), 0), -0.5, 0.5)
    px, py = np.nonzero(peak.T)
    places = (py + 2 + shift[py, px]).tolist()
    start = np.searchsorted(px, np.arange(r.shape[1] + 1)).tolist()
    live, done = [], []
    for x in range(r.shape[1]):
        ys = places[start[x]:start[x + 1]]
        used = [False] * len(ys)
        keep = []
        for t in live:
            tx, ty = t
            n = len(ty)
            to = ty[-1]
            if n > 8:
                m = n - min(n, 25)
                to += (ty[-1] - ty[m]) / max(1, tx[-1] - tx[m]) * (x - tx[-1])
            best, near = -1, 1.6
            i = bisect_left(ys, to - 1.6)
            while i < len(ys) and ys[i] <= to + 1.6:
                if not used[i] and abs(ys[i] - to) <= near:
                    best, near = i, abs(ys[i] - to)
                i += 1
            if best >= 0:
                used[best] = True
                tx.append(x)
                ty.append(ys[best])
                keep.append(t)
            elif x - tx[-1] <= 6:
                keep.append(t)
            elif tx[-1] - tx[0] >= length:
                done.append(t)
        keep += [([x], [y]) for y, u in zip(ys, used) if not u]
        live = keep
    return done + [t for t in live if t[0][-1] - t[0][0] >= length]


def _straight(s, rows, dy):
    """The part of the points of the rows that the shift dy brings to the height of their row."""
    good = total = 0
    for p, _, _ in rows:
        y = p[:, 1] + s.value(dy, p)
        good += int((np.abs(y - np.median(y)) < 3).sum())
        total += len(y)
    return good / total if total else 0.0


# ------------------------------------------------------------------ the shift that makes it straight
def _stiffness(s, axis, stiff, loose):
    """What it costs to bend the page: along, across and twisting."""
    gw, gh = s.gw, s.gh
    n = np.arange(gw * gh).reshape(gh, gw)
    a = np.zeros((gw * gh, gw * gh))

    def add(nodes, parts, k):
        for i, p in zip(nodes, parts):
            for j, q in zip(nodes, parts):
                np.add.at(a, (i.ravel(), j.ravel()), k * p * q)
    s2 = stiff * stiff
    add((n[:, :-2], n[:, 1:-1], n[:, 2:]), (1, -2, 1), s2)
    add((n[:-2], n[1:-1], n[2:]), (1, -2, 1), s2)
    add((n[:-1, :-1], n[:-1, 1:], n[1:, :-1], n[1:, 1:]), (1, -1, -1, 1), 1.96 * s2)
    if loose:
        add((n[:, :-1], n[:, 1:]) if axis == 0 else (n[:-1], n[1:]), (-1, 1), 0.5)
        if axis == 0:
            add((n[:-1], n[1:]), (-1, 1), 0.1)
    a[np.diag_indices(len(a))] += 1e-5
    return a


def _solve(s, curves, axis, stiff, loose, other):
    """The shift of x (axis 0) or y on the grid of s after which every curve has one x (or y) all along.
    stiff: how much the paper resists sharp bends. loose: no edges hold the page in its place, so it keeps its
    size by itself, and its right angles to the shift other found before."""
    nodes = s.gw * s.gh
    base = _stiffness(s, axis, stiff, loose)
    push = np.zeros(nodes)
    if loose and axis == 0 and other is not None:
        n = np.arange(nodes).reshape(s.gh, s.gw)[:-1, :-1].ravel()
        e = -0.1 * (other[n + 1] - other[n])
        np.add.at(push, n + s.gw, e)
        np.add.at(push, n, -e)
    if not curves:
        return np.linalg.solve(base, push)
    p = np.concatenate([c[0] for c in curves])
    size = np.array([len(c[0]) for c in curves])
    own = np.repeat(np.arange(len(curves)), size)
    held = np.array([c[2] is not None for c in curves])
    weight = np.repeat([c[1] for c in curves], size).astype(float)
    at = p[:, axis] - np.repeat([c[2] or 0.0 for c in curves], size)
    first, part = s.nodes(p)
    idx = first[:, None] + [0, 1, s.gw, s.gw + 1]
    rows = np.arange(len(p))[:, None]
    m = np.zeros((len(p), nodes))
    m[rows, idx] = part
    w = weight.copy()
    z = np.zeros(nodes)
    for wide in (20, 10, 5, 3, 2, 2):
        # each free curve lies at its own weighted middle
        total = np.maximum(np.bincount(own, w, len(curves)), 1e-12)
        mids = np.zeros((len(curves), nodes))
        np.add.at(mids, (own[:, None], idx), part * w[:, None])
        mid_at = np.bincount(own, w * at, len(curves)) / total
        mids, mid_at = np.where(held[:, None], 0, mids / total[:, None]), np.where(held, 0, mid_at)
        a = m.T @ (m * w[:, None]) - mids.T @ (mids * (total * ~held)[:, None]) + base
        b = push - m.T @ (w * at) + mids.T @ (total * ~held * mid_at)
        z = np.linalg.solve(a, b)
        # what does not fit the rest is no line of the page
        e = at + (z[idx] * part).sum(1) - (mids @ z + mid_at)[own]
        e = e / np.where(held[own], max(8, wide), wide)
        w = weight / (1 + e * e) ** 2
    return z


# ------------------------------------------------------------------ the sheet in space
def _lengths(mesh, w, h):
    """True lengths of the steps of the mesh down the sheet, as parts of its width, or None when they cannot be
    told. The rows of the page are parallel in space and of one length, so each shows how far it is away."""
    n, m = mesh.shape[:2]
    f = 0.77 * max(w, h)
    a = int(m * 0.12)
    b = m - 1 - a
    ray = np.dstack([(mesh - [w / 2, h / 2]) / f, np.ones((n, m))])
    l, r = ray[:, a], ray[:, b]
    # the direction the rows share: at right angles to the plane through the eye and each of them
    c = np.cross(l, r)
    c /= np.linalg.norm(c, axis=1)[:, None]
    e = np.linalg.eigh(c.T @ c)[1][:, 0]
    if e @ (r - l)[0] < 0:
        e = -e
    e = e * (b - a) / (m - 1)
    # the two distances whose difference is the row
    ll, rr, lr, le, re = (l * l).sum(1), (r * r).sum(1), (l * r).sum(1), -l @ e, r @ e
    det = ll * rr - lr * lr
    if (det < 1e-9).any():
        return None
    zl, zr = (le * rr + lr * re) / det, (ll * re + lr * le) / det
    if (zl <= 0).any() or (zr <= 0).any():
        return None
    p = (zl[:, None] * l + zr[:, None] * r) / 2
    t = np.linspace(-1, 1, n)
    q = np.linalg.qr(np.polynomial.legendre.legvander(t, 8))[0]
    d = np.linalg.norm(np.diff(q @ (q.T @ p), axis=0), axis=1)
    return None if (d < 0.45 * d.mean()).any() or (d > 2 * d.mean()).any() else d


def _respace(mesh, d):
    """The mesh with even steps on a sheet whose steps down have the true lengths d."""
    s = np.r_[0, np.cumsum(d)]
    t = np.interp(np.linspace(0, s[-1], len(s)), s, np.arange(len(s)))
    i = np.minimum(t.astype(int), len(s) - 2)
    f = (t - i)[:, None, None]
    return mesh[i] * (1 - f) + mesh[i + 1] * f
