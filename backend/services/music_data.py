"""Music data facade: charts, similarity, search and track/artist details.

Built from public services (backend/services/sources): ListenBrainz + MusicBrainz for
similarity, MBIDs, tags and listen counts; Deezer for charts, popularity rank, search
and track details; Apple for a second chart and iTunes search for remixes. The returned
dicts share one shape (name, artist, match, listeners, playcount, url, ...) plus extra
keys (source, mbid, image, ...).

Popularity numbers: `listeners` is Deezer's `rank` (0..~1,000,000) when the item came
from Deezer, and ListenBrainz's distinct-user count when it came from ListenBrainz
(far smaller numbers). `source` says which.

Every function returns [] / None on failure; the source modules log one warning per
failed request.
"""
from __future__ import annotations

import logging

from backend.config import get_settings
from backend.services.sources import apple, deezer, listenbrainz as lb, musicbrainz as mb, wikipedia
from backend.services.sources import norm_title, same_artist, track_key, _fold

log = logging.getLogger(__name__)

# Deezer chart genres a free-form tag can fall back to (ListenBrainz tags are far finer).
_DEEZER_GENRE_ALIASES = {
    "electronic": "Electro", "electronica": "Electro", "edm": "Dance", "house": "Dance",
    "techno": "Electro", "trance": "Dance", "drum and bass": "Electro", "dnb": "Electro",
    "dubstep": "Electro", "hip hop": "Rap/Hip Hop", "hip-hop": "Rap/Hip Hop", "rap": "Rap/Hip Hop",
    "rnb": "R&B", "r&b": "R&B", "soul": "Soul & Funk", "funk": "Soul & Funk",
    "indie": "Alternative", "indie rock": "Alternative", "alternative rock": "Alternative",
    "heavy metal": "Metal", "latin": "Latin Music", "soundtrack": "Films/Games",
}


# --- identity helpers --------------------------------------------------------------------

async def _artist_mbid(artist: str) -> str:
    a = await mb.search_artist(artist)
    return a["mbid"] if a else ""


async def canonical_recording(artist: str, title: str, isrc: str = "") -> dict | None:
    """ListenBrainz's canonical recording for (artist, title):
    {recording_mbid, artist_mbid, name, artist, listen_count, user_count, length_ms, release_name, tags}.

    LB similarity only answers for the canonical MBID (the most-listened recording of the
    song), so the candidates are ranked by LB listen count:
    1. LB /1/metadata/lookup when a token is configured.
    2. LB top recordings for the artist's MusicBrainz MBID, matched by title (needs a token
       in practice; skipped after a 401).
    3. MusicBrainz recording search (up to 100) plus the recordings carrying `isrc`, ranked
       by one LB popularity call; the most-listened wins.
    4. The MusicBrainz search's top hit (may not be canonical; LB similarity can be empty).
    """
    hit = await lb.lookup(artist, title)
    if hit:
        return {"recording_mbid": hit["recording_mbid"],
                "artist_mbid": (hit["artist_mbids"] or [""])[0],
                "name": hit["name"], "artist": hit["artist"], "listen_count": 0, "user_count": 0,
                "length_ms": 0, "release_name": hit["release_name"], "tags": []}
    artist_mbid = await _artist_mbid(artist)
    want = norm_title(title)
    if artist_mbid:
        matches = [r for r in await lb.top_recordings_for_artist(artist_mbid) if norm_title(r["name"]) == want]
        if matches:
            best = max(matches, key=lambda r: r["listen_count"])
            return {**best, "artist_mbid": artist_mbid}
    recs = await mb.search_recording(artist, title, limit=100)
    if isrc:
        known = {r["mbid"] for r in recs}
        recs += [r for r in await mb.recordings_by_isrc(isrc)
                 if r["mbid"] not in known and norm_title(r["title"]) == want]
    if not recs:
        return None
    pop = await lb.recording_popularity([r["mbid"] for r in recs])
    best = max(recs, key=lambda r: (pop.get(r["mbid"], {}).get("listen_count", 0), r["score"]))
    p = pop.get(best["mbid"], {})
    return {"recording_mbid": best["mbid"], "artist_mbid": best["artist_mbid"] or artist_mbid,
            "name": best["title"], "artist": best["artist"], "listen_count": p.get("listen_count", 0),
            "user_count": p.get("user_count", 0), "length_ms": best["length_ms"],
            "release_name": (best["releases"] or [{}])[0].get("title", ""),
            "tags": best["genres"] or best["tags"]}


