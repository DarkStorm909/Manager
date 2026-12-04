"""HTTP + WebSocket API, and the static UI.

Design constraints that shaped this file:

* The server is bound to loopback by default. A downloader that accepts arbitrary
  URLs is a server-side request forgery engine, so it must not be exposed.
* Every mutating request is checked against a Host/Origin allowlist (DNS
  rebinding) and, for browser calls, a custom header that a cross-site form
  cannot set. This makes the local API safe even though it has no login.
* File access is confined to the download directory, verified after resolution
  so symlinks cannot escape it.
"""

from __future__ import annotations

import argparse
import asyncio
import contextlib
import ipaddress
import json
import logging
import os
import platform
import shutil
import socket
import sys
import time
from collections.abc import AsyncIterator
from pathlib import Path
from typing import Any
from urllib.parse import unquote, urlparse

import yt_dlp
from fastapi import FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

from .config import Settings, missing_tools, settings
from .queue import (
    HTTP_URL_RE,
    Queue,
    _filename_from_disposition,
    _sanitize_filename,
    human_size,
    is_media_url,
    verdict,
)
from .store import Store

log = logging.getLogger("kestrel")

STATIC_DIR = Path(__file__).parent / "static"
MEDIA_EXTS = {
    ".mp4", ".mkv", ".webm", ".mov", ".avi", ".m4v", ".mp3", ".m4a", ".opus",
    ".flac", ".wav", ".ogg", ".aac", ".gif", ".jpg", ".jpeg", ".png", ".webp",
}

store = Store(settings.db_path)
queue = Queue(store, settings)


# --------------------------------------------------------------------------- #
# Request models
# --------------------------------------------------------------------------- #
class AddRequest(BaseModel):
    target: str = Field(default="", max_length=4096)
    quality: str | None = None
    audio_only: bool = False
    playlist: bool = False
    kind: str | None = None
    force_engine: str | None = None
    torrent_b64: str | None = Field(default=None, max_length=16_000_000)
    title: str | None = Field(default=None, max_length=300)
    download_dir: str | None = Field(default=None, max_length=1024)
    mirrors: list[str] | None = Field(default=None, max_length=32)


class SettingsRequest(BaseModel):
    max_speed: str | None = None
    max_concurrent: int | None = Field(default=None, ge=1, le=20)
    split: int | None = Field(default=None, ge=1, le=32)
    quality: str | None = None
    container: str | None = None
    download_dir: str | None = None
    cookies_from_browser: str | None = None
    cookies_file: str | None = None


# --------------------------------------------------------------------------- #
# Security helpers
# --------------------------------------------------------------------------- #
LOOPBACK_NAMES = {
    "127.0.0.1",
    "localhost",
    "::1",
    "testserver",  # in-process test client
}
REQUIRED_HEADER = "x-kestrel"


def _local_names() -> set[str]:
    """extra hostnames that resolve to this machine.

    Opening the UI at http://<hostname>.local:8777 is a normal thing to do, and
    it must not be blocked by the Host check. Cached because gethostname is cheap
    but this is called on every request.
    """
    cached = getattr(_local_names, "_cache", None)
    if cached is not None:
        return cached
    names = set(LOOPBACK_NAMES)
    for extra in os.getenv("KESTREL_ALLOWED_HOSTS", "").split(","):
        if extra.strip():
            names.add(extra.strip().lower())
    try:
        host = socket.gethostname().lower()
        names.add(host)
        names.add(f"{host}.local")
        # A dotted FQDN's short form is also the same machine.
        names.add(host.split(".")[0])
    except OSError:
        pass
    _local_names._cache = names  # type: ignore[attr-defined]
    return names


def _extract_hostname(host: str) -> str:
    value = host.strip()
    if not value:
        return ""
    if value.startswith("["):
        end = value.find("]")
        if end == -1:
            return ""
        rest = value[end + 1 :]
        if rest and not (rest.startswith(":") and rest[1:].isdigit()):
            return ""
        return value[1:end].lower()
    if value.count(":") == 1:
        name, port = value.rsplit(":", 1)
        if port.isdigit():
            return name.lower()
    return value.lower()


def _host_allowed(host: str | None) -> bool:
    if not host:
        return False
    name = _extract_hostname(host)
    if not name:
        return False
    if name in _local_names():
        return True
    if settings.allow_remote:
        return True
    try:
        return ipaddress.ip_address(name).is_loopback
    except ValueError:
        return False


