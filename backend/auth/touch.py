"""Background "last seen" updates for sessions and device tokens.

Recording when a session or device token was last used is bookkeeping: a request must not wait
for it or fail because of it. Until server 0.70.2 the update ran inside the request; while a
library scan held SQLite's write lock it waited the full 30-second busy timeout and then failed
with "database is locked". Because the failed update left last_seen_at unchanged, every following
request tried again, so the apps spun and then got errors for the whole scan (2026-12-13).

`touch_later` runs the update in its own task and session, at most once a minute per row even
when it fails, and only logs a failure.
"""
from __future__ import annotations

import asyncio
import logging
import time

from sqlalchemy import update

log = logging.getLogger(__name__)

RETRY_S = 60

_last_try: dict[tuple[str, str], float] = {}
_tasks: set[asyncio.Task] = set()


def touch_later(model, row_id: str, values: dict) -> None:
    """Schedules UPDATE <model> SET <values> WHERE id = row_id without waiting for it."""
    key = (model.__tablename__, row_id)
    now = time.monotonic()
    last = _last_try.get(key)
    if last is not None and now - last < RETRY_S:
        return
    _last_try[key] = now
    if len(_last_try) > 10_000:  # forget rows not touched for a while
        for k, t in list(_last_try.items()):
            if now - t > RETRY_S:
                del _last_try[k]
    task = asyncio.create_task(_run(model, row_id, values))
    _tasks.add(task)
    task.add_done_callback(_tasks.discard)


async def _run(model, row_id: str, values: dict) -> None:
    from backend.database import async_session
    try:
        async with async_session() as db:
            await db.execute(update(model).where(model.id == row_id).values(**values))
            await db.commit()
    except Exception as e:
        log.info(f"[auth] last-seen update for {model.__tablename__} skipped: {e.__class__.__name__}: {str(e)[:120]}")


async def drain() -> None:
    """Waits for pending updates (tests)."""
    while _tasks:
        await asyncio.gather(*list(_tasks), return_exceptions=True)
