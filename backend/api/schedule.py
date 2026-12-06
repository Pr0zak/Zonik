"""Schedule API routes - manage scheduled tasks."""
from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone

from fastapi import APIRouter, Depends, BackgroundTasks
from pydantic import BaseModel
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from backend.database import get_db, async_session
from backend.models.schedule import ScheduleTask

router = APIRouter()

# Default task definitions
DEFAULT_TASKS = [
    {"task_name": "library_scan", "interval_hours": 24, "run_at": "03:00"},
    {"task_name": "enrichment", "interval_hours": 24, "run_at": "03:30"},
    {"task_name": "top_charts", "interval_hours": 24, "run_at": "04:00", "count": 50},
    {"task_name": "discover_similar", "interval_hours": 48, "run_at": "04:30", "count": 10},
    {"task_name": "discover_artists", "interval_hours": 48, "run_at": "05:00", "count": 10},
    {"task_name": "playlist_weekly_top", "interval_hours": 168, "run_at": "06:00", "day_of_week": 0, "count": 50},
    {"task_name": "playlist_weekly_discover", "interval_hours": 168, "run_at": "06:30", "day_of_week": 0, "count": 30},
    {"task_name": "playlist_favorites", "interval_hours": 24, "run_at": "01:00"},
    {"task_name": "playlist_unfavorites", "interval_hours": 24, "run_at": "01:30"},
    {"task_name": "audio_analysis", "interval_hours": 24, "run_at": "02:30"},
    {"task_name": "vibe_embeddings", "interval_hours": 24, "run_at": "02:45", "count": 300},

    {"task_name": "recommendation_refresh", "interval_hours": 24, "run_at": "05:30"},
    {"task_name": "upgrade_scan", "interval_hours": 168, "run_at": "06:00", "day_of_week": 0, "count": 50},
    {"task_name": "remix_discovery", "interval_hours": 168, "run_at": "04:00", "day_of_week": 5, "count": 30},
    {"task_name": "download_cleanup", "interval_hours": 24, "run_at": "01:00"},
    {"task_name": "job_cleanup", "interval_hours": 24, "run_at": "03:00"},
    {"task_name": "lyrics_fetch", "interval_hours": 24, "run_at": "04:15", "count": 300, "enabled": True},
]

KNOWN_TASKS = frozenset(d["task_name"] for d in DEFAULT_TASKS)

# Task names from older versions that may still be in the schedule_tasks table (and the jobs
# history). reconcile_task_names() renames or deletes their rows; the scheduler never runs a
# name outside KNOWN_TASKS.
RENAMED_TASKS = {"lastfm_top_tracks": "top_charts"}  # the chart comes from Deezer + Apple Music
RETIRED_TASKS = frozenset({
    "lastfm_sync",  # Love Sync, removed with the Last.fm integration
    "library_cleanup",  # an old row with no runner; it only showed up as a task "switched off"
})


async def reconcile_task_names(db: AsyncSession) -> bool:
    """Rename and delete schedule rows left by older versions. A renamed row keeps its
    settings (interval, run_at, count, config, enabled); when the new name already has a row,
    the old one is dropped. Old job rows get the new type too. True when anything changed."""
    from sqlalchemy import delete, update
    from backend.models.job import Job

    old_names = set(RENAMED_TASKS) | set(RETIRED_TASKS)
    rows = (await db.execute(
        select(ScheduleTask).where(ScheduleTask.task_name.in_(old_names))
    )).scalars().all()
    if not rows:
        return False
    present = set((await db.execute(select(ScheduleTask.task_name))).scalars().all())
    for row in rows:
        new = RENAMED_TASKS.get(row.task_name)
        if new and new not in present:
            row.task_name = new
            present.add(new)
        else:
            await db.delete(row)
    for old, new in RENAMED_TASKS.items():
        await db.execute(update(Job).where(Job.type == old).values(type=new))
    await db.commit()
    return True


