"""Metadata enrichment (backend/services/enrichment.py) and cover art
(backend/services/artwork.py) on the music_data layer, with every source mocked.

Run: uv run --with pytest --with pytest-asyncio pytest tests/test_enrichment_music_data.py
"""
import asyncio
from types import SimpleNamespace

import pytest

import backend.services.artwork as artwork
import backend.services.enrichment as enrichment
import backend.services.music_data as music_data
from backend.services.sources import musicbrainz as mb

pytestmark = pytest.mark.asyncio


class FakeDB:
    def __init__(self):
        self.commits = 0

    async def commit(self):
        self.commits += 1


def make_track(genre=None, mbid="rec-1", artist=None):
    if artist is None:
        artist = SimpleNamespace(name="Massive Attack", biography="Old bio", image_url=None, musicbrainz_id=None)
    return SimpleNamespace(title="Teardrop", genre=genre, musicbrainz_id=mbid, file_path="/m/teardrop.flac",
                           cover_art_path="/covers/x.jpg", artist=artist, album=None)


@pytest.fixture
def stubs(monkeypatch):
    calls = {"track_info": [], "artist_info": []}
    answers = {"track_info": {"tags": ["seen live", "trip hop", "electronic"], "mbid": "x"},
               "artist_info": {"mbid": "artist-mbid", "image_url": "https://img/ma.jpg", "bio": None}}

    async def track_info(artist, title, light=False):
        calls["track_info"].append((artist, title, light))
        return answers["track_info"]

    async def artist_info(artist, mbid=""):
        calls["artist_info"].append(artist)
        return answers["artist_info"]

    async def recording_lookup(mbid):
        return {"title": "Teardrop", "mbid": mbid}

    monkeypatch.setattr(music_data, "track_info", track_info)
    monkeypatch.setattr(music_data, "artist_info", artist_info)
    monkeypatch.setattr(mb, "recording_lookup", recording_lookup)
    enrichment.reset_bio_state()
    yield SimpleNamespace(calls=calls, answers=answers)
    enrichment.reset_bio_state()


def test_pick_genre_skips_junk():
    assert enrichment.pick_genre(["seen live", "Favorites", "1998", "", "trip hop"]) == "trip hop"
    assert enrichment.pick_genre(["seen live"]) is None
    assert enrichment.pick_genre(None) is None


async def test_genre_and_artist_from_music_data(stubs):
    track = make_track()
    db = FakeDB()
    changes = await enrichment.enrich_track(db, track)
    assert track.genre == "trip hop"  # "seen live" skipped
    assert stubs.calls["track_info"] == [("Massive Attack", "Teardrop", False)]  # full lookup: needs tags
    assert track.artist.image_url == "https://img/ma.jpg"
    assert track.artist.musicbrainz_id == "artist-mbid"
    assert track.artist.biography == "Old bio"  # never overwritten with nothing
    assert {"genre", "artist_image", "artist_musicbrainz_id"} <= set(changes)
    assert db.commits == 1


async def test_existing_values_are_kept_and_lookups_skipped(stubs):
    artist = SimpleNamespace(name="Massive Attack", biography="Kept bio", image_url="keep.jpg",
                             musicbrainz_id="keep")
    track = make_track(genre="Downtempo", artist=artist)
    changes = await enrichment.enrich_track(FakeDB(), track)
    assert changes == {}
    assert stubs.calls == {"track_info": [], "artist_info": []}
    assert artist.biography == "Kept bio"


async def test_no_source_answers_changes_nothing(stubs):
    stubs.answers["track_info"] = None
    stubs.answers["artist_info"] = None
    track = make_track()
    db = FakeDB()
    assert await enrichment.enrich_track(db, track) == {}
    assert track.genre is None and track.artist.image_url is None
    assert db.commits == 0


async def test_music_data_error_does_not_lose_musicbrainz_changes(stubs, monkeypatch):
    async def boom(artist, title, light=False):
        raise RuntimeError("deezer down")
    monkeypatch.setattr(music_data, "track_info", boom)

    async def search(artist, title, limit=10):
        return [{"mbid": "found-mbid", "title": title}]
    monkeypatch.setattr(mb, "search_recording", search)
    track = make_track(mbid=None)
    changes = await enrichment.enrich_track(FakeDB(), track)
    assert track.musicbrainz_id == "found-mbid" and changes["musicbrainz_id"] == "found-mbid"


async def test_enrich_track_runs_one_at_a_time(stubs, monkeypatch):
    """Concurrent callers (worker task + batch job) do not overlap their lookups."""
    active, peak = 0, 0

    async def slow_track_info(artist, title, light=False):
        nonlocal active, peak
        active += 1
        peak = max(peak, active)
        await asyncio.sleep(0.02)
        active -= 1
        return {"tags": ["rock"]}
    monkeypatch.setattr(music_data, "track_info", slow_track_info)
    monkeypatch.setattr(enrichment, "_ENRICH_SLOTS", None)
    await asyncio.gather(*(enrichment.enrich_track(FakeDB(), make_track()) for _ in range(3)))
    assert peak == 1


async def test_musicbrainz_calls_use_the_shared_paced_client(monkeypatch):
    seen = []

    async def fake_get(path, params):
        seen.append(path)
        return {"recordings": []}
    monkeypatch.setattr(mb, "_get", fake_get)
    assert await enrichment._musicbrainz_search("A", "T") is None
    assert seen == ["/recording"]


# --- artwork --------------------------------------------------------------------------

async def test_cover_order(monkeypatch):
    order = []

    def src(name, result=None):
        async def f(*a, **k):
            order.append(name)
            return result
        return f
    monkeypatch.setattr(artwork, "_deezer_cover", src("deezer"))
    monkeypatch.setattr(artwork, "_coverartarchive_cover", src("caa"))
    monkeypatch.setattr(artwork, "_itunes_cover", src("itunes", b"img"))
    assert await artwork.fetch_cover_art("A", "Album", "T") == b"img"
    assert order == ["deezer", "caa", "itunes"]

    order.clear()
    monkeypatch.setattr(artwork, "_itunes_cover", src("itunes"))
    assert await artwork.fetch_cover_art("A", None, "T") is None
    assert order == ["deezer", "itunes"]  # no album: CAA skipped, nothing after iTunes


async def test_caa_release_search_uses_paced_client(monkeypatch):
    seen = []

    async def fake_get(path, params):
        seen.append((path, params))
        return {"releases": []}
    monkeypatch.setattr(mb, "_get", fake_get)
    assert await artwork._coverartarchive_cover("Massive Attack", "Mezzanine") is None
    assert seen == [("/release", {"query": 'artist:"Massive Attack" AND release:"Mezzanine"', "limit": 1})]


def test_user_agent_is_shared():
    from backend.services.sources import user_agent
    assert artwork._user_agent() == user_agent()
    import inspect
    for mod in (artwork, enrichment):
        assert "Zonik/0.1.0" not in inspect.getsource(mod)
