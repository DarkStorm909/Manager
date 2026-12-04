# Contributing to Kestrel

Thanks for taking the time. Kestrel is small enough that a good bug report is
genuinely useful, and a focused PR usually lands quickly.

## Quick start

```bash
git clone https://github.com/DarkStorm909/Kestrel-2.0.git
cd Kestrel-2.0
python3 -m venv .venv && source .venv/bin/activate   # Windows: .venv\Scripts\activate
pip install -e ".[dev]"
pytest -q
```

`./run.sh` does the same setup and then starts the server on
http://127.0.0.1:8777. `aria2c` and `ffmpeg` are optional for the test suite but
required for direct/torrent downloads and media merging respectively.

## Before you open a PR

- **Keep the suite green.** `pytest -q` must pass; the tests need no network and
  no API keys, so there is no excuse for skipping them.
- **Match the existing style.** `ruff` config lives in `pyproject.toml`
  (line length 100, `E,F,I,B,SIM,UP`). Run `ruff check .` if you have it.
- **One concern per PR.** A bug fix bundled with a refactor is hard to review.
- **Don't reformat files you aren't changing.** It hides your actual diff.

## Reporting a bug

Include:

1. What you pasted (the **kind** of URL — `https`, `magnet:`, a video page) and
   whether it failed on add or mid-download.
2. Your OS, Python version, and whether `aria2c` / `ffmpeg` were found. Kestrel
   prints this at startup.
3. The relevant log line from the terminal running Kestrel.

MacOS/Windows start-up output and `pip list` for the `kestrel` deps solve most
reports on their own.

## Where things live

```
kestrel/config.py   settings, tool discovery
kestrel/queue.py    job model, aria2 RPC + yt-dlp subprocess, state machine
kestrel/store.py    SQLite persistence (WAL)
kestrel/server.py   FastAPI routes, security guard, WebSocket fan-out
kestrel/static/     the whole UI — one file, no build step
tests/              offline suite
android/            standalone Android app (Kotlin, Gradle)
extension/          browser extension for the IDM-style video popup
```

Two invariants worth preserving:

- **Loopback-first.** New endpoints must stay behind the existing security guard
  (`kestrel/server.py`). Do not add routes that skip the Host/Origin check.
- **No silent failure.** If a feature is unavailable (missing tool, bad URL),
  say so in the UI and the log. Kestrel's honesty about missing dependencies is
  a feature, not incidental.

## Android changes

The Android app builds separately and is **not** covered by the Python test suite:

```bash
cd android
gradle testDebugUnitTest assembleRelease
```

CI (`.github/workflows/android.yml`) runs that on any change under `android/`.
Signing configuration is documented in [`android/SIGNING.md`](android/SIGNING.md) —
do not hardcode credentials.

## Licensing

By contributing you agree your work is released under the project's
[MIT license](LICENSE). Bundled binary tools keep their own licenses; see
[THIRD-PARTY.md](THIRD-PARTY.md).
