"""Discovery API routes - top tracks, similar artists/tracks, remixes.

Reads come from backend/services/music_data (Deezer, Apple Music, iTunes, ListenBrainz,
MusicBrainz)."""
from __future__ import annotations

import asyncio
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
from backend.services import music_data
from backend.services.soulseek import normalize_text
from backend.services.user_data import caller_id

router = APIRouter()

# In-memory cache for new-releases. Keyed by country.
# { country: { "data": <response dict>, "expires_at": <epoch seconds> } }
_NEW_RELEASES_CACHE: dict[str, dict] = {}
_NEW_RELEASES_TTL_SECONDS = 6 * 60 * 60  # 6 hours
# {country: {"sources": [...], "listenbrainz": {...}}} for the latest fetch per country.
_NEW_RELEASES_META: dict[str, dict] = {}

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


# --- ListenBrainz fresh releases -------------------------------------------------------
# "For you": releases by artists the owner listens to (LB user fresh releases, when a
# username is set) plus LB's sitewide fresh releases kept only when the artist is in the
# library or the release carries one of the library's top genres. Library artists rank
# first, then artists you listen to, then genre matches; newest first inside each.
_LB_DAYS = 14
_LB_MAX_RELEASES = 40
_LB_MAX_GENRE_RELEASES = 12       # genre matches are loose; keep them from crowding the tab
_LB_EXPAND_MAX = 20               # albums/EPs whose track list is read from MusicBrainz (1/s)
_LB_TRACKS_PER_RELEASE = 5
_LB_TOP_GENRES = 12
_LB_SKIP_PRIMARY = {"broadcast", "other"}
_LB_SKIP_SECONDARY = {"audiobook", "spokenword", "interview", "audio drama", "field recording"}
_REASON_RANK = {"library_artist": 0, "listened": 1, "genre": 2}


def _fold_genre(s: str) -> str:
    return re.sub(r"[^a-z0-9]", "", (s or "").lower())


async def _library_profile(db: AsyncSession) -> dict:
    """Library artist keys, artist MBIDs and the top genres (folded), for matching
    ListenBrainz releases against what the owner already has."""
    from backend.services.library_match import artist_names, key_artist
    keys: set[str] = set()
    mbids: set[str] = set()
    for name, mbid in (await db.execute(select(Artist.name, Artist.musicbrainz_id))).all():
        if name:
            keys.add(key_artist(name))
            keys.update(artist_names(name))
        if mbid:
            mbids.add(mbid.lower())
    keys.discard("")
    counts: dict[str, int] = {}
    rows = await db.execute(
        select(Track.genre, sqfunc.count(Track.id))
        .where(Track.genre.isnot(None), Track.genre != "")
        .group_by(Track.genre)
    )
    for genre, n in rows.all():
        for part in re.split(r"[;,/|]", genre or ""):
            g = _fold_genre(part)
            if g:
                counts[g] = counts.get(g, 0) + int(n or 0)
    top = [g for g, _n in sorted(counts.items(), key=lambda kv: -kv[1])[:_LB_TOP_GENRES]]
    return {"artist_keys": keys, "artist_mbids": mbids, "genres": top}


def _lb_library_artist(rel: dict, profile: dict) -> bool:
    from backend.services.library_match import artist_names, key_artist
    if any((m or "").lower() in profile["artist_mbids"] for m in rel.get("artist_mbids") or []):
        return True
    credit = rel.get("artist_credit_name") or ""
    keys = profile["artist_keys"]
    return key_artist(credit) in keys or bool(artist_names(credit) & keys)


def _lb_genre(rel: dict, profile: dict) -> str | None:
    wanted = set(profile["genres"])
    for tag in rel.get("release_tags") or []:
        if _fold_genre(tag) in wanted:
            return tag
    return None


def _lb_wanted(rel: dict) -> bool:
    if (rel.get("release_group_primary_type") or "").lower() in _LB_SKIP_PRIMARY:
        return False
    return (rel.get("release_group_secondary_type") or "").lower() not in _LB_SKIP_SECONDARY


