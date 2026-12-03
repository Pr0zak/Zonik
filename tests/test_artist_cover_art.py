"""getCoverArt for an artist id: the enrichment picture is fetched once into the cover cache and
served from there; non-http URLs, non-image answers and failures serve the 1x1 fallback.
No network: httpx.AsyncClient is given a MockTransport.

Run: uv run --with pytest --with pytest-asyncio pytest tests/test_artist_cover_art.py
"""
import httpx
import pytest

PNG = b"\x89PNG\r\n\x1a\n" + b"0" * 200


def _patch_httpx(monkeypatch, handler, calls):
    real = httpx.AsyncClient

    def client(*a, **k):
        def h(req):
            calls.append(str(req.url))
            return handler(req)
        k["transport"] = httpx.MockTransport(h)
        return real(*a, **k)
    monkeypatch.setattr(httpx, "AsyncClient", client)


async def _seed(url):
    import shutil
    from pathlib import Path
    from backend.config import get_settings
    shutil.rmtree(Path(get_settings().library.cover_cache_dir) / "artists", ignore_errors=True)
    from backend.database import async_session
    from backend.models.artist import Artist
    async with async_session() as db:
        db.add(Artist(id="ar1", name="Portishead", image_url=url))
        await db.commit()


async def _cover():
    from backend.database import async_session
    from backend.subsonic.media import get_cover_art
    from starlette.requests import Request
    req = Request({"type": "http", "method": "GET", "path": "/rest/getCoverArt",
                   "query_string": b"id=ar1", "headers": []})
    async with async_session() as db:
        return await get_cover_art(req, db)


@pytest.mark.asyncio
async def test_artist_picture_fetched_once_and_served(db_ready, monkeypatch):
    await _seed("https://cdn.example/p.png")
    calls = []
    _patch_httpx(monkeypatch, lambda r: httpx.Response(200, content=PNG, headers={"content-type": "image/png"}), calls)
    r1 = await _cover()
    r2 = await _cover()
    assert r1.media_type == "image/png" and r2.media_type == "image/png"
    assert calls == ["https://cdn.example/p.png"]


@pytest.mark.asyncio
@pytest.mark.parametrize("url,resp", [
    ("file:///etc/passwd", None),
    ("https://cdn.example/x", httpx.Response(200, content=b"<html>", headers={"content-type": "text/html"})),
    ("https://cdn.example/y", httpx.Response(404)),
])
async def test_bad_sources_fall_back_to_pixel(db_ready, monkeypatch, url, resp):
    await _seed(url)
    calls = []
    _patch_httpx(monkeypatch, lambda r: resp, calls)
    r = await _cover()
    assert r.media_type == "image/png" and len(r.body) < 100
    if url.startswith("file:"):
        assert calls == []


@pytest.mark.asyncio
async def test_path_ids_outside_the_cover_cache_are_refused(db_ready, tmp_path):
    """getCoverArt?id=<path> used to serve any existing file (zonik.toml, the database)."""
    from pathlib import Path
    from backend.config import get_settings
    from backend.database import async_session
    from backend.subsonic.media import get_cover_art
    from starlette.requests import Request

    secret = tmp_path / "zonik.toml"
    secret.write_text("[listenbrainz]\ntoken = 'secret'\n")
    cache = Path(get_settings().library.cover_cache_dir)
    cache.mkdir(parents=True, exist_ok=True)
    inside = cache / "ok.png"
    inside.write_bytes(PNG)

    async def get(id_):
        req = Request({"type": "http", "method": "GET", "path": "/rest/getCoverArt",
                       "query_string": f"id={id_}".encode(), "headers": []})
        async with async_session() as db:
            return await get_cover_art(req, db)

    for bad in (str(secret), str(cache / ".." / secret.name), "/etc/passwd", str(cache / ".." / ".." / "etc" / "passwd")):
        r = await get(bad)
        assert not hasattr(r, "path") and len(r.body) < 100, bad
    r = await get(str(inside))
    assert getattr(r, "path", None) == str(inside.resolve())
