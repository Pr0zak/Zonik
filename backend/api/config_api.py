"""Config API routes - read and update zonik.toml settings from the web UI."""
from __future__ import annotations

import asyncio
import json
import logging
import re
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

import httpx
import tomllib
from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel
from sqlalchemy.ext.asyncio import AsyncSession

from sqlalchemy import select

log = logging.getLogger(__name__)

from backend.config import get_settings, CONFIG_PATHS
from backend.database import async_session, get_db
from backend.models.job import Job

router = APIRouter()

_BARE_KEY_RE = re.compile(r"[A-Za-z0-9_-]+")


def _find_config_path() -> Path:
    for p in CONFIG_PATHS:
        if p.exists():
            return p
    # Default to first path
    return CONFIG_PATHS[0]


def _read_raw_config() -> dict:
    path = _find_config_path()
    if path.exists():
        with open(path, "rb") as f:
            return tomllib.load(f)
    return {}


def _write_config(data: dict) -> None:
    """Write config dict back to zonik.toml."""
    path = _find_config_path()
    lines: list[str] = []

    def fmt_scalar(v) -> str:
        """One TOML value. bool before int — bool is an int subclass."""
        if isinstance(v, bool):
            return "true" if v else "false"
        if isinstance(v, (int, float)):
            return repr(v)
        if isinstance(v, list):
            return "[" + ", ".join(fmt_scalar(i) for i in v) + "]"
        return '"{}"'.format(str(v).replace("\\", "\\\\").replace('"', '\\"'))

    def fmt_key(k) -> str:
        """Bare key when it's safe (A-Za-z0-9_-), quoted otherwise."""
        k = str(k)
        return k if _BARE_KEY_RE.fullmatch(k) else '"{}"'.format(k.replace('"', '\\"'))

    def write_section(section: str, values: dict):
        lines.append(f"\n[{section}]")
        # Scalars first: in TOML every key after a sub-table header belongs to
        # that sub-table, so a dict emitted early would swallow its siblings.
        sub_tables: list[tuple[str, dict]] = []
        for k, v in values.items():
            if isinstance(v, dict):
                sub_tables.append((k, v))
            else:
                lines.append(f"{fmt_key(k)} = {fmt_scalar(v)}")
        for k, v in sub_tables:
            write_section(f"{section}.{fmt_key(k)}", v)

    for section, values in data.items():
        if isinstance(values, dict):
            write_section(section, values)

    path.write_text("\n".join(lines).strip() + "\n")

    # Clear cached settings so next get_settings() picks up changes
    get_settings.cache_clear()

    # Reset download semaphore so new queue limit takes effect
    from backend.api.download import reset_download_semaphore
    reset_download_semaphore()


class ServiceConfig(BaseModel):
    download_dir: str = ""
    cover_cache_dir: str = ""
    naming_scheme: str = "{artist}/{album}/{track_number} - {title}"
    # Soulseek (native only)
    slsk_username: str = ""
    slsk_password: str = ""
    slsk_listen_port: int = 2234
    slsk_max_concurrent_downloads: int = 4
    slsk_parallel_sources: int = 1
    slsk_source_strategy: str = "first"
    slsk_share_library: bool = True
    # Lidarr
    lidarr_enabled: bool = False
    lidarr_url: str = ""
    lidarr_api_key: str = ""
    # Last.fm
    lastfm_api_key: str = ""
    lastfm_write_api_key: str = ""
    lastfm_write_api_secret: str = ""
    # ListenBrainz (token is a secret: empty means "leave unchanged")
    listenbrainz_token: str = ""
    listenbrainz_username: str | None = None
    # Spotify
    spotify_client_id: str = ""
    spotify_client_secret: str = ""
    # Apple Music
    apple_music_developer_token: str = ""
    # AI Assistant
    claude_api_key: str = ""
    claude_model: str = "claude-sonnet-5-5"
    # AI feature toggles
    ai_reranking: bool = True
    ai_search: bool = True
    ai_playlist_gen: bool = True
    ai_explanations: bool = True
    ai_auto_tagging: bool = True
    ai_mood_tags: bool = True
    ai_insights: bool = True
    ai_duplicate_resolver: bool = True
    ai_download_advisor: bool = True
    ai_playlist_curator: bool = True


