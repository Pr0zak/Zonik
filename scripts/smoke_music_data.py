"""Live smoke test of backend/services/music_data.py against the real services.

    uv run python scripts/smoke_music_data.py

No key is needed. ListenBrainz's /1/metadata/lookup needs a user token
([listenbrainz] token in zonik.toml or LB_TOKEN in the environment); without one it is
skipped and canonical MBIDs are resolved through MusicBrainz + LB popularity instead.
Prints the count, the first results and the request count per source for each call.
"""
from __future__ import annotations

import asyncio
import os
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from backend.config import get_settings  # noqa: E402
from backend.services import music_data  # noqa: E402
from backend.services.sources import apple, deezer, listenbrainz, musicbrainz  # noqa: E402

CLIENTS = {"deezer": deezer._src, "apple-rss": apple._rss, "itunes": apple._search,
           "musicbrainz": musicbrainz._src, "listenbrainz": listenbrainz._src}


def _counts() -> dict[str, int]:
    return {k: c.requests for k, c in CLIENTS.items()}


def _fmt(item: dict) -> str:
    bits = [f"{item.get('artist', '')} - {item.get('name', '')}" if item.get("artist") else item.get("name", "")]
    for k in ("match", "listeners", "playcount", "source", "sources"):
        if k in item and item[k] not in (None, "", []):
            bits.append(f"{k}={item[k]}")
    return "  ".join(str(b) for b in bits)


async def run(label: str, coro, show: int = 5) -> None:
    before = _counts()
    t0 = time.monotonic()
    result = await coro
    dt = time.monotonic() - t0
    used = {k: v - before[k] for k, v in _counts().items() if v - before[k]}
    print(f"\n== {label}  ({dt:.1f}s, requests {used})")
    if result is None:
        print("   None")
    elif isinstance(result, dict):
        for k, v in result.items():
            print(f"   {k}: {v}")
    else:
        print(f"   {len(result)} results")
        for item in result[:show]:
            print("   -", _fmt(item))


async def main() -> None:
    tok = os.environ.get("LB_TOKEN")
    if tok:
        get_settings().listenbrainz.token = tok
    has_token = bool(get_settings().listenbrainz.token)
    print(f"ListenBrainz token: {'yes' if has_token else 'no (metadata lookup skipped)'}")

    await run("chart_tracks(20)", music_data.chart_tracks(20))
    await run("similar_tracks('Coldplay', 'Yellow', 10)", music_data.similar_tracks("Coldplay", "Yellow", 10))
    await run("similar_tracks fallback ('Massive Attack', 'Mazaruni Dub One')",
              music_data.similar_tracks("Massive Attack", "Mazaruni Dub One", 5))
    await run("similar_artists('Massive Attack', 15)", music_data.similar_artists("Massive Attack", 15), show=10)
    await run("artist_top_tracks('Massive Attack', 10)", music_data.artist_top_tracks("Massive Attack", 10))
    await run("search_tracks('teardrop remix', include_itunes)",
              music_data.search_tracks("massive attack teardrop remix", 10, include_itunes=True), show=8)
    await run("genre_tracks('drum and bass', 10)", music_data.genre_tracks("drum and bass", 10))
    await run("genre_tracks fallback ('reggaeton', 5)", music_data.genre_tracks("reggaeton", 5))
    await run("track_info('Coldplay', 'Yellow')", music_data.track_info("Coldplay", "Yellow"))
    await run("track_info light ('Massive Attack', 'Teardrop')",
              music_data.track_info("Massive Attack", "Teardrop", light=True))
    await run("artist_info('Massive Attack')", music_data.artist_info("Massive Attack"))
    await run("cache check: similar_tracks('Coldplay', 'Yellow') again",
              music_data.similar_tracks("Coldplay", "Yellow", 3), show=3)
    if has_token:
        await run("listenbrainz.lookup('Coldplay', 'Yellow') [token]", listenbrainz.lookup("Coldplay", "Yellow"))
    else:
        print("\n== listenbrainz.lookup / submit_listens: skipped (no token)")


if __name__ == "__main__":
    asyncio.run(main())
