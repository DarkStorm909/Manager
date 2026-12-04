# Repo settings to apply (manual)

The automation available to this session can read the repo and push commits, but
**cannot change repository settings** (`PATCH /repos/...` returns 403). Apply
these by hand at
`https://github.com/DarkStorm909/Kestrel-2.0/settings` — it takes about two
minutes, and steps 1–3 are what make the repo discoverable at all.

---

## 1. Description

Settings → **About** (the gear icon on the repo home page) → Description:

```
Self-hosted download manager for video, direct links and torrents. Runs on your own machine — FastAPI + yt-dlp + aria2, plus a standalone Android APK.
```

## 2. Topics

Same panel → **Topics** (paste each, press Enter):

```
downloader
self-hosted
yt-dlp
aria2
fastapi
python
torrent
magnet
video-downloader
android-apk
no-cloud
```

Topics power `github.com/topics/self-hosted` and are a large share of organic
discovery. A repo with zero topics is nearly invisible to search.

## 3. Website

Same panel → **Website**:

```
https://github.com/DarkStorm909/Kestrel-Releases/releases/latest
```

## 4. Social preview

Settings → **General** → **Social preview** → *Upload an image*:

```
docs/social.png
```

1280×640, already at spec. This is what unfurls when anyone pastes the link into
Slack, Discord, X, WhatsApp or Reddit. Without it you get a grey generic card.

## 5. Features

Settings → **General** → Features:

- [x] Issues
- [x] Discussions ← **enable this**; it gives downloaders a "Show and tell"
      and support space without cluttering issues
- [ ] Wiki, Projects (only if you'll actually use them)

## 6. Merge PR #1 first

Nothing should link to the repo until `main` actually contains the code.
`gh pr merge 1 --merge --repo DarkStorm909/Kestrel-2.0`

---

## Verify

After applying, check while **logged out / in a private window**:

1. `https://github.com/DarkStorm909/Kestrel-2.0` — description, topics and hero
   image visible, README renders.
2. `https://github.com/DarkStorm909/Kestrel-Releases/releases/latest` — the APK
   download button is reachable without signing in.
3. Paste the repo URL into a chat app — the social card should appear.

If any of those fail, fix before you post anywhere. A launch post that lands on
a dead link cannot be re-run.
