"""Discovery API routes - top tracks, similar artists/tracks, remixes, Last.fm auth.

Reads come from backend/services/music_data (Deezer, Apple Music, iTunes, ListenBrainz,
MusicBrainz) since Last.fm made reads Pro-only on 2026-12-01; Last.fm is still used for
the account link (auth) and /top-albums."""
from __future__ import annotations

import asyncio
import hashlib
import random
import re
import time
from datetime import datetime, timedelta, timezone

import httpx
from fastapi import APIRouter, Depends, Query, Request
from pydantic import BaseModel
from sqlalchemy import select, or_, and_, func as sqfunc
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.orm import selectinload

from backend.config import get_settings
from backend.database import get_db
from backend.models.track import Track
from backend.models.artist import Artist
from backend.models.favorite import Favorite
from backend.models.recommendation import Recommendation
from backend.services import lastfm, music_data
from backend.services.soulseek import normalize_text
from backend.services.user_data import caller_id

router = APIRouter()

# In-memory cache for new-releases. Keyed by country.
# { country: { "data": <response dict>, "expires_at": <epoch seconds> } }
_NEW_RELEASES_CACHE: dict[str, dict] = {}
_NEW_RELEASES_TTL_SECONDS = 6 * 60 * 60  # 6 hours

# Deezer sourcing knobs. See _fetch_deezer_new_releases for why the charts are
# used instead of the (retired) editorial releases feed.
#
# The global chart (0) is dominated by mainstream pop, and its albums crowd out
# everything else. Fanning out across genre charts pulls in near-disjoint artist
# sets — rock/rap/jazz/R&B charts share almost no entries with chart 0 — which is
# what keeps the tab from becoming one artist's discography.
_DEEZER_GENRE_CHARTS = (
    0,    # All
    132,  # Pop
    116,  # Rap / Hip Hop
    152,  # Rock
    113,  # Dance / Electro
    165,  # R&B
    129,  # Jazz
    98,   # Classical
    464,  # Metal
    85,   # Alternative
)
_DEEZER_CHART_LIMIT = 15          # per genre chart
_DEEZER_RATE_LIMIT_PER_SEC = 8.0
_DEEZER_MAX_TRACKS_PER_ALBUM = 5  # cap so no single album floods the tab
_NEW_RELEASE_MAX_AGE_DAYS = 56    # 8 weeks
_NEW_RELEASE_MAX_ALBUMS = 40      # bounds response size after the date filter
_NEW_RELEASE_FALLBACK_ALBUMS = 12


# One library matcher for every caller — see backend/services/library_match.py.
from backend.services.library_match import (  # noqa: E402
    batch_library_match as _batch_library_match,
    norm_artist as _norm_artist,
    norm_title as _norm_title,
)


async def _fetch_spotify_new_releases(country: str) -> list[dict]:
    """Fetch Spotify new-releases expanded into per-album top tracks. Empty list
    if creds are missing or any HTTP step fails."""
    from backend.services.playlist_import import _spotify_get_token
    token = await _spotify_get_token()
    if not token:
        return []

    tracks: list[dict] = []
    try:
        async with httpx.AsyncClient(timeout=15) as client:
            headers = {"Authorization": f"Bearer {token}"}
            resp = await client.get(
                "https://api.spotify.com/v1/browse/new-releases",
                headers=headers,
                params={"country": country, "limit": 20},
            )
            resp.raise_for_status()
            albums = resp.json().get("albums", {}).get("items", []) or []

            sem = asyncio.Semaphore(5)

            async def fetch_album_tracks(album: dict) -> list[dict]:
                album_id = album.get("id")
                if not album_id:
                    return []
                async with sem:
                    try:
                        ar = await client.get(
                            f"https://api.spotify.com/v1/albums/{album_id}/tracks",
                            headers=headers,
                            params={"limit": 10},
                        )
                        ar.raise_for_status()
                        items = ar.json().get("items", []) or []
                    except Exception:
                        return []
                primary_artist = ", ".join(
                    a.get("name", "") for a in album.get("artists", []) if a.get("name")
                )
                images = album.get("images") or []
                cover_url = images[0]["url"] if images else None
                release_date = album.get("release_date") or ""
                year = release_date[:4] if release_date else None
                album_name = album.get("name", "")
                album_id_out = album.get("id", "")
                spotify_url = (album.get("external_urls") or {}).get("spotify")
                out = []
                for t in items:
                    track_artists = ", ".join(
                        a.get("name", "") for a in t.get("artists", []) if a.get("name")
                    ) or primary_artist
                    out.append({
                        "source": "spotify",
                        "track": t.get("name", ""),
                        "artist": track_artists,
                        "album": album_name,
                        "album_id": album_id_out,
                        "year": year,
                        "release_date": release_date,
                        "cover_url": cover_url,
                        "spotify_id": t.get("id", ""),
                        "spotify_url": (t.get("external_urls") or {}).get("spotify") or spotify_url,
                        "preview_url": t.get("preview_url"),
                        "duration_ms": t.get("duration_ms", 0),
                        "track_number": t.get("track_number"),
                    })
                return out

            results = await asyncio.gather(
                *[fetch_album_tracks(a) for a in albums], return_exceptions=True
            )
            for r in results:
                if isinstance(r, Exception):
                    continue
                tracks.extend(r)
    except httpx.HTTPError:
        return []
    return tracks


