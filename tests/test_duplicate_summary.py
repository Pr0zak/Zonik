"""The dashboard's duplicate totals: the same numbers as the Duplicates page, worked out
once and again only when the track table changes; and the kept ListenBrainz answer."""
import pytest
from sqlalchemy.ext.asyncio import AsyncSession, create_async_engine

import backend.models  # noqa: F401
from backend.database import Base
from backend.models.artist import Artist
from backend.models.track import Track
from backend.services import cleanup


def _track(i, artist, title, **kw):
    return Track(id=i, title=title, artist_id=artist, file_path=f"{i}.x", **{"file_size": 100, **kw})


@pytest.mark.asyncio
async def test_totals_match_the_duplicates_page_and_follow_changes(monkeypatch):
    monkeypatch.setattr(cleanup, "_dup_summary", None)
    runs = []
    real = cleanup._summarize_duplicates
    monkeypatch.setattr(cleanup, "_summarize_duplicates", lambda rows: runs.append(1) or real(rows))
    engine = create_async_engine("sqlite+aiosqlite://")
    async with engine.begin() as conn:
        await conn.run_sync(Base.metadata.create_all)
    async with AsyncSession(engine, expire_on_commit=False) as db:
        db.add_all([Artist(id="a", name="Beck"), Artist(id="b", name="Beck feat. Someone")])
        db.add_all([
            _track("1", "a", "Lost Cause", format="flac", bitrate=900000, file_size=30),
            _track("2", "b", "Lost Cause (Live)", format="mp3", bitrate=320000, file_size=10),
            _track("3", "a", "Loser", format="flac"), _track("4", "a", "Loser", format="flac", file_size=7),
            _track("5", "a", "Debra", format="flac"), _track("6", None, "Debra", format="flac"),
        ])
        await db.commit()

        async def check():
            full, short = await cleanup.find_duplicates_enriched(db), await cleanup.duplicate_summary(db)
            assert {k: short[k] for k in ("total_groups", "total_duplicates", "reclaimable_bytes")} == \
                   {k: full[k] for k in ("total_groups", "total_duplicates", "reclaimable_bytes")}
            assert short["mixed_formats"] == sum(g["best_format"] != g["worst_format"] for g in full["groups"])
            return short

        assert (await check())["total_groups"] == 2
        await check()
        assert len(runs) == 1
        db.add(_track("7", "a", "Debra", format="flac"))
        await db.commit()
        assert (await check())["total_groups"] == 3
        assert len(runs) == 2
    await engine.dispose()


@pytest.mark.asyncio
async def test_listenbrainz_answer_is_kept(monkeypatch):
    from backend.api import config_api
    calls = []

    async def check(token, timeout=10):
        calls.append(token)
        return {"status": "ok" if token == "good" else "error"}

    clock = [1000.0]
    monkeypatch.setattr(config_api, "_lb_health", None)
    monkeypatch.setattr(config_api, "_listenbrainz_check", check)
    monkeypatch.setattr(config_api.time, "monotonic", lambda: clock[0])
    for token, wait in (("good", 0), ("good", 500), ("good", 200), ("bad", 0), ("bad", 30), ("bad", 40)):
        clock[0] += wait
        await config_api._listenbrainz_health(token)
    assert calls == ["good", "good", "bad", "bad"]
