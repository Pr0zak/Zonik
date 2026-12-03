"""Lyrics parsing (backend/services/lyrics.py)."""
from backend.services.lyrics import parse_lrc, plain_lines, to_lines


def test_lrc_lines_are_timed_and_sorted_with_repeats_split():
    lines = parse_lrc("[00:15.00][01:10.5]Chorus line\n[00:12.30]Hello world\n[ar:Someone]\nno stamp")
    assert lines == [[12300, "Hello world"], [15000, "Chorus line"], [70500, "Chorus line"]]


def test_plain_text_drops_blank_lines_and_section_markers():
    assert plain_lines("Verse one\n\n[Chorus]\n  Line two  ") == [[-1, "Verse one"], [-1, "Line two"]]


def test_to_lines_needs_a_few_stamps_to_call_it_timed():
    timed, synced = to_lines("[00:01.00]a\n[00:02.00]b\n[00:03.00]c")
    assert synced and [ms for ms, _ in timed] == [1000, 2000, 3000]
    plain, synced = to_lines("[00:01.00]only one\nthen plain")
    assert not synced


# --- LRCLIB fallbacks (no network: httpx.MockTransport) ---
import asyncio

import httpx

from backend.services.lyrics import from_lrclib

LRC = "[00:01.00]one\n[00:02.00]two\n[00:03.00]three\n[00:04.00]four"


def _run(handler, **kw):
    seen = []

    def h(req):
        seen.append((req.url.path, dict(req.url.params)))
        return handler(req)

    async def go():
        async with httpx.AsyncClient(transport=httpx.MockTransport(h)) as c:
            return await from_lrclib(c, kw.get("artist", "Jordan Davis"), kw.get("title", "Damn Good Time"),
                                     kw.get("album", "Bluebird Days"), kw.get("duration", 161.0))
    return asyncio.run(go()), seen


def test_exact_lookup_wins():
    text, seen = _run(lambda r: httpx.Response(200, json={"syncedLyrics": LRC}))
    assert text == LRC and len(seen) == 1 and seen[0][1]["album_name"] == "Bluebird Days"


def test_falls_back_to_lookup_without_album_then_search_by_duration():
    def h(r):
        if r.url.path == "/api/get":
            return httpx.Response(404)
        return httpx.Response(200, json=[
            {"duration": 200, "syncedLyrics": "far"},
            {"duration": 163, "plainLyrics": "plain near"},
            {"duration": 159, "syncedLyrics": "synced near"},
        ])
    text, seen = _run(h)
    assert [p for p, _ in seen] == ["/api/get", "/api/get", "/api/search"]
    assert "album_name" not in seen[1][1]
    assert text == "synced near"


def test_search_ignores_durations_far_off_and_instrumental_stops():
    text, _ = _run(lambda r: httpx.Response(404) if r.url.path == "/api/get"
                   else httpx.Response(200, json=[{"duration": 300, "syncedLyrics": "x"}]))
    assert text is None
    text, seen = _run(lambda r: httpx.Response(200, json={"instrumental": True}))
    assert text is None and len(seen) == 1