def _dedupe(items: list[dict]) -> list[dict]:
    seen: set[tuple[str, str]] = set()
    out = []
    for it in items:
        k = track_key(it["artist"], it["name"])
        if k in seen:
            continue
        seen.add(k)
        out.append(it)
    return out


def _from_deezer(t: dict, **extra) -> dict:
    return {
        "name": t["name"], "artist": t["artist"], "album": t.get("album", ""),
        "playcount": 0, "listeners": t.get("rank", 0), "rank": t.get("rank", 0),
        "duration_ms": t.get("duration_ms", 0), "url": t.get("url", ""),
        "image": t.get("cover_url", ""), "preview_url": t.get("preview_url", ""),
        "deezer_id": t.get("deezer_id"), "mbid": "", "source": "deezer", **extra,
    }


# --- charts -------------------------------------------------------------------------------

async def chart_tracks(limit: int = 50, page: int = 1, enrich_ranks: bool = False) -> list[dict]:
    """Sources: Deezer chart (server IP's country) + Apple Music most-played for each
    music_data.chart_countries, merged and deduped by normalized artist+title. Order: best
    position in any feed, ties to the entry found in more feeds. Popularity (`listeners`,
    `rank`) is Deezer's rank; Apple-only entries have 0 unless enrich_ranks=True, which
    looks each one up on Deezer (one search per entry, paced at 4/s).
    Fallback: either source alone when the other fails.
    Shape: [{name, artist, playcount, listeners, url, rank, image, album, duration_ms, sources, source}].
    """
    want = max(1, limit) * max(1, page)
    feeds: list[list[dict]] = []
    dz = await deezer.chart_tracks(limit=min(max(want, 50), 100))
    feeds.append([_from_deezer(t) for t in dz])
    for cc in get_settings().music_data.chart_countries or []:
        rows = await apple.most_played(cc, limit=min(max(want, 50), 100))
        feeds.append([{
            "name": r["name"], "artist": r["artist"], "album": "", "playcount": 0, "listeners": 0,
            "rank": 0, "duration_ms": 0, "url": r["url"], "image": r["cover_url"], "preview_url": "",
            "deezer_id": None, "mbid": "", "source": "apple",
        } for r in rows])

    merged: dict[tuple[str, str], dict] = {}
    for feed in feeds:
        for pos, item in enumerate(feed):
            k = track_key(item["artist"], item["name"])
            cur = merged.get(k)
            if cur is None:
                merged[k] = dict(item, sources=[item["source"]], _best=pos, _hits=1)
                continue
            cur["_best"] = min(cur["_best"], pos)
            cur["_hits"] += 1
            if item["source"] not in cur["sources"]:
                cur["sources"].append(item["source"])
            if not cur["rank"] and item["rank"]:  # keep Deezer's popularity and details
                for f in ("rank", "listeners", "album", "duration_ms", "deezer_id", "preview_url"):
                    cur[f] = item[f]
            if not cur["image"]:
                cur["image"] = item["image"]
    out = sorted(merged.values(), key=lambda m: (m["_best"], -m["_hits"]))
    for m in out:
        m.pop("_best", None)
        m.pop("_hits", None)
    out = out[(page - 1) * limit: page * limit]
    if enrich_ranks:
        for m in out:
            if not m["rank"]:
                d = await deezer.track_lookup(m["artist"], m["name"])
                if d:
                    m.update(rank=d["rank"], listeners=d["rank"], album=d["album"],
                             duration_ms=d["duration_ms"], deezer_id=d["deezer_id"])
    return out


# --- similarity ---------------------------------------------------------------------------