def _parse_release_date(value: str | None) -> datetime | None:
    """Parse Deezer's `YYYY-MM-DD` release_date. Returns None if absent/malformed."""
    if not value:
        return None
    try:
        return datetime.strptime(value[:10], "%Y-%m-%d").replace(tzinfo=timezone.utc)
    except ValueError:
        return None


class _RateLimiter:
    """Spaces outbound requests to stay under a per-second ceiling.

    Deezer allows roughly 50 requests / 5s per IP and signals a breach with
    HTTP 200 plus an `{"error": {...}}` body — so overrunning it fails *silently*
    rather than raising, and the caller sees a dict with no `release_date`.
    Measured against the deployed CT: 12 req/s draws quota errors on ~11% of
    calls, 9 req/s draws none. 8 leaves margin.
    """

    def __init__(self, rate_per_sec: float):
        self._interval = 1.0 / rate_per_sec
        self._next_at = 0.0
        self._lock: asyncio.Lock | None = None

    async def acquire(self) -> None:
        if self._lock is None:
            self._lock = asyncio.Lock()
        async with self._lock:
            start = max(time.monotonic(), self._next_at)
            self._next_at = start + self._interval
        delay = start - time.monotonic()
        if delay > 0:
            await asyncio.sleep(delay)


# Album metadata is immutable, so details are cached for the life of the process
# rather than on the 6h new-releases TTL. Only the first fetch pays the full
# rate-limited walk; later refreshes fetch just the albums new to the charts.
_DEEZER_ALBUM_CACHE: dict[int, dict] = {}
_DEEZER_ALBUM_CACHE_MAX = 2000


async def _fetch_deezer_album(
    client: httpx.AsyncClient, album_id: int, limiter: _RateLimiter
) -> dict | None:
    """Fetch one album's detail, honouring the rate limit and the process cache."""
    cached = _DEEZER_ALBUM_CACHE.get(album_id)
    if cached is not None:
        return cached

    for attempt in range(2):
        await limiter.acquire()
        try:
            resp = await client.get(f"https://api.deezer.com/album/{album_id}")
            resp.raise_for_status()
            data = resp.json()
        except Exception:
            return None
        # Quota breaches arrive as HTTP 200 + error body; back off and retry once.
        if not isinstance(data, dict) or data.get("error"):
            if attempt == 0:
                await asyncio.sleep(2.0)
                continue
            return None
        if len(_DEEZER_ALBUM_CACHE) >= _DEEZER_ALBUM_CACHE_MAX:
            _DEEZER_ALBUM_CACHE.clear()
        _DEEZER_ALBUM_CACHE[album_id] = data
        return data
    return None


