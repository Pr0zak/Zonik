"""Nightly audio analysis and vibe embeddings save in short batches (backend/services/batch_write.py).

On 2026-12-14 the two tasks overlapped: each held SQLite's write lock while processing the
next tracks, one timed out with "database is locked", and the failed session then failed
every remaining track in the vibe run. These tests pin the fix: no write lock is held while
a track is being processed, and a locked batch is kept and saved with the next one."""
import sqlite3
import uuid

import pytest
from sqlalchemy import func, select
from sqlalchemy.exc import OperationalError


def _db_path():
    from backend.config import get_settings
    return str(get_settings().database.path)


def _can_write_now() -> bool:
    """True when another connection can take the write lock without waiting."""
    con = sqlite3.connect(_db_path(), timeout=0.2)
    try:
        con.execute("BEGIN IMMEDIATE")
        con.execute("ROLLBACK")
        return True
    except sqlite3.OperationalError:
        return False
    finally:
        con.close()


async def _tracks(n):
    from backend.database import async_session
    from backend.models.track import Track
    async with async_session() as db:
        for i in range(n):
            db.add(Track(id=uuid.uuid4().hex, title=f"t{i}", file_path=f"/music/t{i}-{uuid.uuid4().hex}.flac"))
        await db.commit()


async def _embedding_count():
    from backend.database import async_session
    from backend.models.embedding import TrackEmbedding
    async with async_session() as db:
        return (await db.execute(select(func.count(TrackEmbedding.track_id)))).scalar()


@pytest.mark.asyncio
async def test_vibe_task_holds_no_write_lock_and_retries_a_locked_batch(db_ready, monkeypatch):
    import backend.services.embeddings as embeddings
    import backend.workers.scheduler as scheduler
    from backend.database import async_session
    from backend.models.job import Job

    await _tracks(25)
    lock_free = []

    async def fake_embed(path):
        lock_free.append(_can_write_now())
        return b"\x00" * 16
    monkeypatch.setattr(embeddings, "generate_embedding_async", fake_embed)

    real_save = scheduler.save_rows
    calls = []

    async def flaky_save(rows, what="rows"):
        calls.append(len(rows))
        if len(calls) == 1:  # the first batch meets a locked database
            return False
        return await real_save(rows, what)
    monkeypatch.setattr(scheduler, "save_rows", flaky_save)

    async def no_broadcast(*_a, **_k):
        pass
    monkeypatch.setattr(scheduler, "broadcast_job_update", no_broadcast)

    job_id = str(uuid.uuid4())
    async with async_session() as db:
        await scheduler.run_task("vibe_embeddings", db, job_id=job_id)

    assert lock_free and all(lock_free), "a write lock was held while a track was processed"
    assert calls[0] == 10 and calls[1] == 11  # the locked batch waited for the next one
    assert await _embedding_count() == 25
    async with async_session() as db:
        job = await db.get(Job, job_id)
    assert job.status == "completed"


@pytest.mark.asyncio
async def test_save_rows_reports_a_locked_database(db_ready, monkeypatch):
    import backend.services.batch_write as batch_write
    from backend.models.embedding import TrackEmbedding

    class Locked:
        async def __aenter__(self):
            return self

        async def __aexit__(self, *a):
            return False

        async def merge(self, row):
            raise OperationalError("INSERT", {}, sqlite3.OperationalError("database is locked"))

    monkeypatch.setattr(batch_write, "async_session", lambda: Locked())
    rows = [TrackEmbedding(track_id="x", embedding=b"\x00")]
    assert await batch_write.save_rows(rows) is False
    assert await batch_write.save_rows([]) is True
