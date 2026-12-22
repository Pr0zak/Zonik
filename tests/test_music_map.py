"""The sound atlas: rebuilt after the nightly sound data job, steady between rebuilds, with named areas."""
import uuid

import numpy as np
import pytest

pytest.importorskip("sklearn")

DIM = 64


def _sounds(per_group=60, groups=4, seed=3):
    rng = np.random.default_rng(seed)
    centres = rng.normal(size=(groups, DIM)) * 4
    return np.concatenate([c + rng.normal(size=(per_group, DIM)) for c in centres]).astype(np.float32)


def test_a_rebuild_with_new_tracks_keeps_areas_where_they_were():
    from backend.services.soundscape import _project_sync
    mat = _sounds()
    known = np.arange(len(mat)) % 6 != 0
    before = _project_sync(mat[known])
    prev = np.full((len(mat), 2), np.nan)
    prev[known] = before
    after = _project_sync(mat, prev)
    assert after.shape == (len(mat), 2) and 0 <= after.min() and after.max() <= 1
    for axis in (0, 1):
        assert np.corrcoef(before[:, axis], after[known][:, axis])[0, 1] > 0.8
    # New tracks land with their own group.
    group = np.arange(len(mat)) // 60
    for i in np.flatnonzero(~known):
        d = np.linalg.norm(after - after[i], axis=1)
        d[i] = 9
        assert group[d.argmin()] == group[i]


def test_the_first_layout_needs_no_earlier_one():
    from backend.services.soundscape import _project_sync
    mat = _sounds(20)
    assert not np.isnan(_project_sync(mat, np.full((len(mat), 2), np.nan))).any()


def test_sound_data_without_any_difference_does_not_crash():
    from backend.services.soundscape import _project_sync
    assert (_project_sync(np.zeros((25, 4), dtype=np.float32)) == 0.5).all()


def test_areas_are_named_after_what_sets_them_apart():
    from backend.services.map_regions import name_areas
    rng = np.random.default_rng(1)
    xy = np.concatenate([rng.normal(c, 0.03, size=(100, 2)) for c in ((0.2, 0.2), (0.8, 0.8))])
    genres = ["Pop; Deep House"] * 100 + ["Pop, Hip-Hop"] * 60 + ["Hip Hop"] * 40
    artists = [np.str_("Lane 8")] * 50 + ["Someone"] * 50 + ["Yeat"] * 70 + [None] * 30
    (areas,) = name_areas(xy, artists, genres, levels=(2,))
    by_style = {a["style"]: a for a in areas}
    assert set(by_style) == {"Deep house", "Hip hop"}
    assert by_style["Hip hop"]["artists"] == ["Yeat"] and by_style["Hip hop"]["family"] == "Hip Hop"
    assert "Lane 8" in by_style["Deep house"]["artists"]
    assert all(type(x) is str for a in areas for x in a["artists"])


def test_a_small_library_has_no_areas():
    from backend.services.map_regions import name_areas
    assert name_areas(np.zeros((30, 2)), [None] * 30, [None] * 30) == []


async def _library(mat, embedded):
    from backend.database import async_session
    from backend.models.embedding import TrackEmbedding
    from backend.models.track import Track
    ids = []
    async with async_session() as db:
        for i in range(len(mat)):
            tid = uuid.uuid4().hex
            db.add(Track(id=tid, title=f"t{i}", file_path=f"/music/{tid}.flac", genre="House"))
            ids.append(tid)
        await db.flush()
        for tid, row in zip(ids[:embedded], mat):
            db.add(TrackEmbedding(track_id=tid, embedding=row.tobytes()))
        await db.commit()


@pytest.fixture
def quiet(monkeypatch):
    import backend.workers.scheduler as scheduler

    async def no_broadcast(*_a, **_k):
        pass
    monkeypatch.setattr(scheduler, "broadcast_job_update", no_broadcast)
    return scheduler


@pytest.mark.asyncio
async def test_the_nightly_job_puts_new_tracks_on_the_atlas(db_ready, quiet, monkeypatch):
    import httpx
    import backend.services.embeddings as embeddings
    from backend.database import async_session
    from backend.main import app
    mat = _sounds()
    await _library(mat, embedded=200)
    left = iter(mat[200:])

    async def fake_embed(path):
        return next(left).tobytes()
    monkeypatch.setattr(embeddings, "generate_embedding_async", fake_embed)
    async with async_session() as db:
        await quiet.run_task("vibe_embeddings", db)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://t") as c:
        assert (await c.get("/api/map/health")).json()["unprojected"] == 0
        assert (await c.get("/api/map/soundscape")).json()["count"] == 240
        levels = (await c.get("/api/map/regions")).json()["levels"]
    assert levels and sum(a["n"] for a in levels[0]) == 240
    assert await quiet._rebuild_atlas() is None  # nothing new, nothing to do


@pytest.mark.asyncio
async def test_a_failed_rebuild_does_not_fail_the_job(db_ready, quiet, monkeypatch):
    import backend.services.soundscape as soundscape
    await _library(_sounds(5), embedded=20)

    async def broken(_db):
        raise RuntimeError("no")
    monkeypatch.setattr(soundscape, "compute_soundscape", broken)
    assert await quiet._rebuild_atlas() is None


@pytest.mark.asyncio
async def test_a_long_run_stops_in_time_and_keeps_its_work(db_ready, quiet, monkeypatch):
    import json
    from sqlalchemy import select
    import backend.services.analyzer as analyzer
    from backend.database import async_session
    from backend.models.job import Job
    await _library(_sounds(5), embedded=0)
    done = []

    async def fake(path):
        done.append(path)
        return {"bpm": 120.0}
    monkeypatch.setattr(analyzer, "analyze_track_async", fake)
    monkeypatch.setattr(quiet, "_tick_is_over", lambda: len(done) >= 7)
    async with async_session() as db:
        await quiet.run_task("audio_analysis", db)
        job = (await db.execute(select(Job).where(Job.type == "audio_analysis"))).scalar_one()
    assert job.status == "completed" and json.loads(job.result)["analyzed"] == 7


def test_only_a_long_file_is_cut_to_its_middle(monkeypatch, tmp_path):
    import types
    import mutagen
    from backend.services import analyzer
    length = {"v": 240.0}
    monkeypatch.setattr(mutagen, "File", lambda p: types.SimpleNamespace(info=types.SimpleNamespace(length=length["v"])))
    assert analyzer._excerpt_args(tmp_path / "a.mp3") == []
    length["v"] = 4800.0
    assert analyzer._excerpt_args(tmp_path / "a.mp3") == ["-ss", "1950", "-t", "900"]