async def _fetch_deezer_new_releases() -> list[dict]:
    """Fetch recent album drops from Deezer's album charts. No auth required.

    Deezer retired the `editorial/*/releases` feed it used to serve — it now
    answers HTTP 200 with an empty payload for every genre id, including 0 — so
    recent drops are sourced from the album charts instead and filtered down to
    releases inside `_NEW_RELEASE_MAX_AGE_DAYS`.

    Candidates are gathered across `_DEEZER_GENRE_CHARTS` rather than the global
    chart alone: chart 0 skews hard to mainstream pop, and a single artist's
    album can otherwise account for most of the tab. The genre charts return
    near-disjoint artist sets, so the union is far more varied.

    The chart payload carries no release date, so each deduped candidate needs
    one `album/{id}` detail call — which returns `release_date` *and* the
    embedded track list, so album expansion stays a single request. Those calls
    are paced by `_RateLimiter` and memoised in `_DEEZER_ALBUM_CACHE`, so only
    the first walk is slow; later refreshes fetch just the new chart entries.

    Caveat: charts are popularity-ranked, so this surfaces recent albums that
    are *charting* rather than every new release. If nothing falls inside the
    window (stale charts), the newest `_NEW_RELEASE_FALLBACK_ALBUMS` are used
    so the tab degrades to "most recent" instead of going empty.
    """
    limiter = _RateLimiter(_DEEZER_RATE_LIMIT_PER_SEC)
    try:
        async with httpx.AsyncClient(timeout=20) as client:

            async def fetch_chart(genre_id: int) -> list[dict]:
                await limiter.acquire()
                try:
                    cr = await client.get(
                        f"https://api.deezer.com/chart/{genre_id}/albums",
                        params={"limit": _DEEZER_CHART_LIMIT},
                    )
                    cr.raise_for_status()
                    data = cr.json()
                except Exception:
                    return []
                if not isinstance(data, dict) or data.get("error"):
                    return []
                return data.get("data", []) or []

            charts = await asyncio.gather(
                *[fetch_chart(g) for g in _DEEZER_GENRE_CHARTS],
                return_exceptions=True,
            )

            # Dedupe by album id — genre charts overlap at the edges, and the
            # same album must not cost two detail calls.
            candidate_ids: list[int] = []
            seen_ids: set[int] = set()
            for chart in charts:
                if isinstance(chart, Exception):
                    continue
                for entry in chart:
                    album_id = entry.get("id")
                    if album_id and album_id not in seen_ids:
                        seen_ids.add(album_id)
                        candidate_ids.append(album_id)

            if not candidate_ids:
                return []

            fetched = await asyncio.gather(
                *[_fetch_deezer_album(client, aid, limiter) for aid in candidate_ids],
                return_exceptions=True,
            )
    except httpx.HTTPError:
        return []

    dated: list[tuple[datetime, dict]] = []
    for album in fetched:
        if isinstance(album, Exception) or not album:
            continue
        released = _parse_release_date(album.get("release_date"))
        if released is None:
            continue
        dated.append((released, album))

    if not dated:
        return []

    dated.sort(key=lambda pair: pair[0], reverse=True)
    cutoff = datetime.now(timezone.utc) - timedelta(days=_NEW_RELEASE_MAX_AGE_DAYS)
    recent = [pair for pair in dated if pair[0] >= cutoff] or dated[:_NEW_RELEASE_FALLBACK_ALBUMS]
    recent = recent[:_NEW_RELEASE_MAX_ALBUMS]

    tracks: list[dict] = []
    for _released, album in recent:
        primary_artist = (album.get("artist") or {}).get("name", "")
        cover_url = (
            album.get("cover_xl") or album.get("cover_big")
            or album.get("cover_medium") or album.get("cover")
        )
        release_date = album.get("release_date") or ""
        year = release_date[:4] if release_date else None
        album_name = album.get("title", "")
        album_id_out = str(album.get("id", ""))
        deezer_url = album.get("link")
        items = ((album.get("tracks") or {}).get("data") or [])
        for position, t in enumerate(items[:_DEEZER_MAX_TRACKS_PER_ALBUM], start=1):
            artist_name = (t.get("artist") or {}).get("name", "") or primary_artist
            tracks.append({
                "source": "deezer",
                "track": t.get("title", ""),
                "artist": artist_name,
                "album": album_name,
                "album_id": album_id_out,
                "year": year,
                "release_date": release_date,
                "cover_url": cover_url,
                "deezer_id": str(t.get("id", "")),
                "deezer_url": t.get("link") or deezer_url,
                "preview_url": t.get("preview"),
                "duration_ms": (t.get("duration") or 0) * 1000,
                # Album-detail tracks carry no `track_position`; use ordinal.
                "track_number": position,
            })
    return tracks


