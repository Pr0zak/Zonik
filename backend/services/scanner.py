"""Library file scanner - reads audio files, parses tags, populates DB."""
from __future__ import annotations

import hashlib
import re
import logging
import uuid
from datetime import datetime
from pathlib import Path

import mutagen
from mutagen.flac import FLAC
from mutagen.mp3 import MP3
from mutagen.mp4 import MP4
from mutagen.oggopus import OggOpus
from mutagen.oggvorbis import OggVorbis
from sqlalchemy import select, delete, func, text
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.orm import selectinload

from backend.config import get_settings
from backend.models.track import Track
from backend.models.artist import Artist
from backend.models.album import Album

log = logging.getLogger(__name__)

AUDIO_EXTENSIONS = {".flac", ".mp3", ".m4a", ".ogg", ".opus", ".wav", ".wma", ".aac"}

# Higher = better quality format
FORMAT_QUALITY = {"flac": 10, "wav": 9, "alac": 8, "aiff": 8, "m4a": 5, "ogg": 4, "opus": 4, "mp3": 3, "aac": 3, "wma": 2}

MIME_MAP = {
    ".flac": "audio/flac",
    ".mp3": "audio/mpeg",
    ".m4a": "audio/mp4",
    ".ogg": "audio/ogg",
    ".opus": "audio/opus",
    ".wav": "audio/wav",
    ".wma": "audio/x-ms-wma",
    ".aac": "audio/aac",
}

FORMAT_MAP = {
    ".flac": "flac",
    ".mp3": "mp3",
    ".m4a": "m4a",
    ".ogg": "ogg",
    ".opus": "opus",
    ".wav": "wav",
    ".wma": "wma",
    ".aac": "aac",
}


def _stable_id(path: str) -> str:
    """Generate a stable ID from the file path."""
    return hashlib.md5(path.encode()).hexdigest()


async def _new_track_id(db: AsyncSession, rel_path: str) -> str:
    """The ID for a track being added at `rel_path`.

    A track's ID is born from its first path (md5) but is not tied to it afterwards: a move
    keeps the ID and only changes `file_path`, so favorites, playlists, history and the apps'
    caches stay attached. That means a moved track can still hold the md5 of a path a new file
    now lands on, in which case the new track gets a random ID instead.
    """
    candidate = _stable_id(rel_path)
    if await db.get(Track, candidate) is None:
        return candidate
    return uuid.uuid4().hex


def _norm_title(s: str | None) -> str:
    return re.sub(r"\W+", "", (s or "").lower())


# A scan that finds more tracks missing than this deletes none of them: that many vanishing
# at once means an unmounted share or a mass rename, not deleted music.
ORPHAN_GUARD_MIN = 50
ORPHAN_GUARD_FRACTION = 0.02


def orphan_limit(files_present: int) -> int:
    """How many missing files may be removed from the library in one go."""
    return max(ORPHAN_GUARD_MIN, int(files_present * ORPHAN_GUARD_FRACTION))


def find_audio_files(music_dir: Path) -> list[Path]:
    """Every audio file under music_dir, whatever the case of its extension (.mp3, .MP3)."""
    return [f for f in music_dir.rglob("*") if f.suffix.lower() in AUDIO_EXTENSIONS and f.is_file()]


def _get_tag(audio, keys: list[str], default=None):
    """Extract a tag value trying multiple key names."""
    for key in keys:
        val = audio.get(key)
        if val:
            if isinstance(val, list):
                return str(val[0])
            return str(val)
    return default


def _get_int_tag(audio, keys: list[str], default=None) -> int | None:
    val = _get_tag(audio, keys)
    if val is None:
        return default
    try:
        # Handle "3/12" format
        return int(str(val).split("/")[0])
    except (ValueError, IndexError):
        return default


def _parse_filename(stem: str) -> dict:
    """Parse artist, title, and track number from a filename stem.

    Handles common patterns:
      '03 - Artist - Title'
      'Artist - Title'
      '03. Artist - Title'
      '126 - 7A - Artist - Title'  (Beatport style)
    """
    import re
    result: dict = {}
    s = stem.strip()

    # Strip leading track number (01, 03., 126 - 7A -)
    m = re.match(r"^(\d{1,3})[\s.\-]+(?:\d+[A-Za-z][\s.\-]+)?(.*)$", s)
    if m:
        result["track_number"] = int(m.group(1))
        s = m.group(2).strip()

    # Split on " - " (the standard artist-title separator)
    parts = re.split(r"\s+[-–—]\s+", s, maxsplit=1)
    if len(parts) == 2:
        result["artist"] = parts[0].strip()
        result["title"] = parts[1].strip()
    else:
        result["title"] = s

    return result


