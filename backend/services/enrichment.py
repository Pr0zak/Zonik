"""Metadata enrichment pipeline: MusicBrainz + music data (Deezer/MusicBrainz) + cover art.

Rate limits: every MusicBrainz request here (the recording lookup/search below, the
genre and artist lookups inside music_data, the Cover Art Archive release search) goes
through the shared paced client in backend/services/sources/musicbrainz.py (about
1 request/second per process), so running lookups concurrently inside one track does
not burst. Tracks are enriched one at a time (enrich_batch and the /api/analysis
enrichment job loop sequentially); _ENRICH_SLOTS keeps it that way if callers overlap.
"""
from __future__ import annotations

import asyncio
import logging
from collections import deque

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from backend.models.track import Track
from backend.models.artist import Artist
from backend.models.album import Album
from backend.services import music_data, sources
from backend.services.sources import TTLCache
from backend.services.artwork import fetch_and_cache_cover

log = logging.getLogger(__name__)

# Tags that say nothing about the music (MusicBrainz folksonomy tags can carry them when
# a recording/artist has no curated genres). Compared lower-cased.
JUNK_TAGS = {
    "seen live", "favorites", "favourites", "favorite", "favourite", "my favorite",
    "albums i own", "owned", "spotify", "under 2000 listeners", "beautiful", "awesome",
    "love", "loved", "cool", "good", "best", "amazing", "check out", "to listen",
    "fip", "radio", "playlist", "male vocalists", "female vocalists", "vocal",
}

# One track at a time across concurrent callers (worker task + batch job): the
# per-track lookups already fan out, and MusicBrainz allows ~1 request/second.
_ENRICH_SLOTS: asyncio.Semaphore | None = None


def _slots() -> asyncio.Semaphore:
    global _ENRICH_SLOTS
    if _ENRICH_SLOTS is None:
        _ENRICH_SLOTS = asyncio.Semaphore(1)
    return _ENRICH_SLOTS


def pick_genre(tags: list[str] | None) -> str | None:
    """The first usable genre from a most-voted-first tag list, skipping junk tags,
    number-only tags (years) and empty strings."""
    for t in tags or []:
        name = (t or "").strip()
        low = name.lower()
        if not name or low in JUNK_TAGS or low.isdigit():
            continue
        return name
    return None

# Per-track timeout for the entire enrichment pipeline
ENRICH_TRACK_TIMEOUT = 45
# Timeout for cover art fetch specifically (can be slow)
COVER_ART_TIMEOUT = 20


async def enrich_track(db: AsyncSession, track: Track) -> dict:
    """Run the full enrichment pipeline on a track.

    1. MusicBrainz + music data lookups (concurrent; MusicBrainz calls share one pacer)
    2. Cover art (multi-source, with timeout)
    3. Update DB records
    """
    async with _slots():
        return await _enrich_track(db, track)


async def _enrich_track(db: AsyncSession, track: Track) -> dict:
    changes = {}
    artist_name = track.artist.name if track.artist else None
    album_title = track.album.title if track.album else None
    track_label = f"{artist_name} - {track.title}" if artist_name else track.title

    # 1. Run MusicBrainz + music data lookups concurrently
    mb_task = _lookup_musicbrainz(track, artist_name)
    md_task = _lookup_music_data(track, artist_name)

    mb_changes, md_changes = await asyncio.gather(
        mb_task, md_task, return_exceptions=True
    )

    if isinstance(mb_changes, dict):
        changes.update(mb_changes)
    elif isinstance(mb_changes, Exception):
        log.warning(f"[enrich] MusicBrainz failed for {track_label}: {mb_changes}")

    if isinstance(md_changes, dict):
        changes.update(md_changes)
    elif isinstance(md_changes, Exception):
        log.warning(f"[enrich] Music data lookup failed for {track_label}: {md_changes}")

    # 2. Cover art (with dedicated timeout)
    if not track.cover_art_path:
        try:
            cover_path = await asyncio.wait_for(
                fetch_and_cache_cover(
                    artist=artist_name or "Unknown",
                    album=album_title,
                    track=track.title,
                ),
                timeout=COVER_ART_TIMEOUT,
            )
            if cover_path:
                track.cover_art_path = cover_path
                changes["cover_art"] = cover_path
                if track.album and not track.album.cover_art_path:
                    track.album.cover_art_path = cover_path
        except asyncio.TimeoutError:
            log.warning(f"[enrich] Cover art fetch timed out for {track_label}")
        except Exception as e:
            log.warning(f"[enrich] Cover art failed for {track_label}: {e}")

    if changes:
        await db.commit()

    return changes


async def _lookup_musicbrainz(track: Track, artist_name: str | None) -> dict:
    """MusicBrainz lookup — returns changes dict."""
    changes = {}
    if track.musicbrainz_id:
        mb_data = await _musicbrainz_recording(track.musicbrainz_id)
        if mb_data:
            if not track.title or track.title == track.file_path.split("/")[-1]:
                track.title = mb_data.get("title", track.title)
                changes["title"] = track.title
    elif artist_name and track.title:
        mb_data = await _musicbrainz_search(artist_name, track.title)
        if mb_data:
            track.musicbrainz_id = mb_data.get("id")
            changes["musicbrainz_id"] = track.musicbrainz_id
    return changes