TASK_LABELS = {
    "library_scan": "Library Scan",
    "enrichment": "Metadata Enrichment",
    "top_charts": "Top Charts Sync",
    "discover_similar": "Similar Track Discovery",
    "discover_artists": "Similar Artist Discovery",
    "playlist_weekly_top": "Weekly Top Playlist",
    "playlist_weekly_discover": "Weekly Discovery Mix",
    "playlist_favorites": "Favorites Playlist",
    "playlist_unfavorites": "Non-Favorites Playlist",
    "audio_analysis": "Audio Analysis",
    "vibe_embeddings": "Vibe Embeddings",

    "recommendation_refresh": "Music Discovery AI",
    "upgrade_scan": "Quality Upgrade Scan",
    "remix_discovery": "Remix Discovery",
    "download_cleanup": "Download Cleanup",
    "job_cleanup": "Job History Cleanup",
    "lyrics_fetch": "Lyrics Fetch",
}

TASK_DESCRIPTIONS = {
    "library_scan": "Scan your music directory for new, changed, or removed files. Updates tags, artists, albums, and cover art in the database.",
    "enrichment": "Fill in missing metadata (genre, year, cover art, artist pictures) from MusicBrainz, Deezer and iTunes for tracks that lack it.",
    "top_charts": "Fetch the current charts from Deezer and Apple Music and check which tracks are already in your library.",
    "discover_similar": "Find tracks similar to your starred favorites using ListenBrainz listening data.",
    "discover_artists": "Discover new artists related to those in your library, from ListenBrainz and Deezer similar artists.",
    "playlist_weekly_top": "Auto-generate a playlist from this week's most-played chart tracks found in your library.",
    "playlist_weekly_discover": "Auto-generate a discovery playlist with a random mix of tracks from your library.",
    "playlist_favorites": "Rebuild the Favorites playlist from all currently starred tracks.",
    "playlist_unfavorites": "Rebuild the Non-Favorites playlist from all tracks that are not starred.",
    "audio_analysis": "Run Essentia audio analysis (BPM, key, energy, danceability) on tracks that haven't been analyzed yet.",
    "vibe_embeddings": "Generate CLAP vibe embeddings for tracks that don't have one yet, most-recently-played first. These power vibe search and the Sound Atlas.",

    "recommendation_refresh": "Build a taste profile from your library (genres, artists, audio features, play history), then find and score new tracks from ListenBrainz similar tracks and genre picks, Deezer and ListenBrainz similar artists, and the Deezer and Apple Music charts. Optionally re-ranks with Claude AI.",
    "upgrade_scan": "Find low-quality tracks (low bitrate, lossy formats) and search Soulseek for higher-quality replacements.",
    "remix_discovery": "Search Deezer and iTunes for remixes, edits and alternate versions of popular tracks in your library.",
    "download_cleanup": "Remove old downloaded files from the downloads directory. Deletes zero-byte files, non-audio files, and audio files older than 24 hours (already imported into library).",
    "lyrics_fetch": "Find lyrics for tracks that have none on record, most recently played first: from the file's tags or a .lrc file beside it, then LRCLIB (timed lyrics) if online lookup is on in the Lyrics section. Misses are tried again after 30 days.",
    "job_cleanup": "Prune the jobs table. Removes completed/failed/cancelled jobs older than 30 days and any job older than 90 days regardless of status, keeping the history small.",
}


# Scheduled tasks that feed the download pipeline, mapped to the `source`
# string their auto-downloads carry (DownloadAttempt.source / Downloads chips).
DOWNLOAD_TASK_SOURCES = {
    "top_charts": "discovery",
    "discover_similar": "similar",
    "remix_discovery": "remix",
    "recommendation_refresh": "recommendation",
    "upgrade_scan": "upgrade",
}


def _naive_utc(dt: datetime) -> datetime:
    """Naive UTC, like the DB columns and the worker's datetime.utcnow()."""
    if dt.tzinfo is not None:
        dt = dt.astimezone(timezone.utc).replace(tzinfo=None)
    return dt


def _parse_run_at(run_at: str) -> tuple[int, int]:
    """Parse "HH:MM" exactly as the worker does (map(int, split(":"))).
    Raises ValueError where the worker would ignore run_at."""
    run_hour, run_min = map(int, run_at.split(":"))
    return run_hour, run_min


# The worker ticks at :00, :15, :30 and :45 and takes a slot within this many minutes.
SLOT_WINDOW_MIN = 5


def _grace(interval_hours: float) -> timedelta:
    """Slack on the interval for tasks pinned to a clock time: half the interval, at
    most 12 h (more would let a weekly or two-day task take an earlier daily slot).

    ``last_run_at`` is written when a run *finishes*, minutes or hours after its slot,
    so a daily 04:15 task that finished at 04:19 has only had 23 h 56 min by the next
    04:15. Without slack it skipped every other day, and a 6-hourly task pinned to
    03:00 ran once a day. Half the interval lets a run that finished late still take
    the next slot, and still keeps a task from running twice in one slot.
    """
    return timedelta(hours=min(max(interval_hours, 0) / 2, 12))


