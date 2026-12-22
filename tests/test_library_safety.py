"""Cleanup, scans and scheduled playlists must not lose data when something goes wrong."""
import uuid
from pathlib import Path

import pytest
from sqlalchemy import func, select

import backend.models.mood  # noqa: F401  (registers its table; not in backend.models)


def _music() -> Path:
    from backend.config import get_settings
    root = Path(get_settings().library.music_dir)
    root.mkdir(parents=True, exist_ok=True)
    return root


async def _add_tracks(names, on_disk=True):
    from backend.database import async_session
    from backend.models.track import Track
    ids = []
    async with async_session() as db:
        for name in names:
            if on_disk:
                (_music() / name).write_bytes(b"audio")
            t = Track(id=uuid.uuid4().hex, title=name, file_path=name)
            ids.append(t.id)
            db.add(t)
        await db.commit()
    return ids


async def _count(model):
    from backend.database import async_session
    async with async_session() as db:
        return (await db.execute(select(func.count()).select_from(model))).scalar()


@pytest.fixture(autouse=True)
def clean_music():
    yield
    for f in _music().iterdir():
        f.unlink()


@pytest.mark.asyncio
async def test_orphan_cleanup_refuses_when_many_files_are_missing(db_ready):
    from backend.database import async_session
    from backend.models.track import Track
    from backend.services.cleanup import remove_orphaned_tracks
    await _add_tracks([f"gone{i}.mp3" for i in range(51)], on_disk=False)
    async with async_session() as db:
        res = await remove_orphaned_tracks(db)
    assert res["removed"] == 0 and res["skipped"] == 51 and res["error"]
    assert await _count(Track) == 51


@pytest.mark.asyncio
async def test_orphan_cleanup_removes_a_few(db_ready):
    from backend.database import async_session
    from backend.models.track import Track
    from backend.services.cleanup import remove_orphaned_tracks
    await _add_tracks(["gone.mp3"], on_disk=False)
    await _add_tracks(["here.mp3"])
    async with async_session() as db:
        assert (await remove_orphaned_tracks(db))["removed"] == 1
    assert await _count(Track) == 1


@pytest.mark.asyncio
async def test_failed_commit_keeps_the_duplicate_files(db_ready, monkeypatch):
    from backend.database import async_session
    from backend.models.track import Track
    from backend.services.cleanup import remove_duplicates
    ids = await _add_tracks(["a.mp3"])
    async with async_session() as db:
        async def boom():
            raise RuntimeError("database is locked")
        monkeypatch.setattr(db, "commit", boom)
        with pytest.raises(RuntimeError):
            await remove_duplicates(db, ids, delete_files=True)
    assert (_music() / "a.mp3").exists()
    assert await _count(Track) == 1


@pytest.mark.asyncio
async def test_duplicate_files_are_deleted_after_the_commit(db_ready):
    from backend.database import async_session
    from backend.services.cleanup import remove_duplicates
    ids = await _add_tracks(["a.mp3"])
    async with async_session() as db:
        res = await remove_duplicates(db, ids, delete_files=True)
    assert res == {"removed": 1, "files_deleted": 1, "files_failed": 0}
    assert not (_music() / "a.mp3").exists()


@pytest.mark.asyncio
async def test_scan_keeps_the_track_of_an_unreadable_file(db_ready):
    from backend.database import async_session
    from backend.models.track import Track
    from backend.services.scanner import scan_library
    await _add_tracks(["broken.mp3"])  # not real audio: the tag reader fails on it
    await _add_tracks(["gone.mp3"], on_disk=False)
    async with async_session() as db:
        stats = await scan_library(db)
    assert stats["errors"] == 1 and stats["orphans_removed"] == 1
    async with async_session() as db:
        assert (await db.execute(select(Track.file_path))).scalars().all() == ["broken.mp3"]


def test_scan_finds_upper_case_extensions():
    from backend.services.scanner import find_audio_files
    for name in ("a.mp3", "B.MP3", "c.Flac", "cover.JPG"):
        (_music() / name).write_bytes(b"x")
    assert sorted(f.name for f in find_audio_files(_music())) == ["B.MP3", "a.mp3", "c.Flac"]


async def _playlist_tracks(name):
    from backend.database import async_session
    from backend.models.playlist import Playlist, PlaylistTrack
    async with async_session() as db:
        lists = (await db.execute(select(Playlist).where(Playlist.name == name))).scalars().all()
        assert len(lists) <= 1
        if not lists:
            return None
        return (await db.execute(
            select(PlaylistTrack.track_id).where(PlaylistTrack.playlist_id == lists[0].id)
        )).scalars().all()


@pytest.mark.asyncio
async def test_auto_playlist_survives_a_failed_or_empty_chart(db_ready, monkeypatch):
    import backend.services.music_data as music_data
    from backend.database import async_session
    from backend.workers.scheduler import _run_auto_playlist
    ids = await _add_tracks(["Song One.mp3"])
    chart = [{"name": "Song One"}]

    async def chart_tracks(limit):
        if isinstance(chart, Exception):
            raise chart
        return chart
    monkeypatch.setattr(music_data, "chart_tracks", chart_tracks)

    async def run():
        async with async_session() as db:
            await _run_auto_playlist(db, "Weekly Top Tracks", "top_charts")

    await run()
    assert await _playlist_tracks("Weekly Top Tracks") == ids
    for chart in (RuntimeError("offline"), []):
        with pytest.raises(Exception):
            await run()
        assert await _playlist_tracks("Weekly Top Tracks") == ids
    chart = [{"name": "Not in the library"}]
    await run()
    assert await _playlist_tracks("Weekly Top Tracks") == ids
    chart = [{"name": "Song One"}]
    await run()  # replaced, not doubled
    assert await _playlist_tracks("Weekly Top Tracks") == ids


@pytest.mark.asyncio
async def test_unfavorites_playlist_is_replaced(db_ready):
    from backend.database import async_session
    from backend.workers.scheduler import _run_favorites_playlist, _run_unfavorites_playlist
    ids = await _add_tracks(["a.mp3", "b.mp3"])
    for _ in range(2):
        async with async_session() as db:
            await _run_unfavorites_playlist(db)
            await _run_favorites_playlist(db)
    assert sorted(await _playlist_tracks("Unfavorites")) == sorted(ids)
    assert await _playlist_tracks("Favorites") is None


@pytest.mark.asyncio
async def test_a_deleted_track_does_not_fail_its_batch(db_ready):
    from backend.models.embedding import TrackEmbedding
    from backend.services.batch_write import save_rows
    ids = await _add_tracks(["a.mp3", "b.mp3"])
    rows = [TrackEmbedding(track_id=t, embedding=b"\0" * 8) for t in (ids[0], "deleted", ids[1])]
    assert await save_rows(rows, "embeddings")
    assert await _count(TrackEmbedding) >= 2
