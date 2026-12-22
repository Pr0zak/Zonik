"""Library cleanup services: orphan removal, deduplication, file organization."""
from __future__ import annotations

import asyncio
import logging
import os
import re
import shutil
from collections import defaultdict
from functools import lru_cache
from pathlib import Path

from sqlalchemy import select, func, delete, text
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.orm import selectinload

from backend.config import get_settings
from backend.models.track import Track
from backend.models.artist import Artist
from backend.models.album import Album

log = logging.getLogger(__name__)


@lru_cache(maxsize=65536)
def _normalize_for_dedup(s: str) -> str:
    """Normalize a string for dedup matching — strips feat, parentheticals, punctuation."""
    if not s:
        return ""
    s = s.lower().strip()
    # Strip track numbers from start
    s = re.sub(r"^\d{1,3}[\s.\-]+", "", s)
    # Strip parentheticals and brackets
    s = re.sub(r"\s*\(.*?\)\s*", " ", s)
    s = re.sub(r"\s*\[.*?\]\s*", " ", s)
    # Strip "feat." / "ft." / "featuring" and everything after
    s = re.sub(r"\s*(feat\.?|ft\.?|featuring)\s.*", "", s)
    # Non-alphanum
    s = re.sub(r"[^a-z0-9\s]", "", s)
    return re.sub(r"\s+", " ", s).strip()


@lru_cache(maxsize=65536)
def _normalize_artist_for_dedup(name: str) -> str:
    """Normalize artist name — strips feat, separators, sorts multi-artist."""
    if not name:
        return ""
    s = name.lower().strip()
    # Remove feat/ft suffix
    s = re.sub(r"\s*(feat\.?|ft\.?|featuring)\s.*", "", s)
    # Split on common separators and take primary artist
    parts = re.split(r"\s*[,&/×x]\s*", s)
    # Use first/primary artist only for matching
    s = parts[0].strip() if parts else s
    s = re.sub(r"[^a-z0-9\s]", "", s)
    return re.sub(r"\s+", " ", s).strip()


# --- Orphan Cleanup ---

async def find_orphaned_tracks(db: AsyncSession) -> list[dict]:
    """Find DB tracks whose files no longer exist on disk."""
    settings = get_settings()
    music_dir = Path(settings.library.music_dir)
    result = await db.execute(select(Track.id, Track.title, Track.file_path))
    orphans = []
    for track_id, title, file_path in result.all():
        full_path = music_dir / file_path
        if not full_path.exists():
            orphans.append({"id": track_id, "title": title, "file_path": file_path})
    return orphans


