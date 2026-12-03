"""MusicBrainz web service v2: MBIDs, ISRCs, genres and tags, Wikidata/Wikipedia links.

Rate limit: 1 request per second per IP with a meaningful User-Agent (ours names the
software and its public repo, never the person running it). Data is CC0.
"""
from __future__ import annotations

from backend.config import get_settings
from backend.services.sources import SourceClient, _fold, norm_title, same_artist

BASE = "https://musicbrainz.org/ws/2"

_src = SourceClient("musicbrainz", min_interval=1.05, max_entries=3000, retry_statuses=(429, 503))


def _ttl() -> float:
    return get_settings().music_data.cache_hours * 3600


async def _get(path: str, params: dict):
    return await _src.request_json("GET", BASE + path, params={**params, "fmt": "json"}, ttl_s=_ttl())


def _q(s: str) -> str:
    """A Lucene phrase: escape backslashes and quotes."""
    return '"' + (s or "").replace("\\", "\\\\").replace('"', '\\"') + '"'


def _names(items) -> list[str]:
    """Genre/tag names, most-voted first."""
    rows = sorted((i for i in items or [] if i.get("name")), key=lambda i: -int(i.get("count") or 0))
    return [i["name"] for i in rows]


def _credit(rec: dict) -> tuple[str, str]:
    """(artist credit as printed, first artist's MBID)."""
    credit = rec.get("artist-credit") or []
    name = "".join((c.get("name") or (c.get("artist") or {}).get("name", "")) + (c.get("joinphrase") or "")
                   for c in credit)
    mbid = ((credit[0].get("artist") or {}).get("id") or "") if credit else ""
    return name, mbid


async def search_artist(name: str) -> dict | None:
    """Best artist match: {mbid, name, score, disambiguation}, or None."""
    if not name:
        return None
    data = await _get("/artist", {"query": f"artist:{_q(name)}", "limit": 5})
    rows = (data or {}).get("artists") or []
    if not rows:
        return None
    want = _fold(name)
    exact = [a for a in rows if _fold(a.get("name", "")) == want]
    best = exact[0] if exact else rows[0]
    if not exact and int(best.get("score") or 0) < 90:
        return None
    return {"mbid": best.get("id", ""), "name": best.get("name", ""),
            "score": int(best.get("score") or 0), "disambiguation": best.get("disambiguation", "")}


async def artist_lookup(mbid: str) -> dict | None:
    """{mbid, name, genres, tags, wikidata_url, wikipedia_url, urls{type: url}}."""
    if not mbid:
        return None
    data = await _get(f"/artist/{mbid}", {"inc": "genres+tags+url-rels"})
    if not isinstance(data, dict) or not data.get("id"):
        return None
    urls: dict[str, str] = {}
    for rel in data.get("relations") or []:
        res = (rel.get("url") or {}).get("resource")
        if res and rel.get("type") and rel["type"] not in urls:
            urls[rel["type"]] = res
    return {
        "mbid": data["id"],
        "name": data.get("name", ""),
        "genres": _names(data.get("genres")),
        "tags": _names(data.get("tags")),
        "wikidata_url": urls.get("wikidata", ""),
        "wikipedia_url": urls.get("wikipedia", ""),
        "urls": urls,
    }


def _recording(rec: dict) -> dict:
    artist, artist_mbid = _credit(rec)
    return {
        "mbid": rec.get("id", ""),
        "title": rec.get("title", ""),
        "artist": artist,
        "artist_mbid": artist_mbid,
        "length_ms": int(rec.get("length") or 0),
        "score": int(rec.get("score") or 0),
        "isrcs": list(rec.get("isrcs") or []),
        "genres": _names(rec.get("genres")),
        "tags": _names(rec.get("tags")),
        "releases": [{"mbid": r.get("id", ""), "title": r.get("title", "")} for r in rec.get("releases") or []],
    }


async def search_recording(artist: str, title: str, limit: int = 10) -> list[dict]:
    """Recordings matching artist+title, best first, only those whose names really match.
    Note: the top hit is often not the canonical recording ListenBrainz knows."""
    if not artist or not title:
        return []
    data = await _get("/recording", {"query": f"recording:{_q(title)} AND artist:{_q(artist)}",
                                     "limit": limit})
    out = [_recording(r) for r in (data or {}).get("recordings") or []]
    want = norm_title(title)
    return [r for r in out if norm_title(r["title"]) == want and same_artist(r["artist"], artist)]


async def recording_lookup(mbid: str) -> dict | None:
    """{mbid, title, artist, artist_mbid, length_ms, isrcs, genres, tags, releases}."""
    if not mbid:
        return None
    data = await _get(f"/recording/{mbid}", {"inc": "isrcs+genres+tags+artist-credits+releases"})
    if not isinstance(data, dict) or not data.get("id"):
        return None
    return _recording(data)


async def recordings_by_isrc(isrc: str) -> list[dict]:
    """Recordings carrying an ISRC (the join key from Deezer/Apple)."""
    if not isrc:
        return []
    data = await _get(f"/isrc/{isrc}", {"inc": "artist-credits"})
    return [_recording(r) for r in (data or {}).get("recordings") or []]