@router.get("/services")
async def get_service_config():
    """
    Current service connection settings.

    Secrets are returned as empty strings plus a has_* flag rather than in the clear. This
    endpoint carries no authentication, so its response used to hand out the Claude API key,
    the Last.fm write secret, the Spotify client secret and the Soulseek password to anyone
    who could reach the host. The PUT handler treats an empty secret as "leave unchanged",
    so the settings form still round-trips correctly without ever holding the real value.
    """
    settings = get_settings()
    return {
        "download_dir": settings.soulseek.download_dir,
        "cover_cache_dir": settings.library.cover_cache_dir,
        "naming_scheme": settings.library.naming_scheme,
        "slsk_username": settings.soulseek.username,
        "slsk_password": "",
        "has_slsk_password": bool(settings.soulseek.password),
        "slsk_listen_port": settings.soulseek.listen_port,
        "slsk_max_concurrent_downloads": settings.soulseek.max_concurrent_downloads,
        "slsk_parallel_sources": settings.soulseek.parallel_sources,
        "slsk_source_strategy": settings.soulseek.source_strategy,
        "slsk_share_library": settings.soulseek.share_library,
        "lidarr_enabled": settings.lidarr.enabled,
        "lidarr_url": settings.lidarr.url,
        "lidarr_api_key": "",
        "has_lidarr_api_key": bool(settings.lidarr.api_key),
        "lastfm_api_key": "",
        "has_lastfm_api_key": bool(settings.lastfm.api_key),
        "lastfm_write_api_key": "",
        "has_lastfm_write_api_key": bool(settings.lastfm.write_api_key),
        "lastfm_write_api_secret": "",
        "has_lastfm_write_api_secret": bool(settings.lastfm.write_api_secret),
        "lastfm_session_key": "",
        "has_lastfm_session_key": bool(settings.lastfm.session_key),
        "lastfm_username": settings.lastfm.username,
        "listenbrainz_token": "",
        "has_listenbrainz_token": bool(settings.listenbrainz.token),
        "listenbrainz_username": settings.listenbrainz.username,
        "spotify_client_id": settings.spotify.client_id,
        "spotify_client_secret": "",
        "has_spotify_client_secret": bool(settings.spotify.client_secret),
        "apple_music_developer_token": "",
        "has_apple_music_developer_token": bool(settings.apple_music.developer_token),
        "claude_api_key": "",
        "has_claude_api_key": bool(settings.assistant.claude_api_key),
        "claude_model": settings.assistant.claude_model,
        "ai_reranking": settings.assistant.ai_reranking,
        "ai_search": settings.assistant.ai_search,
        "ai_playlist_gen": settings.assistant.ai_playlist_gen,
        "ai_explanations": settings.assistant.ai_explanations,
        "ai_auto_tagging": settings.assistant.ai_auto_tagging,
        "ai_mood_tags": settings.assistant.ai_mood_tags,
        "ai_insights": settings.assistant.ai_insights,
        "ai_duplicate_resolver": settings.assistant.ai_duplicate_resolver,
        "ai_download_advisor": settings.assistant.ai_download_advisor,
        "ai_playlist_curator": settings.assistant.ai_playlist_curator,
    }


