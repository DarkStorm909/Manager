"""Configuration and on-disk locations.

Everything is overridable by environment variable so the app can be run from a
different directory, but the defaults are chosen so a fresh clone works with no
configuration at all.
"""

from __future__ import annotations

import os
import re
import shutil
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any


def load_dotenv(path: Path | None = None) -> None:
    """Populate ``os.environ`` from a ``.env`` file without overriding set vars."""
    candidates = [path] if path else [Path.cwd() / ".env", Path(__file__).resolve().parent.parent / ".env"]
    for candidate in candidates:
        if not candidate or not candidate.is_file():
            continue
        try:
            text = candidate.read_text(encoding="utf-8")
        except OSError:
            continue
        for raw_line in text.splitlines():
            line = raw_line.strip()
            if not line or line.startswith("#"):
                continue
            if line.startswith("export "):
                line = line[len("export ") :].strip()
            if "=" not in line:
                continue
            key, value = line.split("=", 1)
            key = key.strip()
            value = value.strip()
            if not key:
                continue
            if len(value) >= 2 and value[0] == value[-1] and value[0] in {'"', "'"}:
                value = value[1:-1]
            elif " #" in value:
                value = value.split(" #", 1)[0].rstrip()
            os.environ.setdefault(key, value)
        break


load_dotenv()


QUALITY_ALIASES: dict[str, str] = {
    "best": "best",
    "max": "best",
    "8k": "4320",
    "4320p": "4320",
    "4320": "4320",
    "4k": "2160",
    "uhd": "2160",
    "2160p": "2160",
    "2160": "2160",
    "2k": "1440",
    "qhd": "1440",
    "1440p": "1440",
    "1440": "1440",
    "fhd": "1080",
    "1080p": "1080",
    "1080": "1080",
    "hd": "720",
    "720p": "720",
    "720": "720",
    "sd": "480",
    "480p": "480",
    "480": "480",
    "360p": "360",
    "360": "360",
}
VALID_QUALITIES = {"best", "4320", "2160", "1440", "1080", "720", "480", "360"}


def normalize_quality(value: str | None) -> str:
    if not value:
        return "best"
    cleaned = value.strip().lower()
    return QUALITY_ALIASES.get(cleaned, "best")


def _bool(name: str, default: bool) -> bool:
    raw = os.getenv(name)
    if raw is None:
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


def _int(name: str, default: int) -> int:
    try:
        return int(os.getenv(name, "").strip())
    except (TypeError, ValueError):
        return default


def _default_download_dir() -> Path:
    env = os.getenv("KESTREL_DOWNLOAD_DIR")
    if env:
        return Path(env).expanduser()
    # On Android (Termux), always prefer /storage/emulated/0/Download/Kestrel
    # so Android's Files and Gallery apps can see finished downloads directly.
    shared = Path("/storage/emulated/0")
    shared_dl = shared / "Download"
    for probe in (shared_dl, shared):
        try:
            if probe.is_dir() and os.access(probe, os.W_OK):
                return shared_dl / "Kestrel"
        except OSError:
            continue
    termux_dl = Path.home() / "storage" / "downloads"
    try:
        if termux_dl.is_dir() and os.access(termux_dl, os.W_OK):
            return Path("/storage/emulated/0/Download/Kestrel")
    except OSError:
        pass
    return Path.home() / "Downloads" / "Kestrel"


