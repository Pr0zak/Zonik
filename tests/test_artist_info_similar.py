"""getArtistInfo2's similarArtist: the music_data similar artists that are in the library, in
the source's order, matched with accents and case folded, never the artist itself; a slow or
failing source leaves the list out. No network: music_data.similar_artists is stubbed.

Run: uv run --with pytest --with pytest-asyncio pytest tests/test_artist_info_similar.py
"""
import asyncio

import pytest

import backend.services.music_data as music_data


async def _seed():
    from backend.database import async_session
    from backend.models.artist import Artist
    from backend.models.album import Album
    async with async_session() as db:
        db.add_all([
            Artist(id="a1", name="Massive Attack"),
            Artist(id="a2", name="Portishead"),
            Artist(id="a3", name="Tricky"),
            Artist(id="a4", name="Björk"),
            Album(id="al1", title="Dummy", artist_id="a2"),
            Album(id="al2", title="Third", artist_id="a2"),
        ])
        await db.commit()


async def _info(count=None):
    from backend.database import async_session
    from backend.subsonic.browsing import _artist_info
    from starlette.requests import Request
    qs = "id=a1" + (f"&count={count}" if count is not None else "")
    req = Request({"type": "http", "method": "GET", "path": "/rest/getArtistInfo2",
                   "query_string": qs.encode(), "headers": []})
    async with async_session() as db:
        resp = await _artist_info(req, db, "artistInfo2")
    import json
    return json.loads(resp.body)["subsonic-response"]["artistInfo2"]


@pytest.mark.asyncio
async def test_similar_artists_in_library_only_in_source_order(db_ready, monkeypatch):
    await _seed()

    async def similar(name, limit=20):
        assert name == "Massive Attack"
        return [{"name": "Not In Library"}, {"name": "BJORK"}, {"name": "Massive Attack"},
                {"name": "Portishead"}, {"name": "Tricky"}]
    monkeypatch.setattr(music_data, "similar_artists", similar)

    info = await _info()
    names = [a["name"] for a in info["similarArtist"]]
    assert names == ["Björk", "Portishead", "Tricky"]
    assert {a["name"]: a["albumCount"] for a in info["similarArtist"]}["Portishead"] == 2

    assert [a["name"] for a in (await _info(count=1))["similarArtist"]] == ["Björk"]
    assert "similarArtist" not in await _info(count=0)


@pytest.mark.asyncio
async def test_failing_or_slow_source_leaves_list_out(db_ready, monkeypatch):
    await _seed()

    async def boom(name, limit=20):
        raise RuntimeError("down")
    monkeypatch.setattr(music_data, "similar_artists", boom)
    info = await _info()
    assert "similarArtist" not in info and "biography" in info

    async def slow(name, limit=20):
        await asyncio.sleep(10)
    monkeypatch.setattr(music_data, "similar_artists", slow)
    real_wait_for = asyncio.wait_for
    monkeypatch.setattr(asyncio, "wait_for", lambda aw, timeout: real_wait_for(aw, 0.05))
    assert "similarArtist" not in await _info()