async def remove_orphaned_tracks(db: AsyncSession) -> dict:
    """Remove DB entries for tracks whose files no longer exist.

    Refuses when many are missing at once, by the same limit as the library scan: an
    unmounted share looks exactly like a deleted library, and removing the rows also
    removes their favorites, playlist entries and play history."""
    orphans = await find_orphaned_tracks(db)
    if not orphans:
        return {"removed": 0}

    from backend.services.scanner import orphan_limit
    total = (await db.execute(select(func.count(Track.id)))).scalar() or 0
    limit = orphan_limit(total - len(orphans))
    if len(orphans) > limit:
        log.warning("%d tracks are missing from disk (more than %d); not removing any", len(orphans), limit)
        return {
            "removed": 0,
            "skipped": len(orphans),
            "error": f"{len(orphans)} files are missing, more than the limit of {limit}. "
                     "Nothing was removed. The music folder may not be mounted.",
        }

    orphan_ids = [o["id"] for o in orphans]

    # Delete related records first
    from backend.models.favorite import Favorite
    from backend.models.playlist import PlaylistTrack
    from backend.models.analysis import TrackAnalysis
    from backend.models.embedding import TrackEmbedding
    from backend.models.play_history import PlayHistory
    from backend.models.user_track_stats import UserTrackStats
    from backend.models.bookmark import Bookmark
    from backend.models.mood import TrackMood
    from backend.models.upgrade import TrackUpgrade
    await db.execute(delete(Favorite).where(Favorite.track_id.in_(orphan_ids)))
    await db.execute(delete(TrackAnalysis).where(TrackAnalysis.track_id.in_(orphan_ids)))
    await db.execute(delete(TrackEmbedding).where(TrackEmbedding.track_id.in_(orphan_ids)))
    await db.execute(delete(PlayHistory).where(PlayHistory.track_id.in_(orphan_ids)))
    await db.execute(delete(UserTrackStats).where(UserTrackStats.track_id.in_(orphan_ids)))
    await db.execute(delete(PlaylistTrack).where(PlaylistTrack.track_id.in_(orphan_ids)))
    await db.execute(delete(Bookmark).where(Bookmark.track_id.in_(orphan_ids)))
    await db.execute(delete(TrackMood).where(TrackMood.track_id.in_(orphan_ids)))
    await db.execute(delete(TrackUpgrade).where(TrackUpgrade.track_id.in_(orphan_ids)))

    # Delete FTS entries
    for tid in orphan_ids:
        await db.execute(text("DELETE FROM tracks_fts WHERE track_id = :tid"), {"tid": tid})

    # Delete tracks
    await db.execute(delete(Track).where(Track.id.in_(orphan_ids)))

    # Clean up empty albums and artists
    empty_albums = (await db.execute(
        select(Album.id).outerjoin(Track, Track.album_id == Album.id)
        .group_by(Album.id).having(func.count(Track.id) == 0)
    )).scalars().all()
    if empty_albums:
        await db.execute(delete(Album).where(Album.id.in_(empty_albums)))

    empty_artists = (await db.execute(
        select(Artist.id).outerjoin(Track, Track.artist_id == Artist.id)
        .group_by(Artist.id).having(func.count(Track.id) == 0)
    )).scalars().all()
    if empty_artists:
        await db.execute(delete(Artist).where(Artist.id.in_(empty_artists)))

    await db.commit()
    return {"removed": len(orphan_ids), "albums_cleaned": len(empty_albums), "artists_cleaned": len(empty_artists)}


# --- Deduplication ---

# Quality ranking for formats (higher = better) — 10x scale for finer scoring with bitrate/metadata bonuses
FORMAT_QUALITY = {"flac": 100, "wav": 90, "alac": 80, "aiff": 80, "opus": 70, "ogg": 60, "m4a": 55, "mp3": 50, "aac": 45, "wma": 30}


def _track_quality_score(track: Track) -> int:
    """Score a track's quality for dedup comparison. Higher = better."""
    score = FORMAT_QUALITY.get(track.format or "", 0)
    score += (track.bitrate or 0) // 10
    score += (track.bit_depth or 0)
    # Prefer tracks with more metadata
    if track.genre:
        score += 5
    if track.year:
        score += 5
    if track.cover_art_path:
        score += 5
    if track.musicbrainz_id:
        score += 10
    return score


async def find_duplicates(db: AsyncSession) -> list[dict]:
    """Find duplicate tracks (normalized title + artist matching).

    Uses SQL GROUP BY to find candidate duplicates by lowercase title+artist,
    then loads only those tracks for normalized Python matching.
    """
    from collections import defaultdict

    # Step 1: SQL GROUP BY to find (title, artist) pairs with 2+ tracks
    dup_result = await db.execute(
        select(func.lower(Track.title), func.lower(Artist.name))
        .join(Artist, Track.artist_id == Artist.id)
        .group_by(func.lower(Track.title), func.lower(Artist.name))
        .having(func.count(Track.id) >= 2)
    )
    dup_pairs = dup_result.all()
    if not dup_pairs:
        return []

    # Step 2: Load only tracks that are potential duplicates
    conditions = [
        (func.lower(Track.title) == title) & (func.lower(Artist.name) == artist_name)
        for title, artist_name in dup_pairs
    ]
    from sqlalchemy import or_
    candidate_result = await db.execute(
        select(Track).options(selectinload(Track.artist), selectinload(Track.album))
        .join(Artist, Track.artist_id == Artist.id)
        .where(or_(*conditions))
        .order_by(Track.bitrate.desc().nullslast())
    )
    candidate_tracks = candidate_result.scalars().all()

    # Step 3: Group by normalized (title, artist) — catches cross-artist dupes
    grouped: dict[tuple, list] = defaultdict(list)
    for t in candidate_tracks:
        norm_title = _normalize_for_dedup(t.title or "")
        artist_name = t.artist.name if t.artist else ""
        norm_artist = _normalize_artist_for_dedup(artist_name)
        if norm_title and norm_artist:
            grouped[(norm_title, norm_artist)].append(t)

    groups = []
    for (_, _), tracks in grouped.items():
        if len(tracks) < 2:
            continue
        scored = sorted(tracks, key=_track_quality_score, reverse=True)
        keep = scored[0]
        remove = scored[1:]
        groups.append({
            "title": keep.title,
            "artist": keep.artist.name if keep.artist else "Unknown",
            "count": len(tracks),
            "keep": {
                "id": keep.id, "file_path": keep.file_path, "format": keep.format,
                "bitrate": keep.bitrate, "file_size": keep.file_size,
                "quality_score": _track_quality_score(keep),
            },
            "remove": [
                {"id": t.id, "file_path": t.file_path, "format": t.format,
                 "bitrate": t.bitrate, "file_size": t.file_size,
                 "quality_score": _track_quality_score(t)}
                for t in remove
            ],
        })

    return groups


