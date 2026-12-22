"""Photos of paper (phone camera, pictures from a chat) made to look like pages from the glass of a
printer's scanner: the sheet cut out and straight, even light, white paper, crisp text, colours kept.
The same steps as PaperScan.kt and DocDetect.kt (and Unwarp.kt for bent paper) of the Android app."""
from __future__ import annotations

import math

import numpy as np

from .lazy import cv2

LUM = np.array([29, 150, 77], np.float32) / 256   # blue, green, red
PAGE = 3508     # A4 at 300 dpi
SMALL = 2200


# ------------------------------------------------------------------ the sheet of paper in the photo
def _lines(gray: np.ndarray):
    """Edge points of a small grey picture and its strongest straight edges for the left, top, right
    and bottom side of a page. A line is (nx, ny, d), (nx, ny) pointing to its brighter side."""
    h, w = gray.shape
    lg = np.log(gray.astype(np.float32) + 6)          # as strong in the shadow as in the light
    s = lg
    for _ in range(3):
        s = cv2.blur(s, (3, 3), borderType=cv2.BORDER_REPLICATE)
    gx, gy = np.zeros_like(s), np.zeros_like(s)
    gx[1:-1, 1:-1] = s[1:-1, 2:] - s[1:-1, :-2]
    gy[1:-1, 1:-1] = s[2:, 1:-1] - s[:-2, 1:-1]
    mag = np.hypot(gx, gy)
    across = np.abs(gx) > np.abs(gy)
    before = np.where(across, np.roll(mag, 1, 1), np.roll(mag, 1, 0))
    after = np.where(across, np.roll(mag, -1, 1), np.roll(mag, -1, 0))
    ridge = (mag >= 0.035) & (mag >= before) & (mag > after)
    ridge[:2] = ridge[-2:] = False
    ridge[:, :2] = ridge[:, -2:] = False
    y, x = np.nonzero(ridge)
    if len(x) < 100:
        return None
    px, py, pm = gx[y, x], gy[y, x], mag[y, x]
    turns, reach = 180, int(math.hypot(w, h)) + 2
    ang = np.arange(turns) * 2 * math.pi / turns
    votes = np.zeros((turns, 2 * reach), np.float32)
    a = (np.arctan2(py, px) * turns / (2 * math.pi)).astype(int)
    for t in range(-3, 4):
        k = (a + t) % turns
        np.add.at(votes, (k, (x * np.cos(ang[k]) + y * np.sin(ang[k]) + reach).astype(int)), np.minimum(pm, 0.25) + 0.1)

    def refine(k, d):
        nx, ny = math.cos(ang[k]), math.sin(ang[k])
        for tol in (4, 2.5):
            on = (np.abs(x * nx + y * ny - d) <= tol) & (px * nx + py * ny >= 0.85 * pm)
            if not on.any():
                break
            m, xs, ys = np.minimum(pm[on], 0.25), x[on], y[on]
            mx, my = np.average(xs, weights=m), np.average(ys, weights=m)
            t = 0.5 * math.atan2(2 * np.average((xs - mx) * (ys - my), weights=m),
                                 np.average((xs - mx) ** 2, weights=m) - np.average((ys - my) ** 2, weights=m))
            ux, uy = -math.sin(t), math.cos(t)
            if ux * nx + uy * ny < 0:
                ux, uy = -ux, -uy
            if ux * nx + uy * ny < 0.97:
                break
            nx, ny, d = ux, uy, mx * ux + my * uy
        return nx, ny, d

    sides = []
    for side in range(4):
        rows = np.arange(side * turns // 4 - turns // 8, side * turns // 4 + turns // 8 + 1) % turns
        found = []
        for _ in range(9):
            v = votes[rows]
            v = v[:, 1:-1] + 0.5 * (v[:, :-2] + v[:, 2:])
            r, d = np.unravel_index(int(np.argmax(v)), v.shape)
            if v[r, d] <= 0:
                break
            k, d = int(rows[r]), int(d) + 1
            found.append(refine(k, d - reach + 0.5))
            votes[np.arange(k - 5, k + 6) % turns, max(0, d - 5):d + 6] = 0
        if not found:
            return None
        sides.append(found)
    return lg, cv2.dilate(ridge.astype(np.uint8), np.ones((3, 3), np.uint8)) > 0, sides


def _side_score(lg, near, a, b) -> float:
    """How well the line from a to b (clockwise) is an edge of paper: an edge seen along it, and the
    inside brighter than the outside. Table lines have paper on both sides and score 0."""
    h, w = lg.shape
    dx, dy = b[0] - a[0], b[1] - a[1]
    n = math.hypot(dx, dy)
    if n < 20:
        return 0.0
    f = np.arange(1, 40) / 40
    x, y = a[0] + dx * f, a[1] + dy * f
    ok = (x >= 3) & (y >= 3) & (x < w - 3) & (y < h - 3)
    if ok.sum() < 13:
        return 0.6      # along the border of the photo: the page goes on outside
    x, y = x[ok], y[ok]
    off = max(w, h) * 0.008
    ox, oy = dy / n * off, -dx / n * off

    def bright(side):
        best = np.full(len(x), -1.0, np.float32)
        for k in (1, 2, 3):
            px, py = (x + ox * k * side).astype(int), (y + oy * k * side).astype(int)
            inside = (px >= 0) & (py >= 0) & (px < w) & (py < h)
            best[inside] = np.maximum(best[inside], lg[py[inside], px[inside]])
        return best
    out, ins = bright(1), bright(-1)
    seen = out >= 0
    edge = near[y.astype(int), x.astype(int)].mean()
    inner = (ins - out > 0.05)[seen].mean() if seen.any() else 0
    return float(edge * inner) if edge >= 0.5 and inner >= 0.7 else 0.0


def corners(img: np.ndarray):
    """Corners of the sheet (top left, top right, bottom right, bottom left) or None."""
    h0, w0 = img.shape[:2]
    f = 500 / max(h0, w0)
    small = cv2.resize(img, (max(1, int(w0 * f)), max(1, int(h0 * f))), interpolation=cv2.INTER_AREA)
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY) if small.ndim == 3 else small
    h, w = gray.shape
    if w < 60 or h < 60:
        return None
    got = _lines(gray)
    if got is None:
        return None
    lg, near, (ls, ts, rs, bs) = got
    slack = max(w, h) * 0.02

    def cross(a, b):
        det = a[0] * b[1] - a[1] * b[0]
        if abs(det) < 0.5:
            return None
        x, y = (a[2] * b[1] - b[2] * a[1]) / det, (a[0] * b[2] - b[0] * a[2]) / det
        if x < -slack or y < -slack or x > w - 1 + slack or y > h - 1 + slack:
            return None
        return min(max(x, 0), w - 1), min(max(y, 0), h - 1)

    memo = {}

    def score(a, b):
        if (a, b) not in memo:
            memo[a, b] = _side_score(lg, near, a, b)
        return memo[a, b]
    best, top = None, 0.0
    for l in ls:
        for t in ts:
            tl = cross(l, t)
            if tl is None:
                continue
            for r in rs:
                tr = cross(r, t)
                if tr is None or tr[0] - tl[0] < w * 0.25:
                    continue
                up = score(tl, tr)
                if not up:
                    continue
                for b in bs:
                    br, bl = cross(r, b), cross(l, b)
                    if br is None or bl is None or bl[1] - tl[1] < h * 0.2 or br[1] - tr[1] < h * 0.2 or br[0] - bl[0] < w * 0.25:
                        continue
                    four = (up, score(tr, br), score(br, bl), score(bl, tl))
                    if not all(four):
                        continue
                    q = np.array([tl, tr, br, bl], np.float32)
                    part = cv2.contourArea(q) / (w * h)
                    v = sum(four) / 4 * min(four) * math.sqrt(part)
                    if part >= 0.12 and v > top:
                        best, top = q, v
    if best is None:
        return None
    mid = best.mean(axis=0)
    return ((mid + (best - mid) * 0.992 + 0.5) / f).astype(np.float32)   # a hair inside the paper


