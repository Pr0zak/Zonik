"""New releases from ListenBrainz: fresh_releases / user_fresh_releases against an
httpx.MockTransport (no network), the rank/merge rules, MusicBrainz track expansion and the
/new-releases route merging ListenBrainz ahead of Deezer and Spotify."""
import asyncio

import httpx
import pytest

from backend.api import discovery as d
from backend.config import get_settings
from backend.services import sources
from backend.services.sources import listenbrainz as lb, musicbrainz as mb

CLIENTS = [lb._src, mb._src]


def lb_row(name, artist, *, date="2026-11-27", rtype="Album", rg=None, rel=None, mbids=None,
           tags=None, caa=True, confidence=None, secondary=None):
    rel = rel or f"rel-{name}"
    row = {"artist_credit_name": artist, "artist_mbids": mbids or [f"art-{artist}"],
           "listen_count": 0, "release_date": date, "release_group_mbid": rg or f"rg-{name}",
           "release_group_primary_type": rtype, "release_group_secondary_type": secondary,
           "release_mbid": rel, "release_name": name, "release_tags": tags or []}
    if caa:
        row.update({"caa_id": 123, "caa_release_mbid": rel})
    if confidence is not None:
        row["confidence"] = confidence
    return row


class Router:
    def __init__(self):
        self.routes: dict[str, object] = {}
        self.calls: list[httpx.Request] = []

    def __call__(self, request: httpx.Request) -> httpx.Response:
        self.calls.append(request)
        key = f"{request.url.host}{request.url.path}"
        hits = [k for k in self.routes if key.startswith(k)]
        if not hits:
            return httpx.Response(404, json={"error": "no route"})
        value = self.routes[max(hits, key=len)]
        return value if isinstance(value, httpx.Response) else httpx.Response(200, json=value)


@pytest.fixture
def env(monkeypatch):
    router = Router()

    async def no_sleep(_s):
        pass
    monkeypatch.setattr(sources, "_sleep", no_sleep)
    monkeypatch.setattr(get_settings().listenbrainz, "token", "")
    transport = httpx.MockTransport(router)
    for c in CLIENTS:
        c.reset()
        c.transport, c._http, c._loop = transport, None, None
    yield router
    for c in CLIENTS:
        c.reset()
        c.transport, c._http, c._loop = None, None, None


def run(coro):
    return asyncio.run(coro)


# --- source functions ---------------------------------------------------------------------

def test_fresh_releases_shape_and_params(env):
    env.routes["api.listenbrainz.org/1/explore/fresh-releases/"] = {"payload": {"releases": [
        lb_row("Hyper K", "Kodeseven", rtype="EP", tags=["electronic"]),
        lb_row("No cover", "Someone", caa=False, rtype=None),
        {"release_name": "", "artist_credit_name": "Nameless"},
    ], "total_count": 3}}
    rows = run(lb.fresh_releases(days=200))
    req = env.calls[0]
    assert req.url.path == "/1/explore/fresh-releases/"
    assert req.url.params["days"] == "90" and req.url.params["past"] == "true"
    assert req.url.params["future"] == "false" and req.url.params["sort"] == "release_date"
    assert "Authorization" not in req.headers  # no token configured, and none needed
    assert [r["release_name"] for r in rows] == ["Hyper K", "No cover"]
    first = rows[0]
    assert first["cover_url"] == "https://coverartarchive.org/release/rel-Hyper K/front-250"
    assert first["release_group_primary_type"] == "EP" and first["release_tags"] == ["electronic"]
    assert first["artist_mbids"] == ["art-Kodeseven"] and first["listen_count"] == 0
    assert rows[1]["cover_url"] == "" and rows[1]["release_group_primary_type"] == ""
    # Cached: a second call does not go out again.
    run(lb.fresh_releases(days=200))
    assert len(env.calls) == 1


def test_fresh_releases_failure_is_empty(env):
    env.routes["api.listenbrainz.org/1/explore/fresh-releases/"] = httpx.Response(500)
    assert run(lb.fresh_releases()) == []


def test_user_fresh_releases(env, monkeypatch):
    monkeypatch.setattr(get_settings().listenbrainz, "token", "tok")
    env.routes["api.listenbrainz.org/1/user/someone/fresh_releases"] = {"payload": {
        "releases": [lb_row("Finale", "Mr.Kitty", confidence=108)], "user_id": "someone"}}
    rows = run(lb.user_fresh_releases("someone", days=30))
    assert rows[0]["confidence"] == 108 and rows[0]["release_name"] == "Finale"
    assert env.calls[0].url.params["days"] == "30"
    assert env.calls[0].headers["Authorization"] == "Token tok"


def test_user_fresh_releases_unknown_user_and_blank(env):
    env.routes["api.listenbrainz.org/1/user/"] = httpx.Response(404, json={"error": "not found"})
    assert run(lb.user_fresh_releases("nobody")) == []
    assert run(lb.user_fresh_releases("")) == []
    assert len(env.calls) == 1