@router.put("/services")
async def update_service_config(req: ServiceConfig):
    """Update service connection settings in zonik.toml."""
    raw = _read_raw_config()
    settings = get_settings()

    # Update fields — full keys are sent from frontend, just save them
    soulseek = raw.get("soulseek", {})
    if req.download_dir:
        soulseek["download_dir"] = req.download_dir
    # Native Soulseek settings (always native now)
    if req.slsk_username:
        soulseek["username"] = req.slsk_username
    if req.slsk_password:
        soulseek["password"] = req.slsk_password
    soulseek["listen_port"] = req.slsk_listen_port
    soulseek["use_native"] = True  # Always native
    soulseek["max_concurrent_downloads"] = max(1, min(req.slsk_max_concurrent_downloads, 10))
    soulseek["parallel_sources"] = max(1, min(req.slsk_parallel_sources, 5))
    if req.slsk_source_strategy in ("first", "best"):
        soulseek["source_strategy"] = req.slsk_source_strategy
    soulseek["share_library"] = req.slsk_share_library
    raw["soulseek"] = {**settings.soulseek.model_dump(), **soulseek}

    lidarr = raw.get("lidarr", {})
    lidarr["enabled"] = req.lidarr_enabled
    lidarr["url"] = req.lidarr_url
    if req.lidarr_api_key:
        lidarr["api_key"] = req.lidarr_api_key
    raw["lidarr"] = {**settings.lidarr.model_dump(), **lidarr}

    lastfm = raw.get("lastfm", {})
    if req.lastfm_api_key:
        lastfm["api_key"] = req.lastfm_api_key
    if req.lastfm_write_api_key:
        lastfm["write_api_key"] = req.lastfm_write_api_key
    if req.lastfm_write_api_secret:
        lastfm["write_api_secret"] = req.lastfm_write_api_secret
    raw["lastfm"] = {**settings.lastfm.model_dump(), **lastfm}

    listenbrainz = raw.get("listenbrainz", {})
    if req.listenbrainz_token:
        listenbrainz["token"] = req.listenbrainz_token.strip()
    if req.listenbrainz_username is not None:  # None = an older client that doesn't know the field
        listenbrainz["username"] = req.listenbrainz_username.strip()
    raw["listenbrainz"] = {**settings.listenbrainz.model_dump(), **listenbrainz}

    # Update library section
    library = raw.get("library", {})
    if req.cover_cache_dir:
        library["cover_cache_dir"] = req.cover_cache_dir
    if req.naming_scheme:
        library["naming_scheme"] = req.naming_scheme
    raw["library"] = {**settings.library.model_dump(), **library}

    # Spotify
    spotify = raw.get("spotify", {})
    if req.spotify_client_id:
        spotify["client_id"] = req.spotify_client_id
    if req.spotify_client_secret:
        spotify["client_secret"] = req.spotify_client_secret
    raw["spotify"] = {**settings.spotify.model_dump(), **spotify}

    # Apple Music
    apple_music = raw.get("apple_music", {})
    if req.apple_music_developer_token:
        apple_music["developer_token"] = req.apple_music_developer_token
    raw["apple_music"] = {**settings.apple_music.model_dump(), **apple_music}

    # AI Assistant
    assistant = raw.get("assistant", {})
    if req.claude_api_key:
        assistant["claude_api_key"] = req.claude_api_key
    if req.claude_model:
        assistant["claude_model"] = req.claude_model
    # AI feature toggles
    for toggle in ["ai_reranking", "ai_search", "ai_playlist_gen", "ai_explanations",
                    "ai_auto_tagging", "ai_mood_tags", "ai_insights",
                    "ai_duplicate_resolver", "ai_download_advisor", "ai_playlist_curator"]:
        assistant[toggle] = getattr(req, toggle)
    raw["assistant"] = {**settings.assistant.model_dump(), **assistant}

    # Preserve other sections
    for section in ["server", "database", "redis", "analysis", "subsonic"]:
        if section not in raw:
            raw[section] = getattr(settings, section).model_dump()

    _write_config(raw)
    return {"status": "ok"}


# Shuffle Mix settings (subsonic getRandomSongs), with the bounds each is clamped to.
# Kept out of /services so the web form and the phone app can each change them without
# one overwriting the other with a stale copy.
_SHUFFLE_BOUNDS: dict[str, tuple[int, int]] = {
    "shuffle_new_arrival_percent": (0, 50),
    "shuffle_new_arrival_days": (1, 3650),
    "shuffle_unplayed_percent": (0, 100),
    "shuffle_cooldown_days": (0, 365),
    "shuffle_max_per_artist": (0, 20),
    "shuffle_artist_gap": (0, 20),
}


class ShuffleSettings(BaseModel):
    """A partial update: fields left out (None) keep their current value."""
    shuffle_new_arrival_percent: int | None = None
    shuffle_new_arrival_days: int | None = None
    shuffle_unplayed_percent: int | None = None
    shuffle_cooldown_days: int | None = None
    shuffle_max_per_artist: int | None = None
    shuffle_one_per_album: bool | None = None
    shuffle_artist_gap: int | None = None


