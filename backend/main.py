from __future__ import annotations

import asyncio
import logging
from contextlib import asynccontextmanager
from datetime import datetime
from pathlib import Path

from fastapi import Depends, FastAPI, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.staticfiles import StaticFiles
from sqlalchemy import inspect as sa_inspect, select

from backend import log_redact
from backend.api.config_api import _get_version
from backend.auth.resolve import SubsonicAuthRequired, api_gate
from backend.config import get_settings
from backend.database import _is_postgres, async_session, engine, init_db
from backend.models.user import User
from backend.models.job import Job
from backend.api import tracks, library, favorites, playlists, jobs, download, discovery, analysis, schedule, websocket, config_api, users, map as map_api, recommendations, upgrades, ai_search, playlist_import, app_logs, pair, live, assistant, ai_usage, attention, catalog as catalog_api, tv_visualizer, tidy as tidy_api, download_attempts, download_batches, auth as auth_api, lyrics as lyrics_api
from backend.subsonic import router as subsonic_router
from backend.subsonic.responses import error_response


STATS_INTERVAL = 300  # 5 minutes
STATS_RETENTION_HOURS = 168  # 7 days

# Configure logging for backend modules (uvicorn only configures its own loggers)
logging.basicConfig(level=logging.INFO, format="%(message)s")
log_redact.install()
logging.getLogger("backend.soulseek").setLevel(logging.INFO)


async def _collect_soulseek_stats_loop():
    """Periodically snapshot Soulseek stats for charting."""
    import time
    from backend.models.stats import SoulseekSnapshot
    from datetime import timedelta

    _log = logging.getLogger(__name__)
    await asyncio.sleep(30)  # wait for client to initialize

    while True:
        try:
            from backend.soulseek import get_client
            client = get_client()
            if client and client.logged_in:
                transfers = client.transfers.get_all_transfers()
                active = sum(1 for t in transfers if t.get("state") in ("transferring", "connected"))
                queued = sum(1 for t in transfers if t.get("state") in ("requested", "queued"))
                completed = sum(1 for t in transfers if t.get("state") == "completed")
                failed = sum(1 for t in transfers if t.get("state") in ("failed", "denied"))
                total_bytes = sum(t.get("received_bytes", 0) for t in transfers)
                agg_speed = sum(t.get("speed", 0) for t in transfers if t.get("state") == "transferring")

                async with async_session() as session:
                    session.add(SoulseekSnapshot(
                        timestamp=datetime.utcnow(),
                        connected=True,
                        peers=len(client.peers),
                        active_transfers=active,
                        completed_transfers=completed,
                        failed_transfers=failed,
                        queued_transfers=queued,
                        bytes_transferred=total_bytes,
                        speed=round(agg_speed),
                        active_searches=len(client._search_events),
                    ))
                    # Prune old snapshots
                    cutoff = datetime.utcnow() - timedelta(hours=STATS_RETENTION_HOURS)
                    from sqlalchemy import delete
                    await session.execute(
                        delete(SoulseekSnapshot).where(SoulseekSnapshot.timestamp < cutoff)
                    )
                    await session.commit()
        except asyncio.CancelledError:
            return
        except Exception as e:
            _log.debug(f"Stats collection error: {e}")

        try:
            await asyncio.sleep(STATS_INTERVAL)
        except asyncio.CancelledError:
            return


async def _db_watch_loop():
    """Every 5 minutes, log connections open longer than db_watch.LONG_OPEN_S and any
    descriptor of a deleted WAL file (see backend/services/db_watch.py)."""
    from backend.services import db_watch
    while True:
        await asyncio.sleep(300)
        try:
            db_watch.report_long_open()
            deleted = db_watch.deleted_wal_fds()
            if deleted:
                logging.getLogger(__name__).error(
                    f"[db] this process holds {deleted} descriptor(s) of a deleted WAL file; "
                    "database queries fail until the service restarts")
        except Exception as e:
            logging.getLogger(__name__).debug(f"[db] watch failed: {e!r}")