async def _get_new_releases_raw(country: str) -> tuple[list[dict] | None, str | None, str | None]:
    """Cache-aware new-releases fetch — Deezer primary (no auth), Spotify optional
    secondary (if creds configured). Both run concurrently; results are merged
    and deduped on normalized (artist, title). Returns (tracks, fetched_at, error).
    Error is only set when BOTH sources return empty."""
    country = country.upper()
    now = time.time()
    cached = _NEW_RELEASES_CACHE.get(country)
    if cached and cached["expires_at"] > now:
        return [dict(t) for t in cached["tracks"]], cached["fetched_at"], None

    deezer_tracks, spotify_tracks = await asyncio.gather(
        _fetch_deezer_new_releases(),
        _fetch_spotify_new_releases(country),
        return_exceptions=False,
    )

    if not deezer_tracks and not spotify_tracks:
        return [], None, "No new releases — Deezer and Spotify both empty"

    merged: list[dict] = []
    seen: set[tuple[str, str]] = set()
    # Deezer first so its data wins on dedupe (always available, consistent).
    for t in list(deezer_tracks) + list(spotify_tracks):
        key = (_norm_artist(t.get("artist", "")), _norm_title(t.get("track", "")))
        if not key[0] and not key[1]:
            continue
        if key in seen:
            continue
        seen.add(key)
        merged.append(t)

    fetched_at = datetime.now(timezone.utc).isoformat()
    _NEW_RELEASES_CACHE[country] = {
        "tracks": [dict(t) for t in merged],
        "fetched_at": fetched_at,
        "expires_at": now + _NEW_RELEASES_TTL_SECONDS,
    }
    return merged, fetched_at, None


@router.get("/new-releases")
async def new_releases(
    country: str = Query("US", min_length=2, max_length=2),
    db: AsyncSession = Depends(get_db),
):
    """Return recent album drops expanded into per-album top tracks.

    Sourced from Deezer (no auth) with Spotify merged in when credentials are
    configured. Cached in-memory for 6h per-country to avoid hammering either.
    """
    country = country.upper()
    cached_hit = country in _NEW_RELEASES_CACHE and _NEW_RELEASES_CACHE[country]["expires_at"] > time.time()
    tracks, fetched_at, error = await _get_new_releases_raw(country)
    if error:
        return {
            "error": error,
            "tracks": [],
            "total": 0,
            "in_library": 0,
            "missing": 0,
        }
    await _batch_library_match(db, tracks, name_key="track")

    return {
        "tracks": tracks,
        "total": len(tracks),
        "in_library": sum(1 for t in tracks if t.get("in_library")),
        "missing": sum(1 for t in tracks if not t.get("in_library")),
        "fetched_at": fetched_at,
        "cached": cached_hit,
    }


_TAILORED_SOURCES = ("similar_track", "similar_artist", "tag")


@router.get("/weekly-radar")
async def weekly_radar(
    request: Request,
    mode: str = Query("tailored", pattern="^(tailored|general)$"),
    db: AsyncSession = Depends(get_db),
):
    """Return missing-tracks-to-grab for the Weekly Radar tab.

    Tailored: the caller's taste-driven pending recommendations from the recommender pipeline.
    General: broader discovery — new-releases + the top chart (music_data.chart_tracks:
    Deezer + Apple Music) filtered to tracks not yet in library.
    """
    fetched_at = datetime.now(timezone.utc).isoformat()

    if mode == "tailored":
        user_id = await caller_id(request, db)
        result = await db.execute(
            select(Recommendation)
            .where(
                Recommendation.status == "pending",
                Recommendation.source.in_(_TAILORED_SOURCES),
                (Recommendation.user_id == user_id) | Recommendation.user_id.is_(None),
            )
            .order_by(Recommendation.score.desc(), Recommendation.created_at.desc())
            .limit(50)
        )
        recs = result.scalars().all()

        if not recs:
            return {
                "mode": "tailored",
                "tracks": [],
                "total": 0,
                "in_library": 0,
                "missing": 0,
                "last_refreshed": None,
                "fetched_at": fetched_at,
                "message": "No taste-driven recommendations yet. Run the recommendation refresh on the Schedule page or click Regenerate.",
            }

        tracks: list[dict] = [
            {
                "id": r.id,
                "track": r.track,
                "artist": r.artist,
                "album": None,
                "year": None,
                "cover_url": r.image_url,
                "score": r.score,
                "source": r.source,
                "preview_url": r.preview_url,
            }
            for r in recs
        ]
        await _batch_library_match(db, tracks, name_key="track")

        last_refreshed = max((r.created_at for r in recs if r.created_at), default=None)
        last_refreshed_iso = last_refreshed.isoformat() if last_refreshed else None

        return {
            "mode": "tailored",
            "tracks": tracks,
            "total": len(tracks),
            "in_library": sum(1 for t in tracks if t.get("in_library")),
            "missing": sum(1 for t in tracks if not t.get("in_library")),
            "last_refreshed": last_refreshed_iso,
            "fetched_at": fetched_at,
        }

    # general mode — new-releases (cached) + top chart
    pool: list[dict] = []
    seen: set[tuple[str, str]] = set()

    def _add(track_name: str, artist_name: str, payload: dict) -> None:
        if not track_name or not artist_name:
            return
        key = (artist_name.lower(), track_name.lower())
        if key in seen:
            return
        seen.add(key)
        pool.append(payload)

    # new-releases — warm the cache on first General visit so the tab is
    # useful even before the New Releases tab has been opened.
    nr_tracks, _, _ = await _get_new_releases_raw("US")
    for raw in nr_tracks or []:
        t = raw.get("track") or ""
        a = raw.get("artist") or ""
        _add(t, a, {
            "track": t,
            "artist": a,
            "album": raw.get("album"),
            "year": raw.get("year"),
            "cover_url": raw.get("cover_url"),
            "source": "new_releases",
            "preview_url": raw.get("preview_url"),
        })

    # Top chart (Deezer + Apple Music)
    try:
        chart = await music_data.chart_tracks(limit=100, page=1)
    except Exception:
        chart = []
    for c in chart:
        t = c.get("name") or ""
        a = c.get("artist") or ""
        _add(t, a, {
            "track": t,
            "artist": a,
            "album": None,
            "year": None,
            "cover_url": c.get("image") or None,
            "source": "trending",
            "preview_url": c.get("preview_url") or None,
        })

    # Annotate library presence so we can drop anything already in library.
    await _batch_library_match(db, pool, name_key="track")
    missing = [t for t in pool if not t.get("in_library")]
    random.shuffle(missing)
    missing = missing[:50]

    out = {
        "mode": "general",
        "tracks": missing,
        "total": len(missing),
        "in_library": 0,
        "missing": len(missing),
        "last_refreshed": None,
        "fetched_at": fetched_at,
    }
    if not pool:
        out["message"] = "No new releases or chart data: Deezer and Apple Music did not answer."
    return out


