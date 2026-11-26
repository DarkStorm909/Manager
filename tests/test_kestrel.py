"""Kestrel test suite.

No network access required: every download in these tests goes to a local
range-capable HTTP server that the suite starts itself. The aria2 binary is
required for the engine tests and skipped if absent.

    pytest -q
"""

from __future__ import annotations

import http.server
import os
import re
import socket
import threading
import time
from pathlib import Path

import pytest

# Configure isolated paths BEFORE importing the app.
_TMP = Path(__file__).parent / "_tmp"
os.environ.setdefault("KESTREL_DOWNLOAD_DIR", str(_TMP / "downloads"))
os.environ.setdefault("KESTREL_STATE_DIR", str(_TMP / "state"))
os.environ.setdefault("KESTREL_SPLIT", "4")
os.environ.setdefault("KESTREL_MAX_CONN", "4")
# Cap the engine so a 3 MB local file takes long enough to pause. Without this
# the whole download finishes inside a single poll interval and pause/resume
# cannot be exercised at all.
os.environ.setdefault("KESTREL_MAX_SPEED", "1M")

from fastapi.testclient import TestClient  # noqa: E402

from kestrel.config import Settings  # noqa: E402
from kestrel.queue import (  # noqa: E402
    detect_kind,
    human_size,
    is_probably_playlist,
    parse_speed,
)
from kestrel.server import app  # noqa: E402

HEADERS = {"x-kestrel": "1"}
BLOB = os.urandom(3 * 1024 * 1024)  # 3 MB, range capable
SLOW_PAUSE = 0.004  # seconds between 16 KB writes when the client asks for ?slow


# --------------------------------------------------------------------------- #
# A local, range-capable file server
# --------------------------------------------------------------------------- #
class RangeHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_HEAD(self) -> None:  # noqa: N802
        self._serve(head=True)

    def do_GET(self) -> None:  # noqa: N802
        self._serve()

    def _serve(self, head: bool = False) -> None:
        slow = "slow" in self.path
        # Distinct filenames per variant: a repeated name makes aria2 see an
        # already-complete file and finish instantly, which would make this
        # suite's pause/cancel assertions meaningless.
        self._name = "slow.bin" if slow else "blob.bin"
        size = len(BLOB)
        start, end, code = 0, size - 1, 200
        header = self.headers.get("Range")
        if header:
            match = re.match(r"bytes=(\d*)-(\d*)", header)
            if match:
                start = int(match.group(1) or 0)
                end = int(match.group(2)) if match.group(2) else size - 1
                end = min(end, size - 1)
                code = 206
        length = end - start + 1
        self.send_response(code)
        if getattr(self, "_name", None):
            self.send_header(
                "Content-Disposition", f'attachment; filename="{self._name}"'
            )
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        if code == 206:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        if head:
            return
        if not slow:
            self.wfile.write(BLOB[start : end + 1])
            return
        # Trickle the body out so a pause can always land mid-transfer.
        sent = start
        try:
            while sent <= end:
                chunk = BLOB[sent : min(sent + 16384, end + 1)]
                if not chunk:
                    break
                self.wfile.write(chunk)
                sent += len(chunk)
                time.sleep(SLOW_PAUSE)
        except (BrokenPipeError, ConnectionResetError):
            return

    def log_message(self, *_: object) -> None:
        return


