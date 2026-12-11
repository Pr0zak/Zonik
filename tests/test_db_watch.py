"""Database health checks (backend/services/db_watch.py) and the guards added after the
2026-12-10/11 incident, when zonik-web held a deleted WAL file and every query failed."""
import os
import sqlite3
import subprocess
import sys

import pytest

from backend.services import db_watch


def test_plain_open_close_lets_another_process_delete_the_wal(tmp_path):
    """Documents the mechanism: closing a plain descriptor of the database drops this
    process's SQLite locks, so another process's close deletes the WAL under it."""
    db = tmp_path / "t.db"
    conn = sqlite3.connect(db)
    conn.execute("pragma journal_mode=wal")
    conn.execute("create table t(x)")
    conn.commit()
    conn.execute("select count(*) from t").fetchall()
    writer = (f'import sqlite3;c=sqlite3.connect({str(db)!r});c.execute("pragma journal_mode=wal");'
              'c.execute("insert into t values(1)");c.commit();c.close()')

    subprocess.run([sys.executable, "-c", writer], check=True)
    assert (tmp_path / "t.db-wal").exists()  # our open connection keeps it

    open(db, "rb").close()  # what shutil.copy of the live database did
    subprocess.run([sys.executable, "-c", writer], check=True)
    assert not (tmp_path / "t.db-wal").exists()
    conn.close()


def test_tracker_records_and_forgets_connections():
    class Conn:
        pass

    c = Conn()
    before = db_watch.open_connections()["open"]
    db_watch.on_connect(c, None)
    assert db_watch.open_connections()["open"] == before + 1
    db_watch.on_close(c, None)
    assert db_watch.open_connections()["open"] == before


def test_long_open_connection_is_reported_once(monkeypatch, caplog):
    class Conn:
        pass

    c = Conn()
    db_watch.on_connect(c, None)
    monkeypatch.setattr(db_watch, "LONG_OPEN_S", -1)
    with caplog.at_level("WARNING"):
        assert db_watch.report_long_open() >= 1
        assert "opened at" in caplog.text
        caplog.clear()
        db_watch.report_long_open()
        assert "opened at" not in caplog.text
    db_watch.on_close(c, None)


@pytest.mark.skipif(not os.path.isdir("/proc/self/fd"), reason="needs /proc")
def test_deleted_wal_fds_counts_open_deleted_wal(tmp_path):
    wal = tmp_path / "x.db-wal"
    wal.write_bytes(b"x")
    assert db_watch.deleted_wal_fds() == 0
    with open(wal, "rb"):
        wal.unlink()
        assert db_watch.deleted_wal_fds() == 1


@pytest.mark.asyncio
async def test_health_endpoint(db_ready):
    from httpx import ASGITransport, AsyncClient

    from backend.main import app

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://t") as client:
        r = await client.get("/api/health")
    assert r.status_code == 200
    body = r.json()
    assert body["ok"] is True
    assert body["deleted_wal_fds"] == 0
    assert "connections" in body


@pytest.mark.asyncio
async def test_health_fails_when_database_query_fails(db_ready, monkeypatch):
    from httpx import ASGITransport, AsyncClient

    from backend import database
    from backend.main import app

    class Broken:
        def connect(self):
            raise sqlite3.OperationalError("disk I/O error")

    monkeypatch.setattr(database, "engine", Broken())
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://t") as client:
        r = await client.get("/api/health")
    assert r.status_code == 503
    assert "disk I/O error" in r.json()["error"]


def test_sqlite_copy_includes_wal_contents(tmp_path):
    from backend.api.config_api import _sqlite_copy

    src = tmp_path / "src.db"
    conn = sqlite3.connect(src)
    conn.execute("pragma journal_mode=wal")
    conn.execute("create table t(x)")
    conn.execute("insert into t values (42)")
    conn.commit()  # still in the WAL while conn stays open
    dst = tmp_path / "dst.db"
    _sqlite_copy(src, dst)
    assert sqlite3.connect(dst).execute("select x from t").fetchall() == [(42,)]
    conn.close()


def test_pools_use_spawn():
    from backend.services import analyzer, beat_grid

    pool = analyzer.get_analysis_pool()
    try:
        assert pool._mp_context.get_start_method() == "spawn"
        assert pool.submit(analyzer._noop).result(timeout=60) is None
    finally:
        analyzer.shutdown_analysis_pool()
    bg = beat_grid._get_pool()
    try:
        assert bg._mp_context.get_start_method() == "spawn"
    finally:
        beat_grid._reset_pool()
