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
from pathlib import Path
from typing import Any, AsyncIterator
from urllib.parse import unquote, urlparse

import yt_dlp
from fastapi import FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

from .config import Settings, missing_tools, settings
from .queue import Queue, human_size, verdict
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
    target: str = Field(min_length=1, max_length=4096)
    quality: str = "best"
    audio_only: bool = False
    playlist: bool = False
    kind: str | None = None


class SettingsRequest(BaseModel):
    max_speed: str | None = None
    max_concurrent: int | None = Field(default=None, ge=1, le=20)
    split: int | None = Field(default=None, ge=1, le=16)
    quality: str | None = None
    container: str | None = None
    download_dir: str | None = None


# --------------------------------------------------------------------------- #
# Security helpers
# --------------------------------------------------------------------------- #
LOOPBACK_NAMES = {
    "127.0.0.1",
    "localhost",
    "::1",
    "[::1]",
    "0.0.0.0",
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


def _host_allowed(host: str | None) -> bool:
    if not host:
        return False
    name = host.rsplit(":", 1)[0] if host.count(":") == 1 else host
    name = name.strip("[]").lower()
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
    if request.method in {"POST", "PATCH", "DELETE"}:
        if not request.headers.get(REQUIRED_HEADER):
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
    await queue.stop()
    store.close()


app = FastAPI(title="Kestrel", version="1.0", lifespan=lifespan)


@app.middleware("http")
async def no_store(request: Request, call_next):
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


@app.middleware("http")
async def security_headers(request: Request, call_next):
    """CSP and friends. Everything is local, so no external origins are needed."""
    response = await call_next(request)
    # frame-ancestors allows localhost/127.0.0.1 so the UI can be embedded in a
    # local preview page; X-Frame-Options is intentionally not set to DENY,
    # because it cannot express that exception and would win over the CSP.
    response.headers.setdefault(
        "Content-Security-Policy",
        "default-src 'self'; img-src 'self' data: https:; "
        "style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; "
        "connect-src 'self' ws: wss:; media-src 'self' blob:; "
        "object-src 'none'; base-uri 'none'; "
        "frame-ancestors 'self' http://localhost:* http://127.0.0.1:*",
    )
    response.headers.setdefault("Referrer-Policy", "no-referrer")
    return response


@app.get("/api/inspect")
async def inspect(request: Request, target: str) -> dict[str, Any]:
    """Offline classification of a pasted link, for the UI hint."""
    guard(request)
    if not target.strip():
        raise HTTPException(status_code=422, detail="Paste a link first.")
    info = verdict(target)
    info["download_dir"] = str(settings.download_dir)
    return info


@app.post("/api/jobs")
async def add_job(request: Request, body: AddRequest) -> dict[str, Any]:
    guard(request)
    try:
        # Playlists are the one case where yt-dlp must handle the URL even
        # though it looks like a plain link.
        job = await queue.add(
            body.target,
            kind=body.kind,
            quality=body.quality,
            audio_only=body.audio_only,
            playlist=body.playlist,
            force_engine="ytdlp" if body.playlist else None,
        )
    except ValueError as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    return job.public()


@app.get("/api/jobs")
async def list_jobs(request: Request) -> dict[str, Any]:
    guard(request)
    snapshot = queue.snapshot()
    snapshot["stats"] = await queue.global_stats()
    return snapshot


@app.get("/api/state")
async def state(request: Request) -> dict[str, Any]:
    """Single poll target: jobs, global stats and per-job speed in one hop."""
    guard(request)
    snapshot = queue.snapshot()
    snapshot["stats"] = await queue.global_stats()
    snapshot["settings"] = {
        "max_speed": settings.max_overall_speed,
        "max_concurrent": settings.max_concurrent,
        "split": settings.split,
        "quality": settings.media_quality,
        "container": settings.media_container,
        "download_dir": str(settings.download_dir),
        "allow_remote": settings.allow_remote,
    }
    return snapshot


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
            queue.remove(job_id)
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
    return job.public()


@app.get("/api/files")
async def list_files(request: Request) -> dict[str, Any]:
    guard(request)
    root = settings.download_dir
    entries: list[dict[str, Any]] = []
    if root.exists():
        for path in sorted(
            root.rglob("*"), key=lambda p: p.stat().st_mtime if p.exists() else 0, reverse=True
        ):
            if not path.is_file() or path.name.endswith((".part", ".aria2", ".ytdl")):
                continue
            try:
                stat = path.stat()
            except OSError:
                continue
            entries.append(
                {
                    "name": path.name,
                    "rel": str(path.relative_to(root)),
                    "size": stat.st_size,
                    "size_h": human_size(stat.st_size),
                    "mtime": stat.st_mtime,
                    "ext": path.suffix.lower(),
                    "media": path.suffix.lower() in MEDIA_EXTS,
                }
            )
            if len(entries) >= 500:
                break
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
    resolved.unlink()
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


@app.post("/api/reveal")
async def reveal(request: Request, path: str | None = None) -> dict[str, Any]:
    """Open the file manager at a path. Local-only convenience."""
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


# --------------------------------------------------------------------------- #
# Live updates
# --------------------------------------------------------------------------- #
class Hub:
    """Fan-out of queue snapshots to connected browsers."""

    def __init__(self) -> None:
        self.clients: set[WebSocket] = set()

    async def broadcast(self, payload: str) -> None:
        dead: list[WebSocket] = []
        for client in self.clients:
            try:
                await client.send_text(payload)
            except Exception:  # noqa: BLE001
                dead.append(client)
        for client in dead:
            self.clients.discard(client)


hub = Hub()


@app.websocket("/ws")
async def websocket(ws: WebSocket) -> None:
    if not _host_allowed(ws.headers.get("host")):
        await ws.close(code=1008)
        return
    await ws.accept()
    hub.clients.add(ws)
    try:
        while True:
            snapshot = queue.snapshot()
            snapshot["stats"] = await queue.global_stats()
            snapshot["t"] = round(time.time(), 3)
            await ws.send_text(json.dumps(snapshot))
            try:
                # Drain any client messages (keepalive) without blocking.
                await asyncio.wait_for(ws.receive_text(), timeout=1.0)
            except asyncio.TimeoutError:
                pass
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


@app.get("/icon-{size}.png", include_in_schema=False)
async def app_icon(request: Request, size: int) -> FileResponse:
    if not _host_allowed(request.headers.get("host")):
        raise HTTPException(status_code=421, detail="Host not allowed.")
    path = STATIC_DIR / f"icon-{size}.png"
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
    import socket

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


def main() -> None:
    import uvicorn

    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s %(levelname)-7s %(name)s  %(message)s",
        datefmt="%H:%M:%S",
    )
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