async def _warm_new_releases_loop():
    """Keep the Discover -> New Releases cache warm so no request pays for it.

    The cold walk is deliberately paced to stay inside Deezer's rate limit (~50
    requests / 5s per IP, breaches returned as HTTP 200 with an error body), so
    it takes 15-20s. Warming on startup and re-warming shortly before the TTL
    lapses moves that cost off the request path entirely.

    Album details are memoised for the life of the process, so only the first
    pass is slow — later ones fetch just the chart entries not seen before.
    """
    import logging as _logging
    from backend.api.discovery import (
        _NEW_RELEASES_TTL_SECONDS,
        _get_new_releases_raw,
    )

    _log = _logging.getLogger(__name__)
    # Re-warm shy of the TTL so the cache never lapses between passes.
    interval = max(300, _NEW_RELEASES_TTL_SECONDS - 900)
    retry_interval = 600

    try:
        # Let startup work (DB init, Soulseek login) settle before hitting the net.
        await asyncio.sleep(20)
    except asyncio.CancelledError:
        return

    while True:
        delay = interval
        try:
            tracks, _fetched_at, error = await _get_new_releases_raw("US")
            if error:
                _log.warning(f"[new-releases] warm failed: {error}")
                delay = retry_interval
            else:
                _log.info(f"[new-releases] cache warmed — {len(tracks)} tracks")
        except asyncio.CancelledError:
            return
        except Exception as e:
            _log.warning(f"[new-releases] warm error: {e}")
            delay = retry_interval

        try:
            await asyncio.sleep(delay)
        except asyncio.CancelledError:
            return


async def _native_keepalive_loop():
    """Monitor the native Soulseek client and recover if it gets stuck logged out.
    ServerConnection already auto-reconnects with exponential backoff, so this only
    intervenes as a last resort: it logs while the client is down (observability)
    and, only after a sustained outage (built-in reconnect clearly stuck), does a
    full stop/start."""
    import logging as _logging
    _log = _logging.getLogger(__name__)
    if not get_settings().soulseek.username:
        return
    down_checks = 0
    last_forced = 0.0
    while True:
        await asyncio.sleep(120)
        try:
            import time as _time
            from backend import soulseek as _slsk
            from backend.soulseek import get_client, start_client, stop_client
            c = get_client()
            if c is not None and c.logged_in:
                down_checks = 0
                continue
            # A retry is already scheduled (startup retry loop, or the connection's own
            # reconnect loop): leave it alone. Forcing a restart on top of it sends
            # quick extra logins, and the server answers those by blocking our IP for
            # longer — that is how one throttle turned into an hours-long block.
            retry = getattr(_slsk, "_retry_task", None)
            recon = getattr(getattr(c, "server", None), "_reconnect_task", None) if c else None
            if (retry and not retry.done()) or (recon and not recon.done()):
                down_checks += 1
                if down_checks % 15 == 1:
                    _log.info(f"[soulseek] Not logged in; a backed-off retry is pending ({down_checks} checks)")
                continue
            down_checks += 1
            _log.warning(
                f"[soulseek] Native client not logged in ({down_checks} check(s)) — "
                f"built-in reconnect should be retrying"
            )
            # Last resort after ~16 min still down: the built-in backoff is stuck.
            if down_checks >= 8 and _time.monotonic() - last_forced > 3600:
                last_forced = _time.monotonic()
                _log.warning("[soulseek] Sustained outage — forcing client restart")
                try:
                    await stop_client()
                except Exception:
                    pass
                down_checks = 0
                try:
                    await start_client()
                except Exception as e:
                    _log.warning(f"[soulseek] Forced restart could not log in ({e!r}); backed-off retry continues")
                c2 = get_client()
                _log.info(f"[soulseek] Forced restart complete — logged_in={bool(c2 and c2.logged_in)}")
        except asyncio.CancelledError:
            return
        except Exception as e:
            _log.warning(f"[soulseek] keepalive error: {e}")


@asynccontextmanager


