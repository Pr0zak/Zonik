"""AI Music Assistant — taste profile builder, candidate sourcer, and scoring engine."""
from __future__ import annotations

import asyncio
import json
import logging
import os
import tempfile
import time
import uuid
from datetime import datetime, timedelta
from urllib.parse import quote_plus

import httpx
import numpy as np
from sqlalchemy import select, func, delete
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.orm import selectinload

from backend.config import get_settings
from backend.models.track import Track
from backend.models.artist import Artist
from backend.models.favorite import Favorite
from backend.models.analysis import TrackAnalysis
from backend.models.embedding import TrackEmbedding
from backend.models.blacklist import DownloadBlacklist
from backend.models.recommendation import Recommendation
from backend.models.taste_profile import TasteProfile
from backend.models.preview_embedding import PreviewEmbedding
from backend.services.library_match import norm_artist, batch_library_match, key_artist, key_title
from backend.services.download_attempts import keys_in_backoff, attempt_key
from backend.models.user_track_stats import UserTrackStats
from backend.services.user_scope import resolve_user_id, is_owner

log = logging.getLogger(__name__)


# ---------------------------------------------------------------------------
# 1. Taste Profile Builder
# ---------------------------------------------------------------------------

# A non-owner's genre histogram comes from their own played/favorited tracks once they
# have at least this many with a genre; before that the library's stands in.
PERSONAL_GENRE_MIN_TRACKS = 20

async def build_taste_profile(db: AsyncSession, user_id: str | None = None) -> dict:
    """Build one user's taste profile (their plays and favorites) and store it as
    TasteProfile(id=user_id). user_id None = the owner (single-user callers).

    The genre histogram is library-wide for the owner (the library is their collection,
    unchanged from before multi-user); for anyone else it comes from the tracks they
    played or favorited, falling back to the library until there are enough of those.
    The Last.fm history in zonik.toml is the owner's account, so only the owner's profile
    blends it in."""
    user_id = await resolve_user_id(db, user_id)
    owner = await is_owner(db, user_id) or user_id is None
    uts = UserTrackStats
    played = (uts.user_id == user_id, uts.play_count > 0)

    # === Profile queries (sequential — AsyncSession is single-threaded) ===
    async def _genre_histogram():
        q = (
            select(Track.genre, func.count(Track.id).label("cnt"))
            .where(Track.genre.isnot(None), Track.genre != "")
            .group_by(Track.genre)
            .order_by(func.count(Track.id).desc())
            .limit(20)
        )
        if not owner:
            mine = (
                select(uts.track_id).where(*played)
                .union(select(Favorite.track_id).where(
                    Favorite.user_id == user_id, Favorite.track_id.isnot(None)))
            )
            rows = (await db.execute(q.where(Track.id.in_(mine)))).all()
            if sum(c for _g, c in rows) >= PERSONAL_GENRE_MIN_TRACKS:
                return rows
        return (await db.execute(q)).all()

    async def _top_artists():
        r = await db.execute(
            select(Artist.name, func.sum(uts.play_count).label("plays"))
            .join(Track, Track.artist_id == Artist.id)
            .join(uts, uts.track_id == Track.id)
            .where(*played)
            .group_by(Artist.id)
            .order_by(func.sum(uts.play_count).desc())
            .limit(20)
        )
        return [{"name": name, "plays": int(plays or 0)} for name, plays in r.all()]

    async def _fav_artists():
        r1 = await db.execute(
            select(Artist.name).join(Favorite, Favorite.artist_id == Artist.id)
            .where(Favorite.user_id == user_id).distinct()
        )
        r2 = await db.execute(
            select(Artist.name).join(Track, Track.artist_id == Artist.id)
            .join(Favorite, Favorite.track_id == Track.id)
            .where(Favorite.user_id == user_id).distinct()
        )
        return list(set([r[0] for r in r1.all()] + [r[0] for r in r2.all()]))

    async def _analysis_stats():
        r = await db.execute(
            select(
                func.avg(TrackAnalysis.bpm),
                func.avg(TrackAnalysis.energy),
                func.avg(TrackAnalysis.danceability),
                func.count(TrackAnalysis.track_id),
            )
            .join(uts, uts.track_id == TrackAnalysis.track_id)
            .where(*played)
        )
        return r.one()

    async def _fav_and_top_ids():
        r1 = await db.execute(
            select(Favorite.track_id).where(Favorite.user_id == user_id, Favorite.track_id.isnot(None))
        )
        r2 = await db.execute(
            select(uts.track_id).where(*played)
            .order_by(uts.play_count.desc()).limit(50)
        )
        fav = [r[0] for r in r1.all()]
        top = [r[0] for r in r2.all()]
        return fav, top

    async def _blacklisted():
        r = await db.execute(
            select(DownloadBlacklist.artist).where(DownloadBlacklist.track.is_(None)).distinct()
        )
        return [r[0] for r in r.all()]

    async def _counts():
        t = (await db.execute(select(func.count(Track.id)))).scalar() or 0
        f = (await db.execute(
            select(func.count(Favorite.id)).where(Favorite.user_id == user_id)
        )).scalar() or 0
        return t, f

    # Run queries sequentially — AsyncSession doesn't support concurrent ops
    genre_rows = await _genre_histogram()
    top_artists = await _top_artists()
    all_fav_artists = await _fav_artists()
    analysis_row = await _analysis_stats()
    fav_top_ids = await _fav_and_top_ids()
    blacklisted_artists = await _blacklisted()
    counts = await _counts()

    total_genre_tracks = sum(r[1] for r in genre_rows)
    genre_distribution = {
        g: round(c / total_genre_tracks, 3) if total_genre_tracks else 0
        for g, c in genre_rows
    }

    avg_bpm, avg_energy, avg_dance, analyzed_count = analysis_row
    fav_track_ids, top_played_ids = fav_top_ids
    track_count, fav_count = counts

    # BPM std dev (depends on avg_bpm from above)
    bpm_std = None
    if avg_bpm:
        std_result = await db.execute(
            select(func.avg((TrackAnalysis.bpm - avg_bpm) * (TrackAnalysis.bpm - avg_bpm)))
            .join(uts, uts.track_id == TrackAnalysis.track_id)
            .where(*played, TrackAnalysis.bpm.isnot(None))
        )
        variance = std_result.scalar()
        if variance and variance > 0:
            bpm_std = round(variance ** 0.5, 1)

    # CLAP centroid (average embedding of favorites + most-played)
    clap_centroid = None
    clap_count = 0
    centroid_ids = list(set(fav_track_ids + top_played_ids))
    if centroid_ids:
        emb_result = await db.execute(
            select(TrackEmbedding.embedding)
            .where(TrackEmbedding.track_id.in_(centroid_ids))
        )
        embeddings = []
        for (emb_bytes,) in emb_result.all():
            try:
                arr = np.frombuffer(emb_bytes, dtype=np.float32)
                if len(arr) == 512:
                    embeddings.append(arr)
            except Exception:
                pass
    clap_similar_threshold = None
    if centroid_ids:
        if len(embeddings) >= 3:
            centroid = np.mean(embeddings, axis=0)
            clap_centroid = centroid.tobytes()
            clap_count = len(embeddings)
            # Calibrate "sounds like what you play": CLAP cosines to a mean centroid
            # cluster high, so a fixed bar is either met by everything or by nothing.
            # Use the median similarity of the listener's own favourites/top tracks to
            # that centroid — a candidate at least as close as a typical favourite.
            cnorm = float(np.linalg.norm(centroid))
            if cnorm > 0:
                sims = []
                for arr in embeddings:
                    n = float(np.linalg.norm(arr))
                    if n > 0:
                        sims.append(float(np.dot(arr, centroid) / (n * cnorm)))
                if sims:
                    clap_similar_threshold = round(float(np.median(sims)), 3)

    # Last.fm user history (if authenticated)
    lastfm_top_artists = []
    lastfm_top_tracks = []
    settings = get_settings()
    from backend.services.lastfm import read_block_reason
    if owner and settings.lastfm.api_key and settings.lastfm.username and await read_block_reason():
        # Last.fm refuses reads: reuse the history stored with the previous profile rather than
        # overwriting it with nothing (it is not blended into top_artists a second time).
        prev = await db.get(TasteProfile, user_id or "default")
        if prev and prev.profile_data:
            try:
                prev_data = json.loads(prev.profile_data) if isinstance(prev.profile_data, str) else prev.profile_data
                lastfm_top_artists = prev_data.get("lastfm_top_artists") or []
                lastfm_top_tracks = prev_data.get("lastfm_top_tracks") or []
            except (ValueError, TypeError, AttributeError):
                pass
    elif owner and settings.lastfm.api_key and settings.lastfm.username:
        try:
            from backend.services.lastfm import get_user_top_artists, get_user_top_tracks
            lastfm_top_artists = await get_user_top_artists(settings.lastfm.username, period="6month", limit=50)
            lastfm_top_tracks = await get_user_top_tracks(settings.lastfm.username, period="6month", limit=100)
            log.info(f"Last.fm history: {len(lastfm_top_artists)} top artists, {len(lastfm_top_tracks)} top tracks")

            # Merge Last.fm top artists into local top_artists (blend play counts)
            local_artist_names = {a["name"].lower() for a in top_artists}
            for lfm_artist in lastfm_top_artists:
                name_lower = lfm_artist["name"].lower()
                found = False
                for local in top_artists:
                    if local["name"].lower() == name_lower:
                        local["plays"] = local["plays"] + lfm_artist["playcount"]
                        found = True
                        break
                if not found:
                    top_artists.append({"name": lfm_artist["name"], "plays": lfm_artist["playcount"]})
            # Re-sort by combined plays
            top_artists.sort(key=lambda a: a["plays"], reverse=True)
            top_artists = top_artists[:30]
        except Exception as e:
            log.warning(f"Failed to fetch Last.fm history: {e}")

    profile_data = {
        "genre_distribution": genre_distribution,
        "top_artists": top_artists,
        "favorite_artists": all_fav_artists,
        "blacklisted_artists": blacklisted_artists,
        "lastfm_top_artists": lastfm_top_artists[:20],
        "lastfm_top_tracks": lastfm_top_tracks[:50],
        "audio": {
            "avg_bpm": round(avg_bpm, 1) if avg_bpm else None,
            "bpm_std": bpm_std,
            "avg_energy": round(avg_energy, 3) if avg_energy else None,
            "avg_danceability": round(avg_dance, 3) if avg_dance else None,
            "clap_similar_threshold": clap_similar_threshold,
        },
    }

    # Save to DB
    existing = await db.get(TasteProfile, user_id or "default")
    if existing:
        existing.profile_data = json.dumps(profile_data)
        existing.clap_centroid = clap_centroid
        existing.track_count = track_count
        existing.favorite_count = fav_count
        existing.analyzed_count = int(analyzed_count or 0)
        existing.computed_at = datetime.utcnow()
    else:
        db.add(TasteProfile(
            id=user_id or "default",
            profile_data=json.dumps(profile_data),
            clap_centroid=clap_centroid,
            track_count=track_count,
            favorite_count=fav_count,
            analyzed_count=int(analyzed_count or 0),
            computed_at=datetime.utcnow(),
        ))
    await db.commit()

    return profile_data


