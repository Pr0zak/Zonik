"""Database connection health: open-connection tracking and a self-check for /api/health.

Why this exists (incident 2026-12-10/11): zonik-web ran for days with about 900 SQLite
connections that were never closed, all holding a WAL file (zonik.db-wal) that had since been
deleted. SQLite deletes the WAL when a connection closes and no other process holds a lock on
the database, so at some point this process had lost its locks (POSIX locks drop for the whole
process when *any* descriptor of the file is closed). Once the WAL was gone from under live
connections every query failed with "disk I/O error", while the pages still loaded.

This module
- records every SQLite connection the engine opens with the code that opened it, and drops the
  record when the connection is closed, so a connection that stays open is logged once with its
  origin (`report_long_open`);
- checks this process for descriptors of a deleted WAL file (`deleted_wal_fds`);
- runs a query on a fresh connection (`check`), which /api/health returns, so a watchdog can
  restart the service when the database stops answering.
"""
from __future__ import annotations

import logging
import os
import threading
import time
import traceback
from pathlib import Path

log = logging.getLogger(__name__)

# A connection open longer than this is logged once with where it was opened. Long jobs hold a
# session for minutes, so this is a report, not proof of a leak.
LONG_OPEN_S = 15 * 60

_lock = threading.Lock()
_open: dict[int, tuple[float, str]] = {}  # id(dbapi connection) -> (opened at, origin)
_reported: set[int] = set()


def _origin() -> str:
    """The innermost backend frames that opened the connection, outside SQLAlchemy and this file."""
    frames = [
        f for f in traceback.extract_stack(limit=60)
        if "/backend/" in f.filename and not f.filename.endswith(("db_watch.py", "database.py"))
    ]
    return " <- ".join(f"{Path(f.filename).name}:{f.lineno} {f.name}" for f in reversed(frames[-5:])) or "unknown"


def on_connect(dbapi_conn, _record) -> None:
    with _lock:
        _open[id(dbapi_conn)] = (time.monotonic(), _origin())


def on_close(dbapi_conn, *_args) -> None:
    with _lock:
        _open.pop(id(dbapi_conn), None)
        _reported.discard(id(dbapi_conn))


def install(engine) -> None:
    """Hook the tracker into a SQLAlchemy async engine (SQLite only)."""
    from sqlalchemy import event

    event.listen(engine.sync_engine, "connect", on_connect)
    event.listen(engine.sync_engine, "close", on_close)
    event.listen(engine.sync_engine, "close_detached", on_close)


def open_connections() -> dict:
    now = time.monotonic()
    with _lock:
        ages = [now - t for t, _ in _open.values()]
    return {
        "open": len(ages),
        "oldest_s": round(max(ages), 1) if ages else 0,
        "over_limit": sum(1 for a in ages if a > LONG_OPEN_S),
    }


def report_long_open() -> int:
    """Logs each connection open longer than LONG_OPEN_S once, with its origin. Returns how many
    such connections there are."""
    now = time.monotonic()
    new: list[tuple[float, str]] = []
    with _lock:
        long_open = {k: v for k, v in _open.items() if now - v[0] > LONG_OPEN_S}
        for key, (opened, origin) in long_open.items():
            if key not in _reported:
                _reported.add(key)
                new.append((now - opened, origin))
    for age, origin in new:
        log.warning(f"[db] connection open for {age / 60:.0f} min, opened at {origin}")
    if new:
        log.warning(f"[db] {len(long_open)} connection(s) open longer than {LONG_OPEN_S // 60} min")
    return len(long_open)


def deleted_wal_fds(pid: int | str = "self") -> int:
    """Descriptors this process holds on a deleted zonik.db-wal (Linux only; 0 elsewhere)."""
    fd_dir = Path(f"/proc/{pid}/fd")
    n = 0
    try:
        for fd in fd_dir.iterdir():
            try:
                target = os.readlink(fd)
            except OSError:
                continue
            if target.endswith("-wal (deleted)"):
                n += 1
    except OSError:
        return 0
    return n


async def check() -> dict:
    """Runs a query on a fresh connection and looks for a deleted WAL. `ok` is False when the
    database does not answer or this process holds a deleted WAL."""
    from sqlalchemy import text

    from backend.database import engine

    result: dict = {"ok": True}
    started = time.monotonic()
    try:
        async with engine.connect() as conn:
            await conn.execute(text("SELECT count(*) FROM sqlite_master"))
        result["query_ms"] = round((time.monotonic() - started) * 1000, 1)
    except Exception as e:
        result["ok"] = False
        result["error"] = f"{type(e).__name__}: {e}"[:300]
    deleted = deleted_wal_fds()
    result["deleted_wal_fds"] = deleted
    if deleted:
        result["ok"] = False
        result.setdefault("error", f"holding {deleted} descriptor(s) of a deleted WAL file")
    result["connections"] = open_connections()
    return result
