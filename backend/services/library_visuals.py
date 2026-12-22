"""Data for the cover wall, the release timeline and the artist web."""
from __future__ import annotations

import asyncio
import colorsys
import json
import logging
import math
import os
import threading
from collections import Counter
from datetime import datetime
from pathlib import Path

import numpy as np
from sqlalchemy import text
from sqlalchemy.ext.asyncio import AsyncSession

from backend.config import get_settings
from backend.services.genres import genre_family
from backend.services.listening import SESSION_GAP, _iso, _plays, _utc

log = logging.getLogger(__name__)

# --- small covers -------------------------------------------------------------
# The wall shows every cover at once, so small copies are packed into sheets of 32 x 32.
# A cover keeps its place once packed: only new covers are ever read.
THUMB = 48
SHEET_SIDE = 32
PER_SHEET = SHEET_SIDE * SHEET_SIDE

_lock = threading.Lock()
_progress: dict = {"done": 0, "total": 0, "running": False}


def _wall_dir() -> Path:
    return Path(get_settings().library.cover_cache_dir) / "wall"


def _load_index() -> dict:
    try:
        return json.loads((_wall_dir() / "index.json").read_text())
    except (OSError, ValueError):
        return {"next": 0, "covers": {}}


def cover_colour(rgb: np.ndarray) -> tuple[int, int, int]:
    """(hue 0-359, colourfulness 0-100, lightness 0-100) of a small RGB picture. The hue is
    the one most of its colourful area shares, not the average, which would be mud."""
    px = rgb.reshape(-1, 3).astype(np.float64) / 255
    hi, lo = px.max(axis=1), px.min(axis=1)
    chroma = hi - lo
    light = float(((hi + lo) / 2).mean())
    colourful = float(chroma.mean())
    if colourful < 0.02:
        return 0, round(colourful * 100), round(light * 100)
    hue = np.array([colorsys.rgb_to_hsv(*p)[0] for p in px])
    bins = np.bincount((hue * 36).astype(int) % 36, weights=chroma ** 1.5, minlength=36)
    smooth = bins + 0.5 * (np.roll(bins, 1) + np.roll(bins, -1))
    top = int(smooth.argmax())
    near = np.isin((hue * 36).astype(int) % 36, [(top - 1) % 36, top, (top + 1) % 36])
    ang = hue[near] * 2 * math.pi
    w = chroma[near]
    h = math.degrees(math.atan2(float((np.sin(ang) * w).sum()), float((np.cos(ang) * w).sum()))) % 360
    return int(h), round(colourful * 100), round(light * 100)


def _replace(path: Path, write) -> None:
    tmp = path.with_name(path.name + ".tmp")
    write(tmp)
    os.replace(tmp, path)


