# Kestrel — launch kit

> **ON HOLD — Kestrel is distributed privately.** This document is kept as a
> record for a future public launch. Nothing here should be executed while the
> repository is private: a launch post pointing at a private repo sends everyone
> to a 404. See [private-distribution.md](private-distribution.md) for how
> access currently works.

Working notes for getting Kestrel in front of people. Written for the
`Kestrel-2.0` repo. **Read the order-of-operations section before posting
anything.**

---

## 0. Order of operations (do not skip)

Posting before these are done wastes your one shot at a launch spike.

| # | Do this | Why it's blocking |
| --- | --- | --- |
| 1 | **Rotate the Android signing key** | The keystore *and* its password are in git. Going public publishes them. |
| 2 | Merge PR #1 so `main` has the code | Everything links to `main`. |
| 3 | Set the repo **description** + **topics** | GitHub search and topic pages are how strangers find repos. |
| 4 | Upload `docs/social.png` as the **social preview** | Every link you post on Discord/Slack/X unfurls with it. |
| 5 | Confirm the APK link works **while logged out** | Only when you go public — right now it should return 404. |
| 6 | Record a **15-second GIF** (see §5) | The single highest-conversion asset. A still screenshot converts far worse. |

### Repo settings to apply

**Description** (160 char limit):

```
Self-hosted download manager for video, direct links and torrents. Runs on your
own machine — FastAPI + yt-dlp + aria2, plus a standalone Android APK.
```

**Topics:**

```
downloader  self-hosted  yt-dlp  aria2  fastapi  python  torrent  magnet
video-downloader  android-apk  privacy  no-cloud
```

**Website field:** `https://github.com/DarkStorm909/Kestrel-2.0/releases/latest`

---

## 1. The positioning that actually works

Do **not** lead with "universal downloader". That category is crowded, and
moderators treat it as spam-adjacent.

Lead with **the constraint you removed**:

> A hosted downloader gets blocked, because YouTube rejects datacenter IPs and
> proxying strangers' downloads is expensive and legally messy. Kestrel runs on
> `127.0.0.1` — so the request comes from *your* IP and lands on *your* disk.
> No hosting, no account, no queue limits, nothing to sign up for.

That is a real, checkable, engineering-shaped claim. It is also the one thing
that distinguishes Kestrel from a hundred web wrappers. Everything else
(multi-connection, 8K, torrents) is table stakes by comparison.

**One-line variants:**

- Short: *"A local-first download manager that uses your IP instead of a server's."*
- For self-hosters: *"aria2 + yt-dlp with a UI that isn't a command line."*
- For developers: *"The interesting bit is the state machine and the ephemeral aria2 port."*

---

## 2. Show HN

Post Tue–Thu, 08:00–10:00 US Eastern (18:00–20:00 PKT). Title must be the plain
project name or it gets flagged.

**Title:**

```
Show HN: Kestrel – a download manager that runs on your own machine
```

**Body:**

```
I kept running into the same wall with download tools: hosted ones get blocked
because YouTube and friends reject datacenter IPs, and proxying strangers'
downloads is both expensive and a copyright problem. CLI tools work but I wanted
something with a real queue I could leave open.

Kestrel runs on 127.0.0.1. It uses your connection, your IP, your disk. There's
no account and no server to pay for.

What it does:
- Video/audio pages via yt-dlp (8K/4K/2K quality picker, audio-only, playlists)
- Direct links via aria2 (up to 16 parallel connections, resumable)
- Magnet links and .torrent files via aria2
- A live queue over WebSocket with pause/resume/cancel/retry, a file browser
  with in-place preview, and a speed sparkline

Three implementation notes, since those are the parts I'd want to read about:

1. aria2 does the heavy lifting. Reimplementing multi-connection HTTP AND
   BitTorrent is a project on its own; aria2 already does both behind one RPC.
   yt-dlp is wired to use aria2 as its external downloader so media downloads
   get parallel connections too.

2. aria2 runs on an ephemeral port with a per-run token. A fixed port collides
   the moment you run two instances or a stale aria2 is still alive, which
   surfaces as a confusing "Unauthorized".

3. Jobs are a state machine (queued → active → paused → complete|error), driven
   by a 0.7s batch poll, and a reconciler reattaches after a restart and marks
   genuinely lost downloads as retryable rather than leaving them stuck.

Security, since a tool that fetches arbitrary URLs is an SSRF engine by
definition: loopback-only by default, Host/Origin allowlist to defeat DNS
rebinding, a required custom header that cross-site forms can't set, path
resolution confined to the download folder, strict CSP. There is no
authentication, so don't expose it to a network you don't trust.

There's also an Android APK with yt-dlp/FFmpeg/aria2 bundled inside, so it works
with no Termux and no PC. Full disclosure: 8K and torrent paths on Android have
not been validated on a physical device yet; the desktop server is the
well-tested path.

86 tests, no network or API keys needed: `pytest -q`.

Python 3.10+, FastAPI + uvicorn + SQLite.
```

