"""Apple Music most-played RSS feed and the iTunes Search API (no key).

- Most played: rss.marketingtools.apple.com/api/v2/{cc}/music/most-played/{n}/songs.json
  (per country, n in 10/25/50/100; the old rss.applemarketingtools.com host 301s here).
- iTunes Search: itunes.apple.com/search, about 20 calls a minute, so it is paced at 3 s.
Terms: promotional use of store content; we only read names and artwork for discovery.
"""
from __future__ import annotations

from backend.config import get_settings
from backend.services.sources import SourceClient

RSS_BASE = "https://rss.marketingtools.apple.com/api/v2"
SEARCH_URL = "https://itunes.apple.com/search"
FEED_SIZES = (10, 25, 50, 100)

_rss = SourceClient("apple-rss", min_interval=1.0, max_entries=50, timeout=8.0)
_search = SourceClient("itunes", min_interval=3.0, max_entries=1000)


def _ttl() -> float:
    return get_settings().music_data.cache_hours * 3600


def _big_art(url: str, size: int = 600) -> str:
    return url.replace("100x100bb", f"{size}x{size}bb") if url else ""


async def most_played(country: str = "US", limit: int = 100) -> list[dict]:
    """Apple Music most-played songs for one country, in chart order:
    [{name, artist, position, apple_id, cover_url, genres, release_date, url, source}]."""
    n = next((s for s in FEED_SIZES if s >= limit), FEED_SIZES[-1])
    cc = (country or "us").lower()
    data = await _rss.request_json("GET", f"{RSS_BASE}/{cc}/music/most-played/{n}/songs.json",
                                   ttl_s=min(_ttl(), 6 * 3600))
    rows = ((data or {}).get("feed") or {}).get("results") or []
    out = []
    for i, r in enumerate(rows, 1):
        if not r.get("name") or not r.get("artistName"):
            continue
        out.append({
            "name": r["name"],
            "artist": r["artistName"],
            "position": i,
            "apple_id": r.get("id"),
            "cover_url": _big_art(r.get("artworkUrl100", "")),
            "genres": [g.get("name") for g in r.get("genres") or [] if g.get("name") and g.get("name") != "Music"],
            "release_date": r.get("releaseDate") or "",
            "url": r.get("url") or "",
            "country": cc.upper(),
            "source": "apple",
        })
    return out[:limit]


async def itunes_search(term: str, entity: str = "song", limit: int = 25, country: str = "US") -> list[dict]:
    """iTunes Search (good for remixes and alternate versions):
    [{name, artist, album, duration_ms, cover_url, preview_url, apple_id, genre, url, source}]."""
    if not term:
        return []
    data = await _search.request_json("GET", SEARCH_URL, params={
        "term": term, "entity": entity, "media": "music", "limit": min(max(limit, 1), 200),
        "country": country,
    }, ttl_s=_ttl())
    out = []
    for r in (data or {}).get("results") or []:
        name = r.get("trackName") or r.get("collectionName") or ""
        if not name or not r.get("artistName"):
            continue
        out.append({
            "name": name,
            "artist": r["artistName"],
            "album": r.get("collectionName") or "",
            "duration_ms": int(r.get("trackTimeMillis") or 0),
            "cover_url": _big_art(r.get("artworkUrl100", "")),
            "preview_url": r.get("previewUrl") or "",
            "apple_id": r.get("trackId") or r.get("collectionId"),
            "genre": r.get("primaryGenreName") or "",
            "url": r.get("trackViewUrl") or r.get("collectionViewUrl") or "",
            "source": "itunes",
        })
    return out[:limit]