# --- rank / merge -------------------------------------------------------------------------

PROFILE = {"artist_keys": {"radiohead", "bonobo"}, "artist_mbids": {"mbid-burial"},
           "genres": ["electronic", "hiphop"]}


def _rows(lst):
    return lb._fresh_rows({"payload": {"releases": lst}})


def test_rank_library_first_then_listened_then_genre():
    user = _rows([
        lb_row("Old fave", "Some Band", date="2026-12-01", confidence=50),
        lb_row("Lib via user", "Bonobo", date="2026-11-20"),
    ])
    site = _rows([
        lb_row("New Radiohead", "Radiohead", date="2026-11-25"),
        lb_row("Untitled", "Unknown Artist", mbids=["mbid-burial"], date="2026-11-22"),
        lb_row("Beats", "Nobody", tags=["Hip Hop"], date="2026-12-02", rtype="Single"),
        lb_row("Synths", "Nobody Else", tags=["electronic"], date="2026-11-30"),
        lb_row("Polka", "Polka Guy", tags=["polka"]),
        lb_row("Lib via user", "Bonobo", date="2026-11-20"),  # same release group as the user row
        lb_row("Radio show", "Radiohead", rtype="Broadcast"),
        lb_row("Book", "Radiohead", secondary="Audiobook"),
    ])
    out = d.rank_lb_releases(user, site, PROFILE)
    assert [(r["release_name"], r["reason"]) for r in out] == [
        ("New Radiohead", "library_artist"),
        ("Untitled", "library_artist"),     # matched on artist MBID
        ("Lib via user", "library_artist"),  # once, though both feeds have it
        ("Old fave", "listened"),
        ("Beats", "genre"),                  # newest first inside a tier
        ("Synths", "genre"),
    ]
    assert out[-2]["reason_detail"] == "Hip Hop"


def test_rank_genre_cap_prefers_albums(monkeypatch):
    monkeypatch.setattr(d, "_LB_MAX_GENRE_RELEASES", 1)
    site = _rows([lb_row("Newer single", "A", tags=["electronic"], rtype="Single", date="2026-12-02"),
                  lb_row("Older album", "B", tags=["electronic"], date="2026-11-20")])
    assert [r["release_name"] for r in d.rank_lb_releases([], site, PROFILE)] == ["Older album"]


@pytest.mark.asyncio
async def test_library_profile(db_ready):
    from backend.database import async_session
    from backend.models.artist import Artist
    from backend.models.track import Track
    async with async_session() as db:
        db.add_all([Artist(id="a1", name="Miss Monique & Glowal", musicbrainz_id="MBID-X"),
                    Artist(id="a2", name="Radiohead")])
        for i, g in enumerate(["Hip-Hop; Rap", "Hip Hop", "Rock", None]):
            db.add(Track(id=f"t{i}", title=f"T{i}", artist_id="a2", file_path=f"/m/{i}.flac", genre=g))
        await db.commit()
        prof = await d._library_profile(db)
    assert {"missmonique", "glowal", "radiohead"} <= prof["artist_keys"]
    assert prof["artist_mbids"] == {"mbid-x"}
    assert prof["genres"][0] == "hiphop" and set(prof["genres"]) == {"hiphop", "rap", "rock"}


def test_rank_caps_genre_matches(monkeypatch):
    monkeypatch.setattr(d, "_LB_MAX_GENRE_RELEASES", 2)
    site = _rows([lb_row(f"G{i}", f"Artist {i}", tags=["electronic"]) for i in range(5)])
    assert len(d.rank_lb_releases([], site, PROFILE)) == 2


def test_rank_collab_credit_matches_library_artist():
    site = _rows([lb_row("Collab", "Someone & Bonobo")])
    assert d.rank_lb_releases([], site, PROFILE)[0]["reason"] == "library_artist"


# --- expansion into track rows -------------------------------------------------------------

def mb_release(titles, artist="Radiohead"):
    credit = [{"name": artist, "joinphrase": "", "artist": {"name": artist}}]
    return {"media": [{"tracks": [
        {"title": t, "length": 200000, "artist-credit": credit, "recording": {"id": f"rec-{t}"}}
        for t in titles]}]}