def _origin_allowed(origin: str | None) -> bool:
    if origin is None:
        return True  # same-origin or non-browser client; Host is still checked
    parsed = urlparse(origin)
    return _host_allowed(parsed.netloc)


def guard(request: Request) -> None:
    """Reject requests that could not have come from our own UI."""
    if not _host_allowed(request.headers.get("host")):
        raise HTTPException(status_code=421, detail="Host not allowed.")
    if not _origin_allowed(request.headers.get("origin")):
        raise HTTPException(status_code=403, detail="Origin not allowed.")
    if request.method in {"POST", "PATCH", "DELETE"} and not request.headers.get(
        REQUIRED_HEADER
    ):
        raise HTTPException(status_code=403, detail="Missing client header.")


def in_download_dir(raw: str) -> Path:
    """Resolve a path and prove it is inside the download directory."""
    root = settings.download_dir.resolve()
    candidate = Path(unquote(raw))
    if not candidate.is_absolute():
        candidate = root / candidate
    resolved = candidate.resolve()
    if resolved != root and root not in resolved.parents:
        raise HTTPException(status_code=403, detail="Path is outside the download folder.")
    if not resolved.exists():
        raise HTTPException(status_code=404, detail="File not found.")
    return resolved


def _state_payload(stats: dict[str, Any]) -> dict[str, Any]:
    snapshot = queue.snapshot()
    snapshot["stats"] = stats
    snapshot["settings"] = {
        "max_speed": settings.max_overall_speed,
        "max_concurrent": settings.max_concurrent,
        "split": settings.split,
        "quality": settings.media_quality,
        "container": settings.media_container,
        "download_dir": str(settings.download_dir),
        "allow_remote": settings.allow_remote,
        "cookies_from_browser": settings.cookies_from_browser,
        "cookies_file": settings.cookies_file,
    }
    return snapshot


# --------------------------------------------------------------------------- #
# Live updates
# --------------------------------------------------------------------------- #
class Hub:
    """Single-loop fan-out of queue snapshots to connected browsers."""

    def __init__(self) -> None:
        self.clients: set[WebSocket] = set()
        self._task: asyncio.Task[None] | None = None

    def ensure_loop(self) -> None:
        if self._task is None or self._task.done():
            self._task = asyncio.create_task(self._loop())

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await self._task
            self._task = None

    async def current_payload(self) -> str:
        stats = await queue.global_stats()
        snapshot = _state_payload(stats)
        snapshot["t"] = round(time.time(), 3)
        return json.dumps(snapshot)

    async def broadcast(self, payload: str) -> None:
        dead: list[WebSocket] = []
        for client in list(self.clients):
            try:
                await client.send_text(payload)
            except Exception:  # noqa: BLE001
                dead.append(client)
        for client in dead:
            self.clients.discard(client)

    async def _loop(self) -> None:
        while self.clients:
            try:
                payload = await self.current_payload()
                await self.broadcast(payload)
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001
                log.debug("hub broadcast failed: %s", exc)
            await asyncio.sleep(1.0)


hub = Hub()


# --------------------------------------------------------------------------- #
# App
# --------------------------------------------------------------------------- #
@contextlib.asynccontextmanager
async def lifespan(_: FastAPI) -> AsyncIterator[None]:
    try:
        await queue.start()
    except Exception as exc:  # noqa: BLE001
        log.exception("queue failed to start")
        queue.startup_error = str(exc)
    yield
    await hub.stop()
    await queue.stop()
    store.close()


app = FastAPI(title="Kestrel", version="2.0.0", lifespan=lifespan)


@app.middleware("http")
async def no_store(request: Request, call_next: Any) -> Any:
    response = await call_next(request)
    response.headers["Cache-Control"] = "no-store"
    response.headers["X-Content-Type-Options"] = "nosniff"
    return response


@app.get("/api/health")
async def health(request: Request) -> dict[str, Any]:
    guard(request)
    tools = {
        name: bool(Settings.find_tool(name)) for name in ("aria2c", "ffmpeg", "yt-dlp")
    }
    return {
        "ok": bool(queue.ready),
        "missing": missing_tools(),
        "tools": tools,
        "download_dir": str(settings.download_dir),
        "state_dir": str(settings.state_dir),
        "yt_dlp": yt_dlp.version.__version__,
        "python": platform.python_version(),
        "allow_remote": settings.allow_remote,
        "startup_error": queue.startup_error,
    }


