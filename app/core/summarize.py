"""Offline extractive summary (Arabic + English): the most important sentences and keywords."""
from __future__ import annotations

import math
import re
import unicodedata
from collections import Counter

AR_STOP = set("""
في من على إلى الى عن مع هذا هذه ذلك تلك التي الذي الذين اللذان اللتان اللواتي هو هي هم هن أنا انا نحن أنت انت
كان كانت يكون تكون كانوا ليس ليست لا لم لن ما ماذا متى أين اين كيف لماذا هل قد لقد ثم أو او أم ام بل لكن لكن
إن ان أن إذا اذا إذ كل بعض غير بين حتى عند عندما منذ خلال حول ضد نحو لدى لدي فيه فيها منه منها عليه عليها
إليه اليه به بها له لها لهم لهما هناك هنا أي اي أيضا ايضا وقد وهو وهي وكان وكانت وفي ومن وعلى وإلى والى
كما مثل جدا فقط سوف أكثر اكثر أقل اقل يا تم يتم وتم حيث بعد قبل فوق تحت أمام امام وراء دون عبر لذلك ولكن
""".split())
EN_STOP = set("""
a an the and or but if then else of to in on at by for with from as is are was were be been being this that these
those it its he she they them his her their we our you your i me my not no yes do does did have has had will would
can could should may might must shall about into over under after before between through during than so such
there here which who whom whose what when where why how all any both each few more most other some only own same
very also just one two
""".split())

_DIAC = re.compile("[ً-ٰٟـ]")
_SENT = re.compile(r"(?<=[.!?؟۔])\s+|\n{2,}|(?<=[:;؛])\s*\n")
_WORD = re.compile(r"[A-Za-zء-ي٠-٩\d]{2,}")


def normalize_ar(w: str) -> str:
    w = _DIAC.sub("", w)
    w = re.sub("[إأآا]", "ا", w)
    w = w.replace("ى", "ي").replace("ة", "ه").replace("ؤ", "و").replace("ئ", "ي")
    return w


def _stem(w: str) -> str:
    """Very light stemming so «والكتاب» and «الكتاب» count together."""
    if re.match("[ء-ي]", w):
        for p in ("وال", "بال", "كال", "فال", "لل", "ال"):
            if w.startswith(p) and len(w) - len(p) >= 3:
                w = w[len(p):]
                break
        if len(w) > 4 and w[0] in "وفب":
            w = w[1:]
        for s in ("ات", "ون", "ين", "ها", "هم", "ه"):
            if w.endswith(s) and len(w) - len(s) >= 3:
                w = w[: -len(s)]
                break
        return w
    w = w.lower()
    for s in ("ing", "ies", "es", "s", "ed"):
        if w.endswith(s) and len(w) - len(s) >= 4:
            return w[: -len(s)]
    return w


def _tokens(text: str) -> list[tuple[str, str]]:
    out = []
    for m in _WORD.finditer(text):
        surface = m.group(0)
        n = normalize_ar(surface).lower()
        if n in AR_STOP or n in EN_STOP or n.isdigit() or len(n) < 3:
            continue
        out.append((_stem(n), surface))
    return out


def split_sentences(text: str) -> list[str]:
    text = unicodedata.normalize("NFKC", text).replace("\xa0", " ")
    # join lines broken inside a paragraph
    text = re.sub(r"(?<![.!?؟:\n])\n(?!\n)", " ", text)
    parts = []
    for chunk in _SENT.split(text):
        chunk = " ".join(chunk.split())
        if len(chunk) < 2:
            continue
        # very long sentences without punctuation: cut at commas
        if len(chunk) > 400:
            parts += [c.strip() for c in re.split(r"(?<=[،,])\s+", chunk) if len(c.strip()) > 1]
        else:
            parts.append(chunk)
    return parts


def summarize(text: str, ratio: float = 0.25, max_sentences: int = 15, n_keywords: int = 10):
    """Returns (summary sentences in original order, keywords)."""
    sents = split_sentences(text)
    toks = [_tokens(s) for s in sents]
    freq = Counter(t for ts in toks for t, _ in ts)
    if not freq:
        return sents[:3], []
    top = max(freq.values())
    # surface form shown for each stem: the most common one
    surf: dict[str, Counter] = {}
    for ts in toks:
        for t, sfc in ts:
            surf.setdefault(t, Counter())[sfc] += 1
    ranked = [t for t, c in freq.most_common(n_keywords * 2) if len(t) >= 3]
    repeated = [t for t in ranked if freq[t] >= 2]
    chosen = repeated if len(repeated) >= 3 else ranked  # words that recur carry the topic
    keywords = [surf[t].most_common(1)[0][0] for t in chosen][:n_keywords]
    kw_set = {t for t, _ in freq.most_common(n_keywords)}
    scores = []
    n = len(sents)
    for i, ts in enumerate(toks):
        if len(ts) < 3:
            scores.append(0.0)
            continue
        s = sum(freq[t] / top for t, _ in ts) / math.sqrt(len(ts))
        s += 0.3 * sum(1 for t, _ in ts if t in kw_set) / len(ts)
        if i < max(3, n // 10):
            s *= 1.15  # opening sentences usually carry the topic
        scores.append(s)
    k = max(1, min(max_sentences, round(n * ratio)))
    best = sorted(sorted(range(n), key=lambda i: -scores[i])[:k])
    return [sents[i] for i in best if scores[i] > 0] or sents[:k], keywords
