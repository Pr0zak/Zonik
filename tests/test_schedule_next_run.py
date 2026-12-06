"""next_run() / next_download_runs() mirror the worker's scheduling rule
(backend/workers/__init__.py run_scheduled_tasks) and GET /api/schedule
exposes next_run_at + download_source."""
from __future__ import annotations

from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import pytest

from backend.api.schedule import (
    DOWNLOAD_TASK_SOURCES,
    is_due,
    next_download_runs,
    next_run,
)


def task(name="top_charts", *, enabled=True, interval_hours=24, run_at=None,
         day_of_week=None, last_run_at=None):
    return SimpleNamespace(task_name=name, enabled=enabled, interval_hours=interval_hours,
                           run_at=run_at, day_of_week=day_of_week, last_run_at=last_run_at)


NOW = datetime(2026, 10, 18, 10, 0, 0)  # a Sunday, naive UTC


def test_run_at_later_today():
    t = task(run_at="14:30", last_run_at=NOW - timedelta(hours=30))
    assert next_run(t, NOW) == datetime(2026, 10, 18, 14, 30)


def test_run_at_already_passed_rolls_to_tomorrow():
    t = task(run_at="04:00", last_run_at=NOW - timedelta(hours=30))
    assert next_run(t, NOW) == datetime(2026, 10, 19, 4, 0)


def test_run_at_current_minute_is_now():
    now = datetime(2026, 10, 18, 4, 0, 20)
    t = task(run_at="04:00", last_run_at=None)
    assert next_run(t, now) == now


def test_interval_not_elapsed_waits_for_first_slot_after_interval():
    # Last ran 04:00 two days back with a 48 h interval -> eligible at the 04:00 slot.
    t = task(interval_hours=48, run_at="04:00", last_run_at=datetime(2026, 10, 17, 4, 0))
    assert next_run(t, NOW) == datetime(2026, 10, 19, 4, 0)
    # Finishing a few minutes late (04:07) no longer pushes it a whole day.
    t = task(interval_hours=48, run_at="04:00", last_run_at=datetime(2026, 10, 17, 4, 7))
    assert next_run(t, NOW) == datetime(2026, 10, 19, 4, 0)


def test_daily_task_that_finished_late_runs_the_next_day():
    # The bug: lyrics at 04:15 finished 04:19, so by the next 04:15 only 23 h 56 min
    # had passed and the task ran every other day.
    last = datetime(2026, 12, 5, 4, 19)
    t = task("lyrics_fetch", interval_hours=24, run_at="04:15", last_run_at=last)
    assert next_run(t, datetime(2026, 12, 5, 12, 0)) == datetime(2026, 12, 6, 4, 15)
    assert is_due(t, datetime(2026, 12, 6, 4, 15))
    # ...and not twice in the same slot window.
    assert not is_due(t, datetime(2026, 12, 5, 4, 30))


def test_daily_task_that_finished_an_hour_late_still_runs_the_next_day():
    # Enrichment's 03:30 run finished 04:30; its next 03:30 is 23 h later.
    t = task("enrichment", interval_hours=24, run_at="03:30",
             last_run_at=datetime(2026, 12, 5, 4, 30, 0, 304502))
    assert next_run(t, datetime(2026, 12, 6, 2, 0)) == datetime(2026, 12, 6, 3, 30)


def test_six_hourly_task_with_a_clock_time_runs_four_times_a_day():
    # "Every 6 h at 03:00" means 03:00, 09:00, 15:00 and 21:00, not once a day.
    last = datetime(2026, 12, 5, 3, 12)
    t = task("library_scan", interval_hours=6, run_at="03:00", last_run_at=last)
    assert next_run(t, datetime(2026, 12, 5, 4, 0)) == datetime(2026, 12, 5, 9, 0)
    assert is_due(t, datetime(2026, 12, 5, 9, 0))
    assert not is_due(t, datetime(2026, 12, 5, 6, 0))