def parse_audio_file(file_path: Path, music_dir: Path) -> dict | None:
    """Parse tags from an audio file, return a dict of track fields."""
    if file_path.stat().st_size == 0:
        return None  # Skip empty/corrupt files silently
    try:
        audio = mutagen.File(str(file_path), easy=True)
        if audio is None:
            return None
    except Exception as e:
        log.warning(f"Failed to read tags from {file_path}: {e}")
        return None

    rel_path = str(file_path.relative_to(music_dir))
    suffix = file_path.suffix.lower()

    # Get audio info
    info = audio.info if audio.info else None
    duration = info.length if info else None
    bitrate = getattr(info, "bitrate", None)
    sample_rate = getattr(info, "sample_rate", None)
    bit_depth = getattr(info, "bits_per_sample", None)

    title = _get_tag(audio, ["title"])
    artist_name = _get_tag(audio, ["artist", "albumartist"])
    album_title = _get_tag(audio, ["album"])
    track_number = _get_int_tag(audio, ["tracknumber"])

    # Fallback: parse "Artist - Title" from filename when tags are missing
    if not title or not artist_name:
        parsed_name = _parse_filename(file_path.stem)
        if not title:
            title = parsed_name.get("title") or file_path.stem
        if not artist_name:
            artist_name = parsed_name.get("artist")
        if not track_number and parsed_name.get("track_number"):
            track_number = parsed_name["track_number"]
        if not album_title:
            # Try parent folder as album (e.g., "Artist/Album/01 - Title.flac")
            parent = file_path.parent.name
            grandparent = file_path.parent.parent.name if file_path.parent.parent != music_dir else None
            if grandparent and parent != grandparent:
                album_title = parent
    disc_number = _get_int_tag(audio, ["discnumber"], default=1)
    genre = _get_tag(audio, ["genre"])
    year_str = _get_tag(audio, ["date", "year"])
    year = None
    if year_str:
        try:
            year = int(year_str[:4])
        except (ValueError, IndexError):
            pass

    musicbrainz_id = _get_tag(audio, ["musicbrainz_trackid", "musicbrainz_recordingid"])

    # ReplayGain
    rg_track = None
    rg_album = None
    rg_str = _get_tag(audio, ["replaygain_track_gain"])
    if rg_str:
        try:
            rg_track = float(rg_str.replace(" dB", ""))
        except ValueError:
            pass
    rg_str = _get_tag(audio, ["replaygain_album_gain"])
    if rg_str:
        try:
            rg_album = float(rg_str.replace(" dB", ""))
        except ValueError:
            pass

    return {
        "file_path": rel_path,
        "title": title,
        "artist_name": artist_name,
        "album_title": album_title,
        "track_number": track_number,
        "disc_number": disc_number,
        "duration_seconds": duration,
        "file_size": file_path.stat().st_size,
        "format": FORMAT_MAP.get(suffix, suffix.lstrip(".")),
        "bitrate": bitrate,
        "sample_rate": sample_rate,
        "bit_depth": bit_depth,
        "mime_type": MIME_MAP.get(suffix),
        "genre": genre,
        "year": year,
        "musicbrainz_id": musicbrainz_id,
        "replay_gain_track": rg_track,
        "replay_gain_album": rg_album,
    }


def extract_cover_art(file_path: Path, cache_dir: Path) -> str | None:
    """Extract embedded cover art to cache directory. Returns cached path or None."""
    try:
        audio = mutagen.File(str(file_path))
        if audio is None:
            return None

        art_data = None

        if isinstance(audio, FLAC):
            if audio.pictures:
                art_data = audio.pictures[0].data
        elif isinstance(audio, MP3):
            for tag in audio.tags.values() if audio.tags else []:
                if hasattr(tag, "data") and hasattr(tag, "mime"):
                    art_data = tag.data
                    break
        elif isinstance(audio, MP4):
            covr = audio.tags.get("covr") if audio.tags else None
            if covr:
                art_data = bytes(covr[0])
        elif isinstance(audio, (OggVorbis, OggOpus)):
            if hasattr(audio, "pictures") and audio.pictures:
                art_data = audio.pictures[0].data

        if art_data:
            art_hash = hashlib.md5(art_data).hexdigest()
            ext = "jpg"  # Default
            if art_data[:8] == b"\x89PNG\r\n\x1a\n":
                ext = "png"
            art_path = cache_dir / f"{art_hash}.{ext}"
            if not art_path.exists():
                cache_dir.mkdir(parents=True, exist_ok=True)
                art_path.write_bytes(art_data)
            return str(art_path)
    except Exception as e:
        log.debug(f"Failed to extract cover from {file_path}: {e}")
    return None


async def get_or_create_artist(db: AsyncSession, name: str) -> Artist:
    """Get existing artist or create new one."""
    artist_id = _stable_id(f"artist:{name.lower()}")
    # Check identity map first via get(), then DB
    artist = await db.get(Artist, artist_id)
    if artist:
        return artist
    artist = Artist(id=artist_id, name=name, sort_name=name)
    db.add(artist)
    return artist


async def get_or_create_album(db: AsyncSession, title: str, artist: Artist | None, year: int | None) -> Album:
    """Get existing album or create new one."""
    key = f"album:{title.lower()}:{artist.name.lower() if artist else 'unknown'}"
    album_id = _stable_id(key)
    # Check identity map first via get(), then DB
    album = await db.get(Album, album_id)
    if album:
        return album
    album = Album(
        id=album_id,
        title=title,
        artist_id=artist.id if artist else None,
        year=year,
    )
    db.add(album)
    return album


