# Kestrel on Android

Kestrel v2.0 ships with a **100% Standalone Native Android App (APK)** with **yt-dlp, Python, FFmpeg, and Aria2c built directly inside the APK** — **no Termux and no external server required!**

| Option | App Experience | Download Engine | Best For |
| --- | --- | --- | --- |
| **1. Standalone Native APK (`Kestrel-Android.apk`)** | Native Material Dark UI + Confirmation Popup (8K/4K, Video/Audio, Filename & Directory) + Android Share Sheet | **Built right into the APK** (`yt-dlp` + `FFmpeg` + `Aria2c`) | One-tap install & go — zero Termux or PC setup |
| **2. PC / LAN Server Tab (inside APK or PWA)** | Full Web UI + BitTorrent / Magnet support | Your PC (`./mobile.sh`) over Wi-Fi | Controlling desktop downloads or `.torrent` / `magnet:` jobs |
| **3. Optional Termux CLI Server** | Headless local Python server | Termux (`./run.sh`) | Power users scripting Kestrel from a terminal |

---

## 1. Standalone Native Android App (No Termux Needed!)

### Download & Install
1. Open the [**Latest Android Release**](https://github.com/DarkStorm909/Kestrel-Releases/releases/latest) on GitHub.
2. Download **`Kestrel-Android.apk`** (modern 64-bit `arm64-v8a` phones).
   This is currently the only asset published to `Kestrel-Releases`. The CI build
   also produces 32-bit and universal APKs; they are attached once the publish
   token is configured (see `docs/private-distribution.md`).
3. Verify the download before installing — the SHA-256 is listed on the release
   page next to the asset:
   ```bash
   sha256sum Kestrel-Android.apk
   ```
4. Tap the downloaded APK on your phone and tap **Install**.
5. Open **Kestrel** — the built-in `yt-dlp + FFmpeg` engine warms up automatically in the background.

> **Note:** the downloaded APK is ~62 MB because `yt-dlp`, `FFmpeg` and `aria2c`
> are bundled inside it. That is deliberate — it is what makes the app work
> without Termux or a PC.

### Key Features
- **Built-in IDM Video Grabber Browser (`🌐 Browser` Tab — Zero Link Copying):**
  - Browse **any website** directly inside Kestrel. Whenever a video appears on the page, a floating **`⬇ Download Video`** button pops up **directly on top of the video player** (just like Internet Download Manager on Windows!).
  - Includes a live **network stream sniffer** that automatically intercepts hidden **HLS (`.m3u8`), DASH (`.mpd`), MP4, WebM, and MP3** streams from custom website players, passing cookies + `Referer` headers automatically so protected embedded videos download cleanly.
- **True All-in-One Standalone Engine (Zero Termux Needed):**
  - **8K / 4K Media & MP3 (1,800+ Websites):** YouTube, Instagram Reels/Posts, TikTok, X/Twitter, Reddit, Facebook, Vimeo, Dailymotion & general websites (`yt-dlp` + `FFmpeg`).
  - **16× Multi-Connection Direct Downloads:** Parallel segmented downloads via bundled `Aria2c` (`ZIP`, `APK`, `ISO`, `PDF`, `MP4`, etc.) with automatic HTML sniffing.
  - **Standalone BitTorrent:** Native `magnet:?` link support and a **+ .Torrent** file picker right inside the app via `Aria2c` + DHT/PEX.
- **Instagram Resolver + 1-Tap Social Account Login (🔑):**
  - Includes an anonymous Instagram GraphQL + Embed fallback resolver for public Reels, **plus** a built-in **🔑 Connect Instagram / Social** WebView login (and `cookies.txt` importer) that captures your session cookies (`sessionid` / `HttpOnly`) once so rate-limited or follower-only Reels download effortlessly every time.
- **Flagship Safe-Area UI + Confirmation Sheet:**
  - Respects Android status bar & display-cutout insets so the top clock/battery never overlaps the header.
  - Every link opens a confirmation bottom sheet with **fetched editable filename**, **Video + Audio vs Audio Only (MP3)**, **visible 8K / 4K / 2K / 1080p / 720p / 480p / 360p grid**, **Media vs Direct engine toggle**, and **`/storage/emulated/0/Download/Kestrel`** directory.
- **Full Settings Sheet (⚙):** Configure Social Accounts & Cookies, Default Download Directory, MP4 vs MKV Container, Parallel Connections (`4×`–`16×`), Global Speed Limit, One-Tap `yt-dlp` Nightly Extractor Updates, and optional PC/LAN Server URL.

---

## 2. Connecting to a PC over Wi-Fi (Optional)

If you also run Kestrel on your computer (`./mobile.sh`), you can switch to the **PC / LAN Server** tab inside the Android app (or open `http://<PC-IP>:8777` in Chrome) to queue desktop downloads and BitTorrent magnets.

---

## 3. Running Kestrel in Termux (Optional)

If you still run the Python server inside Termux:
```bash
termux-setup-storage
pkg update -y && pkg install -y git
git clone https://github.com/DarkStorm909/Kestrel-2.0.git ~/kestrel
cd ~/kestrel
./mobile-setup.sh
./run.sh
```
- `websockets` is now installed explicitly alongside `uvicorn` so live WebSocket updates work cleanly in Termux with zero `Unsupported upgrade request` warnings, and `httpx` JSON-RPC polling noise is silenced.
- Downloads automatically default to `/storage/emulated/0/Download/Kestrel`.