def page(img: np.ndarray):
    """The sheet of paper in the photo, flat and straight also when it is bent, or None when there is none."""
    from . import unwarp
    q = corners(img)
    side = max(img.shape[:2])
    k = min(1.0, 1600 / side)
    small = cv2.resize(img, None, fx=k, fy=k, interpolation=cv2.INTER_AREA) if k < 1 else img
    try:
        m = unwarp.find(small, None if q is None else q * k)
    except (cv2.error, ArithmeticError, ValueError, np.linalg.LinAlgError):
        m = None
    # a flat sheet is cut out by its corners alone
    if m is None or not (m.bend > (0.006 if q is None else 0.004) or m.cut_off or (q is None and m.edges)):
        return None if q is None else cut(img, q)
    # as large as its longest row on the photo
    w = float(np.linalg.norm(np.diff(m.at, axis=1), axis=2).sum(axis=1).max()) / k
    h = w * m.ratio
    if m.edges:
        w, h = _a4(w, h)
    if min(w, h) < 200:
        return None if q is None else cut(img, q)
    f = min(1.0, PAGE / max(w, h))
    return unwarp.flatten(img, m, k, round(w * f), round(h * f))


def _a4(w, h):
    """The size of a page: exactly the shape of A4 when it is nearly that."""
    if abs(max(w, h) / min(w, h) / math.sqrt(2) - 1) <= 0.1:
        return (w, w * math.sqrt(2)) if h >= w else (h * math.sqrt(2), h)
    return w, h