async def scan_library(db: AsyncSession, progress_callback=None) -> dict:
    """Scan the music directory and update the database.

    Args:
        progress_callback: Optional async callable(stats, total_files) called periodically.
    """
    settings = get_settings()
    music_dir = Path(settings.library.music_dir)
    cache_dir = Path(settings.library.cover_cache_dir)

    if not music_dir.exists():
        return {"error": f"Music directory not found: {music_dir}"}

    stats = {"scanned": 0, "added": 0, "updated": 0, "errors": 0}

    # Count total audio files first for progress tracking
    audio_files = find_audio_files(music_dir)
    total_files = len(audio_files)

    # Collect existing file paths
    result = await db.execute(select(Track.file_path))
    existing_paths = {row[0] for row in result.all()}

    # Tracks whose file is gone, indexed by size, so a file that turns up at a new path can be
    # recognised as the same recording moved or renamed rather than a new track. A rename does
    # not change the bytes: identical size, the same duration and the same title tag together
    # are a reliable match without reading the old file (which no longer exists).
    on_disk = {str(f.relative_to(music_dir)) for f in audio_files}
    missing_by_size: dict[int, list[Track]] = {}
    missing_paths = existing_paths - on_disk
    if missing_paths:
        rows = (await db.execute(select(Track).where(Track.file_path.in_(missing_paths)))).scalars().all()
        for row in rows:
            if row.file_size:
                missing_by_size.setdefault(row.file_size, []).append(row)
    stats["moved"] = 0

    fts_batch: list[tuple] = []

    for file_path in audio_files:
        stats["scanned"] += 1
        try:
            parsed = parse_audio_file(file_path, music_dir)
        except OSError as e:  # vanished or unreadable between the listing and now
            log.warning(f"Failed to read {file_path}: {e}")
            parsed = None
        if not parsed:
            stats["errors"] += 1
            # The file is there, only unreadable just now (a NAS hiccup, a bad tag). Left in
            # existing_paths, its track would be removed below as missing.
            existing_paths.discard(str(file_path.relative_to(music_dir)))
            continue

        rel_path = parsed["file_path"]
        track_id = None

        # Get or create artist
        artist = None
        if parsed["artist_name"]:
            artist = await get_or_create_artist(db, parsed["artist_name"])

        # Get or create album
        album = None
        if parsed["album_title"]:
            album = await get_or_create_album(db, parsed["album_title"], artist, parsed["year"])

        # Extract cover art
        cover_path = extract_cover_art(file_path, cache_dir)

        # Update album cover if we found one
        if cover_path and album and not album.cover_art_path:
            album.cover_art_path = cover_path

        track = None
        moved_from = None
        if rel_path in existing_paths:
            result = await db.execute(select(Track).where(Track.file_path == rel_path))
            track = result.scalar_one_or_none()
        else:
            # A file at a new path: is it a missing track that was moved or renamed?
            candidates = [
                t for t in missing_by_size.get(parsed["file_size"] or -1, [])
                if t.duration_seconds is not None and parsed["duration_seconds"] is not None
                and abs(t.duration_seconds - parsed["duration_seconds"]) <= 0.5
                and _norm_title(t.title) == _norm_title(parsed["title"])
            ]
            if len(candidates) == 1:
                track = candidates[0]
                missing_by_size[parsed["file_size"]].remove(track)
                moved_from = track.file_path
                existing_paths.discard(moved_from)
                track.file_path = rel_path
                stats["moved"] += 1
                log.info(f"Moved: {moved_from} -> {rel_path} (kept track {track.id})")

        if track is not None:
            track_id = track.id
            track.title = parsed["title"]
            track.artist_id = artist.id if artist else None
            track.album_id = album.id if album else None
            track.track_number = parsed["track_number"]
            track.disc_number = parsed["disc_number"]
            track.duration_seconds = parsed["duration_seconds"]
            track.file_size = parsed["file_size"]
            track.format = parsed["format"]
            track.bitrate = parsed["bitrate"]
            track.sample_rate = parsed["sample_rate"]
            track.bit_depth = parsed["bit_depth"]
            track.mime_type = parsed["mime_type"]
            track.genre = parsed["genre"]
            track.year = parsed["year"]
            track.musicbrainz_id = parsed["musicbrainz_id"]
            track.replay_gain_track = parsed["replay_gain_track"]
            track.replay_gain_album = parsed["replay_gain_album"]
            if cover_path:
                track.cover_art_path = cover_path
            if moved_from is None:
                stats["updated"] += 1
            existing_paths.discard(rel_path)
        else:
            # New track
            track_id = await _new_track_id(db, rel_path)
            track = Track(
                id=track_id,
                title=parsed["title"],
                artist_id=artist.id if artist else None,
                album_id=album.id if album else None,
                track_number=parsed["track_number"],
                disc_number=parsed["disc_number"],
                duration_seconds=parsed["duration_seconds"],
                file_path=rel_path,
                file_size=parsed["file_size"],
                format=parsed["format"],
                bitrate=parsed["bitrate"],
                sample_rate=parsed["sample_rate"],
                bit_depth=parsed["bit_depth"],
                mime_type=parsed["mime_type"],
                genre=parsed["genre"],
                year=parsed["year"],
                musicbrainz_id=parsed["musicbrainz_id"],
                cover_art_path=cover_path,
                replay_gain_track=parsed["replay_gain_track"],
                replay_gain_album=parsed["replay_gain_album"],
            )
            db.add(track)
            stats["added"] += 1

        # Accumulate FTS updates for batching
        fts_batch.append((track_id, parsed["title"], parsed["artist_name"], parsed["album_title"]))

        # Commit DB + FTS batch every 50 tracks. A commit, not a flush: SQLite has one write
        # lock, and a scan that only commits at the end holds it for its whole 15-25 minutes,
        # so every other write (plays, logins, downloads) waits 30 s and fails meanwhile.
        if stats["scanned"] % 50 == 0:
            from backend.database import update_fts_index
            for fts_tid, fts_title, fts_artist, fts_album in fts_batch:
                await update_fts_index(db, fts_tid, fts_title, fts_artist, fts_album)
            fts_batch.clear()
            await db.commit()
            if progress_callback:
                await progress_callback(stats, total_files)

    # Flush remaining FTS batch
    if fts_batch:
        from backend.database import update_fts_index
        for fts_tid, fts_title, fts_artist, fts_album in fts_batch:
            await update_fts_index(db, fts_tid, fts_title, fts_artist, fts_album)
        fts_batch.clear()

    await db.commit()

    # Remove orphaned tracks (DB entries whose files no longer exist)
    stats["orphans_removed"] = 0
    guard = orphan_limit(len(on_disk))
    if len(existing_paths) > guard:
        stats["orphans_skipped"] = len(existing_paths)
        log.warning(
            f"{len(existing_paths)} tracks are missing from disk (more than {guard}); not deleting "
            "any — an unmounted share or a mass rename looks like this. Their favorites, playlists "
            "and history are kept; a scan after the files are back (or matched as moves) settles it."
        )
    elif existing_paths:
        orphan_result = await db.execute(
            select(Track.id).where(Track.file_path.in_(existing_paths))
        )
        orphan_ids = [row[0] for row in orphan_result.all()]
        if orphan_ids:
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
            for tid in orphan_ids:
                await db.execute(text("DELETE FROM tracks_fts WHERE track_id = :tid"), {"tid": tid})
            await db.execute(delete(Track).where(Track.id.in_(orphan_ids)))
            stats["orphans_removed"] = len(orphan_ids)
            log.info(f"Removed {len(orphan_ids)} orphaned tracks")

    # Update album track counts + clean up empty albums/artists
    albums = (await db.execute(select(Album))).scalars().all()
    for album in albums:
        count = (await db.execute(
            select(func.count(Track.id)).where(Track.album_id == album.id)
        )).scalar()
        album.track_count = count

    # Remove empty albums and artists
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

    log.info(f"Scan complete: {stats}")
    return stats


