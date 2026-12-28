"""Audio analysis service using Essentia for BPM, key, energy, danceability."""
from __future__ import annotations

import logging
import multiprocessing
import os
import signal
from concurrent.futures import ProcessPoolExecutor
from concurrent.futures.process import BrokenProcessPool
from pathlib import Path

from backend.config import get_settings

log = logging.getLogger(__name__)


# Formats Essentia MonoLoader can decode (via FFmpeg/libav internally).
# .opus is converted to temp .wav via ffmpeg before analysis (MonoLoader segfaults on opus).
ESSENTIA_SUPPORTED_EXTENSIONS = {".mp3", ".flac", ".wav", ".ogg", ".m4a", ".aac", ".wma", ".aiff", ".alac", ".opus"}

# Formats that need ffmpeg pre-conversion (Essentia can't load directly)
_NEEDS_CONVERSION = {".opus"}

# ProcessPoolExecutor for CPU-bound Essentia work — true parallelism across cores.
# Workers = CPU count - 1 (leave one core for the event loop / HTTP serving).
_analysis_pool: ProcessPoolExecutor | None = None

# Essentia never gives all its memory back: one worker left running for 4.5 days (about 3,800
# songs) reached 2 GB and starved the container on 2026-12-27. So the worker is replaced after
# this many songs. ProcessPoolExecutor's own max_tasks_per_child can hang on Python 3.11.
SONGS_PER_WORKER = 100
_songs_taken = 0


def _lower_priority():
    """Set worker process to low CPU priority (nice 15)."""
    os.nice(15)


def _noop():
    return None


def get_analysis_pool() -> ProcessPoolExecutor:
    global _analysis_pool
    if _analysis_pool is None:
        workers = max(1, (os.cpu_count() or 2) - 1)
        # "spawn", not the default fork: a forked child inherits this process's open SQLite
        # descriptors, which SQLite does not support (see backend/services/db_watch.py).
        _analysis_pool = ProcessPoolExecutor(
            max_workers=workers, initializer=_lower_priority,
            mp_context=multiprocessing.get_context("spawn"),
        )
        log.info(f"Analysis pool: {workers} worker(s), nice 15")
    return _analysis_pool


def _pool_for_song() -> ProcessPoolExecutor:
    """The pool to analyse one song in; a fresh one once the current has had its share.

    The old pool finishes the songs it already holds, then its worker exits."""
    global _analysis_pool, _songs_taken
    if _analysis_pool is not None and _songs_taken >= SONGS_PER_WORKER:
        old, _analysis_pool = _analysis_pool, None
        # shutdown() drops the pool's list of processes; keep it, so that a song that hangs in
        # the old pool can still be killed.
        old.retired_processes = dict(getattr(old, "_processes", None) or {})
        old.shutdown(wait=False)
        log.info(f"Analysis worker replaced after {_songs_taken} songs")
    if _analysis_pool is None:
        _songs_taken = 0
    _songs_taken += 1
    return get_analysis_pool()


def _kill_pool_workers(pool: ProcessPoolExecutor):
    """Forcibly kill all worker processes in a pool.

    shutdown(wait=False) only initiates graceful shutdown — workers stuck in
    CPU-bound C code (Essentia) ignore it and become orphaned processes
    spinning at 100% CPU forever.  SIGKILL is the only reliable way to stop them.
    """
    # _processes is an internal dict {pid: Process} — stable across Python 3.9+
    procs = getattr(pool, "_processes", None) or getattr(pool, "retired_processes", None)
    if not procs:
        return
    for pid, proc in list(procs.items()):
        if not proc.is_alive():
            continue  # its pid may belong to something else by now
        try:
            os.kill(pid, signal.SIGKILL)
            log.info(f"Killed hung analysis worker pid={pid}")
        except OSError:
            pass  # already dead


def _reset_analysis_pool(broken: ProcessPoolExecutor):
    """Destroy the broken pool, and create a fresh one if it was still the current pool."""
    global _analysis_pool
    _kill_pool_workers(broken)
    try:
        broken.shutdown(wait=False, cancel_futures=True)
    except Exception:
        pass
    if _analysis_pool is broken:
        _analysis_pool = None
    log.warning("Analysis pool reset after worker crash")
    return get_analysis_pool()


def shutdown_analysis_pool():
    """Clean shutdown — kill workers and release the pool. Called on app exit."""
    global _analysis_pool
    if _analysis_pool is not None:
        _kill_pool_workers(_analysis_pool)
        try:
            _analysis_pool.shutdown(wait=False, cancel_futures=True)
        except Exception:
            pass
        _analysis_pool = None
        log.info("Analysis pool shut down")


# A file is held in memory whole while it's analysed. An 80-minute podcast took more than the
# container has, so a long file is judged by its middle 15 minutes.
LONG_FILE_SECONDS = 20 * 60
LONG_FILE_SAMPLE_SECONDS = 15 * 60


def _excerpt_args(abs_path: Path) -> list[str]:
    """ffmpeg input options that pick the middle of a long file; empty for any other."""
    try:
        import mutagen
        length = float(mutagen.File(str(abs_path)).info.length)
    except Exception:
        return []
    if length <= LONG_FILE_SECONDS:
        return []
    return ["-ss", str(int((length - LONG_FILE_SAMPLE_SECONDS) / 2)), "-t", str(LONG_FILE_SAMPLE_SECONDS)]


