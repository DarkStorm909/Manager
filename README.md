# Kestrel

**A fast, universal downloader that runs on your machine.** One polished web
interface for video sites, direct links and torrents — with parallel
connections, live progress, and no hosting limits.

[![MIT License](https://img.shields.io/badge/license-MIT-ff2e4c.svg)](LICENSE)
[![Python 3.10+](https://img.shields.io/badge/python-3.10%2B-ff2e4c.svg)](pyproject.toml)
[![Tests](https://img.shields.io/badge/tests-94%20passed-ff2e4c.svg)](tests/)
[![Platform](https://img.shields.io/badge/platform-macOS%20%7C%20Linux%20%7C%20Windows%20%7C%20Android-ff2e4c.svg)](#install)
[![Android APK](https://img.shields.io/badge/Android-APK%20download-ff2e4c.svg)](https://github.com/DarkStorm909/Kestrel-2.0/releases/latest)

![Kestrel — download anything, fast](docs/hero.png)

**[Download the Android APK](https://github.com/DarkStorm909/Kestrel-2.0/releases/latest)**
&nbsp;·&nbsp; **[Run it on your computer](#install)** &nbsp;·&nbsp; [How it works](#architecture)

### The new interface — "Crimson Atelier"

Scarlet and champagne gold on warm obsidian. Two themes, one codebase, no build
step: `index.html` + `app.css` + `app.js` — around 2,300 lines that a browser
reads directly, driven by a WebSocket so progress bars move without polling.

Every plate and sheet is drawn with a gilded 1px border that runs gold along the
light edge and scarlet along the shadow edge. Progress bars sweep from gold into
crimson. The wordmark is set in a serif and filled with a champagne-to-scarlet
gradient in the dark theme, and deep crimson-to-gold in the light one.

![Kestrel dark theme](docs/ui-dark.png)
![Kestrel light theme](docs/ui-light.png)

## Two ways to run it

| | What you get | Get it |
| --- | --- | --- |
| **Desktop / server** | The full web UI at `127.0.0.1:8777` — video, direct links, torrents and magnets. Uses your machine's connection and disk. | [Jump to install](#install) |
| **Android app** | A standalone APK with `yt-dlp`, `FFmpeg` and `aria2c` bundled inside. No Termux, no PC, no setup. | [Download APK](https://github.com/DarkStorm909/Kestrel-2.0/releases/latest) |

The APK is attached to this repository's
[**latest-android**](https://github.com/DarkStorm909/Kestrel-2.0/releases/tag/latest-android)
release, so access follows repository access — if you can read the repo, you can
get the APK, and if you can't, you can't.

**APK integrity:** `Kestrel-Android.apk` v4.0.0, SHA-256
`82c5a90eb1b0d8c376eda7a015e9d6096b5f19f29c24ba05e0cd8879f9910dfa`. Verify with
`sha256sum Kestrel-Android.apk` before installing.

## Why local

A hosted media downloader gets blocked: YouTube and friends reject datacenter
IPs, and proxying downloads for strangers is both expensive and a copyright
problem. Kestrel runs on `127.0.0.1`, so it uses *your* connection, your IP, and
your disk. Nothing leaves your machine except the requests you asked for.

## What it does

| Target | Engine | Notes |
| --- | --- | --- |
| Video/audio pages (YouTube, Vimeo, social) | **yt-dlp** | Up to 8K/4K/2K quality picker, audio-only, playlists |
| Direct links (`http`, `https`, `ftp`) | **aria2** | Up to 16 parallel connections, resumable, auto-detects HTML video pages |
| Magnet links and `.torrent` | **aria2** | DHT, no seeding after completion |
| Anything else | aria2 | Paste it and Kestrel routes it |

Around that: a live queue over WebSocket, pause/resume/cancel/retry, a file
browser with in-place video and audio preview, a speed sparkline, saved
settings, dark and light themes, and keyboard-first use.

## Install

You need **Python 3.10+** and **aria2c** (plus **ffmpeg** if you want video
merging and audio extraction).

```bash
# macOS
brew install python aria2 ffmpeg

# Debian / Ubuntu
sudo apt install python3 python3-venv aria2 ffmpeg

# Windows (PowerShell)
winget install Python.Python.3.12 aria2.aria2 Gyan.FFmpeg
```

Then:

```bash
git clone https://github.com/DarkStorm909/Kestrel-2.0.git kestrel && cd kestrel
./run.sh          # macOS / Linux — creates .venv, installs, starts
run.bat           # Windows
```

Open **http://127.0.0.1:8777** and paste a link. Kestrel is an installable
web app — use your browser's "Install" / "Add to Home screen" to get a proper
icon and a chrome-free window.

**Pushing to GitHub from a phone:** see [PUSH-FROM-PHONE.md](PUSH-FROM-PHONE.md)
— three routes, including one with no terminal at all.

**Android app & video grabber:** Kestrel ships with a **standalone native Android
APK (`android/`)** bundling `yt-dlp`, `FFmpeg` and `aria2c`, plus a **built-in
video-grabber browser** that pops a floating **Download Video** button right on
top of website videos (with live HLS `.m3u8` / `.mpd` / `.mp4` stream sniffing)
so you never have to copy links. On desktop, load the included **`extension/`**
folder in Chrome / Edge / Brave (`chrome://extensions` → *Developer mode* →
*Load unpacked*) for the same IDM-style floating popup over every website video.
Grab the APK from the [**latest-android release**](https://github.com/DarkStorm909/Kestrel-2.0/releases/tag/latest-android),
or see [ANDROID.md](ANDROID.md) for details.

`run.sh` handles the virtualenv on first run. Use `./mobile.sh` to make it
reachable from your phone, and `./mobile-setup.sh` on Termux to install the
Android-side dependencies. If you prefer to do it by hand:

```bash
python3 -m venv .venv && source .venv/bin/activate
pip install -e ".[dev]"
python -m kestrel
```

Kestrel checks for `aria2c` and `ffmpeg` at startup and tells you plainly which
features are off if either is missing — it will not silently fail.

## Using it

- **Paste** into the box. The hint underneath tells you how the link will be
  handled before you commit.
- **Audio only** strips media pages down to MP3.
- **Playlist** is required for channels and playlists; Kestrel refuses them
  otherwise so a stray `list=` does not start a 500-item download.
- **Force video** forces `yt-dlp` extraction on any webpage, and if a direct
  link unexpectedly returns an HTML page instead of a file, Kestrel automatically
  deletes the HTML page and retries with `yt-dlp`.
- **Quality** caps the resolution (`8K` / `4320p`, `4K` / `2160p`, `2K` / `1440p`,
  `1080p`, `720p`, `480p`, `360p`); "Best" takes the highest resolution offered.
- **Files** tab previews video, audio and images in place, and can reveal or
  delete anything in the download folder.

Keyboard: `Ctrl`/`Cmd`+`L` focuses the link box, `Esc` closes dialogs.

## Configuration

Copy `.env.example` to `.env`, or just export variables.

| Variable | Default | Meaning |
| --- | --- | --- |
| `KESTREL_DOWNLOAD_DIR` | `~/Downloads/Kestrel` | Where finished files go |
| `KESTREL_STATE_DIR` | `~/.kestrel` | Queue database |
| `KESTREL_PORT` | `8777` | Web UI port |
| `KESTREL_SPLIT` | `8` | Parallel connections per file |
| `KESTREL_MAX_CONN` | `8` | Max connections to one server |
| `KESTREL_MAX_SPEED` | `0` | Global cap, e.g. `5M`; `0` is unlimited |
| `KESTREL_MAX_CONCURRENT` | `3` | Simultaneous downloads |
| `KESTREL_ALLOW_REMOTE` | `0` | Bind to all interfaces — see Security |

You can also pass CLI flags (`python -m kestrel --port 8777 --allow-remote --download-dir /path`).
Most of these are also editable live in the Settings sheet and persisted across restarts.

## Security

Kestrel downloads from URLs you give it, which makes it a potential
server-side request forgery engine. So:

- It binds to **loopback only** unless you set `KESTREL_ALLOW_REMOTE=1`, and it
  warns you loudly when you do.
- Browser requests are checked against a Host/Origin allowlist (defeating DNS
  rebinding) and must carry a custom `x-kestrel` header, which a cross-site form
  cannot set.
- File access is resolved and verified to be inside the download folder, so
  `../` and symlinks cannot escape it.
- A strict CSP is sent with every page.

There is **no authentication**. Do not expose it to a network you do not trust.
Running `./mobile.sh` sets `KESTREL_ALLOW_REMOTE=1`, which makes the API visible
to every device on your Wi-Fi — fine on your home network, reckless on public
Wi-Fi. Stop Kestrel when you're done.

## Architecture

```
kestrel/
  config.py        settings, tool discovery
  queue.py         job model; aria2 RPC + yt-dlp subprocess; state machine
  store.py         SQLite persistence (WAL) for jobs and settings
  server.py        FastAPI routes, security guard, WebSocket fan-out
  static/
    index.html     the shell: nav, composer, sheets
    app.css        design tokens, dark + light themes
    app.js         WebSocket state, rendering, actions
tests/             offline test suite, no network required
```

The UI deliberately has **no framework and no build step**. It is three files a
browser reads directly, which means `git clone && ./run.sh` never needs npm, and
the whole front end can be read end to end in one sitting. State arrives as a
snapshot over `/ws` once a second; every action posts to `/api` with the
`x-kestrel` header the server requires.

Three decisions worth knowing:

1. **aria2 does the heavy lifting.** Reimplementing multi-connection HTTP *and*
   BitTorrent is a project on its own; aria2 already does both behind one RPC.
   yt-dlp is wired to use aria2 as its external downloader, so media downloads
   get parallel connections too.
2. **API port is ephemeral by default.** aria2 is started on a free port with a
   per-run secret token. A fixed port collides the moment you run two instances
   or a stale aria2 is still alive — which surfaces as confusing "Unauthorized"
   errors.
3. **State machine over polling.** Jobs move through
   `queued → active → (paused) → complete | error`, driven by a 0.7s batch poll
   of aria2. A reconciler reattaches after a restart and marks genuinely lost
   downloads as retryable.

## Tests

```bash
pip install -e ".[dev]"
pytest -q
```

The test suite runs against a local range-capable HTTP server and simulated media
downloader — no external network, no API keys. It covers link and media classification,
the security guard and WebSocket Origin checks, path traversal, validation,
byte-exact multi-connection download, pause/resume, cancel/retry, persistence,
the files API and settings round-trips.

## Known limits

- **YouTube may need cookies.** If a video refuses to play, export cookies from
  your browser and pass `--cookies` — see the yt-dlp FAQ. This is a yt-dlp
  concern, not a Kestrel one.
- Torrents are downloaded but **not seeded** afterwards (deliberate default).
- Speed limiting is enforced by aria2 broadly, not per connection, so a very low
  cap on a small file can still overshoot.
- No queue reordering yet; jobs run in the order added.
- **Android:** 8K and torrent downloads, plus scrolling, playback and picture-in-picture,
  have **not been validated on a physical device** for the v4 release. Treat the APK
  as a preview for those specific features.
- The Android *Private Vault* hides files from the gallery but **does not encrypt
  them**; Wi-Fi sharing serves files over unencrypted HTTP to anyone with the link.
  See the release notes for the full list.

## Contributing

Issues and pull requests are welcome — bug reports with the URL type that failed
and the relevant log line are the most useful thing you can send.

```bash
pip install -e ".[dev]"
pytest -q          # 94 tests, no network or API keys required
```

Run `./run.sh` for the normal workflow; it creates the virtualenv and installs
dependencies on first use. Please keep the test suite green and match the
existing style (`ruff` config lives in `pyproject.toml`).

## License

[MIT](LICENSE) © Muhammad Rehan and Muhammad Adnan. Bundled third-party tools
(`yt-dlp`, `FFmpeg`, `aria2`) keep their own licenses — see
[THIRD-PARTY.md](THIRD-PARTY.md) for details on redistribution.

## Contact

**Muhammad Rehan** — [@DarkStorm909](https://github.com/DarkStorm909)
**Muhammad Adnan**

For bugs and feature requests, please open a
[GitHub issue](https://github.com/DarkStorm909/Kestrel-2.0/issues) rather than
calling — it keeps the discussion searchable for everyone else.

