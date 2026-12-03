"""Multi-source cover art fetcher: Deezer > Cover Art Archive > iTunes.

Last.fm's album.getInfo fallback was dropped on 2026-12-03 (Last.fm reads need a Pro key
since 2026-12-01, and its images came from the same labels Deezer/iTunes already serve)."""
from __future__ import annotations

import hashlib
import logging
from pathlib import Path

import httpx

from backend.config import get_settings

log = logging.getLogger(__name__)


def _user_agent() -> str:
    from backend.services.sources import user_agent
    return user_agent()


async def fetch_cover_art(artist: str, album: str | None = None, track: str | None = None) -> bytes | None:
    """Try multiple sources to find cover art. Returns image bytes or None."""
    # Try Deezer first
    art = await _deezer_cover(artist, album, track)
    if art:
        return art

    # Try Cover Art Archive (MusicBrainz) if we have an album
    if album:
        art = await _coverartarchive_cover(artist, album)
        if art:
            return art

    # Try iTunes
    art = await _itunes_cover(artist, album, track)
    if art:
        return art

    return None


async def fetch_and_cache_cover(artist: str, album: str | None = None, track: str | None = None) -> str | None:
    """Fetch cover art and save to cache. Returns cached path or None."""
    art_data = await fetch_cover_art(artist, album, track)
    if not art_data:
        return None

    settings = get_settings()
    cache_dir = Path(settings.library.cover_cache_dir)
    cache_dir.mkdir(parents=True, exist_ok=True)

    art_hash = hashlib.md5(art_data).hexdigest()
    ext = "jpg"
    if art_data[:8] == b"\x89PNG\r\n\x1a\n":
        ext = "png"
    art_path = cache_dir / f"{art_hash}.{ext}"
    if not art_path.exists():
        art_path.write_bytes(art_data)

    return str(art_path)


async def _deezer_cover(artist: str, album: str | None, track: str | None) -> bytes | None:
    """Fetch cover from Deezer API."""
    try:
        async with httpx.AsyncClient(timeout=10) as client:
            # Plain text: Deezer's fielded syntax (artist:"..." album:"...")
            # returns no results even for exact names, so this lookup never
            # found anything. Plain search is fuzzy, so check the artist.
            from backend.services.library_match import norm_artist
            query = " ".join(filter(None, [artist, album or track]))
            resp = await client.get(
                "https://api.deezer.com/search",
                params={"q": query, "limit": 5},
            )
            if resp.status_code != 200:
                return None

            from backend.services.library_match import norm_title
            want = norm_artist(artist)
            by_artist = [
                t for t in resp.json().get("data", [])
                if norm_artist((t.get("artist") or {}).get("name", "")) == want
            ]
            # For an album cover, a hit from that album beats any song by the artist.
            want_album = norm_title(album) if album else None
            hit = next(
                (t for t in by_artist if want_album and norm_title((t.get("album") or {}).get("title", "")) == want_album),
                by_artist[0] if by_artist else None,
            )
            if not hit:
                return None

            # Get album cover (large)
            album_data = hit.get("album", {})
            cover_url = album_data.get("cover_xl") or album_data.get("cover_big") or album_data.get("cover_medium")
            if not cover_url:
                return None

            img_resp = await client.get(cover_url)
            if img_resp.status_code == 200 and len(img_resp.content) > 1000:
                return img_resp.content
    except Exception as e:
        log.debug(f"Deezer cover fetch failed: {e}")
    return None


async def _coverartarchive_cover(artist: str, album: str) -> bytes | None:
    """Fetch cover from MusicBrainz Cover Art Archive."""
    try:
        # The release search goes through the shared MusicBrainz client so it shares the
        # 1 request/second pacing (and User-Agent) with every other MusicBrainz call.
        from backend.services.sources import musicbrainz as mb
        data = await mb._get("/release", {
            "query": f"artist:{mb._q(artist)} AND release:{mb._q(album)}", "limit": 1,
        })
        releases = (data or {}).get("releases") or []
        if not releases:
            return None

        mbid = releases[0].get("id")
        if not mbid:
            return None

        async with httpx.AsyncClient(timeout=15, follow_redirects=True,
                                     headers={"User-Agent": _user_agent()}) as client:
            # Fetch cover from CAA
            img_resp = await client.get(f"https://coverartarchive.org/release/{mbid}/front-500")
            if img_resp.status_code == 200 and len(img_resp.content) > 1000:
                return img_resp.content
    except Exception as e:
        log.debug(f"Cover Art Archive fetch failed: {e}")
    return None


async def _itunes_cover(artist: str, album: str | None, track: str | None) -> bytes | None:
    """Fetch cover from iTunes Search API."""
    try:
        async with httpx.AsyncClient(timeout=10) as client:
            term = f"{artist} {album or track or ''}"
            resp = await client.get(
                "https://itunes.apple.com/search",
                params={"term": term, "media": "music", "limit": 1},
            )
            if resp.status_code != 200:
                return None

            results = resp.json().get("results", [])
            if not results:
                return None

            art_url = results[0].get("artworkUrl100", "")
            if not art_url:
                return None
            # Get higher resolution
            art_url = art_url.replace("100x100", "600x600")

            img_resp = await client.get(art_url)
            if img_resp.status_code == 200 and len(img_resp.content) > 1000:
                return img_resp.content
    except Exception as e:
        log.debug(f"iTunes cover fetch failed: {e}")
    return None