async def similar_tracks(artist: str, title: str, limit: int = 20) -> list[dict]:
    """Source: ListenBrainz labs similar-recordings on the canonical recording MBID
    (see canonical_recording); `match` = score / best score (0..1].
    Fallback (unknown track or no LB result): Deezer artist radio minus the seed track,
    `match` falling from 0.5 to ~0 by position (radio is unscored and artist-level).
    Shape: [{name, artist, match, mbid, source}].
    """
    seed = await canonical_recording(artist, title)
    if seed:
        rows = [r for r in await lb.similar_recordings(seed["recording_mbid"])
                if r["recording_mbid"] != seed["recording_mbid"]]
        if rows:
            top = rows[0]["score"] or 1.0
            out = _dedupe([{"name": r["name"], "artist": r["artist"],
                            "match": round(max(0.0, min(1.0, r["score"] / top)), 4),
                            "mbid": r["recording_mbid"], "source": "listenbrainz"} for r in rows])
            return out[:limit]
    seed_key = track_key(artist, title)
    radio = [t for t in await deezer.artist_radio(artist, limit=max(limit + 5, 25))
             if track_key(t["artist"], t["name"]) != seed_key]
    radio = _dedupe(radio)[:limit]
    n = len(radio) or 1
    return [{"name": t["name"], "artist": t["artist"], "match": round(0.5 * (1 - i / n), 4),
             "mbid": "", "deezer_id": t["deezer_id"], "source": "deezer"} for i, t in enumerate(radio)]


async def similar_artists(artist: str, limit: int = 20) -> list[dict]:
    """Sources, merged: ListenBrainz labs similar-artists (scored, up to 100, needs the
    MusicBrainz artist MBID) and Deezer related artists (20, unscored, tight). LB score is
    normalized to 0..1 by the best score; Deezer position i of n scores 1 - 0.5*i/n. An
    artist in both gets max + 0.25*min. Final `match` is rescaled so the best is 1.0.
    Fallback: whichever source answers.
    Shape: [{name, match, url, mbid, image, sources}].
    """
    artist_mbid = await _artist_mbid(artist)
    lb_rows = await lb.similar_artists(artist_mbid) if artist_mbid else []
    dz_rows = await deezer.related_artists(artist, limit=20)

    merged: dict[str, dict] = {}
    if lb_rows:
        top = lb_rows[0]["score"] or 1.0
        for r in lb_rows:
            merged.setdefault(_fold(r["name"]), {
                "name": r["name"], "mbid": r["artist_mbid"], "url": "", "image": "",
                "_lb": r["score"] / top, "_dz": 0.0, "sources": ["listenbrainz"]})
    n = len(dz_rows) or 1
    for i, a in enumerate(dz_rows):
        k = _fold(a["name"])
        cur = merged.get(k)
        score = 1 - 0.5 * i / n
        if cur is None:
            merged[k] = {"name": a["name"], "mbid": "", "url": a["url"], "image": a["picture_url"],
                         "_lb": 0.0, "_dz": score, "sources": ["deezer"]}
        else:
            cur.update(_dz=score, url=a["url"], image=a["picture_url"])
            cur["sources"].append("deezer")
    merged.pop(_fold(artist), None)
    for m in merged.values():
        hi, lo = max(m["_lb"], m["_dz"]), min(m["_lb"], m["_dz"])
        m["match"] = hi + 0.25 * lo
    out = sorted(merged.values(), key=lambda m: -m["match"])[:limit]
    best = out[0]["match"] if out else 1.0
    for m in out:
        m["match"] = round(m["match"] / best, 4) if best else 0.0
        m.pop("_lb", None)
        m.pop("_dz", None)
    return out


# --- artist / search / genre --------------------------------------------------------------

async def artist_top_tracks(artist: str, limit: int = 20) -> list[dict]:
    """Source: Deezer artist top (listeners = Deezer rank), deduped by title.
    Fallback: ListenBrainz top recordings for the artist's MBID (playcount = LB listens,
    listeners = LB users).
    Shape: [{name, artist, playcount, listeners, mbid, source, ...}].
    """
    rows = await deezer.artist_top_tracks(artist, limit=min(max(limit * 2, 25), 100))
    if rows:
        return _dedupe([_from_deezer(t) for t in rows])[:limit]
    artist_mbid = await _artist_mbid(artist)
    out = []
    for r in await lb.top_recordings_for_artist(artist_mbid) if artist_mbid else []:
        out.append({"name": r["name"], "artist": r["artist"] or artist, "playcount": r["listen_count"],
                    "listeners": r["user_count"], "mbid": r["recording_mbid"], "album": r["release_name"],
                    "duration_ms": r["length_ms"], "url": "", "source": "listenbrainz"})
    return _dedupe(out)[:limit]