def _normalize_title(s: str) -> str:
    """Normalize a title for matching (lowercase, strip parentheticals, non-alphanum)."""
    import re
    if not s:
        return ""
    s = s.lower().strip()
    s = re.sub(r"\s*\(.*?\)\s*", " ", s)
    s = re.sub(r"\s*\[.*?\]\s*", " ", s)
    s = re.sub(r"[^a-z0-9\s]", "", s)
    return re.sub(r"\s+", " ", s).strip()


def _quality_rank(fmt: str, file_size: int) -> tuple[int, int]:
    """Return (format_rank, file_size) for quality comparison."""
    return (FORMAT_QUALITY.get(fmt, 0), file_size)


def _same_song(dl_title: str, target_title: str, dl_artist: str = "", target_artist: str = "") -> bool:
    """Heuristic: is the downloaded file the same song as the upgrade target? Strips
    artist words (some libraries embed the artist into the title) and stopwords, then
    requires strong symmetric word overlap. Accepts 'Vicious' for a target titled
    'Artist - Vicious'; rejects 'Genesis x Phantom' for 'Genesis'."""
    stop = {"feat", "ft", "the", "a", "x", "and", "vs", "with"}
    artist_words = (set(_normalize_title(dl_artist or "").split())
                    | set(_normalize_title(target_artist or "").split()))

    def words(t: str) -> set[str]:
        return set(_normalize_title(t or "").split()) - artist_words - stop

    wa, wb = words(dl_title), words(target_title)
    if not wa or not wb:
        # One title is all artist/stopwords — fall back to a loose normalized compare.
        na, nb = _normalize_title(dl_title or ""), _normalize_title(target_title or "")
        return bool(na) and bool(nb) and (na in nb or nb in na)
    inter = wa & wb
    return len(inter) / max(len(wa), len(wb)) >= 0.6


async def _find_existing_track(db: AsyncSession, title: str, artist_name: str) -> Track | None:
    """Find an existing library track with the same normalized title and artist.

    Uses two-pass matching:
    1. Exact SQL match (fast, covers most cases)
    2. Normalized fuzzy match (catches 'feat.' variations, cross-artist dupes)
    """
    if not title:
        return None
    norm_title = _normalize_title(title)
    norm_artist = _normalize_title(artist_name)
    if not norm_title or not norm_artist:
        return None

    # Pass 1: Exact SQL match (fast)
    result = await db.execute(
        select(Track).join(Artist, Track.artist_id == Artist.id).where(
            func.lower(Track.title) == title.lower(),
            func.lower(Artist.name) == artist_name.lower(),
        ).limit(10)
    )
    for track in result.scalars().all():
        if _normalize_title(track.title) == norm_title:
            return track

    # Pass 2: Normalized match — strips feat, parentheticals, punctuation
    # Use LIKE with the core title to get candidates, then filter in Python
    from backend.services.cleanup import _normalize_for_dedup, _normalize_artist_for_dedup
    norm_t = _normalize_for_dedup(title)
    norm_a = _normalize_artist_for_dedup(artist_name)
    if not norm_t or not norm_a:
        return None

    # Get candidate tracks with similar titles (SQL LIKE on first few words)
    core_words = norm_t.split()[:3]
    if not core_words:
        return None
    like_pattern = f"%{core_words[0]}%"
    result2 = await db.execute(
        select(Track).options(selectinload(Track.artist)).where(
            func.lower(Track.title).like(like_pattern),
        ).limit(100)
    )
    for track in result2.scalars().all():
        if (_normalize_for_dedup(track.title or "") == norm_t
                and _normalize_artist_for_dedup(track.artist.name if track.artist else "") == norm_a):
            return track

    return None


