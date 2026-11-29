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
import contextlib
import functools
import logging
import os
import re
import socket
import sys
import time
import uuid
from collections import deque
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any, Literal
from urllib.parse import parse_qs, unquote, urlparse
from urllib.request import url2pathname

import httpx

from .config import Settings, normalize_quality, settings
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
HTTP_URL_RE = re.compile(r"^https?://", re.I)
HTML_SNIFF_RE = re.compile(
    r"^\s*(?:<!doctype\s+html|<html[\s>]|<head[\s>]|<meta[\s>]|<title[\s>]|<!--)",
    re.I,
)

# Known streaming manifests, shorteners, and social share domains that yt-dlp
# resolves cleanly (via redirect or generic extractor) even when no dedicated
# site regex matches the outer URL.
STREAM_EXTS = {".m3u8", ".mpd", ".f4m", ".ism"}
DIRECT_HTML_EXTS = {".html", ".htm", ".xhtml"}
DIRECT_FILE_EXTS = {
    ".zip", ".rar", ".7z", ".tar", ".gz", ".bz2", ".xz", ".zst", ".tgz",
    ".iso", ".img", ".dmg", ".exe", ".msi", ".deb", ".rpm", ".apk", ".appimage",
    ".pdf", ".epub", ".mobi", ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx",
    ".csv", ".tsv", ".json", ".xml", ".yaml", ".yml", ".txt", ".md", ".sql",
    ".mp4", ".mkv", ".webm", ".mov", ".avi", ".m4v", ".flv", ".wmv", ".ts",
    ".mp3", ".m4a", ".opus", ".flac", ".wav", ".ogg", ".aac",
    ".jpg", ".jpeg", ".png", ".webp", ".gif", ".svg", ".bmp", ".ico", ".avif",
    ".bin", ".dat", ".pak", ".whl", ".jar", ".war", ".torrent",
}
MEDIA_SHARE_HOSTS = {
    "fb.watch",
    "fb.me",
    "m.me",
    "ig.me",
    "instagr.am",
    "v.redd.it",
    "redd.it",
    "b23.tv",
    "pin.it",
    "bit.ly",
    "tinyurl.com",
    "t.co",
    "ow.ly",
    "is.gd",
    "buff.ly",
    "shorturl.at",
    "rb.gy",
    "cutt.ly",
    "youtu.be",
    "ddinstagram.com",
    "kkinstagram.com",
    "vxtwitter.com",
    "fxtwitter.com",
    "fixupx.com",
    "girlcockx.com",
    "twittpr.com",
}
MEDIA_PATH_RE = re.compile(
    r"/(?:watch|shorts|reel|reels|stories|clips?|embed|player|live|vod|video|videos|stream|episode|episodes)(?:/|$)",
    re.I,
)
SINGLE_ITEM_PATH_RE = re.compile(
    r"/(?:video|videos|post|posts|reel|reels|shorts|status|statuses|clip|clips|watch|v|p)/[^/?#]+",
    re.I,
)
PURE_CHANNEL_PATH_RE = re.compile(
    r"^/(?:@[^/]+|(?:channel|c|user)/[^/]+)(?:/(?:videos|shorts|streams|featured|playlists|releases))?/?$",
    re.I,
)


@functools.lru_cache(maxsize=1)
def _ytdlp_extractors() -> tuple[Any, ...]:
    """Non-generic yt-dlp extractor classes, cached for fast offline checks."""
    try:
        import yt_dlp.extractor as yte

        return tuple(
            cls for cls in yte.gen_extractor_classes() if getattr(cls, "IE_NAME", "generic") != "generic"
        )
    except Exception:  # noqa: BLE001
        return ()


@functools.lru_cache(maxsize=512)
def is_media_url(url: str) -> bool:
    """Return True if a URL points to a media page, stream manifest, or share link."""
    value = url.strip()
    if not HTTP_URL_RE.match(value):
        return False
    parsed = urlparse(value)
    host = (parsed.hostname or "").lower().strip("[]")
    if not host or host in {"localhost", "127.0.0.1", "::1"}:
        return False
    try:
        if socket.inet_pton(socket.AF_INET, host):
            return False
    except OSError:
        pass

    path_lower = unquote(parsed.path or "").lower()
    ext = Path(path_lower).suffix.lower()
    if ext in STREAM_EXTS:
        return True
    if ext in DIRECT_FILE_EXTS:
        return False

    bare_host = host[4:] if host.startswith("www.") else host
    known_domains = (
        "youtube.com",
        "instagram.com",
        "facebook.com",
        "tiktok.com",
        "reddit.com",
        "twitch.tv",
        "x.com",
        "twitter.com",
        "vimeo.com",
        "dailymotion.com",
        "bilibili.com",
        "soundcloud.com",
        "threads.net",
        "threads.com",
        "kick.com",
        "rumble.com",
        "odysee.com",
    )
    if bare_host in MEDIA_SHARE_HOSTS or any(
        bare_host == domain or bare_host.endswith(f".{domain}")
        for domain in known_domains
    ):
        return True

    if is_probably_playlist(value):
        return True
    if MEDIA_PATH_RE.search(path_lower):
        return True

    for cls in _ytdlp_extractors():
        with contextlib.suppress(Exception):
            if cls.suitable(value):
                return True
    return False


def _sanitize_filename(name: str, fallback: str = "download") -> str:
    """Make a title or filename safe across Windows, macOS, Linux, and Android."""
    cleaned = re.sub(r'[<>:"/\\|?*\x00-\x1f]+', " ", name).strip().strip(".")
    cleaned = re.sub(r"\s+", " ", cleaned)
    return (cleaned[:180].rstrip(". ") if cleaned else fallback) or fallback