def cut(img: np.ndarray, q: np.ndarray) -> np.ndarray:
    """The page between the corners, straight; nearly A4 becomes exactly A4."""
    def d(a, b):
        return float(np.linalg.norm(q[a] - q[b]))
    w, h = _a4(max(d(0, 1), d(3, 2)), max(d(0, 3), d(1, 2)))
    k = min(1.0, PAGE / max(w, h))
    w, h = round(w * k), round(h * k)
    m = cv2.getPerspectiveTransform(q, np.array([[0, 0], [w, 0], [w, h], [0, h]], np.float32))
    return cv2.warpPerspective(img, m, (w, h), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)


# ------------------------------------------------------------------ even light
def _spread(v: np.ndarray, ok: np.ndarray) -> np.ndarray:
    """Smooth surface through the marked cells, carried on under the others."""
    out = np.zeros(v.shape, np.float32)
    done = np.zeros(v.shape, bool)
    src, wt = np.where(ok, v, 0).astype(np.float32), ok.astype(np.float32)

    def blur(a, r):
        for _ in range(3):
            a = cv2.blur(a, (2 * r + 1, 2 * r + 1), borderType=cv2.BORDER_REPLICATE)
        return a
    r = 1
    while not done.all() and r < max(v.shape):
        a, k = blur(src, r), blur(wt, r)
        new = ~done & (k > 0.12)
        out[new] = a[new] / k[new]
        done |= new
        r *= 2
    out[~done] = v[ok].mean() if ok.any() else 255
    return blur(out, 1)


