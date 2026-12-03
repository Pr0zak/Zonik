"""ListenBrainz API and labs API: similarity, popularity, tag radio, metadata, listen submission.

- Every response carries X-RateLimit-Limit/Remaining/Reset-In (about 30 per window per IP).
  When Remaining hits 0 the next request waits Reset-In seconds; a 429 waits and retries once.
  Requests are also paced at about 1/s as the docs ask.
- With a user token configured (listenbrainz.token) every api.listenbrainz.org call sends
  `Authorization: Token <token>`. /1/metadata/lookup answers 401 without one, so it is
  skipped (returns None) when no token is set.
- labs.api.listenbrainz.org is unversioned; the similarity algorithm names come from
  music_data.lb_similar_*_algorithm so they can change without code.
- Similar recordings only work with the canonical recording MBID (the one LB's popularity
  and metadata endpoints return); other MBIDs of the same song give an empty list.
"""
from __future__ import annotations

import time

import httpx

from backend.config import get_settings
from backend.services.sources import SourceClient

API = "https://api.listenbrainz.org/1"
LABS = "https://labs.api.listenbrainz.org"
METADATA_CHUNK = 25
# Without a token, top-recordings-for-artist answers 401 for most artists ("bad actors and AI
# scrapers"); after one such answer it is skipped for this long.
TOKEN_RECHECK_S = 6 * 3600
_top_needs_token_until = 0.0


def _token() -> str:
    return get_settings().listenbrainz.token or ""


def _headers(url: str) -> dict:
    tok = _token()
    return {"Authorization": f"Token {tok}"} if tok and url.startswith(API) else {}


def _rate_headers(src: SourceClient, resp: httpx.Response) -> None:
    rem = resp.headers.get("X-RateLimit-Remaining")
    if rem is None:
        return
    try:
        remaining = int(rem)
    except ValueError:
        return
    if remaining <= 0:
        try:
            reset_in = float(resp.headers.get("X-RateLimit-Reset-In") or 1)
        except ValueError:
            reset_in = 1.0
        src.blocked_until = max(src.blocked_until, _now_fn() + max(reset_in, 0.5))


def _now_fn() -> float:
    # Look the clock up through the package so tests that fake it are honoured.
    from backend.services import sources
    return sources._now()


_src = SourceClient("listenbrainz", min_interval=1.0, max_entries=3000,
                    on_response=_rate_headers, headers_fn=_headers)


def _ttl() -> float:
    return get_settings().music_data.cache_hours * 3600


async def _get(url: str, params: dict | None = None, ttl: float | None = None):
    return await _src.request_json("GET", url, params=params, ttl_s=_ttl() if ttl is None else ttl)


def _labs_rows(data) -> list[dict]:
    """Labs endpoints answer a plain list, or (older form) a list of {type, data} blocks."""
    if not isinstance(data, list):
        return []
    if data and isinstance(data[0], dict) and data[0].get("type") in ("markup", "dataset"):
        for block in data:
            if block.get("type") == "dataset":
                return list(block.get("data") or [])
        return []
    return [r for r in data if isinstance(r, dict)]


async def similar_recordings(recording_mbid: str, algorithm: str | None = None) -> list[dict]:
    """[{recording_mbid, name, artist, score, release_name, caa_release_mbid}], best first."""
    if not recording_mbid:
        return []
    algo = algorithm or get_settings().music_data.lb_similar_recordings_algorithm
    data = await _get(f"{LABS}/similar-recordings/json",
                      {"recording_mbids": recording_mbid, "algorithm": algo})
    out = []
    for r in _labs_rows(data):
        if not r.get("recording_mbid") or not r.get("recording_name"):
            continue
        out.append({
            "recording_mbid": r["recording_mbid"],
            "name": r["recording_name"],
            "artist": r.get("artist_credit_name") or "",
            "score": float(r.get("score") or 0),
            "release_name": r.get("release_name") or "",
            "caa_release_mbid": r.get("caa_release_mbid") or "",
        })
    return sorted(out, key=lambda r: -r["score"])


async def similar_artists(artist_mbid: str, algorithm: str | None = None) -> list[dict]:
    """[{artist_mbid, name, score}], best first."""
    if not artist_mbid:
        return []
    algo = algorithm or get_settings().music_data.lb_similar_artists_algorithm
    data = await _get(f"{LABS}/similar-artists/json", {"artist_mbids": artist_mbid, "algorithm": algo})
    out = [{"artist_mbid": r.get("artist_mbid", ""), "name": r["name"], "score": float(r.get("score") or 0)}
           for r in _labs_rows(data) if r.get("name")]
    return sorted(out, key=lambda r: -r["score"])


