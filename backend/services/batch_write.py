"""Short, retryable batch writes for long-running background tasks.

Audio analysis and vibe embeddings spend seconds per track on CPU work. They used to
add each result to their session as they went and commit every ten tracks, so the
first insert opened a write transaction that stayed open, holding SQLite's single
write lock, while the next nine tracks were processed. Two such tasks overlapping
(02:30 and 02:45 nightly) then timed each other out, and the failed session made
every later track in the run fail too.

save_rows() writes a batch of finished results in its own session, in one short
transaction, so the write lock is held only for the inserts. On a database error it
returns False and the caller keeps the rows to try again with the next batch.
"""
from __future__ import annotations

import logging

from sqlalchemy.exc import OperationalError

from backend.database import async_session

log = logging.getLogger(__name__)


async def save_rows(rows: list, what: str = "rows") -> bool:
    """Merge rows in a fresh session and commit. True when written (or nothing to write)."""
    if not rows:
        return True
    try:
        async with async_session() as db:
            for row in rows:
                await db.merge(row)
            await db.commit()
        return True
    except OperationalError as e:
        log.warning("[batch] saving %d %s failed, will retry: %s", len(rows), what, e)
        return False