# ---------------------------------------------------------------------------
# 2. Candidate Sourcing
# ---------------------------------------------------------------------------

def _normalize(text: str) -> str:
    """Normalize text for dedup comparison."""
    import re
    return re.sub(r'[^a-z0-9]', '', text.lower())


async def _get_library_keys(db: AsyncSession) -> set[str]:
    """Get normalized artist::title keys for all library tracks."""
    result = await db.execute(
        select(Artist.name, Track.title)
        .join(Track, Track.artist_id == Artist.id)
    )
    # Same normaliser as library_match so sourcing and the download paths agree on
    # what "already owned" means ("Song (Remastered)" == "Song", "A feat. B" == "A").
    return {f"{key_artist(a)}::{key_title(t)}" for a, t in result.all()}


async def _get_blacklisted(db: AsyncSession) -> tuple[set[str], set[str]]:
    """Get blacklisted artists and artist::track pairs."""
    result = await db.execute(select(DownloadBlacklist))
    bl_artists = set()
    bl_tracks = set()
    for bl in result.scalars().all():
        if bl.track:
            bl_tracks.add(f"{_normalize(bl.artist)}::{_normalize(bl.track)}")
        else:
            bl_artists.add(_normalize(bl.artist))
    return bl_artists, bl_tracks


async def _fetch_itunes_metadata(artist: str, track: str) -> dict:
    """Fetch cover art and preview URL from iTunes Search API."""
    try:
        query = quote_plus(f"{artist} {track}")
        url = f"https://itunes.apple.com/search?term={query}&media=music&entity=song&limit=1"
        async with httpx.AsyncClient(timeout=10) as client:
            resp = await client.get(url)
            if resp.status_code != 200:
                return {}
            data = resp.json()
            results = data.get("results", [])
            if not results:
                return {}
            r = results[0]
            # Upgrade to 300x300 artwork
            art_url = r.get("artworkUrl100", "")
            if art_url:
                art_url = art_url.replace("100x100", "300x300")
            return {
                "image_url": art_url or None,
                "preview_url": r.get("previewUrl") or None,
            }
    except Exception as e:
        log.debug(f"iTunes metadata error for {artist} - {track}: {e}")
        return {}


async def _batch_fetch_itunes(candidates: list[dict], max_concurrent: int = 5) -> None:
    """Batch-fetch iTunes metadata for candidates (in-place update)."""
    sem = asyncio.Semaphore(max_concurrent)

    async def fetch_one(c):
        async with sem:
            meta = await _fetch_itunes_metadata(c["artist"], c["track"])
            if meta:
                c["image_url"] = meta.get("image_url")
                c["preview_url"] = meta.get("preview_url")
            # Rate limit: ~200ms between requests
            await asyncio.sleep(0.2)

    tasks = [fetch_one(c) for c in candidates]
    await asyncio.gather(*tasks, return_exceptions=True)
    fetched = sum(1 for c in candidates if c.get("image_url"))
    log.info(f"iTunes metadata: {fetched}/{len(candidates)} with cover art")


