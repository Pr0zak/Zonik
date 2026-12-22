"""Soulseek download service via slskd API with multi-strategy search."""
from __future__ import annotations

import asyncio
import difflib
import itertools
import logging
import re
import unicodedata
from dataclasses import dataclass

import httpx

from backend.config import get_settings

log = logging.getLogger(__name__)

PREFERRED_EXTENSIONS = [".flac", ".wav", ".alac", ".mp3", ".m4a", ".ogg", ".opus"]
MIN_FILE_SIZE = 3 * 1024 * 1024  # 3MB


# --- Text matching utilities (ported from web-ui.py) ---

# Letters NFKD can't decompose to ASCII (stroke / ligature / eth / thorn). Fold
# them explicitly so an accented title still matches an uploader's ASCII filename
# (e.g. "Tøyen" vs "Toyen", "Mötley Crüe" works via NFKD but "Mø" needs this).
_TRANSLIT = str.maketrans({
    "ø": "o", "Ø": "o", "ł": "l", "Ł": "l", "đ": "d", "Đ": "d",
    "þ": "th", "Þ": "th", "ð": "d", "Ð": "d", "æ": "ae", "Æ": "ae",
    "œ": "oe", "Œ": "oe", "ß": "ss",
})


def normalize_text(text: str) -> str:
    """Normalize text for matching - strip accents, replace separators, lowercase."""
    text = text.translate(_TRANSLIT)
    nfkd = unicodedata.normalize("NFKD", text)
    ascii_text = "".join(c for c in nfkd if not unicodedata.combining(c))
    normalized = re.sub(r"[._\-\(\)\[\]]", " ", ascii_text)
    normalized = re.sub(r"[^\w\s]", "", normalized)
    normalized = re.sub(r"\s+", " ", normalized).strip().lower()
    return normalized


def words_match(needle: str, haystack: str) -> bool:
    """Check if most words in needle appear in haystack (fuzzy word-level match)."""
    needle_words = normalize_text(needle).split()
    haystack_norm = normalize_text(haystack)
    if not needle_words:
        return False
    matched = sum(1 for w in needle_words if w in haystack_norm)
    return matched >= max(1, len(needle_words) * 0.7)


def strip_track_extras(title: str) -> str:
    """Remove feat., remix, parenthetical info from track name for search."""
    t = re.sub(r"\s*[\(\[](?:feat\.|ft\.|prod\.|with |from ).*?[\)\]]", "", title, flags=re.IGNORECASE)
    t = re.sub(r"\s*[\(\[].*?(?:remix|mix|version|edit|remaster).*?[\)\]]", "", t, flags=re.IGNORECASE)
    t = re.sub(r"\s*(?:feat\.|ft\.).*$", "", t, flags=re.IGNORECASE)
    return t.strip()


def clean_track_name(raw: str) -> str:
    """Clean YouTube/video metadata from track names."""
    cleaned = raw
    for p in [
        r"\s*\(Official[^)]*\)", r"\s*\[Official[^]]*\]", r"\s*\(Lyric[^)]*\)",
        r"\s*\(Audio\)", r"\s*\[Ultra Records\]", r"\s*\(from\s*[^)]*\)",
        r'\s*from\s*\("[^"]*"\)', r"\s*-\s*Official\s+(Music\s+)?Video",
        r"\s*\(Live[^)]*\)", r"\s*\(\d{4}\s+Remastered\)",
    ]:
        cleaned = re.sub(p, "", cleaned, flags=re.IGNORECASE)
    return cleaned.strip()


def clean_artist_name(artist: str) -> str:
    """Clean artist name for search: strip backing bands, featured artists, and disambiguations."""
    if not artist:
        return ""
    a = artist.strip()
    # Strip parenthetical or bracketed info e.g. "Artist (UK)", "Artist [Remaster]"
    a = re.sub(r"\s*[\(\[][^()\[\]]*[\)\]]", "", a)
    # Strip backing bands like "& The Bad Seeds", "and the Heartbreakers", "+ The Machine", "& His Orchestra"
    a = re.sub(r"\s+(?:and|&|\+)\s+(?:the|his|her|their)\s+.*$", "", a, flags=re.IGNORECASE)
    # Strip featured artists / collaborations
    a = re.sub(r"\s+(?:feat\.|ft\.|featuring|with|vs\.)\s+.*$", "", a, flags=re.IGNORECASE)
    # Delimiter fallback (first artist if multiple)
    for sep in [" / ", " & ", " and ", " + ", ", ", " x ", " X "]:
        if sep in a:
            a = a.split(sep)[0].strip()
            break
    return a.strip() or artist.strip()


