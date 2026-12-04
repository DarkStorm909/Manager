# Changelog

All notable changes to Kestrel. Version numbers follow
[Semantic Versioning](https://semver.org/).

## [2.0.0] — 2026-12-04

The interface rewrite. No API changes: every endpoint the old UI used still
behaves identically, so an existing `~/.kestrel` state database carries over.

### New interface, from scratch

The whole front end was rebuilt as three files with no framework and no build
step: `index.html`, `app.css`, `app.js` (~2,150 lines total).

- **Two themes.** Dark and light, with the toggle remembered in
  `localStorage` and `prefers-color-scheme` respected on first visit.
- **Live state over WebSocket.** Job rows are patched in place, so progress
  bars animate instead of resetting on every poll. The socket reconnects with
  exponential backoff and the sidebar shows the real connection state.
- **Real error surface.** The engine pill distinguishes "aria2 missing" (a
  degraded but working state) from an actual startup crash. Previously a
  missing `aria2c` was indistinguishable from a broken server.
- **Speed sparkline** drawn from a rolling 40-second window.
- **Confirmation sheet** before anything downloads: fetched filename, format
  mode, quality grid limited to the resolutions the source actually offers,
  and a per-download folder override.
- **Library view** with real thumbnails for images, in-place preview for video
  and audio, and one-click reveal in the system file manager.
- **Drag and drop** a `.torrent` file anywhere on the window.
- **Keyboard**: `Ctrl`/`Cmd`+`L` focuses the link box, `Esc` closes sheets.
- Responsive down to phone width; installable as a PWA with the existing
  manifest and service worker.

### Fixed

- **Double boot wired every listener twice.** `DOMContentLoaded` firing again
  (cached-page restore) would attach a second copy of every handler, which made
  the theme toggle appear to do nothing — it flipped twice. `boot()` is now
  idempotent and the script starts immediately when the DOM is already parsed.
- **`/api/reveal` now accepts `GET`** so the UI can link to it, behind the same
  Host/Origin guard.
- **Stack overflow on large `.torrent` drops** — the base64 conversion spread
  the whole buffer into `String.fromCharCode`; it now encodes in 32 KB chunks.
- `ANDROID.md` pointed at a release tag that does not exist in this repo. The
  APK now links to the dedicated `Kestrel-Releases` repo.

### Added

- `LICENSE` (MIT), `THIRD-PARTY.md` covering the GPL/LGPL obligations of the
  bundled `aria2` and `FFmpeg` binaries, `CONTRIBUTING.md`, and issue templates.
- `docs/launch-kit.md` and `docs/repo-settings.md` — launch copy per channel and
  the exact metadata to apply.
- `android/SIGNING.md` — how to rotate the currently committed keystore.
- **8 UI regression tests** (94 total, up from 86) that fail if an icon
  reference, a DOM id, or the confirm-sheet-flow contract breaks.

### Android

Unchanged in this release; the APK remains v4.0.0. See the notes on
[Kestrel-Releases](https://github.com/DarkStorm909/Kestrel-Releases/releases/latest).

## Prior history

Earlier releases (v2.4 → v4.0) were developed in `DarkStorm909/Kestrel` and are
preserved in this repository's git history.
