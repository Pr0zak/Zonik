"""Discovery features on the music_data layer (Last.fm reads need Pro since 2026-12-01):
remix discovery, catalog fallback, recommender sourcing and tags, the scheduler's chart /
similar / remix tasks and the discovery routes. music_data is mocked; no network."""
import json
from types import SimpleNamespace

import pytest

from backend.services import catalog, music_data, recommender as rec, remix_discovery
from backend.workers import scheduler


def _async(value):
    async def f(*a, **k):
        return value(*a, **k) if callable(value) else value
    return f


# --- remix discovery ---------------------------------------------------------------------

@pytest.mark.asyncio
async def test_find_remixes_uses_itunes_and_filters(monkeypatch):
    calls = []

    async def fake_search(query, limit=30, include_itunes=False):
        calls.append((query, include_itunes))
        return [
            {"name": "Song (Club Mix)", "artist": "A", "listeners": 500, "source": "deezer"},
            {"name": "Song", "artist": "A", "listeners": 900, "source": "deezer"},
            {"name": "Song (B Remix)", "artist": "A", "listeners": 0, "source": "itunes"},
        ]
    monkeypatch.setattr(music_data, "search_tracks", fake_search)
    stats = {"raw_results": 0}
    out = await remix_discovery.find_remixes("A", "Song", limit=10, stats=stats)
    assert all(inc for _, inc in calls) and len(calls) == 3
    assert [r["name"] for r in out] == ["Song (Club Mix)", "Song (B Remix)"]
    assert out[1]["source"] == "itunes" and out[0]["version_type"] == "club"
    assert stats["raw_results"] == 9


@pytest.mark.asyncio
async def test_find_remixes_reports_no_results(monkeypatch):
    monkeypatch.setattr(music_data, "search_tracks", _async([]))
    stats = {"raw_results": 0}
    assert await remix_discovery.find_remixes("A", "Song", stats=stats) == []
    assert stats["raw_results"] == 0


# --- catalog fallback ----------------------------------------------------------------------

@pytest.mark.asyncio
async def test_catalog_falls_back_to_music_data(monkeypatch):
    catalog._cache.clear()

    async def dz_fail(q, limit):
        raise RuntimeError("down")
    monkeypatch.setattr(catalog, "_deezer_search", dz_fail)
    monkeypatch.setattr(music_data, "search_tracks", _async([
        {"name": "Yellow", "artist": "Coldplay", "album": "Parachutes", "duration_ms": 266000,
         "image": "c.jpg", "preview_url": "p.m4a", "url": "https://itunes/x", "source": "itunes"}]))
    res = await catalog.search_catalog("coldplay yellow-fallback")
    assert res["source"] == "itunes" and "error" not in res
    t = res["tracks"][0]
    assert (t["title"], t["duration"], t["cover_url"], t["source_id"]) == ("Yellow", 266, "c.jpg", "https://itunes/x")


@pytest.mark.asyncio
async def test_catalog_all_sources_down_says_so(monkeypatch):
    catalog._cache.clear()

    async def dz_fail(q, limit):
        raise RuntimeError("down")
    monkeypatch.setattr(catalog, "_deezer_search", dz_fail)
    monkeypatch.setattr(music_data, "search_tracks", _async([]))
    res = await catalog.search_catalog("nothing-anywhere")
    assert res["tracks"] == [] and "unavailable" in res["error"]


# --- recommender tags -------------------------------------------------------------------------

@pytest.fixture
def clean_tag_cache():
    rec._track_tag_cache.clear()
    rec._artist_tag_cache.clear()
    yield
    rec._track_tag_cache.clear()
    rec._artist_tag_cache.clear()


@pytest.mark.asyncio
async def test_candidate_tags_capped_cached_and_artist_fallback(monkeypatch, clean_tag_cache):
    looked_up = []

    async def fake_info(artist, title, light=False):
        looked_up.append((artist, title))
        return {"tags": ["indie", "rock", "a", "b", "c", "d"]} if artist == "A" else None
    monkeypatch.setattr(music_data, "track_info", fake_info)

    cands = [{"artist": "A", "track": "1"}, {"artist": "B", "track": "2"},
             {"artist": "A", "track": "3"}, {"artist": "C", "track": "4"},
             {"artist": "D", "track": "5", "tags": ["x"]}]
    await rec._fetch_candidate_tags(cands, max_lookups=2)
    assert looked_up == [("A", "1"), ("B", "2")]
    assert cands[0]["tags"] == ["indie", "rock", "a", "b", "c"]
    assert "tags" not in cands[1]
    assert cands[2]["tags"] == cands[0]["tags"]  # past the cap: artist's cached tags
    assert "tags" not in cands[3]
    assert cands[4]["tags"] == ["x"]

    # next call: cached tracks (including the empty answer for B) aren't looked up again
    again = [{"artist": "A", "track": "1"}, {"artist": "B", "track": "2"}]
    await rec._fetch_candidate_tags(again, max_lookups=5)
    assert looked_up == [("A", "1"), ("B", "2")]
    assert again[0]["tags"][0] == "indie" and "tags" not in again[1]