async def _shuffle_response(db: AsyncSession, user_id: str | None = None) -> dict:
    """Settings plus library counts. never_played / in_cooldown are the caller's own
    listening (user_track_stats), matching what their Shuffle Mix sees."""
    from sqlalchemy import func
    from backend.models.track import Track
    from backend.models.user_track_stats import UserTrackStats as uts

    sub = get_settings().subsonic
    out = {k: getattr(sub, k) for k in ShuffleSettings.model_fields}
    played_ids = select(uts.track_id).where(uts.user_id == user_id, uts.play_count > 0)
    # Library counts shown beside the settings so the numbers mean something.
    out["library"] = {
        "tracks": await db.scalar(select(func.count()).select_from(Track)) or 0,
        "never_played": await db.scalar(
            select(func.count()).select_from(Track).where(Track.id.notin_(played_ids))
        ) or 0,
        "new": await db.scalar(
            select(func.count()).select_from(Track)
            .where(Track.created_at >= func.datetime("now", f"-{max(1, sub.shuffle_new_arrival_days)} days"))
        ) or 0,
        "in_cooldown": 0,
    }
    if sub.shuffle_cooldown_days > 0:
        out["library"]["in_cooldown"] = await db.scalar(
            select(func.count()).select_from(uts)
            .join(Track, Track.id == uts.track_id)
            .where(uts.user_id == user_id,
                   uts.last_played_at >= func.datetime("now", f"-{sub.shuffle_cooldown_days} days"))
        ) or 0
    return out


@router.get("/shuffle")
async def get_shuffle_settings(request: Request, db: AsyncSession = Depends(get_db)):
    """Shuffle Mix settings, plus library counts for context (listening counts are the caller's)."""
    from backend.services.user_data import caller_id
    return await _shuffle_response(db, await caller_id(request, db))


@router.put("/shuffle")
async def update_shuffle_settings(req: ShuffleSettings, request: Request, db: AsyncSession = Depends(get_db)):
    """Change some or all Shuffle Mix settings. Out-of-range numbers are clamped."""
    raw = _read_raw_config()
    settings = get_settings()
    subsonic = {**settings.subsonic.model_dump(), **raw.get("subsonic", {})}
    # The old play-recency weighting was never wired up; drop its keys from existing configs.
    subsonic.pop("shuffle_recency_weight", None)
    subsonic.pop("shuffle_recency_days", None)
    for key, value in req.model_dump(exclude_none=True).items():
        if key in _SHUFFLE_BOUNDS:
            lo, hi = _SHUFFLE_BOUNDS[key]
            value = max(lo, min(int(value), hi))
        subsonic[key] = value
    raw["subsonic"] = subsonic
    for section in ["server", "database", "redis", "analysis"]:
        if section not in raw:
            raw[section] = getattr(settings, section).model_dump()
    _write_config(raw)
    from backend.services.user_data import caller_id
    return await _shuffle_response(db, await caller_id(request, db))


async def _listenbrainz_check(token: str, timeout: float = 10) -> dict:
    """GET /1/validate-token. ok with the account name, error "Token rejected", or warning
    when no token is set."""
    if not token:
        return {"status": "warning", "code": "not_configured", "message": "Not configured"}
    import httpx
    try:
        async with httpx.AsyncClient(timeout=timeout) as client:
            resp = await client.get("https://api.listenbrainz.org/1/validate-token",
                                    headers={"Authorization": f"Token {token}"})
        data = resp.json() if resp.headers.get("content-type", "").startswith("application/json") else {}
        if resp.status_code == 200 and data.get("valid"):
            name = data.get("user_name") or ""
            return {"status": "ok", "message": f"Connected as {name}" if name else "Connected",
                    "username": name}
        if resp.status_code in (200, 401) or data.get("valid") is False:
            return {"status": "error", "code": "token_rejected",
                    "message": "Token rejected. Copy it again from listenbrainz.org, Settings, User token."}
        return {"status": "error", "message": f"HTTP {resp.status_code}"}
    except Exception as e:
        return {"status": "error", "message": str(e) or type(e).__name__}


