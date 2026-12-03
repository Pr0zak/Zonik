"""music_data facade and the source clients, with every HTTP call answered by an
httpx.MockTransport (no network): result shapes, fallbacks, dedupe,
cache expiry, Deezer's error-in-200, and ListenBrainz rate-limit headers."""
import asyncio
import json
import logging

import httpx
import pytest

from backend.config import get_settings
from backend.services import music_data, sources
from backend.services.sources import apple, deezer, listenbrainz as lb, musicbrainz as mb, wikipedia

CLIENTS = [deezer._src, apple._rss, apple._search, mb._src, lb._src, wikipedia._src]

COLDPLAY = "cc197bad-dc9c-440d-a5b5-d52ba2e14234"
YELLOW = "729cf505-94eb-4fbe-bc76-cbae44cff091"
MASSIVE = "10adbe5e-a2c0-4bf3-8249-2b4cbf6e6ca8"


class Seq(list):
    """Route value: answers consumed in order (the last one repeats)."""


class Router:
    """Answers requests by "host/path" (exact, else the longest matching prefix).
    A route value is a JSON-able object (200), an httpx.Response, a callable(request)
    returning either, or a Seq of those consumed in order."""

    def __init__(self):
        self.routes: dict[str, object] = {}
        self.calls: list[httpx.Request] = []

    def add(self, key: str, value) -> None:
        self.routes[key] = value

    def count(self, key: str) -> int:
        return sum(1 for r in self.calls if f"{r.url.host}{r.url.path}".startswith(key))

    def __call__(self, request: httpx.Request) -> httpx.Response:
        self.calls.append(request)
        key = f"{request.url.host}{request.url.path}"
        match = self.routes.get(key)
        if match is None:
            prefixes = [k for k in self.routes if key.startswith(k)]
            if not prefixes:
                return httpx.Response(404, json={"error": "no route", "path": key})
            match = self.routes[max(prefixes, key=len)]
        if isinstance(match, Seq):
            match = match.pop(0) if len(match) > 1 else match[0]
        if callable(match):
            match = match(request)
        if isinstance(match, httpx.Response):
            return match
        return httpx.Response(200, json=match)


@pytest.fixture
def env(monkeypatch):
    router = Router()
    clock = [1000.0]
    sleeps: list[float] = []

    async def fake_sleep(s):
        sleeps.append(s)
        clock[0] += s

    monkeypatch.setattr(sources, "_now", lambda: clock[0])
    monkeypatch.setattr(sources, "_sleep", fake_sleep)
    monkeypatch.setattr(lb, "_top_needs_token_until", 0.0)
    settings = get_settings()
    monkeypatch.setattr(settings.listenbrainz, "token", "")
    monkeypatch.setattr(settings.music_data, "chart_countries", ["US"])
    monkeypatch.setattr(settings.music_data, "deezer_cache_hours", 12.0)
    transport = httpx.MockTransport(router)
    wikipedia._results.clear()
    for c in CLIENTS:
        c.reset()
        c.transport = transport
        c._http = None
        c._loop = None
    yield type("Env", (), {"router": router, "clock": clock, "sleeps": sleeps, "settings": settings})
    for c in CLIENTS:
        c.reset()
        c.transport = None
        c._http = None
        c._loop = None


def run(coro):
    return asyncio.run(coro)


# --- fixtures for the services ------------------------------------------------------------

def dz_track(tid, title, artist, rank=500000, duration=200, album="Album"):
    return {"id": tid, "title": title, "duration": duration, "rank": rank, "link": f"https://deezer/{tid}",
            "preview": "", "artist": {"id": tid * 10, "name": artist},
            "album": {"title": album, "cover_xl": f"https://img/{tid}.jpg"}}


def mb_artist(router, mbid, name):
    router.add("musicbrainz.org/ws/2/artist", {"artists": [{"id": mbid, "name": name, "score": 100}]})


# --- helpers ------------------------------------------------------------------------------

def test_track_key_ignores_feat_and_with():
    assert sources.track_key("Tame Impala & JENNIE", "Dracula (with JENNIE)") == \
        sources.track_key("Tame Impala", "Dracula")
    assert sources.track_key("Beyoncé", "Halo") == sources.track_key("Beyonce", "Halo")
    # Remixes stay distinct songs.
    assert sources.norm_title("Teardrop (Mazaruni Dub One)") != sources.norm_title("Teardrop")
    assert sources.norm_title("Yellow - Remastered 2011") == sources.norm_title("Yellow")


