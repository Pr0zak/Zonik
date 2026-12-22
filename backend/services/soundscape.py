"""Sound Atlas — project per-track CLAP embeddings into a stable 2D map.

Distance on the map ≈ how alike two tracks SOUND. The projection (PCA→t-SNE) is
computed once and cached in `track_projection`; the map endpoint serves it with
per-point metadata for coloring/tooltips. A text query is "located" on the map by
averaging the positions of its nearest-sounding tracks (t-SNE has no transform()).
"""
from __future__ import annotations

import asyncio
import logging
from datetime import datetime, timezone

import numpy as np
from sqlalchemy import select, text
from sqlalchemy.ext.asyncio import AsyncSession

from sqlalchemy.orm import selectinload

from backend.models.embedding import TrackEmbedding
from backend.models.track import Track
from backend.services.genres import genre_family

log = logging.getLogger(__name__)

MODEL = "clap-htsat-base/tsne-v1"

# Guards against overlapping recomputes (t-SNE is CPU-heavy, ~1-2 min for ~3k pts).
_computing = False


def is_computing() -> bool:
    return _computing


async def _ensure_table(db: AsyncSession) -> None:
    await db.execute(text(
        "CREATE TABLE IF NOT EXISTS track_projection ("
        "track_id TEXT PRIMARY KEY, x REAL NOT NULL, y REAL NOT NULL, "
        "model_version TEXT, computed_at TEXT)"
    ))


def _start_from(mat: np.ndarray, prev: np.ndarray) -> np.ndarray | None:
    """Starting positions for t-SNE from the last layout, so a rebuild with a few hundred
    new tracks leaves every area where it was. A new track starts among the three known
    tracks it sounds most like. None when too little of the library has a position."""
    known = ~np.isnan(prev[:, 0])
    if known.sum() < max(10, 0.2 * len(prev)):
        return None
    start = prev.astype(np.float64).copy()
    new = np.flatnonzero(~known)
    base, base_xy = mat[known], start[known]
    k = min(3, len(base))
    for i in range(0, len(new), 1000):
        part = new[i:i + 1000]
        # Squared distances without the per-row constant: only the order matters.
        d = (base ** 2).sum(axis=1)[None, :] - 2 * mat[part] @ base.T
        start[part] = base_xy[np.argpartition(d, k - 1, axis=1)[:, :k]].mean(axis=1)
    start -= start.mean(axis=0)
    return (start / (start[:, 0].std() or 1.0) * 1e-4).astype(np.float32)


def _turn_to_match(xy: np.ndarray, prev: np.ndarray) -> np.ndarray:
    """Rotate or mirror a layout onto the last one (t-SNE may turn it as a whole)."""
    known = ~np.isnan(prev[:, 0])
    a, b = xy[known], prev[known]
    u, _, vt = np.linalg.svd((a - a.mean(axis=0)).T @ (b - b.mean(axis=0)))
    return (xy - a.mean(axis=0)) @ (u @ vt)