def _frame_ancestors() -> str:
    """Origins permitted to embed the UI in an iframe.

    Defaults to self plus loopback, which is what a local preview page needs.

    A hosted preview (for example a sandbox proxy serving the app at
    https://<port>-<id>.e2b.app) is a different origin, so the browser will
    refuse to frame the app and the preview simply goes blank while the server
    itself looks perfectly healthy. Set KESTREL_FRAME_ANCESTORS to the origin(s)
    that must be allowed, space separated:

        KESTREL_FRAME_ANCESTORS="https://*.e2b.app"

    Kept opt-in rather than defaulting to https: so that an app exposing a LAN
    server cannot be framed by any random site by accident.
    """
    extra = [
        origin.strip()
        for origin in os.getenv("KESTREL_FRAME_ANCESTORS", "").split()
        if origin.strip()
    ]
    parts = ["'self'", "http://localhost:*", "http://127.0.0.1:*", *extra]
    return " ".join(dict.fromkeys(parts))


@app.middleware("http")
async def security_headers(request: Request, call_next: Any) -> Any:
    """CSP and friends. Nothing external is needed beyond an opt-in frame origin."""
    response = await call_next(request)
    # X-Frame-Options is intentionally not set to DENY: it cannot express an
    # allow-list and would override the CSP frame-ancestors directive.
    response.headers.setdefault(
        "Content-Security-Policy",
        "default-src 'self'; img-src 'self' data: https:; "
        "style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; "
        "connect-src 'self' ws: wss:; media-src 'self' blob:; "
        "object-src 'none'; base-uri 'none'; "
        f"frame-ancestors {_frame_ancestors()}",
    )
    response.headers.setdefault("Referrer-Policy", "no-referrer")
    return response