def test_user_agent_names_only_the_software():
    ua = sources.user_agent()
    assert ua.startswith("Zonik/") and ua.endswith("(https://github.com/Pr0zak/Zonik)")
    assert sources.zonik_version() not in ("", "0")


# --- shapes -------------------------------------------------------------------------------

CHART_KEYS = {"name", "artist", "playcount", "listeners", "url"}
SIMILAR_TRACK_KEYS = {"name", "artist", "match"}
SIMILAR_ARTIST_KEYS = {"name", "match", "url"}
TOP_TRACK_KEYS = {"name", "artist", "playcount", "listeners"}
SEARCH_KEYS = {"name", "artist", "listeners", "url"}
TRACK_INFO_KEYS = {"name", "artist", "album", "duration_ms", "listeners", "playcount", "tags", "url", "mbid"}
ARTIST_INFO_KEYS = {"name", "mbid", "url", "listeners", "playcount", "tags", "bio", "similar", "image"}


def test_chart_merges_deezer_and_apple_and_dedupes(env):
    r = env.router
    r.add("api.deezer.com/chart/0/tracks", {"data": [
        dz_track(1, "Dracula (with JENNIE)", "Tame Impala", rank=980000),
        dz_track(2, "All I Want for Christmas Is You", "Mariah Carey", rank=990000),
    ]})
    r.add("rss.marketingtools.apple.com/api/v2/us/music/most-played/", {"feed": {"results": [
        {"name": "All I Want for Christmas Is You", "artistName": "Mariah Carey", "id": "1",
         "artworkUrl100": "https://a/100x100bb.jpg", "url": "https://apple/1"},
        {"name": "Dracula", "artistName": "Tame Impala & JENNIE", "id": "2", "url": "https://apple/2"},
        {"name": "Choosin' Texas", "artistName": "Ella Langley", "id": "3", "url": "https://apple/3"},
    ]}})
    out = run(music_data.chart_tracks(limit=10))
    # Best position in any feed (both first songs are #1 somewhere, Deezer's order breaks the tie).
    assert [(t["artist"], t["name"]) for t in out] == [
        ("Tame Impala", "Dracula (with JENNIE)"),
        ("Mariah Carey", "All I Want for Christmas Is You"),
        ("Ella Langley", "Choosin' Texas"),
    ]
    for t in out:
        assert CHART_KEYS <= t.keys()
    assert out[1]["listeners"] == 990000 and out[1]["sources"] == ["deezer", "apple"]
    assert out[0]["sources"] == ["deezer", "apple"] and out[0]["image"] == "https://img/1.jpg"
    assert out[2]["listeners"] == 0 and out[2]["sources"] == ["apple"]


def test_chart_works_when_apple_fails(env, caplog):
    env.router.add("api.deezer.com/chart/0/tracks", {"data": [dz_track(1, "A", "X")]})
    env.router.add("rss.marketingtools.apple.com/", httpx.Response(504, text="Gateway Time-out"))
    with caplog.at_level(logging.WARNING):
        out = run(music_data.chart_tracks(limit=5))
    assert [t["name"] for t in out] == ["A"]
    assert any("apple-rss" in m and "504" in m for m in caplog.messages)


def test_similar_tracks_from_listenbrainz(env):
    r = env.router
    mb_artist(r, COLDPLAY, "Coldplay")
    r.add(f"api.listenbrainz.org/1/popularity/top-recordings-for-artist/{COLDPLAY}", [
        {"recording_mbid": "other", "recording_name": "Yellow", "artist_name": "Coldplay", "total_listen_count": 5},
        {"recording_mbid": YELLOW, "recording_name": "Yellow", "artist_name": "Coldplay",
         "total_listen_count": 3000000, "total_user_count": 230000},
    ])
    r.add("labs.api.listenbrainz.org/similar-recordings/json", [
        {"recording_mbid": "w", "recording_name": "Wonderwall", "artist_credit_name": "Oasis", "score": 800},
        {"recording_mbid": "c", "recording_name": "Creep", "artist_credit_name": "Radiohead", "score": 400},
        {"recording_mbid": "c2", "recording_name": "Creep (Remastered)", "artist_credit_name": "Radiohead",
         "score": 300},
    ])
    out = run(music_data.similar_tracks("Coldplay", "Yellow", limit=10))
    assert [(t["artist"], t["name"], t["match"]) for t in out] == [
        ("Oasis", "Wonderwall", 1.0), ("Radiohead", "Creep", 0.5)]
    assert all(SIMILAR_TRACK_KEYS <= t.keys() for t in out)
    sim = [c for c in r.calls if c.url.path == "/similar-recordings/json"][0]
    assert sim.url.params["recording_mbids"] == YELLOW  # the canonical (most-listened) one
    assert sim.url.params["algorithm"] == env.settings.music_data.lb_similar_recordings_algorithm