async def top_recordings_for_artist(artist_mbid: str) -> list[dict]:
    """The artist's recordings by listen count (canonical MBIDs). Effectively needs a token:
    anonymous calls get 401 except for responses LB has cached.
    [{recording_mbid, name, artist, listen_count, user_count, length_ms, release_name,
      caa_release_mbid, tags}]."""
    global _top_needs_token_until
    if not artist_mbid:
        return []
    if not _token() and _now_fn() < _top_needs_token_until:
        return []
    data = await _get(f"{API}/popularity/top-recordings-for-artist/{artist_mbid}")
    if data is None and _src.last_status == 401 and not _token():
        # LB serves this endpoint anonymously only from its cache now; stop asking for a while.
        _top_needs_token_until = _now_fn() + TOKEN_RECHECK_S
    out = []
    for r in data if isinstance(data, list) else []:
        if not r.get("recording_mbid") or not r.get("recording_name"):
            continue
        out.append({
            "recording_mbid": r["recording_mbid"],
            "name": r["recording_name"],
            "artist": r.get("artist_name") or "",
            "listen_count": int(r.get("total_listen_count") or 0),
            "user_count": int(r.get("total_user_count") or 0),
            "length_ms": int(r.get("length") or 0),
            "release_name": r.get("release_name") or "",
            "caa_release_mbid": r.get("caa_release_mbid") or "",
            "tags": [t.get("tag") for t in r.get("tags") or [] if t.get("tag")],
        })
    return out


async def recording_popularity(mbids: list[str]) -> dict[str, dict]:
    """{mbid: {listen_count, user_count}} for the MBIDs LB knows (POST, one call)."""
    mbids = [m for m in dict.fromkeys(mbids) if m]
    if not mbids:
        return {}
    data = await _src.request_json("POST", f"{API}/popularity/recording",
                                   json_body={"recording_mbids": mbids}, ttl_s=_ttl())
    out = {}
    for r in data if isinstance(data, list) else []:
        if r.get("recording_mbid") and r.get("total_listen_count") is not None:
            out[r["recording_mbid"]] = {"listen_count": int(r.get("total_listen_count") or 0),
                                        "user_count": int(r.get("total_user_count") or 0)}
    return out


async def tag_radio(tag: str, pop_begin: int | None = None, pop_end: int | None = None,
                    count: int = 25) -> list[dict]:
    """A random sample of recordings tagged `tag` inside a popularity band (percent):
    [{recording_mbid, percent, source, tag_count}]. MBIDs only; names via recording_metadata.
    Not cached: each call is meant to give a fresh sample."""
    if not tag:
        return []
    md = get_settings().music_data
    params = {"tag": tag, "pop_begin": md.genre_pop_begin if pop_begin is None else pop_begin,
              "pop_end": md.genre_pop_end if pop_end is None else pop_end, "count": count}
    data = await _get(f"{API}/lb-radio/tags", params, ttl=0)
    return [r for r in data if isinstance(r, dict) and r.get("recording_mbid")] if isinstance(data, list) else []


async def recording_metadata(mbids: list[str]) -> dict[str, dict]:
    """{mbid: {name, artist, artist_mbids, length_ms, release_name, release_mbid, caa_release_mbid}}."""
    mbids = [m for m in dict.fromkeys(mbids) if m]
    out: dict[str, dict] = {}
    for i in range(0, len(mbids), METADATA_CHUNK):
        chunk = mbids[i:i + METADATA_CHUNK]
        data = await _get(f"{API}/metadata/recording/",
                          {"recording_mbids": ",".join(chunk), "inc": "artist release"})
        if not isinstance(data, dict):
            continue
        for mbid, m in data.items():
            rec = m.get("recording") or {}
            art = m.get("artist") or {}
            rel = m.get("release") or {}
            if not rec.get("name"):
                continue
            out[mbid] = {
                "name": rec["name"],
                "artist": art.get("name") or "",
                "artist_mbids": [a.get("artist_mbid") for a in art.get("artists") or [] if a.get("artist_mbid")],
                "length_ms": int(rec.get("length") or 0),
                "release_name": rel.get("name") or "",
                "release_mbid": rel.get("mbid") or "",
                "caa_release_mbid": rel.get("caa_release_mbid") or "",
            }
    return out