async def lifespan(app: FastAPI):
    await init_db()
    log = logging.getLogger(__name__)
    # No default account any more: an empty users table means the web UI shows first-run
    # setup (POST /api/auth/setup). The auth columns come from alembic revision q8r9s0t1u2v3,
    # which upgrade.sh does not run — say so loudly instead of failing on every request.
    try:
        async with engine.connect() as conn:
            user_cols = await conn.run_sync(lambda c: {col["name"] for col in sa_inspect(c).get_columns("users")})
        if "role" not in user_cols:
            log.error("AUTH SCHEMA MISSING: users.role does not exist — run `alembic upgrade head` on this "
                      "host now. Logins and user lookups fail until then (grace mode keeps /api usable).")
        else:
            async with async_session() as session:
                if (await session.execute(select(User.id).limit(1))).scalar_one_or_none() is None:
                    log.warning("No users yet — open the web UI to create the admin account")
    except Exception as e:
        log.error(f"Auth schema check failed: {e!r}")

    # Mark any stuck "running" jobs as failed (killed by restart)
    async with async_session() as session:
        from sqlalchemy import update, func
        from datetime import datetime
        stuck = await session.execute(
            update(Job)
            .where(Job.status.in_(["running", "pending"]))
            # The reason matters to the download pipeline: is_infra_error reads it as
            # "outcome unknown", so a restart never counts against a track.
            .values(status="failed", finished_at=datetime.utcnow(),
                    result=func.coalesce(Job.result, '{"error": "Interrupted by restart"}'))
        )
        if stuck.rowcount:
            await session.commit()
            log.info(f"Marked {stuck.rowcount} stuck jobs as failed on startup")

    # Reset stuck upgrade records (queued/downloading lost their background tasks on restart)
    async with async_session() as session:
        from backend.models.upgrade import TrackUpgrade
        stuck_upgrades = await session.execute(
            update(TrackUpgrade)
            .where(TrackUpgrade.status.in_(["queued", "downloading"]))
            .values(status="pending", attempts=0, updated_at=datetime.utcnow())
        )
        if stuck_upgrades.rowcount:
            await session.commit()
            log.info(f"Reset {stuck_upgrades.rowcount} stuck upgrades to pending on startup")

    if settings.soulseek.username:
        try:
            from backend.soulseek import start_client
            await start_client()
        except Exception as e:
            log.error(f"Failed to start native Soulseek client: {e}")

    # Start Soulseek stats collector (every 5 minutes)
    stats_task = asyncio.create_task(_collect_soulseek_stats_loop())
    # Keep the native Soulseek client logged in (reconnect on drop).
    keepalive_task = asyncio.create_task(_native_keepalive_loop())
    # Pre-warm Discover -> New Releases so no request pays the cold Deezer walk.
    warm_task = asyncio.create_task(_warm_new_releases_loop())
    # Log database connections that stay open, with the code that opened them.
    db_watch_task = asyncio.create_task(_db_watch_loop())
    # LAN discovery (mDNS + UDP probe) — zonik-web only; failures just log a warning.
    from backend.services.discovery import start_discovery, stop_discovery
    discovery_svc = await start_discovery()

    yield

    await stop_discovery(discovery_svc)

    stats_task.cancel()
    keepalive_task.cancel()
    warm_task.cancel()
    db_watch_task.cancel()
    for _t in (stats_task, keepalive_task, warm_task, db_watch_task):
        try:
            await _t
        except asyncio.CancelledError:
            pass

    # Stop native Soulseek client
    try:
        from backend.soulseek import stop_client
        await stop_client()
    except Exception as e:
        log.debug("Soulseek client shutdown error: %s", e)

    # Kill any lingering Essentia analysis workers
    try:
        from backend.services.analyzer import shutdown_analysis_pool
        shutdown_analysis_pool()
    except Exception as e:
        log.debug("Analysis pool shutdown error: %s", e)


settings = get_settings()

app = FastAPI(title="Zonik", version=_get_version(), lifespan=lifespan)