def _probe_metadata_sync(url: str) -> dict[str, Any]:
    """Fetch title, thumbnail, availability, resume support, and available heights for Confirm dialog."""
    info = verdict(url)
    is_bt = info.get("kind") in {"magnet", "torrent"}
    result: dict[str, Any] = {
        **info,
        "title": "",
        "thumbnail": None,
        "uploader": None,
        "duration": None,
        "size": None,
        "size_h": None,
        "qualities": ["best", "4320", "2160", "1440", "1080", "720", "480", "360"],
        "download_dir": str(settings.download_dir),
        "availability": "swarm_ready" if is_bt else "available",
        "availability_label": "Swarm Ready (DHT + Trackers)" if is_bt else "Available Online",
        "resumable": True,
        "resume_label": "Resume Supported (Pieces)" if is_bt else "Resume Supported",
    }
    if not HTTP_URL_RE.match(url.strip()):
        result["title"] = queue._guess_title(url)
        return result

    parsed = urlparse(url.strip())
    host = (parsed.hostname or "").lower().strip("[]")
    if host in {"localhost", "127.0.0.1", "::1"}:
        result["title"] = queue._guess_title(url)
        return result

    # Try fast HTTP HEAD + Range check for direct files first
    if not is_media_url(url):
        import httpx

        try:
            with httpx.Client(follow_redirects=True, timeout=4.0) as client:
                resp = client.head(url)
                code = resp.status_code
                if code in {401, 403}:
                    result["availability"] = "login_required"
                    result["availability_label"] = f"Sign-In / Cookie Needed (HTTP {code})"
                elif code >= 400 and code != 405:
                    result["availability"] = "unavailable"
                    result["availability_label"] = f"Unavailable (HTTP {code})"
                    result["resumable"] = False
                    result["resume_label"] = "Resume Unavailable"
                    result["title"] = queue._guess_title(url)
                    return result

                ctype = (resp.headers.get("content-type") or "").lower()
                final_url = str(resp.url)
                accept_ranges = (resp.headers.get("accept-ranges") or "").lower()
                range_ok = "bytes" in accept_ranges
                if not range_ok and "none" not in accept_ranges and not is_media_url(final_url) and "text/html" not in ctype:
                    with contextlib.suppress(Exception), client.stream("GET", final_url, headers={"Range": "bytes=0-0"}) as r_stream:
                        if r_stream.status_code == 206 or r_stream.headers.get("content-range"):
                            range_ok = True

                if not is_media_url(final_url) and "text/html" not in ctype:
                    disp = _filename_from_disposition(resp.headers.get("content-disposition"))
                    clen = int(resp.headers.get("content-length") or 0)
                    tail = Path(unquote(urlparse(final_url).path or "")).name
                    result["title"] = disp or tail or queue._guess_title(final_url)
                    if clen > 0:
                        result["size"] = clen
                        result["size_h"] = human_size(clen)
                    result["availability"] = "available"
                    result["availability_label"] = "Available Online"
                    result["resumable"] = range_ok
                    result["resume_label"] = "Resume Supported (Byte-Range)" if range_ok else "No Resume Support"
                    return result
        except Exception:  # noqa: BLE001
            pass

    # Extract rich video/media metadata via yt-dlp Python API (no binary spawn overhead!)
    ydl_opts = {
        "quiet": True,
        "no_warnings": True,
        "skip_download": True,
        "noplaylist": True,
        "extract_flat": "in_playlist",
        "socket_timeout": 8,
    }
    try:
        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            meta = ydl.extract_info(url, download=False)
        if isinstance(meta, dict):
            if meta.get("entries"):
                entries = [e for e in meta["entries"] if e]
                first = entries[0] if entries else {}
                title = meta.get("title") or first.get("title") or ""
                thumb = meta.get("thumbnail") or first.get("thumbnail")
            else:
                title = meta.get("title") or ""
                thumb = meta.get("thumbnail")
            if title:
                result["title"] = _sanitize_filename(str(title))
            result["thumbnail"] = thumb
            result["uploader"] = meta.get("uploader") or meta.get("channel")
            result["duration"] = meta.get("duration")
            result["label"] = "Media page"
            result["engine"] = "Media via yt-dlp"
            is_live = bool(meta.get("is_live"))
            formats = meta.get("formats") or []
            heights = sorted(
                {int(f["height"]) for f in formats if isinstance(f.get("height"), int) and f["height"] > 0},
                reverse=True,
            )
            if heights:
                result["available_heights"] = heights
                result["availability_label"] = f"Available · Up to {heights[0]}p"
            else:
                result["availability_label"] = "Available · Stream Ready"
            result["availability"] = "available"
            result["resumable"] = not is_live
            result["resume_label"] = "Live Stream (No Byte Resume)" if is_live else "Resume Supported (Fragments)"
            approx = meta.get("filesize") or meta.get("filesize_approx")
            if approx:
                result["size"] = int(approx)
                result["size_h"] = human_size(int(approx))
    except Exception as exc:  # noqa: BLE001
        err_low = str(exc).lower()
        if any(k in err_low for k in ("login required", "sign in", "cookies", "members-only", "age")):
            result["availability"] = "login_required"
            result["availability_label"] = "Sign-In / Cookies Needed"
        elif any(k in err_low for k in ("private video", "video unavailable", "404", "removed", "does not exist")):
            result["availability"] = "unavailable"
            result["availability_label"] = "Unavailable / Offline"
            result["resumable"] = False
            result["resume_label"] = "Resume Unavailable"

    if not result["title"]:
        result["title"] = queue._guess_title(url)
    return result


@app.get("/api/inspect")
async def inspect(request: Request, target: str) -> dict[str, Any]:
    """Offline classification of a pasted link, for the UI hint."""
    guard(request)
    if not target.strip():
        raise HTTPException(status_code=422, detail="Paste a link first.")
    info = verdict(target)
    info["download_dir"] = str(settings.download_dir)
    return info


@app.get("/api/probe")
async def probe_target(request: Request, target: str) -> dict[str, Any]:
    """Fetch real title, thumbnail, size, and available resolutions before downloading."""
    guard(request)
    cleaned = target.strip()
    if not cleaned:
        raise HTTPException(status_code=422, detail="Paste a link first.")
    return await asyncio.to_thread(_probe_metadata_sync, cleaned)