def _filename_from_disposition(header: str | None) -> str | None:
    if not header:
        return None
    utf8 = re.search(r"filename\*\s*=\s*(?:UTF-8''|utf-8'')([^;\r\n]+)", header)
    if utf8:
        val = unquote(utf8.group(1).strip().strip('"'))
        if val:
            return Path(val).name
    plain = re.search(r'filename\s*=\s*"([^"]+)"', header, re.I) or re.search(
        r"filename\s*=\s*([^;\s]+)", header, re.I
    )
    if plain:
        val = unquote(plain.group(1).strip().strip("'\""))
        if val:
            return Path(val).name
    return None


def _looks_like_html_file(path: Path) -> bool:
    """Detect when a direct download saved an HTML webpage instead of a binary/media file."""
    try:
        if not path.is_file():
            return False
        # Real web pages are small; avoid scanning multi-megabyte files unnecessarily,
        # though reading the first 2 KB is O(1) regardless of file size.
        with path.open("rb") as fh:
            head = fh.read(2048)
    except OSError:
        return False
    if not head or b"\x00" in head:
        return False
    sample = head.decode("utf-8", errors="ignore")
    return bool(HTML_SNIFF_RE.match(sample))


def _explicitly_requests_html(url: str) -> bool:
    path = unquote(urlparse(url).path or "").lower()
    return Path(path).suffix.lower() in DIRECT_HTML_EXTS


def _file_url_to_path(target: str) -> Path:
    parsed = urlparse(target)
    if parsed.scheme.lower() == "file":
        raw = url2pathname(parsed.path)
        if parsed.netloc and parsed.netloc.lower() != "localhost":
            raw = f"//{parsed.netloc}{raw}"
        return Path(raw).expanduser()
    return Path(target).expanduser()


PUBLIC_BT_TRACKERS = (
    "udp://tracker.opentrackr.org:1337/announce,"
    "udp://open.stealth.si:80/announce,"
    "udp://tracker.torrent.eu.org:451/announce,"
    "udp://exodus.desync.com:6969/announce,"
    "udp://tracker.openbittorrent.com:6969/announce,"
    "http://tracker.openbittorrent.com:80/announce,"
    "udp://open.demonii.com:1337/announce,"
    "udp://explodie.org:6969/announce,"
    "https://tracker.tamersunion.org:443/announce,"
    "https://tracker.gbitt.info:443/announce"
)


def normalize_magnet_or_target(target: str) -> str:
    """Upgrade bare 40-char hex / 32-char base32 BitTorrent infohashes into magnet:? URIs."""
    val = target.strip()
    if re.fullmatch(r"[0-9a-fA-F]{40}", val):
        return f"magnet:?xt=urn:btih:{val.lower()}"
    if re.fullmatch(r"[A-Za-z2-7]{32}", val) and "." not in val:
        return f"magnet:?xt=urn:btih:{val.upper()}"
    return val


def detect_kind(target: str) -> str:
    """Classify a user-supplied target without touching the network."""
    value = normalize_magnet_or_target(target)
    if MAGNET_RE.match(value):
        return "magnet"
    if value.lower().startswith("file://"):
        return "torrent"
    if URL_RE.match(value):
        return "url"
    if value.lower().endswith(".torrent") and Path(value).expanduser().exists():
        return "torrent"
    return "url"


