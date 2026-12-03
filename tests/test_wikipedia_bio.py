"""Artist biographies from Wikipedia: the source client (Wikidata sitelink -> REST summary),
music_data.artist_info's bio fields, enrichment's write rules (attribution line, no
overwrite, bio-only gate, rate limit, not-found memo) and Subsonic getArtistInfo2.
Every HTTP call is answered by an httpx.MockTransport (no network).

Run: uv run --with pytest --with pytest-asyncio pytest tests/test_wikipedia_bio.py
"""
import asyncio
from types import SimpleNamespace

import httpx
import pytest

import backend.services.enrichment as enrichment
import backend.services.music_data as music_data
from backend.services import sources
from backend.services.sources import deezer, musicbrainz as mb, wikipedia
from test_music_data import MASSIVE, Router, mb_artist

CLIENTS = [deezer._src, mb._src, wikipedia._src]
ENTITY = "www.wikidata.org/wiki/Special:EntityData/Q357418.json"
SUMMARY = "en.wikipedia.org/api/rest_v1/page/summary/Massive_Attack"
MA_EXTRACT = ("Massive Attack are an English trip hop collective formed in 1988 in Bristol, England. "
              "As of 2026, the group consists of Del Naja and Marshall.")


def entity(title="Massive Attack", qid="Q357418"):
    sitelinks = {"enwiki": {"site": "enwiki", "title": title}} if title else {}
    return {"entities": {qid: {"id": qid, "sitelinks": sitelinks}}}


def summary_body(title="Massive Attack", extract=MA_EXTRACT, type_="standard"):
    return {"type": type_, "title": title, "extract": extract,
            "content_urls": {"desktop": {"page": "https://en.wikipedia.org/wiki/" + title.replace(" ", "_")}}}


@pytest.fixture
def env(monkeypatch):
    router = Router()
    clock = [1000.0]

    async def fake_sleep(s):
        clock[0] += s

    monkeypatch.setattr(sources, "_now", lambda: clock[0])
    monkeypatch.setattr(sources, "_sleep", fake_sleep)
    transport = httpx.MockTransport(router)
    wikipedia.reset()
    enrichment.reset_bio_state()
    for c in CLIENTS:
        c.reset()
        c.transport = transport
        c._http = None
        c._loop = None
    yield SimpleNamespace(router=router, clock=clock)
    wikipedia.reset()
    enrichment.reset_bio_state()
    for c in CLIENTS:
        c.reset()
        c.transport = None
        c._http = None
        c._loop = None


def run(coro):
    return asyncio.run(coro)


# --- source client -------------------------------------------------------------------------

def test_qid_and_title_parsing():
    assert wikipedia.qid_from("https://www.wikidata.org/wiki/Q357418") == "Q357418"
    assert wikipedia.qid_from("Q42") == "Q42"
    assert wikipedia.qid_from("https://example.com/") == ""
    assert wikipedia._enwiki_title_from_url("https://en.wikipedia.org/wiki/Bj%C3%B6rk") == "Björk"
    assert wikipedia._enwiki_title_from_url("https://de.wikipedia.org/wiki/Massive_Attack") == ""


def test_title_from_wikidata_then_summary(env):
    env.router.add(ENTITY, entity())
    env.router.add(SUMMARY, summary_body())
    got = run(wikipedia.artist_summary("https://www.wikidata.org/wiki/Q357418"))
    assert got == {"title": "Massive Attack", "extract": MA_EXTRACT,
                   "url": "https://en.wikipedia.org/wiki/Massive_Attack"}
    ua = env.router.calls[0].headers["user-agent"]
    assert ua.startswith("Zonik/") and "github.com" in ua
    # cached: a second call sends nothing
    run(wikipedia.artist_summary("https://www.wikidata.org/wiki/Q357418"))
    assert len(env.router.calls) == 2


def test_summary_parse_and_encoding(env):
    env.router.add("en.wikipedia.org/api/rest_v1/page/summary/", summary_body(title="AC/DC"))
    got = run(wikipedia.summary("AC/DC"))
    assert got["title"] == "AC/DC"
    assert env.router.calls[0].url.raw_path.endswith(b"/summary/AC%2FDC")
    assert wikipedia.parse_summary({"type": "standard", "title": "X", "extract": "  "}) is None
    assert wikipedia.parse_summary(None) is None