def _pre_validate(abs_path: Path) -> str | None:
    """Quick validation before sending to Essentia. Returns error string or None."""
    try:
        import mutagen
        f = mutagen.File(str(abs_path))
        if f is None:
            return "mutagen could not identify file"
        info = f.info
        channels = getattr(info, "channels", None)
        if channels is not None and channels > 2:
            return f"unsupported channel count: {channels}"
    except Exception:
        pass  # If mutagen fails, let Essentia try anyway
    return None


def analyze_track(file_path: str) -> dict | None:
    """Analyze an audio file with Essentia. Returns analysis dict or None.

    This runs in a process worker since Essentia is CPU-bound.
    """
    settings = get_settings()
    if not settings.analysis.enable_essentia:
        return None

    abs_path = Path(settings.library.music_dir) / file_path
    if not abs_path.exists():
        return None

    ext = abs_path.suffix.lower()
    if ext not in ESSENTIA_SUPPORTED_EXTENSIONS:
        return None

    # Pre-validate to catch known crash triggers before Essentia
    error = _pre_validate(abs_path)
    if error:
        logging.getLogger(__name__).warning(f"Skipping {file_path}: {error}")
        return None

    # Convert opus (and other unsupported codecs) to temp wav via ffmpeg
    tmp_wav = None
    analysis_path = abs_path
    excerpt = _excerpt_args(abs_path)
    if ext in _NEEDS_CONVERSION or excerpt:
        import subprocess
        import tempfile
        try:
            tmp_fd, tmp_path = tempfile.mkstemp(suffix=".wav")
            os.close(tmp_fd)
            tmp_wav = Path(tmp_path)
            result = subprocess.run(
                ["ffmpeg", "-y", *excerpt, "-i", str(abs_path), "-ar", "44100", "-ac", "1", str(tmp_wav)],
                capture_output=True, timeout=30,
            )
            if result.returncode != 0 or not tmp_wav.exists() or tmp_wav.stat().st_size == 0:
                logging.getLogger(__name__).warning(f"ffmpeg conversion failed for {file_path}")
                tmp_wav.unlink(missing_ok=True)
                return None
            analysis_path = tmp_wav
        except subprocess.TimeoutExpired:
            logging.getLogger(__name__).warning(f"ffmpeg conversion timed out for {file_path}")
            if tmp_wav:
                tmp_wav.unlink(missing_ok=True)
            return None
        except Exception as e:
            logging.getLogger(__name__).warning(f"ffmpeg conversion error for {file_path}: {e}")
            if tmp_wav:
                tmp_wav.unlink(missing_ok=True)
            return None

    try:
        import essentia
        import essentia.standard as es

        audio = es.MonoLoader(filename=str(analysis_path), sampleRate=44100)()

        # BPM
        rhythm_extractor = es.RhythmExtractor2013(method="multifeature")
        bpm, beats, beats_confidence, _, beats_intervals = rhythm_extractor(audio)

        # Key
        key_extractor = es.KeyExtractor()
        key, scale, key_strength = key_extractor(audio)

        # Energy
        energy = es.Energy()(audio)
        rms = es.RMS()(audio)
        energy_normalized = min(1.0, rms * 10)

        # Danceability
        danceability_extractor = es.Danceability()
        danceability, _ = danceability_extractor(audio)

        # Loudness (ReplayGain)
        replay_gain = es.ReplayGain()(audio)

        result = {
            "bpm": round(bpm, 1),
            "key": key,
            "scale": scale,
            "energy": round(energy_normalized, 3),
            "danceability": round(danceability, 3),
            "loudness": round(replay_gain, 2),
        }
        return result

    except ImportError:
        return None
    except Exception as e:
        logging.getLogger(__name__).error(f"Analysis failed for {file_path}: {e}")
        return None
    finally:
        if tmp_wav:
            tmp_wav.unlink(missing_ok=True)


async def analyze_track_async(file_path: str) -> dict | None:
    """Async wrapper — runs Essentia in a separate process for true parallelism.

    If a worker process segfaults (BrokenProcessPool) or times out, recreates
    the pool and returns None for this track so the job can continue.
    Timeouts reset the pool because hung workers block the entire pool queue.
    """
    import asyncio
    loop = asyncio.get_event_loop()
    pool = _pool_for_song()
    try:
        return await asyncio.wait_for(
            loop.run_in_executor(pool, analyze_track, file_path),
            timeout=120,
        )
    except BrokenProcessPool:
        log.error(f"Worker crashed analyzing {file_path} — resetting pool")
        _reset_analysis_pool(pool)
        return None
    except asyncio.TimeoutError:
        log.warning(f"Analysis timed out (120s) for {file_path} — resetting pool")
        _reset_analysis_pool(pool)
        return None
    except Exception as e:
        log.warning(f"Analysis async error for {file_path}: {e}")
        # Check if pool is still usable
        try:
            pool.submit(_noop)
        except BrokenProcessPool:
            _reset_analysis_pool(pool)
        return None