async def find_duplicates_enriched(db: AsyncSession) -> dict:
    """Find duplicate tracks with full track details for the duplicates page.

    Uses normalized title + artist matching to catch cross-folder and cross-artist
    duplicates (e.g., 'Artist feat. X' vs 'Artist & X', different folder structures).
    """
    from backend.models.favorite import Favorite
    from collections import defaultdict

    # Load ALL tracks with artist/album (we need to normalize in Python)
    all_result = await db.execute(
        select(Track).options(selectinload(Track.artist), selectinload(Track.album))
        .order_by(Track.bitrate.desc().nullslast())
    )
    all_tracks = all_result.scalars().all()
    if not all_tracks:
        return {"groups": [], "total_groups": 0, "total_duplicates": 0, "reclaimable_bytes": 0}

    # Get favorite track IDs
    fav_result = await db.execute(
        select(Favorite.track_id).where(Favorite.track_id.isnot(None))
    )
    fav_track_ids = {r[0] for r in fav_result.all()}

    # Group by normalized (title, artist) — catches cross-artist dupes
    grouped: dict[tuple, list] = defaultdict(list)
    for t in all_tracks:
        norm_title = _normalize_for_dedup(t.title or "")
        artist_name = t.artist.name if t.artist else ""
        norm_artist = _normalize_artist_for_dedup(artist_name)
        if norm_title and norm_artist:
            grouped[(norm_title, norm_artist)].append(t)

    def _track_detail(t, is_best=False):
        return {
            "id": t.id, "title": t.title,
            "artist": t.artist.name if t.artist else "Unknown",
            "album": t.album.title if t.album else None,
            "album_id": t.album_id, "format": t.format,
            "bitrate": t.bitrate, "bit_depth": t.bit_depth,
            "sample_rate": t.sample_rate, "file_size": t.file_size,
            "file_path": t.file_path,
            "quality_score": _track_quality_score(t),
            "play_count": t.play_count or 0, "rating": t.rating,
            "is_favorite": t.id in fav_track_ids,
            "created_at": t.created_at.isoformat() if t.created_at else None,
            "is_best": is_best,
        }

    groups = []
    total_dupes = 0
    reclaimable = 0

    for (_, artist_id), tracks in grouped.items():
        if len(tracks) < 2:
            continue
        scored = sorted(tracks, key=_track_quality_score, reverse=True)
        best = scored[0]
        worst = scored[-1]
        others = scored[1:]
        total_dupes += len(others)
        for t in others:
            reclaimable += t.file_size or 0
        groups.append({
            "title": best.title,
            "artist": best.artist.name if best.artist else "Unknown",
            "artist_id": artist_id,
            "count": len(tracks),
            "best_format": best.format, "best_bitrate": best.bitrate,
            "worst_format": worst.format, "worst_bitrate": worst.bitrate,
            "tracks": [_track_detail(best, is_best=True)] + [_track_detail(t) for t in others],
        })

    groups.sort(key=lambda g: g["count"], reverse=True)

    return {
        "groups": groups,
        "total_groups": len(groups),
        "total_duplicates": total_dupes,
        "reclaimable_bytes": reclaimable,
    }


# The last summary and the state of the track table it was made from.
_dup_summary: tuple[tuple, dict] | None = None
_dup_lock = asyncio.Lock()