# Tags found by _fetch_candidate_tags, by normalized (artist, title) and by artist, kept for
# the life of the process so the next refresh only looks up new candidates.
_TAG_CACHE_TTL_S = 7 * 86400
_TAG_CACHE_MAX = 5000
_track_tag_cache: dict[tuple[str, str], tuple[float, list[str]]] = {}
_artist_tag_cache: dict[str, tuple[float, list[str]]] = {}
# Full music_data.track_info lookups per call. Each costs a few MusicBrainz/ListenBrainz
# requests paced at ~1/s (so ~3-5 s uncached); the rest get their artist's tags when another
# of the artist's tracks was looked up, or stay untagged (genre_match then falls back to
# source_detail).
TAG_LOOKUPS_PER_CALL = 40


def _tag_cache_get(cache: dict, key) -> list[str] | None:
    hit = cache.get(key)
    if hit is None:
        return None
    if time.monotonic() - hit[0] > _TAG_CACHE_TTL_S:
        cache.pop(key, None)
        return None
    return hit[1]


def _tag_cache_put(cache: dict, key, tags: list[str]) -> None:
    if len(cache) >= _TAG_CACHE_MAX:
        cache.pop(next(iter(cache)))
    cache[key] = (time.monotonic(), tags)


async def _fetch_candidate_tags(candidates: list[dict], max_lookups: int | None = None) -> None:
    """Fill `tags` (top 5) on candidates that have none, in place, from
    music_data.track_info (MusicBrainz recording genres/tags, falling back to the artist's).

    Order matters: candidates are looked up first to last, at most `max_lookups`
    (default TAG_LOOKUPS_PER_CALL) uncached lookups per call. Results are cached per track
    and per artist for a week; a candidate past the cap gets its artist's cached tags."""
    from backend.services.music_data import track_info

    budget = TAG_LOOKUPS_PER_CALL if max_lookups is None else max_lookups
    deferred = []
    for c in candidates:
        if c.get("tags"):
            continue
        tk = (key_artist(c["artist"]), key_title(c["track"]))
        cached = _tag_cache_get(_track_tag_cache, tk)
        if cached is not None:
            if cached:
                c["tags"] = cached
            continue
        if budget <= 0:
            deferred.append(c)
            continue
        budget -= 1
        try:
            info = await track_info(c["artist"], c["track"])
        except Exception as e:
            log.debug(f"Tag fetch error for {c['artist']} - {c['track']}: {e}")
            continue
        tags = list((info or {}).get("tags") or [])[:5]
        _tag_cache_put(_track_tag_cache, tk, tags)
        if tags:
            c["tags"] = tags
            _tag_cache_put(_artist_tag_cache, tk[0], tags)
    for c in deferred:
        tags = _tag_cache_get(_artist_tag_cache, key_artist(c["artist"]))
        if tags:
            c["tags"] = tags


async def source_candidates(db: AsyncSession, profile: dict, user_id: str | None = None) -> list[dict]:
    """Source recommendation candidates for one user (None = the owner) from
    backend/services/music_data (ListenBrainz, MusicBrainz, Deezer, Apple Music): their
    favorites and rejections steer it; library, blacklist and backoff are global.

    Candidate keys keep their historical names: `lastfm_match` is the similarity (0..1) from
    music_data (`match_source` says which service), `lastfm_listeners` is the popularity
    number, Deezer's rank (0..~1,000,000) or ListenBrainz's user count (far smaller), which
    score_candidate divides by 1,000,000."""
    from backend.services import music_data

    library_keys = await _get_library_keys(db)
    bl_artists, bl_tracks = await _get_blacklisted(db)
    # Tracks whose automatic download failed recently shouldn't take up a top-100 slot.
    backoff_keys = await keys_in_backoff(db)

    user_id = await resolve_user_id(db, user_id)

    # Recently rejected recommendations (last 7 days)
    week_ago = datetime.utcnow() - timedelta(days=7)
    rejected_result = await db.execute(
        select(Recommendation.artist, Recommendation.track)
        .where(Recommendation.feedback == "thumbs_down", Recommendation.created_at > week_ago,
               _rec_owned_by(user_id))
    )
    rejected_keys = {
        f"{key_artist(a)}::{key_title(t)}" for a, t in rejected_result.all()
    }

    candidates: dict[str, dict] = {}  # key -> candidate

    def add_candidate(artist: str, track: str, source: str, source_detail: str = "",
                      listeners: int = 0, match: float = 0.0, match_source: str = ""):
        if not artist or not track:
            return
        key = f"{key_artist(artist)}::{key_title(track)}"
        if key in library_keys:
            return
        if attempt_key(artist, track) in backoff_keys:
            return
        if _normalize(artist) in bl_artists:
            return
        if key in bl_tracks:
            return
        if key in rejected_keys:
            return
        if key in candidates:
            # Keep highest match score
            if match > (candidates[key].get("lastfm_match") or 0):
                candidates[key]["lastfm_match"] = match
                candidates[key]["match_source"] = match_source
            return
        candidates[key] = {
            "artist": artist,
            "track": track,
            "source": source,
            "source_detail": source_detail,
            "lastfm_listeners": listeners,
            "lastfm_match": match,
            "match_source": match_source,
        }

    # Strategy 1: Similar tracks from favorites (top 20 favorites, 10 similar each)
    fav_result = await db.execute(
        select(Track.title, Artist.name)
        .join(Artist, Track.artist_id == Artist.id)
        .join(Favorite, Favorite.track_id == Track.id)
        .outerjoin(UserTrackStats, (UserTrackStats.track_id == Track.id) & (UserTrackStats.user_id == user_id))
        .where(Favorite.user_id == user_id)
        .order_by(func.coalesce(UserTrackStats.play_count, 0).desc())
        .limit(20)
    )
    fav_tracks = fav_result.all()
    for title, artist_name in fav_tracks:
        try:
            similar = await music_data.similar_tracks(artist_name, title, limit=10)
            for s in similar:
                add_candidate(
                    s["artist"], s["name"], "similar_track",
                    f"Similar to {artist_name} — {title}",
                    match=s.get("match", 0), match_source=s.get("source", ""),
                )
        except Exception as e:
            log.debug(f"Similar tracks error for {artist_name} - {title}: {e}")

    # Strategy 2: Similar artists' top tracks
    fav_artists = profile.get("favorite_artists", [])[:10]
    for artist_name in fav_artists:
        try:
            similar = await music_data.similar_artists(artist_name, limit=5)
            for sa in similar[:3]:
                top = await music_data.artist_top_tracks(sa["name"], limit=5)
                for t in top:
                    add_candidate(
                        t["artist"], t["name"], "similar_artist",
                        f"Top track by {sa['name']} (similar to {artist_name})",
                        listeners=t.get("listeners", 0),
                        match=sa.get("match", 0),
                        match_source="+".join(sa.get("sources") or []),
                    )
        except Exception as e:
            log.debug(f"Similar artists error for {artist_name}: {e}")

    # Strategy 3: Tag-based discovery (top 5 genres)
    top_genres = list(profile.get("genre_distribution", {}).keys())[:5]
    for genre in top_genres:
        try:
            for t in await music_data.genre_tracks(genre, limit=20):
                add_candidate(
                    t.get("artist", ""),
                    t.get("name", ""),
                    "tag",
                    f"Top {genre} track",
                    listeners=int(t.get("listeners") or 0),
                )
        except Exception as e:
            log.debug(f"Tag discovery error for {genre}: {e}")

    # Strategy 4: Trending overlap (chart filtered by matching genres)
    try:
        chart = await music_data.chart_tracks(limit=50)
        for t in chart:
            add_candidate(
                t["artist"], t["name"], "trending",
                "Trending in the charts",
                listeners=t.get("listeners", 0),
            )
    except Exception as e:
        log.debug(f"Chart error: {e}")

    log.info(f"Sourced {len(candidates)} candidates")
    return list(candidates.values())