async def import_downloaded_file(
    db: AsyncSession,
    save_path: str,
    artist_hint: str = "",
    target_track_id: str | None = None,
    reasons: list[str] | None = None,
    existing_ids: list[str] | None = None,
    wanted: tuple[str, str, str] | None = None,
) -> str | None:
    """Move a downloaded file into the music library and index it.

    If a track with the same title+artist already exists and the new file
    is higher quality, replaces the old file (upgrade). Otherwise imports
    as a new track.

    Returns the track ID on success, or None when the file isn't imported. Pass
    `reasons` to learn why: a short user-facing sentence is appended to it. (Most
    rejections are deliberate — duplicate, not an upgrade, wrong song — and the
    download job used to report all of them as "empty, truncated, or unreadable".)

    Pass `existing_ids` to learn which library track made a download redundant:
    when the file is rejected because the library already has that song at
    equal or better quality, its id is appended, so the caller can hand the
    listener the track they asked for instead of a failure.

    Pass `wanted` = (artist, title, the peer's path) when Zonik chose the file itself:
    a file whose tags name another song is refused. Leave it out when a person picked
    the file. An upgrade (`target_track_id`) is compared with its own track instead.
    """
    import shutil

    def _why(msg: str) -> None:
        if reasons is not None:
            reasons.append(msg)

    src = Path(save_path)
    if not src.exists():
        log.warning(f"[import] File not found: {save_path}")
        _why("the downloaded file was missing when import started")
        return None
    if src.stat().st_size == 0:
        log.warning(f"[import] Empty file (0 bytes), skipping: {save_path}")
        src.unlink(missing_ok=True)
        _why("empty file from peer")
        return None

    settings = get_settings()
    music_dir = Path(settings.library.music_dir)
    cache_dir = Path(settings.library.cover_cache_dir)

    # Parse tags to get artist name for directory structure
    parsed = parse_audio_file(src, src.parent)
    if not parsed:
        log.warning(f"[import] Could not parse audio tags: {save_path}")
        _why("not readable audio")
        return None

    new_fmt = parsed["format"] or ""
    new_size = parsed["file_size"] or src.stat().st_size

    if wanted and not target_track_id:
        from backend.services.soulseek import is_requested_song
        want_artist, want_title, peer_path = wanted
        if not is_requested_song(want_artist, want_title, parsed["artist_name"], parsed["title"], peer_path):
            log.warning(f"[import] Asked for '{want_artist} - {want_title}', got "
                        f"'{parsed['artist_name']} - {parsed['title']}' — discarding")
            src.unlink(missing_ok=True)
            _why(f"got '{parsed['title']}' by {parsed['artist_name'] or 'an unknown artist'}, not the song asked for")
            return None

    # --- Resolve the track to match/replace ---
    if target_track_id:
        # This download fulfils a SPECIFIC upgrade. Use the exact target track
        # instead of fuzzy-matching the download's tags (which fails when the
        # original title is messy, e.g. the artist is embedded into the title).
        existing = (await db.execute(
            select(Track).options(selectinload(Track.artist)).where(Track.id == target_track_id)
        )).scalar_one_or_none()
        if existing is not None:
            target_artist = existing.artist.name if existing.artist else ""
            if not _same_song(parsed["title"], existing.title, parsed["artist_name"] or artist_hint, target_artist):
                log.warning(f"[import] Upgrade download '{parsed['title']}' != target '{existing.title}' — discarding")
                await _mark_upgrade_failed(db, existing.id, "Downloaded file is not the same track")
                src.unlink(missing_ok=True)
                _why(f"got '{parsed['title']}', not the track being upgraded")
                return None
            if _quality_rank(new_fmt, new_size) <= _quality_rank(existing.format or "", existing.file_size or 0):
                log.info(f"[import] Upgrade for '{existing.title}' not higher quality — keeping original")
                await _mark_upgrade_failed(db, existing.id, "Downloaded file is not higher quality")
                src.unlink(missing_ok=True)
                _why(f"the {new_fmt or 'downloaded'} file is no better than the {existing.format or 'current'} one")
                return None
    else:
        existing = await _find_existing_track(db, parsed["title"], parsed["artist_name"] or artist_hint)
    if existing:
        old_quality = _quality_rank(existing.format or "", existing.file_size or 0)
        new_quality = _quality_rank(new_fmt, new_size)
        if new_quality > old_quality:
            # --- Upgrade: replace the old file. Ordering is safety-critical. Pick a
            # destination free on disk AND not already owned by another track row,
            # move the new file in, do the DB swap + COMMIT, and only THEN delete the
            # old file. If the swap fails we roll back and remove the just-moved new
            # file; the old file + track row stay intact. Deleting the old file before
            # the insert is exactly how tracks got orphaned — once via an FK violation,
            # once via a UNIQUE file_path collision with a stale/duplicate row.
            from backend.database import update_fts_index
            old_path = music_dir / existing.file_path if existing.file_path else None
            existing_id = existing.id
            new_title = existing.title
            folder_name = parsed["artist_name"] or artist_hint or "Unknown Artist"
            folder_name = "".join(c for c in folder_name if c not in '<>:"/\\|?*').strip() or "Unknown Artist"
            dest_dir = music_dir / folder_name
            dest_dir.mkdir(parents=True, exist_ok=True)

            async def _db_owner(rel: str):
                row = (await db.execute(select(Track.id).where(Track.file_path == rel))).first()
                return row[0] if row else None

            # Find a dest path that's free on disk AND not owned by a *different* track
            # row — otherwise the insert below UNIQUE-violates on tracks.file_path.
            base = dest_dir / src.name
            dest = base
            idx = 0
            while True:
                rel_path = str(dest.relative_to(music_dir))
                disk_clash = dest.exists() and dest != src
                owner = await _db_owner(rel_path)
                db_clash = owner is not None and owner != existing_id
                if not disk_clash and not db_clash:
                    break
                idx += 1
                if idx >= 100:
                    log.warning(f"[import] No free destination for {base.name}; aborting upgrade")
                    src.unlink(missing_ok=True)
                    if target_track_id:
                        await _mark_upgrade_failed(db, existing_id, "No free destination slot for upgrade")
                    _why("no free file name in the library folder")
                    return None
                dest = dest_dir / f"{base.stem} ({idx}){base.suffix}"

            try:
                shutil.move(str(src), str(dest))
            except Exception as e:
                log.warning(f"[import] Failed to move {src} → {dest}: {e}")
                _why(f"couldn't move it into the library: {e}")
                return None

            # Re-parse from the new location.
            parsed = parse_audio_file(dest, music_dir)
            if not parsed:
                return None
            rel_path = parsed["file_path"]
            new_track_id = _stable_id(rel_path)
            if new_track_id != existing_id and await db.get(Track, new_track_id) is not None:
                # A moved track still holds this path's md5; take a fresh ID instead.
                new_track_id = uuid.uuid4().hex

            try:
                if new_track_id != existing_id:
                    # New file path → new id. Copy relationships onto a fresh row.
                    new_track = Track(
                        id=new_track_id,
                        title=existing.title,
                        artist_id=existing.artist_id,
                        album_id=existing.album_id,
                        track_number=existing.track_number,
                        disc_number=existing.disc_number,
                        duration_seconds=parsed["duration_seconds"],
                        file_path=rel_path,
                        file_size=parsed["file_size"],
                        format=parsed["format"],
                        bitrate=parsed["bitrate"],
                        sample_rate=parsed["sample_rate"],
                        bit_depth=parsed["bit_depth"],
                        mime_type=parsed["mime_type"],
                        genre=existing.genre,
                        year=existing.year,
                        musicbrainz_id=existing.musicbrainz_id,
                        cover_art_path=existing.cover_art_path,
                        replay_gain_track=parsed["replay_gain_track"],
                        replay_gain_album=parsed["replay_gain_album"],
                        play_count=existing.play_count,
                    )
                    new_track.rating = existing.rating
                    # FK-safe order: INSERT new first, repoint FK refs, THEN delete the
                    # old row. (PRAGMA foreign_keys=OFF is a no-op inside a transaction.)
                    # Detach `existing` so stale edits aren't flushed onto the doomed row.
                    db.expunge(existing)
                    db.add(new_track)
                    await db.flush()  # new_track_id now exists in `tracks`

                    for tbl in ("favorites", "play_history", "user_track_stats", "track_upgrades", "playlist_tracks", "bookmarks"):
                        await db.execute(
                            text(f"UPDATE {tbl} SET track_id = :new WHERE track_id = :old"),
                            {"new": new_track_id, "old": existing_id},
                        )
                    for tbl in ("track_analysis", "track_embeddings"):
                        await db.execute(
                            text(f"DELETE FROM {tbl} WHERE track_id = :old"),
                            {"old": existing_id},
                        )
                    await db.execute(
                        text("UPDATE play_queue SET current_track_id = :new WHERE current_track_id = :old"),
                        {"new": new_track_id, "old": existing_id},
                    )
                    await db.execute(text("DELETE FROM tracks WHERE id = :old"), {"old": existing_id})
                    await db.flush()
                    await update_fts_index(db, new_track_id, new_title, parsed["artist_name"], parsed["album_title"])
                    await db.commit()
                    final_id = new_track_id
                else:
                    # Same path (e.g. recovering an orphaned row) — update in place.
                    existing.file_path = rel_path
                    existing.file_size = parsed["file_size"]
                    existing.format = parsed["format"]
                    existing.bitrate = parsed["bitrate"]
                    existing.sample_rate = parsed["sample_rate"]
                    existing.bit_depth = parsed["bit_depth"]
                    existing.mime_type = parsed["mime_type"]
                    existing.duration_seconds = parsed["duration_seconds"]
                    await update_fts_index(db, existing_id, existing.title, parsed["artist_name"], parsed["album_title"])
                    await db.commit()
                    final_id = existing_id
            except Exception as e:
                # DB swap failed — roll back and remove the just-moved new file. The
                # old file + track row are untouched, so nothing is orphaned.
                await db.rollback()
                log.warning(f"[import] DB replace failed for '{parsed.get('title')}' → keeping original: {e}")
                try:
                    dest.unlink(missing_ok=True)
                except Exception:
                    pass
                if target_track_id:
                    await _mark_upgrade_failed(db, existing_id, f"Import replace failed: {str(e)[:200]}")
                _why("replacing the old file failed; the original was kept")
                return None

            # DB swap committed — now it's safe to delete the old physical file.
            if old_path and old_path.exists() and old_path != dest:
                try:
                    old_path.unlink()
                    log.info(f"[import] Upgrade: removed old {old_path.name}")
                except Exception as e:
                    log.warning(f"[import] Could not delete old file {old_path}: {e}")

            log.info(f"[import] Upgraded: {parsed['artist_name']} — {parsed['title']} → {new_fmt}")
            await _mark_upgrade_completed(db, final_id, new_fmt, parsed["bitrate"], parsed["file_size"])
            return final_id
        else:
            # Not an upgrade — check if it's a different version (remix etc)
            # by comparing normalized titles more strictly (with parentheticals)
            existing_title = (existing.title or "").lower().strip()
            new_title = (parsed["title"] or "").lower().strip()
            if existing_title == new_title:
                # Exact same title, not an upgrade — skip (duplicate)
                log.info(f"[import] Duplicate skipped (library has equal/better): {parsed['title']}")
                await _mark_upgrade_failed(db, existing.id, "Downloaded file is not higher quality")
                src.unlink(missing_ok=True)
                _why(f"already in the library as {existing.format or 'a'} at equal or better quality")
                if existing_ids is not None:
                    existing_ids.append(existing.id)
                return None
            # Different version (remix, acoustic, live, etc.) — fall through to normal import

    # --- Normal import (new track) ---
    folder_name = parsed["artist_name"] or artist_hint or "Unknown Artist"
    folder_name = "".join(c for c in folder_name if c not in '<>:"/\\|?*').strip()
    if not folder_name:
        folder_name = "Unknown Artist"

    dest_dir = music_dir / folder_name
    dest_dir.mkdir(parents=True, exist_ok=True)
    dest = dest_dir / src.name

    # Handle name collision — if same filename exists, it's likely a duplicate
    if dest.exists() and dest != src:
        # Compare file sizes — if similar (within 10%), it's the same file
        existing_size = dest.stat().st_size
        new_size = src.stat().st_size
        if existing_size > 0 and abs(existing_size - new_size) / existing_size < 0.10:
            log.info(f"[import] Skipping duplicate file (same name, similar size): {src.name}")
            src.unlink(missing_ok=True)
            _why("the same file is already in the library")
            if existing_ids is not None:
                dup_id = (await db.execute(
                    select(Track.id).where(Track.file_path == str(dest))
                )).scalar_one_or_none()
                if dup_id:
                    existing_ids.append(dup_id)
            return None
        # Different size — genuinely different file, add suffix
        stem, ext = dest.stem, dest.suffix
        for i in range(1, 100):
            dest = dest_dir / f"{stem} ({i}){ext}"
            if not dest.exists():
                break

    try:
        shutil.move(str(src), str(dest))
    except Exception as e:
        log.warning(f"[import] Failed to move {src} → {dest}: {e}")
        _why(f"couldn't move it into the library: {e}")
        return None

    # Re-parse from new location
    parsed = parse_audio_file(dest, music_dir)
    if not parsed:
        return None

    rel_path = parsed["file_path"]
    track_id = await _new_track_id(db, rel_path)

    artist = None
    if parsed["artist_name"]:
        artist = await get_or_create_artist(db, parsed["artist_name"])

    album = None
    if parsed["album_title"]:
        album = await get_or_create_album(db, parsed["album_title"], artist, parsed["year"])

    cover_path = extract_cover_art(dest, cache_dir)
    if cover_path and album and not album.cover_art_path:
        album.cover_art_path = cover_path

    track = Track(
        id=track_id,
        title=parsed["title"],
        artist_id=artist.id if artist else None,
        album_id=album.id if album else None,
        track_number=parsed["track_number"],
        disc_number=parsed["disc_number"],
        duration_seconds=parsed["duration_seconds"],
        file_path=rel_path,
        file_size=parsed["file_size"],
        format=parsed["format"],
        bitrate=parsed["bitrate"],
        sample_rate=parsed["sample_rate"],
        bit_depth=parsed["bit_depth"],
        mime_type=parsed["mime_type"],
        genre=parsed["genre"],
        year=parsed["year"],
        musicbrainz_id=parsed["musicbrainz_id"],
        cover_art_path=cover_path,
        replay_gain_track=parsed["replay_gain_track"],
        replay_gain_album=parsed["replay_gain_album"],
    )
    db.add(track)

    from backend.database import update_fts_index
    await update_fts_index(
        db, track_id, parsed["title"],
        parsed["artist_name"], parsed["album_title"],
    )
    await db.commit()
    log.info(f"[import] Indexed: {parsed['artist_name']} — {parsed['title']} → {rel_path}")
    return track_id


