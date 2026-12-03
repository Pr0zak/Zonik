"""Subsonic media endpoints: stream, download, getCoverArt."""
from __future__ import annotations

import asyncio
import logging
from pathlib import Path
from urllib.parse import quote

from fastapi import APIRouter, Request, Depends
from fastapi.responses import FileResponse, Response, StreamingResponse
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from backend.config import get_settings
from backend.database import get_db
from backend.models.track import Track
from backend.subsonic.responses import error_response

router = APIRouter()
log = logging.getLogger(__name__)


def _content_disposition(filename: str, *, inline: bool = True) -> str:
    """Build an RFC 6266 Content-Disposition header that survives non-ASCII filenames.

    HTTP/1.1 headers must be latin-1 encodable; track filenames with em-dashes,
    smart-quotes, etc. crash uvicorn's response encoder if put raw into the header.
    Fix: pair an ASCII fallback (best-effort) with `filename*=UTF-8''<percent-encoded>`.
    """
    disp = "inline" if inline else "attachment"
    ascii_fallback = filename.encode("ascii", "replace").decode("ascii").replace("?", "_")
    encoded = quote(filename, safe="")
    return f"{disp}; filename=\"{ascii_fallback}\"; filename*=UTF-8''{encoded}"

# Formats that don't need transcoding
PASSTHROUGH_FORMATS = {"mp3", "ogg", "opus", "aac", "m4a"}

TRANSCODE_CONTENT_TYPES = {
    "mp3": "audio/mpeg",
    "ogg": "audio/ogg",
    "opus": "audio/ogg",
    "aac": "audio/aac",
    "raw": "application/octet-stream",
}

# Concurrency limiter for ffmpeg processes
_transcode_semaphore: asyncio.Semaphore | None = None

# Per-cache-key locks: serialize concurrent requests for the same uncached
# transcode so we don't spawn duplicate ffmpeg processes both writing to the
# same .partial. Second arrival waits, then re-checks the cache and serves
# from disk if the first request finished.
_transcode_locks: dict[str, asyncio.Lock] = {}


def _get_transcode_semaphore() -> asyncio.Semaphore:
    global _transcode_semaphore
    if _transcode_semaphore is None:
        settings = get_settings()
        _transcode_semaphore = asyncio.Semaphore(settings.streaming.max_concurrent_transcodes)
    return _transcode_semaphore


def _get_transcode_lock(cache_key: str) -> asyncio.Lock:
    lock = _transcode_locks.get(cache_key)
    if lock is None:
        lock = asyncio.Lock()
        _transcode_locks[cache_key] = lock
    return lock


def _get_format(request: Request) -> str:
    return request.query_params.get("f", "json")


# ---------------------------------------------------------------------------
# Transcode cache helpers
# ---------------------------------------------------------------------------

def _transcode_cache_path(track_id: str, fmt: str, bitrate: int) -> Path:
    """Return the cache file path for a transcoded track."""
    settings = get_settings()
    cache_dir = Path(settings.streaming.transcode_cache_dir)
    cache_dir.mkdir(parents=True, exist_ok=True)
    return cache_dir / f"{track_id}_{fmt}_{bitrate}.{fmt}"


def _transcode_cache_hit(cache_path: Path, source_path: Path) -> bool:
    """Check if a valid cached transcode exists (newer than source)."""
    return (
        cache_path.exists()
        and cache_path.stat().st_size > 0
        and cache_path.stat().st_mtime >= source_path.stat().st_mtime
    )


def _evict_transcode_cache():
    """Delete oldest cached transcodes if total size exceeds limit."""
    settings = get_settings()
    cache_dir = Path(settings.streaming.transcode_cache_dir)
    if not cache_dir.exists():
        return
    max_bytes = settings.streaming.transcode_cache_max_mb * 1024 * 1024
    files = sorted(cache_dir.iterdir(), key=lambda f: f.stat().st_atime)
    total = sum(f.stat().st_size for f in files if f.is_file())
    for f in files:
        if total <= max_bytes:
            break
        if f.is_file():
            size = f.stat().st_size
            f.unlink(missing_ok=True)
            total -= size


# ---------------------------------------------------------------------------
# Cover art resize helper
# ---------------------------------------------------------------------------

