"""Leftovers of removed features must not break an upgraded server: old zonik.toml
sections and keys still load, schedule rows of renamed or retired tasks are renamed or
deleted, unknown task names never run, and stored score breakdowns with the old
similarity key are shown with the new one.

Run: uv run --with pytest --with pytest-asyncio pytest tests/test_retired_integrations.py
"""
import json
import tomllib

import pytest
from fastapi import BackgroundTasks, HTTPException
from sqlalchemy import select

from backend.config import Settings
from backend.database import async_session
from backend.models.job import Job
from backend.models.schedule import ScheduleTask

OLD_TOML = """
[lastfm]
api_key = "k"
write_api_key = "wk"
write_api_secret = "ws"
session_key = "sk"
username = "someone"

[assistant]
w_lastfm_similar = 0.3

[listenbrainz]
token = "tok"
username = "owner"
"""


def test_old_config_sections_still_load():
    s = Settings(**tomllib.loads(OLD_TOML))
    assert not hasattr(s, "lastfm")
    assert s.assistant.w_similar == 0.3
    assert s.listenbrainz.username == "owner"
    assert Settings(**{"assistant": {"w_similar": 0.4}}).assistant.w_similar == 0.4


@pytest.mark.asyncio
async def test_reconcile_renames_and_retires_task_rows(db_ready):
    from backend.api.schedule import reconcile_task_names, DEFAULT_TASKS
    old_retired, old_chart = "lastfm_sync", "lastfm_top_tracks"
    async with async_session() as db:
        db.add(ScheduleTask(task_name=old_retired, enabled=True, interval_hours=24))
        db.add(ScheduleTask(task_name=old_chart, enabled=False, interval_hours=12, count=77,
                            config=json.dumps({"auto_download": True})))
        db.add(Job(id="j-old", type=old_chart, status="completed"))
        await db.commit()
        assert await reconcile_task_names(db) is True
        rows = {t.task_name: t for t in (await db.execute(select(ScheduleTask))).scalars().all()}
        assert set(rows) == {"top_charts"}
        chart = rows["top_charts"]
        assert (chart.enabled, chart.interval_hours, chart.count) == (False, 12, 77)
        assert json.loads(chart.config) == {"auto_download": True}
        assert (await db.get(Job, "j-old")).type == "top_charts"
        assert await reconcile_task_names(db) is False
        assert "top_charts" in {d["task_name"] for d in DEFAULT_TASKS}
        assert old_retired not in {d["task_name"] for d in DEFAULT_TASKS}

        # When the new name already has a row (seeded first), the old row is dropped.
        db.add(ScheduleTask(task_name=old_chart, enabled=True, interval_hours=24, count=5))
        await db.commit()
        assert await reconcile_task_names(db) is True
        names = (await db.execute(select(ScheduleTask.task_name))).scalars().all()
        assert names == ["top_charts"] and chart.count == 77


@pytest.mark.asyncio
async def test_unknown_task_never_runs(db_ready):
    from backend.workers.scheduler import run_task
    from backend.api.schedule import run_task_now
    async with async_session() as db:
        await run_task("lastfm_sync", db)
        assert (await db.execute(select(Job))).scalars().all() == []
    with pytest.raises(HTTPException) as e:
        await run_task_now("lastfm_sync", BackgroundTasks())
    assert e.value.status_code == 404
    r = await run_task_now("lastfm_top_tracks", BackgroundTasks())
    assert r["task"] == "top_charts"


def test_old_breakdown_key_is_shown_as_similar():
    from backend.api.recommendations import _breakdown
    assert _breakdown(json.dumps({"lastfm_similar": 0.4, "novelty": 1.0})) == {"similar": 0.4, "novelty": 1.0}
    assert _breakdown(json.dumps({"similar": 0.2})) == {"similar": 0.2}
    assert _breakdown(None) == {}