# ---------------------------------------------------------------------------
# 3. Scoring Engine
# ---------------------------------------------------------------------------

SOURCING_EMPTY_MESSAGE = ("No candidates from the music data sources (ListenBrainz, MusicBrainz, "
                          "Deezer, Apple Music): they did not answer or knew none of the seeds")


def weighted_score(cfg, artist_affinity: float, genre_match: float, lastfm_similar: float,
                   popularity: float, novelty: float, clap_similarity: float | None = None) -> float:
    """Weighted sum of the signals present, with their weights renormalised to sum to 1.

    clap_similarity is the CLAP cosine of the candidate's iTunes preview to the taste centroid;
    when it is None (no preview, or CLAP unavailable) the term and its weight are left out
    entirely rather than counted as 0. audio_match never contributes (w_audio_match stays in
    the config for compatibility but is ignored). Negative similarities count as 0."""
    weights = [cfg.w_artist_affinity, cfg.w_genre_match, cfg.w_lastfm_similar,
               cfg.w_popularity, cfg.w_novelty]
    values = [artist_affinity, genre_match, lastfm_similar, popularity, novelty]
    if clap_similarity is not None:
        weights.append(cfg.w_clap_similarity)
        values.append(min(1.0, max(0.0, clap_similarity)))
    total = sum(weights) or 1.0
    return sum(w * v for w, v in zip(weights, values)) / total


def score_candidate(candidate: dict, profile: dict, clap_centroid: bytes | None = None) -> tuple[float, dict]:
    """Score a candidate track against the taste profile. Returns (score, breakdown)."""
    settings = get_settings()
    cfg = settings.assistant

    breakdown = {}

    # Artist affinity
    artist_norm = _normalize(candidate["artist"])
    fav_artists_norm = [_normalize(a) for a in profile.get("favorite_artists", [])]
    top_artists_norm = {_normalize(a["name"]): a["plays"] for a in profile.get("top_artists", [])}

    if artist_norm in fav_artists_norm:
        artist_affinity = 1.0
    elif artist_norm in top_artists_norm:
        max_plays = max(top_artists_norm.values()) if top_artists_norm else 1
        artist_affinity = 0.3 + 0.6 * (top_artists_norm[artist_norm] / max(max_plays, 1))
    else:
        artist_affinity = 0.0
    breakdown["artist_affinity"] = round(artist_affinity, 3)

    # Genre match — use MusicBrainz tags (music_data.track_info) when available, fall back to source_detail
    genre_dist = profile.get("genre_distribution", {})
    genre_dist_lower = {g.lower(): pct for g, pct in genre_dist.items()}
    genre_match = 0.0
    candidate_tags = [t.lower() for t in candidate.get("tags", [])]
    if candidate_tags:
        # Real tag comparison: weighted overlap with user's genre distribution
        overlap = sum(genre_dist_lower.get(tag, 0) for tag in candidate_tags)
        genre_match = min(1.0, overlap * 2.5)  # Normalize: 40% distribution match → 1.0
    else:
        # Fallback: pattern match against source_detail
        source_detail = (candidate.get("source_detail") or "").lower()
        for genre, pct in genre_dist.items():
            if genre.lower() in source_detail:
                genre_match = min(1.0, pct * 3)
                break
    if candidate["source"] == "tag" and genre_match < 0.3:
        # Tag-based candidates inherently match their genre
        source_detail = (candidate.get("source_detail") or "").lower()
        for genre_key, pct in genre_dist_lower.items():
            if genre_key in source_detail:
                genre_match = max(genre_match, min(1.0, pct * 4))
                break
    breakdown["genre_match"] = round(genre_match, 3)

    # Similarity score from music_data (ListenBrainz / Deezer); key name kept for the API and UI
    lastfm_similar = candidate.get("lastfm_match") or 0.0
    breakdown["lastfm_similar"] = round(lastfm_similar, 3)

    # audio_match is NOT scored: it was a constant 0.5 (we have no audio for a candidate
    # before download). clap_similarity is not known yet either; refresh_recommendations
    # fills it in from the candidate's iTunes preview (score_previews_with_clap) and rescores
    # with apply_clap_similarity. Until then both stay in the breakdown as 0 for API/UI
    # compatibility and neither weight counts (see weighted_score).
    breakdown["audio_match"] = 0.0
    breakdown["clap_similarity"] = 0.0

    # Popularity. Deezer's rank runs to ~1,000,000, so the scale fits Deezer items; ListenBrainz
    # user counts (genre picks, LB-only artist tops) are 10-50x smaller and score low here.
    listeners = candidate.get("lastfm_listeners") or 0
    popularity = min(1.0, listeners / 1_000_000)
    breakdown["popularity"] = round(popularity, 3)

    # Novelty bonus
    if artist_norm not in fav_artists_norm and artist_norm not in top_artists_norm:
        novelty = 1.0  # Completely new artist
    elif artist_affinity < 0.5:
        novelty = 0.5  # Known artist, new track
    else:
        novelty = 0.0  # Well-known
    breakdown["novelty"] = round(novelty, 3)

    # Weighted sum
    score = weighted_score(cfg, artist_affinity, genre_match, lastfm_similar, popularity, novelty)

    return round(min(1.0, max(0.0, score)), 3), breakdown


def _similar_label(match_source: str) -> str:
    """Explanation phrase for a strong similarity score, named after where it came from."""
    if "listenbrainz" in (match_source or ""):
        return "played by similar listeners on ListenBrainz"
    if "deezer" in (match_source or ""):
        return "closely related on Deezer"
    return "highly similar to your favorites"


def _generate_explanation(candidate: dict, breakdown: dict, clap_threshold: float | None = None) -> str:
    """Generate a human-readable explanation for the recommendation."""
    parts = []
    source = candidate.get("source", "")
    detail = candidate.get("source_detail", "")

    if source == "similar_track" and detail:
        parts.append(detail)
    elif source == "similar_artist" and detail:
        parts.append(detail)
    elif source == "tag" and detail:
        parts.append(detail)
    elif source == "trending":
        parts.append("Currently trending in the charts")

    # Highlight strongest signal (CLAP gets its own phrase below, so it doesn't compete)
    others = {k: v for k, v in breakdown.items() if k != "clap_similarity"}
    top_signal = max(others, key=others.get) if others else None
    signal_labels = {
        "artist_affinity": "matches your favorite artists",
        "genre_match": "fits your preferred genres",
        "lastfm_similar": _similar_label(candidate.get("match_source", "")),
        "novelty": "introduces a new artist",
        "popularity": "widely popular",
    }
    if top_signal and top_signal in signal_labels and others.get(top_signal, 0) > 0.3:
        parts.append(signal_labels[top_signal])
    if (breakdown.get("clap_similarity") or 0) >= (clap_threshold or CLAP_EXPLAIN_THRESHOLD):
        parts.append("sounds like what you play")

    return ". ".join(parts) if parts else "Recommended based on your listening profile"