@dataclass
class Settings:
    # Where finished files land. Created if missing.
    download_dir: Path = field(default_factory=_default_download_dir)

    # State (queue, history, settings) lives here.
    state_dir: Path = field(
        default_factory=lambda: Path(
            os.getenv("KESTREL_STATE_DIR") or (Path.home() / ".kestrel")
        ).expanduser()
    )

    host: str = field(default_factory=lambda: os.getenv("KESTREL_HOST", "127.0.0.1"))
    port: int = field(default_factory=lambda: _int("KESTREL_PORT", 8777))

    # Parallelism for direct HTTP downloads.
    split: int = field(default_factory=lambda: _int("KESTREL_SPLIT", 8))
    max_connections_per_server: int = field(
        default_factory=lambda: _int("KESTREL_MAX_CONN", 8)
    )
    min_split_size: str = field(default_factory=lambda: os.getenv("KESTREL_MIN_SPLIT", "1M"))

    # Global speed cap, e.g. "5M" or "0" for unlimited.
    max_overall_speed: str = field(
        default_factory=lambda: os.getenv("KESTREL_MAX_SPEED", "0")
    )

    # Media defaults.
    media_container: str = field(default_factory=lambda: os.getenv("KESTREL_CONTAINER", "mp4"))
    media_quality: str = field(
        default_factory=lambda: normalize_quality(os.getenv("KESTREL_QUALITY", "best"))
    )

    # Security: only bind loopback unless the user explicitly opts out.
    allow_remote: bool = field(default_factory=lambda: _bool("KESTREL_ALLOW_REMOTE", False))

    # Optional browser cookie extraction ("chrome", "firefox", "edge", "brave") or cookies.txt path
    cookies_from_browser: str = field(
        default_factory=lambda: os.getenv("KESTREL_COOKIES_BROWSER", "")
    )
    cookies_file: str = field(
        default_factory=lambda: os.getenv("KESTREL_COOKIES_FILE", "")
    )

    max_concurrent: int = field(default_factory=lambda: _int("KESTREL_MAX_CONCURRENT", 3))

    @property
    def db_path(self) -> Path:
        return self.state_dir / "kestrel.db"

    def ensure_dirs(self) -> None:
        self.download_dir.mkdir(parents=True, exist_ok=True)
        self.state_dir.mkdir(parents=True, exist_ok=True)

    def apply_saved(self, saved: dict[str, Any]) -> None:
        """Apply persisted UI settings loaded from SQLite."""
        if not saved:
            return
        if isinstance(saved.get("max_speed"), str):
            self.max_overall_speed = saved["max_speed"]
        if isinstance(saved.get("max_concurrent"), int) and 1 <= saved["max_concurrent"] <= 20:
            self.max_concurrent = saved["max_concurrent"]
        if isinstance(saved.get("split"), int) and 1 <= saved["split"] <= 32:
            self.split = saved["split"]
        if isinstance(saved.get("quality"), str) and saved["quality"]:
            self.media_quality = normalize_quality(saved["quality"])
        if isinstance(saved.get("container"), str) and saved["container"]:
            self.media_container = saved["container"]
        if isinstance(saved.get("cookies_from_browser"), str):
            self.cookies_from_browser = saved["cookies_from_browser"].strip().lower()
        if isinstance(saved.get("cookies_file"), str):
            self.cookies_file = saved["cookies_file"].strip()
        if isinstance(saved.get("download_dir"), str) and saved["download_dir"].strip():
            candidate = Path(saved["download_dir"]).expanduser()
            try:
                candidate.mkdir(parents=True, exist_ok=True)
                if candidate.is_dir() and os.access(candidate, os.W_OK):
                    self.download_dir = candidate
            except OSError:
                pass

    # ---- tool discovery -------------------------------------------------
    @staticmethod
    def find_tool(name: str) -> str | None:
        """Locate a required binary, allowing an env override."""
        env_key = re.sub(r"[^A-Z0-9]+", "_", name.upper())
        keys = [f"KESTREL_{env_key}_PATH"]
        if name == "aria2c":
            keys.append("KESTREL_ARIA2_PATH")
        for key in keys:
            override = os.getenv(key)
            if override is not None:
                override = override.strip()
                if not override:
                    continue
                target = Path(override).expanduser()
                if target.is_file() and os.access(target, os.X_OK):
                    return str(target)
                return None
        return shutil.which(name)


settings = Settings()


def missing_tools() -> list[str]:
    """Return the names of required binaries that are not installed."""
    return [tool for tool in ("aria2c", "ffmpeg") if not Settings.find_tool(tool)]