@router.get("/top-tracks")
async def top_tracks(
    limit: int = Query(50, le=200),
    page: int = 1,
    db: AsyncSession = Depends(get_db),
):
    """Top tracks chart (Deezer + Apple Music via music_data.chart_tracks), annotated with
    library presence. `listeners` is Deezer's rank (0 for Apple-only entries)."""
    chart = await music_data.chart_tracks(limit=limit, page=page)
    await _batch_library_match(db, chart)

    out = {
        "tracks": chart,
        "total": len(chart),
        "in_library": sum(1 for t in chart if t.get("in_library")),
        "missing": sum(1 for t in chart if not t.get("in_library")),
    }
    if not chart:
        out["error"] = "No chart data: Deezer and Apple Music charts both returned nothing"
    return out


@router.get("/similar-tracks")
async def similar_tracks(
    request: Request,
    limit: int = Query(20, le=100),
    db: AsyncSession = Depends(get_db),
):
    """Get tracks similar to the caller's starred tracks (music_data.similar_tracks:
    ListenBrainz, Deezer artist radio as fallback)."""
    # Get starred tracks
    result = await db.execute(
        select(Favorite)
        .options(selectinload(Favorite.track).selectinload(Track.artist))
        .where(Favorite.track_id.isnot(None), Favorite.user_id == await caller_id(request, db))
        .limit(20)
    )
    favorites = result.scalars().all()

    similar = []
    seen: set[str] = set()

    for fav in favorites:
        if not fav.track or not fav.track.artist:
            continue
        artist_name = fav.track.artist.name
        track_name = fav.track.title

        tracks = await music_data.similar_tracks(artist_name, track_name, limit=5)
        for t in tracks:
            key = normalize_text(f"{t['artist']} {t['name']}")
            if key in seen:
                continue
            seen.add(key)
            t["source_track"] = track_name
            t["source_artist"] = artist_name
            similar.append(t)

        if len(similar) >= limit:
            break

    similar = similar[:limit]
    await _batch_library_match(db, similar)

    out = {
        "tracks": similar,
        "total": len(similar),
        "from_favorites": len(favorites),
    }
    if favorites and not similar:
        out["error"] = "No similar tracks from ListenBrainz or Deezer for your favorites"
    return out


