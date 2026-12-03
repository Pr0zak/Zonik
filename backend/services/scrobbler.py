"""Scrobble forwarding (Last.fm and ListenBrainz) and favorites sync to Last.fm."""
from __future__ import annotations

import asyncio
import logging
import time
from datetime import datetime, timezone

from backend.config import get_settings

log = logging.getLogger(__name__)


async def forward_scrobble(artist: str, track: str, album: str = ""):
    """Forward a scrobble to Last.fm if a session key is configured."""
    settings = get_settings()
    session_key = settings.lastfm.session_key
    if not session_key:
        return

    from backend.services.lastfm import scrobble_track
    await scrobble_track(artist, track, int(time.time()), session_key, album)


# --- ListenBrainz ---------------------------------------------------------------------------
# The configured token is the owner's ListenBrainz account, so only the owner's plays go
# there (other users' listens would end up on the owner's profile). Submissions run as
# background tasks so a slow or unreachable ListenBrainz never delays a Subsonic reply;
# failures are logged once (warning) until a submission succeeds again.

_lb_tasks: set[asyncio.Task] = set()
_lb_failing = False


def _loaded(obj, attr: str) -> bool:
    """True when `attr` can be read without a lazy load (which fails in async sessions)."""
    try:
        from sqlalchemy import inspect as sa_inspect
        return attr not in sa_inspect(obj).unloaded
    except Exception:
        return True  # not an ORM instance


def _epoch(dt: datetime | None) -> int:
    if dt is None:
        return int(time.time())
    if dt.tzinfo is None:  # the app stores naive UTC
        dt = dt.replace(tzinfo=timezone.utc)
    return int(dt.timestamp())


def listen_for_track(track, *, listened_at: datetime | None = None, playing_now: bool = False,
                     client: str = "Zonik") -> dict:
    """A ListenBrainz listen for a Track, with album, duration, recording MBID and ISRC when
    the Track has them. Reads only attributes already loaded on the instance."""
    from backend.services.sources.listenbrainz import make_listen

    artist = track.artist.name if _loaded(track, "artist") and track.artist else "Unknown"
    album = track.album.title if _loaded(track, "album") and track.album else ""
    listen = make_listen(
        artist, track.title, album=album or "",
        listened_at=None if playing_now else _epoch(listened_at),
        duration_ms=int((track.duration_seconds or 0) * 1000),
        recording_mbid=getattr(track, "musicbrainz_id", None) or "",
        client=client or "Zonik",
    )
    isrc = getattr(track, "isrc", None)
    if isrc:
        listen["track_metadata"]["additional_info"]["isrc"] = isrc
    return listen


async def submit_listenbrainz(listen: dict, listen_type: str = "single") -> bool:
    """Send one listen ("single" or "playing_now"). Never raises; logs a failure once."""
    global _lb_failing
    from backend.services.sources.listenbrainz import submit_listens
    try:
        ok = await submit_listens([listen], listen_type=listen_type)
        err = None if ok else "ListenBrainz did not accept the listen"
    except Exception as e:  # network trouble, bad payload
        ok, err = False, f"{type(e).__name__}: {e}"
    if ok:
        if _lb_failing:
            log.info("ListenBrainz submissions are working again")
        _lb_failing = False
    elif not _lb_failing:
        _lb_failing = True
        log.warning("ListenBrainz %s submission failed: %s (further failures logged at debug)",
                    listen_type, err)
    else:
        log.debug("ListenBrainz %s submission failed: %s", listen_type, err)
    return ok


async def listenbrainz_wanted(db, user_id: str | None) -> bool:
    """A token is set and the play is the owner's (the token is the owner's account)."""
    if not get_settings().listenbrainz.token:
        return False
    from backend.services.user_data import owner_id
    oid = await owner_id(db)
    return bool(oid) and user_id == oid


def queue_listenbrainz(track, *, listen_type: str = "single", listened_at: datetime | None = None,
                       client: str = "Zonik") -> asyncio.Task | None:
    """Build the listen now (while the Track's session is open) and submit it in the
    background. Returns the task, or None when nothing was queued."""
    try:
        listen = listen_for_track(track, listened_at=listened_at,
                                  playing_now=listen_type == "playing_now", client=client)
    except Exception as e:
        log.debug("ListenBrainz listen not built: %s", e)
        return None
    task = asyncio.create_task(submit_listenbrainz(listen, listen_type))
    _lb_tasks.add(task)
    task.add_done_callback(_lb_tasks.discard)
    return task


async def sync_loved_tracks(session_key: str, username: str = "", on_progress=None,
                            user_id: str | None = None) -> dict:
    """Sync Zonik favorites → Last.fm loved tracks (incremental).

    Whose favorites: `user_id`, else the owner's — the server has one Last.fm account,
    connected by the owner, so other users' stars don't end up loved on it.
    """
    from backend.database import async_session
    from backend.models.favorite import Favorite
    from backend.models.track import Track
    from sqlalchemy import select
    from sqlalchemy.orm import selectinload
    from backend.services.lastfm import love_track, get_loved_tracks

    # Get already-loved tracks on Last.fm to avoid redundant API calls
    already_loved: set[tuple[str, str]] = set()
    if username:
        try:
            loved = await get_loved_tracks(username)
        except Exception as e:
            log.warning(f"Could not fetch Last.fm loved tracks: {e}")
            loved = None
        # Without the loved list every favorite would be sent again on each run, so stop.
        if loved is None:
            from backend.services.lastfm import read_block_reason
            reason = await read_block_reason() or "Couldn't read your loved tracks from Last.fm."
            log.warning(f"Love Sync skipped: {reason}")
            return {"synced": 0, "skipped": 0, "errors": 0, "total": 0, "skipped_run": True, "reason": reason}
        already_loved = loved
        log.info(f"Last.fm has {len(already_loved)} loved tracks")

    from backend.services.user_data import owner_id

    async with async_session() as db:
        uid = user_id or await owner_id(db)
        result = await db.execute(
            select(Favorite).options(
                selectinload(Favorite.track).selectinload(Track.artist)
            ).where(Favorite.track_id.isnot(None), Favorite.user_id == uid)
        )
        favorites = result.scalars().all()

    total = len(favorites)
    synced = 0
    skipped = 0
    errors = 0
    processed = 0
    for fav in favorites:
        if not fav.track or not fav.track.artist:
            processed += 1
            continue
        artist_name = fav.track.artist.name
        title = fav.track.title
        if (artist_name.lower(), title.lower()) in already_loved:
            skipped += 1
            processed += 1
            if on_progress:
                await on_progress(processed, total)
            continue
        try:
            resp = await love_track(artist_name, title, session_key)
            if resp.get("error"):
                errors += 1
                log.warning(f"Failed to love {artist_name} - {title}: {resp.get('message', '')}")
            else:
                synced += 1
        except Exception as e:
            errors += 1
            log.warning(f"Error loving {artist_name} - {title}: {e}")
        processed += 1
        if on_progress:
            await on_progress(processed, total)

    return {"synced": synced, "skipped": skipped, "errors": errors, "total": total}
