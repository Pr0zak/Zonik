"""Clients for the public music-data services (charts, similarity, metadata).

One module per service (deezer, apple, musicbrainz, listenbrainz). Each owns one
`SourceClient`: a shared httpx.AsyncClient, a pacing lock, and a TTL cache of
successful JSON responses. Failures come back as None (callers turn that into
None or []) after one warning line naming the service and the status code.
Nothing here touches the network at import time.

The feature-level facade callers use is backend/services/music_data.py.
"""
from __future__ import annotations

import asyncio
import json
import logging
import re
import time
import tomllib
import unicodedata
from collections import OrderedDict
from contextvars import ContextVar
from functools import lru_cache
from pathlib import Path
from typing import Any, Callable
from urllib.parse import urlsplit

import httpx

log = logging.getLogger(__name__)

# Indirections so tests can fake the clock and sleeping.
_now: Callable[[], float] = time.monotonic


async def _sleep(seconds: float) -> None:
    await asyncio.sleep(seconds)


class Patience:
    """What a background batch sets around its lookups: a request turned away is tried more
    often, with longer waits, and `failures` counts the ones that got no answer in the end, so
    the batch can tell "no match" from "no answer". Page loads run without one and stay quick.
    """
    TRIES = 4

    def __init__(self) -> None:
        self.failures = 0


patience: ContextVar[Patience | None] = ContextVar("zonik_source_patience", default=None)


def note_no_answer() -> None:
    p = patience.get()
    if p is not None:
        p.failures += 1


# Longest single wait a rate-limit header may impose before we give up waiting.
MAX_BACKOFF_S = 60.0


@lru_cache
def zonik_version() -> str:
    try:
        path = Path(__file__).resolve().parents[3] / "pyproject.toml"
        with open(path, "rb") as f:
            return str(tomllib.load(f)["project"]["version"])
    except Exception:
        try:
            from importlib.metadata import version
            return version("zonik")
        except Exception:
            return "0"


def user_agent() -> str:
    """Identifies the software only, never the person running it."""
    return f"Zonik/{zonik_version()} (https://github.com/Pr0zak/Zonik)"


class TTLCache:
    """In-memory dict with per-entry expiry and a size cap (oldest dropped first)."""

    MISS = object()

    def __init__(self, max_entries: int = 2000):
        self.max_entries = max_entries
        self._data: OrderedDict[Any, tuple[float, Any]] = OrderedDict()

    def get(self, key: Any) -> Any:
        hit = self._data.get(key)
        if hit is None:
            return TTLCache.MISS
        expires, value = hit
        if _now() >= expires:
            self._data.pop(key, None)
            return TTLCache.MISS
        self._data.move_to_end(key)
        return value

    def set(self, key: Any, value: Any, ttl_s: float) -> None:
        if ttl_s <= 0:
            return
        self._data[key] = (_now() + ttl_s, value)
        self._data.move_to_end(key)
        while len(self._data) > self.max_entries:
            self._data.popitem(last=False)

    def clear(self) -> None:
        self._data.clear()

    def __len__(self) -> int:
        return len(self._data)