def test_similar_tracks_falls_back_to_deezer_radio(env):
    r = env.router
    mb_artist(r, MASSIVE, "Massive Attack")
    r.add(f"api.listenbrainz.org/1/popularity/top-recordings-for-artist/{MASSIVE}", [
        {"recording_mbid": "t", "recording_name": "Teardrop", "artist_name": "Massive Attack",
         "total_listen_count": 10}])
    r.add("labs.api.listenbrainz.org/similar-recordings/json", [])
    r.add("api.deezer.com/search/artist", {"data": [{"id": 612, "name": "Massive Attack"}]})
    r.add("api.deezer.com/artist/612/radio", {"data": [
        dz_track(1, "Teardrop", "Massive Attack"),  # the seed itself: dropped
        dz_track(2, "Glory Box", "Portishead"),
        dz_track(3, "Hymn of the Big Wheel", "Massive Attack"),
    ]})
    out = run(music_data.similar_tracks("Massive Attack", "Teardrop", limit=10))
    assert [t["name"] for t in out] == ["Glory Box", "Hymn of the Big Wheel"]
    assert out[0]["source"] == "deezer"
    assert 0 < out[1]["match"] < out[0]["match"] <= 0.5


def test_canonical_recording_without_token_uses_mb_search_and_popularity(env):
    r = env.router
    mb_artist(r, COLDPLAY, "Coldplay")
    r.add(f"api.listenbrainz.org/1/popularity/top-recordings-for-artist/{COLDPLAY}",
          httpx.Response(401, json={"code": 401, "error": "you need to provide an Auth token"}))
    r.add("musicbrainz.org/ws/2/recording", {"recordings": [
        {"id": "a", "title": "Yellow", "score": 100, "artist-credit": [{"name": "Coldplay", "artist": {"id": COLDPLAY}}]},
        {"id": YELLOW, "title": "Yellow", "score": 90, "artist-credit": [{"name": "Coldplay", "artist": {"id": COLDPLAY}}]},
        {"id": "z", "title": "Yellow Submarine", "score": 80, "artist-credit": [{"name": "Coldplay"}]},
    ]})

    def popularity(request):
        asked = json.loads(request.content)["recording_mbids"]
        assert "z" not in asked  # non-matching titles never sent
        return [{"recording_mbid": "a", "total_listen_count": 3, "total_user_count": 1},
                {"recording_mbid": YELLOW, "total_listen_count": 3061528, "total_user_count": 237049}]
    r.add("api.listenbrainz.org/1/popularity/recording", popularity)

    seed = run(music_data.canonical_recording("Coldplay", "Yellow"))
    assert seed["recording_mbid"] == YELLOW and seed["listen_count"] == 3061528
    # After the 401 the endpoint is not asked again (until the recheck time).
    run(music_data.canonical_recording("Coldplay", "Clocks"))
    assert r.count(f"api.listenbrainz.org/1/popularity/top-recordings-for-artist/") == 1


