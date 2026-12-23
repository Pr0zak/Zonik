"""Where a song's choruses are, for the TV visualizer, in bars of its beat grid.

A chorus is found from the timed lyrics: lines that are sung again later in the song, in runs of
at least three. The start moves to where the music gets louder inside the run, because the
lines leading into a chorus are often repeated too. Songs without timed lyrics (and those that
repeat nearly every line) give their loud stretches instead, when loud and quiet parts are
clearly apart. Neither needs the audio, so both are worked out on request.

Finding choruses in the sound alone was tried on 36 songs against their lyrics (2026-12-23):
repeated harmony and timbre were right hardly more often than calling every sung bar a chorus.
"""
from __future__ import annotations

import re
from collections import defaultdict

# A line sung again within this many seconds is a chant inside one part, not a part coming back.
APART_S = 20.0
MIN_LINES = 3
MIN_BARS = 4
MAX_BARS = 24
# A gap between two repeated lines longer than this many bars ends the run.
MAX_GAP_BARS = 3
# With more of the song than this in repeated runs, the words do not tell the parts apart.
MAX_SHARE = 0.65


def _plain(text: str) -> str:
    text = re.sub(r"\([^)]*\)|\[[^\]]*\]", " ", text.lower())
    return " ".join(re.sub(r"[^\w\s]", "", text).split())


def _louder_start(start: int, end: int, energy: list[float]) -> int:
    """The bar in the run's first half where the level jumps most, or [start] when it does not."""
    best, at = 1.15, start
    for i in range(start, min(start + (end - start) // 2, start + 9)):
        if i < 4 or i + 4 > len(energy) or end - i < MIN_BARS:
            continue
        ratio = sum(energy[i:i + 4]) / max(sum(energy[i - 4:i]), 1e-3)
        if ratio > best:
            best, at = ratio, i
    return at


def from_lyrics(lines: list, bpm: float, downbeat_s: float, beats_per_bar: int, energy: list[float]) -> list[list[int]]:
    """[start bar, end bar) of each chorus, from [ms, text] lines; empty when they do not say."""
    timed = [(ms / 1000, _plain(text)) for ms, text in lines if ms >= 0]
    timed.sort(key=lambda x: x[0])
    bar_s = 60 / bpm * beats_per_bar
    bars = len(energy)
    sung_at: dict[str, list[float]] = defaultdict(list)
    for t, text in timed:
        if text:
            sung_at[text].append(t)
    again = [bool(text) and any(abs(t - u) >= APART_S for u in sung_at[text]) for t, text in timed]

    def end_of(i: int) -> float:
        nxt = timed[i + 1][0] if i + 1 < len(timed) else timed[i][0] + 2 * bar_s
        return min(nxt, timed[i][0] + 2 * bar_s)

    runs: list[list[int]] = []  # line indices
    for i, (t, text) in enumerate(timed):
        if not again[i]:
            continue
        if runs and i - runs[-1][-1] <= 2 and t - end_of(runs[-1][-1]) <= MAX_GAP_BARS * bar_s:
            runs[-1].append(i)
        else:
            runs.append([i])
    out: list[list[int]] = []
    for run in runs:
        if len(run) < MIN_LINES:
            continue
        # A line may start a little ahead of its bar: rounding takes it to the right one.
        start = max(0, round((timed[run[0]][0] - downbeat_s) / bar_s))
        end = min(bars, round((end_of(run[-1]) - downbeat_s) / bar_s))
        start = _louder_start(start, end, energy)
        end = min(end, start + MAX_BARS)
        if end - start < MIN_BARS or (out and start < out[-1][1]):
            continue
        out.append([start, end])
    if len(out) < 2 or sum(e - s for s, e in out) > MAX_SHARE * bars:
        return []
    return out


def from_loudness(energy: list[float]) -> list[list[int]]:
    """[start bar, end bar) of the loud stretches; empty when loud and quiet are not far apart."""
    n = len(energy)
    if n < 32:
        return []
    ranked = sorted(energy)
    quiet, loud = ranked[n // 5], ranked[n - 1 - n // 5]
    if loud < 1.35 * max(quiet, 1e-3):
        return []
    level = (quiet + loud) / 2
    # Two bars out of three decide, so one fill does not split a stretch.
    high = [sum(energy[j] > level for j in range(max(0, i - 1), min(n, i + 2))) * 2 > min(n, i + 2) - max(0, i - 1)
            for i in range(n)]
    out: list[list[int]] = []
    i = 0
    while i < n:
        if not high[i]:
            i += 1
            continue
        j = i
        while j < n and high[j]:
            j += 1
        if out and i - out[-1][1] < MIN_BARS:
            out[-1][1] = j
        else:
            out.append([i, j])
        i = j
    out = [r for r in out if r[1] - r[0] >= 2 * MIN_BARS]
    if not out or sum(e - s for s, e in out) > MAX_SHARE * n:
        return []
    return out


def choruses(lines: list | None, bpm: float, downbeat_s: float, beats_per_bar: int, energy: list[float]) -> tuple[list[list[int]], str | None]:
    """The choruses and what told them: "lyrics", "loudness" or None."""
    if lines and bpm > 0 and energy:
        found = from_lyrics(lines, bpm, downbeat_s, beats_per_bar or 4, energy)
        if found:
            return found, "lyrics"
    found = from_loudness(energy)
    return (found, "loudness") if found else ([], None)