@router.post("/test/{service}")
async def test_service(service: str):
    """Test connectivity to a configured service."""
    settings = get_settings()

    if service == "lastfm":
        api_key = settings.lastfm.api_key
        if not api_key:
            return {"status": "error", "message": "No API key configured"}
        import httpx
        try:
            async with httpx.AsyncClient(timeout=10) as client:
                resp = await client.get("https://ws.audioscrobbler.com/2.0/", params={
                    "method": "chart.gettopartists",
                    "api_key": api_key,
                    "format": "json",
                    "limit": 1,
                })
                data = resp.json()
                if data.get("error") == 33:
                    from backend.services.lastfm import PRO_REQUIRED_MESSAGE
                    return {"status": "error", "code": "pro_required", "message": PRO_REQUIRED_MESSAGE}
                if "error" in data:
                    return {"status": "error", "message": data.get("message", "Invalid API key")}
                return {"status": "ok", "message": "Connected"}
        except Exception as e:
            return {"status": "error", "message": str(e)}

    elif service == "listenbrainz":
        return await _listenbrainz_check(settings.listenbrainz.token, timeout=10)

    elif service == "soulseek":
        username = settings.soulseek.username
        password = settings.soulseek.password
        if not username or not password:
            return {"status": "error", "message": "No username/password configured"}
        try:
            from backend.soulseek import get_client
            client = get_client()
            if client and client.logged_in:
                return {"status": "ok", "message": f"Connected as {client.username}"}
            # Try a fresh login test
            from backend.soulseek.server_conn import ServerConnection
            test_conn = ServerConnection(
                host=settings.soulseek.server_host,
                port=settings.soulseek.server_port,
                listen_port=settings.soulseek.listen_port,
            )
            await test_conn.connect()
            result = await test_conn.login(username, password, timeout=10)
            test_conn.destroy()
            if result.get("success"):
                return {"status": "ok", "message": f"Login successful as {username}"}
            return {"status": "error", "message": result.get("reason", "Login failed")}
        except Exception as e:
            return {"status": "error", "message": str(e)}

    elif service == "lidarr":
        url = settings.lidarr.url
        key = settings.lidarr.api_key
        if not url:
            return {"status": "error", "message": "No Lidarr URL configured"}
        import httpx
        try:
            async with httpx.AsyncClient(timeout=10) as client:
                resp = await client.get(f"{url.rstrip('/')}/api/v1/system/status", headers={"X-Api-Key": key})
                if resp.status_code == 200:
                    return {"status": "ok", "message": "Connected"}
                elif resp.status_code == 401:
                    return {"status": "error", "message": "Invalid API key"}
                else:
                    return {"status": "error", "message": f"HTTP {resp.status_code}"}
        except Exception as e:
            return {"status": "error", "message": str(e)}

    elif service == "claude":
        api_key = settings.assistant.claude_api_key
        model = settings.assistant.claude_model
        if not api_key:
            return {"status": "error", "message": "No Claude API key configured"}
        import httpx
        try:
            from backend.services.ai.client import _model_params, request_headers
            # The same per-model fields and beta headers as real calls, so the test
            # exercises what the features will send (thinking settings, fallbacks).
            async with httpx.AsyncClient(timeout=30) as client:
                resp = await client.post(
                    "https://api.anthropic.com/v1/messages",
                    headers=request_headers(api_key, model),
                    json={
                        "model": model,
                        "messages": [{"role": "user", "content": "Reply with just the word 'ok'."}],
                        **_model_params(model, 32, None),
                    },
                )
                if resp.status_code == 200:
                    data = resp.json()
                    text = data.get("content", [{}])[0].get("text", "").strip().lower()
                    return {"status": "ok", "message": f"Connected — {model}"}
                elif resp.status_code == 401:
                    return {"status": "error", "message": "Invalid API key"}
                elif resp.status_code == 404:
                    return {"status": "error", "message": f"Model not found: {model}"}
                else:
                    body = resp.json() if resp.headers.get("content-type", "").startswith("application/json") else {}
                    msg = body.get("error", {}).get("message", f"HTTP {resp.status_code}")
                    return {"status": "error", "message": msg}
        except Exception as e:
            return {"status": "error", "message": str(e)}

    return {"status": "error", "message": f"Unknown service: {service}"}


@router.get("/ai-usage")
async def get_ai_usage():
    """Get current session AI token usage stats."""
    from backend.services.ai.client import get_usage
    usage = await get_usage()
    # Estimate cost (Claude Sonnet 4 pricing: $3/M input, $15/M output)
    input_cost = (usage["input_tokens"] / 1_000_000) * 3.0
    output_cost = (usage["output_tokens"] / 1_000_000) * 15.0
    usage["estimated_cost_usd"] = round(input_cost + output_cost, 4)
    return usage


# --- Version / Update / Upgrade endpoints ---

_update_cache: dict = {}
CACHE_TTL = 300  # 5 minutes


def _get_version() -> str:
    """Get version from pyproject.toml."""
    pyproject = Path(__file__).parent.parent.parent / "pyproject.toml"
    if pyproject.exists():
        with open(pyproject, "rb") as f:
            data = tomllib.load(f)
        return data.get("project", {}).get("version", "unknown")
    return "unknown"