def test_similar_artists_merges_listenbrainz_and_deezer(env):
    r = env.router
    mb_artist(r, MASSIVE, "Massive Attack")
    r.add("labs.api.listenbrainz.org/similar-artists/json", [
        {"artist_mbid": "p", "name": "Portishead", "score": 8000},
        {"artist_mbid": "rh", "name": "Radiohead", "score": 7000},
        {"artist_mbid": "m", "name": "Massive Attack", "score": 100},  # the seed: dropped
    ])
    r.add("api.deezer.com/search/artist", {"data": [{"id": 612, "name": "Massive Attack"}]})
    r.add("api.deezer.com/artist/612/related", {"data": [
        {"id": 1, "name": "Tricky", "link": "https://dz/1", "picture_xl": "https://img/1"},
        {"id": 2, "name": "Portishead", "link": "https://dz/2", "picture_xl": "https://img/2"},
    ]})
    out = run(music_data.similar_artists("Massive Attack", limit=10))
    names = [a["name"] for a in out]
    assert names[0] == "Portishead" and out[0]["match"] == 1.0
    assert set(names) == {"Portishead", "Radiohead", "Tricky"}
    assert all(SIMILAR_ARTIST_KEYS <= a.keys() and 0 <= a["match"] <= 1 for a in out)
    assert out[0]["sources"] == ["listenbrainz", "deezer"] and out[0]["mbid"] == "p"
    assert out[0]["url"] == "https://dz/2"


def test_similar_artists_deezer_only_when_musicbrainz_fails(env):
    r = env.router
    r.add("musicbrainz.org/ws/2/artist", httpx.Response(500))
    r.add("api.deezer.com/search/artist", {"data": [{"id": 612, "name": "Massive Attack"}]})
    r.add("api.deezer.com/artist/612/related", {"data": [{"id": 1, "name": "Tricky"}, {"id": 2, "name": "Lamb"}]})
    out = run(music_data.similar_artists("Massive Attack"))
    assert [a["name"] for a in out] == ["Tricky", "Lamb"]
    assert out[0]["match"] == 1.0 and out[1]["match"] < 1.0


def test_artist_top_tracks_deezer_then_listenbrainz(env):
    r = env.router
    r.add("api.deezer.com/search/artist", {"data": [{"id": 612, "name": "Massive Attack"}]})
    r.add("api.deezer.com/artist/612/top", {"data": [
        dz_track(1, "Teardrop", "Massive Attack", rank=839576),
        dz_track(2, "Teardrop (Remastered 2019)", "Massive Attack", rank=400000),
        dz_track(3, "Angel", "Massive Attack", rank=843503),
    ]})
    out = run(music_data.artist_top_tracks("Massive Attack", limit=5))
    assert [t["name"] for t in out] == ["Teardrop", "Angel"]  # remaster deduped
    assert all(TOP_TRACK_KEYS <= t.keys() for t in out)
    assert out[0]["listeners"] == 839576


def test_artist_top_tracks_listenbrainz_fallback(env):
    r = env.router
    r.add("api.deezer.com/search/artist", {"data": []})
    mb_artist(r, MASSIVE, "Massive Attack")
    r.add(f"api.listenbrainz.org/1/popularity/top-recordings-for-artist/{MASSIVE}", [
        {"recording_mbid": "t", "recording_name": "Teardrop", "artist_name": "Massive Attack",
         "total_listen_count": 3000000, "total_user_count": 228000, "length": 330000},
    ])
    out = run(music_data.artist_top_tracks("Massive Attack"))
    assert out == [{"name": "Teardrop", "artist": "Massive Attack", "playcount": 3000000, "listeners": 228000,
                    "mbid": "t", "album": "", "duration_ms": 330000, "url": "", "source": "listenbrainz"}]


def test_search_tracks_with_itunes_dedupes(env):
    r = env.router
    r.add("api.deezer.com/search", {"data": [dz_track(1, "Teardrop (Mazaruni Dub One)", "Massive Attack")]})
    r.add("itunes.apple.com/search", {"results": [
        {"trackName": "Teardrop (Mazaruni Dub One)", "artistName": "Massive Attack", "trackTimeMillis": 300000},
        {"trackName": "Teardrop (Mad Professor Mazaruni Vocal Mix)", "artistName": "Massive Attack"},
    ]})
    out = run(music_data.search_tracks("teardrop remix", limit=10, include_itunes=True))
    assert [(t["name"], t["source"]) for t in out] == [
        ("Teardrop (Mazaruni Dub One)", "deezer"), ("Teardrop (Mad Professor Mazaruni Vocal Mix)", "itunes")]
    assert all(SEARCH_KEYS <= t.keys() for t in out)
    # Without include_itunes and with Deezer answering, iTunes is not asked.
    run(music_data.search_tracks("another query", limit=10))
    assert r.count("itunes.apple.com/search") == 1