def test_expand_singles_and_albums(env, monkeypatch):
    monkeypatch.setattr(d, "_LB_TRACKS_PER_RELEASE", 2)
    env.routes["musicbrainz.org/ws/2/release/rel-New Radiohead"] = mb_release(["One", "Two", "Three"])
    env.routes["musicbrainz.org/ws/2/release/rel-Broken"] = httpx.Response(500)
    ranked = d.rank_lb_releases([], _rows([
        lb_row("New Radiohead", "Radiohead", date="2026-11-25"),
        lb_row("Hit", "Radiohead", rtype="Single", date="2026-11-24"),
        lb_row("Broken", "Radiohead", rtype="EP", date="2026-11-23"),
    ]), PROFILE)
    tracks = run(d.expand_lb_releases(ranked))
    assert [(t["track"], t["album"], t["release_type"]) for t in tracks] == [
        ("One", "New Radiohead", "Album"), ("Two", "New Radiohead", "Album"), ("Hit", "Hit", "Single")]
    t = tracks[0]
    assert t["source"] == "listenbrainz" and t["artist"] == "Radiohead"
    assert t["album_id"] == "rel-New Radiohead" and t["year"] == "2026" and t["release_date"] == "2026-11-25"
    assert t["cover_url"].endswith("/release/rel-New Radiohead/front-250")
    assert t["recording_mbid"] == "rec-One" and t["duration_ms"] == 200000 and t["track_number"] == 1
    assert t["reason"] == "library_artist"
    inc = [r for r in env.calls if r.url.host == "musicbrainz.org"][0].url.params["inc"]
    assert inc == "recordings+artist-credits"


def test_expand_caps_musicbrainz_lookups(env, monkeypatch):
    monkeypatch.setattr(d, "_LB_EXPAND_MAX", 1)
    env.routes["musicbrainz.org/ws/2/release/"] = mb_release(["Song"])
    ranked = d.rank_lb_releases([], _rows([lb_row(f"A{i}", "Radiohead") for i in range(3)]), PROFILE)
    run(d.expand_lb_releases(ranked))
    assert sum(1 for r in env.calls if r.url.host == "musicbrainz.org") == 1


# --- the route ------------------------------------------------------------------------------

def _patch_sources(monkeypatch, *, lb_tracks, lb_status, deezer=(), spotify=()):
    async def fake_lb(_db):
        return list(lb_tracks), dict(lb_status)

    async def fake_dz():
        return list(deezer)

    async def fake_sp(_c):
        return list(spotify)
    monkeypatch.setattr(d, "_fetch_listenbrainz_new_releases", fake_lb)
    monkeypatch.setattr(d, "_fetch_deezer_new_releases", fake_dz)
    monkeypatch.setattr(d, "_fetch_spotify_new_releases", fake_sp)
    d._NEW_RELEASES_CACHE.clear()
    d._NEW_RELEASES_META.clear()


def _item(source, artist, track):
    return {"source": source, "artist": artist, "track": track, "album": "A", "album_id": "x"}


@pytest.mark.asyncio
async def test_route_merges_listenbrainz_first(db_ready, monkeypatch):
    from backend.database import async_session
    ok = {"username": True, "for_you": 3, "matched": 2, "state": "ok"}
    _patch_sources(monkeypatch,
                   lb_tracks=[_item("listenbrainz", "Radiohead", "One")],
                   lb_status=ok,
                   deezer=[_item("deezer", "Radiohead", "One"), _item("deezer", "Other", "Two")])
    async with async_session() as db:
        res = await d.new_releases(country="us", db=db)
    assert [t["source"] for t in res["tracks"]] == ["listenbrainz", "deezer"]
    assert res["sources"] == ["listenbrainz", "deezer"] and res["listenbrainz"]["state"] == "ok"
    assert res["total"] == 2 and res["missing"] == 2 and "error" not in res
    d._NEW_RELEASES_CACHE.clear()


@pytest.mark.asyncio
async def test_route_empty_reports_listenbrainz_state(db_ready, monkeypatch):
    from backend.database import async_session
    _patch_sources(monkeypatch, lb_tracks=[],
                   lb_status={"username": True, "for_you": 0, "matched": 0, "state": "no_listens"})
    async with async_session() as db:
        res = await d.new_releases(country="US", db=db)
    assert res["tracks"] == [] and "ListenBrainz" in res["error"]
    assert res["listenbrainz"]["state"] == "no_listens" and res["sources"] == []


@pytest.mark.asyncio
async def test_fetch_listenbrainz_states(db_ready, monkeypatch):
    from backend.database import async_session
    monkeypatch.setattr(get_settings().listenbrainz, "username", "someone")

    async def empty(*_a, **_k):
        return []
    monkeypatch.setattr(lb, "user_fresh_releases", empty)
    monkeypatch.setattr(lb, "fresh_releases", empty)
    async with async_session() as db:
        tracks, status = await d._fetch_listenbrainz_new_releases(db)
    assert tracks == [] and status["state"] == "no_listens"

    async def site(*_a, **_k):
        return _rows([lb_row("Polka", "Polka Guy", tags=["polka"])])
    monkeypatch.setattr(lb, "fresh_releases", site)
    async with async_session() as db:
        tracks, status = await d._fetch_listenbrainz_new_releases(db)
    assert tracks == [] and status["state"] == "no_listens"  # nothing for you, and no listens

    monkeypatch.setattr(get_settings().listenbrainz, "username", "")
    async with async_session() as db:
        tracks, status = await d._fetch_listenbrainz_new_releases(db)
    assert status == {"username": False, "for_you": 0, "matched": 0, "state": "no_match"}