# Stopwords + noise tokens dropped before requiring a title match. Keeping these
# would let a different song match just by sharing "the" / "remix" / etc.
TITLE_STOPWORDS = {
    "the", "a", "an", "of", "and", "or", "to", "in", "on", "for", "with",
    "feat", "ft", "prod", "remix", "edit", "version", "remaster", "remastered",
    "mix", "radio", "original", "official", "explicit", "clean", "bonus", "track",
    "single", "ep", "lp",
}


def title_matches(track_title: str, filename: str) -> bool:
    """Hard gate: does this candidate file actually look like the target title?

    Word-boundary match (NOT substring — so "faith" won't match "faithless") on
    the significant, non-stopword, non-numeric words of the title against the
    candidate's *basename*. Titles of 1-2 significant words must match in full;
    longer titles need >= ~80%. This stops the downloader picking a high-quality
    file of a completely different song that merely outscores the correct file on
    format / peer-quality points. Recall is intentionally traded for precision —
    on this single-user box a missed upgrade is far cheaper than a wrong one.
    """
    base = filename.replace("\\", "/").rsplit("/", 1)[-1]
    base = re.sub(r"\.[A-Za-z0-9]{1,5}$", "", base)  # drop extension
    hay = set(normalize_text(base).split())
    if not hay:
        return False
    title_words = normalize_text(strip_track_extras(track_title)).split()
    sig = [w for w in title_words if w not in TITLE_STOPWORDS and not w.isdigit()]
    if not sig:
        # Title was all stopwords / numbers — fall back so we don't reject everything.
        sig = [w for w in title_words if not w.isdigit()] or title_words
    if not sig:
        return False
    matched = sum(1 for w in sig if w in hay)
    if len(sig) <= 2:
        return matched == len(sig)
    import math
    return matched >= max(2, math.ceil(len(sig) * 0.8))


# Words that say nothing about which artist is meant.
_ARTIST_FILLER = {"the", "and", "a", "of", "dj", "mc", "feat", "ft", "with", "x", "vs", "y"}
_ARTIST_SPLIT = re.compile(
    r"\s*(?:[,;&/+\u29f8\uff0f]|\b(?:feat|ft|featuring|with|vs|and|x)\b\.?)\s*", re.IGNORECASE)
_STYLED = str.maketrans({"$": "s", "!": "i"})


def _spaced_words(text: str) -> list[str]:
    """normalize_text() words, with every kind of path separator, dash and quote
    treated as a word break or dropped (normalize_text alone glues the folders of
    a Windows path together: "media\\Beck\\Sea Change" -> "mediabecksea change")."""
    text = unicodedata.normalize("NFKC", text)
    text = re.sub(r"[\\/|:;,+&\u2010-\u2015\u29f8\uff0f]", " ", text)
    return normalize_text(text).split()


def artist_named_in(artist: str, *texts: str | None) -> bool:
    """Is this artist, or one of the artists in a "A & B feat. C" credit, named in
    any of the texts (a file path, an artist tag, a title with a "(X remix)")?

    Whole words only, so "Hui" is not found inside "Shui"; a name of five or more
    letters may also be written without its spaces ("DaftPunk"). Styled letters
    count as plain ones too ("Ke$ha" = "Kesha")."""
    names = [artist, clean_artist_name(artist), *_ARTIST_SPLIT.split(artist or "")]
    wanted: list[tuple[list[str], str]] = []
    for name in dict.fromkeys(n for n in names if n):
        for form in {name, name.translate(_STYLED)}:
            words = _spaced_words(form)
            sig = [w for w in words if w not in _ARTIST_FILLER] or words
            if sig:
                wanted.append((sig, "".join(words)))
    if not wanted:
        return True  # nothing to check against
    for text in texts:
        for form in {text or "", (text or "").translate(_STYLED)}:
            words = _spaced_words(form)
            hay, joined = set(words), "".join(words)
            for sig, squashed in wanted:
                if sum(w in hay for w in sig) * 3 >= len(sig) * 2:
                    return True
                long_enough = len(squashed) >= 5 or (len(squashed) >= 2 and not squashed.isascii())
                if long_enough and squashed in joined:
                    return True
    return False