def test_genre_tracks_from_listenbrainz(env):
    r = env.router
    r.add("api.listenbrainz.org/1/lb-radio/tags", [
        {"recording_mbid": "r1", "percent": 100}, {"recording_mbid": "r2", "percent": 99},
        {"recording_mbid": "r3", "percent": 98}])
    r.add("api.listenbrainz.org/1/metadata/recording/", {
        "r1": {"recording": {"name": "Tarantula", "length": 300000}, "artist": {"name": "Pendulum"},
               "release": {"name": "Hold Your Colour"}},
        "r2": {"recording": {"name": "Nano"}, "artist": {"name": "Camo & Krooked"}},
        "r3": {"recording": {"name": "No artist"}, "artist": {}},
    })
    r.add("api.listenbrainz.org/1/popularity/recording", [
        {"recording_mbid": "r1", "total_listen_count": 1000, "total_user_count": 300}])
    out = run(music_data.genre_tracks("drum and bass", limit=10))
    assert [(t["artist"], t["name"], t["listeners"]) for t in out] == [
        ("Pendulum", "Tarantula", 300), ("Camo & Krooked", "Nano", 0)]
    tags_call = [c for c in r.calls if c.url.path == "/1/lb-radio/tags"][0]
    assert tags_call.url.params["tag"] == "drum and bass"
    assert tags_call.url.params["pop_begin"] == str(env.settings.music_data.genre_pop_begin)


def test_genre_tracks_falls_back_to_deezer_genre_chart(env):
    r = env.router
    r.add("api.listenbrainz.org/1/lb-radio/tags", [])
    r.add("api.deezer.com/genre", {"data": [{"id": 0, "name": "All"}, {"id": 106, "name": "Electro"}]})
    r.add("api.deezer.com/chart/106/tracks", {"data": [dz_track(9, "Song", "DJ", rank=700000)]})
    out = run(music_data.genre_tracks("electronic", limit=5))
    assert [(t["artist"], t["name"], t["listeners"]) for t in out] == [("DJ", "Song", 700000)]
    assert run(music_data.genre_tracks("no such genre at all")) == []


def test_track_info_combines_sources(env):
    r = env.router
    r.add("api.deezer.com/search", {"data": [dz_track(3128096, "Yellow", "Coldplay", rank=971942,
                                                      duration=266, album="Parachutes")]})
    r.add("api.deezer.com/track/3128096", {"id": 3128096, "isrc": "GBAYE0000267", "duration": 266,
                                           "rank": 971942, "bpm": 86.7, "release_date": "2000-07-10"})
    mb_artist(r, COLDPLAY, "Coldplay")
    r.add(f"api.listenbrainz.org/1/popularity/top-recordings-for-artist/{COLDPLAY}", [
        {"recording_mbid": YELLOW, "recording_name": "Yellow", "artist_name": "Coldplay",
         "total_listen_count": 3061528, "total_user_count": 237049}])
    r.add(f"musicbrainz.org/ws/2/recording/{YELLOW}", {"id": YELLOW, "title": "Yellow", "genres": [
        {"name": "britpop", "count": 2}, {"name": "alternative rock", "count": 5}]})
    info = run(music_data.track_info("Coldplay", "Yellow"))
    assert TRACK_INFO_KEYS <= info.keys()
    assert info["duration_ms"] == 266000 and info["album"] == "Parachutes"
    assert info["mbid"] == YELLOW and info["listeners"] == 237049 and info["playcount"] == 3061528
    assert info["tags"] == ["alternative rock", "britpop"]
    assert info["isrc"] == "GBAYE0000267" and info["image"] == "https://img/3128096.jpg"

    light = run(music_data.track_info("Coldplay", "Yellow", light=True))
    assert light["duration_ms"] == 266000 and light["mbid"] == ""


def test_track_info_none_when_nobody_knows_it(env):
    assert run(music_data.track_info("Nobody", "Nothing")) is None  # every route answers 404