async def _mark_upgrade_completed(db, track_id: str, fmt: str, bitrate: int | None, file_size: int | None):
    """Mark a TrackUpgrade as completed after successful upgrade import.

    Matches `pending`, `queued`, or `downloading` rows — auto-downloads triggered
    by the scheduled upgrade_scan task leave rows at `pending` since they don't
    go through the manual /upgrades/start flow.
    """
    try:
        from backend.models.upgrade import TrackUpgrade
        from sqlalchemy import update
        result = await db.execute(
            update(TrackUpgrade)
            .where(TrackUpgrade.track_id == track_id, TrackUpgrade.status.in_(["pending", "queued", "downloading"]))
            .values(status="completed", upgraded_format=fmt, upgraded_bitrate=bitrate, upgraded_file_size=file_size, completed_at=datetime.utcnow(), updated_at=datetime.utcnow())
        )
        if result.rowcount:
            await db.commit()
            log.info(f"[import] TrackUpgrade for {track_id} marked completed ({result.rowcount} rows)")
        else:
            log.debug(f"[import] No TrackUpgrade found for {track_id}")
    except Exception as e:
        log.debug(f"[import] TrackUpgrade update skipped: {e}")


async def _mark_upgrade_failed(db, track_id: str, message: str):
    """Mark a TrackUpgrade as failed when download is not an upgrade.

    Matches `pending`, `queued`, or `downloading` rows (see _mark_upgrade_completed).
    """
    try:
        from backend.models.upgrade import TrackUpgrade
        from sqlalchemy import update
        result = await db.execute(
            update(TrackUpgrade)
            .where(TrackUpgrade.track_id == track_id, TrackUpgrade.status.in_(["pending", "queued", "downloading"]))
            .values(status="failed", error_message=message, updated_at=datetime.utcnow())
        )
        if result.rowcount:
            await db.commit()
            log.info(f"[import] TrackUpgrade for {track_id} marked failed: {message}")
    except Exception as e:
        log.debug(f"[import] TrackUpgrade update skipped: {e}")


