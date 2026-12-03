"""Last.fm API service - read and write API with rate limiting."""
from __future__ import annotations

import asyncio
import hashlib
import logging
import time
import urllib.parse

import httpx

from backend.config import get_settings

log = logging.getLogger(__name__)

LASTFM_BASE = "https://ws.audioscrobbler.com/2.0/"

# Async rate limiter
_last_call: float = 0
_rate_lock = asyncio.Lock()

# Since 2026-12-01 Last.fm refuses every read method with error 33 "Pro Required" (HTTP 403)
# unless the API key's owner has a Pro subscription. Writes (scrobble, love) and auth still work.
# When a read comes back that way, reads stop for READ_BLOCK_RECHECK_S (no point sending hundreds
# of refused calls) and read_block_reason() tells callers and the health check why.
READ_BLOCK_RECHECK_S = 6 * 3600
PRO_REQUIRED_MESSAGE = (
    "Last.fm now needs a Pro subscription on the API key's account for chart, similar-track, "
    "tag and track-info data. Scrobbling still works."
)
_reads_blocked_until: float = 0.0
_reads_checked: bool = False


def _mark_reads_blocked() -> None:
    global _reads_blocked_until, _reads_checked
    if time.time() >= _reads_blocked_until:
        log.warning("Last.fm reads refused: error 33 Pro Required; pausing Last.fm reads for %d h",
                    READ_BLOCK_RECHECK_S // 3600)
    _reads_blocked_until = time.time() + READ_BLOCK_RECHECK_S
    _reads_checked = True


def reads_blocked() -> bool:
    """True while Last.fm is known to refuse reads (no network call)."""
    return time.time() < _reads_blocked_until


async def read_block_reason() -> str | None:
    """Why Last.fm reads can't be used right now, or None if they work (or no key is set).

    Probes once with a cheap call when the state is unknown or the pause has run out.
    """
    global _reads_checked, _reads_blocked_until
    if not get_settings().lastfm.api_key:
        return None
    if reads_blocked():
        return PRO_REQUIRED_MESSAGE
    # Unknown yet, or a pause that has run out: one cheap call settles it.
    if not _reads_checked or _reads_blocked_until:
        await lastfm_api("chart.getTopArtists", {"limit": "1"})
        _reads_checked = True
        if not reads_blocked():
            _reads_blocked_until = 0.0
    return PRO_REQUIRED_MESSAGE if reads_blocked() else None


def _is_pro_required(status_code: int, body: dict | None) -> bool:
    if isinstance(body, dict) and body.get("error") == 33:
        return True
    return status_code == 403 and isinstance(body, dict) and "pro required" in str(body.get("message", "")).lower()


# Persistent HTTP client (reuses TCP connections across calls)
_http_client: httpx.AsyncClient | None = None


def _get_http_client() -> httpx.AsyncClient:
    """Get or create the persistent Last.fm HTTP client."""
    global _http_client
    if _http_client is None or _http_client.is_closed:
        _http_client = httpx.AsyncClient(
            timeout=30,
            limits=httpx.Limits(max_connections=10, max_keepalive_connections=5),
        )
    return _http_client


async def _rate_limit(min_interval: float = 0.35):
    """Async rate limiter for Last.fm API."""
    global _last_call
    async with _rate_lock:
        now = time.time()
        wait = min_interval - (now - _last_call)
        if wait > 0:
            await asyncio.sleep(wait)
        _last_call = time.time()


async def lastfm_api(method: str, params: dict | None = None) -> dict | None:
    """Make a Last.fm read API call. Returns None on any failure, and at once while reads are
    known to be refused (see read_block_reason)."""
    if reads_blocked():
        return None
    await _rate_limit()
    settings = get_settings()
    p = {"method": method, "api_key": settings.lastfm.api_key, "format": "json"}
    if params:
        p.update(params)

    url = f"{LASTFM_BASE}?{urllib.parse.urlencode(p)}"

    try:
        client = _get_http_client()
        resp = await client.get(url)
        if resp.status_code == 429:
            log.warning("Last.fm rate limited, backing off 5s")
            await asyncio.sleep(5)
            return None
        try:
            body = resp.json()
        except ValueError:
            body = None
        if _is_pro_required(resp.status_code, body):
            _mark_reads_blocked()
            return None
        if resp.status_code != 200:
            return None
        return body
    except Exception as e:
        log.warning(f"Last.fm API error: {e}")
        return None


def _api_sig(params: dict) -> str:
    """Generate Last.fm API method signature for write calls."""
    settings = get_settings()
    sorted_params = sorted(params.items())
    sig_string = "".join(f"{k}{v}" for k, v in sorted_params) + settings.lastfm.write_api_secret
    return hashlib.md5(sig_string.encode()).hexdigest()


async def lastfm_write(method: str, params: dict, session_key: str) -> dict:
    """Make an authenticated Last.fm write API call (POST, returns XML)."""
    await _rate_limit()
    settings = get_settings()
    p = dict(params)
    p["method"] = method
    p["api_key"] = settings.lastfm.write_api_key
    p["sk"] = session_key
    p["api_sig"] = _api_sig(p)

    data = urllib.parse.urlencode(p).encode()

    try:
        client = _get_http_client()
        resp = await client.post(LASTFM_BASE, content=data,
                                 headers={"Content-Type": "application/x-www-form-urlencoded"})
        body = resp.text
        if 'status="ok"' in body:
            return {"status": "ok"}
        return {"error": True, "message": body[:200]}
    except Exception as e:
        return {"error": True, "message": str(e)}


# --- High-level API methods ---

async def get_top_tracks(limit: int = 50, page: int = 1) -> list[dict]:
    """Get Last.fm global top tracks chart."""
    data = await lastfm_api("chart.getTopTracks", {"limit": str(limit), "page": str(page)})
    if not data or "tracks" not in data:
        return []
    tracks = data["tracks"].get("track", [])
    return [
        {
            "name": t.get("name", ""),
            "artist": t.get("artist", {}).get("name", ""),
            "playcount": int(t.get("playcount", 0)),
            "listeners": int(t.get("listeners", 0)),
            "url": t.get("url", ""),
        }
        for t in tracks
    ]


async def search_tracks(query: str, limit: int = 30) -> list[dict]:
    """Search for tracks on Last.fm."""
    data = await lastfm_api("track.search", {"track": query, "limit": str(limit)})
    if not data or "results" not in data:
        return []
    matches = data["results"].get("trackmatches", {}).get("track", [])
    return [
        {
            "name": t.get("name", ""),
            "artist": t.get("artist", ""),
            "listeners": int(t.get("listeners", 0)),
            "url": t.get("url", ""),
        }
        for t in matches
        if t.get("name") and t.get("artist")
    ]


async def get_artist_top_tracks(artist: str, limit: int = 20) -> list[dict]:
    """Get top tracks for an artist from Last.fm."""
    data = await lastfm_api("artist.getTopTracks", {"artist": artist, "limit": str(limit)})
    if not data or "toptracks" not in data:
        return []
    tracks = data["toptracks"].get("track", [])
    return [
        {
            "name": t.get("name", ""),
            "artist": t.get("artist", {}).get("name", artist),
            "playcount": int(t.get("playcount", 0)),
            "listeners": int(t.get("listeners", 0)),
        }
        for t in tracks
    ]


async def get_similar_tracks(artist: str, track: str, limit: int = 20) -> list[dict]:
    """Get tracks similar to a given track."""
    data = await lastfm_api("track.getSimilar", {
        "artist": artist, "track": track, "limit": str(limit),
    })
    if not data or "similartracks" not in data:
        return []
    tracks = data["similartracks"].get("track", [])
    return [
        {
            "name": t.get("name", ""),
            "artist": t.get("artist", {}).get("name", ""),
            "match": float(t.get("match", 0)),
        }
        for t in tracks
    ]


async def get_similar_artists(artist: str, limit: int = 20) -> list[dict]:
    """Get artists similar to a given artist."""
    data = await lastfm_api("artist.getSimilar", {"artist": artist, "limit": str(limit)})
    if not data or "similarartists" not in data:
        return []
    artists = data["similarartists"].get("artist", [])
    return [
        {
            "name": a.get("name", ""),
            "match": float(a.get("match", 0)),
            "url": a.get("url", ""),
        }
        for a in artists
    ]


async def get_artist_top_albums(artist: str, limit: int = 10) -> list[dict]:
    """Get top albums for an artist."""
    data = await lastfm_api("artist.getTopAlbums", {"artist": artist, "limit": str(limit)})
    if not data or "topalbums" not in data:
        return []
    albums = data["topalbums"].get("album", [])
    return [
        {
            "name": a.get("name", ""),
            "artist": a.get("artist", {}).get("name", ""),
            "playcount": int(a.get("playcount", 0)),
            "image": next((i["#text"] for i in a.get("image", []) if i.get("size") == "large"), ""),
        }
        for a in albums
    ]


async def get_track_info(artist: str, track: str) -> dict | None:
    """Get detailed track info from Last.fm."""
    data = await lastfm_api("track.getInfo", {"artist": artist, "track": track})
    if not data or "track" not in data:
        return None
    t = data["track"]
    tags = [tag.get("name", "") for tag in t.get("toptags", {}).get("tag", [])]
    return {
        "name": t.get("name", ""),
        "artist": t.get("artist", {}).get("name", ""),
        "album": t.get("album", {}).get("title", "") if t.get("album") else "",
        "duration_ms": int(t.get("duration", 0)),
        "listeners": int(t.get("listeners", 0)),
        "playcount": int(t.get("playcount", 0)),
        "tags": tags,
        "url": t.get("url", ""),
        "mbid": t.get("mbid", ""),
    }


async def get_artist_info(artist: str) -> dict | None:
    """Get detailed artist info from Last.fm."""
    data = await lastfm_api("artist.getInfo", {"artist": artist})
    if not data or "artist" not in data:
        return None
    a = data["artist"]
    tags = [tag.get("name", "") for tag in a.get("tags", {}).get("tag", [])]
    return {
        "name": a.get("name", ""),
        "mbid": a.get("mbid", ""),
        "url": a.get("url", ""),
        "listeners": int(a.get("stats", {}).get("listeners", 0)),
        "playcount": int(a.get("stats", {}).get("playcount", 0)),
        "tags": tags,
        "bio": a.get("bio", {}).get("summary", ""),
        "similar": [s.get("name", "") for s in a.get("similar", {}).get("artist", [])],
        "image": next((i["#text"] for i in a.get("image", []) if i.get("size") == "large"), ""),
    }


async def love_track(artist: str, track: str, session_key: str) -> dict:
    """Love a track on Last.fm."""
    return await lastfm_write("track.love", {"artist": artist, "track": track}, session_key)


async def unlove_track(artist: str, track: str, session_key: str) -> dict:
    """Unlove a track on Last.fm."""
    return await lastfm_write("track.unlove", {"artist": artist, "track": track}, session_key)


async def scrobble_track(artist: str, track: str, timestamp: int, session_key: str, album: str = "") -> dict:
    """Scrobble a track to Last.fm."""
    params = {"artist": artist, "track": track, "timestamp": str(timestamp)}
    if album:
        params["album"] = album
    return await lastfm_write("track.scrobble", params, session_key)


async def get_loved_tracks(username: str, limit: int = 1000) -> set[tuple[str, str]] | None:
    """Get all loved tracks from Last.fm as a set of (artist_lower, title_lower) tuples.

    None when the list couldn't be read (so a caller never mistakes a refused read for
    "nothing loved yet" and re-sends every favorite).
    """
    loved = set()
    page = 1
    while True:
        data = await lastfm_api("user.getLovedTracks", {
            "user": username, "limit": str(min(limit, 200)), "page": str(page),
        })
        if not data:
            if page == 1:
                return None
            break
        tracks = data.get("lovedtracks", {}).get("track", [])
        if not tracks:
            break
        if isinstance(tracks, dict):
            tracks = [tracks]
        for t in tracks:
            artist = t.get("artist", {}).get("name", "")
            title = t.get("name", "")
            if artist and title:
                loved.add((artist.lower(), title.lower()))
        total_pages = int(data.get("lovedtracks", {}).get("@attr", {}).get("totalPages", 1))
        if page >= total_pages:
            break
        page += 1
    return loved


async def get_user_top_artists(username: str, period: str = "6month", limit: int = 50) -> list[dict]:
    """Get user's top artists from Last.fm. period: overall, 7day, 1month, 3month, 6month, 12month."""
    data = await lastfm_api("user.getTopArtists", {
        "user": username, "period": period, "limit": str(limit),
    })
    if not data:
        return []
    artists = data.get("topartists", {}).get("artist", [])
    if isinstance(artists, dict):
        artists = [artists]
    return [
        {"name": a.get("name", ""), "playcount": int(a.get("playcount", 0))}
        for a in artists if a.get("name")
    ]


async def get_user_top_tracks(username: str, period: str = "6month", limit: int = 100) -> list[dict]:
    """Get user's top tracks from Last.fm. period: overall, 7day, 1month, 3month, 6month, 12month."""
    data = await lastfm_api("user.getTopTracks", {
        "user": username, "period": period, "limit": str(limit),
    })
    if not data:
        return []
    tracks = data.get("toptracks", {}).get("track", [])
    if isinstance(tracks, dict):
        tracks = [tracks]
    return [
        {
            "artist": t.get("artist", {}).get("name", ""),
            "title": t.get("name", ""),
            "playcount": int(t.get("playcount", 0)),
        }
        for t in tracks if t.get("name")
    ]