# What introduces another artist's name inside a song title.
_CREDIT_WORD = re.compile(r"\b(?:feat|ft|featuring|with|by|vs|prod)\b\.?|[&+]", re.IGNORECASE)
_BRACKETED = re.compile(r"[(\[{]([^()\[\]{}]*)[)\]}]")
# What separates artist, album, number and title in a file name.
_NAME_PARTS = re.compile(r"\s+[-\u2010-\u2015]\s+|-{2,}|-\d{1,3}-|\s*[_\u2022;|]\s*|\.\s{2,}")


def artist_credited(artist: str, title: str, name: str) -> bool:
    """Is the artist named in this file name or title tag as an artist, and not just
    as a word of another song's title? "The Cheerful Thief Marino" is not "Thief" by
    Marino, but "Marino - Thief", "Thief (Marino Remix)", "Thief feat. Marino" and
    "Marino Thief" are."""
    if not artist_named_in(artist, name):
        return False
    if not title or any(artist_named_in(artist, b) for b in _BRACKETED.findall(name)):
        return True
    bare = re.sub(r"^\W*\d[\d.x-]*(?=[\W_])[\s._-]*", "", _BRACKETED.sub(" ", name)).strip()
    if " " in bare:
        parts = _NAME_PARTS.split(bare)
        parts += bare.split("-")  # "James Iha-Sound Of Love"
        if len(parts) > 2:
            # "Prodigy, Tom Morello-One Man Army", but not "Marino, The Mysterious Thief"
            parts += bare.split(",")
    else:
        # "david_foster-carol_of_the_bells", "b-front_-_the_unknown_galaxy"
        words = bare.replace("_", " ")
        parts = [*_NAME_PARTS.split(words), *words.split("-")]
    return any(_credited_in_part(artist, title, part) for part in parts)


def _credited_in_part(artist: str, title: str, part: str) -> bool:
    if not artist_named_in(artist, part):
        return False
    if not title_matches(title, part + ".x"):
        return True  # a part of its own: "Marino - Thief"
    for credit in _CREDIT_WORD.finditer(part):
        before, after = part[:credit.start()], part[credit.end():]
        if artist_named_in(artist, after) or (
                artist_named_in(artist, before) and not title_matches(title, before + ".x")):
            return True
    artist_words = set(_spaced_words(artist)) | set(_spaced_words(artist.translate(_STYLED)))
    title_words = set(_spaced_words(title))
    words = [w for w in _spaced_words(part) if not w.isdigit()]
    if not artist_words & set(words):
        return True  # written in another form ("DaftPunk"): can't tell the words apart
    # The name, then straight away the title, or the other way round: "Marino Thief
    # live in Rome", "Thief Marino, Lil Story".
    for first, second in ((artist_words, title_words), (title_words, artist_words)):
        rest = list(itertools.dropwhile(lambda w: w in first, words))
        if len(rest) < len(words) and rest and rest[0] in second:
            return True
    return all(w in artist_words or w in title_words or w in TITLE_STOPWORDS for w in words)


def path_names_artist(artist: str, title: str, path: str) -> bool:
    """Does a peer's path name the artist: any folder, or the file name as a credit?"""
    folders, _, base = path.replace("\\", "/").rpartition("/")
    base = re.sub(r"\.[A-Za-z0-9]{1,5}$", "", base)
    return artist_named_in(artist, folders) or artist_credited(artist, title, base)