# Artist biographies (Wikipedia, via music_data.artist_info). Artists that already have an
# image and an MBID are looked up only for a missing biography; those bio-only lookups are
# capped per hour (each costs ~5 paced requests) and an artist whose lookup left the
# biography empty is not tried again for BIO_RETRY_S (in-process memo; a restart forgets).
BIO_LOOKUPS_PER_WINDOW = 30
BIO_WINDOW_S = 3600.0
BIO_RETRY_S = 7 * 24 * 3600.0
_bio_tried = TTLCache(max_entries=20000)
_bio_lookups: deque[float] = deque()


def _bio_key(artist) -> str:
    return str(getattr(artist, "id", None) or (artist.name or "").lower())


def _bio_budget_take() -> bool:
    """Spend one bio-only lookup from the rolling window; False when it is used up."""
    now = sources._now()
    while _bio_lookups and now - _bio_lookups[0] >= BIO_WINDOW_S:
        _bio_lookups.popleft()
    if len(_bio_lookups) >= BIO_LOOKUPS_PER_WINDOW:
        return False
    _bio_lookups.append(now)
    return True


def reset_bio_state() -> None:
    """Forget the no-article memo and the lookup budget (tests)."""
    _bio_tried.clear()
    _bio_lookups.clear()


def biography_with_attribution(bio: str, url: str) -> str:
    """The biography text plus a plain source line (Wikipedia text is CC BY-SA and the
    Artist row has no column for the link)."""
    bio = (bio or "").strip()
    return f"{bio}\n\nFrom Wikipedia: {url}" if url else bio


async def _lookup_music_data(track: Track, artist_name: str | None) -> dict:
    """Genre and artist details from music_data — returns changes dict.

    Genre: the first non-junk MusicBrainz genre/tag of the recording (the artist's when
    the recording has none), via music_data.track_info. Artist: musicbrainz_id, image_url
    (Deezer picture) and biography (Wikipedia summary + "From Wikipedia: <url>") via
    music_data.artist_info, only filling what is missing; a non-empty biography is never
    overwritten. An artist with image and MBID but no biography gets a bio-only lookup,
    rate-limited and memoised (see BIO_LOOKUPS_PER_WINDOW / BIO_RETRY_S).
    """
    changes = {}
    if not (artist_name and track.title):
        return changes

    if not track.genre:
        info = await music_data.track_info(artist_name, track.title)
        genre = pick_genre((info or {}).get("tags"))
        if genre:
            track.genre = genre
            changes["genre"] = genre

    artist = track.artist
    if not artist:
        return changes
    needs_ids = not artist.image_url or not artist.musicbrainz_id
    needs_bio = not (artist.biography or "").strip()
    key = _bio_key(artist)
    if not needs_ids:
        if not needs_bio or _bio_tried.get(key) is not TTLCache.MISS or not _bio_budget_take():
            return changes
    a_info = await music_data.artist_info(artist_name, mbid=artist.musicbrainz_id or "")
    if a_info:
        image = a_info.get("image_url") or a_info.get("image")
        if image and not artist.image_url:
            artist.image_url = image
            changes["artist_image"] = image
        if a_info.get("mbid") and not artist.musicbrainz_id:
            artist.musicbrainz_id = a_info["mbid"]
            changes["artist_musicbrainz_id"] = a_info["mbid"]
        if a_info.get("bio") and not (artist.biography or "").strip():
            artist.biography = biography_with_attribution(a_info["bio"], a_info.get("bio_url") or "")
            changes["artist_biography"] = True
    if needs_bio and not (artist.biography or "").strip():
        _bio_tried.set(key, True, BIO_RETRY_S)

    return changes


async def enrich_batch(db: AsyncSession, track_ids: list[str]) -> dict:
    """Enrich a batch of tracks. Returns summary stats."""
    stats = {"processed": 0, "enriched": 0, "errors": 0}

    from sqlalchemy.orm import selectinload
    result = await db.execute(
        select(Track).options(selectinload(Track.artist), selectinload(Track.album))
        .where(Track.id.in_(track_ids))
    )
    tracks = result.scalars().all()

    for track in tracks:
        stats["processed"] += 1
        try:
            changes = await enrich_track(db, track)
            if changes:
                stats["enriched"] += 1
        except Exception as e:
            log.error(f"Enrichment failed for {track.title}: {e}")
            stats["errors"] += 1

    return stats


async def _musicbrainz_recording(mbid: str) -> dict | None:
    """Look up a recording by MusicBrainz ID: {title, ...} or None (shared paced client)."""
    from backend.services.sources import musicbrainz as mb
    return await mb.recording_lookup(mbid)


async def _musicbrainz_search(artist: str, title: str) -> dict | None:
    """Best MusicBrainz recording whose title and artist really match: {id, title, ...}."""
    from backend.services.sources import musicbrainz as mb
    recs = await mb.search_recording(artist, title, limit=5)
    if not recs:
        return None
    return {**recs[0], "id": recs[0]["mbid"]}