def test_explanations_are_source_neutral():
    base = {"artist_affinity": 0.0, "genre_match": 0.0, "lastfm_similar": 0.9, "popularity": 0.0,
            "novelty": 0.0}
    lb = rec._generate_explanation({"source": "similar_track", "source_detail": "Similar to X — Y",
                                    "match_source": "listenbrainz"}, base)
    assert lb == "Similar to X — Y. played by similar listeners on ListenBrainz"
    dz = rec._generate_explanation({"source": "x", "match_source": "deezer"}, base)
    assert "Deezer" in dz and "Last.fm" not in dz
    assert "Last.fm" not in rec._generate_explanation({"source": "trending"}, base)


# --- recommender sourcing and the keep-existing guard ----------------------------------------

def _stub_sources(monkeypatch, empty=False):
    def maybe(v):
        return _async([] if empty else v)
    monkeypatch.setattr(music_data, "similar_tracks", maybe(
        [{"name": "Sim", "artist": "S", "match": 0.8, "source": "listenbrainz"}]))
    monkeypatch.setattr(music_data, "similar_artists", maybe(
        [{"name": "Rel", "match": 1.0, "sources": ["listenbrainz", "deezer"]}]))
    monkeypatch.setattr(music_data, "artist_top_tracks", maybe(
        [{"name": "Hit", "artist": "Rel", "listeners": 700_000, "source": "deezer"}]))
    monkeypatch.setattr(music_data, "genre_tracks", maybe(
        [{"name": "G", "artist": "Gen", "listeners": 1200, "source": "listenbrainz"},
         {"name": "", "artist": "Nameless", "listeners": 1}]))
    monkeypatch.setattr(music_data, "chart_tracks", maybe(
        [{"name": "Top", "artist": "T", "listeners": 900_000, "source": "deezer"}]))
    monkeypatch.setattr(music_data, "track_info", _async(None))


async def _seed_favorite(db):
    from backend.models.artist import Artist
    from backend.models.favorite import Favorite
    from backend.models.track import Track
    from backend.models.user import User
    db.add(User(id="u-owner", username="owner", password_hash="x", subsonic_api_key="k", role="admin"))
    db.add(Artist(id="ar1", name="Fav Artist"))
    db.add(Track(id="t1", title="Fav Song", artist_id="ar1", file_path="/m/a.flac"))
    db.add(Favorite(id="f1", track_id="t1", user_id="u-owner"))
    await db.commit()


@pytest.mark.asyncio
async def test_source_candidates_all_strategies(db_ready, monkeypatch):
    from backend.database import async_session
    _stub_sources(monkeypatch)
    async with async_session() as db:
        await _seed_favorite(db)
        profile = {"favorite_artists": ["Fav Artist"], "genre_distribution": {"indie": 0.5}}
        cands = await rec.source_candidates(db, profile)
    by = {c["track"]: c for c in cands}
    assert set(by) == {"Sim", "Hit", "G", "Top"}
    assert by["Sim"]["source"] == "similar_track" and by["Sim"]["lastfm_match"] == 0.8
    assert by["Sim"]["match_source"] == "listenbrainz"
    assert by["Hit"]["source"] == "similar_artist" and by["Hit"]["lastfm_listeners"] == 700_000
    assert by["G"]["source"] == "tag" and by["G"]["source_detail"] == "Top indie track"
    assert by["Top"]["source"] == "trending" and "Last.fm" not in by["Top"]["source_detail"]


@pytest.mark.asyncio
async def test_refresh_keeps_existing_when_sourcing_is_empty(db_ready, monkeypatch):
    from datetime import datetime
    from backend.database import async_session
    from backend.models.recommendation import Recommendation
    _stub_sources(monkeypatch, empty=True)
    monkeypatch.setattr(rec, "validate_downloaded_recommendations", _async(0))
    monkeypatch.setattr(rec, "_batch_fetch_itunes", _async(None))
    monkeypatch.setattr(rec, "score_previews_with_clap", _async({"scored": 0}))
    async with async_session() as db:
        for i in range(3):
            db.add(Recommendation(id=f"r{i}", artist="A", track=f"t{i}", source="tag", score=0.5,
                                  status="pending", created_at=datetime.utcnow()))
        await db.commit()
        res = await rec.refresh_recommendations(db, use_claude=False)
        assert res["kept_existing"] == 3 and res["recommendations_saved"] == 0
        assert res["reason"] == rec.SOURCING_EMPTY_MESSAGE
        from sqlalchemy import func, select
        n = (await db.execute(select(func.count()).select_from(Recommendation))).scalar()
        assert n == 3


@pytest.mark.asyncio
async def test_refresh_empty_without_existing_says_why(db_ready, monkeypatch):
    from backend.database import async_session
    _stub_sources(monkeypatch, empty=True)
    monkeypatch.setattr(rec, "validate_downloaded_recommendations", _async(0))
    monkeypatch.setattr(rec, "_batch_fetch_itunes", _async(None))
    monkeypatch.setattr(rec, "score_previews_with_clap", _async({"scored": 0}))
    async with async_session() as db:
        res = await rec.refresh_recommendations(db, use_claude=False)
    assert res["recommendations_saved"] == 0 and res["reason"] == rec.SOURCING_EMPTY_MESSAGE


