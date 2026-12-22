"""Names for the areas of the sound atlas ("Deep house: Lane 8, Ben Böhmer").

The atlas is cut into areas at three sizes. The page shows the broad ones first and the
small ones as you zoom in. An area is every track closest to its centre, so the page can
work out what belongs to it from the centres alone.
"""
from __future__ import annotations

import asyncio
import math
import re
from collections import Counter

import numpy as np
from sqlalchemy import text
from sqlalchemy.ext.asyncio import AsyncSession

from backend.services.genres import genre_family

# Areas per level, for a library big enough to fill them.
LEVELS = (12, 40, 120)
MIN_TRACKS_PER_AREA = 20

# The same style under another spelling or language, as the tag sources write it.
_SAME = {
    "hip-hop": "hip hop", "hiphop": "hip hop", "rap/hip hop": "hip hop", "électronique": "electronic",
    "electronica": "electronic", "alternatif et indé": "alternative & indie", "drum and bass": "drum & bass",
    "synthpop": "synth-pop", "rnb": "r&b", "contemporary r&b": "r&b", "christmas music": "christmas",
    "holiday": "christmas", "metal music": "metal", "rock music": "rock", "pop music": "pop",
}
_SKIP = {"other", "music", "unknown", "misc", "genre", "general"}
_CAPS = {"edm": "EDM", "idm": "IDM", "r&b": "R&B", "k-pop": "K-pop", "j-pop": "J-pop", "uk garage": "UK garage"}
_SPLIT = re.compile(r"[;,/|]")

_cache: dict = {}


def styles(raw: str | None) -> set[str]:
    out = set()
    for part in _SPLIT.split(raw or ""):
        t = part.strip().lower()
        t = _SAME.get(t, t)
        if 2 <= len(t) <= 28 and t not in _SKIP:
            out.add(t)
    return out


def _display(style: str) -> str:
    return _CAPS.get(style) or style[:1].upper() + style[1:]


def _telling(inside: Counter, n: int, overall: Counter, total: int, at_least: int) -> list[str]:
    """What sets an area apart: common there, and more common there than in the library."""
    scored = []
    for name, k in inside.items():
        if k < at_least:
            continue
        here, everywhere = k / n, overall[name] / total
        # Something as common here as anywhere says nothing: "Pop" fits half the library.
        scored.append((here * math.log2(here / everywhere), k, name))
    return [name for _, _, name in sorted(scored, key=lambda s: (-s[0], -s[1], s[2]))]


def name_areas(xy: np.ndarray, artists: list[str | None], genres: list[str | None],
               levels: tuple[int, ...] = LEVELS) -> list[list[dict]]:
    """Areas per level: [{x, y, n, style, family, artists}], biggest first."""
    from sklearn.cluster import KMeans

    total = len(xy)
    tags = [styles(g) for g in genres]
    all_tags = Counter(t for ts in tags for t in ts)
    artists = [str(a) if a else None for a in artists]
    all_artists = Counter(a for a in artists if a)
    out, seen = [], set()
    for want in levels:
        k = min(want, total // MIN_TRACKS_PER_AREA)
        if k < 2 or k in seen:
            continue
        seen.add(k)
        fit = KMeans(n_clusters=k, n_init=2, random_state=42).fit(xy)
        areas = []
        for c in range(k):
            members = np.flatnonzero(fit.labels_ == c)
            n = len(members)
            if not n:
                continue
            here_tags = Counter(t for i in members for t in tags[i])
            here_artists = Counter(artists[i] for i in members if artists[i])
            style = next(iter(_telling(here_tags, n, all_tags, total, max(3, n // 20))), None)
            areas.append({
                "x": round(float(fit.cluster_centers_[c, 0]), 4),
                "y": round(float(fit.cluster_centers_[c, 1]), 4),
                "n": n,
                "style": _display(style) if style else None,
                "family": genre_family(style),
                "artists": _telling(here_artists, n, all_artists, total, 3)[:2],
            })
        out.append(sorted(areas, key=lambda a: -a["n"]))
    return out


async def get_regions(db: AsyncSession) -> dict:
    """The named areas of the current atlas, worked out once per rebuild."""
    from backend.services.soundscape import _ensure_table
    await _ensure_table(db)
    rows = (await db.execute(text(
        "SELECT p.x, p.y, ar.name, t.genre, p.computed_at FROM track_projection p "
        "JOIN tracks t ON t.id = p.track_id LEFT JOIN artists ar ON ar.id = t.artist_id ORDER BY p.track_id"
    ))).all()
    key = (rows[0][4], len(rows)) if rows else None
    if key is None:
        return {"computed_at": None, "levels": []}
    if _cache.get("key") != key:
        xy = np.array([(r[0], r[1]) for r in rows], dtype=np.float64)
        levels = await asyncio.to_thread(name_areas, xy, [r[2] for r in rows], [r[3] for r in rows])
        _cache.update(key=key, levels=levels)
    return {"computed_at": key[0], "levels": _cache["levels"]}