def test_interval_only_task():
    t = task(run_at=None, interval_hours=6, last_run_at=NOW - timedelta(hours=2))
    assert next_run(t, NOW) == NOW + timedelta(hours=4)
    # overdue → due now
    t = task(run_at=None, interval_hours=6, last_run_at=NOW - timedelta(hours=9))
    assert next_run(t, NOW) == NOW
    # never ran → due now
    assert next_run(task(run_at=None, last_run_at=None), NOW) == NOW


def test_disabled_is_none():
    assert next_run(task(enabled=False, run_at="04:00"), NOW) is None


def test_weekly_task_runs_on_its_day():
    # Weekly task pinned to Monday (0) that last ran Friday 06:00 runs the first
    # Monday 06:00 at least a week later.
    last = datetime(2026, 10, 16, 6, 0)  # Friday
    t = task("playlist_weekly_top", interval_hours=168, run_at="06:00", day_of_week=0, last_run_at=last)
    assert next_run(t, NOW) == datetime(2026, 10, 26, 6, 0)  # Monday
    assert not is_due(t, datetime(2026, 10, 23, 6, 0))  # Friday a week on: wrong day
    assert is_due(t, datetime(2026, 10, 26, 6, 0))
    # Without a day it runs when the week is up.
    t_none = task("playlist_weekly_top", interval_hours=168, run_at="06:00", day_of_week=None, last_run_at=last)
    assert next_run(t_none, NOW) == datetime(2026, 10, 23, 6, 0)


def test_daily_task_ignores_a_leftover_day_of_week():
    t = task("upgrade_scan", interval_hours=24, run_at="06:00", day_of_week=0,
             last_run_at=datetime(2026, 10, 18, 6, 0))
    assert next_run(t, NOW) == datetime(2026, 10, 19, 6, 0)  # a Monday anyway
    t.last_run_at = datetime(2026, 10, 19, 6, 1)
    assert next_run(t, datetime(2026, 10, 19, 12, 0)) == datetime(2026, 10, 20, 6, 0)  # Tuesday


def test_unparseable_run_at_is_ignored_like_the_worker():
    t = task(run_at="garbage", interval_hours=6, last_run_at=NOW - timedelta(hours=2))
    assert next_run(t, NOW) == NOW + timedelta(hours=4)


def test_aware_now_is_treated_as_utc():
    t = task(run_at="14:30", last_run_at=None)
    aware = NOW.replace(tzinfo=timezone.utc)
    assert next_run(t, aware) == datetime(2026, 10, 18, 14, 30)


def test_next_download_runs_sorted_and_filtered():
    tasks = [
        task("top_charts", run_at="16:00"),
        task("discover_similar", run_at="12:00"),
        task("upgrade_scan", enabled=False, run_at="11:00"),
        task("library_scan", run_at="10:30"),  # not a download task
        task("remix_discovery", run_at="09:00"),  # tomorrow
    ]
    runs = next_download_runs(tasks, NOW)
    assert [r["task_name"] for r in runs] == ["discover_similar", "top_charts", "remix_discovery"]
    assert runs[0] == {
        "task_name": "discover_similar",
        "label": "Similar track discovery",
        "source": "similar",
        "next_run_at": "2026-10-18T12:00:00",
    }
    assert runs[2]["next_run_at"] == "2026-10-19T09:00:00"


def test_download_task_sources():
    assert DOWNLOAD_TASK_SOURCES == {
        "top_charts": "discovery",
        "discover_similar": "similar",
        "remix_discovery": "remix",
        "recommendation_refresh": "recommendation",
        "upgrade_scan": "upgrade",
    }


@pytest.mark.asyncio
async def test_list_schedule_adds_fields(db_ready):
    from backend.api.schedule import list_schedule
    from backend.database import async_session
    async with async_session() as db:
        items = await list_schedule(db=db)
    by_name = {i["task_name"]: i for i in items}
    assert by_name["upgrade_scan"]["download_source"] == "upgrade"
    assert by_name["library_scan"]["download_source"] is None
    # defaults are disabled
    assert all("next_run_at" in i for i in items)
    assert by_name["library_scan"]["next_run_at"] is None
