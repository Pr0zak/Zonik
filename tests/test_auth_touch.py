"""Background "last seen" updates (backend/auth/touch.py): a request never waits for them or
fails because of them, e.g. while a library scan holds SQLite's write lock (2026-12-13)."""
import uuid
from datetime import datetime, timedelta

import pytest
from sqlalchemy import select

from backend.auth import touch


@pytest.fixture(autouse=True)
def _reset():
    touch._last_try.clear()
    yield
    touch._last_try.clear()


async def _token(db, user_id):
    from backend.models.auth import DeviceToken
    row = DeviceToken(id=str(uuid.uuid4()), user_id=user_id, token_hash=uuid.uuid4().hex,
                      platform="android", created_at=datetime.utcnow(),
                      last_seen_at=datetime.utcnow() - timedelta(hours=1))
    db.add(row)
    await db.commit()
    return row


async def _user(db):
    from backend.models.user import User
    u = User(id=str(uuid.uuid4()), username=f"u{uuid.uuid4().hex[:6]}", password_hash="x")
    db.add(u)
    await db.commit()
    return u


@pytest.mark.asyncio
async def test_touch_updates_in_background_and_throttles(db_ready):
    from backend.database import async_session
    from backend.models.auth import DeviceToken

    async with async_session() as db:
        user = await _user(db)
        row = await _token(db, user.id)
    later = datetime.utcnow()
    touch.touch_later(DeviceToken, row.id, {"last_seen_at": later})
    touch.touch_later(DeviceToken, row.id, {"last_seen_at": later + timedelta(minutes=1)})  # throttled
    await touch.drain()
    async with async_session() as db:
        seen = (await db.execute(select(DeviceToken.last_seen_at).where(DeviceToken.id == row.id))).scalar_one()
    assert seen == later


@pytest.mark.asyncio
async def test_lookup_does_not_fail_when_the_update_fails(db_ready, monkeypatch):
    from backend.auth import devices
    from backend.auth.tokens import hash_token
    from backend.database import async_session
    from backend.models.auth import DeviceToken

    async with async_session() as db:
        user = await _user(db)
        row = await _token(db, user.id)
        row.token_hash = hash_token("zk_test")
        await db.commit()

    async def locked(*_a, **_k):
        raise RuntimeError("database is locked")

    monkeypatch.setattr(touch, "_run", locked)
    async with async_session() as db:
        found = await devices.lookup_device_token(db, "zk_test")
    assert found is not None and found.id == row.id
    await touch.drain()