def test_artist_info_shape(env):
    r = env.router
    mb_artist(r, MASSIVE, "Massive Attack")
    r.add(f"musicbrainz.org/ws/2/artist/{MASSIVE}", {
        "id": MASSIVE, "name": "Massive Attack", "genres": [{"name": "trip hop", "count": 10}],
        "relations": [{"type": "wikidata", "url": {"resource": "https://www.wikidata.org/wiki/Q357418"}}]})
    r.add("api.deezer.com/search/artist", {"data": [
        {"id": 612, "name": "Massive Attack", "picture_xl": "https://img/ma.jpg", "nb_fan": 1200000}]})
    info = run(music_data.artist_info("Massive Attack"))
    assert ARTIST_INFO_KEYS <= info.keys()
    assert info["mbid"] == MASSIVE and info["tags"] == ["trip hop"] and info["bio"] is None
    assert info["image_url"] == "https://img/ma.jpg" and info["listeners"] == 1200000
    assert info["wikidata_url"].endswith("Q357418")


# --- source client behaviour --------------------------------------------------------------

def test_deezer_error_in_200_is_a_failure(env, caplog):
    env.router.add("api.deezer.com/chart/0/tracks",
                   {"error": {"type": "Exception", "message": "Quota limit exceeded", "code": 4}})
    with caplog.at_level(logging.WARNING):
        assert run(deezer.chart_tracks()) == []
    assert any("deezer" in m and "Quota limit exceeded" in m for m in caplog.messages)
    run(deezer.chart_tracks())
    assert env.router.count("api.deezer.com/chart") == 2  # failures are not cached


def test_network_error_returns_empty_and_warns(env, caplog):
    def boom(request):
        raise httpx.ConnectError("down", request=request)
    env.router.add("api.deezer.com/", boom)
    with caplog.at_level(logging.WARNING):
        assert run(deezer.related_artists("X")) == []
    assert any("deezer" in m and "ConnectError" in m for m in caplog.messages)


def test_cache_hits_then_expires(env):
    env.router.add("api.deezer.com/chart/0/tracks", {"data": [dz_track(1, "A", "X")]})
    run(deezer.chart_tracks())
    run(deezer.chart_tracks())
    assert env.router.count("api.deezer.com/chart") == 1
    env.clock[0] += 12 * 3600 + 1
    run(deezer.chart_tracks())
    assert env.router.count("api.deezer.com/chart") == 2


def test_deezer_cache_never_longer_than_a_day(env, monkeypatch):
    monkeypatch.setattr(env.settings.music_data, "deezer_cache_hours", 1000.0)
    assert deezer._ttl() == 24 * 3600
    env.router.add("api.deezer.com/chart/0/tracks", {"data": []})
    run(deezer.chart_tracks())
    env.clock[0] += 24 * 3600 + 1
    run(deezer.chart_tracks())
    assert env.router.count("api.deezer.com/chart") == 2


def test_pacing_spaces_requests(env):
    env.router.add("api.deezer.com/", {"data": []})
    run(deezer.chart_tracks(limit=1))
    run(deezer.chart_tracks(limit=2))
    assert env.sleeps and abs(env.sleeps[-1] - deezer._src.min_interval) < 1e-6


def test_listenbrainz_waits_when_rate_limit_exhausted(env):
    exhausted = httpx.Response(200, json=[], headers={"X-RateLimit-Remaining": "0", "X-RateLimit-Reset-In": "7"})
    env.router.add("labs.api.listenbrainz.org/similar-artists/json", exhausted)
    run(lb.similar_artists("a"))
    assert lb._src.blocked_until == pytest.approx(env.clock[0] + 7)
    env.sleeps.clear()
    run(lb.similar_artists("b"))
    assert env.sleeps and env.sleeps[0] == pytest.approx(7)


def test_listenbrainz_429_waits_and_retries_once(env):
    env.router.add("labs.api.listenbrainz.org/similar-artists/json", Seq([
        httpx.Response(429, headers={"X-RateLimit-Remaining": "0", "X-RateLimit-Reset-In": "3"}),
        [{"artist_mbid": "p", "name": "Portishead", "score": 1}],
    ]))
    out = run(lb.similar_artists("a"))
    assert [a["name"] for a in out] == ["Portishead"]
    assert env.router.count("labs.api.listenbrainz.org") == 2
    assert any(s == pytest.approx(3) for s in env.sleeps)