@app.post("/api/jobs")
async def add_job(request: Request, body: AddRequest) -> dict[str, Any]:
    guard(request)
    if not body.target.strip() and not body.torrent_b64:
        raise HTTPException(status_code=422, detail="Nothing to download.")
    custom_dir: Path | None = None
    if body.download_dir and body.download_dir.strip():
        candidate = Path(body.download_dir.strip()).expanduser()
        try:
            candidate.mkdir(parents=True, exist_ok=True)
        except OSError as exc:
            raise HTTPException(status_code=422, detail=f"Cannot use folder: {exc}") from exc
        if not (candidate.is_dir() and _writable(candidate)):
            raise HTTPException(status_code=422, detail="Selected download folder is not writable.")
        custom_dir = candidate

    forced = body.force_engine if body.force_engine in {"aria2", "ytdlp"} else None
    if body.playlist and not forced:
        forced = "ytdlp"
    try:
        job = await queue.add(
            body.target,
            kind=body.kind,
            quality=body.quality or settings.media_quality,
            audio_only=body.audio_only,
            playlist=body.playlist,
            force_engine=forced,  # type: ignore[arg-type]
            torrent_b64=body.torrent_b64,
            custom_title=body.title,
            download_dir=custom_dir,
            mirrors=body.mirrors,
        )
    except ValueError as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    return job.public(custom_dir or settings.download_dir)


@app.get("/api/jobs")
async def list_jobs(request: Request) -> dict[str, Any]:
    guard(request)
    snapshot = queue.snapshot()
    snapshot["stats"] = await queue.global_stats()
    return snapshot


@app.post("/api/jobs/clear")
async def clear_jobs(request: Request) -> dict[str, Any]:
    guard(request)
    removed = await queue.clear_finished()
    return {"ok": True, "removed": removed}


@app.post("/api/jobs/pause-all")
async def pause_all_jobs(request: Request) -> dict[str, Any]:
    guard(request)
    paused = await queue.pause_all()
    return {"ok": True, "paused": paused}


@app.post("/api/jobs/resume-all")
async def resume_all_jobs(request: Request) -> dict[str, Any]:
    guard(request)
    resumed = await queue.resume_all()
    return {"ok": True, "resumed": resumed}


@app.get("/api/state")
async def state(request: Request) -> dict[str, Any]:
    """Single poll target: jobs, global stats and per-job speed in one hop."""
    guard(request)
    stats = await queue.global_stats()
    return _state_payload(stats)


@app.post("/api/jobs/{job_id}/{action}")
async def job_action(request: Request, job_id: str, action: str) -> dict[str, Any]:
    guard(request)
    try:
        if action == "pause":
            job = await queue.pause(job_id)
        elif action == "resume":
            job = await queue.resume(job_id)
        elif action == "cancel":
            job = await queue.cancel(job_id)
        elif action == "retry":
            job = await queue.retry(job_id)
        elif action == "forget":
            if job_id not in queue.jobs:
                raise KeyError(job_id)
            await queue.remove(job_id)
            return {"ok": True}
        else:
            raise HTTPException(status_code=404, detail="Unknown action.")
    except KeyError as exc:
        raise HTTPException(status_code=404, detail="No such job.") from exc
    except ValueError as exc:
        raise HTTPException(status_code=409, detail=str(exc)) from exc
    except RuntimeError as exc:
        # aria2 refuses some transitions (e.g. pausing an already-finished job).
        raise HTTPException(status_code=409, detail=str(exc)) from exc
    return job.public(settings.download_dir)


def _scan_download_dir(root: Path) -> list[dict[str, Any]]:
    if not root.exists():
        return []
    found: list[tuple[float, Path, int]] = []
    for path in root.rglob("*"):
        if path.name.endswith((".part", ".aria2", ".ytdl")) or path.name == ".kestrel-write-test":
            continue
        try:
            if not path.is_file():
                continue
            st = path.stat()
        except OSError:
            continue
        found.append((st.st_mtime, path, st.st_size))
    found.sort(key=lambda item: item[0], reverse=True)
    entries: list[dict[str, Any]] = []
    for mtime, path, size in found[:500]:
        ext = path.suffix.lower()
        entries.append(
            {
                "name": path.name,
                "rel": path.relative_to(root).as_posix(),
                "size": size,
                "size_h": human_size(size),
                "mtime": mtime,
                "ext": ext,
                "media": ext in MEDIA_EXTS,
            }
        )
    return entries


@app.get("/api/files")
async def list_files(request: Request) -> dict[str, Any]:
    guard(request)
    root = settings.download_dir
    entries = await asyncio.to_thread(_scan_download_dir, root)
    return {"dir": str(root), "files": entries}


