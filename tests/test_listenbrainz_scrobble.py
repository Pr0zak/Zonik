"""ListenBrainz: listens are submitted for the owner's plays only (web player and Subsonic
scrobble.view), in the background, and only with a token set; settings never echo the token;
the health check and Test connection report the token's state; Last.fm's Pro refusal is a
warning. No network: submit_listens and httpx are mocked.

Run: uv run --with pytest --with pytest-asyncio pytest tests/test_listenbrainz_scrobble.py
"""
import asyncio
import logging
from datetime import datetime, timezone

import httpx
import pytest
import pytest_asyncio

from backend.config import get_settings
from backend.database import async_session
from backend.models.track import Track
from backend.services import scrobbler
from backend.services.sources import listenbrainz as lb

from test_per_user_core import client, env, rest  # noqa: F401  (env is a fixture)

pytestmark = pytest.mark.asyncio


@pytest_asyncio.fixture
async def lb_env(env, monkeypatch):
    sent: list[tuple[list, str]] = []

    async def fake_submit(listens, token=None, listen_type="single"):
        sent.append((listens, listen_type))
        return True

    monkeypatch.setattr(lb, "submit_listens", fake_submit)
    monkeypatch.setattr(get_settings().listenbrainz, "token", "tok-123")
    monkeypatch.setattr(get_settings().lastfm, "session_key", "")
    monkeypatch.setattr(scrobbler, "_lb_failing", False)
    async with async_session() as db:
        t = await db.get(Track, "t1")
        t.musicbrainz_id = "rec-mbid-1"
        await db.commit()
    yield sent


async def drain():
    if scrobbler._lb_tasks:
        await asyncio.gather(*list(scrobbler._lb_tasks))


async def test_owner_subsonic_submission_is_a_single_listen(lb_env):
    played_ms = 1_780_000_000_000
    async with client() as c:
        r = await rest(c, "scrobble", "admin", id="t1", submission="true", time=str(played_ms))
        assert r["status"] == "ok"
        await drain()
    assert len(lb_env) == 1
    (listen,), kind = lb_env[0]
    assert kind == "single"
    assert listen["listened_at"] == played_ms // 1000
    meta = listen["track_metadata"]
    assert meta["artist_name"] == "Artist One" and meta["track_name"] == "Song 1"
    assert meta["release_name"] == "Album One"
    info = meta["additional_info"]
    assert info["recording_mbid"] == "rec-mbid-1"
    assert info["duration_ms"] == 200_000
    assert info["media_player"] == "test"  # the Subsonic c= parameter


async def test_owner_now_playing_is_playing_now(lb_env):
    async with client() as c:
        await rest(c, "scrobble", "admin", id="t2", submission="false")
        await drain()
    assert len(lb_env) == 1
    (listen,), kind = lb_env[0]
    assert kind == "playing_now"
    assert "listened_at" not in listen


async def test_other_users_plays_are_not_sent(lb_env):
    async with client() as c:
        await rest(c, "scrobble", "bob", id="t1", submission="true")
        await rest(c, "scrobble", "bob", id="t2", submission="false")
        await drain()
    assert lb_env == []


async def test_no_token_sends_nothing(lb_env, monkeypatch):
    monkeypatch.setattr(get_settings().listenbrainz, "token", "")
    async with client() as c:
        await rest(c, "scrobble", "admin", id="t1", submission="true")
        r = await c.post("/api/tracks/t1/play")
        assert r.status_code == 200
        await drain()
    assert lb_env == []


async def test_web_player_play_is_sent_for_the_owner(lb_env):
    # Anonymous grace-mode calls act as the owner.
    async with client() as c:
        r = await c.post("/api/tracks/t1/play")
        assert r.status_code == 200
        await drain()
    assert len(lb_env) == 1
    (listen,), kind = lb_env[0]
    assert kind == "single"
    assert listen["track_metadata"]["release_name"] == "Album One"
    assert abs(listen["listened_at"] - datetime.now(timezone.utc).timestamp()) < 60


async def test_slow_listenbrainz_does_not_delay_the_reply(lb_env, monkeypatch):
    gate = asyncio.Event()

    async def slow_submit(listens, token=None, listen_type="single"):
        await gate.wait()
        return True

    monkeypatch.setattr(lb, "submit_listens", slow_submit)
    async with client() as c:
        r = await asyncio.wait_for(rest(c, "scrobble", "admin", id="t1", submission="true"), 5)
        assert r["status"] == "ok"
        assert scrobbler._lb_tasks  # still pending in the background
        gate.set()
        await drain()