# ---------------------------------------------------------------------------
# 3b. CLAP similarity on iTunes previews (before download)
# ---------------------------------------------------------------------------

CLAP_EXPLAIN_THRESHOLD = 0.6
PREVIEW_MAX_BYTES = 3 * 1024 * 1024
PREVIEW_TIMEOUT_S = 10.0
PREVIEW_CONCURRENCY = 4
PREVIEW_CACHE_DAYS = 90
# Wall-clock cap per preview download (httpx's timeout is per phase, so a server trickling
# bytes could otherwise hold a download slot indefinitely).
PREVIEW_TOTAL_TIMEOUT_S = 15.0
PREVIEW_TMP_PREFIX = "zonik-preview-"
# Temp previews older than this are leftovers of a killed refresh and are removed.
PREVIEW_STALE_S = 3600


def _as_vector(v: bytes | np.ndarray) -> np.ndarray:
    if isinstance(v, (bytes, bytearray, memoryview)):
        return np.frombuffer(v, dtype=np.float32)
    return np.asarray(v, dtype=np.float32)


def clap_cosine(a: bytes | np.ndarray, b: bytes | np.ndarray) -> float | None:
    """Cosine similarity of two 512-dim CLAP vectors (float32 bytes or arrays). Computes the
    full cosine because the taste centroid is a mean of unit vectors, not itself unit length.
    None when either vector is malformed or zero."""
    try:
        va, vb = _as_vector(a), _as_vector(b)
    except (ValueError, TypeError):
        return None
    if va.shape != (512,) or vb.shape != (512,):
        return None
    norm = float(np.linalg.norm(va) * np.linalg.norm(vb))
    if not norm or not np.isfinite(norm):
        return None
    return float(np.dot(va, vb) / norm)


def apply_clap_similarity(candidate: dict, similarity: float, cfg) -> None:
    """Record a preview CLAP similarity on a scored candidate and rescore it with the term.

    The base score is recomputed from the breakdown (with the clap weight renormalised in), then
    the feedback / engagement multipliers recorded in the breakdown are re-applied, mirroring
    refresh_recommendations' scoring loop. A Claude-assigned score is left alone: the term is
    recorded for the UI but Claude's ranking stands."""
    bd = candidate.setdefault("breakdown", {})
    bd["clap_similarity"] = round(similarity, 3)
    if "claude_score" in bd:
        return
    base = weighted_score(
        cfg,
        bd.get("artist_affinity", 0.0), bd.get("genre_match", 0.0), bd.get("lastfm_similar", 0.0),
        bd.get("popularity", 0.0), bd.get("novelty", 0.0),
        clap_similarity=similarity,
    )
    score = round(min(1.0, max(0.0, base)), 3)
    mult = bd.get("feedback_multiplier")
    if mult is None:
        mult = bd.get("engagement_artist_multiplier", 1.0)
    mult *= bd.get("engagement_source_multiplier", 1.0)
    if mult != 1.0:
        score = round(min(1.0, max(0.0, score * mult)), 3)
    candidate["score"] = score


async def _load_cached_preview_embeddings(db: AsyncSession, urls: list[str],
                                          model: str) -> dict[str, bytes]:
    if not urls:
        return {}
    rows = (await db.execute(
        select(PreviewEmbedding.preview_url, PreviewEmbedding.embedding)
        .where(PreviewEmbedding.model == model, PreviewEmbedding.preview_url.in_(urls))
    )).all()
    return {u: e for u, e in rows}


async def _store_preview_embeddings(db: AsyncSession, new: dict[str, bytes], model: str) -> None:
    """Insert new cache rows (ignoring any a concurrent refresh already wrote) and prune old ones."""
    from sqlalchemy.dialects.sqlite import insert as sqlite_insert

    now = datetime.utcnow()
    if new:
        await db.execute(
            sqlite_insert(PreviewEmbedding)
            .values([{"preview_url": u, "model": model, "embedding": e, "created_at": now}
                     for u, e in new.items()])
            .on_conflict_do_nothing(index_elements=["preview_url", "model"])
        )
    await db.execute(
        delete(PreviewEmbedding).where(PreviewEmbedding.created_at < now - timedelta(days=PREVIEW_CACHE_DAYS))
    )
    await db.commit()


def _remove_stale_preview_files(max_age_s: float = PREVIEW_STALE_S) -> int:
    """Delete temp previews left behind by a refresh that was killed mid-pass."""
    removed = 0
    cutoff = time.time() - max_age_s
    tmpdir = tempfile.gettempdir()
    try:
        names = [n for n in os.listdir(tmpdir) if n.startswith(PREVIEW_TMP_PREFIX)]
    except OSError:
        return 0
    for name in names:
        path = os.path.join(tmpdir, name)
        try:
            if os.path.getmtime(path) < cutoff:
                os.unlink(path)
                removed += 1
        except OSError:
            pass
    if removed:
        log.info(f"Preview CLAP: removed {removed} stale temp preview(s)")
    return removed


async def _download_preview(client: httpx.AsyncClient, url: str) -> str | None:
    """Stream a preview clip to a temp file, giving up past PREVIEW_MAX_BYTES. Returns the path
    (the caller removes it) or None on any failure (the temp file is removed here then)."""
    fd, path = tempfile.mkstemp(prefix=PREVIEW_TMP_PREFIX, suffix=".m4a")
    ok = False
    try:
        with os.fdopen(fd, "wb") as f:
            async with client.stream("GET", url) as resp:
                if resp.status_code != 200:
                    return None
                if int(resp.headers.get("content-length") or 0) > PREVIEW_MAX_BYTES:
                    return None
                size = 0
                async for chunk in resp.aiter_bytes():
                    size += len(chunk)
                    if size > PREVIEW_MAX_BYTES:
                        return None
                    f.write(chunk)
        ok = size > 0
        return path if ok else None
    except Exception as e:
        log.debug(f"Preview download failed for {url}: {e}")
        return None
    finally:
        if not ok:
            try:
                os.unlink(path)
            except OSError:
                pass


async def _embed_preview_file(path: str) -> bytes | None:
    """Run the CLAP pipeline on a downloaded preview in a worker thread."""
    from backend.services.embeddings import generate_embedding_for_path

    return await asyncio.get_running_loop().run_in_executor(None, generate_embedding_for_path, path)


