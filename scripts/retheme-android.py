"""Re-theme the Android app to the Kestrel 2.0 "Crimson Atelier" palette.

The native app predates the web redesign and still ships the old
teal / navy / emerald skin: ~250 distinct colour literals spread across
``Color.parseColor("#...")`` calls, ``KestrelIcons`` constants, and — the part
that is easy to miss — bare hex inside inline CSS/SVG that the app renders in
its webviews. Hand-editing that is slow and error-prone, so the bulk of the work
here is a *hue + lightness transform* that moves every colour into the new
palette while preserving the app's contrast structure:

    cold navy / blue / teal  ->  warm obsidian, or scarlet when it was an accent
    cyan / blue              ->  champagne gold (secondary / informational)
    dark browns / near-black ->  warm obsidian surfaces (never lifted to gold)
    cream / pale gold        ->  champagne gold, retuned to the new ramp
    red / pink / coral       ->  scarlet, deepened away from rose
    neutral text             ->  warm parchment

Alpha is always preserved, so translucent overlays keep their intent.

After the bulk transform, two things are pinned by hand because a hue rotation
cannot get them right:

  1. ``KestrelIcons`` design tokens — these are the canonical values that must
     match the web UI's CSS exactly.
  2. Third-party brand marks (YouTube, Google, Instagram, ...) — they must keep
     their owners' colours. A scarlet YouTube glyph reads as a broken asset.

Both are idempotent: re-running this script yields the same file contents.

Usage:
    python scripts/retheme-android.py --dry-run   # show the mapping table
    python scripts/retheme-android.py             # apply
"""
from __future__ import annotations

import argparse
import colorsys
import re
from pathlib import Path

KOTLIN = Path("android/app/src/main/java/io/kestrel/downloader")

# --- the target ramp ------------------------------------------------------- #
# Kept in sync with kestrel/static/app.css by tests/test_kestrel.py.
OBSIDIAN = (7, 5, 6)
OBSIDIAN_MID = (17, 13, 14)
CRIMSON = (255, 46, 76)
CRIMSON_DEEP = (124, 10, 30)
GOLD = (233, 196, 106)
GOLD_BRIGHT = (246, 231, 193)
PARCHMENT = (247, 241, 232)
MUTED = (138, 122, 110)


def _hls(rgb: tuple[int, int, int]) -> tuple[float, float, float]:
    r, g, b = (c / 255 for c in rgb)
    return colorsys.rgb_to_hls(r, g, b)


def _rgb(h: float, lum: float, sat: float) -> tuple[int, int, int]:
    r, g, b = colorsys.hls_to_rgb(h, min(1.0, max(0.0, lum)), min(1.0, max(0.0, sat)))
    return tuple(round(c * 255) for c in (r, g, b))


def classify(rgb: tuple[int, int, int]) -> str:
    """Bucket a colour by its role in the old palette.

    The app has two accent families that must not be merged:
      - teal / mint  serves as the primary accent (buttons, active state)
      - blue / cyan  serves as secondary / informational
    Teal therefore maps to crimson (the new primary) while blue maps to gold
    (the new secondary). Collapsing both to crimson makes every state read the
    same, which is what makes a reskin look cheap.
    """
    r, g, b = rgb
    hue, lum, sat = _hls(rgb)
    hue *= 360
    if sat < 0.12:
        return "neutral"
    # Boundaries matter: mint sits at 165-170, cyan around 190, true blue 210+.
    if 150 <= hue < 196:                # teal / mint
        return "crimson" if lum > 0.40 else "obsidian"
    if 196 <= hue <= 280:               # cyan / blue / violet
        return "gold" if lum > 0.45 else "obsidian"
    if 280 <= hue < 340:                # magenta / pink
        return "crimson"
    if hue >= 340 or hue < 20:          # red
        return "crimson"
    return "gold"                       # orange / yellow / cream / brown


def transform(rgb: tuple[int, int, int]) -> tuple[int, int, int]:
    """Map one colour into the Crimson Atelier palette."""
    _h, lum, _s = _hls(rgb)
    role = classify(rgb)

    if role == "obsidian":
        # Warm it up, pull saturation down, keep the shadow ladder intact so
        # surfaces keep stacking in the same visual order.
        return _rgb(14 / 360, lum * 0.94, 0.26)

    if role == "neutral":
        # Text and hairlines: warm parchment, same luminance. This is what keeps
        # "#FFFFFF" from glaring and "#8E9AB8" subtitle grey readable on obsidian.
        return _rgb(32 / 360, lum, 0.10)

    if role == "gold":
        # A dark yellow/brown is a SURFACE (pressed state, inset panel), not an
        # accent. Lifting its lightness would put a glowing olive block where a
        # shadow belongs, so very dark golds go down the obsidian path instead.
        if lum < 0.18:
            return _rgb(14 / 360, lum * 0.94, 0.26)
        out_l = min(0.88, max(0.22, lum))
        return _rgb(42 / 360, out_l, min(0.72, max(0.30, _s)))

    # Crimson. Two problems to avoid here:
    #   1. preserving lightness exactly turned the dominant mint (#9AF5E1,
    #      L=0.78) into rose pink #EE5871 — pretty, but not the house scarlet.
    #   2. forcing #FF2E4C everywhere flattens the shadow ladder and kills the
    #      hover/pressed states that make the UI feel crafted.
    # So compress lightness into a scarlet band, biased downward for the very
    # bright accents that carry the most pixels, while keeping ordinal order
    # (a dim colour stays dimmer than a bright one).
    out_l = 0.24 + (lum ** 1.6) * 0.36         # 0.78 -> 0.49, 0.42 -> 0.30
    out_l = min(0.62, max(0.20, out_l))
    return _rgb(351 / 360, out_l, min(0.95, max(0.62, _s)))