async def test_failures_are_logged_once_and_never_raised(monkeypatch, caplog):
    monkeypatch.setattr(scrobbler, "_lb_failing", False)

    async def broken(listens, token=None, listen_type="single"):
        raise httpx.ConnectError("down")

    monkeypatch.setattr(lb, "submit_listens", broken)
    listen = lb.make_listen("A", "B", listened_at=1)
    with caplog.at_level(logging.DEBUG, logger="backend.services.scrobbler"):
        assert await scrobbler.submit_listenbrainz(listen) is False
        assert await scrobbler.submit_listenbrainz(listen) is False
    warnings = [r for r in caplog.records if r.levelno == logging.WARNING]
    assert len(warnings) == 1

    async def ok(listens, token=None, listen_type="single"):
        return True

    monkeypatch.setattr(lb, "submit_listens", ok)
    assert await scrobbler.submit_listenbrainz(listen) is True
    assert scrobbler._lb_failing is False


async def test_listen_carries_isrc_when_the_track_has_one():
    class T:
        title = "Song"
        artist = type("A", (), {"name": "Band"})()
        album = None
        duration_seconds = 0
        musicbrainz_id = None
        isrc = "USABC1234567"

    listen = scrobbler.listen_for_track(T(), listened_at=datetime(2026, 1, 1))
    info = listen["track_metadata"]["additional_info"]
    assert info["isrc"] == "USABC1234567"
    assert "recording_mbid" not in info and "duration_ms" not in info
    assert listen["listened_at"] == int(datetime(2026, 1, 1, tzinfo=timezone.utc).timestamp())


# --- settings, test and health ------------------------------------------------------------

def _mock_httpx(monkeypatch, handler):
    real = httpx.AsyncClient

    def factory(*a, **k):
        k["transport"] = httpx.MockTransport(handler)
        return real(*a, **k)

    monkeypatch.setattr(httpx, "AsyncClient", factory)


async def test_services_never_echo_the_token(env, monkeypatch):
    monkeypatch.setattr(get_settings().listenbrainz, "token", "secret-token")
    monkeypatch.setattr(get_settings().listenbrainz, "username", "me")
    from backend.api.config_api import get_service_config
    d = await get_service_config()
    assert d["listenbrainz_token"] == ""
    assert d["has_listenbrainz_token"] is True
    assert d["listenbrainz_username"] == "me"
    assert "secret-token" not in str(d)


async def test_listenbrainz_test_reports_the_username(monkeypatch):
    monkeypatch.setattr(get_settings().listenbrainz, "token", "tok")
    seen = {}

    def handler(req):
        seen["auth"] = req.headers.get("authorization")
        return httpx.Response(200, json={"code": 200, "valid": True, "user_name": "alice"})

    _mock_httpx(monkeypatch, handler)
    from backend.api.config_api import test_service
    r = await test_service("listenbrainz")
    assert r["status"] == "ok" and r["username"] == "alice"
    assert "alice" in r["message"]
    assert seen["auth"] == "Token tok"


async def test_listenbrainz_rejected_token(monkeypatch):
    monkeypatch.setattr(get_settings().listenbrainz, "token", "bad")
    _mock_httpx(monkeypatch, lambda req: httpx.Response(
        200, json={"code": 200, "valid": False, "message": "Token invalid."}))
    from backend.api.config_api import test_service
    r = await test_service("listenbrainz")
    assert r["status"] == "error" and r["code"] == "token_rejected"


async def test_listenbrainz_not_configured(monkeypatch):
    monkeypatch.setattr(get_settings().listenbrainz, "token", "")
    from backend.api.config_api import test_service
    r = await test_service("listenbrainz")
    assert r["status"] == "warning" and r["message"] == "Not configured"


async def test_health_lastfm_pro_is_a_warning_and_lists_listenbrainz(env, monkeypatch):
    monkeypatch.setattr(get_settings().lastfm, "api_key", "k")
    monkeypatch.setattr(get_settings().listenbrainz, "token", "tok")
    monkeypatch.setattr(get_settings().soulseek, "username", "")

    def handler(req):
        if "audioscrobbler" in req.url.host:
            return httpx.Response(200, json={"error": 33, "message": "Pro required"})
        return httpx.Response(200, json={"valid": True, "user_name": "alice"})

    _mock_httpx(monkeypatch, handler)

    class NoRedis:
        async def ping(self):
            return True

        async def aclose(self):
            pass

    import redis.asyncio as aioredis
    monkeypatch.setattr(aioredis, "from_url", lambda *a, **k: NoRedis())
    from backend.api.config_api import health_check
    h = await health_check()
    assert h["services"]["lastfm"]["status"] == "warning"
    assert h["services"]["lastfm"]["code"] == "pro_required"
    assert h["services"]["listenbrainz"]["status"] == "ok"
    assert h["status"] == "ok"