async def _embed_previews(urls: list[str]) -> dict[str, bytes]:
    """Download and embed each preview, at most PREVIEW_CONCURRENCY in flight. A slot is held
    from download through embedding to deletion, so no more than that many clips sit on disk;
    embedding itself runs one at a time (torch already uses every core). A failed or slow
    fetch, or a failed embed, just leaves that URL out of the result."""
    _remove_stale_preview_files()
    out: dict[str, bytes] = {}
    slots = asyncio.Semaphore(PREVIEW_CONCURRENCY)
    embed_lock = asyncio.Lock()

    async with httpx.AsyncClient(timeout=PREVIEW_TIMEOUT_S, follow_redirects=True) as client:
        async def one(url: str) -> None:
            async with slots:
                try:
                    path = await asyncio.wait_for(_download_preview(client, url), PREVIEW_TOTAL_TIMEOUT_S)
                except asyncio.TimeoutError:
                    log.debug(f"Preview download timed out for {url}")
                    return
                if not path:
                    return
                try:
                    async with embed_lock:
                        emb = await _embed_preview_file(path)
                    if emb and len(emb) == 512 * 4:
                        out[url] = emb
                except Exception as e:
                    log.debug(f"Preview embed failed for {url}: {e}")
                finally:
                    try:
                        os.unlink(path)
                    except OSError:
                        pass

        await asyncio.gather(*(one(u) for u in urls), return_exceptions=True)
    return out


async def score_previews_with_clap(db: AsyncSession, candidates: list[dict],
                                   clap_centroid: bytes | None, allow_model_load: bool = True) -> dict:
    """Score the candidates' iTunes previews against the CLAP taste centroid, in place.

    Each candidate with a preview_url (the first clap_preview_limit of them) gets
    breakdown["clap_similarity"] and a score that includes the term. Embeddings come from the
    preview_embeddings cache (keyed by URL and CLAP model) or are computed now and cached.
    With allow_model_load=False (a manual refresh in the web process) only cached previews are
    scored and the misses are left to the nightly worker run. Skips the whole pass with a single
    log line when it is switched off, CLAP is disabled, there is no centroid, or the model can't
    be loaded. Returns counters for the refresh summary."""
    settings = get_settings()
    cfg = settings.assistant
    stats = {"scored": 0, "cached": 0, "embedded": 0, "failed": 0}

    if not cfg.clap_previews:
        log.info("Preview CLAP scoring skipped: assistant.clap_previews is off")
        return stats
    if not settings.analysis.enable_clap:
        log.info("Preview CLAP scoring skipped: analysis.enable_clap is off")
        return stats
    if not clap_centroid or clap_cosine(clap_centroid, clap_centroid) is None:
        log.info("Preview CLAP scoring skipped: no taste centroid (needs 3+ embedded favourite/top tracks)")
        return stats

    targets = [c for c in candidates if c.get("preview_url")][:max(0, cfg.clap_preview_limit)]
    urls = list(dict.fromkeys(c["preview_url"] for c in targets))
    if not urls:
        return stats

    from backend.services import embeddings as emb_mod

    model_name = emb_mod.clap_model_name()
    cached = await _load_cached_preview_embeddings(db, urls, model_name)
    # End the read transaction now: the embedding pass below can take minutes and must not
    # hold a SQLite snapshot open the whole time.
    await db.commit()
    missing = [u for u in urls if u not in cached]
    new: dict[str, bytes] = {}
    if missing and not allow_model_load:
        log.info(f"Preview CLAP: {len(missing)} uncached preview(s) left for the nightly worker refresh")
    elif missing:
        was_loaded = emb_mod.clap_model_loaded()
        available = await asyncio.get_running_loop().run_in_executor(None, emb_mod.clap_model_available)
        if not available:
            log.warning(f"Preview CLAP: model failed to load; using {len(cached)} cached previews only")
        else:
            try:
                new = await _embed_previews(missing)
            finally:
                # Don't leave the model resident when it was only loaded for this pass
                # (unload_clap_model keeps it if another embedding call is running).
                if not was_loaded:
                    # gc + malloc_trim, and possibly a wait on the model lock: off the loop.
                    await asyncio.get_running_loop().run_in_executor(None, emb_mod.unload_clap_model)
    try:
        await _store_preview_embeddings(db, new, model_name)
    except Exception as e:
        await db.rollback()
        log.warning(f"Preview CLAP: could not update the embedding cache: {e}")

    for c in targets:
        url = c["preview_url"]
        emb = cached.get(url) or new.get(url)
        sim = clap_cosine(emb, clap_centroid) if emb else None
        if sim is None:
            stats["failed"] += 1
            continue
        apply_clap_similarity(c, sim, cfg)
        stats["scored"] += 1
    stats["cached"] = len(cached)
    stats["embedded"] = len(new)
    log.info(
        f"Preview CLAP: scored {stats['scored']}/{len(targets)} candidates "
        f"({stats['cached']} cached, {stats['embedded']} newly embedded, {stats['failed']} without)"
    )
    return stats


# ---------------------------------------------------------------------------
# 4. Full Refresh Pipeline
# ---------------------------------------------------------------------------

def _rec_owned_by(user_id: str | None):
    """Recommendation filter for one user's rows. Pre-multi-user rows (user_id NULL, left
    only where the migration found no owner) count as everyone's."""
    if not user_id:
        return Recommendation.user_id.is_(None)
    return (Recommendation.user_id == user_id) | Recommendation.user_id.is_(None)


async def _get_feedback_multipliers(db: AsyncSession, user_id: str | None = None) -> dict[str, float]:
    """Build feedback multipliers from one user's historical thumbs up/down.

    Returns {normalized_artist: multiplier} where:
    - Artists with thumbs_up history get 1.2x
    - Artists with thumbs_down history get 0.5x
    """
    multipliers: dict[str, float] = {}

    # Liked recommendations boost the artist
    liked = await db.execute(
        select(Recommendation.artist)
        .where(Recommendation.feedback == "thumbs_up", _rec_owned_by(user_id))
    )
    for (artist,) in liked.all():
        multipliers[_normalize(artist)] = 1.2

    # Disliked recommendations suppress the artist
    disliked = await db.execute(
        select(Recommendation.artist)
        .where(Recommendation.feedback == "thumbs_down", _rec_owned_by(user_id))
    )
    for (artist,) in disliked.all():
        multipliers[_normalize(artist)] = 0.5

    return multipliers


# Engagement feedback: the library itself says which sources and artists earn plays.
SOURCE_MIN_SAMPLES = 10
ARTIST_MIN_SAMPLES = 2
STALE_UNPLAYED_DAYS = 30
FRESH_GRACE_DAYS = 14
STALE_UNPLAYED_MULT = 0.7


def engagement_multiplier(played: int, total: int, min_samples: int) -> float:
    """0.6 + 0.8 x played share (0.6 when nothing was played, 1.4 when all were);
    1.0 until there are `min_samples` downloads to judge by."""
    if total < min_samples or total <= 0:
        return 1.0
    return round(0.6 + 0.8 * (played / total), 3)