def is_probably_playlist(url: str) -> bool:
    """Return True only when the URL points to an entire playlist or channel feed.

    Single-video URLs that happen to carry a channel handle (e.g.
    ``tiktok.com/@user/video/123``, ``odysee.com/@chan/video``) or a dual
    ``watch?v=ID&list=PL...`` parameter should NOT be blocked — ``--no-playlist``
    downloads the single video cleanly when playlist mode is off.
    """
    value = url.strip()
    if not HTTP_URL_RE.match(value):
        return False
    parsed = urlparse(value)
    path = unquote(parsed.path or "")
    path_low = path.lower()
    qs = parse_qs(parsed.query)

    # Explicit playlist page (e.g. /playlist?list=..., /playlists/..., /album/..., /sets/...)
    if re.search(r"/(?:playlist|playlists)(?:/|$)", path_low):
        return True
    # Query has list=... WITHOUT a specific single-video target (v=... or single-item path)
    if "list" in qs and "v" not in qs and not SINGLE_ITEM_PATH_RE.search(path_low):
        return True
    # Pure channel/profile feed URL with no specific item slug after it
    return bool(PURE_CHANNEL_PATH_RE.match(path_low))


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

    def public(self, download_root: Path | None = None) -> dict[str, Any]:
        data = asdict(self)
        # Never ship large inline torrent payloads in API/WS snapshots.
        if "torrent_b64" in data.get("extra", {}):
            data["extra"] = {k: v for k, v in data["extra"].items() if k != "torrent_b64"}
        rel: str | None = None
        if self.file_path:
            fp = Path(self.file_path)
            root = (download_root or settings.download_dir).resolve()
            with contextlib.suppress(OSError, ValueError):
                rel = fp.resolve().relative_to(root).as_posix()
        data["file_rel"] = rel
        data["progress"] = self.progress
        data["completed_h"] = human_size(self.completed)
        data["total_h"] = human_size(self.total)
        data["speed_h"] = human_size(self.speed) + "/s" if self.speed else "—"
        data["is_active"] = self.state in ACTIVE_STATES

        # Download Availability & Resume Support Status
        ext = self.extra or {}
        if self.kind in {"magnet", "torrent"}:
            avail = str(ext.get("availability") or "swarm_ready")
            avail_label = str(ext.get("availability_label") or "Swarm Ready")
            resumable = bool(ext.get("resumable", True))
            resume_label = str(ext.get("resume_label") or "Resume Supported (Pieces)")
        else:
            avail = str(ext.get("availability") or "available")
            avail_label = str(ext.get("availability_label") or "Available Online")
            resumable = bool(ext.get("resumable", True))
            resume_label = str(
                ext.get("resume_label")
                or ("Resume Supported" if resumable else "No Resume Support")
            )
            if self.state == "error" and self.error:
                err_low = self.error.lower()
                if any(k in err_low for k in ("login", "sign in", "cookie", "members-only")):
                    avail = "login_required"
                    avail_label = "Sign-In Required"
                elif any(k in err_low for k in ("404", "not found", "private video", "unavailable")):
                    avail = "unavailable"
                    avail_label = "Unavailable"
        data["availability"] = avail
        data["availability_label"] = avail_label
        data["resumable"] = resumable
        data["resume_label"] = resume_label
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
        self._poll_task: asyncio.Task[None] | None = None
        self._tasks: set[asyncio.Task[Any]] = set()
        self._ytdlp_sem: asyncio.Semaphore | None = None
        self._lock = asyncio.Lock()
        self.ready = False
        self.startup_error: str | None = None

    def _spawn_task(self, coro: Any) -> asyncio.Task[Any]:
        task = asyncio.create_task(coro)
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)
        return task

    def _get_ytdlp_sem(self) -> asyncio.Semaphore:
        if self._ytdlp_sem is None:
            self._ytdlp_sem = asyncio.Semaphore(max(1, self.cfg.max_concurrent))
        return self._ytdlp_sem

    # ------------------------------------------------------------------ #
    # aria2 lifecycle
    # ------------------------------------------------------------------ #
    async def start(self) -> None:
        self.cfg.apply_saved(self.store.get_settings())
        self.cfg.ensure_dirs()
        self._ytdlp_sem = asyncio.Semaphore(max(1, self.cfg.max_concurrent))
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
        await self._reconcile()
        self._poll_task = asyncio.create_task(self._poll_loop())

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
            with contextlib.suppress(asyncio.TimeoutError, ProcessLookupError):
                await asyncio.wait_for(self._aria2.wait(), timeout=3)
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
            f"--max-concurrent-downloads={self.cfg.max_concurrent}",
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
        self._spawn_task(self._drain_aria2_log())
        self._client = httpx.AsyncClient(timeout=15)
        for _ in range(80):
            if self._aria2.returncode is not None:
                stderr = "\n".join(self._aria2_log)
                raise RuntimeError(
                    f"aria2 exited immediately: {stderr[:200]}"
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
            with contextlib.suppress(asyncio.CancelledError):
                await self._poll_task
            self._poll_task = None
        for proc in list(self._proc.values()):
            if proc.returncode is None:
                with contextlib.suppress(ProcessLookupError):
                    proc.kill()
        for task in list(self._tasks):
            task.cancel()
        if self._tasks:
            await asyncio.gather(*self._tasks, return_exceptions=True)
        if self._client:
            await self._client.aclose()
            self._client = None
        if self._aria2 and self._aria2.returncode is None:
            self._aria2.terminate()
            try:
                await asyncio.wait_for(self._aria2.wait(), timeout=5)
            except asyncio.TimeoutError:
                self._aria2.kill()
        self._aria2 = None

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
        torrent_b64: str | None = None,
        custom_title: str | None = None,
        download_dir: Path | None = None,
        mirrors: list[str] | None = None,
    ) -> Job:
        target = normalize_magnet_or_target(target)
        if not target and not torrent_b64:
            raise ValueError("Nothing to download.")

        quality = normalize_quality(quality or self.cfg.media_quality)
        clean_mirrors = [
            m.strip()
            for m in (mirrors or [])
            if m and m.strip().lower().startswith(("http://", "https://", "ftp://"))
        ]

        if torrent_b64:
            try:
                base64.b64decode(torrent_b64, validate=True)
            except Exception as exc:  # noqa: BLE001
                raise ValueError("Invalid .torrent file payload.") from exc
            kind = "torrent"
            target = target or "Uploaded torrent"
        else:
            kind = kind or detect_kind(target)

        if kind == "url" and is_probably_playlist(target) and not playlist:
            raise ValueError(
                "That looks like a playlist or channel. Enable playlist mode to download it."
            )

        if force_engine:
            engine: Engine = force_engine
        elif kind in {"magnet", "torrent"} or clean_mirrors:
            engine = "aria2"
        elif kind == "url" and (playlist or audio_only or is_media_url(target)):
            engine = "ytdlp"
        else:
            engine = "aria2"

        # Pre-flight probe for ambiguous HTTP links (no file extension) so redirect
        # shorteners or social/HTML pages never save an 'index.html' via aria2.
        probed_name: str | None = None
        probe: dict[str, Any] = {}
        if engine == "aria2" and kind == "url" and HTTP_URL_RE.match(target):
            parsed_ext = Path(unquote(urlparse(target).path or "")).suffix.lower()
            probe = await self._probe_http_target(target)
            if parsed_ext not in DIRECT_FILE_EXTS and not _explicitly_requests_html(target):
                if probe.get("is_media_or_html"):
                    engine = "ytdlp"
                elif probe.get("filename"):
                    probed_name = str(probe["filename"])

        if engine == "aria2" and not Settings.find_tool("aria2c"):
            raise ValueError("aria2c is not installed, so this link cannot be downloaded.")

        extra: dict[str, Any] = {}
        if kind in {"magnet", "torrent"}:
            extra["availability"] = "swarm_ready"
            extra["availability_label"] = "Swarm Ready"
            extra["resumable"] = True
            extra["resume_label"] = "Resume Supported (Pieces)"
        elif probe:
            if probe.get("availability"):
                extra["availability"] = probe["availability"]
                extra["availability_label"] = probe.get("availability_label", "Available Online")
            if "resumable" in probe:
                extra["resumable"] = bool(probe["resumable"])
                extra["resume_label"] = probe.get(
                    "resume_label",
                    "Resume Supported (Byte-Range)" if probe["resumable"] else "No Resume Support",
                )
        else:
            extra["availability"] = "available"
            extra["availability_label"] = "Available Online"
            extra["resumable"] = True
            extra["resume_label"] = "Resume Supported"

        if torrent_b64:
            extra["torrent_b64"] = torrent_b64
        if clean_mirrors:
            extra["mirrors"] = clean_mirrors
        if custom_title and custom_title.strip():
            extra["custom_title"] = _sanitize_filename(custom_title.strip())
        elif probed_name:
            extra["probed_filename"] = _sanitize_filename(probed_name)
        if download_dir is not None:
            extra["download_dir"] = str(download_dir)

        initial_title = (
            extra.get("custom_title")
            or extra.get("probed_filename")
            or self._guess_title(target)
        )

        job = Job(
            id=uuid.uuid4().hex[:12],
            target=target,
            kind=kind,
            engine=engine,
            quality=quality,
            audio_only=audio_only,
            playlist=playlist,
            title=str(initial_title),
            direction="download",
            extra=extra,
        )
        async with self._lock:
            self.jobs[job.id] = job
            self.store.save_job(job)

        if engine == "aria2":
            await self._enqueue_aria2(job)
        else:
            self._spawn_task(self._run_ytdlp(job))
        return job

    async def _probe_http_target(self, url: str) -> dict[str, Any]:
        """Quickly inspect response headers/redirect URL, availability, and byte-range resume support."""
        parsed = urlparse(url)
        host = (parsed.hostname or "").lower().strip("[]")
        if host in {"localhost", "127.0.0.1", "::1"}:
            return {}
        try:
            async with httpx.AsyncClient(
                follow_redirects=True,
                timeout=3.5,
                headers={"User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36"},
            ) as client:
                resp = await client.head(url)
                status_code = resp.status_code
                accept_ranges = (resp.headers.get("accept-ranges") or "").lower()
                content_range = resp.headers.get("content-range")
                if status_code in {403, 405} or ("bytes" not in accept_ranges and "none" not in accept_ranges and status_code < 400):
                    async with client.stream("GET", url, headers={"Range": "bytes=0-0"}) as stream:
                        final_url = str(stream.url)
                        status_code = stream.status_code
                        ctype = (stream.headers.get("content-type") or "").lower()
                        disp = stream.headers.get("content-disposition")
                        accept_ranges = (stream.headers.get("accept-ranges") or accept_ranges).lower()
                        content_range = stream.headers.get("content-range") or content_range
                else:
                    final_url = str(resp.url)
                    ctype = (resp.headers.get("content-type") or "").lower()
                    disp = resp.headers.get("content-disposition")
        except Exception:  # noqa: BLE001
            return {}

        if status_code in {401, 403}:
            return {
                "availability": "login_required",
                "availability_label": f"Sign-In / Cookie Required (HTTP {status_code})",
                "resumable": False,
                "resume_label": "Resume Pending Auth",
            }
        if status_code >= 400:
            return {
                "availability": "unavailable",
                "availability_label": f"Unavailable (HTTP {status_code})",
                "resumable": False,
                "resume_label": "Resume Unavailable",
            }

        resumable = status_code == 206 or "bytes" in accept_ranges or bool(content_range)
        if is_media_url(final_url) or "text/html" in ctype or "application/xhtml" in ctype:
            return {
                "is_media_or_html": True,
                "final_url": final_url,
                "availability": "available",
                "availability_label": "Available Online",
                "resumable": True,
                "resume_label": "Resume Supported",
            }
        fname = _filename_from_disposition(disp)
        if not fname:
            tail = Path(unquote(urlparse(final_url).path or "")).name
            if tail and "." in tail and tail.lower() not in {"index.html", "index.htm"}:
                fname = tail
        return {
            "filename": fname,
            "final_url": final_url,
            "availability": "available",
            "availability_label": "Available Online",
            "resumable": resumable,
            "resume_label": "Resume Supported (Byte-Range)" if resumable else "No Resume Support",
        }

    def _guess_title(self, target: str) -> str:
        if MAGNET_RE.match(target):
            match = re.search(r"[?&]dn=([^&]+)", target)
            return unquote(match.group(1).replace("+", " ")) if match else "Magnet link"
        if URL_RE.match(target) or target.lower().startswith("file://"):
            tail = unquote(target.rstrip("/").split("/")[-1].split("?")[0])
            if tail and tail.lower() not in {"index.html", "index.htm", "share", "reel", "reels", "p", "watch"}:
                return tail
            host = (urlparse(target).hostname or "").replace("www.", "")
            return f"{host} media" if host else target[:60]
        return target[:60]

    def _job_download_dir(self, job: Job) -> Path:
        raw = job.extra.get("download_dir")
        if raw:
            p = Path(str(raw)).expanduser()
            with contextlib.suppress(OSError):
                p.mkdir(parents=True, exist_ok=True)
                return p
        return self.cfg.download_dir

    async def _enqueue_aria2(self, job: Job) -> None:
        target_dir = self._job_download_dir(job)
        job_mirrors = [
            str(m).strip()
            for m in (job.extra.get("mirrors") or [])
            if str(m).strip() and str(m).strip() != job.target
        ]
        options: dict[str, str] = {
            "dir": str(target_dir),
            "split": str(min(32, self.cfg.split + len(job_mirrors) * 4)),
            "max-connection-per-server": str(self.cfg.max_connections_per_server),
            "min-split-size": self.cfg.min_split_size,
        }
        custom_out = job.extra.get("custom_title") or job.extra.get("probed_filename")
        if custom_out and job.kind == "url":
            out_name = str(custom_out)
            src_ext = Path(unquote(urlparse(job.target).path or "")).suffix
            if "." not in Path(out_name).name and src_ext:
                out_name = f"{out_name}{src_ext}"
            options["out"] = out_name
        try:
            if job.kind == "magnet":
                options["bt-tracker"] = PUBLIC_BT_TRACKERS
                job.title = job.extra.get("custom_title") or self._guess_title(job.target)
                mag_uri = job.target
                if job_mirrors:
                    from urllib.parse import quote as _urlquote
                    ws_qs = "".join(f"&ws={_urlquote(m, safe='')}" for m in job_mirrors)
                    mag_uri = f"{mag_uri}{ws_qs}"
                job.gid = await self.rpc("aria2.addUri", [[mag_uri], options])
            elif job.kind == "torrent":
                options["bt-tracker"] = PUBLIC_BT_TRACKERS
                if job.extra.get("torrent_b64"):
                    payload = str(job.extra["torrent_b64"])
                else:
                    raw = _file_url_to_path(job.target)
                    data = await asyncio.to_thread(raw.read_bytes)
                    payload = base64.b64encode(data).decode()
                job.gid = await self.rpc("aria2.addTorrent", [payload, job_mirrors, options])
            else:
                uris = [job.target, *job_mirrors]
                job.gid = await self.rpc("aria2.addUri", [uris, options])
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
        target_dir = self._job_download_dir(job)
        custom_title = job.extra.get("custom_title")
        if custom_title and not job.playlist:
            outtmpl = str(target_dir / f"{_sanitize_filename(str(custom_title))}.%(ext)s")
        else:
            outtmpl = str(target_dir / "%(title).200B [%(id)s].%(ext)s")
        quality = normalize_quality(job.quality)
        ffmpeg = Settings.find_tool("ffmpeg")
        if job.audio_only:
            fmt = "bestaudio/best"
        elif ffmpeg:
            fmt = "bestvideo*+bestaudio/best"
        else:
            # Without ffmpeg, yt-dlp cannot merge split DASH video+audio streams;
            # select the best pre-merged stream so high-res pages still download cleanly.
            fmt = "best/bestvideo*+bestaudio"

        ytdlp_bin = Settings.find_tool("yt-dlp")
        launcher = [ytdlp_bin] if ytdlp_bin else [sys.executable, "-m", "yt_dlp"]

        cmd = [
            *launcher,
            "--no-color",
            "--newline",
            "--progress",
            "--no-quiet",
            "--continue",
            "--no-cache-dir",
            "--windows-filenames",
            "--trim-filenames", "200",
            "--concurrent-fragments", "8",
            "--socket-timeout", "15",
            "-P", str(target_dir),
            "-o", outtmpl,
            "-f", fmt,
            "--print", "after_move:__KESTREL_FILE__%(filepath)s",
            "--print", "before_dl:__KESTREL_TITLE__%(title)s",
            "--print", "before_dl:__KESTREL_RES__%(height)s",
            "--print", "before_dl:__KESTREL_TOTAL__%(filesize,filesize_approx)s",
        ]
        if not job.audio_only:
            sort_keys: list[str] = [f"res:{quality}"] if quality != "best" else ["res"]
            if self.cfg.media_container == "mp4":
                sort_keys += ["vext:mp4", "aext:m4a"]
            cmd += ["-S", ",".join(sort_keys)]
        if not job.playlist:
            cmd.append("--no-playlist")
        else:
            playlist_tmpl = str(
                target_dir
                / "%(playlist_title)s"
                / "%(playlist_index)03d - %(title).150B.%(ext)s"
            )
            cmd += ["--yes-playlist", "-o", f"playlist:{playlist_tmpl}"]
        if job.audio_only:
            if ffmpeg:
                cmd += ["--extract-audio", "--audio-format", "mp3", "--audio-quality", "0"]
        else:
            container = self.cfg.media_container
            merge_fmt = "mp4/mkv" if container == "mp4" else container
            if ffmpeg:
                cmd += ["--merge-output-format", merge_fmt]
        aria2 = Settings.find_tool("aria2c")
        if aria2:
            # yt-dlp requires '[PROTO:]NAME_OR_PATH' (NOT 'aria2c:/path', which fails
            # with 'No such external downloader'). Use aria2c for direct HTTP/FTP
            # streams and keep yt-dlp's native downloader for HLS/DASH manifests so
            # 4K/8K segmented streams never break.
            cmd += [
                "--downloader", f"http,ftp:{aria2}",
                "--downloader", "dash,m3u8:native",
                "--downloader-args",
                f"aria2c:-x{self.cfg.max_connections_per_server} -s{self.cfg.split} "
                "-k1M --file-allocation=none --summary-interval=1",
            ]
        if ffmpeg:
            cmd += ["--ffmpeg-location", ffmpeg]
        if self.cfg.cookies_file:
            cf = Path(self.cfg.cookies_file).expanduser()
            if cf.is_file():
                cmd += ["--cookies", str(cf)]
        elif self.cfg.cookies_from_browser in {"chrome", "chromium", "firefox", "edge", "brave", "safari", "opera", "vivaldi"}:
            cmd += ["--cookies-from-browser", self.cfg.cookies_from_browser]
        cmd.append(job.target)
        return cmd

    async def _run_ytdlp(self, job: Job) -> None:
        async with self._get_ytdlp_sem():
            if job.state in {"paused", "removed"}:
                return
            cmd = self._ytdlp_cmd(job)
            log.info("yt-dlp start for %s", job.target)
            job.state = "active"
            job.error = None
            job.updated_at = time.time()
            self.store.save_job(job)

            last_error_line: str | None = None
            try:
                proc = await asyncio.create_subprocess_exec(
                    *cmd,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.STDOUT,
                )
            except Exception as exc:  # noqa: BLE001
                job.state = "error"
                job.error = f"Could not launch yt-dlp: {exc}"
                job.speed = 0
                job.finished_at = time.time()
                job.updated_at = time.time()
                self.store.save_job(job)
                return

            self._proc[job.id] = proc
            try:
                assert proc.stdout is not None
                # yt-dlp's --progress lines are carriage-return separated on a TTY
                # but newline separated when piped, so reading lines is correct here.
                async for raw in proc.stdout:
                    line = raw.decode(errors="replace").strip()
                    if not line:
                        continue
                    if line.startswith("__KESTREL_TITLE__"):
                        job.title = line[len("__KESTREL_TITLE__") :].strip() or job.title
                    elif line.startswith("__KESTREL_RES__"):
                        res = line[len("__KESTREL_RES__") :].strip()
                        if res and res.isdigit():
                            job.extra["height"] = int(res)
                    elif line.startswith("__KESTREL_TOTAL__"):
                        tot = line[len("__KESTREL_TOTAL__") :].strip()
                        if tot and tot.isdigit() and int(tot) > 0:
                            job.extra["full_total"] = int(tot)
                            job.total = int(tot)
                    elif line.startswith("__KESTREL_FILE__"):
                        job.file_path = line[len("__KESTREL_FILE__") :].strip()
                    elif line.startswith("ERROR:"):
                        last_error_line = line[len("ERROR:") :].strip() or line
                    else:
                        self._apply_progress(job, line)
                    job.updated_at = time.time()
                code = await proc.wait()
            except asyncio.CancelledError:
                if proc.returncode is None:
                    with contextlib.suppress(ProcessLookupError):
                        proc.kill()
                raise
            finally:
                if self._proc.get(job.id) is proc:
                    self._proc.pop(job.id, None)

            # Respect explicit user pause/cancel initiated while the process ran.
            if job.state in {"paused", "removed"}:
                job.speed = 0
                job.updated_at = time.time()
                self.store.save_job(job)
                return

            if code == 0:
                job.state = "complete"
                if not job.file_path:
                    job.file_path = await asyncio.to_thread(self._find_output, job)
                if job.file_path and Path(job.file_path).is_file():
                    with contextlib.suppress(OSError):
                        actual_sz = Path(job.file_path).stat().st_size
                        if actual_sz > 0:
                            job.total = actual_sz
                job.completed = job.total or job.completed
                job.speed = 0
                job.finished_at = time.time()
            else:
                job.state = "error"
                job.speed = 0
                job.finished_at = time.time()
                job.error = (
                    last_error_line
                    or job.error
                    or "yt-dlp exited with an error — see the log."
                )
            job.updated_at = time.time()
            self.store.save_job(job)

    def _apply_progress(self, job: Job, line: str) -> None:
        """Parse yt-dlp progress lines and accumulate multi-part (DASH video+audio) sizes."""
        if "[download] Destination:" in line:
            prev_part = int(job.extra.get("_cur_part_total", 0))
            prev_done = int(job.extra.get("_cur_part_done", 0))
            job.extra["_done_parts"] = int(job.extra.get("_done_parts", 0)) + max(prev_part, prev_done)
            job.extra["_cur_part_total"] = 0
            job.extra["_cur_part_done"] = 0

        done_parts = int(job.extra.get("_done_parts", 0))
        full_total = int(job.extra.get("full_total", 0))

        size = re.search(r"of\s+~?\s*([\d.]+)([KMGT]?)i?B", line)
        if size:
            num, unit = size.groups()
            factor = {"": 1, "K": 1024, "M": 1024**2, "G": 1024**3, "T": 1024**4}[unit]
            part_bytes = int(float(num) * factor)
            job.extra["_cur_part_total"] = part_bytes
            combined_total = done_parts + part_bytes
            job.total = max(full_total, combined_total, job.total if job.total != 10000 else 0)

        m = re.search(r"(\d+(?:\.\d+)?)%", line)
        if m:
            pct = float(m.group(1))
            cur_part_total = int(job.extra.get("_cur_part_total", 0))
            if cur_part_total > 0:
                cur_done = int(cur_part_total * pct / 100)
                job.extra["_cur_part_done"] = cur_done
                job.completed = done_parts + cur_done
                if job.total < job.completed:
                    job.total = job.completed
            elif job.total and job.total != 10000:
                job.completed = int(job.total * pct / 100)
            else:
                job.completed = int(pct * 100)
                job.total = 10000
        speed = re.search(r"(?:at\s+|DL:\s*)([\d.]+)([KMGT]?)i?B(?:/s)?", line)
        if speed:
            num, unit = speed.groups()
            factor = {"": 1, "K": 1024, "M": 1024**2, "G": 1024**3, "T": 1024**4}[unit]
            job.speed = int(float(num) * factor)
        eta = re.search(r"ETA\s+(?:(\d+):)?(\d+):(\d+)", line)
        if eta:
            hrs = int(eta.group(1) or 0)
            mins = int(eta.group(2))
            secs = int(eta.group(3))
            job.eta = hrs * 3600 + mins * 60 + secs
        if "[download]" in line and "Destination:" in line:
            dest = line.split("Destination:")[-1].strip()
            if not job.title or job.title == self._guess_title(job.target):
                job.title = Path(dest).name

    def _find_output(self, job: Job) -> str | None:
        """Fallback when yt-dlp did not print a final path."""
        if not self.cfg.download_dir.exists():
            return None
        items: list[tuple[float, Path]] = []
        for path in self.cfg.download_dir.rglob("*"):
            if path.name.endswith((".part", ".aria2", ".ytdl")):
                continue
            with contextlib.suppress(OSError):
                st = path.stat()
                if path.is_file() and st.st_mtime >= job.created_at - 2:
                    items.append((st.st_mtime, path))
        items.sort(key=lambda item: item[0], reverse=True)
        return str(items[0][1]) if items else None

    # ------------------------------------------------------------------ #
    # Control
    # ------------------------------------------------------------------ #
    async def pause(self, job_id: str) -> Job:
        job = self._get(job_id)
        if job.engine == "aria2" and job.gid:
            await self.rpc("aria2.forcePause", [job.gid])
            job.state = "paused"
        elif job.engine == "ytdlp":
            job.state = "paused"
            proc = self._proc.get(job.id)
            if proc and proc.returncode is None:
                with contextlib.suppress(ProcessLookupError):
                    proc.terminate()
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
        elif job.engine == "ytdlp" and job.id not in self._proc:
            job.state = "queued"
            self._spawn_task(self._run_ytdlp(job))
        job.updated_at = time.time()
        self.store.save_job(job)
        return job

    async def cancel(self, job_id: str, *, delete_file: bool = False) -> Job:
        job = self._get(job_id)
        job.state = "removed"
        if job.engine == "aria2" and job.gid:
            with contextlib.suppress(Exception):
                await self.rpc("aria2.forceRemove", [job.gid])
            with contextlib.suppress(Exception):
                await self.rpc("aria2.removeDownloadResult", [job.gid])
        else:
            proc = self._proc.get(job.id)
            if proc and proc.returncode is None:
                with contextlib.suppress(ProcessLookupError):
                    proc.kill()
        job.speed = 0
        job.finished_at = time.time()
        job.updated_at = time.time()
        if delete_file and job.file_path:
            with contextlib.suppress(OSError):
                Path(job.file_path).unlink(missing_ok=True)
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
            self._spawn_task(self._run_ytdlp(job))
        return job

    async def remove(self, job_id: str) -> None:
        job = self.jobs.pop(job_id, None)
        if job and job.engine == "aria2" and job.gid and self._client:
            with contextlib.suppress(Exception):
                await self.rpc("aria2.removeDownloadResult", [job.gid])
        self.store.delete_job(job_id)

    async def pause_all(self) -> int:
        count = 0
        for jid, job in list(self.jobs.items()):
            if job.state in ACTIVE_STATES | {"queued"}:
                with contextlib.suppress(Exception):
                    await self.pause(jid)
                    count += 1
        return count

    async def resume_all(self) -> int:
        count = 0
        for jid, job in list(self.jobs.items()):
            if job.state == "paused":
                with contextlib.suppress(Exception):
                    await self.resume(jid)
                    count += 1
        return count

    async def clear_finished(self) -> int:
        finished_ids = [
            jid for jid, job in self.jobs.items() if job.state in TERMINAL_STATES
        ]
        for jid in finished_ids:
            job = self.jobs.pop(jid, None)
            if job and job.engine == "aria2" and job.gid and self._client:
                with contextlib.suppress(Exception):
                    await self.rpc("aria2.removeDownloadResult", [job.gid])
        self.store.clear_finished()
        return len(finished_ids)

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
        aria_jobs = [
            j
            for j in self.jobs.values()
            if j.engine == "aria2" and j.gid and j.state not in TERMINAL_STATES
        ]
        if aria_jobs and self._client:
            keys = [
                "status", "totalLength", "completedLength", "downloadSpeed",
                "connections", "errorMessage", "files", "bittorrent", "seeder",
            ]
            try:
                results = await self.rpc_batch(
                    [("aria2.tellStatus", [j.gid, keys]) for j in aria_jobs if j.gid]
                )
            except Exception as exc:  # noqa: BLE001
                log.debug("status batch failed: %s", exc)
                results = []
            for job, status in zip(aria_jobs, results, strict=False):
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

        bt_name = ((status.get("bittorrent") or {}).get("info") or {}).get("name")
        files = status.get("files") or []
        if files:
            path = files[0].get("path")
            if path:
                job.file_path = path
                if bt_name:
                    job.title = bt_name
                elif not job.title or job.title == self._guess_title(job.target):
                    job.title = Path(path).name

        state = status.get("status")
        is_seeder = str(status.get("seeder", "")).lower() == "true"
        previous = job.state
        if state in {"active", "waiting"}:
            job.state = "seeding" if (is_seeder and job.kind in {"magnet", "torrent"}) else "active"
        elif state == "paused":
            job.state = "paused"
        elif state == "complete":
            if (
                job.kind == "url"
                and not job.extra.get("html_fallback_attempted")
                and not _explicitly_requests_html(job.target)
                and job.file_path
                and _looks_like_html_file(Path(job.file_path))
            ):
                self._handoff_html_to_ytdlp(job)
                return
            job.state = "complete"
            job.completed = job.total or job.completed
            job.speed = 0
            job.finished_at = job.finished_at or time.time()
        elif state in {"error", "removed"}:
            if previous == "removed":
                job.state = "removed"
            else:
                job.state = "error"
                job.error = status.get("errorMessage") or "aria2 reported an error."
            job.speed = 0
            job.finished_at = job.finished_at or time.time()

        if previous != job.state or job.state in ACTIVE_STATES:
            job.updated_at = time.time()
            self.store.save_job(job)

    def _handoff_html_to_ytdlp(self, job: Job) -> None:
        """Delete a stray HTML page downloaded by aria2 and re-run via yt-dlp."""
        log.info("HTML response detected for %s; handing off to yt-dlp", job.target)
        old_path = job.file_path
        old_gid = job.gid
        if old_path:
            with contextlib.suppress(OSError):
                Path(old_path).unlink(missing_ok=True)
            with contextlib.suppress(OSError):
                Path(f"{old_path}.aria2").unlink(missing_ok=True)
        job.extra["html_fallback_attempted"] = True
        job.engine = "ytdlp"
        job.gid = None
        job.file_path = None
        job.title = self._guess_title(job.target)
        job.state = "queued"
        job.total = 0
        job.completed = 0
        job.speed = 0
        job.connections = 0
        job.eta = 0
        job.error = None
        job.finished_at = None
        job.updated_at = time.time()
        self.store.save_job(job)
        if old_gid and self._client:
            self._spawn_task(self._cleanup_aria_gid(old_gid))
        self._spawn_task(self._run_ytdlp(job))

    async def _cleanup_aria_gid(self, gid: str) -> None:
        with contextlib.suppress(Exception):
            await self.rpc("aria2.removeDownloadResult", [gid])

    async def _reconcile(self) -> None:
        """After a restart, reconcile jobs whose engine process is no longer alive."""
        for job in list(self.jobs.values()):
            if job.state not in ACTIVE_STATES | {"queued", "paused"}:
                continue
            if job.engine == "ytdlp":
                if job.state in ACTIVE_STATES | {"queued"}:
                    if job.file_path and Path(job.file_path).exists():
                        job.state = "complete"
                        job.finished_at = job.finished_at or time.time()
                    else:
                        job.state = "error"
                        job.error = "Interrupted by a restart. Press Retry to continue."
                    job.speed = 0
                    job.updated_at = time.time()
                    self.store.save_job(job)
                continue

            if not self._client:
                job.state = "error"
                job.error = self.startup_error or "aria2 is not running."
                job.speed = 0
                job.updated_at = time.time()
                self.store.save_job(job)
                continue

            if not job.gid:
                job.state = "error"
                job.error = "Lost track of this download after a restart."
                job.speed = 0
                job.updated_at = time.time()
                self.store.save_job(job)
                continue
            try:
                await self.rpc("aria2.tellStatus", [job.gid])
            except Exception:  # noqa: BLE001
                if job.file_path and Path(job.file_path).exists() and not Path(f"{job.file_path}.aria2").exists():
                    job.state = "complete"
                    job.finished_at = job.finished_at or time.time()
                else:
                    job.state = "error"
                    job.error = "Interrupted by a restart. Press Retry to continue."
                job.speed = 0
                job.updated_at = time.time()
                self.store.save_job(job)

    # ------------------------------------------------------------------ #
    # Introspection
    # ------------------------------------------------------------------ #
    def snapshot(self) -> dict[str, Any]:
        jobs = sorted(self.jobs.values(), key=lambda j: j.created_at, reverse=True)
        active = [j for j in jobs if j.state in ACTIVE_STATES]
        speed = sum(j.speed for j in active)
        return {
            "jobs": [j.public() for j in jobs],
            "active": len(active),
            "speed": speed,
            "speed_h": human_size(speed) + "/s",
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
        ytdlp_speed = sum(
            j.speed for j in self.jobs.values() if j.engine == "ytdlp" and j.state in ACTIVE_STATES
        )
        ytdlp_active = sum(
            1 for j in self.jobs.values() if j.engine == "ytdlp" and j.state in ACTIVE_STATES
        )
        return {
            "download_speed": int(stat.get("downloadSpeed", 0) or 0) + ytdlp_speed,
            "upload_speed": int(stat.get("uploadSpeed", 0) or 0),
            "num_active": int(stat.get("numActive", 0) or 0) + ytdlp_active,
            "num_waiting": int(stat.get("numWaiting", 0) or 0),
            "num_stopped": int(stat.get("numStopped", 0) or 0),
        }

    async def apply_settings(self, **values: Any) -> None:
        """Live-apply global limits to aria2 and yt-dlp without a restart."""
        if "max_concurrent" in values:
            self.cfg.max_concurrent = int(values["max_concurrent"])
            self._ytdlp_sem = asyncio.Semaphore(max(1, self.cfg.max_concurrent))
        if "max_speed" in values:
            self.cfg.max_overall_speed = str(values["max_speed"])
        if "split" in values:
            self.cfg.split = int(values["split"])
        if "download_dir" in values:
            self.cfg.download_dir = Path(values["download_dir"]).expanduser()

        if not self._client:
            return
        aria_opts: dict[str, str] = {}
        if "max_speed" in values:
            aria_opts["max-overall-download-limit"] = parse_speed(values["max_speed"])
        if "max_concurrent" in values:
            aria_opts["max-concurrent-downloads"] = str(int(values["max_concurrent"]))
        if "split" in values:
            aria_opts["split"] = str(int(values["split"]))
        if "download_dir" in values:
            aria_opts["dir"] = str(self.cfg.download_dir)
        if aria_opts:
            await self.rpc("aria2.changeGlobalOption", [aria_opts])


def verdict(url: str) -> dict[str, Any]:
    """Cheap, offline classification used by the paste-box hint."""
    kind = detect_kind(url)
    labels = {
        "magnet": ("Magnet link", "BitTorrent via aria2"),
        "torrent": ("Torrent file", "BitTorrent via aria2"),
        "url": ("Link", "Direct download, multi-connection"),
    }
    title, engine = labels[kind]
    if kind == "url":
        if is_probably_playlist(url):
            title, engine = "Playlist / channel", "Media via yt-dlp"
        elif is_media_url(url):
            title, engine = "Media page", "Media via yt-dlp"
    return {"kind": kind, "label": title, "engine": engine}