def title_only_in_album(track_title: str, filename: str) -> bool:
    """True for "Artist - Death of a Bachelor - 01 - Victorious.flac" when the title
    asked for is "Death of a Bachelor": the words are there, but only as the album
    name, and another song's name follows. False when in doubt."""
    base = re.sub(r"\.[A-Za-z0-9]{1,5}$", "", filename.replace("\\", "/").rsplit("/", 1)[-1])
    # "[FLAC 24bit - 48kHz]" is not part of the name.
    base = re.sub(r"[(\[][^()\[\]]*(?:flac|\d\s*k?bit|khz|kbps)[^()\[\]]*[)\]]", "", base, flags=re.IGNORECASE)
    segments = [seg for seg in re.split(r"\s+-\s+|_-_", base) if seg.strip()]
    # The song's name starts at the last track number: "01", "A2", "1-04", "01x04",
    # alone or in front of the name. Without one there is no telling the parts apart.
    number = r"\W*(?:[A-D]\d{1,2}|\d{1,4}|\d{1,2}[-.x]\d{1,3})"
    start = None
    for i, seg in enumerate(segments):
        if i and i < len(segments) - 1 and re.fullmatch(number + r"\W*", seg):
            start = i + 1
        elif i and re.match(r"(?!\W*(?:19|20)\d\d\b)" + number + r"[\s._)\]-]+\S", seg):  # not "2012 Remaster"
            start = i
    if start is None or start < 2 or title_matches(track_title, " ".join(segments[start:])):
        return False
    return any(title_matches(track_title, seg) for seg in segments[:start])


def is_generic_artist(artist: str | None) -> bool:
    """No artist to check a file against ("", "Various Artists", "Unknown Artist")."""
    return normalize_text(artist or "") in {"", "various artists", "various", "va", "unknown artist", "unknown"}


def is_requested_song(artist: str, title: str, tag_artist: str | None, tag_title: str | None,
                      source_path: str) -> bool:
    """Final check on a finished download, from its own tags: is it the song that
    was asked for? The artist may be named in the tags or in the peer's path (the
    credit on a collaboration or a cover differs between releases); the title has
    to be in the title tag. Missing tags are not held against a file."""
    if not is_generic_artist(artist) and not (
            artist_named_in(artist, tag_artist)
            or artist_credited(artist, title, tag_title or "")
            or path_names_artist(artist, title, source_path)):
        return False
    if not title or not (tag_title or "").strip():
        return True
    # Some files have the two tags swapped, or both in the title.
    tags = f"{tag_artist or ''} {tag_title}"
    if title_matches(title, tag_title.replace("/", " ")) or title_matches(title, tags.replace("/", " ")):
        return True

    def squash(t: str) -> str:
        bare = re.sub(r"[(\[][^()\[\]]*[)\]]", " ", t)
        return "".join(_spaced_words(bare)) or "".join(_spaced_words(t))

    want, got = squash(title), squash(tag_title)
    if not want or not got:
        return True  # symbols only: nothing to compare
    # Spelling differs between releases ("Colours of You" / "Colors of You").
    return want == got or difflib.SequenceMatcher(None, want, got).ratio() >= 0.8


def search_relevance_matches(artist: str, track: str, filename: str) -> bool:
    """Relevance gate for Soulseek search results.

    When track is known, requires the file to match the track title (or stripped title).
    When track is empty (freeform multi-word query in artist), checks for significant word overlap,
    preventing 70% whole-string rejections of valid tracks when artist and title are combined.
    """
    if track:
        if words_match(track, filename) or words_match(strip_track_extras(track), filename):
            return True
        if title_matches(track, filename):
            return True
        return False

    query = (artist or "").strip()
    if not query:
        return True

    # Exact or 70%+ match against whole string
    if words_match(query, filename):
        return True

    # Multi-word freeform search: check significant non-stopword tokens
    tokens = [w for w in normalize_text(query).split() if len(w) > 1 and w not in TITLE_STOPWORDS and not w.isdigit()]
    if not tokens:
        tokens = [w for w in normalize_text(query).split() if len(w) > 1]
    if not tokens:
        return False

    haystack_norm = normalize_text(filename)
    matched = sum(1 for w in tokens if w in haystack_norm)

    if len(tokens) <= 2:
        return matched >= 1
    # 3+ tokens (e.g. 'Nick Cave Red Right Hand'): at least 2 significant words or >= 40%
    return matched >= 2 or matched >= len(tokens) * 0.4