def compute_engagement(
    rows: list[tuple[str, str, bool, float]],
) -> tuple[dict[str, float], dict[str, float]]:
    """rows = (source, normalised artist, played, age_days) per downloaded recommendation
    that is in the library. Returns ({source: mult}, {artist: mult}).

    An artist with a single download (too few for the formula) that is at least
    STALE_UNPLAYED_DAYS old and was never played gets STALE_UNPLAYED_MULT: a soft negative
    for something we fetched a month ago and never listened to."""
    by_source: dict[str, list[bool]] = {}
    by_artist: dict[str, list[tuple[bool, float]]] = {}
    for source, artist, played, age_days in rows:
        # A download from the last couple of weeks that nobody has played yet is not
        # evidence of dislike - it just hasn't had time. Played rows count at any age.
        if not played and age_days < FRESH_GRACE_DAYS:
            continue
        by_source.setdefault(source, []).append(played)
        by_artist.setdefault(artist, []).append((played, age_days))

    source_mults: dict[str, float] = {}
    for source, plays in by_source.items():
        m = engagement_multiplier(sum(plays), len(plays), SOURCE_MIN_SAMPLES)
        if m != 1.0:
            source_mults[source] = m

    artist_mults: dict[str, float] = {}
    for artist, items in by_artist.items():
        m = engagement_multiplier(sum(1 for p, _ in items if p), len(items), ARTIST_MIN_SAMPLES)
        if m == 1.0 and len(items) < ARTIST_MIN_SAMPLES and all(
            not p and age >= STALE_UNPLAYED_DAYS for p, age in items
        ):
            m = STALE_UNPLAYED_MULT
        if m != 1.0:
            artist_mults[artist] = m
    return source_mults, artist_mults


async def _get_engagement_multipliers(db: AsyncSession, user_id: str | None = None,
                                      ) -> tuple[dict[str, float], dict[str, float]]:
    """(per-source, per-normalised-artist) multipliers from what happened to earlier
    auto-downloads: of the user's 'downloaded' recommendations that are now in the
    library, how many did that user play or favorite."""
    recs = (await db.execute(
        select(Recommendation.artist, Recommendation.track, Recommendation.source, Recommendation.created_at)
        .where(Recommendation.status == "downloaded", _rec_owned_by(user_id))
    )).all()
    if not recs:
        return {}, {}

    items = [{"artist": a, "name": t, "source": src or "", "created_at": c} for a, t, src, c in recs]
    await batch_library_match(db, items, name_key="name", artist_key="artist")
    track_ids = {i["track_id"] for i in items if i.get("track_id")}
    if not track_ids:
        return {}, {}

    plays = {
        tid: pc or 0
        for tid, pc in (await db.execute(
            select(UserTrackStats.track_id, UserTrackStats.play_count)
            .where(UserTrackStats.user_id == user_id)
        )).all()
        if tid in track_ids
    }
    fav_ids = {
        tid for (tid,) in (await db.execute(
            select(Favorite.track_id).where(Favorite.user_id == user_id, Favorite.track_id.isnot(None))
        )).all()
        if tid in track_ids
    }

    now = datetime.utcnow()
    rows = []
    for i in items:
        tid = i.get("track_id")
        if not tid:
            continue
        played = plays.get(tid, 0) > 0 or tid in fav_ids
        age = (now - i["created_at"]).total_seconds() / 86400 if i["created_at"] else 0.0
        rows.append((i["source"], norm_artist(i["artist"]), played, age))
    return compute_engagement(rows)


async def validate_downloaded_recommendations(db: AsyncSession, user_id: str | None = None) -> int:
    """Validate one user's downloaded recommendations against their CLAP taste centroid
    (user_id None = the owner).

    Compares each downloaded rec's track embedding to the centroid.
    Flags mismatches (cosine similarity < 0.3) by updating source_detail.
    Returns count of validated tracks.
    """
    # Load taste profile centroid
    user_id = await resolve_user_id(db, user_id)
    tp = await db.get(TasteProfile, user_id or "default")
    if not tp or not tp.clap_centroid:
        return 0

    centroid = np.frombuffer(tp.clap_centroid, dtype=np.float32)
    if len(centroid) != 512:
        return 0

    # Find downloaded recommendations that haven't been validated yet
    downloaded = (await db.execute(
        select(Recommendation)
        .where(
            Recommendation.status == "downloaded",
            Recommendation.feedback.is_(None),
            _rec_owned_by(user_id),
        )
    )).scalars().all()

    if not downloaded:
        return 0

    validated = 0
    for rec in downloaded:
        # Find the track in library by artist+title match
        track_result = await db.execute(
            select(Track.id)
            .join(Artist, Track.artist_id == Artist.id)
            .where(
                func.lower(Track.title) == func.lower(rec.track),
                func.lower(Artist.name) == func.lower(rec.artist),
            )
            .limit(1)
        )
        track_id = track_result.scalar_one_or_none()
        if not track_id:
            continue

        # Get embedding
        emb = await db.get(TrackEmbedding, track_id)
        if not emb:
            continue

        try:
            track_emb = np.frombuffer(emb.embedding, dtype=np.float32)
            if len(track_emb) != 512:
                continue

            # Cosine similarity
            dot = np.dot(centroid, track_emb)
            norm = np.linalg.norm(centroid) * np.linalg.norm(track_emb)
            similarity = float(dot / norm) if norm > 0 else 0

            # Update score breakdown with CLAP validation
            breakdown = json.loads(rec.score_breakdown) if rec.score_breakdown else {}
            breakdown["clap_similarity"] = round(similarity, 3)
            rec.score_breakdown = json.dumps(breakdown)

            if similarity < 0.3:
                rec.source_detail = (rec.source_detail or "") + f" [CLAP mismatch: {similarity:.0%}]"
                log.info(f"CLAP mismatch for {rec.artist} - {rec.track}: {similarity:.3f}")

            validated += 1
        except Exception as e:
            log.debug(f"CLAP validation error for {rec.artist} - {rec.track}: {e}")

    if validated:
        await db.commit()
        log.info(f"CLAP-validated {validated} downloaded recommendations")

    return validated