def _slot_minutes(interval_hours: float, hour: int, minute: int) -> list[int]:
    """Minutes past midnight (UTC) of the task's slots in a day.

    ``run_at`` anchors the slots; an interval shorter than a day repeats from that
    anchor (every 6 h at 03:00 is 03:00, 09:00, 15:00 and 21:00)."""
    anchor = hour * 60 + minute
    step = int(round(interval_hours * 60)) if interval_hours else 0
    if step <= 0 or step >= 24 * 60:
        return [anchor]
    return sorted({(anchor + k * step) % (24 * 60) for k in range(-(-24 * 60 // step))})


def _is_weekly(task) -> bool:
    interval = getattr(task, "interval_hours", None) or 0
    return interval >= 168 and interval % 168 == 0 and getattr(task, "day_of_week", None) is not None


def _eligible(task, at: datetime) -> bool:
    """Has enough of the interval passed by ``at`` (naive UTC)?"""
    last = getattr(task, "last_run_at", None)
    if last is None:
        return True
    interval = getattr(task, "interval_hours", None) or 0
    return at - _naive_utc(last) >= timedelta(hours=interval) - _grace(interval)


def is_due(task, now: datetime) -> bool:
    """The worker's rule: should this tick run the task? (``now`` naive UTC)

    A task with no clock time runs once ``interval_hours`` have passed since its last
    run. A task with ``run_at`` "HH:MM" runs at a slot (within ``SLOT_WINDOW_MIN``) once
    the interval, less a little slack, has passed; a weekly task with ``day_of_week``
    (0 = Monday) runs only on that day.
    """
    if not getattr(task, "enabled", False):
        return False
    now = _naive_utc(now)
    run_at = getattr(task, "run_at", None)
    interval = getattr(task, "interval_hours", None) or 0
    if not run_at:
        last = getattr(task, "last_run_at", None)
        return last is None or now - _naive_utc(last) >= timedelta(hours=interval)
    try:
        hour, minute = _parse_run_at(run_at)
    except ValueError:  # an unreadable clock time is ignored
        last = getattr(task, "last_run_at", None)
        return last is None or now - _naive_utc(last) >= timedelta(hours=interval)
    if not (0 <= hour <= 23 and 0 <= minute <= 59):
        return False
    if not _eligible(task, now):
        return False
    if _is_weekly(task) and now.weekday() != task.day_of_week:
        return False
    nowm = now.hour * 60 + now.minute
    for m in _slot_minutes(interval, hour, minute):
        d = abs(nowm - m)
        if min(d, 24 * 60 - d) <= SLOT_WINDOW_MIN:
            return True
    return False


def next_run(task, now: datetime) -> datetime | None:
    """When the worker will next run this task (naive UTC), by ``is_due``'s rule.

    Returns ``now`` when it is due at this tick, None when the task is disabled or its
    ``run_at`` can never match.
    """
    if not getattr(task, "enabled", False):
        return None
    now = _naive_utc(now)
    if is_due(task, now):
        return now
    run_at = getattr(task, "run_at", None)
    interval = getattr(task, "interval_hours", None) or 0
    last = getattr(task, "last_run_at", None)
    try:
        hour, minute = _parse_run_at(run_at) if run_at else (None, None)
    except ValueError:
        hour = None
    if hour is None:
        return max(now, _naive_utc(last) + timedelta(hours=interval)) if last else now
    if not (0 <= hour <= 23 and 0 <= minute <= 59):
        return None
    slots = _slot_minutes(interval, hour, minute)
    day = now.replace(hour=0, minute=0, second=0, microsecond=0)
    horizon = 8 + int(interval // 24)
    for d in range(horizon + 1):
        base = day + timedelta(days=d)
        if _is_weekly(task) and base.weekday() != task.day_of_week:
            continue
        for m in slots:
            at = base + timedelta(minutes=m)
            if at <= now:
                continue
            if _eligible(task, at):
                return at
    return None


def next_download_runs(tasks, now: datetime) -> list[dict]:
    """Next run of every download-feeding task, soonest first.

    Items are ``{task_name, label, source, next_run_at}`` with ``next_run_at``
    a naive UTC ISO string; tasks that will not run (disabled) are left out.
    """
    runs = []
    for t in tasks:
        source = DOWNLOAD_TASK_SOURCES.get(t.task_name)
        if source is None:
            continue
        at = next_run(t, now)
        if at is None:
            continue
        runs.append({
            "task_name": t.task_name,
            "label": TASK_LABELS.get(t.task_name, t.task_name),
            "source": source,
            "next_run_at": at,
        })
    runs.sort(key=lambda r: r["next_run_at"])
    for r in runs:
        r["next_run_at"] = r["next_run_at"].isoformat()
    return runs



@router.get("")
async def list_schedule(db: AsyncSession = Depends(get_db)):
    """Get all scheduled tasks with their config."""
    await reconcile_task_names(db)
    result = await db.execute(select(ScheduleTask).order_by(ScheduleTask.task_name))
    tasks = result.scalars().all()

    # Initialize defaults if needed
    if not tasks:
        for defn in DEFAULT_TASKS:
            task = ScheduleTask(**defn)
            db.add(task)
        await db.commit()
        result = await db.execute(select(ScheduleTask).order_by(ScheduleTask.task_name))
        tasks = result.scalars().all()
    else:
        # Backfill any new default tasks missing from existing DB
        existing_names = {t.task_name for t in tasks}
        added = False
        for defn in DEFAULT_TASKS:
            if defn["task_name"] not in existing_names:
                task = ScheduleTask(**defn)
                db.add(task)
                added = True
        if added:
            await db.commit()
            result = await db.execute(select(ScheduleTask).order_by(ScheduleTask.task_name))
            tasks = result.scalars().all()

    now = datetime.now(timezone.utc)

    def _next_iso(t):
        at = next_run(t, now)
        return at.isoformat() if at else None

    return [
        {
            "task_name": t.task_name,
            "label": TASK_LABELS.get(t.task_name, t.task_name),
            "description": TASK_DESCRIPTIONS.get(t.task_name, ""),
            "enabled": t.enabled,
            "interval_hours": t.interval_hours,
            "run_at": t.run_at,
            "day_of_week": t.day_of_week,
            "count": t.count,
            "config": json.loads(t.config) if t.config else {},
            "last_run_at": t.last_run_at.isoformat() if t.last_run_at else None,
            "next_run_at": _next_iso(t),
            "download_source": DOWNLOAD_TASK_SOURCES.get(t.task_name),
        }
        for t in tasks
    ]


class TaskUpdateRequest(BaseModel):
    enabled: bool | None = None
    interval_hours: int | None = None
    run_at: str | None = None
    day_of_week: int | None = None
    count: int | None = None
    config: dict | None = None


@router.put("/{task_name}")
async def update_task(task_name: str, req: TaskUpdateRequest, db: AsyncSession = Depends(get_db)):
    """Update a scheduled task's configuration."""
    result = await db.execute(select(ScheduleTask).where(ScheduleTask.task_name == task_name))
    task = result.scalar_one_or_none()
    if not task:
        return {"error": "Task not found"}

    if req.enabled is not None:
        task.enabled = req.enabled
    if req.interval_hours is not None:
        task.interval_hours = req.interval_hours
    if req.run_at is not None:
        task.run_at = req.run_at
    if req.day_of_week is not None:
        task.day_of_week = req.day_of_week
    if req.count is not None:
        task.count = req.count
    if req.config is not None:
        existing = json.loads(task.config) if task.config else {}
        existing.update(req.config)
        task.config = json.dumps(existing)

    await db.commit()
    return {"ok": True}


@router.post("/{task_name}/run")
async def run_task_now(task_name: str, background_tasks: BackgroundTasks):
    """Run a scheduled task immediately, returns job_id for polling."""
    import uuid
    from fastapi import HTTPException
    from backend.workers.scheduler import run_task

    task_name = RENAMED_TASKS.get(task_name, task_name)
    if task_name not in KNOWN_TASKS:
        raise HTTPException(404, f"Unknown task: {task_name}")

    job_id = str(uuid.uuid4())

    async def do_run():
        async with async_session() as db:
            await run_task(task_name, db, job_id=job_id)

    background_tasks.add_task(do_run)
    return {"ok": True, "task": task_name, "job_id": job_id}