@router.get("/similar-artists")
async def similar_artists(
    request: Request,
    limit: int = Query(20, le=100),
    db: AsyncSession = Depends(get_db),
):
    """Get artists similar to the caller's starred tracks (music_data.similar_artists:
    ListenBrainz + Deezer related artists)."""
    # Get unique artists from favorites
    result = await db.execute(
        select(Favorite)
        .options(selectinload(Favorite.track).selectinload(Track.artist))
        .where(Favorite.track_id.isnot(None), Favorite.user_id == await caller_id(request, db))
    )
    favorites = result.scalars().all()

    fav_artists: set[str] = set()
    for fav in favorites:
        if fav.track and fav.track.artist:
            fav_artists.add(fav.track.artist.name)

    # Get existing artist names in library
    lib_result = await db.execute(select(Artist.name))
    library_artists = {r[0].lower() for r in lib_result.all()}

    similar = []
    seen: set[str] = set()
    artist_scores: dict[str, float] = {}

    for artist_name in list(fav_artists)[:15]:
        artists = await music_data.similar_artists(artist_name, limit=10)
        for a in artists:
            key = a["name"].lower()
            if key in seen:
                artist_scores[key] = artist_scores.get(key, 0) + a["match"]
                continue
            seen.add(key)
            a["in_library"] = key in library_artists
            a["source_artist"] = artist_name
            artist_scores[key] = a["match"]
            similar.append(a)

    # Sort by cumulative match score
    similar.sort(key=lambda a: artist_scores.get(a["name"].lower(), 0), reverse=True)

    out = {
        "artists": similar[:limit],
        "total": len(similar),
        "from_favorites": len(fav_artists),
    }
    if fav_artists and not similar:
        out["error"] = "No similar artists from ListenBrainz or Deezer for your favorites"
    return out


@router.get("/search")
async def discovery_search(
    q: str = Query("", min_length=1),
    limit: int = Query(30, le=100),
    db: AsyncSession = Depends(get_db),
):
    """Search tracks (Deezer, iTunes fallback) plus the query as an artist's top tracks, and
    annotate with library presence."""
    # Try "Artist - Track" split first for artist top tracks
    parts = [p.strip() for p in q.split(" - ", 1)]
    if len(parts) == 2 and parts[0] and parts[1]:
        # Search for specific track + similar
        tracks = await music_data.search_tracks(q, limit=limit)
    else:
        # General search — combine track search + artist top tracks
        tracks = await music_data.search_tracks(q, limit=limit)
        # Also try as artist name for top tracks
        artist_tracks = await music_data.artist_top_tracks(q, limit=min(limit, 20))
        # Merge, avoiding duplicates
        seen = {normalize_text(f"{t['artist']} {t['name']}") for t in tracks}
        for t in artist_tracks:
            key = normalize_text(f"{t['artist']} {t['name']}")
            if key not in seen:
                seen.add(key)
                tracks.append(t)

    tracks = tracks[:limit]
    await _batch_library_match(db, tracks)

    return {
        "tracks": tracks,
        "total": len(tracks),
        "in_library": sum(1 for t in tracks if t.get("in_library")),
        "missing": sum(1 for t in tracks if not t.get("in_library")),
    }


@router.get("/top-albums")
async def discover_albums(
    artist: str,
    limit: int = Query(10, le=50),
):
    """Get top albums for an artist from Last.fm (still Last.fm; no frontend caller)."""
    albums = await lastfm.get_artist_top_albums(artist, limit=limit)
    return {"albums": albums}


@router.get("/track-info")
async def track_info(artist: str, track: str):
    """Detailed track info (music_data.track_info: Deezer + MusicBrainz/ListenBrainz)."""
    info = await music_data.track_info(artist, track)
    if not info:
        return {"error": "Track not found on Deezer or MusicBrainz"}
    return info


@router.get("/similar-by-track")
async def similar_by_track(
    artist: str,
    track: str,
    limit: int = Query(20, le=100),
    db: AsyncSession = Depends(get_db),
):
    """Tracks similar to a specific track (music_data.similar_tracks: ListenBrainz, Deezer
    artist radio as fallback; `source` says which), annotated with library status."""
    similar = await music_data.similar_tracks(artist, track, limit=limit)
    await _batch_library_match(db, similar)

    out = {
        "tracks": similar[:limit],
        "source_artist": artist,
        "source_track": track,
    }
    if not similar:
        out["error"] = "No similar tracks from ListenBrainz or Deezer"
    return out


@router.get("/remixes")
async def find_remixes(
    artist: str,
    track: str,
    limit: int = Query(30, le=100),
    db: AsyncSession = Depends(get_db),
):
    """Find remixes, dubs, and edits of a track via Deezer + iTunes search."""
    from backend.services.remix_discovery import find_remixes as _find_remixes

    stats = {"raw_results": 0}
    remixes = await _find_remixes(artist, track, limit=limit, stats=stats)
    await _batch_library_match(db, remixes)

    out = {
        "remixes": remixes,
        "source_artist": artist,
        "source_track": track,
    }
    if not stats["raw_results"]:
        out["error"] = "Deezer and iTunes search returned nothing"
    return out


