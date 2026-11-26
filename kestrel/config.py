"""Configuration and on-disk locations.

Everything is overridable by environment variable so the app can be run from a
different directory, but the defaults are chosen so a fresh clone works with no
configuration at all.
"""

from __future__ import annotations

import os
import shutil
from dataclasses import dataclass, field
from pathlib import Path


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


@dataclass
class Settings:
    # Where finished files land. Created if missing.
    download_dir: Path = field(
        default_factory=lambda: Path(
            os.getenv("KESTREL_DOWNLOAD_DIR")
            or (Path.home() / "Downloads" / "Kestrel")
        ).expanduser()
    )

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
    media_quality: str = field(default_factory=lambda: os.getenv("KESTREL_QUALITY", "best"))

    # Security: only bind loopback unless the user explicitly opts out.
    allow_remote: bool = field(default_factory=lambda: _bool("KESTREL_ALLOW_REMOTE", False))

    max_concurrent: int = field(default_factory=lambda: _int("KESTREL_MAX_CONCURRENT", 3))

    @property
    def db_path(self) -> Path:
        return self.state_dir / "kestrel.db"

    def ensure_dirs(self) -> None:
        self.download_dir.mkdir(parents=True, exist_ok=True)
        self.state_dir.mkdir(parents=True, exist_ok=True)

    # ---- tool discovery -------------------------------------------------
    @staticmethod
    def find_tool(name: str) -> str | None:
        """Locate a required binary, allowing an env override."""
        override = os.getenv(f"KESTREL_{name.upper()}_PATH")
        if override and Path(override).exists():
            return override
        return shutil.which(name)


settings = Settings()


def missing_tools() -> list[str]:
    """Return the names of required binaries that are not installed."""
    return [tool for tool in ("aria2c", "ffmpeg") if not Settings.find_tool(tool)]