app.add_middleware(
    CORSMiddleware,
    allow_origins=settings.server.cors_origins,
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

# Rate limiting (applied after CORS)
if settings.server.rate_limit_rps > 0:
    from backend.middleware.rate_limit import RateLimiter
    app.add_middleware(
        RateLimiter,
        rate=settings.server.rate_limit_rps,
        burst=settings.server.rate_limit_burst,
    )

# Subsonic error 40 for unauthenticated /rest calls in enforce mode (raised by subsonic_gate).
@app.exception_handler(SubsonicAuthRequired)
async def _subsonic_auth_required(request: Request, _exc: SubsonicAuthRequired):
    return error_response(40, "Wrong username or password", request.query_params.get("f", "json"))


def _api(router, prefix: str, tag: str) -> None:
    """Mount an /api router behind the auth gate: caller resolution (grace or enforce),
    CSRF check for cookie writes, and the path policy in backend/auth/policy.py. Public
    routes (auth/login etc., pair, log upload) are exempted by that policy, not here."""
    app.include_router(router, prefix=prefix, tags=[tag], dependencies=[Depends(api_gate)])


# API routes
_api(auth_api.router, "/api/auth", "auth")
_api(tracks.router, "/api/tracks", "tracks")
_api(library.router, "/api/library", "library")
_api(favorites.router, "/api/favorites", "favorites")
_api(playlists.router, "/api/playlists", "playlists")
_api(jobs.router, "/api/jobs", "jobs")
_api(download.router, "/api/download", "download")
_api(download_attempts.router, "/api/download/attempts", "download-attempts")
_api(download_batches.router, "/api/download/batches", "download-batches")
_api(discovery.router, "/api/discovery", "discovery")
_api(analysis.router, "/api/analysis", "analysis")
_api(schedule.router, "/api/schedule", "schedule")
_api(config_api.router, "/api/config", "config")
_api(users.router, "/api/users", "users")
_api(map_api.router, "/api/map", "map")
_api(recommendations.router, "/api/recommendations", "recommendations")
_api(upgrades.router, "/api/upgrades", "upgrades")
_api(ai_search.router, "/api/search", "ai-search")
_api(catalog_api.router, "/api/search", "catalog")
_api(assistant.router, "/api/assistant", "assistant")
_api(playlist_import.router, "/api/playlists/import", "playlist-import")
_api(app_logs.router, "/api/logs", "logs")
_api(tv_visualizer.router, "/api/tv/visualizer", "tv-visualizer")
_api(tidy_api.router, "/api/tidy", "tidy")
_api(pair.router, "/api/pair", "pair")
_api(live.router, "/api/live", "live")
_api(attention.router, "/api/attention", "attention")
_api(ai_usage.router, "/api/ai-usage", "ai-usage")
_api(lyrics_api.router, "/api/lyrics", "lyrics")
# The websocket authenticates itself (backend.auth.resolve.websocket_allowed).
app.include_router(websocket.router, prefix="/api", tags=["websocket"])

# Subsonic API
app.include_router(subsonic_router, prefix="/rest")

# /app — redirect to the newest phone/TV APK.
#
# This pointed at Pr0zak/Zonik-mobile, which was archived when the repos merged in May 2026
# and whose last release is v1.8.0. Anything following this link — including a TV box being
# sideloaded because its own in-app updater chases that same archived repo — was handed a
# months-old build with no way forward.
#
# Releases now live on Pr0zak/Zonik, which also carries server-v* and legacy bare v* tags, so
# /releases/latest is the wrong call: it returns whichever release is newest overall and that
# is often a server one with no APK attached. Fetch the list and pick the highest app-v*.
# GitHub does not return the list in version order, so compare numerically rather than taking
# the first match.
@app.get("/app")
async def app_download():
    import httpx
    from fastapi.responses import RedirectResponse

    def _version_key(tag: str) -> tuple:
        parts = tag.removeprefix("app-v").split(".")
        return tuple(int(p) if p.isdigit() else 0 for p in (parts + ["0", "0", "0"])[:3])

    try:
        async with httpx.AsyncClient() as client:
            resp = await client.get(
                "https://api.github.com/repos/Pr0zak/Zonik/releases",
                headers={"Accept": "application/vnd.github+json"},
                params={"per_page": 30},
                timeout=10,
            )
            releases = [r for r in resp.json() if str(r.get("tag_name", "")).startswith("app-v")]
            for release in sorted(releases, key=lambda r: _version_key(r["tag_name"]), reverse=True):
                # The watch APK rides on the same release and shares the applicationId, so a
                # loose ".apk" match can hand a TV the Wear build.
                apk = next(
                    (a for a in release.get("assets", [])
                     if a["name"].endswith(".apk") and "wear" not in a["name"]),
                    None,
                )
                if apk:
                    return RedirectResponse(apk["browser_download_url"], status_code=302)
    except Exception:
        logging.getLogger(__name__).exception("/app: could not resolve the latest APK from GitHub")
    return RedirectResponse("https://github.com/Pr0zak/Zonik/releases", status_code=302)


# Serve frontend build in production
@app.get("/api/health", dependencies=[Depends(api_gate)])  # public in auth/policy.py
async def health():
    """Public. 200 when the database answers a query on a fresh connection and this process
    holds no deleted WAL file; 503 otherwise. Used by deploy/zonik-watchdog.sh."""
    from fastapi.responses import JSONResponse

    from backend.services import db_watch
    if _is_postgres():
        return {"ok": True}
    result = await db_watch.check()
    return JSONResponse(result, status_code=200 if result["ok"] else 503)


def _spa_file(build: Path, path: str) -> Path:
    """The file to serve for a page request: the one named inside the build folder, else
    index.html. The path comes from an unauthenticated request and can be absolute
    ("//etc/passwd") or climb out with "..", so anything that resolves outside is refused."""
    index = build / "index.html"
    try:
        root = build.resolve()
        file = (root / path).resolve()
        if file.is_relative_to(root) and file.is_file():
            return file
    except (OSError, ValueError, RuntimeError):  # over-long name, NUL byte, symlink loop
        pass
    return index


frontend_build = Path(__file__).parent.parent / "frontend" / "build"
if frontend_build.exists():
    from fastapi.responses import FileResponse

    app.mount("/_app", StaticFiles(directory=str(frontend_build / "_app")), name="frontend-assets")
    app.mount("/static", StaticFiles(directory=str(frontend_build)), name="frontend-static")

    @app.get("/{path:path}")
    async def serve_spa(path: str):
        """Serve SvelteKit SPA — return index.html for all non-API routes."""
        # "no-cache": the browser checks back each time (a cheap 304 via the ETag). Without it
        # browsers cached the page and tv-shaders.json for hours after a deploy, so new
        # effects and settings did not show up. The hashed files under /_app stay cacheable.
        headers = {"Cache-Control": "no-cache"}
        return FileResponse(_spa_file(frontend_build, path), headers=headers)
