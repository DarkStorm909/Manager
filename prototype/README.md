# Kestrel · Atelier — Android UI prototype

**Status: prototype. Not published, not wired to the engine, not in any APK.**

A from-scratch design pass for the Kestrel Android app. The shipped app is a
reskin of the original UI: same 10,622 lines of Kotlin, new colours. This
prototype is the opposite approach — a new shell designed from zero, to be
reviewed before anyone commits to rebuilding the native code.

Open `index.html` in a browser. No build step, no dependencies, no network
requests of any kind.

## What's designed

Five screens, matching the app's real navigation (`Tab` enum in
`MainActivity.kt`):

| screen | content |
|---|---|
| **Downloads** | live transfer hero with progress arc, queue with per-row progress, filter/sort entry |
| **Browser** | address bar, launch tiles, horizontal "grabbed media" strip with format badges |
| **Files** | storage ring, Private Vault card, recent files by type |
| **Studio** | command tools grid, watchlist |
| **Remote** | LAN server card with copyable URL, paired devices, share actions |

## Design decisions

**Mobile-first, not a shrunken desktop.** Touch targets are ≥38px, the nav is a
thumb-reachable bottom bar, and the sheet comes up from the bottom where a thumb
can reach it. Desktop simply centres the phone frame.

**Gold is structure, crimson is action.** Hairlines, arcs, and numbers are
champagne gold; anything you *do* (primary buttons, live states, the active
marker) is crimson. That keeps red meaningful rather than decorative.

**Typography does the luxury work.** A serif for headings and figures against a
sans for UI text. Numerals are tabular so progress and byte counts don't jitter
as they tick.

**Grain over flat colour.** A subtle overlay texture keeps large dark areas from
looking like flat plastic, and the ambient radial washes give the black depth
instead of dead weight.

**Motion is short and physical.** 220–420ms, spring easing on the nav, arcs that
sweep once on entry. Everything collapses under `prefers-reduced-motion`.

**Honest content.** The vault sheet says "Not encrypted — hides, does not
encrypt", because the real app has that limitation and a prototype that hides it
would mislead whoever approves the design.

## Verified

- 25 automated checks via jsdom: tab switching, arc animation, sheet
  open/close, option selection, label rendering, zero console errors.
- No external requests. The only URL in the file is display text for the LAN
  server example.
- Accessible labels on nav buttons and inputs.

## What this is not

- **Not wired to the download engine.** All data is static sample data.
- **Not Kotlin.** Turning this into the real app means rebuilding the native UI
  — a substantial job, and it would need device testing that can't happen in a
  sandbox.
- **Not merged.** It lives on a branch so it can be reviewed or dropped.

## If approved

The realistic paths, in increasing cost:

1. **Port the look** — keep the Kotlin view structure, adopt these colours,
   spacing, and type rules. Days, not weeks.
2. **Port the shell** — rebuild navigation, headers, and card components in
   Kotlin; keep the feature screens. Weeks.
3. **Full rebuild** — this prototype becomes the spec and the native UI is
   rewritten to match. Months, and needs a device to test on.