async def duplicate_summary(db: AsyncSession) -> dict:
    """The totals of find_duplicates_enriched without the groups themselves, for pages that
    only show the numbers. Kept until a track is added, changed or removed, and worked out
    in a thread, so the dashboard neither waits for it each time nor holds up the server."""
    global _dup_summary

    async def state() -> tuple:
        return tuple((await db.execute(
            select(func.count(Track.id), func.max(Track.updated_at), func.sum(Track.file_size)))).one())

    async with _dup_lock:
        now = await state()
        if _dup_summary is None or _dup_summary[0] != now:
            rows = (await db.execute(
                select(Track.title, Artist.name, Track.format, Track.bitrate, Track.bit_depth, Track.genre,
                       Track.year, Track.cover_art_path, Track.musicbrainz_id, Track.file_size)
                .outerjoin(Artist, Artist.id == Track.artist_id)
                .order_by(Track.bitrate.desc().nullslast())
            )).all()
            _dup_summary = (now, await asyncio.to_thread(_summarize_duplicates, rows))
        return dict(_dup_summary[1])


def _summarize_duplicates(rows) -> dict:
    grouped: dict[tuple, list] = defaultdict(list)
    for r in rows:
        key = (_normalize_for_dedup(r.title or ""), _normalize_artist_for_dedup(r.name or ""))
        if all(key):
            grouped[key].append(r)
    groups = extra = reclaimable = mixed = 0
    for tracks in grouped.values():
        if len(tracks) < 2:
            continue
        best, *others = sorted(tracks, key=_track_quality_score, reverse=True)
        groups += 1
        extra += len(others)
        reclaimable += sum(t.file_size or 0 for t in others)
        mixed += best.format != others[-1].format
    return {"total_groups": groups, "total_duplicates": extra,
            "reclaimable_bytes": reclaimable, "mixed_formats": mixed}


async def remove_duplicates(db: AsyncSession, remove_ids: list[str], delete_files: bool = False) -> dict:
    """Remove specified duplicate tracks.

    Files are deleted only after the database commit: a failed commit then leaves both the
    rows and the files, where the other order lost the files and kept the rows."""
    settings = get_settings()
    music_dir = Path(settings.library.music_dir)

    # Verify all IDs exist
    result = await db.execute(select(Track).where(Track.id.in_(remove_ids)))
    tracks = result.scalars().all()
    if not tracks:
        return {"removed": 0}
    removed = len(tracks)
    paths = [music_dir / t.file_path for t in tracks]

    # Delete related records
    from backend.models.favorite import Favorite
    from backend.models.playlist import PlaylistTrack
    from backend.models.analysis import TrackAnalysis
    from backend.models.embedding import TrackEmbedding
    from backend.models.play_history import PlayHistory
    from backend.models.user_track_stats import UserTrackStats
    from backend.models.bookmark import Bookmark
    from backend.models.mood import TrackMood
    from backend.models.upgrade import TrackUpgrade
    await db.execute(delete(Favorite).where(Favorite.track_id.in_(remove_ids)))
    await db.execute(delete(TrackAnalysis).where(TrackAnalysis.track_id.in_(remove_ids)))
    await db.execute(delete(TrackEmbedding).where(TrackEmbedding.track_id.in_(remove_ids)))
    await db.execute(delete(PlayHistory).where(PlayHistory.track_id.in_(remove_ids)))
    await db.execute(delete(UserTrackStats).where(UserTrackStats.track_id.in_(remove_ids)))
    await db.execute(delete(PlaylistTrack).where(PlaylistTrack.track_id.in_(remove_ids)))
    await db.execute(delete(Bookmark).where(Bookmark.track_id.in_(remove_ids)))
    await db.execute(delete(TrackMood).where(TrackMood.track_id.in_(remove_ids)))
    await db.execute(delete(TrackUpgrade).where(TrackUpgrade.track_id.in_(remove_ids)))
    for rid in remove_ids:
        await db.execute(text("DELETE FROM tracks_fts WHERE track_id = :tid"), {"tid": rid})
    await db.execute(delete(Track).where(Track.id.in_(remove_ids)))

    await db.commit()

    files_deleted = files_failed = 0
    if delete_files:
        for full_path in paths:
            try:
                full_path.unlink()
                files_deleted += 1
            except FileNotFoundError:
                pass
            except OSError as e:
                files_failed += 1
                log.warning(f"Failed to delete {full_path}: {e}")

    return {"removed": removed, "files_deleted": files_deleted, "files_failed": files_failed}


