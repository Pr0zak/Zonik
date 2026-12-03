"""Wikipedia artist summaries, reached through the artist's Wikidata item.

The Wikidata item comes from the MusicBrainz artist's own url relation, so the article is
about that artist; nothing here searches Wikipedia by name. English only for now.

1. https://www.wikidata.org/wiki/Special:EntityData/<QID>.json -> sitelinks.enwiki.title
2. https://en.wikipedia.org/api/rest_v1/page/summary/<title> -> type, extract,
   content_urls.desktop.page (type "disambiguation" is skipped; a missing page is 404)

Wikimedia asks for a descriptive User-Agent (the shared one names the software and its
repo) and polite request rates: one request per second across both hosts. Results,
including "no article", are cached for 7 days. Text is CC BY-SA: callers keep the page
URL with the text as attribution.
"""
from __future__ import annotations

import re
from urllib.parse import quote, unquote, urlsplit

from backend.services.sources import SourceClient, TTLCache

WIKIDATA = "https://www.wikidata.org/wiki/Special:EntityData/{qid}.json"
SUMMARY = "https://en.wikipedia.org/api/rest_v1/page/summary/{title}"
TTL_S = 7 * 24 * 3600
BIO_MAX_CHARS = 1200

# One client for both hosts, so the ~1 req/s pace covers Wikimedia as a whole.
_src = SourceClient("wikipedia", min_interval=1.0, max_entries=2000)
# Final answers per QID/URL, None included ("no article"), so misses are not re-fetched.
_results = TTLCache(max_entries=5000)

_QID = re.compile(r"(?:^|/)(Q\d+)(?:$|[/?#.])")


def reset() -> None:
    """Drop caches and pacing state (tests)."""
    _src.reset()
    _results.clear()


def qid_from(url_or_qid: str) -> str:
    """'Q357418' from a QID or a Wikidata URL; '' otherwise."""
    m = _QID.search((url_or_qid or "").strip())
    return m.group(1) if m else ""


def _enwiki_title_from_url(url: str) -> str:
    """Article title from an en.wikipedia.org/wiki/<Title> URL; '' for other wikis."""
    parts = urlsplit(url or "")
    if parts.netloc.lower() not in ("en.wikipedia.org", "en.m.wikipedia.org"):
        return ""
    if not parts.path.startswith("/wiki/"):
        return ""
    return unquote(parts.path[len("/wiki/"):]).replace("_", " ").strip()


def _transient() -> bool:
    """The last request failed in a way worth retrying later (network error, 429, 5xx)."""
    s = _src.last_status
    return s is None or s == 429 or s >= 500


async def enwiki_title(qid: str) -> str | None:
    """English article title for a Wikidata item; '' when it has none, None on a
    transient failure."""
    data = await _src.request_json("GET", WIKIDATA.format(qid=qid), ttl_s=TTL_S)
    if not isinstance(data, dict):
        return None if _transient() else ""
    entities = data.get("entities") or {}
    # A redirected (merged) item comes back under its new id; take the only entity.
    ent = entities.get(qid) or (next(iter(entities.values())) if len(entities) == 1 else None)
    if not isinstance(ent, dict):
        return ""
    return ((ent.get("sitelinks") or {}).get("enwiki") or {}).get("title") or ""


def parse_summary(data) -> dict | None:
    """{title, extract, url} from a REST summary body; None for disambiguation pages,
    empty extracts or an unexpected shape."""
    if not isinstance(data, dict):
        return None
    if data.get("type") == "disambiguation":
        return None
    extract = (data.get("extract") or "").strip()
    if not extract:
        return None
    url = (((data.get("content_urls") or {}).get("desktop") or {}).get("page") or "")
    title = data.get("title") or ""
    if not url and title:
        url = "https://en.wikipedia.org/wiki/" + quote(title.replace(" ", "_"))
    return {"title": title, "extract": extract, "url": url}


async def summary(title: str) -> dict | None:
    """{title, extract, url} for an English article, or None."""
    if not title:
        return None
    path = quote(title.replace(" ", "_"), safe="")
    data = await _src.request_json("GET", SUMMARY.format(title=path), ttl_s=TTL_S)
    return parse_summary(data)


def trim(text: str, limit: int = BIO_MAX_CHARS) -> str:
    """Plain text cut at the last sentence end within `limit` characters (a hard cut with
    an ellipsis when no sentence ends early enough)."""
    text = re.sub(r"\s+", " ", (text or "")).strip()
    if len(text) <= limit:
        return text
    head = text[:limit + 1]
    ends = [m.end() for m in re.finditer(r"[.!?][\"')\]]?(?=\s)", head)]
    ends = [e for e in ends if e <= limit and e >= limit // 3]
    if ends:
        return head[:ends[-1]].strip()
    return text[:limit - 1].rsplit(" ", 1)[0].rstrip(",;:") + "…"


async def artist_summary(wikidata_url: str = "", wikipedia_url: str = "") -> dict | None:
    """{title, extract, url} for an artist from its MusicBrainz url relations: the
    Wikidata item's English sitelink first, else an English Wikipedia relation.
    None when there is no English article (cached 7 days) or on a failure."""
    qid = qid_from(wikidata_url)
    key = qid or _enwiki_title_from_url(wikipedia_url)
    if not key:
        return None
    hit = _results.get(key)
    if hit is not TTLCache.MISS:
        return hit
    title: str | None
    if qid:
        title = await enwiki_title(qid)
        if title is None:
            return None  # transient: try again next time
        if not title:
            title = _enwiki_title_from_url(wikipedia_url)
    else:
        title = key
    result = await summary(title) if title else None
    if result is None and title and _transient():
        return None
    _results.set(key, result, TTL_S)
    return result