**Then, in the comments:** answer questions, don't pitch. If someone raises the
copyright angle, agree plainly — it's a local tool for content you have the
right to download; the project deliberately has no hosted mode. Do not argue.

---

## 3. Reddit

Check each subreddit's rules **the hour you post** — downloader posts get removed
routinely and a removal looks worse than no post.

- **r/selfhosted** — best fit. Lead with "runs locally, no cloud, no account".
- **r/DataHoarder** — good fit, but they care about *resume and reliability*, so
  emphasise multi-connection, restart-reattach and the reconciler. Never claim
  "unlimited". Mention torrent support and the no-seeding default.
- **r/Python** — only if framed as an engineering write-up (FastAPI + aria2 RPC +
  state machine). A plain promo post will be removed.
- **r/AndroidApps** — the APK audience. Disclose that 8K/torrent aren't
  device-validated, up front.
- **Avoid:** most general-purpose subs and anything YouTube-adjacent; the post
  gets removed and may earn a ban.

Post as text, not a bare link — bare links to your own repo read as spam.

---

## 4. Short posts

**X / Bluesky:**

```
Kestrel: a download manager that runs on your own machine.

Hosted downloaders get blocked — YouTube rejects datacenter IPs. Kestrel runs on
127.0.0.1, so it uses your IP and your disk. yt-dlp + aria2 behind a real queue.

No account. No cloud. MIT.
```

**r/selfhosted comment-style:**

> I got tired of hosted downloaders getting IP-blocked, so I built a local-first
> one: FastAPI UI on top of aria2 + yt-dlp, with a persistent queue, pause/resume,
> and torrent support. Loopback-only by default. Happy to answer anything about
> the aria2 RPC wiring — that was the fiddly part.

---

## 5. The 15-second GIF (highest-impact missing asset)

A still screenshot shows a *UI*. A GIF shows a *download finishing*, which is
the thing people are actually shopping for. Record at 900–1000 px wide, 15 fps,
under 8 MB, and put it directly under the README tagline.

**Storyboard:**

| Time | Frame |
| --- | --- |
| 0.0–2.0 s | Paste a YouTube URL. The hint underneath changes to `video → yt-dlp`. |
| 2.0–3.0 s | Click **4K**. Confirmation appears. |
| 3.0–8.0 s | Progress bar fills; **speed meter climbs** to ~11 MB/s. This is the money shot. |
| 8.0–10.0 s | Row flips to **Completed**, thumbnail appears. |
| 10.0–14.0 s | Click the file → video **plays in place**, then the File Browser. |

Also replace `docs/shot.png` — it currently shows `slow.bin`, a test payload. A
screenshot of a test file undercuts the whole demo.

---

## 6. Compounding paths (slower, worth it)

- **`awesome-selfhosted` PR.** Strict eligibility: needs a license (now MIT ✓),
  a description, and a screenshot. Read `CONTRIBUTING.md` and match the existing
  entry format exactly, or it's closed without comment.
- **`awesome-python` / `awesome-android`** — same rules, same diligence.
- **A written post:** "What I learned building a download manager around aria2's
  RPC". Engineering posts on dev.to and r/Python compound for months; launch
  posts spike and vanish.
- **Issue templates + `good first issue`.** Convert 2–3 known limits (queue
  reordering is a clean one) into labelled issues. Contributors convert to stars
  far better than stars convert to contributors.

---

## 7. Honesty ledger — say these before someone finds them

Pre-empting weaknesses makes everything else you claim more credible, and it is
the fastest way to avoid a "this is vaporware" comment thread.

- Android 8K / torrent / scrolling / PiP are **not device-validated**.
- The Private Vault **hides** files; it does not encrypt them.
- Backups are unencrypted and may contain login cookies.
- Wi-Fi sharing is plain HTTP — anyone on the network with the link can read it.
- The DNS-over-HTTPS selector **only tests** lookups; it does not configure DNS.
- No authentication: loopback-only by default for exactly this reason.

State them once, in one place, without hedging. Then stop apologising — the rest
of the project is solid, and the tests prove it.

---

## 8. What not to do

- **Don't buy stars or use star-exchange rings.** It's detectable, and repos get
  reported and ranked down permanently.
- **Don't post the same text to five subreddits within an hour.** It reads as a
  spam campaign and gets you banned across all five.
- **Don't put phone numbers in the README.** It signals "personal project, not
  maintained" to exactly the audience you want. Use GitHub issues.
- **Don't claim "supports 1,800+ sites".** That's yt-dlp's number, not a promise
  Kestrel can keep. Attribution is fine; a guarantee is not.