def _light(img: np.ndarray):
    """Colour of the bare paper over the page, on a coarse grid, and the cells that show paper."""
    h, w = img.shape[:2]
    cell = max(4, max(w, h) // 220)
    gh, gw = -(-h // cell), -(-w // cell)
    full = cv2.copyMakeBorder(img, 0, gh * cell - h, 0, gw * cell - w, cv2.BORDER_REPLICATE)
    c = full.reshape(gh, cell, gw, cell, 3).swapaxes(1, 2).reshape(gh, gw, -1, 3)
    lum = (c[..., 0].astype(np.uint16) * 29 + c[..., 1].astype(np.uint16) * 150 + c[..., 2].astype(np.uint16) * 77) >> 8
    k = c.shape[2] * 3 // 5
    bright = lum >= np.partition(lum, k, axis=2)[..., k:k + 1]     # the paper between the letters
    rgb = np.stack([(c[..., i] * bright).sum(axis=2, dtype=np.float32) for i in range(3)], -1) / bright.sum(axis=2)[..., None]
    lum = rgb @ LUM
    paper = _paper_cells(rgb, lum)
    if paper is None:
        return None
    return cell, np.dstack([_spread(rgb[..., i], paper) for i in range(3)]), paper


def _paper_cells(rgb, l):
    """Light on paper changes slowly from cell to cell; filled table cells and pictures begin with a jump."""
    n = l.size
    use = (l >= np.median(l)) & (l > 20)
    if use.sum() < n / 10:
        return None
    ratio = rgb[..., [2, 0]] / np.maximum(l, 1)[..., None]
    tint = np.abs(ratio - np.median(ratio[use], axis=0)).max(axis=-1)
    like = (l > 24) & (tint < 0.06)
    gh, gw = l.shape
    ll, tt, ok = l.ravel().tolist(), tint.ravel().tolist(), like.ravel().tolist()
    comp = [-1] * n
    sizes, sums, tints = [], [], []
    for s in range(n):
        if comp[s] >= 0 or not ok[s]:
            continue
        i, stack, size, total, colour = len(sizes), [s], 0, 0.0, 0.0
        comp[s] = i
        while stack:
            p = stack.pop()
            size += 1
            total += ll[p]
            colour += tt[p]
            x = p % gw
            for q in (p + 1 if x < gw - 1 else -1, p - 1 if x else -1, p + gw, p - gw):
                if 0 <= q < n and comp[q] < 0 and ok[q] and min(ll[p], ll[q]) >= 0.9 * max(ll[p], ll[q]) and abs(tt[p] - tt[q]) <= 0.05:
                    comp[q] = i
                    stack.append(q)
        sizes.append(size)
        sums.append(total)
        tints.append(colour)
    if not sizes:
        return None
    main = int(np.argmax(sums))
    if sizes[main] < n * 0.08:
        return None
    comp = np.array(comp).reshape(gh, gw)
    paper = comp == main
    around = np.maximum(_spread(l, paper), 1)
    inside = comp >= 0
    level = np.bincount(comp[inside], weights=(l / around)[inside], minlength=len(sizes)) / np.array(sizes)
    good = [i for i in range(len(sizes)) if i != main and sizes[i] >= 3 and tints[i] <= 0.04 * sizes[i]
            and (level[i] > 0.94 or (sizes[i] > n * 0.05 and level[i] > 0.4))]
    return paper | np.isin(comp, good)


def _smooth(a, b, v):
    t = np.clip((v - a) / (b - a), 0, 1)
    return t * t * (3 - 2 * t)


def clean(img: np.ndarray, look: str = "color") -> np.ndarray:
    """Even light, white paper and crisp ink. look: color, gray or bw."""
    got = _light(img)
    if got is None:
        return img
    cell, light, paper = got
    h, w = img.shape[:2]
    mx = np.tile((np.arange(w, dtype=np.float32) + 0.5) / cell - 0.5, (1, 1))
    rad = 2 if max(w, h) > 2800 else 1

    def even(y0, y1):
        my = (np.arange(y0, y1, dtype=np.float32) + 0.5) / cell - 0.5
        lit = cv2.remap(light, np.repeat(mx, y1 - y0, 0), np.repeat(my[:, None], w, 1), cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)
        return img[y0:y1].astype(np.float32) / np.maximum(lit, 12)

    # black and white points
    step = max(1, max(w, h) // 1400)
    ys = np.arange(0, h, step)
    lit = cv2.remap(light, np.repeat(mx[:, ::step], len(ys), 0), np.repeat(((ys + 0.5) / cell - 0.5).astype(np.float32)[:, None], mx[:, ::step].shape[1], 1),
                    cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)
    v = (img[::step, ::step] / np.maximum(lit, 12)) @ LUM
    black = 0.25
    dark = v[v < 0.6]
    if dark.size > v.size / 2000:
        black = float(np.clip(np.quantile(dark, 0.3), 0.08, 0.42))
    grain = v[paper[np.ix_(ys // cell, np.arange(0, w, step) // cell)] & (v > 0.8)]
    white = float(np.clip(np.quantile(grain, 0.06), 0.88, 0.95)) if grain.size else 0.92

    out = np.empty_like(img)
    for y0 in range(0, h, 400):             # in bands: little memory for big photos
        y1 = min(h, y0 + 400)
        a, b = max(0, y0 - rad), min(h, y1 + rad)
        p = even(a, b)
        soft = cv2.blur(p, (2 * rad + 1, 2 * rad + 1), borderType=cv2.BORDER_REPLICATE)[y0 - a:y1 - a]
        ml, sl = p[y0 - a:y1 - a] @ LUM, soft @ LUM
        v = ml + (ml - sl) * 0.9
        if look == "bw":
            at = black + (white - black) * 0.74
            out[y0:y1] = (_smooth(at - 0.09, at + 0.09, v * 0.7 + sl * 0.3) * 255).astype(np.uint8)[..., None]
            continue
        hi = soft.max(axis=2)
        sat = (hi - soft.min(axis=2)) / np.maximum(hi, 0.05)
        bare = _smooth(white - 0.07, white, sl) * (1 - _smooth(0.08, 0.14, sat))
        ink = 1 - _smooth(0.12, 0.35, sat)
        floor = black * ink
        e = np.clip((v - floor) / (white - floor), 0, 1)
        e *= 1 - 0.25 * ink * (1 - e)
        e += (1 - e) * bare
        if look == "gray":
            out[y0:y1] = (e * 255).astype(np.uint8)[..., None]
            continue
        k = _smooth(0.07, 0.20, sat) * 1.12 * (1 - bare)
        out[y0:y1] = np.clip((e[..., None] + (soft - sl[..., None]) * k[..., None]) * 255, 0, 255).astype(np.uint8)
    return out


def scan(img: np.ndarray, look: str = "color") -> np.ndarray:
    """The whole way from a photo to a scanned page."""
    from .scan_tools import deskew
    if img.ndim == 2:
        img = cv2.cvtColor(img, cv2.COLOR_GRAY2BGR)
    elif img.shape[2] == 4:
        img = cv2.cvtColor(img, cv2.COLOR_BGRA2BGR)
    sheet = page(img)
    if sheet is not None:
        img = sheet
    side = max(img.shape[:2])
    if side < SMALL:
        k = min(2.5, SMALL / side)
        img = cv2.resize(img, None, fx=k, fy=k, interpolation=cv2.INTER_CUBIC)
    elif side > PAGE:
        img = cv2.resize(img, None, fx=PAGE / side, fy=PAGE / side, interpolation=cv2.INTER_AREA)
    out = clean(img, look)
    return out if sheet is not None else deskew(out)