async def _get_local_commit() -> str:
    """Get current git commit hash."""
    try:
        proc = await asyncio.create_subprocess_exec(
            "git", "rev-parse", "--short", "HEAD",
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        stdout, _ = await proc.communicate()
        return stdout.decode().strip() if proc.returncode == 0 else "unknown"
    except Exception as e:
        log.debug("Git version check failed: %s", e)
        return "unknown"


async def _get_local_full_commit() -> str:
    """Get current git full commit hash."""
    try:
        proc = await asyncio.create_subprocess_exec(
            "git", "rev-parse", "HEAD",
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        stdout, _ = await proc.communicate()
        return stdout.decode().strip() if proc.returncode == 0 else ""
    except Exception as e:
        log.debug("Git hash check failed: %s", e)
        return ""


async def _fetch_remote_info() -> dict:
    """Fetch latest commit info from GitHub, with caching."""
    now = time.time()
    if _update_cache.get("data") and now - _update_cache.get("ts", 0) < CACHE_TTL:
        return _update_cache["data"]

    try:
        async with httpx.AsyncClient(timeout=15) as client:
            resp = await client.get(
                "https://api.github.com/repos/Pr0zak/Zonik/commits/main",
                headers={"Accept": "application/vnd.github.v3+json"},
            )
            if resp.status_code == 200:
                data = resp.json()
                result = {
                    "sha": data["sha"],
                    "short_sha": data["sha"][:7],
                    "message": data["commit"]["message"].split("\n")[0],
                    "date": data["commit"]["committer"]["date"],
                    "author": data["commit"]["author"]["name"],
                }
                _update_cache["data"] = result
                _update_cache["ts"] = now
                return result
            return {"error": f"GitHub API returned {resp.status_code}"}
    except Exception as e:
        return {"error": str(e)}


@router.get("/version")
async def get_version():
    """Get current version and commit info."""
    version = _get_version()
    commit = await _get_local_commit()
    return {"version": version, "commit": commit}


@router.get("/updates")
async def check_updates():
    """Check for available updates by comparing local HEAD with remote."""
    local_full = await _get_local_full_commit()
    local_short = await _get_local_commit()
    remote = await _fetch_remote_info()

    if "error" in remote:
        return {
            "update_available": False,
            "error": remote["error"],
            "current_commit": local_short,
        }

    update_available = local_full != remote["sha"]

    result = {
        "update_available": update_available,
        "current_commit": local_short,
        "latest_commit": remote["short_sha"],
        "latest_message": remote["message"],
        "latest_date": remote["date"],
        "latest_author": remote["author"],
    }

    # If update available, try to get commit list between local and remote
    if update_available:
        try:
            async with httpx.AsyncClient(timeout=15) as client:
                resp = await client.get(
                    f"https://api.github.com/repos/Pr0zak/Zonik/compare/{local_full}...{remote['sha']}",
                    headers={"Accept": "application/vnd.github.v3+json"},
                )
                if resp.status_code == 200:
                    data = resp.json()
                    result["commits"] = [
                        {
                            "sha": c["sha"][:7],
                            "message": c["commit"]["message"].split("\n")[0],
                            "author": c["commit"]["author"]["name"],
                        }
                        for c in data.get("commits", [])[:20]
                    ]
                    result["ahead_by"] = data.get("ahead_by", 0)
        except Exception as e:
            log.debug("GitHub update check failed: %s", e)

    return result


async def _run_upgrade(job_id: str):
    """Run upgrade.sh in background and update the Job record."""
    from backend.database import async_session

    upgrade_script = Path(__file__).parent.parent.parent / "upgrade.sh"
    if not upgrade_script.exists():
        async with async_session() as session:
            result = await session.get(Job, job_id)
            if result:
                result.status = "failed"
                result.log = json.dumps(["Error: upgrade.sh not found"])
                result.finished_at = datetime.now(timezone.utc)
                await session.commit()
        return

    log_lines: list[str] = []
    step = 0

    try:
        # Run upgrade steps 1-4 (everything except service restart).
        # We skip step 5 (systemctl restart) because it kills this process.
        # Instead we mark the job completed and let the frontend reload.
        proc = await asyncio.create_subprocess_exec(
            "bash", "-c",
            f"export SKIP_RESTART=1; source {upgrade_script}",
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.STDOUT,
            env={**__import__("os").environ, "SKIP_RESTART": "1"},
        )

        async for line_bytes in proc.stdout:
            line = line_bytes.decode().rstrip()
            log_lines.append(line)

            # Track progress by detecting step markers
            if line.startswith("[") and "/5]" in line:
                try:
                    step = int(line[1])
                except (ValueError, IndexError):
                    pass

            # Update job periodically
            async with async_session() as session:
                job = await session.get(Job, job_id)
                if job:
                    job.progress = step
                    job.log = json.dumps(log_lines[-100:])  # Keep last 100 lines
                    await session.commit()

        await proc.wait()

        if proc.returncode == 0:
            # Mark completed before restart
            log_lines.append("[5/5] Restarting services...")
            async with async_session() as session:
                job = await session.get(Job, job_id)
                if job:
                    job.status = "completed"
                    job.progress = 5
                    job.log = json.dumps(log_lines)
                    job.finished_at = datetime.now(timezone.utc)
                    await session.commit()

            # Now restart services — this will kill us, but the job is already saved
            await asyncio.sleep(1)  # Give the DB write time to flush
            asyncio.create_task(_restart_services())
        else:
            async with async_session() as session:
                job = await session.get(Job, job_id)
                if job:
                    job.status = "failed"
                    job.progress = step
                    job.log = json.dumps(log_lines)
                    job.finished_at = datetime.now(timezone.utc)
                    await session.commit()

    except Exception as e:
        log_lines.append(f"Error: {e}")
        async with async_session() as session:
            job = await session.get(Job, job_id)
            if job:
                job.status = "failed"
                job.log = json.dumps(log_lines)
                job.finished_at = datetime.now(timezone.utc)
                await session.commit()


async def _restart_services():
    """Restart systemd services after a short delay."""
    await asyncio.sleep(2)
    await asyncio.create_subprocess_exec(
        "systemctl", "restart", "zonik-web", "zonik-worker",
    )


@router.post("/restart")
async def restart_app():
    """Restart Zonik services."""
    asyncio.create_task(_restart_services())
    return {"ok": True, "message": "Restarting..."}


@router.post("/upgrade")
async def trigger_upgrade(db: AsyncSession = Depends(get_db)):
    """Trigger an upgrade by running upgrade.sh in the background."""
    # Check if an upgrade is already running
    from sqlalchemy import select
    existing = await db.execute(
        select(Job).where(Job.type == "upgrade", Job.status.in_(["pending", "running"]))
    )
    if existing.scalar_one_or_none():
        return {"error": "An upgrade is already in progress"}

    job_id = str(uuid.uuid4())
    job = Job(
        id=job_id,
        type="upgrade",
        card="System Upgrade",
        status="running",
        progress=0,
        total=5,
        started_at=datetime.now(timezone.utc),
    )
    db.add(job)
    await db.commit()

    # Run upgrade in background
    asyncio.create_task(_run_upgrade(job_id))

    return {"job_id": job_id}


@router.get("/health")
async def health_check():
    """Check health of all connected services."""
    settings = get_settings()
    checks = {}

    # Database
    try:
        async with async_session() as db:
            await db.execute(select(1))
        checks["database"] = {"status": "ok", "message": "Connected"}
    except Exception as e:
        checks["database"] = {"status": "error", "message": str(e)}

    # Redis
    try:
        import redis.asyncio as aioredis
        r = aioredis.from_url(settings.redis.url, socket_timeout=3)
        await r.ping()
        await r.aclose()
        checks["redis"] = {"status": "ok", "message": "Connected"}
    except Exception as e:
        checks["redis"] = {"status": "error", "message": str(e)}

    # Soulseek
    if settings.soulseek.username:
        from backend.soulseek import get_client
        slsk = get_client()
        if slsk and slsk.logged_in:
            checks["soulseek"] = {"status": "ok", "message": f"Connected as {slsk.username}"}
        elif slsk:
            checks["soulseek"] = {"status": "warning", "message": "Not logged in"}
        else:
            checks["soulseek"] = {"status": "error", "message": "Client not started"}
    else:
        checks["soulseek"] = {"status": "warning", "message": "Not configured"}

    # Last.fm
    if settings.lastfm.api_key:
        try:
            async with httpx.AsyncClient(timeout=5) as client:
                resp = await client.get("https://ws.audioscrobbler.com/2.0/", params={
                    "method": "chart.gettopartists", "api_key": settings.lastfm.api_key,
                    "format": "json", "limit": 1,
                })
                data = resp.json()
                if data.get("error") == 33:
                    from backend.services.lastfm import PRO_REQUIRED_MESSAGE
                    # Its reads are replaced by ListenBrainz, Deezer and MusicBrainz, so this
                    # only affects scrobbling and loves: a warning, not an outage.
                    checks["lastfm"] = {"status": "warning", "code": "pro_required", "message": PRO_REQUIRED_MESSAGE}
                elif "error" in data:
                    checks["lastfm"] = {"status": "error", "message": data.get("message", "API error")}
                else:
                    checks["lastfm"] = {"status": "ok", "message": "Connected"}
        except Exception as e:
            checks["lastfm"] = {"status": "error", "message": str(e)}
    else:
        checks["lastfm"] = {"status": "warning", "message": "Not configured"}

    # ListenBrainz
    checks["listenbrainz"] = await _listenbrainz_check(settings.listenbrainz.token, timeout=5)

    # Lidarr
    if settings.lidarr.enabled and settings.lidarr.url:
        try:
            async with httpx.AsyncClient(timeout=5) as client:
                resp = await client.get(
                    f"{settings.lidarr.url.rstrip('/')}/api/v1/system/status",
                    headers={"X-Api-Key": settings.lidarr.api_key},
                )
                checks["lidarr"] = {"status": "ok" if resp.status_code == 200 else "error", "message": f"HTTP {resp.status_code}"}
        except Exception as e:
            checks["lidarr"] = {"status": "error", "message": str(e)}
    elif not settings.lidarr.enabled:
        checks["lidarr"] = {"status": "warning", "message": "Disabled"}
    else:
        checks["lidarr"] = {"status": "warning", "message": "Not configured"}

    # Only count errors (not warnings for disabled/optional services) as degraded
    overall = "ok" if all(c["status"] in ("ok", "warning") for c in checks.values()) else "degraded"
    return {"status": overall, "services": checks}


@router.post("/backup")
async def create_backup():
    """Create a backup of the SQLite database."""
    import shutil
    settings = get_settings()
    db_path = Path(settings.database.path)
    if not db_path.exists():
        return {"error": "Database not found"}

    backup_dir = db_path.parent / "backups"
    backup_dir.mkdir(exist_ok=True)

    timestamp = datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S")
    backup_path = backup_dir / f"zonik_{timestamp}.db"

    shutil.copy2(str(db_path), str(backup_path))

    # Keep only last 10 backups
    backups = sorted(backup_dir.glob("zonik_*.db"), key=lambda p: p.stat().st_mtime, reverse=True)
    for old in backups[10:]:
        old.unlink()

    size = backup_path.stat().st_size
    return {"path": str(backup_path), "size": size, "timestamp": timestamp}


@router.get("/backups")
async def list_backups():
    """List available database backups."""
    settings = get_settings()
    db_path = Path(settings.database.path)
    backup_dir = db_path.parent / "backups"
    if not backup_dir.exists():
        return []

    backups = sorted(backup_dir.glob("zonik_*.db"), key=lambda p: p.stat().st_mtime, reverse=True)
    return [
        {
            "filename": b.name,
            "size": b.stat().st_size,
            "created_at": datetime.fromtimestamp(b.stat().st_mtime, tz=timezone.utc).isoformat(),
        }
        for b in backups
    ]


@router.post("/restore/{filename}")
async def restore_backup(filename: str):
    """Restore database from a backup. Requires service restart."""
    import shutil
    settings = get_settings()
    db_path = Path(settings.database.path)
    backup_dir = db_path.parent / "backups"
    backup_path = backup_dir / filename

    if not backup_path.exists():
        return {"error": "Backup not found"}

    # Safety: don't allow path traversal
    if ".." in filename or "/" in filename:
        return {"error": "Invalid filename"}

    # Create a pre-restore backup first
    pre_restore = backup_dir / f"zonik_pre_restore.db"
    shutil.copy2(str(db_path), str(pre_restore))

    # Restore
    shutil.copy2(str(backup_path), str(db_path))

    return {"ok": True, "message": "Database restored. Restart services to apply."}
