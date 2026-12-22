"""The cover wall, release timeline and artist web."""
from datetime import datetime, timedelta

import httpx
import numpy as np
import pytest
from PIL import Image

from backend.services import library_visuals as lv


@pytest.fixture(autouse=True)
def fresh(monkeypatch, tmp_path):
    monkeypatch.setattr(lv, "_wall_dir", lambda: tmp_path / "wall")
    monkeypatch.setattr(lv, "_sound_cache", {})


def cover(folder, name, colour):
    folder.mkdir(exist_ok=True)
    Image.new("RGB", (300, 200), colour).save(folder / name)
    return str(folder / name)


def test_colour_is_the_main_one_not_the_average():
    pic = np.zeros((48, 48, 3), dtype=np.uint8)
    pic[:30] = (230, 20, 20)
    pic[30:] = (20, 20, 230)
    hue, colour, _ = lv.cover_colour(pic)
    assert (hue <= 10 or hue >= 350) and colour > 50
    assert lv.cover_colour(np.full((48, 48, 3), 200, dtype=np.uint8))[1] == 0


def test_covers_keep_their_place_and_only_new_ones_are_read(tmp_path, monkeypatch):
    monkeypatch.setattr(lv, "SHEET_SIDE", 2)
    monkeypatch.setattr(lv, "PER_SHEET", 4)
    paths = [cover(tmp_path / "c", f"{k}.png", (40 * k, 255 - 40 * k, 0)) for k in range(6)]
    (tmp_path / "c" / "bad.jpg").write_text("no picture")
    assert lv.pack_covers(paths[:3] + [str(tmp_path / "c" / "bad.jpg"), "/gone.jpg"]) == 4
    assert lv.sheet_file(0).suffix == ".png"
    assert lv._load_index()["covers"]["/gone.jpg"][0] == -1
    before = lv._load_index()["covers"]
    assert before[paths[1]][0] == 1 and before[str(tmp_path / "c" / "bad.jpg")][0] == -1
    assert lv.pack_covers(paths) == 3
    after = lv._load_index()["covers"]
    assert all(after[p] == before[p] for p in paths[:3]) and after[paths[5]][0] == 5
    # A full sheet settles as JPEG; the pictures are where the index says.
    assert lv.sheet_file(0).suffix == ".jpg" and lv.sheet_file(1).suffix == ".png" and lv.sheet_file(2) is None
    px = Image.open(lv.sheet_file(0)).convert("RGB").getpixel((lv.THUMB + 24, 24))
    assert abs(px[0] - 40) < 8 and abs(px[1] - 215) < 8
    assert lv.pack_covers(paths) == 0


async def _fill(tmp_path):
    from backend.database import async_session
    from backend.models.album import Album
    from backend.models.artist import Artist
    from backend.models.embedding import TrackEmbedding
    from backend.models.play_history import PlayHistory
    from backend.models.track import Track
    rng = np.random.default_rng(2)
    sound = {"a": [1, 0, 0, 0], "b": [0.95, 0.1, 0, 0], "c": [0, 0, 1, 0], "d": [0, 0, 0.9, 0.2]}
    async with async_session() as db:
        for k, a in enumerate(sound):
            db.add(Artist(id=a, name=a.upper()))
            await db.flush()
            db.add(Album(id="al-" + a, title="Album " + a, artist_id=a, year=[1994, 0, 2020, None][k],
                         cover_art_path=cover(tmp_path / "c", a + ".png", (250, 60 * k, 0))))
            await db.flush()
            for n in range(3):
                db.add(Track(id=f"{a}{n}", title=f"{a}{n}", file_path=f"/m/{a}{n}", artist_id=a, album_id="al-" + a,
                             genre="Rock", track_number=3 - n, year=2001 if a == "b" else None,
                             play_count=2 if a == "a" and n == 0 else 0))
        await db.flush()
        for a, v in sound.items():
            for n in range(3):
                e = np.array(v, dtype=np.float32) + rng.normal(0, 0.02, 4).astype(np.float32)
                db.add(TrackEmbedding(track_id=f"{a}{n}", embedding=e.tobytes()))
        t = datetime(2026, 5, 1, 12)
        for n, tid in enumerate(["a0", "c0", "a1", "c1"]):
            db.add(PlayHistory(track_id=tid, played_at=t + timedelta(minutes=4 * n), source="test"))
        db.add(PlayHistory(track_id="b0", played_at=t + timedelta(hours=5), source="test"))
        await db.commit()


@pytest.mark.asyncio
async def test_albums_artists_and_their_songs(db_ready, tmp_path):
    from backend.main import app
    await _fill(tmp_path)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://t") as c:
        first = (await c.get("/api/map/albums")).json()
        assert first["count"] == 4 and first["waiting"] == 4 and first["slot"] == [-1] * 4
        assert "_paths" not in first
        # A year of 0 falls back to the songs' year; none at all stays unknown.
        assert first["year"] == [1994, 2001, 2020, None]
        assert first["plays"] == [2, 0, 0, 0] and first["played"] == [1, 0, 0, 0] and first["tracks"] == [3] * 4
        again = (await c.get("/api/map/albums")).json()
        assert again["waiting"] == 0 and sorted(again["slot"]) == [0, 1, 2, 3]
        assert (await c.get("/api/map/covers/0")).headers["content-type"] == "image/png"
        assert (await c.get("/api/map/covers/9")).status_code == 404

        web = (await c.get("/api/map/artist-web?limit=20")).json()
        name = [n["name"] for n in web["nodes"]]
        assert name[0] == "A"
        pair = {frozenset((name[x["a"]], name[x["b"]])): x for x in web["links"]}
        assert pair[frozenset("AB")]["sound"] > 0.5 and pair[frozenset("CD")]["sound"] > 0.5
        # Played one after the other counts; five hours later doesn't.
        assert pair[frozenset("AC")] ["together"] == 3 and pair[frozenset("AC")]["sound"] == 0
        assert pair[frozenset("AB")]["together"] == 0

        songs = (await c.post("/api/map/tracks-of", json={"album_ids": ["al-c", "al-a"]})).json()["tracks"]
        assert [s["id"] for s in songs] == ["c2", "c1", "c0", "a2", "a1", "a0"]
        assert len((await c.post("/api/map/tracks-of", json={"artist_ids": ["b"]})).json()["tracks"]) == 3
        assert (await c.post("/api/map/tracks-of", json={})).json()["tracks"] == []


@pytest.mark.asyncio
async def test_an_empty_library(db_ready):
    from backend.database import async_session
    async with async_session() as db:
        assert (await lv.artist_web(db)) == {"nodes": [], "links": []}
        assert (await lv.albums(db))["count"] == 0