async def lookup(artist: str, title: str) -> dict | None:
    """Resolve (artist, title) to LB's canonical recording via /1/metadata/lookup.
    Needs a token (401 without one), so returns None at once when none is configured.
    {recording_mbid, name, artist, artist_mbids, release_name, release_mbid}."""
    if not _token() or not artist or not title:
        return None
    data = await _get(f"{API}/metadata/lookup/", {"artist_name": artist, "recording_name": title})
    if not isinstance(data, dict) or not data.get("recording_mbid"):
        return None
    return {
        "recording_mbid": data["recording_mbid"],
        "name": data.get("recording_name") or title,
        "artist": data.get("artist_credit_name") or artist,
        "artist_mbids": list(data.get("artist_mbids") or []),
        "release_name": data.get("release_name") or "",
        "release_mbid": data.get("release_mbid") or "",
    }


async def sitewide_top_recordings(range_: str = "week", count: int = 50) -> list[dict]:
    """LB's sitewide chart. Badly skewed by small, very active fanbases (BTS week after week),
    so music_data does not use it for charts. [{name, artist, listen_count, recording_mbid}]."""
    data = await _get(f"{API}/stats/sitewide/recordings", {"range": range_, "count": count}, ttl=6 * 3600)
    rows = (((data or {}).get("payload") or {}).get("recordings")) or []
    return [{"name": r.get("track_name", ""), "artist": r.get("artist_name", ""),
             "listen_count": int(r.get("listen_count") or 0), "recording_mbid": r.get("recording_mbid") or ""}
            for r in rows if r.get("track_name")]


async def user_top_artists(username: str, range: str = "half_yearly", count: int = 50) -> list[dict]:
    """A user's most-listened artists from ListenBrainz stats. [{name, playcount, mbid}].
    204 (stats not computed yet) or any failure gives []."""
    if not username:
        return []
    data = await _get(f"{API}/stats/user/{username}/artists", {"range": range, "count": count},
                      ttl=6 * 3600)
    rows = (((data or {}).get("payload") or {}).get("artists")) or []
    out = []
    for r in rows:
        name = r.get("artist_name") or ""
        if not name:
            continue
        mbids = r.get("artist_mbids") or []
        out.append({"name": name, "playcount": int(r.get("listen_count") or 0),
                    "mbid": r.get("artist_mbid") or (mbids[0] if mbids else "")})
    return out


async def user_top_recordings(username: str, range: str = "half_yearly", count: int = 100) -> list[dict]:
    """A user's most-listened recordings from ListenBrainz stats.
    [{name, artist, playcount, recording_mbid}]. 204 (stats not computed yet) or any failure
    gives []."""
    if not username:
        return []
    data = await _get(f"{API}/stats/user/{username}/recordings", {"range": range, "count": count},
                      ttl=6 * 3600)
    rows = (((data or {}).get("payload") or {}).get("recordings")) or []
    return [{"name": r.get("track_name", ""), "artist": r.get("artist_name", ""),
             "playcount": int(r.get("listen_count") or 0),
             "recording_mbid": r.get("recording_mbid") or ""}
            for r in rows if r.get("track_name")]


def make_listen(artist: str, title: str, *, album: str = "", listened_at: int | None = None,
                duration_ms: int = 0, recording_mbid: str = "", client: str = "Zonik") -> dict:
    """One listen in the submit-listens payload shape (omit listened_at for playing_now)."""
    info: dict = {"media_player": client, "submission_client": "Zonik"}
    if duration_ms:
        info["duration_ms"] = int(duration_ms)
    if recording_mbid:
        info["recording_mbid"] = recording_mbid
    meta: dict = {"artist_name": artist, "track_name": title, "additional_info": info}
    if album:
        meta["release_name"] = album
    listen: dict = {"track_metadata": meta}
    if listened_at is not None:
        listen["listened_at"] = int(listened_at)
    return listen