# Colours can appear in two shapes in this codebase:
#   1. quoted Kotlin literals            "#FF2E4C"
#   2. bare hex inside inline CSS/SVG    color:#9AF5E1
# Matching only (1) silently left every webview style block on the old teal
# palette, which is exactly the "same app, new logo" bug this script exists to
# prevent. Match the hash form anywhere, then rebuild without touching the
# surrounding code.
HEX_RE = re.compile(r'"#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})"|#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})\b')

# Regions whose colours must never be re-themed. Note: match the DEFINITION of
# brandBgColors, not the bare name — the name also occurs at its call site, and
# protecting from there would shield the wrong block.
PROTECTED_MARKERS = ("fun brandBgColors", "BRAND_OFFICIAL")


def protected_spans(text: str) -> list[tuple[int, int]]:
    """Character ranges to leave alone (third-party brand colours)."""
    spans: list[tuple[int, int]] = []
    for marker in PROTECTED_MARKERS:
        start = text.find(marker)
        if start == -1:
            continue
        brace = text.find("{", start)
        if brace == -1:
            continue
        depth, i = 0, brace
        while i < len(text):
            if text[i] == "{":
                depth += 1
            elif text[i] == "}":
                depth -= 1
                if depth == 0:
                    break
            i += 1
        spans.append((start, i + 1))
    return spans


def already_themed(hex_str: str) -> bool:
    """True if this colour already sits in the Crimson Atelier palette.

    Makes the script idempotent: without it, a second run would re-transform the
    crimson it just wrote and drift the theme a little further each time.
    """
    h = hex_str.upper()
    body = h[2:] if len(h) == 8 else h
    rgb = tuple(int(body[i:i + 2], 16) for i in (0, 2, 4))
    _h, lum, sat = _hls(rgb)
    hue = _h * 360
    # warm near-neutrals and dark obsidian are already on-palette
    if sat < 0.45 and (hue < 60 or hue > 340):
        return True
    if lum < 0.13 and 0 <= hue <= 60:
        return True
    # scarlet band
    if 340 <= hue <= 360 or hue < 12:
        return sat >= 0.55 and 0.18 <= lum <= 0.65
    # champagne band
    if 30 <= hue <= 55:
        return 0.20 <= lum <= 0.92
    return False


def convert_literal(group: str) -> tuple[str, tuple[int, int, int], tuple[int, int, int]]:
    has_alpha = len(group) == 8
    alpha = group[:2] if has_alpha else ""
    body = group[2:] if has_alpha else group
    rgb = tuple(int(body[i:i + 2], 16) for i in (0, 2, 4))
    out = transform(rgb)
    hex_out = (alpha.upper() + "".join(f"{c:02X}" for c in out)) if has_alpha \
        else "".join(f"{c:02X}" for c in out)
    return hex_out, rgb, out


# --- hand-pinned regions ---------------------------------------------------- #
# Exact source blocks that a hue transform cannot get right. Applied after the
# bulk pass and idempotent, so re-running the script always lands the same text.

ICONS_HEADER = '    // Kestrel 2.0 "Crimson Atelier" — obsidian, scarlet, champagne gold.'
ICONS_BLOCK_FROM = '    const val BG_DEEP = '
ICONS_BLOCK_NEW = '''    // Kestrel 2.0 "Crimson Atelier" — obsidian, scarlet, champagne gold.
    // Canonical values; the web UI's app.css uses the same tokens.
    const val BG_DEEP = "#070506"        // obsidian ground
    const val BG_SURFACE = "#0C0909"     // sidebar / sheet
    const val BG_CARD_TOP = "#1A1413"    // card top of the gradient
    const val BG_CARD_BOT = "#110D0E"    // card bottom
    const val BG_ELEVATED = "#1E1715"    // raised chips, inputs
    const val GOLD_PRIMARY = "#E9C46A"   // champagne gold — hairlines, values
    const val GOLD_BRIGHT = "#F6E7C1"    // champagne highlight, emphasis text
    const val GOLD_DEEP = "#C9A227"      // gold in shadows / gradients
    // Named for the old palette, kept so every call site still compiles.
    // Both now hold scarlet: the accent and the pressed/gradient end.
    const val CYAN_ACCENT = "#FF2E4C"    // primary accent (was teal)
    const val EMERALD_OK = "#C1122F"     // deep crimson, pressed / gradient end
    const val CRIMSON_DEEP = "#7C0A1E"   // shadow end of the CTA gradient
    const val TEXT_PRIMARY = "#F7F1E8"   // warm parchment (never pure white)
    const val TEXT_MUTED = "#C3B5A8"     // secondary
    const val TEXT_DIM = "#8A7A6E"       // meta / labels
    const val STROKE_GOLD = "#29E9C46A"  // 16% gold hairline
    const val STROKE_SUBTLE = "#1AFFFFFF"
'''

