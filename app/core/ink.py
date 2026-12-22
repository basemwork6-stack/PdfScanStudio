"""Removes handwriting from a photo or scan of a printed sheet and leaves the print.

Without a trained model two things tell a pen from print: its colour (blue, red, green ink) and how dark it is (pencil
and light pens are paler than the print). Black ink as dark as the print can't be told apart here; the AI eraser is for
that. The same steps as InkRemover.kt of the Android app.
"""
from __future__ import annotations

import numpy as np

from .lazy import cv2


def _paper(img: np.ndarray) -> np.ndarray:
    """The colour of the paper at every place (light and shadow included), without the writing on it."""
    h, w = img.shape[:2]
    f = max(1, max(h, w) // 200)
    small = cv2.dilate(img, np.ones((f, f), np.uint8))[f // 2::f, f // 2::f] if f > 1 else img
    small = cv2.dilate(small, np.ones((5, 5), np.uint8))
    small = cv2.blur(small, (7, 7), borderType=cv2.BORDER_REPLICATE)
    return np.maximum(cv2.resize(small, (w, h), interpolation=cv2.INTER_LINEAR), 40)


def _blank(img: np.ndarray, paper: np.ndarray) -> np.ndarray:
    """The average colour of the bare paper around every place."""
    h, w = img.shape[:2]
    f = max(1, max(h, w) // 200)
    size = ((w + f - 1) // f, (h + f - 1) // f)
    weight = cv2.resize(paper.astype(np.float32), size, interpolation=cv2.INTER_AREA)
    total = cv2.resize(img * paper[:, :, None].astype(np.float32), size, interpolation=cv2.INTER_AREA)
    weight = cv2.blur(weight, (5, 5), borderType=cv2.BORDER_REPLICATE)
    total = cv2.blur(total, (5, 5), borderType=cv2.BORDER_REPLICATE)
    mean = total / np.maximum(weight, 1e-3)[:, :, None]
    mean[weight < 1e-3] = 255
    return np.clip(cv2.resize(mean, (w, h), interpolation=cv2.INTER_LINEAR), 0, 255).astype(np.uint8)


def remove_handwriting(img: np.ndarray, pencil: bool = False) -> np.ndarray:
    """BGR image in, BGR image out. [pencil]: also strokes paler than the print."""
    h, w = img.shape[:2]
    side = max(h, w)
    paper = _paper(img)
    flat = cv2.divide(img, paper, scale=255)          # the picture as if on white paper
    dark = 255 - cv2.cvtColor(flat, cv2.COLOR_BGR2GRAY)
    chroma = cv2.blur(flat.max(axis=2) - flat.min(axis=2), (3, 3))
    d = dark.astype(np.int32)
    c = chroma.astype(np.int32)
    min_area = max(6, side * side // 250000)

    # answer lines and table borders: long straight runs of printed (not coloured) pixels
    run = max(20, side // 40)
    ink = ((d > 26) & (c * 100 <= d * 20)).astype(np.uint8)
    rules = (cv2.morphologyEx(ink, cv2.MORPH_OPEN, np.ones((1, run), np.uint8))
             | cv2.morphologyEx(ink, cv2.MORPH_OPEN, np.ones((run, 1), np.uint8))).astype(bool)

    # coloured ink: clearly coloured pixels, plus the weaker ones that touch them
    weak = (d > 22) & (c > 22) & (c * 100 > d * 14)
    strong = weak & (c > 42) & (c * 100 > d * 23)
    n, lab, stats, _ = cv2.connectedComponentsWithStats(weak.astype(np.uint8), connectivity=8)
    area = stats[:, cv2.CC_STAT_AREA]
    hits = np.bincount(lab[strong], minlength=n)
    ok = (area >= min_area) & (hits * 5 >= area)
    ok[0] = False
    erase = ok[lab]

    if pencil:
        # how dark is each remaining stroke compared with the print of this page?
        ink = ~erase & ~rules & (d > 34)
        n, lab, stats, _ = cv2.connectedComponentsWithStats(ink.astype(np.uint8), connectivity=8)
        area = stats[:, cv2.CC_STAT_AREA]
        li, di = lab[ink], d[ink]
        top = np.zeros(n, np.int32)
        np.maximum.at(top, li, di)
        core = di * 2 >= top[li]
        score = np.bincount(li[core], weights=di[core], minlength=n) / np.maximum(1, np.bincount(li[core], minlength=n))
        big = area >= min_area
        big[0] = False
        if big.any():
            hist = np.bincount(score[big].astype(int), weights=area[big], minlength=256)
            down = np.cumsum(hist[::-1])
            printed = 255 - int(np.searchsorted(down, hist.sum() * 0.3))
            erase |= (big & (score < printed * 0.68))[lab]

    # take the soft edge of the strokes too, but not the black print next to them
    soft = ((d < 110) | (c * 100 > d * 20)) & ~rules
    cross = cv2.getStructuringElement(cv2.MORPH_CROSS, (3, 3))
    for _ in range(max(2, side // 900)):
        erase |= cv2.dilate(erase.astype(np.uint8), cross).astype(bool) & soft
    out = img.copy()
    out[erase] = _blank(img, (d < 26) & ~erase)[erase]
    return out