# --- Quality scoring ---

def pick_best_results(results: list[dict], artist: str, track: str) -> list[dict]:
    """Pick the best downloads from Soulseek search results with fuzzy matching."""
    settings = get_settings()
    min_size = settings.soulseek.min_file_size_mb * 1024 * 1024

    scored = []
    for r in results:
        filename = r.get("filename") or ""
        filepath = r.get("path") or ""
        full_path = filepath + "/" + filename
        size = r.get("size", 0)

        if size < min_size:
            continue

        ext = ""
        for e in PREFERRED_EXTENSIONS:
            if filename.lower().endswith(e):
                ext = e
                break
        if not ext:
            continue

        # HARD GATES, as in the native search: the title in the file name, the artist
        # in the path.
        if not title_matches(track, filename) or title_only_in_album(track, filename):
            continue
        if not is_generic_artist(artist) and not path_names_artist(artist, track, full_path):
            continue

        score = 0
        # Fuzzy artist match (check full path)
        if words_match(artist, full_path):
            score += 12
        # Track match strength (gate already passed; grade full vs extras-stripped)
        if words_match(track, filename):
            score += 15
        else:
            score += 10

        # Format scoring
        if ext == ".flac":
            score += 20
        elif ext in (".wav", ".alac"):
            score += 18
        elif ext == ".mp3":
            score += 5
        elif ext in (".m4a", ".ogg", ".opus"):
            score += 3

        # Size scoring
        if size > 30 * 1024 * 1024:
            score += 8
        elif size > 15 * 1024 * 1024:
            score += 5
        elif size > 8 * 1024 * 1024:
            score += 3

        # Bitrate scoring
        bitrate = r.get("bitRate", 0) or r.get("bitrate", 0)
        if bitrate >= 320:
            score += 5
        elif bitrate >= 256:
            score += 3

        if score > 0:
            scored.append((score, r))

    if not scored:
        return []

    scored.sort(key=lambda x: x[0], reverse=True)

    # Deduplicate by user (one result per peer)
    seen_users: set[str] = set()
    candidates = []
    for _score, r in scored:
        user = r.get("username", "")
        if user not in seen_users:
            seen_users.add(user)
            candidates.append(r)
        if len(candidates) >= 5:
            break
    return candidates


# --- slskd API client ---