def rank_lb_releases(user_rows: list[dict], site_rows: list[dict], profile: dict) -> list[dict]:
    """Merge user and sitewide fresh releases into one ranked list of releases, each with
    `reason` (library_artist / listened / genre) and `reason_detail` (the matched genre).
    Sitewide rows are kept only for a library artist or a top genre."""
    picked: list[dict] = []
    seen: set[str] = set()

    def _key(rel: dict) -> str:
        return rel.get("release_group_mbid") or (
            f"{_norm_artist(rel.get('artist_credit_name', ''))}::{_fold_genre(rel.get('release_name', ''))}")

    def _add(rel: dict, reason: str, detail: str | None = None) -> None:
        k = _key(rel)
        if k in seen:
            return
        seen.add(k)
        picked.append({**rel, "reason": reason, "reason_detail": detail})

    for rel in user_rows:
        if _lb_wanted(rel):
            _add(rel, "library_artist" if _lb_library_artist(rel, profile) else "listened")
    genre_rows = []
    for rel in site_rows:
        if not _lb_wanted(rel):
            continue
        if _lb_library_artist(rel, profile):
            _add(rel, "library_artist")
        else:
            tag = _lb_genre(rel, profile)
            if tag:
                genre_rows.append((rel, tag))
    # Genre matches: albums and EPs before singles, then newest.
    genre_rows.sort(key=lambda p: ((p[0].get("release_group_primary_type") or "") == "Single",
                                   _neg_date(p[0].get("release_date"))))
    n_genre = 0
    for rel, tag in genre_rows:
        if n_genre >= _LB_MAX_GENRE_RELEASES:
            break
        before = len(picked)
        _add(rel, "genre", tag)
        n_genre += len(picked) - before
    picked.sort(key=lambda r: (_REASON_RANK.get(r["reason"], 9), _neg_date(r.get("release_date")),
                               -int(r.get("confidence") or 0)))
    return picked[:_LB_MAX_RELEASES]


def _neg_date(value: str | None) -> int:
    """Sort key so newer YYYY-MM-DD dates come first (missing dates last)."""
    digits = re.sub(r"[^0-9]", "", value or "")[:8]
    return -int(digits.ljust(8, "0")) if digits else 0


def _lb_type(rel: dict) -> str:
    t = rel.get("release_group_primary_type") or ""
    return {"album": "Album", "single": "Single", "ep": "EP"}.get(t.lower(), t)


async def _mb_release_tracks(release_mbid: str) -> list[dict]:
    """The release's tracks from MusicBrainz: [{title, artist, recording_mbid, length_ms,
    position}] in disc order. [] on any failure."""
    from backend.services.sources import musicbrainz as mb
    if not release_mbid:
        return []
    data = await mb._get(f"/release/{release_mbid}", {"inc": "recordings+artist-credits"})
    out: list[dict] = []
    for medium in (data or {}).get("media") or []:
        for t in medium.get("tracks") or []:
            rec = t.get("recording") or {}
            title = t.get("title") or rec.get("title") or ""
            if not title:
                continue
            credit = t.get("artist-credit") or rec.get("artist-credit") or []
            artist = "".join((c.get("name") or (c.get("artist") or {}).get("name", ""))
                             + (c.get("joinphrase") or "") for c in credit)
            out.append({"title": title, "artist": artist, "recording_mbid": rec.get("id") or "",
                        "length_ms": int(t.get("length") or rec.get("length") or 0),
                        "position": len(out) + 1})
    return out


def _lb_track_item(rel: dict, title: str, artist: str, *, number: int = 1,
                   recording_mbid: str = "", duration_ms: int = 0) -> dict:
    date = rel.get("release_date") or ""
    mbid = rel.get("release_mbid") or ""
    return {
        "source": "listenbrainz",
        "track": title,
        "artist": artist or rel.get("artist_credit_name") or "",
        "album": rel.get("release_name") or "",
        "album_id": mbid or rel.get("release_group_mbid") or "",
        "year": date[:4] or None,
        "release_date": date,
        "release_type": _lb_type(rel),
        "cover_url": rel.get("cover_url") or None,
        "release_mbid": mbid,
        "recording_mbid": recording_mbid,
        "musicbrainz_url": f"https://musicbrainz.org/release/{mbid}" if mbid else None,
        "preview_url": None,
        "duration_ms": duration_ms,
        "track_number": number,
        "reason": rel.get("reason"),
        "reason_detail": rel.get("reason_detail"),
    }


async def expand_lb_releases(releases: list[dict]) -> list[dict]:
    """Ranked releases -> track rows in the new-releases item shape. A single is its own
    title track; albums and EPs read their first tracks from MusicBrainz (at most
    _LB_EXPAND_MAX lookups, paced 1/s by the MusicBrainz client and cached). A release
    whose track list can't be read is left out rather than guessed."""
    tracks: list[dict] = []
    lookups = 0
    for rel in releases:
        if _lb_type(rel) == "Single":
            tracks.append(_lb_track_item(rel, rel["release_name"], rel.get("artist_credit_name", "")))
            continue
        if lookups >= _LB_EXPAND_MAX:
            continue
        lookups += 1
        try:
            rows = await _mb_release_tracks(rel.get("release_mbid") or "")
        except Exception:
            rows = []
        for r in rows[:_LB_TRACKS_PER_RELEASE]:
            tracks.append(_lb_track_item(rel, r["title"], r["artist"], number=r["position"],
                                         recording_mbid=r["recording_mbid"],
                                         duration_ms=r["length_ms"]))
    return tracks


