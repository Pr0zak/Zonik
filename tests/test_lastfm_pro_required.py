"""Last.fm's "Pro Required" refusal (error 33, since 2026-12-01): reads pause, callers get the reason,
and Love Sync never mistakes a refused loved list for an empty one."""
import asyncio
from types import SimpleNamespace

import pytest

from backend.services import lastfm


class _Resp:
    def __init__(self, status, body):
        self.status_code = status
        self._body = body

    def json(self):
        return self._body


class _Client:
    def __init__(self, resp):
        self.resp = resp
        self.calls = 0

    async def get(self, url):
        self.calls += 1
        return self.resp


@pytest.fixture
def fresh(monkeypatch):
    monkeypatch.setattr(lastfm, "_reads_blocked_until", 0.0)
    monkeypatch.setattr(lastfm, "_reads_checked", False)
    monkeypatch.setattr(lastfm, "_last_call", 0)

    async def no_wait(*a, **k):
        return None

    monkeypatch.setattr(lastfm, "_rate_limit", no_wait)
    settings = SimpleNamespace(lastfm=SimpleNamespace(api_key="k", write_api_secret="s"))
    monkeypatch.setattr(lastfm, "get_settings", lambda: settings)
    return monkeypatch


PRO = {"message": "Pro Required - The owner of this API key must have an active Pro subscription to call this method", "error": 33}


def test_is_pro_required():
    assert lastfm._is_pro_required(403, PRO)
    assert lastfm._is_pro_required(200, {"error": 33})
    assert not lastfm._is_pro_required(200, {"tracks": {}})
    assert not lastfm._is_pro_required(403, {"error": 10, "message": "Invalid API key"})


def test_refused_read_pauses_reads_and_gives_reason(fresh):
    client = _Client(_Resp(403, PRO))
    fresh.setattr(lastfm, "_get_http_client", lambda: client)

    assert asyncio.run(lastfm.lastfm_api("chart.getTopTracks")) is None
    assert lastfm.reads_blocked()
    # Further reads return at once without another request.
    assert asyncio.run(lastfm.lastfm_api("track.getSimilar")) is None
    assert client.calls == 1
    assert asyncio.run(lastfm.read_block_reason()) == lastfm.PRO_REQUIRED_MESSAGE


def test_working_reads_have_no_reason(fresh):
    client = _Client(_Resp(200, {"artists": {"artist": []}}))
    fresh.setattr(lastfm, "_get_http_client", lambda: client)

    assert asyncio.run(lastfm.read_block_reason()) is None
    assert not lastfm.reads_blocked()
    # Settled once; asking again does not probe again.
    asyncio.run(lastfm.read_block_reason())
    assert client.calls == 1


def test_loved_tracks_refused_is_none_not_empty(fresh):
    client = _Client(_Resp(403, PRO))
    fresh.setattr(lastfm, "_get_http_client", lambda: client)
    assert asyncio.run(lastfm.get_loved_tracks("someone")) is None


def test_loved_tracks_empty_is_empty_set(fresh):
    client = _Client(_Resp(200, {"lovedtracks": {"track": [], "@attr": {"totalPages": "1"}}}))
    fresh.setattr(lastfm, "_get_http_client", lambda: client)
    assert asyncio.run(lastfm.get_loved_tracks("someone")) == set()