@app.get("/api/files/raw")
async def raw_file(request: Request, path: str) -> FileResponse:
    guard(request)
    resolved = in_download_dir(path)
    if resolved.is_dir():
        raise HTTPException(status_code=400, detail="That is a folder.")
    return FileResponse(resolved, filename=resolved.name)


@app.delete("/api/files")
async def delete_file(request: Request, path: str) -> dict[str, Any]:
    guard(request)
    resolved = in_download_dir(path)
    if resolved.is_dir():
        raise HTTPException(status_code=400, detail="Refusing to delete a folder.")
    await asyncio.to_thread(resolved.unlink)
    return {"ok": True}


@app.patch("/api/settings")
async def patch_settings(request: Request, body: SettingsRequest) -> dict[str, Any]:
    guard(request)
    applied: dict[str, Any] = {}
    if body.max_speed is not None:
        settings.max_overall_speed = body.max_speed
        applied["max_speed"] = body.max_speed
    if body.max_concurrent is not None:
        settings.max_concurrent = body.max_concurrent
        applied["max_concurrent"] = body.max_concurrent
    if body.split is not None:
        settings.split = body.split
        applied["split"] = body.split
    if body.quality is not None:
        settings.media_quality = body.quality
        applied["quality"] = body.quality
    if body.container is not None:
        settings.media_container = body.container
        applied["container"] = body.container
    if body.cookies_from_browser is not None:
        val = body.cookies_from_browser.strip().lower()
        settings.cookies_from_browser = val
        applied["cookies_from_browser"] = val
    if body.cookies_file is not None:
        val = body.cookies_file.strip()
        settings.cookies_file = val
        applied["cookies_file"] = val
    if body.download_dir:
        target = Path(body.download_dir).expanduser()
        try:
            target.mkdir(parents=True, exist_ok=True)
        except OSError as exc:
            raise HTTPException(status_code=422, detail=f"Cannot use that folder: {exc}") from exc
        if not (target.is_dir() and _writable(target)):
            raise HTTPException(status_code=422, detail="That folder is not writable.")
        settings.download_dir = target
        applied["download_dir"] = str(target)

    await queue.apply_settings(**applied)
    store.put_settings(applied)
    return {"ok": True, "applied": applied}


def _writable(path: Path) -> bool:
    probe = path / ".kestrel-write-test"
    try:
        probe.write_text("ok", encoding="utf-8")
        probe.unlink()
        return True
    except OSError:
        return False


@app.get("/api/reveal")
@app.post("/api/reveal")
async def reveal(request: Request, path: str | None = None) -> dict[str, Any]:
    """Open the file manager at a path. Local-only convenience.

    GET is accepted so the UI can link to it, but it still goes through the
    same Host/Origin guard, so a remote page cannot trigger it.
    """
    guard(request)
    target = in_download_dir(path) if path else settings.download_dir
    system = platform.system()
    try:
        if system == "Darwin":
            cmd = ["open", "-R", str(target)] if target.is_file() else ["open", str(target)]
        elif system == "Windows":
            cmd = ["explorer", f"/select,{target}"] if target.is_file() else ["explorer", str(target)]
        else:
            cmd = ["xdg-open", str(target if target.is_dir() else target.parent)]
        if not shutil.which(cmd[0]):
            raise HTTPException(status_code=501, detail=f"{cmd[0]} is not available here.")
        await asyncio.create_subprocess_exec(*cmd)
    except HTTPException:
        raise
    except Exception as exc:  # noqa: BLE001
        raise HTTPException(status_code=500, detail=str(exc)) from exc
    return {"ok": True}


@app.websocket("/ws")
async def websocket(ws: WebSocket) -> None:
    if not _host_allowed(ws.headers.get("host")) or not _origin_allowed(
        ws.headers.get("origin")
    ):
        await ws.close(code=1008)
        return
    await ws.accept()
    hub.clients.add(ws)
    hub.ensure_loop()
    try:
        await ws.send_text(await hub.current_payload())
        while True:
            await ws.receive_text()
    except (WebSocketDisconnect, RuntimeError):
        pass
    finally:
        hub.clients.discard(ws)


@app.get("/")
async def index(request: Request) -> FileResponse:
    if not _host_allowed(request.headers.get("host")):
        raise HTTPException(status_code=421, detail="Host not allowed.")
    return FileResponse(STATIC_DIR / "index.html")