async def _fetch_listenbrainz_new_releases(db: AsyncSession | None) -> tuple[list[dict], dict]:
    """(track rows, status) from ListenBrainz. status = {username, for_you, matched,
    state}; state is ok / no_listens (a username is set but LB has nothing for it yet) /
    no_match (nothing sitewide by your artists or genres) / unavailable."""
    from backend.services.sources import listenbrainz as lb
    username = get_settings().listenbrainz.username or ""
    status = {"username": bool(username), "for_you": 0, "matched": 0, "state": "ok"}
    try:
        user_rows, site_rows = await asyncio.gather(
            lb.user_fresh_releases(username, days=30) if username else _empty_list(),
            lb.fresh_releases(days=_LB_DAYS),
        )
    except Exception:
        user_rows, site_rows = [], []
    status["for_you"] = len(user_rows)
    if not user_rows and not site_rows:
        status["state"] = "no_listens" if username else "unavailable"
        return [], status
    if db is None:  # the startup warm-up has no request session
        from backend.database import async_session
        async with async_session() as own:
            profile = await _library_profile(own)
    else:
        profile = await _library_profile(db)
    ranked = rank_lb_releases(user_rows, site_rows, profile)
    status["matched"] = len(ranked)
    if not ranked:
        status["state"] = "no_listens" if username and not user_rows else "no_match"
        return [], status
    return await expand_lb_releases(ranked), status


async def _empty_list() -> list:
    return []


def new_releases_meta(country: str) -> dict:
    """{sources, listenbrainz} from the latest new-releases fetch for `country`."""
    meta = _NEW_RELEASES_META.get(country.upper()) or {}
    return {"sources": list(meta.get("sources") or []),
            "listenbrainz": dict(meta.get("listenbrainz") or {})}


async def _get_new_releases_raw(
    country: str, db: AsyncSession | None = None,
) -> tuple[list[dict] | None, str | None, str | None]:
    """Cache-aware new-releases fetch: ListenBrainz (fresh releases for you, ranked by
    library artists), Deezer (album charts, no auth) and Spotify (only with credentials)
    run concurrently; results are merged in that order and deduped on normalized
    (artist, title). Returns (tracks, fetched_at, error); error is only set when every
    source is empty. new_releases_meta(country) gives {sources, listenbrainz} for the
    latest fetch."""
    country = country.upper()
    now = time.time()
    cached = _NEW_RELEASES_CACHE.get(country)
    if cached and cached["expires_at"] > now:
        return [dict(t) for t in cached["tracks"]], cached["fetched_at"], None

    (lb_tracks, lb_status), deezer_tracks, spotify_tracks = await asyncio.gather(
        _fetch_listenbrainz_new_releases(db),
        _fetch_deezer_new_releases(),
        _fetch_spotify_new_releases(country),
    )
    sources = [name for name, rows in (("listenbrainz", lb_tracks), ("deezer", deezer_tracks),
                                        ("spotify", spotify_tracks)) if rows]
    meta = {"sources": sources, "listenbrainz": lb_status}
    _NEW_RELEASES_META[country] = meta

    if not sources:
        return [], None, "No new releases: ListenBrainz, Deezer and Spotify all came back empty"

    merged: list[dict] = []
    seen: set[tuple[str, str]] = set()
    # ListenBrainz first (ranked for you), then Deezer, then Spotify; the first copy wins.
    for t in list(lb_tracks) + list(deezer_tracks) + list(spotify_tracks):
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
    """Return recent releases expanded into per-release top tracks.

    ListenBrainz first (releases by artists in your library or that you listen to, then
    your top genres), then Deezer's album charts, then Spotify when credentials are
    configured. Cached in memory for 6 h per country. `sources` names the services that
    gave results; `listenbrainz.state` explains an empty ListenBrainz part.
    """
    country = country.upper()
    cached_hit = country in _NEW_RELEASES_CACHE and _NEW_RELEASES_CACHE[country]["expires_at"] > time.time()
    tracks, fetched_at, error = await _get_new_releases_raw(country, db)
    meta = new_releases_meta(country)
    if error:
        return {
            "error": error,
            "tracks": [],
            "total": 0,
            "in_library": 0,
            "missing": 0,
            **meta,
        }
    await _batch_library_match(db, tracks, name_key="track")

    return {
        "tracks": tracks,
        "total": len(tracks),
        "in_library": sum(1 for t in tracks if t.get("in_library")),
        "missing": sum(1 for t in tracks if not t.get("in_library")),
        "fetched_at": fetched_at,
        "cached": cached_hit,
        **meta,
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
    nr_tracks, _, _ = await _get_new_releases_raw("US", db)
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
    """Detailed artist info (music_data.artist_info: MusicBrainz, Deezer and Wikipedia; `bio` comes from Wikipedia with `bio_url` and `bio_source`)."""
    info = await music_data.artist_info(artist)
    if not info:
        return {"error": "Artist not found on MusicBrainz or Deezer"}
    return info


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
