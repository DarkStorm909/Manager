**Kestrel v4.0.0 — standalone Android APK**

`Kestrel-Android.apk` · 61.7 MB · `arm64-v8a` (64-bit phones)

## Verify before installing

```
SHA-256: 82c5a90eb1b0d8c376eda7a015e9d6096b5f19f29c24ba05e0cd8879f9910dfa
```

```bash
sha256sum Kestrel-Android.apk
```

If the checksum does not match, delete the file and download it again.

## Install

1. Download `Kestrel-Android.apk` below.
2. Tap it, then choose **Install** (allow "install unknown apps" if prompted).
3. Open **Kestrel** — the bundled `yt-dlp` + `FFmpeg` engine warms up in the background.

The APK is large because `yt-dlp`, `FFmpeg` and `aria2c` are inside it. Nothing
else needs installing — no Termux, no PC, no companion server.

## Works well in this release

- Video and audio downloads via `yt-dlp`, with a quality picker up to 4K
- Audio-only (MP3) extraction
- Direct-link downloads with parallel connections via `aria2c`
- Built-in video-grabber browser with stream sniffing (`.m3u8` / `.mpd` / `.mp4`)
- Download queue with foreground service, pause and resume
- Instagram resolver and one-tap social login for cookie capture

## Not yet validated on a physical device

Please treat these as preview rather than finished:

- 8K downloads
- Torrent and magnet downloads
- Scrolling, playback and picture-in-picture

If one of these misbehaves, an
[issue](https://github.com/DarkStorm909/Kestrel-2.0/issues) with your device model
and the failing step is genuinely useful.

## Privacy — stated plainly

- **Private Vault hides files; it does not encrypt them.** Files may still be
  readable by other apps with storage access.
- **Backups are unencrypted** and may contain login cookies. Keep them private.
- **Wi-Fi sharing is plain HTTP** — anyone on the network with the link can read
  the shared files.
- The **DNS-over-HTTPS selector only tests** lookups. It does not configure DNS
  for the browser or for downloads.

## Desktop

The full web UI for macOS / Linux / Windows adds torrents, magnets, 16× parallel
connections, a file browser with in-place preview and keyboard-first use:
[**Kestrel-2.0**](https://github.com/DarkStorm909/Kestrel-2.0).

## License

Kestrel is MIT licensed. Bundled `aria2` is GPL-2.0 and `FFmpeg` is LGPL/GPL
depending on build flags — see
[THIRD-PARTY.md](https://github.com/DarkStorm909/Kestrel-2.0/blob/main/THIRD-PARTY.md).

Kestrel is not affiliated with YouTube, Instagram, or any site it can download
from. Use it for content you have the right to download.
