"""The download queue.

Two engines sit behind one queue:

* **aria2** for direct links, torrents and magnets. Chosen because a single
  process handles multi-connection HTTP *and* BitTorrent, so we do not have to
  reimplement either.
* **yt-dlp** for media sites, with aria2 wired in as its external downloader so
  media downloads also get parallel connections.

Jobs are persisted in SQLite (WAL) so the queue survives a restart, and a
reconciler on startup reattaches to aria2 GIDs that are still alive.
"""

from __future__ import annotations

import asyncio
import base64
import json
import logging
import os
import re
import shutil
import socket
import time
import uuid
from collections import deque
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any, Literal

import httpx

from .config import Settings, settings
from .store import Store

log = logging.getLogger("kestrel.queue")

Engine = Literal["aria2", "ytdlp"]
JobState = Literal[
    "queued", "active", "paused", "seeding", "complete", "error", "removed"
]

ACTIVE_STATES = {"active", "seeding"}
TERMINAL_STATES = {"complete", "error", "removed"}

MAGNET_RE = re.compile(r"^magnet:\?", re.I)
URL_RE = re.compile(r"^(https?|ftp)://", re.I)
PLAYLIST_HINTS = ("list=", "/playlist", "/@", "/channel/", "/user/", "/videos")


def detect_kind(target: str) -> str:
    """Classify a user-supplied target without touching the network."""
    value = target.strip()
    if MAGNET_RE.match(value):
        return "magnet"
    if value.startswith("file://"):
        return "torrent"
    if URL_RE.match(value):
        return "url"
    if value.endswith(".torrent") and Path(value).expanduser().exists():
        return "torrent"
    return "url"


def is_probably_playlist(url: str) -> bool:
    low = url.lower()
    return any(hint in low for hint in PLAYLIST_HINTS)


def human_size(num: int | float | None) -> str:
    if not num:
        return "0 B"
    size = float(num)
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if size < 1024 or unit == "TB":
            return f"{size:.1f} {unit}" if unit != "B" else f"{int(size)} B"
        size /= 1024
    return f"{size:.1f} TB"


def parse_speed(value: str) -> str:
    """Normalise '5M' / '500K' / '0' into what aria2 expects."""
    text = str(value).strip().upper().replace("B/S", "").replace("/S", "")
    if text in {"", "0", "NONE", "UNLIMITED"}:
        return "0"
    match = re.fullmatch(r"(\d+(?:\.\d+)?)\s*([KMG]?)", text)
    if not match:
        return "0"
    number, suffix = match.groups()
    factor = {"": 1, "K": 1024, "M": 1024**2, "G": 1024**3}[suffix]
    return str(int(float(number) * factor))


@dataclass
class Job:
    id: str
    target: str
    kind: str
    engine: Engine
    title: str = ""
    state: JobState = "queued"
    direction: str = "download"
    gid: str | None = None
    total: int = 0
    completed: int = 0
    speed: int = 0
    connections: int = 0
    eta: int = 0
    error: str | None = None
    file_path: str | None = None
    thumbnail: str | None = None
    quality: str = "best"
    audio_only: bool = False
    playlist: bool = False
    extra: dict[str, Any] = field(default_factory=dict)
    created_at: float = field(default_factory=time.time)
    updated_at: float = field(default_factory=time.time)
    finished_at: float | None = None

    @property
    def progress(self) -> float:
        if self.state == "complete":
            return 100.0
        if not self.total:
            return 0.0
        return round(min(100.0, self.completed / self.total * 100), 1)

    def public(self) -> dict[str, Any]:
        data = asdict(self)
        data["progress"] = self.progress
        data["completed_h"] = human_size(self.completed)
        data["total_h"] = human_size(self.total)
        data["speed_h"] = human_size(self.speed) + "/s" if self.speed else "—"
        data["is_active"] = self.state in ACTIVE_STATES
        return data


