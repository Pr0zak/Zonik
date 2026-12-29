"""The nightly enrichment job (backend/services/enrichment.py): which tracks a run takes, and
what it remembers about the ones it tried. No network."""
import asyncio
import time
from datetime import datetime, timedelta

import httpx
import pytest

import backend.services.enrichment as enrichment
import backend.services.sources as sources
from backend.database import async_session
from backend.models.enrichment import TrackEnrichment
from backend.models.track import Track

pytestmark = pytest.mark.asyncio
NOW = datetime(2026, 12, 29, 3, 30)


async def add(*tracks, tried=()):
    async with async_session() as db:
        for i, (tid, genre, cover) in enumerate(tracks):
            db.add(Track(id=tid, title=tid, file_path=f"/{tid}.mp3", genre=genre, cover_art_path=cover,
                         created_at=NOW - timedelta(days=100 - i)))
        await db.flush()
        for tid, days, answered in tried:
            db.add(TrackEnrichment(track_id=tid, tried_at=NOW - timedelta(days=days), answered=answered))
        await db.commit()


async def record(tid):
    async with async_session() as db:
        return await db.get(TrackEnrichment, tid)


async def test_due_tracks_are_untried_first_then_longest_ago(db_ready):
    await add(("old", None, "c"), ("new", "Rock", None), ("whole", "Rock", "c"),
              ("recent_miss", None, None), ("old_miss", None, None), ("busy_last_night", None, None),
              ("busy_just_now", None, None),
              tried=[("recent_miss", 5, True), ("old_miss", 31, True), ("busy_last_night", 1, False),
                     ("busy_just_now", 0.1, False)])
    async with async_session() as db:
        assert await enrichment.due_tracks(db, 10, NOW) == ["new", "old", "old_miss", "busy_last_night"]
        assert await enrichment.due_tracks(db, 1, NOW) == ["new"]


async def test_a_second_run_goes_on_where_the_first_stopped(db_ready, monkeypatch):
    await add(*[(f"t{i}", None, "c") for i in range(5)])
    seen = []

    async def fake(db, track):
        seen.append(track.id)
        if track.id == "t4":
            track.genre = "Rock"
            await db.commit()
            return {"genre": "Rock"}
        return {}
    monkeypatch.setattr(enrichment, "enrich_track", fake)
    steps = []

    async def progress(done, total):
        steps.append((done, total))
    first = await enrichment.enrich_batch(async_session, limit=3, on_progress=progress)
    assert (first["processed"], first["enriched"], first["no_match"]) == (3, 1, 2)
    assert steps == [(1, 3), (2, 3), (3, 3)]
    await enrichment.enrich_batch(async_session, limit=3)
    assert seen == ["t4", "t3", "t2", "t1", "t0"]
    assert (await enrichment.enrich_batch(async_session, limit=3))["due"] == 0


async def test_no_answer_is_not_recorded_as_no_match_and_ends_the_run(db_ready, monkeypatch):
    await add(*[(f"t{i:02}", None, "c") for i in range(20)])

    async def silent(db, track):
        # The lookups run in tasks of their own, as in the real pipeline.
        async def lookup():
            sources.note_no_answer()
        await asyncio.gather(lookup())
        return {}
    monkeypatch.setattr(enrichment, "enrich_track", silent)
    r = await enrichment.enrich_batch(async_session, limit=20)
    assert r["processed"] == r["no_answer"] == enrichment.GIVE_UP_AFTER and r["stopped"]
    assert (await record("t19")).answered is False
    assert await record("t00") is None


async def test_a_track_that_hangs_is_recorded_and_the_run_goes_on(db_ready, monkeypatch):
    await add(("b", None, "c"), ("a", None, "c"))
    monkeypatch.setattr(enrichment, "ENRICH_TRACK_TIMEOUT", 0.05)

    async def fake(db, track):
        if track.id == "a":
            await asyncio.sleep(5)
        return {}
    monkeypatch.setattr(enrichment, "enrich_track", fake)
    r = await enrichment.enrich_batch(async_session, limit=5)
    assert (r["processed"], r["no_answer"], r["no_match"]) == (2, 1, 1)
    assert (await record("a")).answered is False and (await record("b")).answered is True


async def test_the_run_ends_at_the_deadline(db_ready, monkeypatch):
    await add(("a", None, "c"))
    r = await enrichment.enrich_batch(async_session, limit=5, deadline=time.monotonic() - 1)
    assert r["processed"] == 0 and r["stopped"]


@pytest.mark.parametrize("busy, patient, body, sent", [
    (1, False, {"ok": 1}, 2), (3, False, None, 2), (3, True, {"ok": 1}, 4), (9, True, None, 4)])
async def test_a_busy_source_is_tried_more_often_by_a_batch(monkeypatch, busy, patient, body, sent):
    waits = []

    async def sleep(s):
        waits.append(s)
    monkeypatch.setattr(sources, "_sleep", sleep)
    client = sources.SourceClient("x", min_interval=0, retry_statuses=(503,))
    client.transport = httpx.MockTransport(
        lambda req: httpx.Response(503, headers={"Retry-After": "1"}) if client.requests <= busy
        else httpx.Response(200, json={"ok": 1}))
    p = sources.Patience() if patient else None
    token = sources.patience.set(p)
    try:
        assert await client.request_json("GET", "https://x.test/a") == body
    finally:
        sources.patience.reset(token)
    assert client.requests == sent
    if p:
        assert p.failures == (1 if body is None else 0)


async def test_the_scheduled_task_reports_what_it_did(db_ready, monkeypatch):
    import backend.workers.scheduler as scheduler
    from backend.models.job import Job
    from backend.models.schedule import ScheduleTask
    await add(("a", None, "c"), ("b", None, "c"), ("d", None, "c"))
    async with async_session() as db:
        db.add(ScheduleTask(task_name="enrichment", interval_hours=24, count=2, enabled=True))
        await db.commit()

    async def fake(db, track):
        return {}

    async def quiet(*_a, **_k):
        pass
    monkeypatch.setattr(enrichment, "enrich_track", fake)
    monkeypatch.setattr(scheduler, "broadcast_job_update", quiet)
    async with async_session() as db:
        await scheduler.run_task("enrichment", db, job_id="j")
    async with async_session() as db:
        job = await db.get(Job, "j")
        assert (job.status, job.progress, job.total) == ("completed", 2, 2)