async def search_tracks(query: str, limit: int = 30, include_itunes: bool = False) -> list[dict]:
    """Source: Deezer plain search (fuzzy, popularity-ranked; listeners = Deezer rank).
    include_itunes=True (remix/version discovery) appends iTunes Search results not
    already found (listeners 0), so up to `limit` from each source. Fallback: iTunes alone
    when Deezer fails or finds nothing.
    Shape: [{name, artist, listeners, url, album, duration_ms, source}].
    """
    rows = [_from_deezer(t) for t in await deezer.search_tracks(query, limit=limit)]
    if include_itunes or not rows:
        for r in await apple.itunes_search(query, limit=min(limit, 50)):
            rows.append({"name": r["name"], "artist": r["artist"], "album": r["album"], "playcount": 0,
                         "listeners": 0, "rank": 0, "duration_ms": r["duration_ms"], "url": r["url"],
                         "image": r["cover_url"], "preview_url": r["preview_url"], "mbid": "",
                         "source": "itunes"})
    return _dedupe(rows)[:limit * 2 if include_itunes else limit]


def _deezer_genre_name(tag: str) -> str:
    t = tag.strip().lower()
    return _DEEZER_GENRE_ALIASES.get(t, tag)


async def genre_tracks(tag: str, limit: int = 20) -> list[dict]:
    """Replaces tag.getTopTracks.

    Source: ListenBrainz tag radio (a random sample from the music_data.genre_pop_* popularity
    band, so not a ranked list and different each call), names from LB recording metadata,
    listeners/playcount from LB popularity.
    Fallback: Deezer's chart for the closest of its ~28 broad genres (aliases above), when
    LB has nothing for the tag.
    Shape: [{name, artist, listeners, playcount, mbid, source}].
    """
    picks = await lb.tag_radio(tag, count=max(limit * 2, 20))
    if picks:
        mbids = [p["recording_mbid"] for p in picks]
        meta = await lb.recording_metadata(mbids)
        pop = await lb.recording_popularity(list(meta)) if meta else {}
        out = []
        for m in mbids:
            md = meta.get(m)
            if not md or not md["artist"]:
                continue
            p = pop.get(m, {})
            out.append({"name": md["name"], "artist": md["artist"], "listeners": p.get("user_count", 0),
                        "playcount": p.get("listen_count", 0), "mbid": m, "album": md["release_name"],
                        "duration_ms": md["length_ms"], "url": "", "source": "listenbrainz"})
        out = _dedupe(out)
        if out:
            return out[:limit]
    want = _fold(_deezer_genre_name(tag))
    genre = next((g for g in await deezer.genres() if _fold(g["name"]) == want and g["id"]), None)
    if genre is None:
        return []
    return _dedupe([_from_deezer(t) for t in await deezer.chart_tracks(limit=limit, genre_id=genre["id"])])[:limit]


# --- info ---------------------------------------------------------------------------------