# --- scheduler -------------------------------------------------------------------------------

def test_no_scheduled_task_skipped_for_lastfm():
    assert not scheduler._LASTFM_READ_TASKS


@pytest.mark.asyncio
async def test_top_charts_task_fails_loudly_when_no_chart(monkeypatch):
    monkeypatch.setattr(music_data, "chart_tracks", _async([]))
    with pytest.raises(Exception, match="No chart data"):
        await scheduler._run_lastfm_top_tracks(None, SimpleNamespace(), count=10)


@pytest.mark.asyncio
async def test_top_charts_task_uses_chart(db_ready, monkeypatch):
    from backend.database import async_session
    monkeypatch.setattr(music_data, "chart_tracks", _async(
        [{"name": "Top", "artist": "T", "listeners": 5}, {"name": "Two", "artist": "U", "listeners": 1}]))
    job = SimpleNamespace()
    async with async_session() as db:
        await scheduler._run_lastfm_top_tracks(db, job, count=2)
    assert json.loads(job.result)["missing"] == 2
    assert [m["track"] for m in json.loads(job.tracks)] == ["Top", "Two"]


@pytest.mark.asyncio
async def test_discover_similar_reason_when_sources_empty(db_ready, monkeypatch):
    from backend.database import async_session
    monkeypatch.setattr(music_data, "similar_tracks", _async([]))
    job = SimpleNamespace()
    async with async_session() as db:
        await _seed_favorite(db)
        await scheduler._run_discover_similar(db, job, count=5)
    res = json.loads(job.result)
    assert res["favorites_checked"] == 1 and res["similar_found"] == 0 and "ListenBrainz" in res["reason"]


@pytest.mark.asyncio
async def test_discover_similar_finds_missing(db_ready, monkeypatch):
    from backend.database import async_session
    monkeypatch.setattr(music_data, "similar_tracks", _async(
        [{"name": "Sim", "artist": "S", "match": 0.9, "source": "listenbrainz"}]))
    job = SimpleNamespace()
    async with async_session() as db:
        await _seed_favorite(db)
        await scheduler._run_discover_similar(db, job, count=5)
    assert "reason" not in json.loads(job.result)
    assert json.loads(job.tracks)[0]["track"] == "Sim"


# --- discovery routes ------------------------------------------------------------------------

@pytest.mark.asyncio
async def test_top_tracks_route(db_ready, monkeypatch):
    from backend.api import discovery
    from backend.database import async_session
    monkeypatch.setattr(music_data, "chart_tracks", _async([]))
    async with async_session() as db:
        out = await discovery.top_tracks(limit=10, page=1, db=db)
        assert out["tracks"] == [] and "Deezer" in out["error"]
        monkeypatch.setattr(music_data, "chart_tracks", _async([{"name": "Top", "artist": "T", "listeners": 3}]))
        out = await discovery.top_tracks(limit=10, page=1, db=db)
    assert out["total"] == 1 and out["missing"] == 1 and "error" not in out


@pytest.mark.asyncio
async def test_similar_by_track_and_info_routes(db_ready, monkeypatch):
    from backend.api import discovery
    from backend.database import async_session
    monkeypatch.setattr(music_data, "similar_tracks", _async(
        [{"name": "Sim", "artist": "S", "match": 0.5, "source": "deezer"}]))
    monkeypatch.setattr(music_data, "track_info", _async(None))
    monkeypatch.setattr(music_data, "artist_info", _async({"name": "A", "bio": None}))
    async with async_session() as db:
        out = await discovery.similar_by_track(artist="A", track="B", limit=5, db=db)
    assert out["tracks"][0]["source"] == "deezer" and out["tracks"][0]["in_library"] is False
    assert "error" in await discovery.track_info(artist="A", track="B")
    assert (await discovery.artist_info(artist="A"))["name"] == "A"


@pytest.mark.asyncio
async def test_search_route_merges_artist_top(db_ready, monkeypatch):
    from backend.api import discovery
    from backend.database import async_session
    monkeypatch.setattr(music_data, "search_tracks", _async(lambda q, limit=30: [
        {"name": "Yellow", "artist": "Coldplay", "listeners": 9}]))
    monkeypatch.setattr(music_data, "artist_top_tracks", _async(lambda a, limit=20: [
        {"name": "Yellow", "artist": "Coldplay", "listeners": 9},
        {"name": "Fix You", "artist": "Coldplay", "listeners": 8}]))
    async with async_session() as db:
        out = await discovery.discovery_search(q="coldplay", limit=10, db=db)
    assert [t["name"] for t in out["tracks"]] == ["Yellow", "Fix You"]


@pytest.fixture(autouse=True)
def _no_music_network(no_music_network):
    """music_data reads answer empty here (no network); tests stub what they need."""
