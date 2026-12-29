"""Deezer public API (no key): search, charts, artist top/related/radio, track details.

Terms: private, non-commercial use; no local copy of Deezer content. So responses are
only held in a short in-memory cache (music_data.deezer_cache_hours, capped at 24 h) and
nothing is written to the database from here. Quota is about 50 requests per 5 s per IP;
we pace at 4/s. Charts follow the server's IP country.
"""
from __future__ import annotations

from backend.config import get_settings
from backend.services.sources import note_no_answer, SourceClient, norm_title, same_artist, _fold

BASE = "https://api.deezer.com"
MAX_TTL_S = 24 * 3600


def _body_error(data) -> str | None:
    # Deezer reports quota and query errors with HTTP 200 and an "error" object.
    if isinstance(data, dict) and isinstance(data.get("error"), dict):
        e = data["error"]
        if e.get("code") in (4, 700):  # over the quota, or busy: not an answer about the track
            note_no_answer()
        return f"{e.get('type', 'error')} code {e.get('code')}: {e.get('message', '')}"
    return None


_src = SourceClient("deezer", min_interval=0.25, max_entries=2000, body_error=_body_error)


def _ttl() -> float:
    hours = get_settings().music_data.deezer_cache_hours
    return max(0.0, min(hours * 3600, MAX_TTL_S))


async def _get(path: str, params: dict | None = None):
    return await _src.request_json("GET", BASE + path, params=params, ttl_s=_ttl())


def _track(t: dict) -> dict | None:
    artist = (t.get("artist") or {}).get("name") or ""
    title = t.get("title") or ""
    if not artist or not title:
        return None
    album = t.get("album") or {}
    dur = t.get("duration")
    return {
        "name": title,
        "artist": artist,
        "album": album.get("title") or "",
        "duration_ms": int(dur) * 1000 if dur else 0,
        "rank": int(t.get("rank") or 0),
        "deezer_id": t.get("id"),
        "artist_id": (t.get("artist") or {}).get("id"),
        "cover_url": album.get("cover_xl") or album.get("cover_big") or album.get("cover_medium") or "",
        "preview_url": t.get("preview") or "",
        "url": t.get("link") or "",
        "source": "deezer",
    }


def _tracks(data) -> list[dict]:
    if not isinstance(data, dict):
        return []
    out = []
    for t in data.get("data") or []:
        tr = _track(t)
        if tr:
            out.append(tr)
    return out


async def search_artist_full(name: str) -> dict | None:
    """Best artist match for a name: {id, name, picture_url, nb_fan, url}, or None."""
    if not name:
        return None
    data = await _get("/search/artist", {"q": name, "limit": 5})
    rows = (data or {}).get("data") or []
    if not rows:
        return None
    want = _fold(name)
    best = next((a for a in rows if _fold(a.get("name", "")) == want), rows[0])
    return {
        "id": best.get("id"),
        "name": best.get("name", ""),
        "picture_url": best.get("picture_xl") or best.get("picture_big") or "",
        "nb_fan": int(best.get("nb_fan") or 0),
        "url": best.get("link") or "",
    }


async def search_artist(name: str) -> int | None:
    a = await search_artist_full(name)
    return a["id"] if a else None


async def related_artists(name: str, limit: int = 20) -> list[dict]:
    """Up to 20 related artists in Deezer's order (no score): [{name, id, nb_fan, picture_url, url}]."""
    aid = await search_artist(name)
    if aid is None:
        return []
    data = await _get(f"/artist/{aid}/related", {"limit": limit})
    out = []
    for a in (data or {}).get("data") or []:
        if a.get("name"):
            out.append({"name": a["name"], "id": a.get("id"), "nb_fan": int(a.get("nb_fan") or 0),
                        "picture_url": a.get("picture_xl") or a.get("picture_big") or "",
                        "url": a.get("link") or ""})
    return out[:limit]


async def artist_top_tracks(name: str, limit: int = 50) -> list[dict]:
    aid = await search_artist(name)
    if aid is None:
        return []
    return _tracks(await _get(f"/artist/{aid}/top", {"limit": limit}))[:limit]


async def artist_radio(name: str, limit: int = 25) -> list[dict]:
    """Deezer's artist mix: the artist plus similar artists, unscored."""
    aid = await search_artist(name)
    if aid is None:
        return []
    return _tracks(await _get(f"/artist/{aid}/radio", {"limit": limit}))[:limit]


async def chart_tracks(limit: int = 100, genre_id: int = 0) -> list[dict]:
    """Deezer chart (country from the server's IP); genre_id 0 = all genres."""
    return _tracks(await _get(f"/chart/{genre_id}/tracks", {"limit": limit}))[:limit]


async def genres() -> list[dict]:
    """Deezer's ~28 broad chart genres: [{id, name}]."""
    data = await _get("/genre")
    return [{"id": g.get("id"), "name": g.get("name", "")} for g in (data or {}).get("data") or []]


def _plain(q: str) -> str:
    return " ".join((q or "").replace(" - ", " ").split())


async def search_tracks(query: str | None = None, *, artist: str | None = None,
                        track: str | None = None, limit: int = 25) -> list[dict]:
    """Track search. With artist+track it tries Deezer's field syntax first
    (artist:"X" track:"Y"), which is precise but often returns nothing, then plain text."""
    if artist and track:
        q = f'artist:"{artist.replace(chr(34), "")}" track:"{track.replace(chr(34), "")}"'
        rows = _tracks(await _get("/search", {"q": q, "limit": limit}))
        if rows:
            return rows[:limit]
        query = f"{artist} {track}"
    if not query:
        return []
    return _tracks(await _get("/search", {"q": _plain(query), "limit": limit}))[:limit]


def _best_match(rows: list[dict], artist: str, title: str) -> dict | None:
    want = norm_title(title)
    exact = [r for r in rows if same_artist(r["artist"], artist) and norm_title(r["name"]) == want]
    if not exact:
        return None
    # Prefer studio over live versions, then the most popular.
    studio = [r for r in exact if "live" not in r["name"].lower() or "live" in title.lower()]
    return max(studio or exact, key=lambda r: r["rank"])


async def track_lookup(artist: str, title: str) -> dict | None:
    """Best match for artist+title with details:
    {name, artist, album, duration_ms, cover_url, isrc, deezer_id, rank, bpm, release_date, preview_url}."""
    rows = await search_tracks(artist=artist, track=title, limit=10)
    hit = _best_match(rows, artist, title)
    if hit is None:
        rows = await search_tracks(f"{artist} {title}", limit=15)
        hit = _best_match(rows, artist, title)
    if hit is None:
        return None
    out = dict(hit, isrc="", bpm=0.0, release_date="")
    data = await _get(f"/track/{hit['deezer_id']}")
    if isinstance(data, dict):
        out["isrc"] = data.get("isrc") or ""
        out["bpm"] = float(data.get("bpm") or 0)
        out["release_date"] = data.get("release_date") or ""
        if data.get("duration"):
            out["duration_ms"] = int(data["duration"]) * 1000
        if data.get("rank"):
            out["rank"] = int(data["rank"])
    return out
