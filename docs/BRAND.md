# Brand — "Crimson Atelier"

The 2.0 identity. Scarlet and champagne gold on warm obsidian: expensive,
restrained, nothing that glows in the dark for the sake of it.

## Palette

### Dark (default) — obsidian

| Token | Hex | Use |
| --- | --- | --- |
| `--bg` | `#070506` | Page ground, warm black (never blue-black) |
| `--bg-elev` | `#0c0909` | Sidebar, sheets |
| `--panel` | `#110d0e` | Cards, rows |
| `--text` | `#f7f1e8` | Body copy |
| `--text-2` | `#c3b5a8` | Secondary |
| `--text-3` | `#8a7a6e` | Meta, labels |
| `--crimson` | `#ff2e4c` | Primary accent, active nav, CTA |
| `--crimson-2` | `#c1122f` | CTA gradient mid |
| `--crimson-deep` | `#7c0a1e` | CTA gradient end, shadows |
| `--gold` | `#e9c46a` | Hairlines, values, icons |
| `--gold-2` | `#c9a227` | Gradient start |
| `--champagne` | `#f6e7c1` | Wordmark, emphasis text |
| `--ok` | `#6ee7a8` | Ready / complete |
| `--warn` | `#ffbb55` | Degraded |
| `--bad` | `#ff5c72` | Errors |

### Light — champagne

Warm parchment, never cold grey: `--bg #fbf6ef`, `--panel #ffffff`,
`--text #24150f`, `--crimson #c1122f`, `--gold #a8801a`.

## Rules

1. **Warm black only.** The base is `#070506`; a neutral or blue-tinted dark
   instantly reads cheap next to scarlet.
2. **Gold is a hairline, never a fill.** 1px borders, icon strokes, numeric
   values. Gold blocks look like a casino.
3. **One gradient direction.** Light edge → shadow edge, top-left to
   bottom-right, everywhere: cards, buttons, sheets, chips.
4. **Scarlet means state change.** Active nav, primary CTA, live progress. Not
   decoration.
5. **Serif for identity, sans for UI.** Headings and the wordmark are serif;
   every control is sans. Body copy never goes serif.
6. **Small caps with 0.18em tracking** for labels (`ATELIER`, `DOWN`, field
   labels). This single detail does most of the "atelier" work.
7. **Nothing pure white or pure black** in the light theme.

## Icon

`docs/icon-source.png` is the master 1600×1600 mark: a crimson kestrel head in
profile, gold leading edge, beak sweeping into a downward arrow.

Regenerate the whole set with `scripts/build-icons.py` (or the source in the
commit) — it produces:

- `kestrel/static/icon-192.png`, `icon-512.png` — rounded plate baked in
- `kestrel/static/icon-maskable.png` — full bleed, art inset to 80%
- `kestrel/static/apple-touch-icon.png` (180), `favicon-64.png`
- `android/.../mipmap-*/ic_launcher.png` — legacy, squared with 16% radius
- `android/.../mipmap-*/ic_launcher_foreground.png` — **transparent**, art at
  72% of the 108dp canvas

That last one fixes a real bug: the previous foreground had a rounded square
baked into it, so Android's adaptive mask double-framed the icon inside a
circle. The foreground must be artwork on transparency, inside the safe zone.

## Type

No font files ship with Kestrel. The stack is system-native:

```css
--serif: ui-serif, "Iowan Old Style", "Palatino Linotype", Palatino, Georgia, serif;
--sans:  ui-sans-serif, system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
--mono:  ui-monospace, SFMono-Regular, "SF Mono", Menlo, Consolas, monospace;
```

Mono is used for numbers only (sizes, speeds, counts) so columns line up; that
is a large part of why the layout reads as engineered rather than drawn.