class SourceClient:
    """HTTP access to one service: pacing, TTL cache, failure logging, 429 back-off.

    - `min_interval`: seconds between request starts (the pacing lock).
    - `body_error(data) -> str | None`: flags errors a service reports inside a 200 body.
    - `on_response(client, resp)`: hook to read rate-limit headers (sets `blocked_until`).
    - `headers_fn(url) -> dict`: extra headers per request (e.g. an auth token).
    - `retry_statuses`: statuses that mean "slow down": wait (Retry-After / Reset-In, else 2 s)
      and retry once (more often inside a Patience). MusicBrainz answers 503 when over its rate,
      and also whenever its servers are busy.
    - `transport`: tests set an httpx.MockTransport here.
    """

    def __init__(self, name: str, *, min_interval: float, max_entries: int = 2000,
                 timeout: float = 15.0,
                 body_error: Callable[[Any], str | None] | None = None,
                 on_response: Callable[["SourceClient", httpx.Response], None] | None = None,
                 headers_fn: Callable[[str], dict] | None = None,
                 retry_statuses: tuple[int, ...] = (429,)):
        self.name = name
        self.retry_statuses = retry_statuses
        self.last_status: int | None = None  # status of the latest network response
        self.min_interval = min_interval
        self.timeout = timeout
        self.cache = TTLCache(max_entries)
        self.body_error = body_error
        self.on_response = on_response
        self.headers_fn = headers_fn
        self.transport: httpx.AsyncBaseTransport | None = None
        self.blocked_until = 0.0  # monotonic time before which no request may start
        self._last_start = 0.0
        self._http: httpx.AsyncClient | None = None
        self._lock: asyncio.Lock | None = None
        self._loop: asyncio.AbstractEventLoop | None = None
        self.requests = 0  # sent over the network (tests and smoke script read it)

    def reset(self) -> None:
        """Drop cache and pacing state (tests)."""
        self.cache.clear()
        self.blocked_until = 0.0
        self._last_start = 0.0
        self.requests = 0

    def _bind_loop(self) -> None:
        # The client and the lock belong to one event loop; tests and scripts run several.
        loop = asyncio.get_running_loop()
        if self._loop is not loop:
            self._loop = loop
            self._lock = asyncio.Lock()
            self._http = None
        if self._http is None or self._http.is_closed:
            self._http = httpx.AsyncClient(
                timeout=self.timeout,
                headers={"User-Agent": user_agent(), "Accept": "application/json"},
                follow_redirects=True,
                transport=self.transport,
                limits=httpx.Limits(max_connections=5, max_keepalive_connections=2),
            )

    async def _pace(self) -> None:
        assert self._lock is not None
        async with self._lock:
            now = _now()
            wait = max(self._last_start + self.min_interval - now, self.blocked_until - now)
            if wait > 0:
                await _sleep(min(wait, MAX_BACKOFF_S))
            self._last_start = _now()

    def _warn(self, method: str, url: str, what: Any) -> None:
        parts = urlsplit(url)
        log.warning("%s: %s %s%s -> %s", self.name, method, parts.netloc, parts.path, what)

    async def request_json(self, method: str, url: str, *, params: dict | None = None,
                           json_body: Any = None, headers: dict | None = None,
                           ttl_s: float = 0.0) -> Any:
        """The parsed JSON body, or None on any failure. Successful bodies are cached for
        `ttl_s` seconds (0 = not cached)."""
        key = None
        if ttl_s > 0:
            key = (method, url, tuple(sorted((params or {}).items())),
                   json.dumps(json_body, sort_keys=True) if json_body is not None else None)
            hit = self.cache.get(key)
            if hit is not TTLCache.MISS:
                return hit
        self._bind_loop()
        hdrs = dict(self.headers_fn(url)) if self.headers_fn else {}
        if headers:
            hdrs.update(headers)
        patient = patience.get()
        tries = patient.TRIES if patient else 2
        for attempt in range(1, tries + 1):
            await self._pace()
            self.requests += 1
            try:
                assert self._http is not None
                resp = await self._http.request(method, url, params=params, json=json_body,
                                                headers=hdrs or None)
            except Exception as e:  # network error, timeout
                self.last_status = None
                self._warn(method, url, type(e).__name__)
                note_no_answer()
                return None
            self.last_status = resp.status_code
            if self.on_response:
                try:
                    self.on_response(self, resp)
                except Exception:
                    pass
            if resp.status_code in self.retry_statuses and attempt < tries:
                wait = max(_retry_after(resp), 2.0 ** (attempt - 1))
                self.blocked_until = max(self.blocked_until, _now() + wait)
                self._warn(method, url, f"HTTP {resp.status_code}, retrying in {wait:.0f}s")
                continue
            if resp.status_code == 204:  # no content (e.g. ListenBrainz stats not computed yet)
                return None
            if resp.status_code != 200:
                self._warn(method, url, f"HTTP {resp.status_code}")
                if resp.status_code in self.retry_statuses or resp.status_code >= 500:
                    note_no_answer()
                return None
            try:
                data = resp.json()
            except ValueError:
                self._warn(method, url, "HTTP 200 with a non-JSON body")
                return None
            if self.body_error:
                err = self.body_error(data)
                if err:
                    self._warn(method, url, f"HTTP 200 error: {err}")
                    return None
            if key is not None:
                self.cache.set(key, data, ttl_s)
            return data
        return None


def _retry_after(resp: httpx.Response) -> float:
    for h in ("Retry-After", "X-RateLimit-Reset-In"):
        v = resp.headers.get(h)
        if v:
            try:
                return min(max(float(v), 1.0), MAX_BACKOFF_S)
            except ValueError:
                pass
    return 2.0


# --- name matching -------------------------------------------------------------------------

_DROP_PARENS = re.compile(
    r"\s*[\(\[][^\)\]]*\b(feat\.?|ft\.?|featuring|with|remaster(ed)?|explicit|clean|radio edit|"
    r"single version|album version|mono|stereo)\b[^\)\]]*[\)\]]", re.I)
_DASH_SUFFIX = re.compile(r"\s+-\s+.*\b(remaster(ed)?|radio edit|single version|album version|mono|stereo)\b.*$",
                          re.I)
_FEAT = re.compile(r"\s+(feat\.?|ft\.?|featuring)\s+.*$", re.I)
_ARTIST_SPLIT = re.compile(r"\s*(,|&|\band\b|\bx\b|\bwith\b|\bvs\.?)\s*", re.I)


def _fold(s: str) -> str:
    s = unicodedata.normalize("NFKD", s or "")
    s = "".join(c for c in s if not unicodedata.combining(c)).lower()
    return re.sub(r"[^0-9a-z]+", "", s)


def norm_title(title: str) -> str:
    """Comparison key for a song title: drops feat./remaster/edit qualifiers, keeps remix names."""
    t = _DROP_PARENS.sub("", title or "")
    t = _DASH_SUFFIX.sub("", t)
    t = _FEAT.sub("", t)
    return _fold(t) or _fold(title)


def norm_artist(artist: str) -> str:
    """Comparison key for an artist credit: the first named artist only."""
    a = _FEAT.sub("", artist or "")
    first = _ARTIST_SPLIT.split(a, maxsplit=1)[0] if a else ""
    return _fold(first) or _fold(artist)


def track_key(artist: str, title: str) -> tuple[str, str]:
    return norm_artist(artist), norm_title(title)


def same_artist(a: str, b: str) -> bool:
    return bool(a) and bool(b) and (norm_artist(a) == norm_artist(b) or _fold(a) == _fold(b))