@router.get("/remix-suggestions")
async def remix_suggestions(
    request: Request,
    source: str = Query("popular", pattern="^(popular|favorites|random)$"),
    tracks_to_scan: int = Query(20, le=50),
    limit: int = Query(50, le=200),
    db: AsyncSession = Depends(get_db),
):
    """Find remixes across multiple library tracks for bulk discovery. "favorites" and
    "popular" are the caller's stars and most-played tracks."""
    import asyncio
    from backend.models.user_track_stats import UserTrackStats
    from backend.services.remix_discovery import find_remixes as _find_remixes

    user_id = await caller_id(request, db)
    # Pick source tracks
    if source == "favorites":
        result = await db.execute(
            select(Track).options(selectinload(Track.artist))
            .join(Favorite, Favorite.track_id == Track.id)
            .where(Favorite.user_id == user_id)
            .order_by(sqfunc.random())
            .limit(tracks_to_scan)
        )
    elif source == "popular":
        result = await db.execute(
            select(Track).options(selectinload(Track.artist))
            .join(UserTrackStats, UserTrackStats.track_id == Track.id)
            .where(UserTrackStats.user_id == user_id, UserTrackStats.play_count > 0)
            .order_by(UserTrackStats.play_count.desc())
            .limit(tracks_to_scan)
        )
    else:  # random
        result = await db.execute(
            select(Track).options(selectinload(Track.artist))
            .order_by(sqfunc.random())
            .limit(tracks_to_scan)
        )
    source_tracks = result.scalars().all()

    # Rate-limited remix search
    sem = asyncio.Semaphore(3)
    all_remixes = []
    seen: set[str] = set()
    stats = {"raw_results": 0}

    async def scan_one(t):
        if not t.artist:
            return []
        async with sem:
            return await _find_remixes(t.artist.name, t.title, limit=5, stats=stats)

    tasks = [scan_one(t) for t in source_tracks]
    results = await asyncio.gather(*tasks, return_exceptions=True)

    for t, remix_list in zip(source_tracks, results):
        if isinstance(remix_list, Exception):
            continue
        for r in remix_list:
            key = normalize_text(f"{r['artist']} {r['name']}")
            if key in seen:
                continue
            seen.add(key)
            r["source_track"] = t.title
            r["source_artist"] = t.artist.name if t.artist else ""
            all_remixes.append(r)
            if len(all_remixes) >= limit:
                break
        if len(all_remixes) >= limit:
            break

    all_remixes = all_remixes[:limit]
    await _batch_library_match(db, all_remixes)

    out = {
        "remixes": all_remixes,
        "source_tracks_scanned": len(source_tracks),
    }
    if source_tracks and not stats["raw_results"]:
        out["error"] = "Deezer and iTunes search returned nothing"
    return out


@router.get("/artist-info")
async def artist_info(artist: str):
    """Detailed artist info (music_data.artist_info: MusicBrainz + Deezer; `bio` is None)."""
    info = await music_data.artist_info(artist)
    if not info:
        return {"error": "Artist not found on MusicBrainz or Deezer"}
    return info


# --- Last.fm Authentication ---

@router.get("/lastfm/auth-url")
async def lastfm_auth_url(request: Request):
    """Get the Last.fm auth URL for the user to visit."""
    settings = get_settings()
    api_key = settings.lastfm.write_api_key
    if not api_key:
        return {"error": "Last.fm write API key not configured"}
    # Build callback URL so Last.fm redirects back automatically
    cb = f"{request.base_url}api/discovery/lastfm/callback"
    return {"url": f"https://www.last.fm/api/auth/?api_key={api_key}&cb={cb}"}