def test_disambiguation_page_skipped_and_memoised(env):
    env.router.add(ENTITY, entity(title="Mercury"))
    env.router.add("en.wikipedia.org/api/rest_v1/page/summary/Mercury",
                   summary_body(title="Mercury", type_="disambiguation"))
    assert run(wikipedia.artist_summary("https://www.wikidata.org/wiki/Q357418")) is None
    n = len(env.router.calls)
    assert run(wikipedia.artist_summary("https://www.wikidata.org/wiki/Q357418")) is None
    assert len(env.router.calls) == n  # "no article" cached


def test_no_enwiki_sitelink_falls_back_to_en_relation_or_none(env):
    env.router.add(ENTITY, entity(title=None))
    assert run(wikipedia.artist_summary("https://www.wikidata.org/wiki/Q357418")) is None
    wikipedia._results.clear()
    env.router.add(SUMMARY, summary_body())
    got = run(wikipedia.artist_summary("https://www.wikidata.org/wiki/Q357418",
                                       "https://en.wikipedia.org/wiki/Massive_Attack"))
    assert got["url"].endswith("/Massive_Attack")


def test_transient_failure_is_not_memoised(env):
    env.router.add(ENTITY, httpx.Response(503))
    assert run(wikipedia.artist_summary("Q357418")) is None
    env.router.add(ENTITY, entity())
    env.router.add(SUMMARY, summary_body())
    assert run(wikipedia.artist_summary("Q357418"))["title"] == "Massive Attack"


def test_trim_at_sentence_end():
    long = " ".join(f"Sentence number {i} is here." for i in range(200))
    out = wikipedia.trim(long, 300)
    assert len(out) <= 300 and out.endswith(".")
    assert wikipedia.trim("Short. Text.", 300) == "Short. Text."
    nostop = "word " * 400
    cut = wikipedia.trim(nostop, 100)
    assert len(cut) <= 100 and cut.endswith("…")


# --- music_data.artist_info --------------------------------------------------------------

def _mb_massive(router, relations):
    mb_artist(router, MASSIVE, "Massive Attack")
    router.add(f"musicbrainz.org/ws/2/artist/{MASSIVE}",
               {"id": MASSIVE, "name": "Massive Attack", "relations": relations})
    router.add("api.deezer.com/search/artist", {"data": []})


def test_artist_info_fills_bio_from_mb_wikidata_relation(env):
    _mb_massive(env.router, [{"type": "wikidata", "url": {"resource": "https://www.wikidata.org/wiki/Q357418"}}])
    env.router.add(ENTITY, entity())
    env.router.add(SUMMARY, summary_body())
    info = run(music_data.artist_info("Massive Attack"))
    assert info["bio"] == MA_EXTRACT
    assert info["bio_url"] == "https://en.wikipedia.org/wiki/Massive_Attack"
    assert info["bio_source"] == "Wikipedia"


def test_artist_info_with_known_mbid_skips_search_and_never_searches_wikipedia(env):
    _mb_massive(env.router, [])  # no wiki relation -> no bio, and no Wikipedia request at all
    info = run(music_data.artist_info("Massive Attack", mbid=MASSIVE))
    assert info["bio"] is None and info["bio_url"] == "" and info["bio_source"] == ""
    assert env.router.count("musicbrainz.org/ws/2/artist") == 1  # lookup only, no search
    assert env.router.count("en.wikipedia.org") == 0 and env.router.count("www.wikidata.org") == 0


# --- enrichment ----------------------------------------------------------------------------

class FakeDB:
    async def commit(self):
        pass


def artist_ns(i=1, bio=None, image="img.jpg", mbid="mbid"):
    return SimpleNamespace(id=f"a{i}", name=f"Artist {i}", biography=bio, image_url=image, musicbrainz_id=mbid)


def track_for(artist):
    return SimpleNamespace(title="Song", genre="Rock", musicbrainz_id="rec", file_path="/m/x.flac",
                           cover_art_path="/c.jpg", artist=artist, album=None)