# --- File Organization (Rename & Sort) ---

def _sanitize_filename(name: str) -> str:
    """Sanitize a string for use as a filename."""
    name = re.sub(r'[<>:"/\\|?*]', '_', name)
    name = name.strip('. ')
    return name or "Unknown"


def _build_target_path(track: Track, scheme: str) -> str:
    """Build target file path from naming scheme template."""
    artist_name = _sanitize_filename(track.artist.name if track.artist else "Unknown Artist")
    album_title = _sanitize_filename(track.album.title if track.album else "Unknown Album")
    track_num = f"{track.track_number:02d}" if track.track_number else ""
    title = _sanitize_filename(track.title or "Unknown")
    ext = Path(track.file_path).suffix

    path = scheme.format(
        artist=artist_name,
        album=album_title,
        track_number=track_num,
        title=title,
    )
    # Clean up empty segments from missing track_number (e.g. " - Title" -> "Title")
    path = re.sub(r'(?:^|/)[ -]+', lambda m: m.group().rsplit('/', 1)[0] + '/' if '/' in m.group() else '', path)
    # Sanitize each path segment
    parts = [_sanitize_filename(p) for p in path.split('/') if p.strip()]
    return '/'.join(parts) + ext


def _exists(path: Path) -> bool:
    """exists() that treats a path the filesystem rejects (a segment over 255 bytes) as absent
    instead of raising, so one over-long name cannot fail the whole preview."""
    try:
        return path.exists()
    except OSError:
        return False


async def preview_organize(db: AsyncSession) -> list[dict]:
    """Preview what file renames/moves would happen."""
    settings = get_settings()
    music_dir = Path(settings.library.music_dir)
    scheme = settings.library.naming_scheme

    result = await db.execute(
        select(Track).options(selectinload(Track.artist), selectinload(Track.album))
    )
    tracks = result.scalars().all()

    moves = []
    for track in tracks:
        current_path = track.file_path
        target_path = _build_target_path(track, scheme)

        if current_path != target_path:
            artist_name = track.artist.name if track.artist else "Unknown Artist"
            moves.append({
                "track_id": track.id,
                "title": track.title,
                "artist": artist_name,
                "current_path": current_path,
                "target_path": target_path,
                "exists": _exists(music_dir / target_path),
            })

    return moves


async def execute_organize(db: AsyncSession, move_ids: list[str] | None = None) -> dict:
    """Rename and sort files into Artist/Album/Track structure."""
    settings = get_settings()
    music_dir = Path(settings.library.music_dir)
    scheme = settings.library.naming_scheme

    query = select(Track).options(selectinload(Track.artist), selectinload(Track.album))
    if move_ids:
        query = query.where(Track.id.in_(move_ids))
    result = await db.execute(query)
    tracks = result.scalars().all()

    moved = 0
    errors = 0
    for track in tracks:
        current_path = track.file_path
        target_path = _build_target_path(track, scheme)

        if current_path == target_path:
            continue

        src = music_dir / current_path
        dst = music_dir / target_path

        if not src.exists():
            errors += 1
            continue

        try:
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.move(str(src), str(dst))

            # Only the path changes: the ID stays, so favorites, playlists and history stay
            # attached (IDs are born from the first path but not tied to it).
            track.file_path = target_path
            moved += 1

            # Clean up empty source directories
            src_dir = src.parent
            while src_dir != music_dir:
                try:
                    if not any(src_dir.iterdir()):
                        src_dir.rmdir()
                        src_dir = src_dir.parent
                    else:
                        break
                except OSError:
                    break

        except Exception as e:
            log.error(f"Failed to move {current_path} -> {target_path}: {e}")
            errors += 1

    await db.commit()

    # Update FTS index for moved tracks
    from backend.database import update_fts_index
    for track in tracks:
        if track.file_path != current_path:
            await update_fts_index(
                db, track.id, track.title,
                track.artist.name if track.artist else None,
                track.album.title if track.album else None,
            )
    await db.commit()

    return {"moved": moved, "errors": errors}