class Queue:
    """Owns jobs, the aria2 RPC session, and the yt-dlp side."""

    def __init__(self, store: Store, cfg: Settings | None = None) -> None:
        self.store = store
        self.cfg = cfg or settings
        self.jobs: dict[str, Job] = {}
        self._aria2: asyncio.subprocess.Process | None = None
        # 0 means "pick a free port"; a fixed port would collide whenever a
        # second instance runs, or when a stale aria2 is still listening.
        self._rpc_port = int(os.getenv("KESTREL_RPC_PORT", "0")) or 0
        self._secret = uuid.uuid4().hex
        self._client: httpx.AsyncClient | None = None
        self._rpc_id = 0
        self._proc: dict[str, asyncio.subprocess.Process] = {}
        self._aria2_log: deque[str] = deque(maxlen=200)
        self._poll_task: asyncio.Task | None = None
        self._lock = asyncio.Lock()
        self.ready = False
        self.startup_error: str | None = None

    # ------------------------------------------------------------------ #
    # aria2 lifecycle
    # ------------------------------------------------------------------ #
    async def start(self) -> None:
        self.cfg.ensure_dirs()
        for job in self.store.load_jobs():
            self.jobs[job.id] = job

        aria2 = Settings.find_tool("aria2c")
        if not aria2:
            self.startup_error = (
                "aria2c is not installed — direct, torrent and magnet downloads are "
                "unavailable. Install aria2 and restart Kestrel."
            )
            log.error(self.startup_error)
        else:
            await self._spawn_aria2(aria2)

        self.ready = True
        self._poll_task = asyncio.create_task(self._poll_loop())
        await self._reconcile()

    @staticmethod
    def _free_port() -> int:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
            probe.bind(("127.0.0.1", 0))
            return probe.getsockname()[1]

    async def _spawn_aria2(self, binary: str) -> None:
        last_error: Exception | None = None
        for attempt in range(4):
            port = self._rpc_port or self._free_port()
            try:
                await self._start_aria2_once(binary, port)
                self._rpc_port = port
                log.info("aria2 ready on rpc port %s", port)
                return
            except Exception as exc:  # noqa: BLE001 - retry on a new port
                last_error = exc
                log.warning("aria2 start attempt %d failed: %s", attempt + 1, exc)
                await self._kill_aria2()
                self._rpc_port = 0
        raise RuntimeError(f"aria2 did not start: {last_error}")

    async def _drain_aria2_log(self) -> None:
        """Keep aria2's stderr in memory; it explains most RPC refusals."""
        proc = self._aria2
        if not proc or not proc.stderr:
            return
        try:
            async for raw in proc.stderr:
                line = raw.decode(errors="replace").rstrip()
                if line:
                    self._aria2_log.append(line)
                    log.debug("aria2: %s", line)
        except (asyncio.CancelledError, ValueError):
            return

    async def _kill_aria2(self) -> None:
        if self._client:
            await self._client.aclose()
            self._client = None
        if self._aria2 and self._aria2.returncode is None:
            self._aria2.kill()
            try:
                await asyncio.wait_for(self._aria2.wait(), timeout=3)
            except (asyncio.TimeoutError, ProcessLookupError):
                pass
        self._aria2 = None

    async def _start_aria2_once(self, binary: str, port: int) -> None:
        # rpc() reads self._rpc_port, so it must be set before the first probe.
        self._rpc_port = port
        args = [
            binary,
            "--enable-rpc",
            f"--rpc-listen-port={port}",
            "--rpc-listen-all=false",
            f"--rpc-secret={self._secret}",
            f"--dir={self.cfg.download_dir}",
            "--continue=true",
            f"--split={self.cfg.split}",
            f"--max-connection-per-server={self.cfg.max_connections_per_server}",
            f"--min-split-size={self.cfg.min_split_size}",
            f"--max-overall-download-limit={parse_speed(self.cfg.max_overall_speed)}",
            "--file-allocation=none",
            "--enable-dht=true",
            "--seed-time=0",
            "--bt-save-metadata=true",
            "--follow-torrent=true",
            "--summary-interval=0",
            "--quiet=true",
            "--allow-overwrite=true",
            "--auto-file-renaming=true",
            "--remote-time=true",
        ]
        self._aria2 = await asyncio.create_subprocess_exec(
            *args,
            stdout=asyncio.subprocess.DEVNULL,
            stderr=asyncio.subprocess.PIPE,
        )
        self._aria2_log = deque(maxlen=200)
        asyncio.create_task(self._drain_aria2_log())
        self._client = httpx.AsyncClient(timeout=15)
        for _ in range(80):
            if self._aria2.returncode is not None:
                stderr = b""
                if self._aria2.stderr:
                    stderr = await self._aria2.stderr.read()
                raise RuntimeError(
                    f"aria2 exited immediately: {stderr.decode(errors='replace')[:200]}"
                )
            try:
                await self.rpc("aria2.getVersion", [])
                return
            except Exception:  # noqa: BLE001 - still starting
                await asyncio.sleep(0.1)
        raise RuntimeError("aria2 did not answer on its RPC port")

    async def stop(self) -> None:
        if self._poll_task:
            self._poll_task.cancel()
        if self._client:
            await self._client.aclose()
            self._client = None
        if self._aria2 and self._aria2.returncode is None:
            self._aria2.terminate()
            try:
                await asyncio.wait_for(self._aria2.wait(), timeout=5)
            except asyncio.TimeoutError:
                self._aria2.kill()
        for proc in list(self._proc.values()):
            if proc.returncode is None:
                proc.kill()

    async def rpc(self, method: str, params: list[Any]) -> Any:
        if not self._client:
            raise RuntimeError("aria2 is not running")
        self._rpc_id += 1
        payload = {
            "jsonrpc": "2.0",
            "id": f"k{self._rpc_id}",
            "method": method,
            "params": [f"token:{self._secret}", *params],
        }
        response = await self._client.post(
            f"http://127.0.0.1:{self._rpc_port}/jsonrpc", json=payload
        )
        # aria2 signals method-level failures with HTTP 400 *and* a JSON error
        # body, so parsing has to happen before raise_for_status().
        try:
            body = response.json()
        except ValueError:
            response.raise_for_status()
            raise RuntimeError("aria2 returned a non-JSON response") from None
        if "error" in body:
            message = body["error"].get("message", "aria2 error")
            recent = [ln for ln in self._aria2_log if "rror" in ln or "ailed" in ln][-2:]
            if recent:
                message = f"{message} ({recent[-1]})"
            raise RuntimeError(message)
        if response.status_code >= 400:
            response.raise_for_status()
        return body["result"]

    async def rpc_batch(self, calls: list[tuple[str, list[Any]]]) -> list[Any]:
        """aria2 system.multicall.

        Unlike a single call, the auth token must be the *first element of each
        sub-call's params*; putting it only at the top level returns
        {"code":1,"message":"Unauthorized"} per call instead of raising.
        Per-call failures are returned as dicts with a "code" key.
        """
        if not self._client:
            raise RuntimeError("aria2 is not running")
        self._rpc_id += 1
        payload = {
            "jsonrpc": "2.0",
            "id": f"k{self._rpc_id}",
            "method": "system.multicall",
            "params": [
                [
                    {"methodName": method, "params": [f"token:{self._secret}", *params]}
                    for method, params in calls
                ]
            ],
        }
        response = await self._client.post(
            f"http://127.0.0.1:{self._rpc_port}/jsonrpc", json=payload
        )
        body = response.json()
        if "error" in body:
            raise RuntimeError(body["error"].get("message", "aria2 error"))
        result = body.get("result", [])
        # Each successful entry is a single-element list; failures are error dicts.
        return [entry[0] if isinstance(entry, list) and entry else entry for entry in result]

    # ------------------------------------------------------------------ #
    # Adding work
    # ------------------------------------------------------------------ #
    async def add(
        self,
        target: str,
        *,
        kind: str | None = None,
        quality: str = "best",
        audio_only: bool = False,
        playlist: bool = False,
        force_engine: Engine | None = None,
    ) -> Job:
        target = target.strip()
        if not target:
            raise ValueError("Nothing to download.")

        kind = kind or detect_kind(target)
        if kind == "url" and is_probably_playlist(target) and not playlist:
            raise ValueError(
                "That looks like a playlist or channel. Enable playlist mode to download it."
            )

        engine: Engine = force_engine or ("aria2" if kind in {"url", "magnet", "torrent"} else "ytdlp")
        if engine == "aria2" and not Settings.find_tool("aria2c"):
            raise ValueError("aria2c is not installed, so this link cannot be downloaded.")

        job = Job(
            id=uuid.uuid4().hex[:12],
            target=target,
            kind=kind,
            engine=engine,
            quality=quality,
            audio_only=audio_only,
            playlist=playlist,
            title=self._guess_title(target),
            direction="download",
        )
        async with self._lock:
            self.jobs[job.id] = job
            self.store.save_job(job)

        if engine == "aria2":
            await self._enqueue_aria2(job)
        else:
            asyncio.create_task(self._run_ytdlp(job))
        return job

    def _guess_title(self, target: str) -> str:
        if MAGNET_RE.match(target):
            match = re.search(r"[?&]dn=([^&]+)", target)
            return match.group(1).replace("+", " ") if match else "Magnet link"
        if URL_RE.match(target) or target.startswith("file://"):
            tail = target.rstrip("/").split("/")[-1].split("?")[0]
            return tail or target[:60]
        return target[:60]

    async def _enqueue_aria2(self, job: Job) -> None:
        options = {
            "split": str(self.cfg.split),
            "max-connection-per-server": str(self.cfg.max_connections_per_server),
            "min-split-size": self.cfg.min_split_size,
        }
        try:
            if job.kind == "magnet":
                job.title = self._guess_title(job.target)
                job.gid = await self.rpc("aria2.addUri", [[job.target], options])
            elif job.kind == "torrent":
                raw = Path(job.target.replace("file://", "")).expanduser()
                payload = base64.b64encode(raw.read_bytes()).decode()
                job.gid = await self.rpc("aria2.addTorrent", [payload, [], options])
            else:
                job.gid = await self.rpc("aria2.addUri", [[job.target], options])
            job.state = "active"
        except Exception as exc:  # noqa: BLE001
            job.state = "error"
            job.error = str(exc)
            log.warning("could not queue %s: %s", job.target, exc)
        job.updated_at = time.time()
        self.store.save_job(job)

    # ------------------------------------------------------------------ #
    # yt-dlp
    # ------------------------------------------------------------------ #
    def _ytdlp_cmd(self, job: Job) -> list[str]:
        outtmpl = str(self.cfg.download_dir / "%(title).200B [%(id)s].%(ext)s")
        quality = job.quality if job.quality in {"best", "1080", "720", "480", "360"} else "best"
        if job.audio_only:
            fmt = "bestaudio/best"
        elif quality == "best":
            fmt = "bestvideo*+bestaudio/best"
        else:
            fmt = f"bestvideo[height<={quality}]+bestaudio/best[height<={quality}]/best"

        cmd = [
            shutil.which("yt-dlp") or "yt-dlp",
            "--no-color",
            "--newline",
            "--progress",
            "--no-part",
            "--no-cache-dir",
            "--windows-filenames",
            "--trim-filenames", "200",
            "-o", outtmpl,
            "-f", fmt,
            "--print", "after_move:__KESTREL_FILE__%(filepath)s",
            "--print", "before_dl:__KESTREL_TITLE__%(title)s",
        ]
        if not job.playlist:
            cmd.append("--no-playlist")
        else:
            cmd += ["--yes-playlist", "-o", "playlist:%(playlist_title)s/%(playlist_index)03d - %(title).150B [%(id)s].%(ext)s"]
        if job.audio_only:
            cmd += ["--extract-audio", "--audio-format", "mp3", "--audio-quality", "0"]
        else:
            container = self.cfg.media_container
            cmd += ["--merge-output-format", container]
            if container == "mp4":
                cmd += ["--remux-video", "mp4"]
        aria2 = Settings.find_tool("aria2c")
        if aria2:
            cmd += [
                "--downloader", f"aria2c:{aria2}",
                "--downloader-args",
                f"aria2c:-x{self.cfg.max_connections_per_server} -s{self.cfg.split} "
                "-k1M --file-allocation=none --summary-interval=0",
            ]
        ffmpeg = Settings.find_tool("ffmpeg")
        if ffmpeg:
            cmd += ["--ffmpeg-location", ffmpeg]
        cmd.append(job.target)
        return cmd

    async def _run_ytdlp(self, job: Job) -> None:
        cmd = self._ytdlp_cmd(job)
        log.info("yt-dlp start for %s", job.target)
        job.state = "active"
        job.updated_at = time.time()
        self.store.save_job(job)
        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.STDOUT,
        )
        self._proc[job.id] = proc
        assert proc.stdout is not None
        # yt-dlp's --progress lines are carriage-return separated on a TTY but
        # newline separated when piped, so reading lines is correct here.
        async for raw in proc.stdout:
            line = raw.decode(errors="replace").strip()
            if not line:
                continue
            if line.startswith("__KESTREL_TITLE__"):
                job.title = line[len("__KESTREL_TITLE__"):].strip() or job.title
            elif line.startswith("__KESTREL_FILE__"):
                job.file_path = line[len("__KESTREL_FILE__"):].strip()
            else:
                self._apply_progress(job, line)
            job.updated_at = time.time()
        code = await proc.wait()
        self._proc.pop(job.id, None)
        if code == 0:
            job.state = "complete"
            job.completed = job.total or job.completed
            job.speed = 0
            job.finished_at = time.time()
            if not job.file_path:
                job.file_path = self._find_output(job)
        else:
            job.state = "error"
            job.error = job.error or "yt-dlp exited with an error — see the log."
        job.updated_at = time.time()
        self.store.save_job(job)

    def _apply_progress(self, job: Job, line: str) -> None:
        """Parse yt-dlp progress lines without depending on a single format."""
        m = re.search(r"(\d+(?:\.\d+)?)%", line)
        if m:
            pct = float(m.group(1))
            # yt-dlp does not always report a total; keep a nominal 100 basis.
            base = job.total or 0
            if base:
                job.completed = int(base * pct / 100)
            else:
                job.completed = int(pct * 100)
                job.total = 10000
        size = re.search(r"of\s+~?\s*([\d.]+)([KMGT]?)i?B", line)
        if size:
            num, unit = size.groups()
            factor = {"": 1, "K": 1024, "M": 1024**2, "G": 1024**3, "T": 1024**4}[unit]
            job.total = int(float(num) * factor)
        speed = re.search(r"at\s+([\d.]+)([KMGT]?)i?B/s", line)
        if speed:
            num, unit = speed.groups()
            factor = {"": 1, "K": 1024, "M": 1024**2, "G": 1024**3, "T": 1024**4}[unit]
            job.speed = int(float(num) * factor)
        eta = re.search(r"ETA\s+(\d+):(\d+)", line)
        if eta:
            job.eta = int(eta.group(1)) * 60 + int(eta.group(2))
        if "[download]" in line and "Destination:" in line:
            job.title = job.title or line.split("Destination:")[-1].strip()

    def _find_output(self, job: Job) -> str | None:
        """Fallback when yt-dlp did not print a final path."""
        candidates = sorted(
            self.cfg.download_dir.rglob("*"),
            key=lambda p: p.stat().st_mtime if p.exists() else 0,
            reverse=True,
        )
        for path in candidates[:40]:
            if path.is_file() and not path.name.endswith((".part", ".aria2", ".ytdl")):
                return str(path)
        return None

    # ------------------------------------------------------------------ #
    # Control
    # ------------------------------------------------------------------ #
    async def pause(self, job_id: str) -> Job:
        job = self._get(job_id)
        if job.engine == "aria2" and job.gid:
            await self.rpc("aria2.forcePause", [job.gid])
            job.state = "paused"
        elif job.engine == "ytdlp":
            proc = self._proc.get(job.id)
            if proc and proc.returncode is None:
                proc.terminate()
                job.state = "paused"
        job.speed = 0
        job.updated_at = time.time()
        self.store.save_job(job)
        return job

    async def resume(self, job_id: str) -> Job:
        job = self._get(job_id)
        if job.state in TERMINAL_STATES:
            raise ValueError("That download has already finished.")
        if job.engine == "aria2" and job.gid:
            await self.rpc("aria2.unpause", [job.gid])
            job.state = "active"
        elif job.engine == "ytdlp":
            asyncio.create_task(self._run_ytdlp(job))
        job.updated_at = time.time()
        self.store.save_job(job)
        return job

    async def cancel(self, job_id: str, *, delete_file: bool = False) -> Job:
        job = self._get(job_id)
        if job.engine == "aria2" and job.gid:
            try:
                await self.rpc("aria2.forceRemove", [job.gid])
            except Exception:  # noqa: BLE001 - already gone
                pass
        else:
            proc = self._proc.get(job.id)
            if proc and proc.returncode is None:
                proc.kill()
        job.state = "removed"
        job.speed = 0
        job.finished_at = time.time()
        job.updated_at = time.time()
        if delete_file and job.file_path:
            try:
                Path(job.file_path).unlink(missing_ok=True)
            except OSError:
                pass
        self.store.save_job(job)
        return job

    async def retry(self, job_id: str) -> Job:
        job = self._get(job_id)
        if job.state not in TERMINAL_STATES | {"paused"}:
            raise ValueError("Only finished, failed or paused downloads can be retried.")
        job.state = "queued"
        job.error = None
        job.completed = 0
        job.speed = 0
        job.finished_at = None
        if job.engine == "aria2":
            await self._enqueue_aria2(job)
        else:
            asyncio.create_task(self._run_ytdlp(job))
        return job

    def remove(self, job_id: str) -> None:
        self.jobs.pop(job_id, None)
        self.store.delete_job(job_id)

    def _get(self, job_id: str) -> Job:
        job = self.jobs.get(job_id)
        if not job:
            raise KeyError(job_id)
        return job

    # ------------------------------------------------------------------ #
    # Progress loop
    # ------------------------------------------------------------------ #
    async def _poll_loop(self) -> None:
        while True:
            try:
                await self._poll_once()
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001
                log.warning("poll failed: %s", exc)
            await asyncio.sleep(0.7)

    async def _poll_once(self) -> None:
        aria_jobs = [j for j in self.jobs.values() if j.engine == "aria2" and j.gid]
        if aria_jobs and self._client:
            keys = [
                "status", "totalLength", "completedLength", "downloadSpeed",
                "connections", "errorMessage", "files", "bittorrent",
            ]
            try:
                results = await self.rpc_batch(
                    [("aria2.tellStatus", [j.gid, keys]) for j in aria_jobs if j.gid]
                )
            except Exception as exc:  # noqa: BLE001
                log.debug("status batch failed: %s", exc)
                results = []
            for job, status in zip(aria_jobs, results):
                if isinstance(status, dict) and "status" in status:
                    self._apply_aria(job, status)
        for job in self.jobs.values():
            if job.engine == "ytdlp" and job.state in ACTIVE_STATES:
                job.updated_at = time.time()

    def _apply_aria(self, job: Job, status: dict[str, Any]) -> None:
        job.total = int(status.get("totalLength") or 0)
        job.completed = int(status.get("completedLength") or 0)
        job.speed = int(status.get("downloadSpeed") or 0)
        job.connections = int(status.get("connections") or 0)
        if job.total and job.speed:
            job.eta = max(0, int((job.total - job.completed) / job.speed))

        files = status.get("files") or []
        if files:
            path = files[0].get("path")
            if path:
                job.file_path = path
                if not job.title or job.title == self._guess_title(job.target):
                    job.title = Path(path).name

        state = status.get("status")
        previous = job.state
        if state == "active":
            job.state = "active"
        elif state == "waiting":
            job.state = "active"
        elif state in {"paused"}:
            job.state = "paused"
        elif state == "complete":
            job.state = "seeding" if job.kind in {"magnet", "torrent"} else "complete"
            job.speed = 0
            job.finished_at = job.finished_at or time.time()
        elif state in {"error", "removed"}:
            job.state = "error"
            job.error = status.get("errorMessage") or "aria2 reported an error."
            job.speed = 0
            job.finished_at = job.finished_at or time.time()

        if previous != job.state or job.state in ACTIVE_STATES:
            job.updated_at = time.time()
            self.store.save_job(job)

    async def _reconcile(self) -> None:
        """After a restart, drop jobs whose aria2 GID no longer exists."""
        if not self._client:
            return
        for job in list(self.jobs.values()):
            if job.engine != "aria2" or job.state not in ACTIVE_STATES | {"paused"}:
                continue
            if not job.gid:
                job.state = "error"
                job.error = "Lost track of this download after a restart."
                continue
            try:
                await self.rpc("aria2.tellStatus", [job.gid])
            except Exception:  # noqa: BLE001
                if (Path(job.file_path).exists() if job.file_path else False):
                    job.state = "complete"
                else:
                    job.state = "error"
                    job.error = "Interrupted by a restart. Press Retry to continue."
                self.store.save_job(job)

    # ------------------------------------------------------------------ #
    # Introspection
    # ------------------------------------------------------------------ #
    def snapshot(self) -> dict[str, Any]:
        jobs = sorted(self.jobs.values(), key=lambda j: j.created_at, reverse=True)
        active = [j for j in jobs if j.state in ACTIVE_STATES]
        return {
            "jobs": [j.public() for j in jobs],
            "active": len(active),
            "speed": sum(j.speed for j in active),
            "speed_h": human_size(sum(j.speed for j in active)) + "/s",
            "ready": self.ready,
            "startup_error": self.startup_error,
            "aria2_running": bool(self._aria2 and self._aria2.returncode is None),
        }

    async def global_stats(self) -> dict[str, Any]:
        stat: dict[str, Any] = {}
        if self._client:
            try:
                stat = await self.rpc("aria2.getGlobalStat", [])
            except Exception:  # noqa: BLE001
                stat = {}
        return {
            "download_speed": int(stat.get("downloadSpeed", 0) or 0),
            "upload_speed": int(stat.get("uploadSpeed", 0) or 0),
            "num_active": int(stat.get("numActive", 0) or 0),
            "num_waiting": int(stat.get("numWaiting", 0) or 0),
            "num_stopped": int(stat.get("numStopped", 0) or 0),
        }

    async def apply_settings(self, **values: Any) -> None:
        """Live-apply global limits to aria2 without a restart."""
        if not self._client:
            return
        if "max_speed" in values:
            normalized = parse_speed(values["max_speed"])
            await self.rpc("aria2.changeGlobalOption", [{"max-overall-download-limit": normalized}])
            self.cfg.max_overall_speed = values["max_speed"]
        if "max_concurrent" in values:
            await self.rpc(
                "aria2.changeGlobalOption",
                [{"max-concurrent-downloads": str(int(values["max_concurrent"]))}],
            )
            self.cfg.max_concurrent = int(values["max_concurrent"])


def verdict(url: str) -> dict[str, Any]:
    """Cheap, offline classification used by the paste-box hint."""
    kind = detect_kind(url)
    labels = {
        "magnet": ("Magnet link", "BitTorrent via aria2"),
        "torrent": ("Torrent file", "BitTorrent via aria2"),
        "url": ("Link", "Direct download, multi-connection"),
    }
    title, engine = labels[kind]
    if kind == "url" and is_probably_playlist(url):
        title, engine = "Playlist / channel", "Media via yt-dlp"
    return {"kind": kind, "label": title, "engine": engine}