def cleanup_download_dir(max_age_hours: int = 24) -> dict:
    """Remove stale per-job folders from Zonik's own staging directory.

    Transfers are written to `<soulseek.staging_dir>/<job_id>/...` and each job
    removes its own folder when it finishes, so this only sweeps up what a crash
    or restart left behind. It never touches the NAS `download_dir` (a shared
    folder other downloaders use), never touches a path an active transfer owns,
    and never removes anything modified in the last hour — including zero-byte
    files, which is what a transfer looks like the moment it opens its file.
    """
    import os
    import shutil
    import time

    result = {"removed": 0, "freed_bytes": 0}
    settings = get_settings()
    staging_cfg = (settings.soulseek.staging_dir or "").strip()
    if not staging_cfg:
        return result
    staging = Path(staging_cfg)
    if staging.is_symlink() or not staging.is_dir():
        return result
    staging = staging.resolve()

    # Refuse to sweep the NAS download dir, or anything that contains it or sits inside it.
    try:
        dl_dir = Path(settings.soulseek.download_dir).resolve() if settings.soulseek.download_dir else None
    except OSError:
        dl_dir = None
    if staging == Path(staging.anchor) or (
        dl_dir is not None and (staging == dl_dir or staging in dl_dir.parents or dl_dir in staging.parents)
    ):
        log.warning(f"[cleanup] Refusing to clean {staging}: it overlaps download_dir {dl_dir}")
        return result

    # Top-level staging entries an active transfer owns (by save path or job folder).
    protected: set[str] = set()
    try:
        from backend.soulseek import get_client
        client = get_client()
        if client is not None:
            for owned in client.transfers.active_paths():
                try:
                    rel = Path(owned).resolve().relative_to(staging)
                except (ValueError, OSError):
                    continue
                if rel.parts:
                    protected.add(rel.parts[0])
    except Exception as e:
        log.debug(f"[cleanup] Could not read active transfers: {e}")

    # Anything touched within the last hour (or younger than max_age) stays.
    cutoff = time.time() - max(max_age_hours * 3600, 3600)

    for entry in list(staging.iterdir()):
        if entry.name in protected or entry.is_symlink():
            continue  # active transfer; or a link Zonik never makes — don't follow it
        try:
            st = entry.lstat()
        except OSError:
            continue
        newest = st.st_mtime
        size = st.st_size if entry.is_file() else 0
        if entry.is_dir():
            for root, dirs, files in os.walk(entry, followlinks=False):
                for name in dirs + files:
                    try:
                        sub = os.lstat(os.path.join(root, name))
                    except OSError:
                        continue
                    newest = max(newest, sub.st_mtime)
                    if name in files:
                        size += sub.st_size
        if newest > cutoff:
            continue
        try:
            if entry.is_dir():
                shutil.rmtree(entry)
            else:
                entry.unlink()
        except OSError as e:
            log.warning(f"[cleanup] Could not remove {entry}: {e}")
            continue
        result["removed"] += 1
        result["freed_bytes"] += size
        log.info(f"[cleanup] Removed stale staging entry: {entry.name}")

    if result["removed"]:
        log.info(f"[cleanup] Removed {result['removed']} staging entries, "
                 f"freed {result['freed_bytes'] / (1024*1024):.1f} MB")
    return result