def _project_sync(mat: np.ndarray, prev: np.ndarray | None = None) -> np.ndarray:
    """PCA→t-SNE to 2D, normalized to [0,1] per axis. Runs in a worker thread.
    ``prev`` holds each track's last position (NaN for a new one)."""
    from sklearn.manifold import TSNE
    n = mat.shape[0]
    # scikit-learn's t-SNE crashes the whole process on data with no spread or with NaN in it.
    mat = np.nan_to_num(mat)
    if not np.ptp(mat, axis=0).any():
        return np.full((n, 2), 0.5)
    # L2-normalize rows (CLAP lives in cosine space), then PCA-reduce to denoise + speed up.
    norms = np.linalg.norm(mat, axis=1, keepdims=True)
    mat = mat / np.where(norms == 0, 1.0, norms)
    if mat.shape[1] > 50 and n > 50:
        from sklearn.decomposition import PCA
        mat = PCA(n_components=50, random_state=42).fit_transform(mat)
    perplexity = float(min(40, max(5, n // 100)))
    start = _start_from(mat, prev) if prev is not None else None
    try:
        xy = TSNE(n_components=2, perplexity=perplexity, init="pca" if start is None else start,
                  random_state=42).fit_transform(mat)
    except Exception as e:
        log.warning("[soundscape] t-SNE failed (%s) — falling back to PCA", e)
        from sklearn.decomposition import PCA
        xy = PCA(n_components=2, random_state=42).fit_transform(mat)
    xy = np.asarray(xy, dtype=np.float64)
    if start is not None:
        xy = _turn_to_match(xy, prev)
    # Scale to the 0.5–99.5th percentile, not the extremes: a handful of stray
    # points otherwise shrink everything else into a clump in the middle.
    mn, mx = np.percentile(xy, 0.5, axis=0), np.percentile(xy, 99.5, axis=0)
    rng = np.where(mx - mn == 0, 1.0, mx - mn)
    return np.clip((xy - mn) / rng, 0.0, 1.0)


async def compute_soundscape(db: AsyncSession) -> dict:
    """(Re)compute the 2D projection for all embedded tracks and cache it."""
    global _computing
    if _computing:
        return {"status": "already_running"}
    _computing = True
    try:
        rows = (await db.execute(select(TrackEmbedding.track_id, TrackEmbedding.embedding))).all()
        await _ensure_table(db)
        last = {r[0]: (r[1], r[2]) for r in
                (await db.execute(text("SELECT track_id, x, y FROM track_projection"))).all()}
        await db.commit()  # no transaction stays open while the layout is worked out
        if len(rows) < 10:
            return {"points": 0, "error": "Not enough embedded tracks to map"}
        ids = [r[0] for r in rows]
        mat = np.stack([np.frombuffer(r[1], dtype=np.float32).astype(np.float32) for r in rows])
        log.info("[soundscape] projecting %d embeddings…", len(ids))
        nan = (np.nan, np.nan)
        prev = np.array([last.get(tid, nan) for tid in ids], dtype=np.float64)
        xy = await asyncio.to_thread(_project_sync, mat, prev)

        await db.execute(text("DELETE FROM track_projection"))
        now = datetime.now(timezone.utc).isoformat()
        params = [
            {"tid": ids[i], "x": float(xy[i, 0]), "y": float(xy[i, 1]), "mv": MODEL, "ca": now}
            for i in range(len(ids))
        ]
        # chunk inserts to keep statements small
        for i in range(0, len(params), 500):
            await db.execute(
                text("INSERT OR REPLACE INTO track_projection (track_id,x,y,model_version,computed_at) "
                     "VALUES (:tid,:x,:y,:mv,:ca)"),
                params[i:i + 500],
            )
        await db.commit()
        log.info("[soundscape] projected %d tracks", len(ids))
        return {"points": len(ids), "computed_at": now}
    finally:
        _computing = False


async def get_soundscape(db: AsyncSession) -> dict:
    """Serve the cached projection + per-point metadata as parallel arrays."""
    await _ensure_table(db)
    total = (await db.execute(text("SELECT COUNT(*) FROM tracks"))).scalar() or 0
    embedded = (await db.execute(text(
        "SELECT COUNT(*) FROM track_embeddings e JOIN tracks t ON t.id = e.track_id"
    ))).scalar() or 0
    rows = (await db.execute(text(
        "SELECT p.track_id, p.x, p.y, p.computed_at, t.title, ar.name, t.genre, "
        "       t.play_count, t.last_played_at, t.album_id, a.energy, COALESCE(t.skip_count, 0) "
        "FROM track_projection p "
        "JOIN tracks t ON t.id = p.track_id "
        "LEFT JOIN artists ar ON ar.id = t.artist_id "
        "LEFT JOIN track_analysis a ON a.track_id = p.track_id"
    ))).all()

    now = datetime.now(timezone.utc)
    ids, xs, ys, title, artist, genre, plays, recency, energy, album, skips = ([] for _ in range(11))
    for r in rows:
        ids.append(r[0]); xs.append(r[1]); ys.append(r[2])
        title.append(r[4]); artist.append(r[5]); genre.append(r[6])
        plays.append(r[7] or 0)
        # days since last play; null = never played
        if r[8]:
            try:
                lp = datetime.fromisoformat(str(r[8]))
                if lp.tzinfo is None:
                    lp = lp.replace(tzinfo=timezone.utc)
                recency.append(round((now - lp).total_seconds() / 86400, 1))
            except Exception:
                recency.append(None)
        else:
            recency.append(None)
        album.append(r[9])
        energy.append(round(r[10], 3) if r[10] is not None else None)
        skips.append(r[11])

    return {
        "model_version": MODEL,
        "computed_at": rows[0][3] if rows else None,
        "computing": _computing,
        "count": len(ids),
        "total_tracks": total,
        "embedded": embedded,
        "ids": ids, "x": xs, "y": ys,
        "title": title, "artist": artist, "genre": genre,
        "play_count": plays, "skip_count": skips, "recency_days": recency, "energy": energy, "album_id": album,
        "family": [genre_family(g) for g in genre],
    }


async def locate_text(db: AsyncSession, query: str, k: int = 12) -> dict:
    """Place a text query ('rainy lo-fi jazz') on the map by averaging the
    positions of its nearest-sounding tracks, and return those tracks."""
    from backend.services.embeddings import generate_text_embedding
    from backend.services.similarity import find_similar_tracks

    q = (query or "").strip()
    if not q:
        return {"error": "Empty query"}
    emb = generate_text_embedding(q)
    if not emb:
        return {"error": "Could not embed query (CLAP text model unavailable)"}

    sims = await find_similar_tracks(db, emb, limit=k)
    if not sims:
        return {"error": "No matches"}
    ids = [s["track_id"] for s in sims]
    await _ensure_table(db)
    placeholders = ",".join(f":id{i}" for i in range(len(ids)))
    pos = (await db.execute(
        text(f"SELECT track_id, x, y FROM track_projection WHERE track_id IN ({placeholders})"),
        {f"id{i}": ids[i] for i in range(len(ids))},
    )).all()
    if not pos:
        # Still useful for selection; there's just no spot on the atlas to pin.
        return {"x": None, "y": None, "query": q, "tracks": sims, "track_ids": []}
    px = sum(p[1] for p in pos) / len(pos)
    py = sum(p[2] for p in pos) / len(pos)
    return {"x": px, "y": py, "query": q, "tracks": sims, "track_ids": [p[0] for p in pos]}


async def sonic_path(db: AsyncSession, start_id: str, end_id: str, steps: int = 12) -> dict:
    """Build a queue that morphs from one track's sound to another's: walk a straight
    line through CLAP space and pick the nearest unused track at each step."""
    rows = (await db.execute(select(TrackEmbedding.track_id, TrackEmbedding.embedding))).all()
    if not rows:
        return {"error": "No embeddings available"}
    ids = [r[0] for r in rows]
    pos = {tid: k for k, tid in enumerate(ids)}
    if start_id not in pos or end_id not in pos:
        return {"error": "Start or destination track isn't analyzed yet (no embedding)"}

    mat = np.stack([np.frombuffer(r[1], dtype=np.float32).astype(np.float32) for r in rows])
    norms = np.linalg.norm(mat, axis=1, keepdims=True)
    matn = mat / np.where(norms == 0, 1.0, norms)
    a, b = matn[pos[start_id]], matn[pos[end_id]]

    used: set[str] = set()
    ordered: list[str] = []
    for s in range(steps + 1):
        t = s / steps
        interp = a * (1 - t) + b * t
        sims = matn @ interp
        for j in np.argsort(-sims):
            tid = ids[int(j)]
            if tid not in used:
                used.add(tid)
                ordered.append(tid)
                break

    tracks = (await db.execute(
        select(Track).options(selectinload(Track.artist)).where(Track.id.in_(ordered))
    )).scalars().all()
    tmap = {t.id: t for t in tracks}
    path = [{
        "track_id": tid,
        "title": tmap[tid].title if tid in tmap else None,
        "artist": (tmap[tid].artist.name if tmap[tid].artist else None) if tid in tmap else None,
        "album_id": tmap[tid].album_id if tid in tmap else None,
    } for tid in ordered]
    return {"path": path}