async def track_info(artist: str, title: str, light: bool = False) -> dict | None:
    """Sources: Deezer track (duration, album, image, ISRC, rank) + the canonical
    ListenBrainz/MusicBrainz recording (mbid, LB listen/user counts) + MusicBrainz genres/tags
    for the recording, falling back to the artist's when the recording has none.
    light=True: Deezer only (one search + one track call), for duration/album lookups;
    falls back to a MusicBrainz recording search when Deezer has no match.
    Shape: {name, artist, album, duration_ms, listeners, playcount, tags, url, mbid, image,
    isrc, deezer_id, rank}; None when no source knows the track.
    """
    dz = await deezer.track_lookup(artist, title)
    info = {
        "name": dz["name"] if dz else title, "artist": dz["artist"] if dz else artist,
        "album": dz["album"] if dz else "", "duration_ms": dz["duration_ms"] if dz else 0,
        "listeners": 0, "playcount": 0, "tags": [], "url": dz["url"] if dz else "",
        "mbid": "", "image": dz["cover_url"] if dz else "", "isrc": dz["isrc"] if dz else "",
        "deezer_id": dz["deezer_id"] if dz else None, "rank": dz["rank"] if dz else 0,
    }
    if light:
        if dz:
            return info
        recs = await mb.search_recording(artist, title, limit=5)
        if not recs:
            return None
        r = recs[0]
        info.update(name=r["title"], mbid=r["mbid"], duration_ms=r["length_ms"],
                    album=(r["releases"] or [{}])[0].get("title", ""))
        return info

    seed = await canonical_recording(artist, title, isrc=dz["isrc"] if dz else "")
    if not dz and not seed:
        return None
    if seed:
        info["mbid"] = seed["recording_mbid"]
        info["album"] = info["album"] or seed.get("release_name", "")
        info["duration_ms"] = info["duration_ms"] or seed.get("length_ms", 0)
        p = {"user_count": seed.get("user_count", 0), "listen_count": seed.get("listen_count", 0)}
        if not p["listen_count"]:
            p = (await lb.recording_popularity([seed["recording_mbid"]])).get(seed["recording_mbid"]) or p
        info["listeners"] = p["user_count"]
        info["playcount"] = p["listen_count"]
        rec = await mb.recording_lookup(seed["recording_mbid"])
        tags = (rec["genres"] or rec["tags"]) if rec else []
        if not tags and seed.get("artist_mbid"):
            a = await mb.artist_lookup(seed["artist_mbid"])
            tags = (a["genres"] or a["tags"]) if a else []
        info["tags"] = tags or list(seed.get("tags") or [])
    return info


async def artist_info(artist: str, mbid: str = "") -> dict | None:
    """Sources: MusicBrainz (mbid, genres/tags, Wikidata/Wikipedia links) + Deezer (picture,
    fan count as `listeners`) + Wikipedia (`bio`). None when neither MusicBrainz nor Deezer
    knows the artist. `mbid` (when the library already has it) skips the name search.

    `bio` is the English Wikipedia summary reached through the MusicBrainz artist's own
    Wikidata/Wikipedia url relation (never a search by name), trimmed at a sentence end to
    wikipedia.BIO_MAX_CHARS; `bio_url` is the article and `bio_source` "Wikipedia" (CC BY-SA:
    keep the link with the text). All three are None/"" when there is no article.
    Shape: {name, mbid, url, listeners, playcount, tags, bio, bio_url, bio_source, similar,
    image, image_url, wikidata_url, wikipedia_url}.
    """
    a = await mb.artist_lookup(mbid) if mbid else None
    if not a:
        found = await mb.search_artist(artist)
        a = await mb.artist_lookup(found["mbid"]) if found else None
    dz = await deezer.search_artist_full(artist)
    if dz and not same_artist(dz["name"], artist):
        dz = None
    if not a and not dz:
        return None
    image = dz["picture_url"] if dz else ""
    wiki = None
    if a and (a.get("wikidata_url") or a.get("wikipedia_url")):
        try:
            wiki = await wikipedia.artist_summary(a.get("wikidata_url", ""), a.get("wikipedia_url", ""))
        except Exception as e:  # never lose the rest of the artist info over the bio
            log.warning("wikipedia: artist summary failed for %s: %s", artist, e)
    return {
        "name": (a or {}).get("name") or (dz or {}).get("name") or artist,
        "mbid": (a or {}).get("mbid", ""),
        "url": (dz or {}).get("url", ""),
        "listeners": (dz or {}).get("nb_fan", 0),
        "playcount": 0,
        "tags": ((a or {}).get("genres") or (a or {}).get("tags") or []),
        "bio": wikipedia.trim(wiki["extract"]) if wiki else None,
        "bio_url": wiki["url"] if wiki else "",
        "bio_source": "Wikipedia" if wiki else "",
        "similar": [],
        "image": image,
        "image_url": image,
        "wikidata_url": (a or {}).get("wikidata_url", ""),
        "wikipedia_url": (a or {}).get("wikipedia_url", ""),
    }