@router.get("/lastfm/callback")
async def lastfm_callback(token: str, request: Request):
    """Exchange a Last.fm auth token for a session key."""
    from fastapi.responses import RedirectResponse
    settings = get_settings()
    api_key = settings.lastfm.write_api_key
    secret = settings.lastfm.write_api_secret

    if not api_key or not secret:
        return {"error": "Last.fm write credentials not configured"}

    params = {
        "method": "auth.getSession",
        "api_key": api_key,
        "token": token,
    }
    sig_string = "".join(f"{k}{v}" for k, v in sorted(params.items())) + secret
    params["api_sig"] = hashlib.md5(sig_string.encode()).hexdigest()
    params["format"] = "json"

    import httpx
    async with httpx.AsyncClient(timeout=10) as client:
        resp = await client.get("https://ws.audioscrobbler.com/2.0/", params=params)
        data = resp.json()

    session = data.get("session", {})
    if session.get("key"):
        # Persist session key to config
        from backend.api.config_api import _read_raw_config, _write_config
        raw = _read_raw_config()
        if "lastfm" not in raw:
            raw["lastfm"] = {}
        raw["lastfm"]["session_key"] = session["key"]
        raw["lastfm"]["username"] = session.get("name", "")
        _write_config(raw)
        # If browser redirect (from Last.fm cb), redirect to settings page
        if request.headers.get("accept", "").startswith("text/html"):
            return RedirectResponse(url="/settings?lastfm_auth=ok")
        return {
            "session_key": session["key"],
            "username": session.get("name", ""),
        }
    # If browser redirect with error, redirect with error param
    if request.headers.get("accept", "").startswith("text/html"):
        return RedirectResponse(url="/settings?lastfm_auth=failed")
    return {"error": data.get("message", "Authentication failed")}


class ArtworkBatchRequest(BaseModel):
    items: list[dict]  # [{artist, track}]


@router.post("/artwork/batch")
async def get_artwork_batch(req: ArtworkBatchRequest):
    """Batch fetch artwork from iTunes Search API (up to 100 items, 10 concurrent)."""
    import asyncio
    import httpx
    import urllib.parse

    items = req.items[:100]
    results = {}
    sem = asyncio.Semaphore(10)

    async def fetch_one(client, item):
        artist = item.get("artist", "")
        track = item.get("track", "")
        key = f"{artist}::{track}".lower()
        async with sem:
            try:
                q = urllib.parse.quote(f"{artist} {track}")
                url = f"https://itunes.apple.com/search?term={q}&media=music&entity=song&limit=1"
                resp = await client.get(url)
                if resp.status_code == 200:
                    data = resp.json()
                    if data.get("results"):
                        r = data["results"][0]
                        results[key] = {
                            "image": (r.get("artworkUrl100") or "").replace("100x100", "60x60"),
                            "preview": r.get("previewUrl"),
                        }
                        return
            except Exception:
                pass
            results[key] = {"image": None, "preview": None}

    async with httpx.AsyncClient(timeout=10) as client:
        await asyncio.gather(*[fetch_one(client, item) for item in items])

    return {"results": results}


class PlaylistDiscoverRequest(BaseModel):
    limit: int = 10


@router.post("/playlists")
async def discover_playlists(req: PlaylistDiscoverRequest, db: AsyncSession = Depends(get_db)):
    """Discover playlists based on library taste profile.

    Searches Spotify and Deezer for playlists matching top genres/artists.
    """
    from backend.services.playlist_import import search_playlists

    # Get top genres and artists from library
    top_genres = (await db.execute(
        select(Track.genre, sqfunc.count()).where(Track.genre.isnot(None), Track.genre != "")
        .group_by(Track.genre).order_by(sqfunc.count().desc()).limit(5)
    )).all()

    top_artists = (await db.execute(
        select(Artist.name, sqfunc.count(Track.id))
        .join(Track, Track.artist_id == Artist.id)
        .group_by(Artist.name).order_by(sqfunc.count(Track.id).desc()).limit(5)
    )).all()

    # Build search queries from taste
    queries = []
    for genre, _ in top_genres[:3]:
        queries.append(genre)
    for artist, _ in top_artists[:2]:
        queries.append(artist)

    if not queries:
        return {"playlists": [], "queries": []}

    # Search across sources
    all_results = []
    seen = set()
    for q in queries:
        results = await search_playlists(q, limit=req.limit // len(queries) + 1)
        for r in results:
            key = f"{r['source']}:{r['id']}"
            if key not in seen:
                seen.add(key)
                r["matched_query"] = q
                all_results.append(r)

    return {"playlists": all_results[:req.limit], "queries": queries}


@router.post("/playlists/ai-rank")
async def ai_rank_playlists(playlists: list[dict], request: Request, db: AsyncSession = Depends(get_db)):
    """AI-rank discovered playlists by compatibility with the caller's taste."""
    from backend.services.ai.playlist_curator import rank_playlists
    from backend.services.recommender import build_taste_profile

    profile = await build_taste_profile(db, await caller_id(request, db))
    summary = f"Top genres: {', '.join(list(profile.get('genre_distribution', {}))[:5])}. " \
              f"Top artists: {', '.join(a['name'] for a in profile.get('top_artists', [])[:5])}."

    ranked = await rank_playlists(playlists, summary)
    return {"playlists": ranked}