def test_listenbrainz_token_header_and_lookup(env, monkeypatch):
    # Without a token, lookup is skipped and no Authorization header is sent.
    assert run(lb.lookup("Coldplay", "Yellow")) is None
    assert env.router.count("api.listenbrainz.org/1/metadata/lookup") == 0
    env.router.add("api.listenbrainz.org/1/metadata/lookup/", {
        "recording_mbid": YELLOW, "recording_name": "Yellow", "artist_credit_name": "Coldplay",
        "artist_mbids": [COLDPLAY], "release_name": "Parachutes"})
    env.router.add("labs.api.listenbrainz.org/", [])
    monkeypatch.setattr(env.settings.listenbrainz, "token", "tok123")
    hit = run(lb.lookup("Coldplay", "Yellow"))
    assert hit["recording_mbid"] == YELLOW and hit["artist_mbids"] == [COLDPLAY]
    call = [c for c in env.router.calls if c.url.path.startswith("/1/metadata/lookup")][0]
    assert call.headers["Authorization"] == "Token tok123"
    assert "zonik/" in call.headers["User-Agent"].lower()
    run(lb.similar_artists("x"))  # labs host: token not sent
    labs = [c for c in env.router.calls if c.url.host == "labs.api.listenbrainz.org"][0]
    assert "Authorization" not in labs.headers
    # With a token, canonical resolution uses the lookup first.
    seed = run(music_data.canonical_recording("Coldplay", "Yellow"))
    assert seed["recording_mbid"] == YELLOW and seed["artist_mbid"] == COLDPLAY


def test_submit_listens(env):
    seen = []

    def submit(request):
        seen.append((request.headers.get("Authorization"), json.loads(request.content)))
        return {"status": "ok"}
    env.router.add("api.listenbrainz.org/1/submit-listens", submit)
    listen = lb.make_listen("Coldplay", "Yellow", album="Parachutes", listened_at=1700000000, duration_ms=266000)
    assert run(lb.submit_listens([listen], token="user-tok")) is True
    assert run(lb.submit_listens([listen], token="user-tok", listen_type="playing_now")) is True
    (auth1, body1), (_, body2) = seen
    assert auth1 == "Token user-tok"
    assert body1["listen_type"] == "single" and body1["payload"][0]["listened_at"] == 1700000000
    assert body1["payload"][0]["track_metadata"]["release_name"] == "Parachutes"
    assert body2["listen_type"] == "playing_now" and "listened_at" not in body2["payload"][0]
    assert run(lb.submit_listens([listen])) is False  # no token anywhere: nothing sent
    assert len(seen) == 2
    with pytest.raises(ValueError):
        run(lb.submit_listens([listen, listen], token="t"))


# --- ListenBrainz user stats (taste profile) ------------------------------------------------

def test_lb_user_stats(env):
    env.router.add("api.listenbrainz.org/1/stats/user/alice/artists", {"payload": {"artists": [
        {"artist_name": "Coldplay", "artist_mbid": COLDPLAY, "listen_count": 120},
        {"artist_name": "Massive Attack", "artist_mbids": [MASSIVE], "listen_count": 30},
        {"artist_name": "", "listen_count": 5}]}})
    env.router.add("api.listenbrainz.org/1/stats/user/alice/recordings", {"payload": {"recordings": [
        {"track_name": "Yellow", "artist_name": "Coldplay", "recording_mbid": YELLOW, "listen_count": 40}]}})
    artists = run(lb.user_top_artists("alice", count=10))
    assert artists == [{"name": "Coldplay", "playcount": 120, "mbid": COLDPLAY},
                       {"name": "Massive Attack", "playcount": 30, "mbid": MASSIVE}]
    recs = run(lb.user_top_recordings("alice"))
    assert recs == [{"name": "Yellow", "artist": "Coldplay", "playcount": 40, "recording_mbid": YELLOW}]
    req = [r for r in env.router.calls if r.url.path.endswith("/artists")][0]
    assert req.url.params["range"] == "half_yearly" and req.url.params["count"] == "10"


def test_lb_user_stats_not_computed_yet(env, caplog):
    env.router.add("api.listenbrainz.org/1/stats/user/bob/artists", httpx.Response(204))
    env.router.add("api.listenbrainz.org/1/stats/user/bob/recordings", httpx.Response(204))
    with caplog.at_level(logging.WARNING):
        assert run(lb.user_top_artists("bob")) == []
        assert run(lb.user_top_recordings("bob")) == []
    assert not [r for r in caplog.records if r.levelno >= logging.WARNING]
    assert run(lb.user_top_artists("")) == []
