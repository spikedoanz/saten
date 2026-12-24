"""Text normalisation and character alignment shared by scoring and the report."""
from __future__ import annotations

import re
import unicodedata

_SPACE = re.compile(r"\s+")
_DOTS = re.compile(r"[.．･・]{2,}")  # ".." / "..." / "･･･" are all the ellipsis


def norm(s: str) -> str:
    """Compare form: NFC, no whitespace, '...' folded to the single ellipsis character."""
    s = unicodedata.normalize("NFC", s or "")
    s = _DOTS.sub("…", s.replace("‥", "…"))
    return _SPACE.sub("", s)


def align(truth: str, pred: str):
    """Levenshtein alignment.

    Returns (edits, got) where got[i] is, for truth index i, the predicted character that was
    aligned to it ('' if the truth character was deleted) and a bool says it matched exactly.
    got is a list of (char, matched).
    """
    n, m = len(truth), len(pred)
    d = [[0] * (m + 1) for _ in range(n + 1)]
    for i in range(n + 1):
        d[i][0] = i
    for j in range(m + 1):
        d[0][j] = j
    for i in range(1, n + 1):
        ti = truth[i - 1]
        row, prev = d[i], d[i - 1]
        for j in range(1, m + 1):
            cost = 0 if ti == pred[j - 1] else 1
            row[j] = min(prev[j] + 1, row[j - 1] + 1, prev[j - 1] + cost)
    got: list[tuple[str, bool]] = [("", False)] * n
    i, j = n, m
    while i > 0 or j > 0:
        if i > 0 and j > 0:
            same = truth[i - 1] == pred[j - 1]
            if d[i][j] == d[i - 1][j - 1] + (0 if same else 1):
                got[i - 1] = (pred[j - 1], same)
                i, j = i - 1, j - 1
                continue
        if i > 0 and d[i][j] == d[i - 1][j] + 1:
            got[i - 1] = ("", False)
            i -= 1
            continue
        j -= 1
    return d[n][m], got
