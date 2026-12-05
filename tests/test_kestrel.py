"""Kestrel test suite.

No network access required: every download in these tests goes to a local
range-capable HTTP server that the suite starts itself. The aria2 binary is
required for the engine tests and skipped if absent.

    pytest -q
"""

from __future__ import annotations

import asyncio
import base64
import http.server
import os
import re
import socket
import stat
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
from starlette.websockets import WebSocketDisconnect  # noqa: E402

from kestrel.config import Settings, load_dotenv, normalize_quality  # noqa: E402
from kestrel.queue import (  # noqa: E402
    Job,
    Queue,
    _file_url_to_path,
    _looks_like_html_file,
    detect_kind,
    human_size,
    is_media_url,
    is_probably_playlist,
    parse_speed,
    verdict,
)
from kestrel.server import _host_allowed, _parse_args, app  # noqa: E402
from kestrel.store import Store  # noqa: E402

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
    try:
        yield f"http://127.0.0.1:{port}/blob.bin"
    finally:
        server.shutdown()
        server.server_close()


@pytest.fixture(scope="session")
def slow_url(file_server):
    # /slow.bin is a different output filename than /blob.bin on purpose.
    return file_server.replace("/blob.bin", "/slow.bin") + "?slow"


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
# Pure helpers & URL classification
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
        ("https://youtube.com/@channel/videos", True),
        ("https://youtube.com/watch?v=abc", False),
        ("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=RDdQw4w9WgXcQ", False),
        ("https://www.tiktok.com/@username/video/7123456789012345678", False),
        ("https://www.threads.net/@username/post/C12345", False),
        ("https://example.com/file.zip", False),
    ],
)
def test_playlist_detection(url, expected):
    assert is_probably_playlist(url) is expected


@pytest.mark.parametrize(
    "url,expected",
    [
        ("https://www.youtube.com/watch?v=dQw4w9WgXcQ", True),
        ("https://youtu.be/dQw4w9WgXcQ", True),
        ("https://vimeo.com/12345678", True),
        ("https://x.com/user/status/1234567890", True),
        ("https://fb.watch/abc123def/", True),
        ("https://v.redd.it/abc123def", True),
        ("https://www.instagram.com/share/reel/BAAbc123/", True),
        ("https://ig.me/1AbcDef", True),
        ("https://instagr.am/p/C12345/", True),
        ("https://www.facebook.com/share/v/1AbcDef/", True),
        ("https://fb.me/abc123", True),
        ("https://b23.tv/abc123", True),
        ("https://cdn.example.com/live/master.m3u8", True),
        ("https://cdn.example.com/dash/manifest.mpd", True),
        ("https://news.example.com/watch/keynote-2026", True),
        ("https://example.com/archive.zip", False),
        ("https://example.com/video.mp4", False),
        ("http://127.0.0.1:8000/blob.bin", False),
    ],
)
def test_media_url_detection(url, expected):
    assert is_media_url(url) is expected


@pytest.mark.parametrize(
    "raw,expected",
    [
        ("8k", "4320"),
        ("4320p", "4320"),
        ("4320", "4320"),
        ("4K", "2160"),
        ("2160p", "2160"),
        ("2k", "1440"),
        ("1440", "1440"),
        ("1080p", "1080"),
        ("best", "best"),
        ("unknown", "best"),
    ],
)
def test_normalize_quality(raw, expected):
    assert normalize_quality(raw) == expected