@dataclass
class SlskdClient:
    base_url: str
    api_key: str

    def _headers(self) -> dict:
        return {"X-API-Key": self.api_key, "Content-Type": "application/json"}

    async def search(self, query: str, timeout: int = 15) -> list[dict]:
        """Start a search and poll for results."""
        async with httpx.AsyncClient(timeout=30) as client:
            # Start search
            resp = await client.post(
                f"{self.base_url}/api/v0/searches",
                headers=self._headers(),
                json={"searchText": query},
            )
            if resp.status_code not in (200, 201):
                log.warning(f"slskd search failed: {resp.status_code} {resp.text[:200]}")
                return []

            search_data = resp.json()
            search_id = search_data.get("id")
            if not search_id:
                return []

            # Poll for completion
            for _ in range(timeout // 2):
                await asyncio.sleep(2)
                resp = await client.get(
                    f"{self.base_url}/api/v0/searches/{search_id}",
                    headers=self._headers(),
                )
                if resp.status_code != 200:
                    continue

                data = resp.json()
                state = data.get("state", "")
                if "Completed" in state or "TimedOut" in state:
                    break

            # Fetch results from responses sub-endpoint
            all_files = []
            resp = await client.get(
                f"{self.base_url}/api/v0/searches/{search_id}/responses",
                headers=self._headers(),
            )
            if resp.status_code == 200:
                responses = resp.json()
                for response in responses:
                    username = response.get("username", "")
                    for file in response.get("files", []):
                        file["username"] = username
                        all_files.append(file)

            # Clean up search
            try:
                await client.delete(
                    f"{self.base_url}/api/v0/searches/{search_id}",
                    headers=self._headers(),
                )
            except Exception as e:
                log.debug("Failed to clean up slskd search %s: %s", search_id, e)

            return all_files

    async def download(self, username: str, filename: str) -> dict:
        """Initiate a download from a specific user."""
        async with httpx.AsyncClient(timeout=30) as client:
            resp = await client.post(
                f"{self.base_url}/api/v0/transfers/downloads/{username}",
                headers=self._headers(),
                json=[{"filename": filename}],
            )
            if resp.status_code in (200, 201):
                return {"ok": True}
            log.warning(f"slskd download failed: {resp.status_code} {resp.text[:200]}")
            return {"error": resp.text[:200]}

    async def get_download_status(self, username: str, filename: str) -> dict | None:
        """Check download progress."""
        async with httpx.AsyncClient(timeout=10) as client:
            resp = await client.get(
                f"{self.base_url}/api/v0/transfers/downloads/{username}",
                headers=self._headers(),
            )
            if resp.status_code != 200:
                return None
            transfers = resp.json()
            for t in transfers:
                for f in t.get("files", []):
                    if f.get("filename") == filename:
                        return f
        return None

    async def get_all_downloads(self) -> list[dict]:
        """Get all active downloads."""
        async with httpx.AsyncClient(timeout=10) as client:
            resp = await client.get(
                f"{self.base_url}/api/v0/transfers/downloads",
                headers=self._headers(),
            )
            if resp.status_code != 200:
                return []
            return resp.json()


def get_slskd_client() -> SlskdClient:
    settings = get_settings()
    return SlskdClient(
        base_url=settings.soulseek.slskd_url.rstrip("/"),
        api_key=settings.soulseek.slskd_api_key,
    )


# --- Multi-strategy search ---

def _use_native() -> bool:
    """Check if native Soulseek client is running."""
    from backend.soulseek import get_client
    client = get_client()
    return client is not None and client.logged_in


async def search_multi_strategy(artist: str, track: str, album: str | None = None) -> list[dict]:
    """Try multiple search strategies, return best candidates.
    Routes to native client or slskd based on config.
    """
    if _use_native():
        from backend.soulseek import get_client
        from backend.soulseek.search import search_multi_strategy_native
        return await search_multi_strategy_native(get_client(), artist, track, album=album)

    # Legacy slskd path
    client = get_slskd_client()

    queries = [f"{artist} {track}"]
    cleaned_track = strip_track_extras(track)
    cleaned_artist = clean_artist_name(artist)
    q2 = f"{cleaned_artist} {cleaned_track}"
    if q2 != queries[0]:
        queries.append(q2)
    # Track-only (for Soulseek-blocked artists)
    if len(cleaned_track.split()) >= 2:
        queries.append(cleaned_track)
    # First word of artist + track
    first_artist = artist.split()[0] if artist.split() else artist
    if first_artist.lower() != cleaned_artist.lower():
        queries.append(f"{first_artist} {cleaned_track}")
    if album:
        cleaned_album = strip_track_extras(album)
        if cleaned_album:
            queries.append(f"{cleaned_artist} {cleaned_album}")

    seen: set[str] = set()
    for q in queries:
        if q in seen:
            continue
        seen.add(q)
        log.info(f"Soulseek search strategy: '{q}'")
        results = await client.search(q)
        if results:
            candidates = pick_best_results(results, artist, track)
            if candidates:
                return candidates

    return []


async def search_and_download(artist: str, track: str, album: str | None = None) -> dict:
    """Search for a track and download the best result, with candidate fallback.
    Routes to native client or slskd based on config.
    """
    if _use_native():
        from backend.soulseek import get_client
        from backend.soulseek.search import search_and_download_native
        return await search_and_download_native(get_client(), artist, track, album=album)

    # Native client is unavailable in this process (not logged in, or this is the
    # worker which runs no client). The legacy slskd fallback is DECOMMISSIONED, so
    # fail clearly instead of hammering a dead slskd host with an opaque
    # "All connection attempts failed". Downloads should be delegated to the web
    # process (see backend.api.download.enqueue_download), which owns the client.
    log.warning(
        f"[download] No native Soulseek client for '{artist} - {track}' "
        f"(logged_in=False); slskd fallback is decommissioned"
    )
    return {
        "status": "error",
        "message": "Soulseek native client not available (not logged in)",
    }