BRAND_BLOCK_RE = re.compile(
    r'private fun brandBgColors\(brand: Brand\): Pair<String, String> = when \(brand\) \{.*?\n    \}',
    re.S,
)

BRAND_BLOCK_NEW = '''private fun brandBgColors(brand: Brand): Pair<String, String> = when (brand) {
        Brand.YOUTUBE -> "#C4302B" to "#8B1A17"
        Brand.GITHUB -> "#24292F" to "#14181D"
        Brand.GOOGLE -> "#4285F4" to "#1F5FBF"
        Brand.INSTAGRAM -> "#E1306C" to "#833AB4"
        Brand.TIKTOK -> "#22242A" to "#111318"
        Brand.X_TWITTER -> "#24292F" to "#111318"
        Brand.FACEBOOK -> "#1877F2" to "#0F4FA8"
        Brand.REDDIT -> "#FF4500" to "#B32F00"
        Brand.DUCKDUCKGO -> "#DE5833" to "#A33C1F"
        Brand.BRAVE -> "#FB542B" to "#B33516"
        Brand.BING -> "#0C7FA8" to "#085870"
        Brand.VIMEO -> "#1AB7EA" to "#0F7A9C"
        Brand.SOUNDCLOUD -> "#FF7700" to "#B35400"
        Brand.ARCHIVE -> "#4A4A52" to "#2A2A30"
        Brand.TORRENT_MAGNET -> "#8E5BC9" to "#5A3A82"
        else -> "#2A211E" to "#181312"
    }'''

BRAND_DOC = '''    /**
     * Badge backgrounds for third-party brand marks.
     *
     * These are deliberately NOT part of the Kestrel palette. A YouTube or
     * Instagram glyph in the house scarlet reads as a broken asset or an
     * impersonation, so each keeps its owner's hue family and is only deepened
     * enough to sit on obsidian without glowing.
     *
     * scripts/retheme-android.py treats this function as a protected region.
     */
'''


def pin_icons(text: str) -> str:
    """Replace the whole KestrelIcons token block with the canonical values."""
    # Anchor on the header comment when it is already there, otherwise on the
    # first token. Without this, a re-run re-inserts the header above the old
    # one and the comment grows by two lines each time.
    start = text.find(ICONS_HEADER)
    if start == -1:
        start = text.find(ICONS_BLOCK_FROM)
    if start == -1:
        return text
    # the block runs until the first line that is not a const val / comment
    end = start
    for line in text[start:].splitlines(keepends=True):
        stripped = line.strip()
        if stripped.startswith("const val") or stripped.startswith("//") or not stripped:
            end += len(line)
        else:
            break
    return text[:start] + ICONS_BLOCK_NEW + text[end:]


def pin_brand(text: str) -> str:
    """Force third-party brand marks back to their official hues."""
    m = BRAND_BLOCK_RE.search(text)
    if not m:
        return text
    body = BRAND_BLOCK_NEW
    # keep / insert the explanatory doc comment once
    if "protected region" not in text[max(0, m.start() - 700):m.start()]:
        body = BRAND_DOC + "    " + body
    return text[:m.start()] + body + text[m.end():]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    seen: dict[str, tuple[tuple[int, int, int], tuple[int, int, int]]] = {}
    total = 0

    for path in sorted(KOTLIN.glob("*.kt")):
        text = path.read_text(encoding="utf-8")
        protected = protected_spans(text)

        def repl(match: re.Match[str], protected: list[tuple[int, int]] = protected) -> str:
            nonlocal total
            if any(a <= match.start() < b for a, b in protected):
                return match.group(0)      # brand mark: leave untouched
            total += 1
            quoted = match.group(1) is not None
            src = match.group(1) if quoted else match.group(2)
            if already_themed(src):
                return match.group(0)      # re-run: leave themed colours alone
            new, old_rgb, new_rgb = convert_literal(src)
            seen[src] = (old_rgb, new_rgb)
            return f'"#{new}"' if quoted else f"#{new}"

        updated = HEX_RE.sub(repl, text)

        if path.name == "KestrelIcons.kt":
            updated = pin_brand(pin_icons(updated))

        if not args.dry_run and updated != text:
            path.write_text(updated, encoding="utf-8")
            print(f"  rewrote {path.name}")

    print(f"\n{total} literals, {len(seen)} distinct colours")
    if args.dry_run:
        print("\n  old        ->  new          role")
        for src, (old, new) in sorted(seen.items(), key=lambda kv: kv[1][0]):
            role = classify(old)
            nh = "".join(f"{c:02X}" for c in new)
            print(f"  #{src:<9} -> #{nh:<9}  {role}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