def test_verdict_routes_media_pages():
    info = verdict("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
    assert info["kind"] == "url"
    assert "yt-dlp" in info["engine"]

    direct = verdict("https://example.com/archive.tar.gz")
    assert "Direct" in direct["engine"]


def test_file_url_to_path_decodes_spaces():
    p = _file_url_to_path("file:///tmp/my%20file.torrent")
    assert p == Path("/tmp/my file.torrent")


@pytest.mark.parametrize(
    "value,expected",
    [
        ("5M", str(5 * 1024**2)),
        ("800K", str(800 * 1024)),
        ("0", "0"),
        ("", "0"),
        ("junk", "0"),
        ("1.5M", str(int(1.5 * 1024**2))),
    ],
)
def test_parse_speed(value, expected):
    assert parse_speed(value) == expected


def test_human_size():
    assert human_size(0) == "0 B"
    assert human_size(1536) == "1.5 KB"
    assert human_size(5 * 1024**2) == "5.0 MB"


def test_load_dotenv_and_tool_override(tmp_path, monkeypatch):
    dotenv_file = tmp_path / ".env"
    fake_bin = tmp_path / "custom-aria2"
    fake_bin.write_text("#!/bin/sh\n", encoding="utf-8")
    fake_bin.chmod(fake_bin.stat().st_mode | stat.S_IEXEC)
    dotenv_file.write_text(
        f'KESTREL_TEST_DOTENV="hello"\nKESTREL_ARIA2_PATH={fake_bin}\n# comment\n',
        encoding="utf-8",
    )
    monkeypatch.setenv("KESTREL_TEST_DOTENV", "")
    monkeypatch.delenv("KESTREL_TEST_DOTENV", raising=False)
    monkeypatch.setenv("KESTREL_ARIA2C_PATH", "")
    monkeypatch.delenv("KESTREL_ARIA2C_PATH", raising=False)
    monkeypatch.setenv("KESTREL_ARIA2_PATH", "")
    monkeypatch.delenv("KESTREL_ARIA2_PATH", raising=False)
    load_dotenv(dotenv_file)
    assert os.environ["KESTREL_TEST_DOTENV"] == "hello"
    assert Settings.find_tool("aria2c") == str(fake_bin)


def test_cli_arg_parsing():
    args = _parse_args(["--port", "9123", "--allow-remote", "--host", "0.0.0.0"])
    assert args.port == 9123
    assert args.allow_remote is True
    assert args.host == "0.0.0.0"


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
# Security & WebSocket
# --------------------------------------------------------------------------- #
def test_foreign_host_rejected(client):
    assert client.get("/api/health", headers={"host": "evil.example"}).status_code == 421


def test_ipv6_loopback_host_allowed_and_unspecified_rejected():
    assert _host_allowed("[::1]:8777") is True
    assert _host_allowed("[::1]") is True
    assert _host_allowed("127.0.0.1:8777") is True
    assert _host_allowed("0.0.0.0:8777") is False
    assert _host_allowed("evil.example:8777") is False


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


def test_websocket_streams_state_and_rejects_foreign_origin(client):
    with client.websocket_connect("/ws") as ws:
        payload = ws.receive_json()
        assert "jobs" in payload
        assert "stats" in payload
        assert "settings" in payload

    with pytest.raises(WebSocketDisconnect), client.websocket_connect(
        "/ws", headers={"origin": "https://evil.example"}
    ) as ws:
        ws.receive_json()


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


def test_invalid_torrent_payload_rejected(client):
    resp = client.post("/api/jobs", json={"target": "bad.torrent", "torrent_b64": "not-base64!!!"})
    assert resp.status_code == 422


def test_playlist_needs_opt_in(client):
    response = client.post(
        "/api/jobs", json={"target": "https://youtube.com/playlist?list=PL123"}
    )
    assert response.status_code == 422
    assert "playlist" in response.json()["detail"].lower()


def test_unknown_job_actions(client):
    assert client.post("/api/jobs/nope/pause").status_code == 404
    assert client.post("/api/jobs/nope/forget").status_code == 404
    assert client.post("/api/jobs/nope/nonsense").status_code == 404


# --------------------------------------------------------------------------- #
# Queue, yt-dlp, Persistence & Reconciliation (offline unit/integration)
# --------------------------------------------------------------------------- #
def test_ytdlp_cmd_4k_8k_and_valid_aria2_flags(tmp_path, monkeypatch):
    import yt_dlp

    fake_aria = tmp_path / "aria2c"
    fake_aria.write_text("#!/bin/sh\n", encoding="utf-8")
    fake_aria.chmod(fake_aria.stat().st_mode | stat.S_IEXEC)
    fake_ffmpeg = tmp_path / "ffmpeg"
    fake_ffmpeg.write_text("#!/bin/sh\n", encoding="utf-8")
    fake_ffmpeg.chmod(fake_ffmpeg.stat().st_mode | stat.S_IEXEC)
    monkeypatch.setenv("KESTREL_ARIA2C_PATH", str(fake_aria))
    monkeypatch.setenv("KESTREL_FFMPEG_PATH", str(fake_ffmpeg))

    store = Store(tmp_path / "state" / "kestrel.db")
    cfg = Settings(download_dir=tmp_path / "dl", state_dir=tmp_path / "state")
    q = Queue(store, cfg)

    for quality_input, expected_res in [("8k", "res:4320"), ("4k", "res:2160"), ("1440", "res:1440")]:
        job = Job(
            id=f"q-{quality_input}",
            target="https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            kind="url",
            engine="ytdlp",
            quality=quality_input,
        )
        cmd = q._ytdlp_cmd(job)
        # Ensure yt-dlp's own option parser accepts every flag we pass (catches invalid
        # '--downloader aria2c:/path' regressions) and configures 4K/8K format sorting.
        ytdlp_args = cmd[cmd.index("--no-color") :]
        parsed = yt_dlp.parse_options(ytdlp_args).ydl_opts
        assert any(expected_res in s for s in parsed.get("format_sort", []))
        assert parsed.get("merge_output_format") == "mp4/mkv"
        assert parsed["external_downloader"]["http"] == str(fake_aria)
        assert parsed["external_downloader"]["dash"] == "native"
        assert parsed["external_downloader"]["m3u8"] == "native"

    # Playlists also land inside download_dir.
    pjob = Job(
        id="p1",
        target="https://www.youtube.com/playlist?list=PL123",
        kind="url",
        engine="ytdlp",
        playlist=True,
    )
    pcmd = q._ytdlp_cmd(pjob)
    assert f"playlist:{cfg.download_dir}" in " ".join(pcmd)
    assert "--continue" in pcmd
    store.close()


def test_html_downloaded_by_aria2_auto_retries_with_ytdlp(tmp_path, monkeypatch):
    """If an unknown webpage URL is downloaded as HTML by aria2, Kestrel deletes the HTML
    file and automatically hands the job off to yt-dlp to extract the real video."""
    dl_dir = tmp_path / "downloads"
    dl_dir.mkdir(parents=True)
    html_file = dl_dir / "article-with-video"
    html_file.write_text("<!DOCTYPE html><html><body><video src='v.mp4'></video></body></html>", encoding="utf-8")
    assert _looks_like_html_file(html_file) is True

    fake_ytdlp = tmp_path / "fake-ytdlp.py"
    fake_ytdlp.write_text(
        "#!/usr/bin/env python3\n"
        "import pathlib, sys\n"
        "print('__KESTREL_TITLE__Extracted 4K Video', flush=True)\n"
        "print('__KESTREL_RES__2160', flush=True)\n"
        f"out = pathlib.Path({str(dl_dir)!r}) / 'Extracted 4K Video [id].mkv'\n"
        "out.write_bytes(b'\\x1a\\x45\\xdf\\xa3real-video-binary')\n"
        "print(f'__KESTREL_FILE__{out}', flush=True)\n",
        encoding="utf-8",
    )
    fake_ytdlp.chmod(fake_ytdlp.stat().st_mode | stat.S_IEXEC)
    monkeypatch.setenv("KESTREL_YT_DLP_PATH", str(fake_ytdlp))
    monkeypatch.setenv("KESTREL_ARIA2C_PATH", "/nonexistent")

    async def scenario() -> None:
        store = Store(tmp_path / "state" / "kestrel.db")
        cfg = Settings(download_dir=dl_dir, state_dir=tmp_path / "state")
        q = Queue(store, cfg)
        await q.start()
        try:
            job = Job(
                id="html1",
                target="https://unknown-blog.example/post/123",
                kind="url",
                engine="aria2",
                state="active",
                gid="0000000000000001",
                file_path=str(html_file),
            )
            q.jobs[job.id] = job
            q._apply_aria(
                job,
                {
                    "status": "complete",
                    "totalLength": str(html_file.stat().st_size),
                    "completedLength": str(html_file.stat().st_size),
                    "downloadSpeed": "0",
                    "files": [{"path": str(html_file)}],
                },
            )
            # HTML file should be deleted immediately and job switched to ytdlp
            assert not html_file.exists()
            assert job.engine == "ytdlp"
            for _ in range(50):
                if job.state in {"complete", "error"}:
                    break
                await asyncio.sleep(0.05)
            assert job.state == "complete"
            assert job.title == "Extracted 4K Video"
            assert job.extra.get("height") == 2160
            assert Path(job.file_path).exists()
        finally:
            await q.stop()
            store.close()

    asyncio.run(scenario())


def test_ytdlp_lifecycle_and_pause_resume(tmp_path, monkeypatch):
    """Verify media URLs route to yt-dlp, report progress, and stay paused on pause()."""
    fake_ytdlp = tmp_path / "fake-ytdlp.py"
    dl_dir = tmp_path / "downloads"
    dl_dir.mkdir(parents=True)
    fake_ytdlp.write_text(
        "#!/usr/bin/env python3\n"
        "import pathlib, sys, time\n"
        "url = sys.argv[-1]\n"
        "print('__KESTREL_TITLE__Demo Video', flush=True)\n"
        "print('[download]  50.0% of 2.00MiB at 1.00MiB/s ETA 00:02', flush=True)\n"
        "if 'slow' in url:\n"
        "    time.sleep(5)\n"
        f"out = pathlib.Path({str(dl_dir)!r}) / 'sub' / 'Demo Video [abc].mp4'\n"
        "out.parent.mkdir(parents=True, exist_ok=True)\n"
        "out.write_bytes(b'video-bytes')\n"
        "print(f'__KESTREL_FILE__{out}', flush=True)\n",
        encoding="utf-8",
    )
    fake_ytdlp.chmod(fake_ytdlp.stat().st_mode | stat.S_IEXEC)
    monkeypatch.setenv("KESTREL_YT_DLP_PATH", str(fake_ytdlp))
    monkeypatch.setenv("KESTREL_ARIA2C_PATH", "/nonexistent")

    async def scenario() -> None:
        store = Store(tmp_path / "state" / "kestrel.db")
        cfg = Settings(download_dir=dl_dir, state_dir=tmp_path / "state")
        q = Queue(store, cfg)
        await q.start()
        try:
            # 1. Standard YouTube video routes to ytdlp automatically and completes.
            job = await q.add("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
            assert job.engine == "ytdlp"
            for _ in range(50):
                if job.state in {"complete", "error"}:
                    break
                await asyncio.sleep(0.05)
            assert job.state == "complete"
            assert job.title == "Demo Video"
            pub = job.public(dl_dir)
            assert pub["file_rel"] == "sub/Demo Video [abc].mp4"

            # 2. Pausing a running yt-dlp job keeps state == 'paused' (not 'error').
            slow_job = await q.add("https://www.youtube.com/watch?v=slowvideo")
            for _ in range(40):
                if slow_job.id in q._proc:
                    break
                await asyncio.sleep(0.05)
            await q.pause(slow_job.id)
            await asyncio.sleep(0.2)
            assert slow_job.state == "paused"

            # 3. Clear finished removes completed jobs cleanly.
            removed = await q.clear_finished()
            assert removed == 1
            assert job.id not in q.jobs
        finally:
            await q.stop()
            store.close()

    asyncio.run(scenario())


def test_settings_persistence_and_restart_reconcile(tmp_path, monkeypatch):
    monkeypatch.setenv("KESTREL_ARIA2C_PATH", "/nonexistent")
    db_path = tmp_path / "state" / "kestrel.db"
    custom_dl = tmp_path / "custom_dl"

    store1 = Store(db_path)
    store1.put_settings(
        {
            "max_speed": "3M",
            "max_concurrent": 5,
            "split": 12,
            "quality": "720",
            "container": "mkv",
            "download_dir": str(custom_dl),
        }
    )
    stale_ytdlp = Job(
        id="stale1",
        target="https://www.youtube.com/watch?v=abc",
        kind="url",
        engine="ytdlp",
        state="active",
    )
    stale_aria = Job(
        id="stale2",
        target="https://example.com/a.bin",
        kind="url",
        engine="aria2",
        state="active",
        gid="deadbeef00000001",
    )
    store1.save_job(stale_ytdlp)
    store1.save_job(stale_aria)
    store1.close()

    async def boot() -> None:
        store2 = Store(db_path)
        cfg = Settings(download_dir=tmp_path / "default_dl", state_dir=tmp_path / "state")
        q = Queue(store2, cfg)
        await q.start()
        try:
            assert cfg.max_overall_speed == "3M"
            assert cfg.max_concurrent == 5
            assert cfg.split == 12
            assert cfg.media_quality == "720"
            assert cfg.media_container == "mkv"
            assert cfg.download_dir == custom_dl
            assert q.jobs["stale1"].state == "error"
            assert q.jobs["stale2"].state == "error"
        finally:
            await q.stop()
            store2.close()

    asyncio.run(boot())


def test_completed_torrent_transitions_to_complete(tmp_path):
    store = Store(tmp_path / "state" / "kestrel.db")
    cfg = Settings(download_dir=tmp_path / "dl", state_dir=tmp_path / "state")
    q = Queue(store, cfg)
    job = Job(id="t1", target="magnet:?xt=urn:btih:abc", kind="magnet", engine="aria2", state="active")
    q._apply_aria(
        job,
        {
            "status": "complete",
            "totalLength": "1024",
            "completedLength": "1024",
            "downloadSpeed": "0",
            "seeder": "false",
            "bittorrent": {"info": {"name": "Ubuntu ISO"}},
            "files": [{"path": str(cfg.download_dir / "ubuntu.iso")}],
        },
    )
    assert job.state == "complete"
    assert job.title == "Ubuntu ISO"
    assert job.progress == 100.0
    store.close()


# --------------------------------------------------------------------------- #
# Engine (aria2 integration)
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


def test_forget_and_clear_jobs(client):
    # Use a media URL when aria2 is absent so we can create and forget a job cleanly.
    target = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
    resp = client.post("/api/jobs", json={"target": target})
    assert resp.status_code == 200, resp.text
    job = resp.json()
    client.post(f"/api/jobs/{job['id']}/cancel")
    assert client.post(f"/api/jobs/{job['id']}/forget").json()["ok"] is True
    ids = [j["id"] for j in client.get("/api/state").json()["jobs"]]
    assert job["id"] not in ids


# --------------------------------------------------------------------------- #
# Files API
# --------------------------------------------------------------------------- #
def test_files_listing_and_subdirectory_preview(client):
    dl_dir = Path(client.get("/api/state").json()["settings"]["download_dir"])
    nested = dl_dir / "nested" / "sample.mp4"
    nested.parent.mkdir(parents=True, exist_ok=True)
    nested.write_bytes(b"fake-mp4-data")

    files = client.get("/api/files").json()["files"]
    entry = next((f for f in files if f["name"] == "sample.mp4"), None)
    assert entry is not None
    assert entry["rel"] == "nested/sample.mp4"
    assert entry["media"] is True

    raw = client.get("/api/files/raw", params={"path": entry["rel"]})
    assert raw.status_code == 200
    assert raw.content == b"fake-mp4-data"

    assert client.delete("/api/files", params={"path": entry["rel"]}).status_code == 200
    assert not nested.exists()


@aria2_required
def test_files_listing_after_download(client, file_server):
    job = client.post("/api/jobs", json={"target": file_server}).json()
    wait_for(client, job["id"], {"complete", "error"})
    files = client.get("/api/files").json()["files"]
    assert any(f["size"] == len(BLOB) for f in files)


def test_delete_refuses_directories(client):
    assert client.delete("/api/files", params={"path": "."}).status_code == 400


# --------------------------------------------------------------------------- #
# Settings & PWA Assets
# --------------------------------------------------------------------------- #
def test_settings_roundtrip(client):
    response = client.patch(
        "/api/settings",
        json={"max_speed": "2M", "split": 6, "cookies_from_browser": "chrome"},
    )
    assert response.status_code == 200
    state = client.get("/api/state").json()["settings"]
    assert state["max_speed"] == "2M"
    assert state["split"] == 6
    assert state["cookies_from_browser"] == "chrome"
    client.patch("/api/settings", json={"max_speed": "0", "split": 8, "cookies_from_browser": ""})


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
    maskable = [i for i in body["icons"] if i.get("purpose") == "maskable"]
    assert maskable and maskable[0]["src"] == "/icon-maskable.png"
    assert "share_target" in body
    assert body["share_target"]["action"] == "/"


def test_service_worker_is_served(client):
    r = client.get("/sw.js")
    assert r.status_code == 200
    assert "javascript" in r.headers["content-type"]
    assert "kestrel-shell" in r.text


def test_icons_exist_and_are_png(client):
    for variant in ("192", "512", "maskable"):
        r = client.get(f"/icon-{variant}.png")
        assert r.status_code == 200
        assert r.headers["content-type"] == "image/png"
        assert r.content[:8] == b"\x89PNG\r\n\x1a\n"
    assert client.get("/icon-999.png").status_code == 404


def test_index_advertises_manifest(client):
    html = client.get("/").text
    assert 'rel="manifest"' in html
    assert "apple-touch-icon" in html
    assert "theme-color" in html
    assert 'id="confirmModal"' in html
    assert 'data-q="4320"' in html
    assert 'data-q="2160"' in html


def test_probe_endpoint_returns_metadata_and_qualities(client):
    resp = client.get("/api/probe", params={"target": "http://127.0.0.1:8777/sample_video.mp4"})
    assert resp.status_code == 200
    body = resp.json()
    assert body["title"] == "sample_video.mp4"
    assert "4320" in body["qualities"]
    assert "2160" in body["qualities"]
    assert body["download_dir"]


def test_add_job_custom_title_and_download_dir(client, tmp_path):
    custom_dir = tmp_path / "custom_save_dir"
    resp = client.post(
        "/api/jobs",
        json={
            "target": "https://www.instagram.com/reel/C123456/",
            "quality": "2160",
            "title": "My Instagram Reel",
            "download_dir": str(custom_dir),
        },
    )
    assert resp.status_code == 200, resp.text
    job = resp.json()
    assert job["engine"] == "ytdlp"
    assert job["quality"] == "2160"
    assert job["title"] == "My Instagram Reel"
    assert custom_dir.is_dir()
    client.post(f"/api/jobs/{job['id']}/cancel")
    client.post(f"/api/jobs/{job['id']}/forget")


def test_torrent_base64_public_redaction():
    payload = base64.b64encode(b"d8:announce0:e").decode()
    job = Job(
        id="b1",
        target="sample.torrent",
        kind="torrent",
        engine="aria2",
        extra={"torrent_b64": payload, "note": "keep"},
    )
    pub = job.public()
    assert "torrent_b64" not in pub["extra"]
    assert pub["extra"]["note"] == "keep"


def test_ytdlp_cmd_includes_no_quiet_and_progress(tmp_path):
    cfg = Settings(state_dir=tmp_path / "state", download_dir=tmp_path / "dl")
    store = Store(cfg.state_dir / "kestrel.db")
    q = Queue(store, cfg)
    job = Job(
        id="p1",
        target="https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        kind="media",
        engine="ytdlp",
        quality="2160",
    )
    cmd = q._ytdlp_cmd(job)
    assert "--no-quiet" in cmd
    assert "--progress" in cmd
    assert "--newline" in cmd

    # Verify _apply_progress parses both yt-dlp speed and aria2c DL: speed + multi-part sizes
    job.extra["full_total"] = 120 * 1024 * 1024
    q._apply_progress(job, "[download] Destination: video.f137.mp4")
    q._apply_progress(job, "[download]  50.0% of 100.00MiB at  8.50MiB/s ETA 00:06")
    assert job.speed == int(8.5 * 1024 * 1024)
    assert job.completed == 50 * 1024 * 1024
    assert job.total == 120 * 1024 * 1024

    q._apply_progress(job, "[#abc123 12MiB/45MiB(26%) CN:8 DL:11.2MiB ETA:3s]")
    assert job.speed == int(11.2 * 1024 * 1024)
    store.close()


def test_bare_infohash_normalizes_to_magnet_and_mirrors_saved(client):
    hex_hash = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"
    assert detect_kind(hex_hash) == "magnet"
    if not Settings.find_tool("aria2c"):
        pytest.skip("aria2c binary not installed in local test sandbox")

    resp = client.post(
        "/api/jobs",
        json={
            "target": "http://127.0.0.1:8777/archive.iso",
            "mirrors": [
                "https://mirror1.example.org/archive.iso",
                "https://mirror2.example.org/archive.iso",
            ],
        },
        headers=HEADERS,
    )
    assert resp.status_code == 200, resp.text
    job = resp.json()
    assert job["engine"] == "aria2"
    assert len(job["extra"].get("mirrors", [])) == 2
    client.post(f"/api/jobs/{job['id']}/cancel", headers=HEADERS)
    client.post(f"/api/jobs/{job['id']}/forget", headers=HEADERS)


def test_probe_and_job_availability_resume_and_pause_resume_all(client):
    # 1. Magnet probe returns Swarm Ready + Resume Supported
    mag = "magnet:?xt=urn:btih:a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2&dn=Ubuntu+ISO"
    resp = client.get(f"/api/probe?target={mag}")
    assert resp.status_code == 200, resp.text
    probe_data = resp.json()
    assert probe_data["availability"] == "swarm_ready"
    assert probe_data["resumable"] is True
    assert "Resume Supported" in probe_data["resume_label"]

    # 2. Job public serialization exposes availability, resumable & error inference
    torrent_job = Job(
        id="av1",
        target=mag,
        kind="magnet",
        engine="aria2",
    )
    pub_bt = torrent_job.public()
    assert pub_bt["availability"] == "swarm_ready"
    assert pub_bt["resumable"] is True

    login_err_job = Job(
        id="av2",
        target="https://www.instagram.com/reel/abc/",
        kind="url",
        engine="ytdlp",
        state="error",
        error="ERROR: Login required to view this reel",
    )
    pub_err = login_err_job.public()
    assert pub_err["availability"] == "login_required"

    # 3. Pause All & Resume All endpoints work cleanly
    p_resp = client.post("/api/jobs/pause-all", headers={"x-kestrel": "1"})
    assert p_resp.status_code == 200
    assert p_resp.json()["ok"] is True

    r_resp = client.post("/api/jobs/resume-all", headers={"x-kestrel": "1"})
    assert r_resp.status_code == 200
    assert r_resp.json()["ok"] is True


def test_settings_supports_up_to_32_parallel_connections(client):
    resp = client.patch("/api/settings", json={"split": 32}, headers={"x-kestrel": "1"})
    assert resp.status_code == 200, resp.text
    assert resp.json()["applied"]["split"] == 32
    state = client.get("/api/state").json()["settings"]
    assert state["split"] == 32
    client.patch("/api/settings", json={"split": 8}, headers={"x-kestrel": "1"})






# --------------------------------------------------------------------------- #
# UI contract
#
# The whole app is one HTML file plus a stylesheet and a script. These tests
# exist because a UI rewrite silently breaking a DOM id or an icon reference is
# invisible to the API tests, and the page would just look blank.
# --------------------------------------------------------------------------- #
_STATIC = Path(__file__).resolve().parent.parent / "kestrel" / "static"


def _read(name: str) -> str:
    return (_STATIC / name).read_text(encoding="utf-8")


def test_ui_assets_are_served(client):
    for name, ctype in (("app.css", "text/css"), ("app.js", "javascript")):
        r = client.get(f"/static/{name}")
        assert r.status_code == 200, f"{name} not served"
        assert ctype in r.headers["content-type"]


def test_ui_icon_references_all_resolve():
    """Every <use href="#i-..."> must have a matching sprite definition."""
    html = _read("index.html")
    js = _read("app.js")
    defined = set(re.findall(r'<g id="(i-[a-z-]+)"', html))
    referenced = set(re.findall(r'href="#(i-[a-z-]+)"', html))
    referenced |= set(re.findall(r'"(i-[a-z-]+)"', js))
    assert defined, "no icon sprite found"
    assert not referenced - defined, f"undefined icons: {sorted(referenced - defined)}"


def test_ui_element_ids_used_by_script_exist():
    """Every $("#id") in app.js must exist in index.html."""
    html = _read("index.html")
    js = _read("app.js")
    html_ids = set(re.findall(r'id="([^"]+)"', html))
    js_ids = set(re.findall(r'\$\("#([A-Za-z0-9_-]+)"\)', js))
    assert js_ids, "script queries no ids; selector format changed?"
    missing = js_ids - html_ids
    assert not missing, f"script queries ids that do not exist: {sorted(missing)}"


def test_ui_script_syntax_is_balanced():
    """Cheap guard: unbalanced template literals or braces mean a broken file."""
    js = _read("app.js")
    assert js.count("`") % 2 == 0, "unbalanced backticks in app.js"
    assert js.count("{") == js.count("}"), "unbalanced braces in app.js"
    assert js.count("(") == js.count(")"), "unbalanced parentheses in app.js"


def test_ui_boots_only_once():
    """A double DOMContentLoaded must not wire every listener twice."""
    js = _read("app.js")
    assert "if (booted) return;" in js
    assert "document.readyState" in js


def test_ui_confirms_before_downloading(client):
    """The add flow must go through a confirmation sheet, not straight to a job."""
    html = client.get("/").text
    js = _read("app.js")
    assert 'id="confirmModal"' in html
    assert "startConfirm(" in js
    assert "/api/probe" in js


def test_ui_file_library_uses_the_files_api(client):
    js = _read("app.js")
    assert "/api/files" in js
    assert "/api/files/raw" in js


def test_reveal_accepts_get_as_well_as_post(client):
    """The UI links to /api/reveal; both verbs must be routed."""
    routes = client.get("/openapi.json").json()["paths"]
    assert "get" in routes["/api/reveal"]
    assert "post" in routes["/api/reveal"]


def test_ui_serves_its_own_stylesheet_and_script(client):
    """The 2.0 shell must stand alone: no external CDN, no build step."""
    html = client.get("/").text
    assert "/static/app.css" in html
    assert "/static/app.js" in html
    # Nothing may be fetched from a third-party origin.
    assert "http://" not in html.replace("http://127.0.0.1", "")
    assert "https://cdn" not in html


def test_ui_uses_the_crimson_atelier_palette(client):
    css = client.get("/static/app.css").text
    assert "#ff2e4c" in css, "crimson accent token missing"
    assert "#e9c46a" in css, "champagne gold token missing"
    assert "#070506" in css, "obsidian ground missing"
    assert "mask-composite" in css, "gilded border technique missing"


def test_ui_theme_color_matches_the_palette(client):
    html = client.get("/").text
    assert 'content="#070506"' in html
    body = client.get("/manifest.webmanifest").json()
    assert body["theme_color"] == "#070506"
    assert body["background_color"] == "#070506"


def test_apple_touch_icon_exists_and_is_png(client):
    r = client.get("/static/apple-touch-icon.png")
    assert r.status_code == 200
    assert r.content[:8] == b"\x89PNG\r\n\x1a\n"


def test_service_worker_cache_is_versioned(client):
    """A stale cache would keep serving the old icon after a rebuild."""
    sw = client.get("/sw.js").text
    assert "kestrel-shell-v2" in sw


# --- Android app palette contract -------------------------------------------
# The web UI and the native app are separate codebases. The web rewrite did not
# touch android/, which is how "Kestrel 2.0" once shipped as the old teal app
# with only a new icon. These tests make that failure mode impossible to repeat.

ANDROID_SRC = Path(__file__).resolve().parents[1] / "android/app/src/main"


def test_android_app_uses_the_raven_palette():
    """Native Android has its own crimson, midnight-navy and titanium palette."""
    icons = (ANDROID_SRC / "java/io/kestrel/downloader/KestrelIcons.kt").read_text()
    assert '"#FF2E4C"' in icons, "crimson accent missing from the Android palette"
    assert '"#B9C8D9"' in icons, "titanium accent missing from the Android palette"
    assert '"#050A14"' in icons, "midnight navy missing from the Android palette"


def test_android_theme_xml_is_branded():
    themes = (ANDROID_SRC / "res/values/themes.xml").read_text()
    assert "#FF2E4C" in themes, "colorPrimary is not the crimson accent"
    assert "#050A14" in themes, "status/navigation bar is not midnight navy"
    # The old teal must not linger in the theme.
    assert "#84E6D0" not in themes.upper()


def test_android_has_no_legacy_teal_surviving():
    """The new palette intentionally uses navy; it should not revive old teal."""
    legacy = {"84E6D0", "9AF5E1", "7BE5D2"}
    offenders = []
    for kt in (ANDROID_SRC / "java/io/kestrel/downloader").glob("*.kt"):
        text = kt.read_text()
        for dead in legacy:
            if f"#{dead}" in text.upper():
                offenders.append(f"{kt.name}: #{dead}")
    assert not offenders, "legacy teal colours remain: " + ", ".join(offenders)


def test_android_brand_icons_keep_their_official_hues():
    """Tinting YouTube or Instagram to scarlet reads as a broken asset."""
    icons = (ANDROID_SRC / "java/io/kestrel/downloader/KestrelIcons.kt").read_text()
    # Anchor on the definition: the doc comment above it also mentions the name.
    block = icons.split("private fun brandBgColors")[1].split("else ->")[0]
    # Google blue and Facebook blue must survive untouched by the reskin.
    assert "#4285F4" in block, "Google mark recoloured away from brand blue"
    assert "#1877F2" in block, "Facebook mark recoloured away from brand blue"


def test_android_primary_ui_uses_crimson_with_readable_text():
    activity = (ANDROID_SRC / "java/io/kestrel/downloader/MainActivity.kt").read_text()
    primary = activity.split('val actionBtn = Button(this).apply {', 1)[1].split('val batchBtn', 1)[0]
    assert '"#A80F2B", "#780B20"' in primary
    assert 'setTextColor(Color.parseColor("#FFFFFF"))' in primary
    nav = activity.split('private fun styleNavTab', 1)[1].split('// ===', 1)[0]
    assert '"#A80F2B", "#780B20"' in nav
    assert 'val fg = "#FFFFFF"' in nav


def test_android_in_app_logo_is_updated():
    import hashlib

    logo = ANDROID_SRC / 'res/drawable-xxhdpi/kestrel_logo.png'
    # Check that the old teal logo does not accidentally return.
    assert hashlib.sha256(logo.read_bytes()).hexdigest() != '7aebe9fe683879d18f3d6076c67d9b7ffcbc05664d6f0630f16f246c3029c81a'


def test_android_raven_edition_branding():
    resources = (ANDROID_SRC / "res/values/strings.xml").read_text()
    activity = (ANDROID_SRC / "java/io/kestrel/downloader/MainActivity.kt").read_text()
    assert '<string name="app_name">Kestrel Raven Edition</string>' in resources
    assert '<string name="app_edition">Raven Edition</string>' in resources
    assert 'getString(R.string.app_edition)' in activity
    assert 'About Kestrel Atelier' not in activity
    assert 'Kestrel Atelier Queue' not in activity


def test_android_raven_palette_and_third_party_logo_assets():
    icons = ANDROID_SRC / "java/io/kestrel/downloader/KestrelIcons.kt"
    logos = ANDROID_SRC / "java/io/kestrel/downloader/BrandLogoPaths.kt"
    text = icons.read_text()
    brand_paths = logos.read_text()
    assert 'const val BG_DEEP = "#050A14"' in text
    assert 'const val CYAN_ACCENT = "#FF2E4C"' in text
    assert 'const val GOLD_PRIMARY = "#B9C8D9"' in text
    assert "BrandLogoPaths.get(brand)" in text
    for name in ("YOUTUBE", "GITHUB", "INSTAGRAM", "TIKTOK", "X_TWITTER", "FACEBOOK", "REDDIT", "DUCKDUCKGO", "BRAVE", "BING"):
        assert f"KestrelIcons.Brand.{name}" in brand_paths
    assert '"#4285F4"' in text and '"#34A853"' in text


def test_android_torrent_selection_and_pause_safeguards():
    root = Path(__file__).resolve().parents[1] / "android/app/src/main/java/io/kestrel/downloader"
    activity = (root / "MainActivity.kt").read_text()
    engine = (root / "StandaloneEngine.kt").read_text()
    queue = (root / "DownloadQueueManager.kt").read_text()
    assert "showTorrentFilePickerDialog(entries, selectedTorrentIndicesSpec)" in activity
    assert "inspectMagnetFiles" in activity
    assert '"--bt-metadata-only=true"' in engine
    assert 'cmd.add("--select-file=$selFiles")' in engine
    assert 'put("selectTorrentFileIndices", t.selectTorrentFileIndices ?: "")' in queue
    assert "catch (e: java.io.IOException)" in engine
    assert "StandaloneEngine.signalPause(task.id)" in queue
    assert "catch (e: Exception)" in queue