async def refresh_recommendations(
    db: AsyncSession,
    limit: int = 100,
    use_claude: bool = False,
    on_progress=None,
    user_id: str | None = None,
) -> dict:
    """Full recommendation refresh for one user (None = the owner): build their profile,
    source, score, and replace their pending recommendations. Other users' rows are
    untouched."""
    total_steps = 6 if use_claude else 5
    user_id = await resolve_user_id(db, user_id)

    if on_progress:
        await on_progress(0, total_steps, "Building taste profile...")

    # Step 1: Build taste profile
    profile = await build_taste_profile(db, user_id)

    # Validate any previously downloaded recommendations via CLAP
    clap_validated = await validate_downloaded_recommendations(db, user_id)

    if on_progress:
        await on_progress(1, total_steps, "Sourcing candidates (ListenBrainz, Deezer, Apple Music)...")

    # Step 2: Source candidates
    candidates = await source_candidates(db, profile, user_id)

    if on_progress:
        await on_progress(2, total_steps, f"Fetching tags for {len(candidates)} candidates...")

    # Step 2b: Fetch tags for top candidates (improves genre scoring). The best-matched
    # candidates go first; _fetch_candidate_tags caps the uncached lookups (MusicBrainz is
    # paced at 1/s) and caches the rest for the next refresh.
    tag_order = sorted(candidates, key=lambda c: -(c.get("lastfm_match") or 0))
    await _fetch_candidate_tags(tag_order[:200])

    if on_progress:
        await on_progress(3, total_steps, f"Scoring {len(candidates)} candidates...")

    # Step 3: Load CLAP centroid + feedback multipliers
    tp = await db.get(TasteProfile, user_id or "default")
    clap_centroid = tp.clap_centroid if tp else None
    feedback_mults = await _get_feedback_multipliers(db, user_id)
    source_eng, artist_eng = await _get_engagement_multipliers(db, user_id)

    # Step 4: Score and rank
    scored = []
    for c in candidates:
        score, breakdown = score_candidate(c, profile, clap_centroid)
        # Apply feedback multiplier
        artist_key = _normalize(c["artist"])
        # Explicit thumbs win over the engagement-derived artist multiplier; the per-source
        # multiplier is a separate dimension and always applies.
        mult = feedback_mults.get(artist_key)
        if mult is not None:
            breakdown["feedback_multiplier"] = mult
        else:
            mult = artist_eng.get(norm_artist(c["artist"]), 1.0)
            if mult != 1.0:
                breakdown["engagement_artist_multiplier"] = mult
        src_mult = source_eng.get(c["source"], 1.0)
        if src_mult != 1.0:
            breakdown["engagement_source_multiplier"] = src_mult
        total_mult = mult * src_mult
        if total_mult != 1.0:
            score = round(min(1.0, max(0.0, score * total_mult)), 3)
        scored.append({**c, "score": score, "breakdown": breakdown})

    # Sort by score descending, take top N
    scored.sort(key=lambda x: x["score"], reverse=True)
    top = scored[:limit]

    # Step 4b: Claude re-ranking (optional)
    claude_usage = None
    if use_claude:
        if on_progress:
            await on_progress(4, total_steps, "Getting AI suggestions from Claude...")
        try:
            from backend.services.claude_ai import rerank_with_claude
            claude_result = await rerank_with_claude(profile, top[:50])

            if "error" not in claude_result:
                claude_usage = claude_result.get("usage")
                # Merge Claude re-ranked scores and explanations
                ranked = claude_result.get("ranked", [])
                claude_map = {
                    f"{_normalize(r['artist'])}::{_normalize(r['track'])}": r
                    for r in ranked
                }
                for c in top:
                    key = f"{_normalize(c['artist'])}::{_normalize(c['track'])}"
                    if key in claude_map:
                        cr = claude_map[key]
                        c["score"] = cr.get("score", c["score"])
                        c["breakdown"]["claude_score"] = cr.get("score", 0)
                        if cr.get("explanation"):
                            c["source_detail"] = cr["explanation"]

                # Add Claude's additional suggestions
                additional = claude_result.get("additional", [])
                for a in additional:
                    if not a.get("artist") or not a.get("track"):
                        continue
                    top.append({
                        "artist": a["artist"],
                        "track": a["track"],
                        "source": "claude",
                        "source_detail": a.get("explanation", "AI suggestion"),
                        "score": a.get("score", 0.7),
                        "breakdown": {"claude_score": a.get("score", 0.7)},
                        "lastfm_listeners": None,
                        "lastfm_match": None,
                    })

                # Re-sort after Claude adjustments
                top.sort(key=lambda x: x["score"], reverse=True)
                top = top[:limit]
                log.info(f"Claude re-ranked {len(ranked)} candidates, added {len(additional)} suggestions")
            else:
                log.warning(f"Claude re-ranking failed: {claude_result['error']}")
        except Exception as e:
            log.error(f"Claude integration error: {e}")

    # Fetch iTunes metadata (cover art + preview URL) for top candidates
    step = 5 if use_claude else 4
    if on_progress:
        await on_progress(step, total_steps, f"Fetching artwork for {len(top)} recommendations...")
    await _batch_fetch_itunes(top)

    # CLAP similarity on the 30 s previews: adds the clap term to each candidate's score.
    if on_progress:
        await on_progress(step, total_steps, "Comparing previews to your taste...")
    # Only the worker embeds new previews. A manual refresh (or "Run now") runs in the web
    # process and scores cached previews only, so zonik-web never loads the ~1 GB CLAP model
    # or spends minutes of CPU on inference. The worker marks itself at startup; inferring
    # the process from the Soulseek client was wrong whenever the client was down.
    from backend import process as _process
    preview_stats = await score_previews_with_clap(
        db, top, clap_centroid, allow_model_load=_process.IS_WORKER,
    )
    if preview_stats["scored"]:
        top.sort(key=lambda x: x["score"], reverse=True)

    if on_progress:
        await on_progress(step, total_steps, "Saving recommendations...")

    # When sourcing comes back empty or badly short (sources down or rate limiting), keep the
    # current recommendations instead of replacing them with an almost empty list.
    existing_pending = (await db.execute(
        select(func.count()).select_from(Recommendation).where(
            Recommendation.status == "pending", _rec_owned_by(user_id))
    )).scalar() or 0
    if existing_pending and (not top or len(top) * 2 < existing_pending):
        reason = (SOURCING_EMPTY_MESSAGE if not candidates else
                  f"Only {len(top)} recommendations from the music data sources against "
                  f"{existing_pending} current ones; kept the current list")
        log.warning("Recommendation refresh kept %d existing recommendations: %s", existing_pending, reason)
        if on_progress:
            await on_progress(total_steps, total_steps, "Kept the current recommendations")
        return {
            "candidates_sourced": len(candidates),
            "recommendations_saved": 0,
            "kept_existing": existing_pending,
            "reason": reason,
        }
    if not candidates:
        log.warning("Recommendation refresh: %s", SOURCING_EMPTY_MESSAGE)

    # Step 5: Expire old pending recommendations
    await db.execute(
        delete(Recommendation).where(
            Recommendation.status == "pending",
            Recommendation.created_at < datetime.utcnow() - timedelta(days=7),
            _rec_owned_by(user_id),
        )
    )

    # Step 6: Clear this user's existing pending (keep accepted/downloaded/rejected for history)
    await db.execute(
        delete(Recommendation).where(Recommendation.status == "pending", _rec_owned_by(user_id))
    )

    # Step 7: Insert new recommendations
    now = datetime.utcnow()
    expires = now + timedelta(days=7)
    for c in top:
        rec = Recommendation(
            id=str(uuid.uuid4()),
            user_id=user_id,
            artist=c["artist"],
            track=c["track"],
            source=c["source"],
            source_detail=c.get("source_detail"),
            score=c["score"],
            score_breakdown=json.dumps(c["breakdown"]),
            status="pending",
            explanation=_generate_explanation(
                c, c["breakdown"], clap_threshold=(profile.get("audio") or {}).get("clap_similar_threshold"),
            ),
            lastfm_listeners=c.get("lastfm_listeners"),
            lastfm_match=c.get("lastfm_match"),
            image_url=c.get("image_url"),
            preview_url=c.get("preview_url"),
            created_at=now,
            expires_at=expires,
        )
        db.add(rec)

    await db.commit()

    if on_progress:
        await on_progress(total_steps, total_steps, "Done")

    result = {
        "candidates_sourced": len(candidates),
        "recommendations_saved": len(top),
        **({"reason": SOURCING_EMPTY_MESSAGE} if not candidates else {}),
        "top_score": top[0]["score"] if top else 0,
        "clap_validated": clap_validated,
        "clap_previews_scored": preview_stats["scored"],
        "user_id": user_id,
    }
    if claude_usage:
        result["claude_usage"] = claude_usage
    return result