def _get_resized_cover(source: Path, size: int) -> Path | None:
    """Resize cover art and cache the result. Returns cached path or None."""
    settings = get_settings()
    cache_dir = Path(settings.library.cover_cache_dir) / "resized"
    cache_dir.mkdir(parents=True, exist_ok=True)
    cached = cache_dir / f"{source.stem}_{size}.jpg"
    if cached.exists() and cached.stat().st_mtime >= source.stat().st_mtime:
        return cached
    try:
        from PIL import Image
        img = Image.open(source)
        img.thumbnail((size, size), Image.Resampling.LANCZOS)
        img = img.convert("RGB")
        img.save(cached, "JPEG", quality=85, optimize=True)
        return cached
    except Exception as e:
        log.warning(f"Cover resize failed: {e}")
        # Delete corrupt source file so it gets re-fetched on next scan
        if source.exists() and "cannot identify image file" in str(e):
            try:
                source.unlink()
                log.info(f"Deleted corrupt cover cache: {source.name}")
            except OSError:
                pass
        return None


# ---------------------------------------------------------------------------
# Stream endpoint
# ---------------------------------------------------------------------------

@router.head("/stream")
@router.head("/stream.view")
@router.get("/stream")
@router.get("/stream.view")
async def stream(request: Request, db: AsyncSession = Depends(get_db)):
    song_id = request.query_params.get("id")
    if not song_id:
        return error_response(10, "Missing id parameter", _get_format(request))

    result = await db.execute(select(Track).where(Track.id == song_id))
    track = result.scalar_one_or_none()
    if not track:
        return error_response(70, "Song not found", _get_format(request))

    settings = get_settings()
    file_path = Path(settings.library.music_dir) / track.file_path

    if not file_path.exists():
        return error_response(70, "File not found", _get_format(request))

    # Check if transcoding is requested
    max_bitrate = request.query_params.get("maxBitRate")
    transcode_format = request.query_params.get("format")
    estimate = request.query_params.get("estimateContentLength", "false") == "true"
    try:
        time_offset = max(0, int(request.query_params.get("timeOffset", 0)))
    except (ValueError, TypeError):
        time_offset = 0

    # Determine if we need to transcode
    needs_transcode = False
    target_format = "mp3"  # default transcode target
    target_bitrate = None

    if transcode_format and transcode_format != "raw":
        target_format = transcode_format
        needs_transcode = True

    if max_bitrate:
        try:
            target_bitrate = int(max_bitrate)
        except (ValueError, TypeError):
            target_bitrate = None
        if not target_bitrate or target_bitrate <= 0:
            target_bitrate = None
        track_kbps = (track.bitrate // 1000) if track.bitrate else 0
        if target_bitrate and track_kbps > target_bitrate:
            needs_transcode = True

    if time_offset > 0:
        needs_transcode = True

    # For lossless formats, always transcode if client requests it
    if track.suffix in ("flac", "wav", "alac", "aiff") and not needs_transcode:
        # Direct serve lossless - client can handle it
        pass

    if not needs_transcode:
        # Stream without Range support so the client can't replay a stale
        # Range (e.g. seek offset cached against a previous transcode bitrate)
        # against the original file and trigger 416. Mirrors the transcode-cache
        # path below.
        file_size = file_path.stat().st_size
        media_type = track.mime_type or "audio/mpeg"
        filename = file_path.name

        async def iterate_direct_file():
            with open(file_path, "rb") as f:
                while chunk := f.read(65536):
                    yield chunk

        if request.method == "HEAD":
            return Response(
                media_type=media_type,
                headers={
                    "Cache-Control": "private, max-age=86400",
                    "Accept-Ranges": "none",
                    "Content-Length": str(file_size),
                    "Content-Disposition": _content_disposition(filename),
                },
            )

        return StreamingResponse(
            iterate_direct_file(),
            media_type=media_type,
            headers={
                "Cache-Control": "private, max-age=86400",
                "Accept-Ranges": "none",
                "Content-Length": str(file_size),
                "Content-Disposition": _content_disposition(filename),
            },
        )

    # --- Transcoding path ---
    effective_bitrate = target_bitrate or 192
    content_type = TRANSCODE_CONTENT_TYPES.get(target_format, "audio/mpeg")

    def _serve_transcode_cache(cache_path: Path) -> StreamingResponse:
        """Serve a cached transcode file without range support.

        Uses StreamingResponse instead of FileResponse to avoid Starlette's
        built-in range handling, which causes 416 errors when clients send
        Range headers based on stale estimateContentLength values.
        """
        file_size = cache_path.stat().st_size

        async def iterate_file():
            with open(cache_path, "rb") as f:
                while chunk := f.read(65536):
                    yield chunk

        return StreamingResponse(
            iterate_file(),
            media_type=content_type,
            headers={
                "Cache-Control": "private, max-age=86400",
                "Accept-Ranges": "none",
                "Content-Length": str(file_size),
                "Content-Disposition": _content_disposition(f"{file_path.stem}.{target_format}"),
            },
        )

    # Check transcode cache (skip for timeOffset seeks)
    if time_offset == 0:
        cache_path = _transcode_cache_path(track.id, target_format, effective_bitrate)
        if _transcode_cache_hit(cache_path, file_path):
            return _serve_transcode_cache(cache_path)

    # Build estimated content-length for HEAD or estimateContentLength
    estimated_bytes = None
    if track.duration_seconds and effective_bitrate:
        remaining = track.duration_seconds - time_offset if time_offset > 0 else track.duration_seconds
        if remaining > 0:
            estimated_bytes = int((remaining * effective_bitrate * 1000) / 8)

    # HEAD request — return headers only, no ffmpeg.
    # Omit Content-Length: the bitrate-based estimate often differs from the
    # actual transcode size, and a wrong Content-Length here causes clients to
    # truncate playback or send mismatched Range requests on a follow-up GET.
    if request.method == "HEAD":
        headers: dict[str, str] = {
            "Cache-Control": "private, max-age=86400",
            "Accept-Ranges": "none",
        }
        return Response(media_type=content_type, headers=headers)

    # Build ffmpeg command. Output goes to stdout ("-") below so we can tee
    # bytes to both the HTTP response and the persistent cache as they flow.
    cmd = ["ffmpeg", "-fflags", "+flush_packets", "-threads", "1"]
    if time_offset > 0:
        cmd.extend(["-ss", str(time_offset)])
    cmd.extend(["-i", str(file_path)])

    if target_format == "mp3":
        cmd.extend(["-f", "mp3", "-c:a", "libmp3lame"])
        if target_bitrate:
            cmd.extend(["-b:a", f"{target_bitrate}k"])
        else:
            cmd.extend(["-b:a", "192k"])
    elif target_format == "ogg":
        cmd.extend(["-f", "ogg", "-c:a", "libvorbis"])
        if target_bitrate:
            cmd.extend(["-b:a", f"{target_bitrate}k"])
    elif target_format == "opus":
        cmd.extend(["-f", "ogg", "-c:a", "libopus"])
        if target_bitrate:
            cmd.extend(["-b:a", f"{target_bitrate}k"])
    elif target_format == "aac":
        cmd.extend(["-f", "adts", "-c:a", "aac"])
        if target_bitrate:
            cmd.extend(["-b:a", f"{target_bitrate}k"])
    else:
        cmd.extend(["-f", "mp3", "-c:a", "libmp3lame", "-b:a", "192k"])

    cmd.extend(["-flush_packets", "1", "-vn"])

    # Pipe ffmpeg stdout straight to the client. First-byte latency drops from
    # full-transcode-time to ffmpeg startup + first chunk.
    stream_cmd = cmd + ["-"]

    response_headers: dict[str, str] = {
        "Cache-Control": "private, max-age=86400",
        "Accept-Ranges": "none",
    }

    # timeOffset > 0: stream-only (can't cache partial seeks).
    if time_offset > 0:
        if estimate and estimated_bytes:
            response_headers["Content-Length"] = str(estimated_bytes)

        async def generate_seek():
            async with _get_transcode_semaphore():
                process = await asyncio.create_subprocess_exec(
                    *stream_cmd,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.PIPE,
                )
                try:
                    while True:
                        chunk = await process.stdout.read(65536)
                        if not chunk:
                            break
                        yield chunk
                finally:
                    if process.returncode is None:
                        process.kill()
                    await process.wait()
                    if process.returncode and process.returncode != 0:
                        stderr_out = await process.stderr.read()
                        log.warning(
                            f"ffmpeg exited {process.returncode} for {file_path.name}: "
                            f"{stderr_out.decode(errors='replace')[-500:]}"
                        )

        return StreamingResponse(generate_seek(), media_type=content_type, headers=response_headers)

    # time_offset == 0: tee ffmpeg stdout into the persistent cache as we go.
    cache_path = _transcode_cache_path(track.id, target_format, effective_bitrate)
    cache_path.parent.mkdir(parents=True, exist_ok=True)
    cache_key = f"{track.id}_{target_format}_{effective_bitrate}"
    # .partial sits next to the final file so the rename is on the same fs (atomic).
    partial_path = cache_path.with_suffix(cache_path.suffix + ".partial")
    response_headers["Content-Disposition"] = _content_disposition(
        f"{file_path.stem}.{target_format}"
    )

    async def generate():
        async with _get_transcode_lock(cache_key):
            # Re-check the cache inside the lock: a concurrent request that
            # arrived just ahead of us may have already populated it.
            if _transcode_cache_hit(cache_path, file_path):
                with open(cache_path, "rb") as f:
                    while chunk := f.read(65536):
                        yield chunk
                return

            async with _get_transcode_semaphore():
                process = await asyncio.create_subprocess_exec(
                    *stream_cmd,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.PIPE,
                )
                partial_file = open(partial_path, "wb")
                completed = False
                try:
                    while True:
                        chunk = await process.stdout.read(65536)
                        if not chunk:
                            break
                        partial_file.write(chunk)
                        yield chunk
                    await process.wait()
                    if process.returncode == 0:
                        completed = True
                finally:
                    # On client disconnect we land here mid-yield with the generator
                    # being closed. Cancel ffmpeg and discard the .partial: cheaper
                    # to re-transcode on the next request than risk publishing a
                    # truncated file. Same path covers ffmpeg failure / empty output.
                    partial_file.close()
                    if process.returncode is None:
                        process.kill()
                        await process.wait()
                    if completed and partial_path.exists() and partial_path.stat().st_size > 0:
                        # Atomic publish: rename .partial → final cache path so
                        # concurrent readers never observe a half-written file.
                        partial_path.replace(cache_path)
                        _evict_transcode_cache()
                    else:
                        partial_path.unlink(missing_ok=True)
                        if process.returncode and process.returncode != 0:
                            stderr_out = await process.stderr.read()
                            log.warning(
                                f"ffmpeg exited {process.returncode} for {file_path.name}: "
                                f"{stderr_out.decode(errors='replace')[-500:]}"
                            )

    return StreamingResponse(generate(), media_type=content_type, headers=response_headers)


# ---------------------------------------------------------------------------
# Download endpoint
# ---------------------------------------------------------------------------

@router.head("/download")
@router.head("/download.view")
@router.get("/download")
@router.get("/download.view")
async def download(request: Request, db: AsyncSession = Depends(get_db)):
    """Download always serves original file (no transcoding)."""
    song_id = request.query_params.get("id")
    if not song_id:
        return error_response(10, "Missing id parameter", _get_format(request))

    result = await db.execute(select(Track).where(Track.id == song_id))
    track = result.scalar_one_or_none()
    if not track:
        return error_response(70, "Song not found", _get_format(request))

    settings = get_settings()
    file_path = Path(settings.library.music_dir) / track.file_path

    if not file_path.exists():
        return error_response(70, "File not found", _get_format(request))

    return FileResponse(
        path=str(file_path),
        media_type=track.mime_type or "audio/mpeg",
        filename=file_path.name,
        headers={"Cache-Control": "private, max-age=86400"},
    )


# ---------------------------------------------------------------------------
# Cover art endpoint
# ---------------------------------------------------------------------------

_ARTIST_IMAGE_MAX = 8 * 1024 * 1024
_artist_image_locks: dict[str, asyncio.Lock] = {}


async def _artist_image(artist_id: str, url: str) -> Path | None:
    """The artist's picture (a remote URL from enrichment), fetched once into the cover cache.
    Only http(s) and image responses under 8 MB are kept; failures leave nothing behind."""
    if not url.lower().startswith(("https://", "http://")):
        return None
    safe = "".join(c for c in artist_id if c.isalnum() or c in "-_")
    if not safe:
        return None
    cache_dir = Path(get_settings().library.cover_cache_dir) / "artists"
    def cached() -> Path | None:
        for ext in (".jpg", ".png", ".webp"):
            p = cache_dir / f"{safe}{ext}"
            if p.exists() and p.stat().st_size > 0:
                return p
        return None

    if (hit := cached()) is not None:
        return hit
    lock = _artist_image_locks.setdefault(safe, asyncio.Lock())
    async with lock:
        if (hit := cached()) is not None:
            return hit
        import httpx
        try:
            async with httpx.AsyncClient(timeout=10, follow_redirects=True) as client:
                r = await client.get(url, headers={"User-Agent": "Zonik"})
            if r.status_code != 200 or not r.headers.get("content-type", "").startswith("image/") \
                    or len(r.content) > _ARTIST_IMAGE_MAX or not r.content:
                return None
            ctype = r.headers["content-type"].split(";")[0].strip().lower()
            path = cache_dir / (safe + {"image/png": ".png", "image/webp": ".webp"}.get(ctype, ".jpg"))
            cache_dir.mkdir(parents=True, exist_ok=True)
            tmp = path.with_suffix(".part")
            tmp.write_bytes(r.content)
            tmp.replace(path)
            return path
        except Exception as e:
            log.debug("artist image fetch failed for %s: %s", artist_id, e)
            return None
        finally:
            _artist_image_locks.pop(safe, None)


@router.head("/getCoverArt")
@router.head("/getCoverArt.view")
@router.get("/getCoverArt")
@router.get("/getCoverArt.view")
async def get_cover_art(request: Request, db: AsyncSession = Depends(get_db)):
    cover_id = request.query_params.get("id")
    if not cover_id:
        return error_response(10, "Missing id parameter", _get_format(request))

    # Parse optional size parameter for resizing
    size_param = request.query_params.get("size")
    target_size = None
    if size_param:
        try:
            target_size = min(int(size_param), 1200)
            if target_size <= 0:
                target_size = None
        except (ValueError, TypeError):
            pass

    _cover_cache = {"Cache-Control": "public, max-age=604800"}

    def _serve_cover(source_path: Path) -> FileResponse | None:
        """Serve cover art, optionally resized. Returns None if file missing/corrupt."""
        if target_size:
            resized = _get_resized_cover(source_path, target_size)
            if resized and resized.exists():
                return FileResponse(path=str(resized), media_type="image/jpeg", headers=_cover_cache)
        # Source may have been deleted by _get_resized_cover (corrupt file cleanup)
        if not source_path.exists():
            return None
        media_type = "image/jpeg"
        if source_path.suffix.lower() == ".png":
            media_type = "image/png"
        elif source_path.suffix.lower() == ".webp":
            media_type = "image/webp"
        return FileResponse(path=str(source_path), media_type=media_type, headers=_cover_cache)

    # A path id is only honoured inside the cover cache. Before, any existing path was served,
    # so a signed-in account could read zonik.toml or the database through this endpoint.
    if "/" in cover_id or "\\" in cover_id:
        try:
            cache_root = Path(get_settings().library.cover_cache_dir).resolve()
            cover_path = Path(cover_id).resolve()
            if cover_path.is_relative_to(cache_root) and cover_path.is_file():
                resp = _serve_cover(cover_path)
                if resp:
                    return resp
        except (OSError, ValueError):
            pass

    # Try to find track/album cover
    result = await db.execute(select(Track).where(Track.id == cover_id))
    track = result.scalar_one_or_none()
    if track and track.cover_art_path:
        path = Path(track.cover_art_path)
        if path.exists():
            resp = _serve_cover(path)
            if resp:
                return resp

    from backend.models.album import Album
    result = await db.execute(select(Album).where(Album.id == cover_id))
    album = result.scalar_one_or_none()
    if album and album.cover_art_path:
        path = Path(album.cover_art_path)
        if path.exists():
            resp = _serve_cover(path)
            if resp:
                return resp

    # Artist entries carry their own id as coverArt when enrichment found a picture.
    from backend.models.artist import Artist
    result = await db.execute(select(Artist).where(Artist.id == cover_id))
    artist = result.scalar_one_or_none()
    if artist and artist.image_url:
        path = await _artist_image(artist.id, artist.image_url)
        if path is not None:
            resp = _serve_cover(path)
            if resp:
                return resp

    # Return 1x1 transparent pixel as fallback
    return Response(
        content=b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01\x08\x06\x00\x00\x00\x1f\x15\xc4\x89\x00\x00\x00\nIDATx\x9cc\x00\x01\x00\x00\x05\x00\x01\r\n\xb4\x00\x00\x00\x00IEND\xaeB`\x82",
        media_type="image/png",
        headers=_cover_cache,
    )
