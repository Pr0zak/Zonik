"""Analysis workers are replaced regularly and the vibe model is unloaded after its job, so that
neither fills the container's memory (incident 2026-12-27)."""
import asyncio
import os
import time

import pytest

from backend.services import analyzer, beat_grid


def _pid(_arg=None):
    return os.getpid()


def _slow_pid(_arg=None):
    time.sleep(0.5)
    return os.getpid()


def _hang(_arg=None):
    time.sleep(60)


def _gone(pid):
    """True once the process has exited (a zombie counts)."""
    for _ in range(100):
        try:
            with open(f"/proc/{pid}/stat") as f:
                if f.read().rsplit(")", 1)[1].split()[0] == "Z":
                    return True
        except FileNotFoundError:
            return True
        time.sleep(0.1)
    return False


@pytest.fixture
def pools(monkeypatch):
    monkeypatch.setattr(analyzer.os, "cpu_count", lambda: 2)  # one worker, as on the server
    monkeypatch.setattr(analyzer, "_songs_taken", 0)
    analyzer.shutdown_analysis_pool()
    beat_grid._reset_pool()
    beat_grid._one_at_a_time = None
    yield monkeypatch
    analyzer.shutdown_analysis_pool()
    beat_grid._reset_pool()
    beat_grid._one_at_a_time = None


@pytest.mark.asyncio
async def test_the_analysis_worker_is_replaced_after_its_share(pools):
    pools.setattr(analyzer, "SONGS_PER_WORKER", 3)
    pools.setattr(analyzer, "analyze_track", _pid)
    pids = [await analyzer.analyze_track_async("x") for _ in range(7)]
    assert len(set(pids[:3])) == 1 and len(set(pids[3:6])) == 1
    assert len(set(pids)) == 3
    assert _gone(pids[0]) and _gone(pids[3])


@pytest.mark.asyncio
async def test_songs_already_queued_finish_in_the_old_worker(pools):
    pools.setattr(analyzer, "SONGS_PER_WORKER", 2)
    pools.setattr(analyzer, "analyze_track", _slow_pid)
    pids = await asyncio.gather(*(analyzer.analyze_track_async("x") for _ in range(5)))
    assert None not in pids
    assert len(set(pids)) == 3


@pytest.mark.asyncio
async def test_a_song_that_hangs_in_a_replaced_worker_is_killed(pools):
    old = analyzer._pool_for_song()
    pid = await asyncio.get_running_loop().run_in_executor(old, _pid)
    old.submit(_hang)
    pools.setattr(analyzer, "SONGS_PER_WORKER", 1)
    new = analyzer._pool_for_song()
    assert new is not old
    analyzer._reset_analysis_pool(old)
    assert _gone(pid)
    assert analyzer._analysis_pool is new  # the reset left the current pool alone


@pytest.mark.asyncio
async def test_the_beat_grid_worker_is_replaced_after_its_share(pools):
    pools.setattr(beat_grid, "TRACKS_PER_WORKER", 2)
    pools.setattr(beat_grid, "compute_beat_grid", _pid)
    pids = [await beat_grid.compute_async("x") for _ in range(5)]
    assert pids[0] == pids[1] and pids[2] == pids[3]
    assert len(set(pids)) == 3
    assert _gone(pids[0])


@pytest.mark.asyncio
async def test_the_vibe_job_unloads_its_model(db_ready, monkeypatch):
    from backend.database import async_session
    from backend.services import embeddings
    from backend.workers import scheduler

    unloaded = []
    monkeypatch.setattr(embeddings, "unload_clap_model", lambda: unloaded.append(1) or True)

    async def nothing(*_a, **_k):
        return None
    monkeypatch.setattr(scheduler, "broadcast_job_update", nothing)
    monkeypatch.setattr(scheduler, "_rebuild_atlas", nothing)
    async with async_session() as db:
        await scheduler.run_task("vibe_embeddings", db)
    assert unloaded == [1]