@app.get("/manifest.webmanifest", include_in_schema=False)
async def manifest(request: Request) -> FileResponse:
    """Lets Android (and desktop Chrome) install Kestrel as a standalone app."""
    if not _host_allowed(request.headers.get("host")):
        raise HTTPException(status_code=421, detail="Host not allowed.")
    return FileResponse(
        STATIC_DIR / "manifest.webmanifest",
        media_type="application/manifest+json",
    )


@app.get("/sw.js", include_in_schema=False)
async def service_worker(request: Request) -> FileResponse:
    """Root-scoped service worker for Android PWA installation & Share Target."""
    if not _host_allowed(request.headers.get("host")):
        raise HTTPException(status_code=421, detail="Host not allowed.")
    return FileResponse(
        STATIC_DIR / "sw.js",
        media_type="application/javascript",
    )


@app.get("/icon-{variant}.png", include_in_schema=False)
async def app_icon(request: Request, variant: str) -> FileResponse:
    if not _host_allowed(request.headers.get("host")):
        raise HTTPException(status_code=421, detail="Host not allowed.")
    if variant not in {"192", "512", "maskable"}:
        raise HTTPException(status_code=404, detail="No such icon.")
    path = STATIC_DIR / f"icon-{variant}.png"
    if not path.exists():
        raise HTTPException(status_code=404, detail="No such icon.")
    return FileResponse(path, media_type="image/png")


@app.exception_handler(HTTPException)
async def http_error(_: Request, exc: HTTPException) -> JSONResponse:
    return JSONResponse(
        status_code=exc.status_code,
        content={"detail": exc.detail},
        headers=getattr(exc, "headers", None),
    )


if STATIC_DIR.exists():
    app.mount("/static", StaticFiles(directory=STATIC_DIR), name="static")


def _lan_urls(port: int) -> list[str]:
    """Best-effort list of addresses other devices on the LAN can reach."""
    found: list[str] = []
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.settimeout(0.4)
        # No packet is sent; this only asks the OS which interface it would use.
        sock.connect(("192.0.2.1", 9))
        candidates = [sock.getsockname()[0]]
        sock.close()
    except OSError:
        candidates = []
    try:
        candidates += socket.gethostbyname_ex(socket.gethostname())[2]
        candidates += socket.gethostbyname_ex(f"{socket.gethostname()}.local")[2]
    except OSError:
        pass
    for ip in candidates:
        if ip.startswith(("127.", "169.254.")) or ip in found:
            continue
        found.append(ip)
    return [f"http://{ip}:{port}" for ip in found[:2]]


def _parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        prog="kestrel",
        description="Kestrel — a fast, universal local downloader.",
    )
    parser.add_argument("--host", help="Bind host (default: 127.0.0.1, or 0.0.0.0 with --allow-remote)")
    parser.add_argument("--port", type=int, help="Web UI port (default: 8777)")
    parser.add_argument(
        "--allow-remote",
        action="store_true",
        help="Bind to all interfaces and accept LAN Host headers (unauthenticated)",
    )
    parser.add_argument("--download-dir", help="Folder where finished files land")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> None:
    import uvicorn

    args = _parse_args(argv)
    if args.host:
        settings.host = args.host
    if args.port:
        settings.port = args.port
    if args.allow_remote:
        settings.allow_remote = True
    if args.download_dir:
        settings.download_dir = Path(args.download_dir).expanduser()

    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s %(levelname)-7s %(name)s  %(message)s",
        datefmt="%H:%M:%S",
    )
    logging.getLogger("httpx").setLevel(logging.WARNING)
    logging.getLogger("httpcore").setLevel(logging.WARNING)
    host = settings.host if not settings.allow_remote else "0.0.0.0"
    if settings.allow_remote:
        log.warning(
            "KESTREL_ALLOW_REMOTE is set: the API is reachable from your network. "
            "There is no authentication — only do this on a network you trust."
        )
    missing = missing_tools()
    if missing:
        log.warning("missing tools: %s — related features are disabled", ", ".join(missing))
    log.info("downloads → %s", settings.download_dir)
    if settings.allow_remote:
        for url in _lan_urls(settings.port):
            log.info("open on your phone → %s", url)
        log.info("open on this machine → http://127.0.0.1:%s", settings.port)
    else:
        log.info("open http://127.0.0.1:%s", settings.port)
    uvicorn.run(app, host=host, port=settings.port, log_level="warning")


if __name__ == "__main__":
    sys.exit(main())
