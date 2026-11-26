"""SQLite persistence for jobs and settings.

The queue is the source of truth in memory; this keeps it across restarts.
WAL mode so reads never block the poll loop's writes.
"""

from __future__ import annotations

import json
import sqlite3
import threading
import time
from dataclasses import asdict
from pathlib import Path
from typing import Any, TYPE_CHECKING

if TYPE_CHECKING:  # pragma: no cover
    from .queue import Job

SCHEMA = """
CREATE TABLE IF NOT EXISTS jobs (
    id          TEXT PRIMARY KEY,
    created_at  REAL NOT NULL,
    updated_at  REAL NOT NULL,
    state       TEXT NOT NULL,
    payload     TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_jobs_created ON jobs(created_at DESC);

CREATE TABLE IF NOT EXISTS settings (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
"""


class Store:
    """Thread-safe enough for our use: one process, short transactions."""

    def __init__(self, path: Path) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        self.path = path
        self._lock = threading.Lock()
        self._conn = sqlite3.connect(path, check_same_thread=False)
        self._conn.execute("PRAGMA journal_mode=WAL")
        self._conn.execute("PRAGMA synchronous=NORMAL")
        self._conn.executescript(SCHEMA)
        self._conn.commit()

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    # ---- jobs ---------------------------------------------------------
    def save_job(self, job: "Job") -> None:
        payload = json.dumps(asdict(job), default=str)
        with self._lock:
            self._conn.execute(
                "INSERT INTO jobs (id, created_at, updated_at, state, payload) "
                "VALUES (?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET "
                "updated_at=excluded.updated_at, state=excluded.state, payload=excluded.payload",
                (job.id, job.created_at, time.time(), job.state, payload),
            )
            self._conn.commit()

    def load_jobs(self) -> list["Job"]:
        from .queue import Job

        with self._lock:
            rows = self._conn.execute(
                "SELECT payload FROM jobs ORDER BY created_at DESC"
            ).fetchall()
        jobs: list[Job] = []
        for (payload,) in rows:
            try:
                data = json.loads(payload)
                jobs.append(Job(**data))
            except (json.JSONDecodeError, TypeError):
                continue
        return jobs

    def delete_job(self, job_id: str) -> None:
        with self._lock:
            self._conn.execute("DELETE FROM jobs WHERE id=?", (job_id,))
            self._conn.commit()

    def clear_finished(self) -> int:
        """Remove completed / failed / cancelled rows. Returns rows removed."""
        with self._lock:
            cursor = self._conn.execute(
                "DELETE FROM jobs WHERE state IN ('complete','error','removed')"
            )
            self._conn.commit()
            return cursor.rowcount

    # ---- settings -----------------------------------------------------
    def get_settings(self) -> dict[str, Any]:
        with self._lock:
            rows = self._conn.execute("SELECT key, value FROM settings").fetchall()
        out: dict[str, Any] = {}
        for key, value in rows:
            try:
                out[key] = json.loads(value)
            except json.JSONDecodeError:
                out[key] = value
        return out

    def put_settings(self, values: dict[str, Any]) -> None:
        with self._lock:
            for key, value in values.items():
                self._conn.execute(
                    "INSERT INTO settings (key, value) VALUES (?,?) "
                    "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                    (key, json.dumps(value)),
                )
            self._conn.commit()