@pytest.fixture(scope="session")
def file_server():
    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    server = http.server.ThreadingHTTPServer(("127.0.0.1", port), RangeHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    yield f"http://127.0.0.1:{port}/blob.bin"


@pytest.fixture(scope="session")
def slow_url(file_server):
    # /slow.bin is a different output filename than /blob.bin on purpose.
    return file_server.replace("/blob.bin", "/slow.bin") + "?slow"
    server.shutdown()


@pytest.fixture(scope="session")
def client():
    # base_url gives a loopback Host header, matching how the UI is served.
    with TestClient(app, base_url="http://127.0.0.1:8777", headers=HEADERS) as test_client:
        yield test_client


def wait_for(client: TestClient, job_id: str, states: set[str], timeout: float = 40.0) -> dict:
    deadline = time.time() + timeout
    last: dict = {}
    while time.time() < deadline:
        response = client.get("/api/state")
        assert response.status_code == 200
        for job in response.json()["jobs"]:
            if job["id"] == job_id:
                last = job
                if job["state"] in states:
                    return job
        time.sleep(0.2)
    raise AssertionError(f"job {job_id} never reached {states}; last={last}")


# --------------------------------------------------------------------------- #
# Pure helpers
# --------------------------------------------------------------------------- #
@pytest.mark.parametrize(
    "target,expected",
    [
        ("magnet:?xt=urn:btih:abc&dn=file", "magnet"),
        ("https://example.com/a.zip", "url"),
        ("ftp://example.com/a.iso", "url"),
        ("http://example.com", "url"),
        ("file:///tmp/x.torrent", "torrent"),
    ],
)
def test_detect_kind(target, expected):
    assert detect_kind(target) == expected


@pytest.mark.parametrize(
    "url,expected",
    [
        ("https://youtube.com/playlist?list=PL123", True),
        ("https://youtube.com/@channel", True),
        ("https://youtube.com/watch?v=abc", False),
        ("https://example.com/file.zip", False),
    ],
)
def test_playlist_detection(url, expected):
    assert is_probably_playlist(url) is expected


@pytest.mark.parametrize(
    "value,expected",
    [("5M", str(5 * 1024**2)), ("800K", str(800 * 1024)), ("0", "0"), ("", "0"), ("junk", "0"),
     ("1.5M", str(int(1.5 * 1024**2)))],
)
def test_parse_speed(value, expected):
    assert parse_speed(value) == expected


def test_human_size():
    assert human_size(0) == "0 B"
    assert human_size(1536) == "1.5 KB"
    assert human_size(5 * 1024**2) == "5.0 MB"


# --------------------------------------------------------------------------- #
# Meta
# --------------------------------------------------------------------------- #
def test_health_reports_tools(client):
    body = client.get("/api/health").json()
    assert "aria2c" in body["tools"]
    assert body["python"]
    assert body["download_dir"]


def test_state_shape(client):
    body = client.get("/api/state").json()
    for key in ("jobs", "stats", "settings", "ready"):
        assert key in body
    assert body["settings"]["download_dir"]


def test_inspect_hint(client):
    body = client.get("/api/inspect", params={"target": "magnet:?xt=urn:btih:zzz"}).json()
    assert body["kind"] == "magnet"
    assert "BitTorrent" in body["engine"]


# --------------------------------------------------------------------------- #
# Security
# --------------------------------------------------------------------------- #
def test_foreign_host_rejected(client):
    assert client.get("/api/health", headers={"host": "evil.example"}).status_code == 421


def test_missing_client_header_rejected(client):
    response = client.post("/api/jobs", json={"target": "http://x/"}, headers={"x-kestrel": ""})
    assert response.status_code == 403


def test_foreign_origin_rejected(client):
    response = client.post(
        "/api/jobs",
        json={"target": "http://x/"},
        headers={"origin": "https://evil.example"},
    )
    assert response.status_code == 403


def test_path_traversal_blocked(client):
    for probe in ("../../etc/passwd", "/etc/passwd", "..%2f..%2fetc%2fpasswd"):
        assert client.get("/api/files/raw", params={"path": probe}).status_code in {403, 404}


def test_security_headers_present(client):
    headers = client.get("/api/health").headers
    assert headers.get("X-Content-Type-Options") == "nosniff"
    csp = headers.get("Content-Security-Policy", "")
    assert "default-src" in csp
    # Framing is restricted to loopback, never wide open.
    assert "frame-ancestors" in csp and "'none'" not in csp.split("frame-ancestors")[1]


# --------------------------------------------------------------------------- #
# Validation
# --------------------------------------------------------------------------- #
def test_empty_target_rejected(client):
    assert client.post("/api/jobs", json={"target": ""}).status_code == 422


def test_playlist_needs_opt_in(client):
    response = client.post(
        "/api/jobs", json={"target": "https://youtube.com/playlist?list=PL123"}
    )
    assert response.status_code == 422
    assert "playlist" in response.json()["detail"].lower()


def test_unknown_job_actions(client):
    assert client.post("/api/jobs/nope/pause").status_code == 404
    assert client.post("/api/jobs/nope/nonsense").status_code == 404


# --------------------------------------------------------------------------- #
# Engine
# --------------------------------------------------------------------------- #
aria2_required = pytest.mark.skipif(
    not Settings.find_tool("aria2c"), reason="aria2c not installed"
)


@aria2_required
def test_direct_download_completes(client, file_server):
    response = client.post("/api/jobs", json={"target": file_server})
    assert response.status_code == 200
    job = response.json()
    assert job["engine"] == "aria2"
    assert job["kind"] == "url"

    done = wait_for(client, job["id"], {"complete", "error"})
    assert done["state"] == "complete", done.get("error")
    assert done["progress"] == 100.0
    assert done["total"] == len(BLOB)

    # The bytes on disk must match exactly.
    path = Path(done["file_path"])
    assert path.exists() and path.stat().st_size == len(BLOB)
    assert path.read_bytes() == BLOB


@aria2_required
def test_pause_resume_preserves_progress(client, slow_url):
    # aria2 applies the global limit when it starts, so set it explicitly here
    # rather than relying on environment defaults or an earlier test.
    client.patch("/api/settings", json={"max_speed": "400K"})
    time.sleep(0.2)
    job = client.post("/api/jobs", json={"target": slow_url}).json()
    wait_for(client, job["id"], {"active"})
    time.sleep(0.5)
    response = client.post(f"/api/jobs/{job['id']}/pause")
    assert response.status_code == 200, response.text
    paused = response.json()
    assert paused["state"] == "paused"

    # Compare two *live* reads: the pause response may predate the final poll,
    # so its completed value can legitimately lag by one interval.
    snapshot_a = [j for j in client.get("/api/state").json()["jobs"] if j["id"] == job["id"]][0]
    time.sleep(0.8)
    snapshot_b = [j for j in client.get("/api/state").json()["jobs"] if j["id"] == job["id"]][0]
    assert snapshot_b["completed"] == snapshot_a["completed"], "progress moved while paused"
    assert snapshot_b["state"] == "paused"

    client.post(f"/api/jobs/{job['id']}/resume")
    client.patch("/api/settings", json={"max_speed": "0"})  # lift the cap
    done = wait_for(client, job["id"], {"complete", "error"}, timeout=90)
    assert done["state"] == "complete"
    assert Path(done["file_path"]).stat().st_size == len(BLOB)


@aria2_required
def test_cancel_then_retry(client, slow_url):
    job = client.post("/api/jobs", json={"target": slow_url}).json()
    wait_for(client, job["id"], {"active"})
    time.sleep(0.3)
    cancelled = client.post(f"/api/jobs/{job['id']}/cancel").json()
    assert cancelled["state"] == "removed"

    client.post(f"/api/jobs/{job['id']}/retry")
    done = wait_for(client, job["id"], {"complete", "error"}, timeout=90)
    assert done["state"] == "complete"


def test_forget_removes_job(client, file_server):
    job = client.post("/api/jobs", json={"target": file_server}).json()
    assert client.post(f"/api/jobs/{job['id']}/forget").json()["ok"] is True
    ids = [j["id"] for j in client.get("/api/state").json()["jobs"]]
    assert job["id"] not in ids


# --------------------------------------------------------------------------- #
# Files API
# --------------------------------------------------------------------------- #
def test_files_listing_after_download(client, file_server):
    if not Settings.find_tool("aria2c"):
        pytest.skip("aria2c not installed")
    job = client.post("/api/jobs", json={"target": file_server}).json()
    wait_for(client, job["id"], {"complete", "error"})
    files = client.get("/api/files").json()["files"]
    assert any(f["size"] == len(BLOB) for f in files)


def test_delete_refuses_directories(client):
    assert client.delete("/api/files", params={"path": "."}).status_code == 400


# --------------------------------------------------------------------------- #
# Settings
# --------------------------------------------------------------------------- #
def test_settings_roundtrip(client):
    response = client.patch("/api/settings", json={"max_speed": "2M", "split": 6})
    assert response.status_code == 200
    state = client.get("/api/state").json()["settings"]
    assert state["max_speed"] == "2M"
    assert state["split"] == 6
    client.patch("/api/settings", json={"max_speed": "0", "split": 8})


def test_unwritable_download_dir_rejected(client):
    response = client.patch("/api/settings", json={"download_dir": "/proc/nope/denied"})
    assert response.status_code == 422


def test_manifest_is_served(client):
    """Android/desktop install prompts need a valid manifest with icons."""
    r = client.get("/manifest.webmanifest")
    assert r.status_code == 200
    assert "manifest" in r.headers["content-type"]
    body = r.json()
    assert body["display"] == "standalone"
    assert body["start_url"] == "/"
    sizes = {i["sizes"] for i in body["icons"]}
    assert {"192x192", "512x512"} <= sizes


def test_icons_exist_and_are_png(client):
    for size in (192, 512):
        r = client.get(f"/icon-{size}.png")
        assert r.status_code == 200
        assert r.headers["content-type"] == "image/png"
        assert r.content[:8] == b"\x89PNG\r\n\x1a\n"
    assert client.get("/icon-999.png").status_code == 404


def test_index_advertises_manifest(client):
    html = client.get("/").text
    assert 'rel="manifest"' in html
    assert "apple-touch-icon" in html
    assert "theme-color" in html