def pack_covers(paths: list[str]) -> int:
    """Add the covers that aren't on a sheet yet, or that changed. Returns how many."""
    from PIL import Image, ImageOps

    if not _lock.acquire(blocking=False):
        return 0
    try:
        folder = _wall_dir()
        folder.mkdir(parents=True, exist_ok=True)
        index = _load_index()
        covers = index["covers"]
        todo, gone = [], False
        for p in dict.fromkeys(paths):
            try:
                mtime = int(os.stat(p).st_mtime)
            except OSError:
                # Noted once, so it doesn't count as waiting for ever. If the file comes
                # back its time differs and it is read then.
                if p not in covers:
                    covers[p], gone = [-1, 0, 0, 0, 0], True
                continue
            if (covers.get(p) or [None, None])[1] != mtime:
                todo.append((p, mtime))
        _progress.update(done=0, total=len(todo), running=True)
        sheet, sheet_no = None, -1

        def save():
            if sheet is not None:
                # PNG while it still grows, so repacking never wears the pictures down.
                full = index["next"] >= (sheet_no + 1) * PER_SHEET
                if full:
                    _replace(folder / f"{sheet_no}.jpg", lambda t: sheet.save(t, "JPEG", quality=84))
                    (folder / f"{sheet_no}.png").unlink(missing_ok=True)
                else:
                    _replace(folder / f"{sheet_no}.png", lambda t: sheet.save(t, "PNG"))
            _replace(folder / "index.json", lambda t: t.write_text(json.dumps(index)))

        for p, mtime in todo:
            try:
                with Image.open(p) as im:
                    im.draft("RGB", (THUMB * 2, THUMB * 2))
                    small = ImageOps.fit(im.convert("RGB"), (THUMB, THUMB), Image.Resampling.BILINEAR)
            except Exception as e:
                log.info(f"[covers] {Path(p).name} can't be read: {e}")
                covers[p] = [-1, mtime, 0, 0, 0]
                _progress["done"] += 1
                continue
            slot = index["next"]
            if slot // PER_SHEET != sheet_no:
                save()
                sheet_no = slot // PER_SHEET
                try:
                    with Image.open(folder / f"{sheet_no}.png") as old:
                        sheet = old.convert("RGB")
                except OSError:
                    sheet = Image.new("RGB", (THUMB * SHEET_SIDE, THUMB * SHEET_SIDE), (34, 34, 33))
            k = slot % PER_SHEET
            sheet.paste(small, ((k % SHEET_SIDE) * THUMB, (k // SHEET_SIDE) * THUMB))
            covers[p] = [slot, mtime, *cover_colour(np.asarray(small))]
            index["next"] = slot + 1
            _progress["done"] += 1
        if todo or gone:
            save()
        return len(todo)
    finally:
        _progress["running"] = False
        _lock.release()


def sheet_file(n: int) -> Path | None:
    for ext in ("jpg", "png"):
        p = _wall_dir() / f"{n}.{ext}"
        if p.is_file():
            return p
    return None


# --- albums -------------------------------------------------------------------

def _year(*values) -> int | None:
    for y in values:
        if y and 1900 <= y <= datetime.now().year + 1:
            return int(y)
    return None


async def albums(db: AsyncSession, user_id: str | None = None) -> dict:
    """Every album with its year, the caller's plays and its place on the cover sheets."""
    if user_id:
        join, plays, last = ("LEFT JOIN user_track_stats s ON s.track_id = t.id AND s.user_id = :uid",
                             "s.play_count", "s.last_played_at")
        params = {"uid": user_id}
    else:
        join, plays, last, params = "", "t.play_count", "t.last_played_at", {}
    rows = (await db.execute(text(
        f"SELECT al.id, al.title, ar.name, al.year, MIN(t.year), COALESCE(al.genre, MIN(t.genre)), al.cover_art_path, "
        f"COUNT(t.id), SUM(COALESCE({plays}, 0)), SUM(COALESCE({plays}, 0) > 0), MAX({last}) "
        f"FROM albums al JOIN tracks t ON t.album_id = al.id LEFT JOIN artists ar ON ar.id = al.artist_id {join} "
        f"GROUP BY al.id ORDER BY al.id"), params)).all()
    await db.commit()

    paths = [r[6] for r in rows if r[6]]
    index = await asyncio.to_thread(_load_index)
    covers = index["covers"]
    waiting = sum(1 for p in paths if p not in covers)
    out = {k: [] for k in ("id", "title", "artist", "year", "family", "tracks", "plays", "played", "slot", "hue", "colour", "light")}
    for aid, title, artist, y, ty, genre, path, n, pl, played, _last in rows:
        slot, _m, hue, colour, light = covers.get(path) or (-1, 0, 0, 0, 0)
        for key, v in zip(out, (aid, title, artist, _year(y, ty), genre_family(genre), n, pl or 0, played or 0,
                                slot, hue, colour, light)):
            out[key].append(v)
    return {**out, "count": len(rows), "waiting": waiting, "packed": index["next"], "thumb": THUMB,
            "sheet_side": SHEET_SIDE, "progress": dict(_progress), "_paths": paths}


async def tracks_of(db: AsyncSession, album_ids: list[str], artist_ids: list[str], limit: int = 3000) -> list[dict]:
    """The songs of the given albums or artists, in the order those were given."""
    column, ids = ("album_id", album_ids) if album_ids else ("artist_id", artist_ids)
    ids = list(dict.fromkeys(ids))
    found = []
    for i in range(0, len(ids), 500):
        part = ids[i:i + 500]
        marks = ", ".join(f":i{k}" for k in range(len(part)))
        found += (await db.execute(text(
            f"SELECT t.id, t.title, ar.name, t.album_id, t.{column}, t.disc_number, t.track_number FROM tracks t "
            f"LEFT JOIN artists ar ON ar.id = t.artist_id WHERE t.{column} IN ({marks})"),
            {f"i{k}": v for k, v in enumerate(part)})).all()
    place = {v: k for k, v in enumerate(ids)}
    found.sort(key=lambda r: (place[r[4]], r[3] or "", r[5] or 0, r[6] or 0, r[1] or ""))
    return [{"id": r[0], "title": r[1], "artist": r[2], "album_id": r[3]} for r in found[:limit]]


# --- artist web ---------------------------------------------------------------

_NOT_AN_ARTIST = {"various artists", "various", "unknown", "unknown artist", "[unknown]", "va"}
# Listening is mostly shuffled, so two artists rarely follow each other directly.
TOGETHER_WITHIN = 6
_sound_cache: dict = {}


def _centres(rows: list[tuple]) -> tuple[list[str], np.ndarray]:
    """One sound per artist: the middle of their songs, against the library's middle."""
    dim = Counter(len(b) for _, b in rows).most_common(1)[0][0]
    rows = [r for r in rows if len(r[1]) == dim]
    mat = np.nan_to_num(np.stack([np.frombuffer(b, dtype=np.float32) for _, b in rows]))
    mat = mat / np.maximum(np.linalg.norm(mat, axis=1, keepdims=True), 1e-9)
    mat = mat - mat.mean(axis=0)
    names = sorted({a for a, _ in rows})
    place = {a: k for k, a in enumerate(names)}
    who = np.array([place[a] for a, _ in rows])
    total = np.zeros((len(names), mat.shape[1]), dtype=np.float64)
    np.add.at(total, who, mat)
    return names, total / np.maximum(np.linalg.norm(total, axis=1, keepdims=True), 1e-9)


async def artist_web(db: AsyncSession, user_id: str | None = None, limit: int = 300, near: int = 3) -> dict:
    """The artists you play or own most, linked to those that sound alike and to those
    you play within a few songs of them."""
    if user_id:
        join, plays, last = ("LEFT JOIN user_track_stats s ON s.track_id = t.id AND s.user_id = :uid",
                             "s.play_count", "s.last_played_at")
        params = {"uid": user_id}
    else:
        join, plays, last, params = "", "t.play_count", "t.last_played_at", {}
    rows = (await db.execute(text(
        f"SELECT ar.id, ar.name, COUNT(t.id), SUM(COALESCE({plays}, 0)), MAX({last}) FROM artists ar "
        f"JOIN tracks t ON t.artist_id = ar.id {join} GROUP BY ar.id HAVING COUNT(t.id) >= 3"), params)).all()
    rows = [r for r in rows if (r[1] or "").strip().lower() not in _NOT_AN_ARTIST]
    rows.sort(key=lambda r: (-(math.log1p(r[3] or 0) + math.log1p(r[2])), r[1]))
    rows = rows[:limit]
    chosen = {r[0]: k for k, r in enumerate(rows)}
    if not chosen:
        return {"nodes": [], "links": []}

    genres: dict[str, Counter] = {}
    for a, g in (await db.execute(text("SELECT artist_id, genre FROM tracks WHERE genre IS NOT NULL"))).all():
        if a in chosen:
            genres.setdefault(a, Counter())[genre_family(g)] += 1

    size = (await db.execute(text("SELECT COUNT(*), MAX(created_at) FROM track_embeddings"))).one()
    if _sound_cache.get("key") != tuple(size):
        emb = (await db.execute(text(
            "SELECT t.artist_id, e.embedding FROM track_embeddings e JOIN tracks t ON t.id = e.track_id "
            "WHERE t.artist_id IS NOT NULL"))).all()
        names, mat = await asyncio.to_thread(_centres, [tuple(r) for r in emb]) if emb else ([], np.zeros((0, 1)))
        _sound_cache.update(key=tuple(size), names=names, mat=mat)
    where = {a: k for k, a in enumerate(_sound_cache["names"])}
    have = [a for a in chosen if a in where]
    links: dict[tuple[int, int], dict] = {}

    def link(a: int, b: int) -> dict:
        return links.setdefault((min(a, b), max(a, b)), {"sound": 0.0, "together": 0})

    if len(have) > 1:
        m = _sound_cache["mat"][[where[a] for a in have]]
        sim = m @ m.T
        np.fill_diagonal(sim, -1)
        for i, a in enumerate(have):
            for j in np.argsort(-sim[i])[:near]:
                if sim[i, j] > 0.25:
                    link(chosen[a], chosen[have[j]])["sound"] = round(float(sim[i, j]), 3)

    artist_of = dict((await db.execute(text("SELECT id, artist_id FROM tracks WHERE artist_id IS NOT NULL"))).all())
    together: Counter = Counter()
    recent: list = []  # the artists of the last few songs in this session
    before = None
    for tid, at, *_ in await _plays(db, user_id):
        t = _utc(at)
        if before is None or t is None or t - before > SESSION_GAP:
            recent = []
        before = t
        a = chosen.get(artist_of.get(tid))
        for b in {b for b in recent if b is not None and a is not None and b != a}:
            together[(min(a, b), max(a, b))] += 1
        recent = (recent + [a])[-TOGETHER_WITHIN:]
    for (a, b), n in together.items():
        if n >= 2:
            link(a, b)["together"] = n
    return {
        "nodes": [{"id": r[0], "name": r[1], "tracks": r[2], "plays": r[3] or 0, "last_played": _iso(r[4]),
                   "family": genres[r[0]].most_common(1)[0][0] if r[0] in genres else "Unknown"} for r in rows],
        "links": [{"a": a, "b": b, **v} for (a, b), v in links.items()],
    }