@pytest.fixture
def stub_info(monkeypatch):
    calls = []
    answer = {"value": {"mbid": "mbid", "image_url": "img.jpg", "bio": "Bio text.",
                        "bio_url": "https://en.wikipedia.org/wiki/X", "bio_source": "Wikipedia"}}

    async def artist_info(artist, mbid=""):
        calls.append((artist, mbid))
        return answer["value"]

    async def recording_lookup(mbid):
        return {"title": "Song"}

    monkeypatch.setattr(music_data, "artist_info", artist_info)
    monkeypatch.setattr(mb, "recording_lookup", recording_lookup)
    enrichment.reset_bio_state()
    yield SimpleNamespace(calls=calls, answer=answer)
    enrichment.reset_bio_state()


def test_bio_written_with_attribution_line(stub_info):
    artist = artist_ns()
    changes = run(enrichment.enrich_track(FakeDB(), track_for(artist)))
    assert artist.biography == "Bio text.\n\nFrom Wikipedia: https://en.wikipedia.org/wiki/X"
    assert changes.get("artist_biography") is True
    assert stub_info.calls == [("Artist 1", "mbid")]  # bio-only lookup passes the known MBID


def test_existing_bio_never_overwritten(stub_info):
    artist = artist_ns(bio="Hand-written bio", image=None)  # lookup runs for the image
    run(enrichment.enrich_track(FakeDB(), track_for(artist)))
    assert artist.biography == "Hand-written bio"
    assert artist.image_url == "img.jpg"
    # with image + mbid + bio present there is no lookup at all
    artist2 = artist_ns(i=2, bio="Kept")
    run(enrichment.enrich_track(FakeDB(), track_for(artist2)))
    assert [c[0] for c in stub_info.calls] == ["Artist 1"]


def test_not_found_is_memoised(stub_info):
    stub_info.answer["value"] = {"mbid": "mbid", "image_url": "img.jpg", "bio": None, "bio_url": ""}
    artist = artist_ns()
    for _ in range(3):
        run(enrichment.enrich_track(FakeDB(), track_for(artist)))
    assert len(stub_info.calls) == 1
    assert artist.biography is None


def test_bio_only_lookups_are_rate_limited(stub_info, monkeypatch):
    monkeypatch.setattr(enrichment, "BIO_LOOKUPS_PER_WINDOW", 3)
    clock = [5000.0]
    monkeypatch.setattr(sources, "_now", lambda: clock[0])
    stub_info.answer["value"] = None
    for i in range(6):
        run(enrichment.enrich_track(FakeDB(), track_for(artist_ns(i=i))))
    assert len(stub_info.calls) == 3
    clock[0] += enrichment.BIO_WINDOW_S + 1  # window rolls over
    run(enrichment.enrich_track(FakeDB(), track_for(artist_ns(i=10))))
    assert len(stub_info.calls) == 4


def test_missing_image_lookup_not_limited_by_bio_budget(stub_info, monkeypatch):
    monkeypatch.setattr(enrichment, "BIO_LOOKUPS_PER_WINDOW", 0)
    artist = artist_ns(image=None)
    run(enrichment.enrich_track(FakeDB(), track_for(artist)))
    assert len(stub_info.calls) == 1 and artist.biography.startswith("Bio text.")


# --- Subsonic ------------------------------------------------------------------------------

def test_subsonic_artist_info_body():
    from backend.subsonic.browsing import _artist_info_body
    a = SimpleNamespace(biography="Bio.\n\nFrom Wikipedia: https://en.wikipedia.org/wiki/X",
                        musicbrainz_id=MASSIVE, image_url="https://img/x.jpg")
    body = _artist_info_body(a)
    assert body["biography"].endswith("From Wikipedia: https://en.wikipedia.org/wiki/X")
    assert body["musicBrainzId"] == MASSIVE and body["lastFmUrl"] == ""
    assert body["largeImageUrl"] == "https://img/x.jpg"
    empty = _artist_info_body(SimpleNamespace(biography=None, musicbrainz_id=None, image_url=None))
    assert empty == {"biography": "", "lastFmUrl": ""}