async def submit_listens(listens: list[dict], token: str | None = None,
                         listen_type: str = "single") -> bool:
    """POST /1/submit-listens. listen_type: "single" (one listen), "playing_now" (one listen,
    no listened_at) or "import" (up to 1000). Uses `token` (a user's own) or the configured one.
    True when LB answered {"status": "ok"}."""
    tok = token or _token()
    if not tok or not listens:
        return False
    if listen_type in ("single", "playing_now") and len(listens) != 1:
        raise ValueError(f"{listen_type} takes exactly one listen")
    payload = []
    for listen in listens[:1000]:
        item = dict(listen)
        if listen_type == "playing_now":
            item.pop("listened_at", None)
        elif "listened_at" not in item:
            item["listened_at"] = int(time.time())
        payload.append(item)
    data = await _src.request_json("POST", f"{API}/submit-listens",
                                   json_body={"listen_type": listen_type, "payload": payload},
                                   headers={"Authorization": f"Token {tok}"})
    return isinstance(data, dict) and data.get("status") == "ok"


# --- fresh releases ------------------------------------------------------------------------

CAA = "https://coverartarchive.org/release"
FRESH_TTL_S = 6 * 3600
FRESH_MAX_DAYS = 90  # the sitewide endpoint answers 400 above this


def caa_cover_url(release_mbid: str, size: int = 250) -> str:
    """Cover Art Archive front cover for a release (redirects to the image; 404 if none)."""
    return f"{CAA}/{release_mbid}/front-{size}" if release_mbid else ""


def _fresh_rows(data) -> list[dict]:
    rows = (((data or {}).get("payload") or {}).get("releases")) if isinstance(data, dict) else None
    out = []
    for r in rows or []:
        if not isinstance(r, dict) or not r.get("release_name") or not r.get("artist_credit_name"):
            continue
        caa_mbid = r.get("caa_release_mbid") or ""
        has_cover = bool(r.get("caa_id")) and bool(caa_mbid)
        out.append({
            "release_name": r["release_name"],
            "artist_credit_name": r["artist_credit_name"],
            "release_date": r.get("release_date") or "",
            "release_mbid": r.get("release_mbid") or "",
            "release_group_mbid": r.get("release_group_mbid") or "",
            "artist_mbids": [m for m in r.get("artist_mbids") or [] if m],
            "caa_id": r.get("caa_id"),
            "caa_release_mbid": caa_mbid,
            "cover_url": caa_cover_url(caa_mbid) if has_cover else "",
            "release_group_primary_type": r.get("release_group_primary_type") or "",
            "release_group_secondary_type": r.get("release_group_secondary_type") or "",
            "release_tags": [t for t in r.get("release_tags") or [] if isinstance(t, str) and t],
            "listen_count": int(r.get("listen_count") or 0),
            "confidence": int(r.get("confidence") or 0),
        })
    return out


async def fresh_releases(days: int = 14, sort: str = "release_date", past: bool = True,
                         future: bool = False) -> list[dict]:
    """Sitewide releases from the last `days` days (GET /1/explore/fresh-releases/, no token
    needed; a few thousand rows, about 1.6 MB for 14 days, so cached for 6 h). Each row:
    {release_name, artist_credit_name, release_date, release_mbid, release_group_mbid,
     artist_mbids, caa_id, caa_release_mbid, cover_url, release_group_primary_type,
     release_group_secondary_type, release_tags, listen_count, confidence}.
    listen_count is 0 for nearly every row; release_tags are filled for under 10 %."""
    days = max(1, min(int(days), FRESH_MAX_DAYS))
    params = {"days": days, "sort": sort, "past": str(past).lower(), "future": str(future).lower()}
    # The path needs its trailing slash: without it LB answers 308.
    data = await _get(f"{API}/explore/fresh-releases/", params, ttl=FRESH_TTL_S)
    return _fresh_rows(data)


async def user_fresh_releases(username: str, days: int | None = None, sort: str = "release_date",
                              past: bool = True, future: bool = False) -> list[dict]:
    """Recent releases by artists `username` listens to (GET /1/user/{name}/fresh_releases,
    no token needed; LB's default window is about 30 days). Same row shape as fresh_releases,
    with `confidence` set (how strongly the user follows the artist). Empty for an unknown
    user (404) or an account without enough listens yet."""
    if not username:
        return []
    params: dict = {"sort": sort, "past": str(past).lower(), "future": str(future).lower()}
    if days:
        params["days"] = max(1, min(int(days), FRESH_MAX_DAYS))
    data = await _get(f"{API}/user/{username}/fresh_releases", params, ttl=FRESH_TTL_S)
    return _fresh_rows(data)
