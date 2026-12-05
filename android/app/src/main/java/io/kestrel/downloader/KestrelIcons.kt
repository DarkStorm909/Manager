package io.kestrel.downloader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.PathParser

/**
 * Kestrel Royal Obsidian & Champagne Gold Luxury Design System + Vector Brand & UI Icon Engine.
 *
 * Replaces plain emojis across Kestrel with crisp, retina-rendered vector brand logos
 * (YouTube, GitHub, Google, Instagram, TikTok, X, Facebook, Reddit, DuckDuckGo, Brave, Bing,
 * Archive.org, Vimeo, SoundCloud) and precision geometric UI icons, plus calligraphic serif
 * editorial typography.
 */
object KestrelIcons {

    // Raven Edition: crimson accents, midnight-navy surfaces, titanium text.
    // GOLD_* names are retained for compatibility with existing UI call sites.
    const val BG_DEEP = "#050A14"        // obsidian ground
    const val BG_SURFACE = "#081222"     // sidebar / sheet
    const val BG_CARD_TOP = "#15243B"    // card top of the gradient
    const val BG_CARD_BOT = "#0B1628"    // card bottom
    const val BG_ELEVATED = "#1A2A42"    // raised chips, inputs
    const val GOLD_PRIMARY = "#B9C8D9"   // champagne gold — hairlines, values
    const val GOLD_BRIGHT = "#F0F4FA"    // champagne highlight, emphasis text
    const val GOLD_DEEP = "#8196B1"      // gold in shadows / gradients
    // Named for the old palette, kept so every call site still compiles.
    // Both now hold scarlet: the accent and the pressed/gradient end.
    const val CYAN_ACCENT = "#FF2E4C"    // primary accent (was teal)
    const val EMERALD_OK = "#C1122F"     // deep crimson, pressed / gradient end
    const val CRIMSON_DEEP = "#7C0A1E"   // shadow end of the CTA gradient
    const val TEXT_PRIMARY = "#F2F5FA"   // warm parchment (never pure white)
    const val TEXT_MUTED = "#B0BED0"     // secondary
    const val TEXT_DIM = "#8699AE"       // meta / labels
    const val STROKE_GOLD = "#408EA8C7"  // 16% gold hairline
    const val STROKE_SUBTLE = "#1AFFFFFF"
    val calligraphicSerifBoldItalic: Typeface by lazy {
        Typeface.create("serif", Typeface.BOLD_ITALIC)
    }

    val calligraphicSerifItalic: Typeface by lazy {
        Typeface.create("serif", Typeface.ITALIC)
    }

    val editorialSerifBold: Typeface by lazy {
        Typeface.create("serif", Typeface.BOLD)
    }

    /**
     * Builds a luxury calligraphic title with an italic serif flourish subtitle or ornament.
     */
    fun applyCalligraphicHeading(tv: TextView, sizeSp: Float = 21f, colorHex: String = GOLD_BRIGHT) {
        tv.textSize = sizeSp
        tv.typeface = calligraphicSerifBoldItalic
        tv.letterSpacing = 0.02f
        tv.setTextColor(Color.parseColor(colorHex))
    }

    fun applyCalligraphicHeading(tv: TextView, text: String, sizeSp: Float = 21f, goldTint: Boolean = true) {
        tv.text = text
        applyCalligraphicHeading(tv, sizeSp, if (goldTint) GOLD_BRIGHT else TEXT_PRIMARY)
    }

    fun buildCalligraphicBrandLine(mainWord: String, flourish: String): CharSequence {
        val sb = SpannableStringBuilder()
        sb.append(mainWord)
        sb.setSpan(TypefaceSpan("serif"), 0, mainWord.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(StyleSpan(Typeface.BOLD_ITALIC), 0, mainWord.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(ForegroundColorSpan(Color.parseColor(GOLD_BRIGHT)), 0, mainWord.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (flourish.isNotBlank()) {
            val start = sb.length
            sb.append("  ·  $flourish")
            sb.setSpan(TypefaceSpan("serif"), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.ITALIC), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(0.76f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(Color.parseColor(CYAN_ACCENT)), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    enum class Brand {
        YOUTUBE, GITHUB, GOOGLE, GOOGLE_DRIVE, INSTAGRAM, THREADS, TIKTOK, X_TWITTER, FACEBOOK,
        REDDIT, DUCKDUCKGO, BRAVE, BING, ARCHIVE, VIMEO, SOUNDCLOUD,
        TORRENT_MAGNET, KESTREL_HOME, HOME, BOOKMARK, HISTORY, ACCOUNT_SHIELD,
        DOWNLOAD, FOLDER, STUDIO_TOOLS, PC_LAN, SETTINGS, ABOUT_INFO,
        REFRESH, SHIELD, SHIELD_ADBLOCK, FULLSCREEN, MENU_DOTS, STAR_OUTLINE, STAR_FILLED,
        BACK, ARROW_BACK, FORWARD, ARROW_FWD, SEARCH, VIDEO_FILM, AUDIO_WAVE, MIRROR_GLOBE,
        BATCH_LAYERS, SUBTITLES_CC, CHAPTERS, CHECK_VERIFIED, LOCK_KEY,
        SPARKLE, PHONE_CALL, CHAT_WHATSAPP,
        PLAY_RESUME, PAUSE, CANCEL_STOP, SHARE_SEND, LINK_CHAIN, RETRY_CW,
        TRASH_DELETE, EDIT_RENAME, UPLOAD_EXPORT, DOWNLOAD_IMPORT, INCOGNITO_MASK,
        BOLT_SPEED, CLOCK_WAIT, WIFI_SIGNAL, DOC_FILE, ARCHIVE_BOX, APK_PACKAGE, IMAGE_PIC,
        SIDEBAR_MENU, PLUS_NEW, TABS_STACK, VPN_SHIELD, MOBILE_PHONE,
        READER_BOOK, QR_SCAN, SPLIT_VIEW, ARROW_UP, ARROW_DOWN,
        SCISSORS_TRIM, COMPRESS_SHRINK, PIP_WINDOW, HEADPHONES_BG, PIN_TACK,
        CODE_SCRIPT, FLAME_BURN, FINGERPRINT_VAULT, DNS_CLOUD, BACKUP_VAULT, RSS_WATCHLIST
    }

    private fun dpPx(context: Context, dp: Float): Int =
        (dp * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    /**
     * Renders any Brand or UI vector path cleanly onto an anti-aliased high-DPI BitmapDrawable.
     */
    fun drawable(
        context: Context,
        brand: Brand,
        sizeDp: Int = 20,
        tintHex: String? = null,
        withBadgeBg: Boolean = false
    ): Drawable {
        val px = dpPx(context, sizeDp.toFloat())
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val f = px.toFloat()

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            isDither = true
            style = Paint.Style.FILL
        }

        if (withBadgeBg) {
            val bgColors = if (BrandLogoPaths.get(brand) != null || brand == Brand.GOOGLE)
                "#101B2D" to "#08111F" else brandBgColors(brand)
            paint.shader = LinearGradient(
                0f, 0f, f, f,
                Color.parseColor(bgColors.first),
                Color.parseColor(bgColors.second),
                Shader.TileMode.CLAMP
            )
            val rad = f * 0.28f
            c.drawRoundRect(RectF(0f, 0f, f, f), rad, rad, paint)
            paint.shader = null
        }

        c.save()
        if (withBadgeBg) {
            val pad = f * 0.19f
            c.translate(pad, pad)
            val scale = (f - 2 * pad) / 24f
            c.scale(scale, scale)
        } else {
            val scale = f / 24f
            c.scale(scale, scale)
        }

        drawVector24(c, brand, if (brand == Brand.GOOGLE) null else tintHex, withBadgeBg)
        c.restore()

        return BitmapDrawable(context.resources, bmp)
    }

        /**
     * Badge backgrounds for third-party brand marks.
     *
     * These are deliberately NOT part of the Kestrel palette. A YouTube or
     * Instagram glyph in the house scarlet reads as a broken asset or an
     * impersonation, so each keeps its owner's hue family and is only deepened
     * enough to sit on obsidian without glowing.
     *
     * scripts/retheme-android.py treats this function as a protected region.
     */
    private fun brandBgColors(brand: Brand): Pair<String, String> = when (brand) {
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
    }

    private fun drawPathData(c: Canvas, pathData: String, colorHex: String) {
        val p: Path = runCatching { PathParser.createPathFromPathData(pathData) }.getOrNull() ?: return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor(colorHex)
        }
        c.drawPath(p, paint)
    }

    private fun drawStrokePath(c: Canvas, pathData: String, colorHex: String, strokeWidth: Float = 2.1f) {
        val p: Path = runCatching { PathParser.createPathFromPathData(pathData) }.getOrNull() ?: return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.parseColor(colorHex)
        }
        c.drawPath(p, paint)
    }

    private fun drawVector24(c: Canvas, brand: Brand, tintHex: String?, onBadge: Boolean) {
        // Recognisable third-party silhouettes always keep their own colours,
        // even when an app-UI caller requests a house-colour tint.
        BrandLogoPaths.get(brand)?.let { logo ->
            if (brand == Brand.YOUTUBE) drawPathData(c, "M9,7L17,12L9,17z", "#FFFFFF")
            if (brand == Brand.INSTAGRAM) {
                val path = PathParser.createPathFromPathData(logo.path)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(2f, 22f, 22f, 2f, intArrayOf(
                        Color.parseColor("#FCAF45"), Color.parseColor("#E1306C"), Color.parseColor("#833AB4")
                    ), null, Shader.TileMode.CLAMP)
                }
                c.drawPath(path, paint)
            } else {
                drawPathData(c, logo.path, logo.color)
            }
            return
        }
        val fg = tintHex ?: if (onBadge) "#FFFFFF" else GOLD_PRIMARY
        when (brand) {
            // These are rendered by BrandLogoPaths above.
            Brand.GOOGLE_DRIVE, Brand.THREADS -> Unit
            Brand.YOUTUBE -> {
                val bgCol = if (onBadge) "#FFFFFF" else (tintHex ?: "#FF2E3B")
                val triCol = if (onBadge) "#D90A1C" else "#FFFFFF"
                drawPathData(
                    c,
                    "M23.4,6.2c-0.3-1-1.1-1.8-2.1-2.1C19.5,3.6,12,3.6,12,3.6s-7.5,0-9.3,0.5C1.7,4.4,0.9,5.2,0.6,6.2C0.1,8.1,0.1,12,0.1,12s0,3.9,0.5,5.8c0.3,1,1.1,1.8,2.1,2.1c1.8,0.5,9.3,0.5,9.3,0.5s7.5,0,9.3-0.5c1-0.3,1.8-1.1,2.1-2.1c0.5-1.9,0.5-5.8,0.5-5.8S23.9,8.1,23.4,6.2z",
                    bgCol
                )
                drawPathData(c, "M9.6,15.6V8.4L15.8,12L9.6,15.6z", triCol)
            }
            Brand.GITHUB -> {
                val col = tintHex ?: "#F6E9CA"
                drawPathData(
                    c,
                    "M12,0.5C5.65,0.5,0.5,5.65,0.5,12c0,5.09,3.29,9.4,7.86,10.92c0.58,0.1,0.79-0.25,0.79-0.56c0-0.27-0.01-1.17-0.02-2.12c-3.2,0.7-3.88-1.36-3.88-1.36c-0.52-1.33-1.28-1.68-1.28-1.68c-1.05-0.71,0.08-0.7,0.08-0.7c1.16,0.08,1.77,1.19,1.77,1.19c1.03,1.76,2.7,1.25,3.36,0.96c0.1-0.75,0.4-1.25,0.73-1.54c-2.55-0.29-5.24-1.28-5.24-5.69c0-1.26,0.45-2.28,1.18-3.09C5.77,7.04,5.39,5.87,6.01,4.28c0,0,0.97-0.31,3.17,1.18c0.92-0.26,1.9-0.38,2.88-0.39c0.98,0.01,1.96,0.13,2.88,0.39c2.2-1.49,3.16-1.18,3.16-1.18c0.63,1.59,0.24,2.76,0.12,3.05c0.74,0.81,1.18,1.83,1.18,3.09c0,4.42-2.69,5.39-5.26,5.68c0.41,0.36,0.78,1.06,0.78,2.14c0,1.55-0.01,2.79-0.01,3.17c0,0.31,0.21,0.67,0.8,0.56C20.22,21.39,23.5,17.08,23.5,12C23.5,5.65,18.35,0.5,12,0.5z",
                    col
                )
            }
            Brand.GOOGLE -> {
                if (tintHex != null) {
                    drawPathData(
                        c,
                        "M21.35,11.1H12v2.9h5.35c-0.25,1.4-1.05,2.55-2.25,3.35v2.75h3.6c2.1-1.95,3.3-4.8,3.3-8.2C22,11.55,21.95,11.3,21.35,11.1z M12,22c2.95,0,5.45-0.98,7.25-2.65l-3.55-2.75c-0.98,0.66-2.24,1.05-3.7,1.05c-2.85,0-5.26-1.92-6.12-4.5H2.18v2.84C3.98,19.56,7.7,22,12,22z M5.88,13.15C5.66,12.49,5.53,11.76,5.53,11s0.13-1.49,0.35-2.15V6.01H2.18C1.43,7.5,1,9.2,1,11s0.43,3.5,1.18,4.99L5.88,13.15z M12,4.35c1.61,0,3.05,0.55,4.19,1.64l3.14-3.14C17.44,1.09,14.95,0,12,0C7.7,0,3.98,2.44,2.18,6.01l3.7,2.84C6.74,6.27,9.15,4.35,12,4.35z",
                        tintHex
                    )
                } else {
                    drawPathData(c, "M21.8,11.2H12v3.1h5.58c-0.26,1.45-1.08,2.65-2.32,3.48l3.65,2.82C21.05,18.62,22.2,15.58,22.2,12C22.2,11.65,22.05,11.4,21.8,11.2z", "#4285F4")
                    drawPathData(c, "M12,22.2c2.95,0,5.44-0.98,7.26-2.65l-3.65-2.82c-0.98,0.66-2.24,1.06-3.61,1.06c-2.83,0-5.22-1.91-6.08-4.48H2.18v2.88C3.98,19.76,7.7,22.2,12,22.2z", "#34A853")
                    drawPathData(c, "M5.92,13.31C5.7,12.65,5.57,11.94,5.57,11.2s0.13-1.45,0.35-2.11V6.21H2.18C1.43,7.7,1,9.4,1,11.2s0.43,3.5,1.18,4.99L5.92,13.31z", "#FBBC05")
                    drawPathData(c, "M12,4.58c1.61,0,3.05,0.55,4.19,1.64l3.14-3.14C17.44,1.29,14.95,0.2,12,0.2C7.7,0.2,3.98,2.64,2.18,6.21l3.74,2.88C6.78,6.52,9.17,4.58,12,4.58z", "#EA4335")
                }
            }
            Brand.INSTAGRAM -> {
                val col = tintHex ?: if (onBadge) "#FFFFFF" else "#E2B54C"
                drawStrokePath(c, "M7,2.5h10A4.5,4.5,0,0,1,21.5,7v10A4.5,4.5,0,0,1,17,21.5H7A4.5,4.5,0,0,1,2.5,17V7A4.5,4.5,0,0,1,7,2.5z", col, 2.1f)
                drawStrokePath(c, "M12,7.5a4.5,4.5,0,1,0,0,9a4.5,4.5,0,1,0,0,-9z", col, 2.1f)
                val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(col); style = Paint.Style.FILL }
                c.drawCircle(17.3f, 6.7f, 1.35f, dotPaint)
            }
            Brand.TIKTOK -> {
                if (!onBadge && tintHex == null) {
                    drawPathData(c, "M16.9,3.2h-2.9v11.5c0,1.4-1.1,2.6-2.5,2.6s-2.5-1.1-2.5-2.6s1.1-2.5,2.5-2.5c0.3,0,0.6,0.1,0.8,0.2V9.4c-0.3,0-0.5-0.1-0.8-0.1c-3,0-5.4,2.4-5.4,5.4s2.4,5.4,5.4,5.4s5.4-2.4,5.4-5.4V8.8c1.1,0.8,2.5,1.3,4,1.3V7.2C18.7,7.2,16.9,5.4,16.9,3.2z", "#B80923")
                    c.save()
                    c.translate(0.9f, 0.7f)
                    drawPathData(c, "M16.9,3.2h-2.9v11.5c0,1.4-1.1,2.6-2.5,2.6s-2.5-1.1-2.5-2.6s1.1-2.5,2.5-2.5c0.3,0,0.6,0.1,0.8,0.2V9.4c-0.3,0-0.5-0.1-0.8-0.1c-3,0-5.4,2.4-5.4,5.4s2.4,5.4,5.4,5.4s5.4-2.4,5.4-5.4V8.8c1.1,0.8,2.5,1.3,4,1.3V7.2C18.7,7.2,16.9,5.4,16.9,3.2z", "#FE2C55")
                    c.restore()
                }
                drawPathData(
                    c,
                    "M16.6,3h-2.8v11.5c0,1.4-1.1,2.5-2.5,2.5s-2.5-1.1-2.5-2.5s1.1-2.5,2.5-2.5c0.3,0,0.5,0,0.8,0.1V9.3c-0.3,0-0.5-0.1-0.8-0.1c-2.9,0-5.3,2.4-5.3,5.3s2.4,5.3,5.3,5.3s5.3-2.4,5.3-5.3V8.7c1.1,0.8,2.4,1.3,3.9,1.3V7.2C18.4,7.2,16.6,5.3,16.6,3z",
                    tintHex ?: "#FFFFFF"
                )
            }
            Brand.X_TWITTER -> {
                drawPathData(
                    c,
                    "M18.24,2.25h3.31l-7.23,8.26l8.5,11.24H16.17l-5.21-6.82L4.99,21.75H1.68l7.73-8.83L1.25,2.25H8.08l4.71,6.23L18.24,2.25z M17.08,19.77h1.83L7.08,4.13H5.11L17.08,19.77z",
                    tintHex ?: "#F6E9CA"
                )
            }
            Brand.FACEBOOK -> {
                val col = if (onBadge) "#FFFFFF" else (tintHex ?: "#DDA82D")
                drawPathData(
                    c,
                    "M14,13.5h2.5l1-4H14v-2c0-1.03,0-2,2-2h1.5V2.14C17.17,2.1,15.94,2,14.64,2C11.93,2,10,3.66,10,6.7v2.8H7v4h3V22h4V13.5z",
                    col
                )
            }
            Brand.REDDIT -> {
                val col = if (onBadge) "#FFFFFF" else (tintHex ?: "#DBA424")
                drawPathData(
                    c,
                    "M12,2C6.48,2,2,6.48,2,12s4.48,10,10,10s10-4.48,10-10S17.52,2,12,2z M17.8,13.3c0.04,0.22,0.06,0.45,0.06,0.68c0,2.24-2.61,4.06-5.83,4.06s-5.83-1.82-5.83-4.06c0-0.23,0.02-0.46,0.06-0.68c-0.5-0.29-0.84-0.83-0.84-1.45c0-0.92,0.75-1.67,1.67-1.67c0.45,0,0.86,0.18,1.16,0.47c1.01-0.69,2.35-1.13,3.84-1.18l0.78-3.65c0.06-0.28,0.34-0.46,0.62-0.4l2.58,0.55c0.31-0.38,0.78-0.62,1.31-0.62c0.92,0,1.67,0.75,1.67,1.67s-0.75,1.67-1.67,1.67c-0.88,0-1.6-0.68-1.66-1.54l-2.08-0.44l-0.62,2.92c1.45,0.06,2.76,0.5,3.75,1.18c0.3-0.29,0.71-0.47,1.16-0.47c0.92,0,1.67,0.75,1.67,1.67C18.64,12.47,18.3,13.01,17.8,13.3z",
                    col
                )
            }
            Brand.DUCKDUCKGO -> {
                val col = if (onBadge) "#FFFFFF" else (tintHex ?: "#A41A2F")
                drawPathData(
                    c,
                    "M12,2a10,10,0,1,0,10,10A10,10,0,0,0,12,2z M15.6,10.9c-1.1,0.3-2.6,0.4-3.2,0.4v2.6c0.8,1.5,1.3,3.2,1.3,4.6H9.8c-0.2-2.2-1.1-5.8-1.1-8.5c0-2.5,1.4-4.2,3.5-4.2c1.8,0,3.1,1.1,3.3,2.8c1.2,0.1,2.4,0.5,2.4,1.2C17.9,10.3,16.8,10.6,15.6,10.9z",
                    col
                )
            }
            Brand.BRAVE -> {
                val col = if (onBadge) "#FFFFFF" else (tintHex ?: "#FB542B")
                drawPathData(
                    c,
                    "M19.4,4.2L16.5,2H7.5L4.6,4.2L3,8.5l2.2,6.8L12,22l6.8-6.7L21,8.5L19.4,4.2z M15.3,14.3L12,17.8l-3.3-3.5L7.5,9.5L9.8,7h4.4l2.3,2.5L15.3,14.3z",
                    col
                )
            }
            Brand.BING -> {
                val col = if (onBadge) "#FFFFFF" else (tintHex ?: "#E2B64E")
                drawPathData(
                    c,
                    "M5,3v14.8L9.6,21l9.4-5.4v-4.2l-6.4-2.3l1.3,3.3l3.1,1.2L9.6,17.8V4.6L5,3z",
                    col
                )
            }
            Brand.VIMEO -> {
                val col = if (onBadge) "#FFFFFF" else (tintHex ?: "#A91027")
                drawPathData(
                    c,
                    "M22,7.4c-0.1,2.1-1.6,5-4.5,8.7C14.5,19.9,12,21.8,9.9,21.8c-1.3,0-2.4-1.2-3.3-3.6L4.8,11.6C4.1,9.2,3.4,8,2.6,8C2.4,8,1.8,8.4,0.8,9.1L0,7.9C1.1,6.9,2.2,5.9,3.3,4.9c1.5-1.3,2.6-2,3.4-2.1c1.8-0.2,2.9,1.1,3.3,3.7c0.5,2.9,0.8,4.7,1,5.4c0.5,2.4,1.1,3.6,1.8,3.6c0.5,0,1.3-0.8,2.3-2.4c1-1.6,1.5-2.8,1.6-3.6c0.1-1.4-0.4-2.1-1.6-2.1c-0.6,0-1.2,0.1-1.8,0.4C14.5,4,16.8,2.2,19.8,2.3C21.4,2.4,22.1,4.1,22,7.4z",
                    col
                )
            }
            Brand.SOUNDCLOUD -> {
                val col = if (onBadge) "#FFFFFF" else (tintHex ?: "#DBA424")
                drawPathData(
                    c,
                    "M17.5,10.5c-0.4,0-0.8,0.1-1.2,0.2C15.8,8,13.4,6,10.5,6C9.7,6,9,6.2,8.3,6.5V18h9.2c2.5,0,4.5-2,4.5-4.5S20,10.5,17.5,10.5z M5.5,8.5h1.5V18H5.5V8.5z M2.5,11H4v7H2.5V11z",
                    col
                )
            }
            Brand.ARCHIVE -> {
                drawStrokePath(c, "M3,9h18M4,20h16M6,9v8M10,9v8M14,9v8M18,9v8M12,3L2.5,7.5h19L12,3z", fg, 1.9f)
            }
            Brand.TORRENT_MAGNET -> {
                val col = tintHex ?: if (onBadge) "#FFFFFF" else "#F3E0B3"
                drawStrokePath(c, "M6,4v7a6,6,0,0,0,12,0V4M6,8h3M15,8h3", col, 2.3f)
            }
            Brand.KESTREL_HOME, Brand.HOME -> {
                drawStrokePath(c, "M3,10.5L12,3l9,7.5V20a1,1,0,0,1-1,1h-5.5v-6h-5v6H4a1,1,0,0,1-1-1V10.5z", fg, 2.0f)
            }
            Brand.BOOKMARK, Brand.STAR_OUTLINE -> {
                drawStrokePath(c, "M12,2.6l2.9,5.88l6.5,0.95l-4.7,4.58l1.1,6.48L12,17.4l-5.8,3.09l1.1-6.48L2.6,9.43l6.5-0.95L12,2.6z", fg, 1.95f)
            }
            Brand.STAR_FILLED -> {
                drawPathData(c, "M12,2.3l3.09,6.26L22,9.57l-5,4.87l1.18,6.88L12,18.07l-6.18,3.25L7,14.44L2,9.57l6.91-1.01L12,2.3z", tintHex ?: GOLD_PRIMARY)
            }
            Brand.HISTORY -> {
                drawStrokePath(c, "M3,12a9,9,0,1,0,3-6.7L3,8M3,3.5V8h4.5M12,7v5l3.5,2", fg, 2.0f)
            }
            Brand.ACCOUNT_SHIELD, Brand.LOCK_KEY -> {
                drawStrokePath(c, "M12,12a4,4,0,1,0,0-8a4,4,0,1,0,0,8zM4.5,20.5a7.5,7.5,0,0,1,15,0", fg, 2.0f)
            }
            Brand.DOWNLOAD -> {
                drawStrokePath(c, "M12,3.5v11.5M7.5,10.8L12,15.3l4.5-4.5M4.5,19.5h15", fg, 2.2f)
            }
            Brand.FOLDER -> {
                drawStrokePath(c, "M3,6.5A1.5,1.5,0,0,1,4.5,5h5l2,2.5h8A1.5,1.5,0,0,1,21,9v9.5A1.5,1.5,0,0,1,19.5,20h-15A1.5,1.5,0,0,1,3,18.5V6.5z", fg, 2.0f)
            }
            Brand.STUDIO_TOOLS -> {
                drawStrokePath(c, "M4,4h6.5v6.5H4V4zM13.5,4H20v6.5h-6.5V4zM4,13.5h6.5V20H4v-6.5zM13.5,13.5H20V20h-6.5v-6.5z", fg, 1.95f)
            }
            Brand.PC_LAN -> {
                drawStrokePath(c, "M3,5a1.5,1.5,0,0,1,1.5-1.5h15A1.5,1.5,0,0,1,21,5v10a1.5,1.5,0,0,1-1.5,1.5h-15A1.5,1.5,0,0,1,3,15V5zM8,20.5h8M12,16.5v4", fg, 2.0f)
            }
            Brand.SETTINGS -> {
                drawStrokePath(c, "M12,15.2a3.2,3.2,0,1,0,0-6.4a3.2,3.2,0,1,0,0,6.4zM19.4,15a1.7,1.7,0,0,0,0.3,1.8l0.1,0.1a2,2,0,1,1-2.8,2.8l-0.1-0.1a1.7,1.7,0,0,0-1.8-0.3a1.7,1.7,0,0,0-1,1.5V21a2,2,0,1,1-4,0v-0.1a1.7,1.7,0,0,0-1.1-1.5a1.7,1.7,0,0,0-1.8,0.3l-0.1,0.1a2,2,0,1,1-2.8-2.8l0.1-0.1a1.7,1.7,0,0,0,0.3-1.8a1.7,1.7,0,0,0-1.5-1H3a2,2,0,1,1,0-4h0.1a1.7,1.7,0,0,0,1.5-1.1a1.7,1.7,0,0,0-0.3-1.8L4.2,6.9a2,2,0,1,1,2.8-2.8l0.1,0.1a1.7,1.7,0,0,0,1.8,0.3H9a1.7,1.7,0,0,0,1-1.5V3a2,2,0,1,1,4,0v0.1a1.7,1.7,0,0,0,1,1.5a1.7,1.7,0,0,0,1.8-0.3l0.1-0.1a2,2,0,1,1,2.8,2.8l-0.1,0.1a1.7,1.7,0,0,0-0.3,1.8V9c0,0.7,0.4,1.3,1.5,1.5H21a2,2,0,1,1,0,4h-0.1C20.2,14.5,19.6,14.9,19.4,15z", fg, 1.75f)
            }
            Brand.ABOUT_INFO -> {
                drawStrokePath(c, "M12,21a9,9,0,1,0,0-18a9,9,0,1,0,0,18zM12,11v5M12,7.5h0.01", fg, 2.0f)
            }
            Brand.REFRESH -> {
                drawStrokePath(c, "M20,11A8,8,0,0,0,5.3,7.5L3.5,9.5M3.5,5v4.5H8M4,13a8,8,0,0,0,14.7,3.5l1.8-2M20.5,19v-4.5H16", fg, 2.0f)
            }
            Brand.SHIELD, Brand.SHIELD_ADBLOCK -> {
                drawStrokePath(c, "M12,2.5L4.5,5.8v5.5c0,5,3.2,8.6,7.5,10.2c4.3-1.6,7.5-5.2,7.5-10.2V5.8L12,2.5zM9,12l2,2l4-4", fg, 1.95f)
            }
            Brand.FULLSCREEN -> {
                drawStrokePath(c, "M4,9V4h5M20,9V4h-5M4,15v5h5M20,15v5h-5", fg, 2.1f)
            }
            Brand.MENU_DOTS -> {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(fg); style = Paint.Style.FILL }
                c.drawCircle(12f, 5.5f, 1.9f, p)
                c.drawCircle(12f, 12f, 1.9f, p)
                c.drawCircle(12f, 18.5f, 1.9f, p)
            }
            Brand.BACK, Brand.ARROW_BACK -> drawStrokePath(c, "M15,5l-7,7l7,7", fg, 2.3f)
            Brand.FORWARD, Brand.ARROW_FWD -> drawStrokePath(c, "M9,5l7,7l-7,7", fg, 2.3f)
            Brand.SEARCH -> drawStrokePath(c, "M11,18a7,7,0,1,0,0-14a7,7,0,1,0,0,14zM16.2,16.2L20.5,20.5", fg, 2.1f)
            Brand.VIDEO_FILM -> drawStrokePath(c, "M3,6a2,2,0,0,1,2-2h10a2,2,0,0,1,2,2v12a2,2,0,0,1-2,2H5a2,2,0,0,1-2-2V6zM17,9.5l4-2.5v10l-4-2.5", fg, 2.0f)
            Brand.AUDIO_WAVE -> drawStrokePath(c, "M9,18V6l11-2v12M6.5,20.5a2.5,2.5,0,1,0,0-5a2.5,2.5,0,1,0,0,5zM17.5,18.5a2.5,2.5,0,1,0,0-5a2.5,2.5,0,1,0,0,5z", fg, 2.0f)
            Brand.MIRROR_GLOBE -> drawStrokePath(c, "M12,21a9,9,0,1,0,0-18a9,9,0,1,0,0,18zM3.5,12h17M12,3a14,14,0,0,1,0,18M12,3a14,14,0,0,0,0,18", fg, 1.85f)
            Brand.BATCH_LAYERS -> drawStrokePath(c, "M12,3L2.5,8L12,13l9.5-5L12,3zM2.5,12.5L12,17.5l9.5-5M2.5,17L12,22l9.5-5", fg, 1.95f)
            Brand.SUBTITLES_CC -> drawStrokePath(c, "M3,6a2,2,0,0,1,2-2h14a2,2,0,0,1,2,2v12a2,2,0,0,1-2,2H5a2,2,0,0,1-2-2V6zM10,10a2,2,0,1,0,0,4M16.5,10a2,2,0,1,0,0,4", fg, 2.0f)
            Brand.CHAPTERS -> drawStrokePath(c, "M8,6h12M8,12h12M8,18h12M4,6h0.5M4,12h0.5M4,18h0.5", fg, 2.2f)
            Brand.CHECK_VERIFIED -> drawStrokePath(c, "M5,12.5l4.5,4.5L19.5,7", fg, 2.4f)
            Brand.SPARKLE -> drawStrokePath(c, "M12,2.5l2.2,6.3l6.3,2.2l-6.3,2.2L12,19.5l-2.2-6.3L3.5,11l6.3-2.2L12,2.5z", fg, 1.9f)
            Brand.PHONE_CALL -> drawStrokePath(c, "M6.6,10.8a15.1,15.1,0,0,0,6.6,6.6l2.2-2.2a1,1,0,0,1,1-.25a11.4,11.4,0,0,0,3.6.6a1,1,0,0,1,1,1V20a1,1,0,0,1-1,1A17,17,0,0,1,3,4a1,1,0,0,1,1-1h3.5a1,1,0,0,1,1,1a11.4,11.4,0,0,0,.6,3.6a1,1,0,0,1-.25,1L6.6,10.8z", fg, 1.9f)
            Brand.CHAT_WHATSAPP -> drawStrokePath(c, "M12,3a9,9,0,0,0-7.8,13.5L3,21l4.7-1.2A9,9,0,1,0,12,3zM9.2,8.8c0.3,1.8,1.9,3.5,3.8,4.1l1.2-1l1.8,1.1c-0.3,1.1-1.3,1.8-2.5,1.6c-2.9-0.5-5.3-2.9-5.8-5.8C7.5,7.7,8.2,6.8,9.2,8.8z", fg, 1.9f)
            Brand.PLAY_RESUME -> {
                drawPathData(c, "M7,4.5v15L19.5,12L7,4.5z", fg)
            }
            Brand.PAUSE -> {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor(fg); style = Paint.Style.FILL }
                c.drawRoundRect(RectF(6f, 4.5f, 10.2f, 19.5f), 1.4f, 1.4f, p)
                c.drawRoundRect(RectF(13.8f, 4.5f, 18f, 19.5f), 1.4f, 1.4f, p)
            }
            Brand.CANCEL_STOP -> drawStrokePath(c, "M6.5,6.5l11,11M17.5,6.5l-11,11", fg, 2.3f)
            Brand.SHARE_SEND -> drawStrokePath(c, "M18,8a3,3,0,1,0-2.8-4A3,3,0,0,0,18,8zM6,15a3,3,0,1,0-2.8-4A3,3,0,0,0,6,15zM18,22a3,3,0,1,0-2.8-4A3,3,0,0,0,18,22zM8.6,13.5l6.8,4M15.4,6.5l-6.8,4", fg, 2.0f)
            Brand.LINK_CHAIN -> drawStrokePath(c, "M10,13a5,5,0,0,0,7.5.5l2-2a5,5,0,0,0-7.1-7.1l-1.2,1.2M14,11a5,5,0,0,0-7.5-.5l-2,2a5,5,0,0,0,7.1,7.1l1.2-1.2", fg, 2.0f)
            Brand.RETRY_CW -> drawStrokePath(c, "M21,4v6h-6M20.5,15a9,9,0,1,1-2.1-9.4L21,10", fg, 2.1f)
            Brand.TRASH_DELETE -> drawStrokePath(c, "M4,7h16M9,7V4.5A1.5,1.5,0,0,1,10.5,3h3A1.5,1.5,0,0,1,15,4.5V7M6.5,7l1,12.5A1.5,1.5,0,0,0,9,21h6a1.5,1.5,0,0,0,1.5-1.5L17.5,7M10,11v6M14,11v6", fg, 1.95f)
            Brand.EDIT_RENAME -> drawStrokePath(c, "M16.5,3.5a2.1,2.1,0,0,1,3,3L7,19l-4,1l1-4L16.5,3.5z", fg, 2.0f)
            Brand.UPLOAD_EXPORT -> drawStrokePath(c, "M12,15.5V4M7.5,8.5L12,4l4.5,4.5M4.5,19.5h15", fg, 2.2f)
            Brand.DOWNLOAD_IMPORT -> drawStrokePath(c, "M12,3.5v11.5M7.5,10.8L12,15.3l4.5-4.5M4.5,19.5h15", fg, 2.2f)
            Brand.INCOGNITO_MASK -> drawStrokePath(c, "M3,11h18M5,11l2-6h10l2,6M6.5,16.5a2.5,2.5,0,1,0,5,0a2.5,2.5,0,1,0-5,0zM12.5,16.5a2.5,2.5,0,1,0,5,0a2.5,2.5,0,1,0-5,0zM11.5,16.5h1", fg, 1.95f)
            Brand.BOLT_SPEED -> drawPathData(c, "M13,2L4.5,13.5H11L10,22L19.5,10.5H13L13,2z", fg)
            Brand.CLOCK_WAIT -> drawStrokePath(c, "M12,21a9,9,0,1,0,0-18a9,9,0,1,0,0,18zM12,7v5l3.5,2", fg, 2.0f)
            Brand.WIFI_SIGNAL -> drawStrokePath(c, "M2.5,9a15,15,0,0,1,19,0M6,12.8a10,10,0,0,1,12,0M9.5,16.5a5,5,0,0,1,5,0M12,20h0.05", fg, 2.1f)
            Brand.DOC_FILE -> drawStrokePath(c, "M6,3h8l4,4v13a1,1,0,0,1-1,1H6a1,1,0,0,1-1-1V4a1,1,0,0,1,1-1zM14,3v4h4M8,12h8M8,16h6", fg, 1.95f)
            Brand.ARCHIVE_BOX -> drawStrokePath(c, "M3,4h18v4H3V4zM5,8v11a1,1,0,0,0,1,1h12a1,1,0,0,0,1-1V8M10,12h4", fg, 1.95f)
            Brand.APK_PACKAGE -> drawStrokePath(c, "M12,2.5L3.5,7v10L12,21.5L20.5,17V7L12,2.5zM3.5,7L12,11.5L20.5,7M12,11.5v10", fg, 1.95f)
            Brand.IMAGE_PIC -> drawStrokePath(c, "M4,4h16a1,1,0,0,1,1,1v14a1,1,0,0,1-1,1H4a1,1,0,0,1-1-1V5a1,1,0,0,1,1-1zM8.5,10a1.5,1.5,0,1,0,0-3a1.5,1.5,0,1,0,0,3zM21,15l-5-5L5,20", fg, 1.95f)
            Brand.SIDEBAR_MENU -> drawStrokePath(c, "M4,6.5h16M4,12h12M4,17.5h16", fg, 2.2f)
            Brand.PLUS_NEW -> drawStrokePath(c, "M12,5v14M5,12h14", fg, 2.3f)
            Brand.TABS_STACK -> drawStrokePath(c, "M7,7h12a1.5,1.5,0,0,1,1.5,1.5v10A1.5,1.5,0,0,1,19,20H7a1.5,1.5,0,0,1-1.5-1.5v-10A1.5,1.5,0,0,1,7,7zM4,16.5V5.5A1.5,1.5,0,0,1,5.5,4h11", fg, 1.95f)
            Brand.VPN_SHIELD -> drawStrokePath(c, "M12,2.5L4.5,5.6v5.4c0,5,3.2,8.6,7.5,10.3c4.3-1.7,7.5-5.3,7.5-10.3V5.6L12,2.5zM9.5,11.5V10a2.5,2.5,0,0,1,5,0v1.5M8.5,11.5h7v4.5h-7v-4.5z", fg, 1.85f)
            Brand.MOBILE_PHONE -> drawStrokePath(c, "M7,3.5h10A1.5,1.5,0,0,1,18.5,5v14A1.5,1.5,0,0,1,17,20.5H7A1.5,1.5,0,0,1,5.5,19V5A1.5,1.5,0,0,1,7,3.5zM11,17.5h2", fg, 2.0f)
            Brand.READER_BOOK -> drawStrokePath(c, "M3,5.5A2,2,0,0,1,5,3.5h5.5A1.5,1.5,0,0,1,12,5v14.5a1.5,1.5,0,0,0-1.5-1.5H5a2,2,0,0,0-2,2V5.5zM21,5.5a2,2,0,0,0-2-2h-5.5A1.5,1.5,0,0,0,12,5v14.5a1.5,1.5,0,0,1,1.5-1.5H19a2,2,0,0,1,2,2V5.5z", fg, 1.9f)
            Brand.QR_SCAN -> drawStrokePath(c, "M4,4h6v6H4V4zM14,4h6v6h-6V4zM4,14h6v6H4v-6zM14,14h3v3h-3v-3zM17,17h3v3h-3v-3zM17,14h3M14,17v3", fg, 1.9f)
            Brand.SPLIT_VIEW -> drawStrokePath(c, "M4,5a1.5,1.5,0,0,1,1.5-1.5h13A1.5,1.5,0,0,1,20,5v14a1.5,1.5,0,0,1-1.5,1.5h-13A1.5,1.5,0,0,1,4,19V5zM12,3.5v17", fg, 1.95f)
            Brand.ARROW_UP -> drawStrokePath(c, "M12,19V5M6,11l6-6l6,6", fg, 2.2f)
            Brand.ARROW_DOWN -> drawStrokePath(c, "M12,5v14M6,13l6,6l6-6", fg, 2.2f)
            Brand.SCISSORS_TRIM -> drawStrokePath(c, "M6,9a3,3,0,1,0,0-6a3,3,0,1,0,0,6zM6,21a3,3,0,1,0,0-6a3,3,0,1,0,0,6zM20,4L8.1,15.9M14.5,14.5L20,20M8.1,8.1L12,12", fg, 1.95f)
            Brand.COMPRESS_SHRINK -> drawStrokePath(c, "M4,14h6v6M20,10h-6V4M14,10l7-7M3,21l7-7", fg, 2.1f)
            Brand.PIP_WINDOW -> drawStrokePath(c, "M3,5.5A1.5,1.5,0,0,1,4.5,4h15A1.5,1.5,0,0,1,21,5.5v13a1.5,1.5,0,0,1-1.5,1.5h-15A1.5,1.5,0,0,1,3,18.5v-13zM12,12h7v5.5h-7V12z", fg, 1.95f)
            Brand.HEADPHONES_BG -> drawStrokePath(c, "M4,14v-2a8,8,0,0,1,16,0v2M4,14a2,2,0,0,0,2,2h1.5v-4.5H6A2,2,0,0,0,4,13.5V14zM20,14a2,2,0,0,1-2,2h-1.5v-4.5H18a2,2,0,0,1,2,2V14z", fg, 1.95f)
            Brand.PIN_TACK -> drawStrokePath(c, "M9,4h6l-1,6l3,3v2H7v-2l3-3L9,4zM12,15v6", fg, 1.95f)
            Brand.CODE_SCRIPT -> drawStrokePath(c, "M8,8L3.5,12L8,16M16,8l4.5,4L16,16M13.5,5l-3,14", fg, 2.05f)
            Brand.FLAME_BURN -> drawStrokePath(c, "M12,3c2.5,3,5.5,5.6,5.5,9.8A5.5,5.5,0,0,1,6.5,12.8c0-2.3,1.2-4.3,2.7-5.8c0.2,1.6,1.1,2.5,2.1,2.7C11,7.3,11.3,5,12,3z", fg, 1.95f)
            Brand.FINGERPRINT_VAULT -> drawStrokePath(c, "M7.5,8.5a5,5,0,0,1,9,0M5.5,12a6.5,6.5,0,0,1,13,0v2.5M9,12.5a3,3,0,0,1,6,0v4.5M12,12.5v7.5M6.5,16.5v2.5", fg, 1.95f)
            Brand.DNS_CLOUD -> drawStrokePath(c, "M6.5,18.5h11a4,4,0,0,0,0.6-7.95A5.5,5.5,0,0,0,7.2,9.2A3.8,3.8,0,0,0,6.5,18.5zM9.5,14h5", fg, 1.95f)
            Brand.BACKUP_VAULT -> drawStrokePath(c, "M5,4h11l3,3v12a1,1,0,0,1-1,1H5a1,1,0,0,1-1-1V5a1,1,0,0,1,1-1zM8,4v5h7V4M8,19v-6h8v6", fg, 1.9f)
            Brand.RSS_WATCHLIST -> drawStrokePath(c, "M5,11a8,8,0,0,1,8,8M5,5a14,14,0,0,1,14,14M6,18.5a1,1,0,1,0,0-2a1,1,0,1,0,0,2z", fg, 2.15f)
        }
    }

    /**
     * Maps platform ID / URL / Engine name to its exact Brand vector icon!
     */
    fun brandForKey(keyOrUrl: String): Brand {
        val k = keyOrUrl.lowercase()
        return when {
            k.contains("youtube") || k.contains("youtu.be") -> Brand.YOUTUBE
            k.contains("github") -> Brand.GITHUB
            k.contains("threads") -> Brand.THREADS
            k.contains("instagram") -> Brand.INSTAGRAM
            k.contains("tiktok") -> Brand.TIKTOK
            k.contains("x.com") || k.contains("twitter") || k == "x" -> Brand.X_TWITTER
            k.contains("facebook") || k.contains("fb.") -> Brand.FACEBOOK
            k.contains("reddit") -> Brand.REDDIT
            k.contains("duckduckgo") -> Brand.DUCKDUCKGO
            k.contains("brave") -> Brand.BRAVE
            k.contains("bing") -> Brand.BING
            k.contains("vimeo") -> Brand.VIMEO
            k.contains("soundcloud") -> Brand.SOUNDCLOUD
            k.contains("archive.org") -> Brand.ARCHIVE
            k.contains("torrent") || k.contains("magnet") -> Brand.TORRENT_MAGNET
            k.contains("drive.google") || k == "drive" -> Brand.GOOGLE_DRIVE
            k.contains("google") -> Brand.GOOGLE
            else -> Brand.MIRROR_GLOBE
        }
    }

    /**
     * Creates a sleek icon+label chip view with crisp vector icon on the left (zero emojis!).
     */
    fun createIconChip(
        context: Context,
        brand: Brand,
        label: String,
        textHex: String = "#F2E8CE",
        bgHex: String = "#261A17",
        strokeHex: String = "#26E6C37A",
        iconSizeDp: Int = 15,
        badgeIcon: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        val d = context.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = px(999).toFloat()
                setColor(Color.parseColor(bgHex))
                setStroke(px(1).coerceAtLeast(1), Color.parseColor(strokeHex))
            }
            setPadding(px(11), px(6), px(12), px(6))
            addView(ImageView(context).apply {
                setImageDrawable(drawable(context, brand, iconSizeDp, if (badgeIcon) null else textHex, badgeIcon))
                layoutParams = LinearLayout.LayoutParams(px(iconSizeDp), px(iconSizeDp)).apply {
                    marginEnd = px(6)
                }
            })
            addView(TextView(context).apply {
                text = label
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(textHex))
            })
            setOnClickListener { onClick() }
        }
    }

    /**
     * Renders any Brand icon as a crisp base64 PNG data URI (`data:image/png;base64,...`)
     * for 100% WebView/Chromium immunity — zero SVG fill/stroke inheritance or dark-mode overrides!
     */
    fun inlineBrandDataImg(context: Context, brand: Brand, sizePx: Int = 20, tintHex: String? = null): String {
        val renderPx = (sizePx * 3).coerceIn(48, 128)
        val bmp = Bitmap.createBitmap(renderPx, renderPx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.save()
        val scale = renderPx / 24f
        c.scale(scale, scale)
        val effectiveTint = tintHex ?: when (brand) {
            Brand.ARCHIVE -> "#F3D393"
            Brand.TORRENT_MAGNET -> "#F3E0B3"
            Brand.BOOKMARK, Brand.STAR_FILLED, Brand.STAR_OUTLINE -> "#F3D393"
            Brand.HISTORY -> "#BB253B"
            Brand.ACCOUNT_SHIELD, Brand.LOCK_KEY -> "#E01634"
            Brand.VPN_SHIELD -> "#EBCD86"
            Brand.MIRROR_GLOBE -> "#BB253B"
            else -> null
        }
        drawVector24(c, brand, if (brand == Brand.GOOGLE) null else effectiveTint, false)
        c.restore()
        val bos = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        val b64 = android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
        return """<img src="data:image/png;base64,$b64" width="$sizePx" height="$sizePx" alt="" style="display:inline-block;vertical-align:middle;flex-shrink:0;object-fit:contain">"""
    }

    fun inlineBrandSvg(brand: Brand, sizePx: Int = 20): String {
        val key = when (brand) {
            Brand.YOUTUBE -> "youtube"
            Brand.GITHUB -> "github"
            Brand.GOOGLE -> "google"
            Brand.INSTAGRAM -> "instagram"
            Brand.TIKTOK -> "tiktok"
            Brand.X_TWITTER -> "x"
            Brand.FACEBOOK -> "facebook"
            Brand.REDDIT -> "reddit"
            Brand.VIMEO -> "vimeo"
            Brand.SOUNDCLOUD -> "soundcloud"
            Brand.ARCHIVE -> "archive"
            Brand.TORRENT_MAGNET -> "magnet"
            Brand.DUCKDUCKGO -> "duckduckgo"
            Brand.BRAVE -> "brave"
            Brand.BING -> "bing"
            Brand.BOOKMARK, Brand.STAR_FILLED, Brand.STAR_OUTLINE -> "bookmark"
            Brand.HISTORY -> "history"
            Brand.ACCOUNT_SHIELD, Brand.LOCK_KEY -> "account"
            else -> "globe"
        }
        return inlineBrandSvg(key)
            .replace(Regex("""width="\d+""""), """width="$sizePx"""")
            .replace(Regex("""height="\d+""""), """height="$sizePx"""")
    }

    /**
     * Inline crisp SVG markup for the Browser HTML Start Page (real brand SVGs — zero emojis,
     * explicit inline style="fill:none;stroke:..." on EVERY stroke element so Chromium/WebView
     * algorithmic darkening or UA stylesheet rules can NEVER turn stroke icons into solid squares!).
     */
    fun inlineBrandSvg(name: String): String = when (name.lowercase()) {
        "youtube" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="22" height="22" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:#FF2030;stroke:none" fill="#FF2030" d="M23.4 6.2a2.8 2.8 0 0 0-2-2C19.5 3.6 12 3.6 12 3.6s-7.5 0-9.4.6a2.8 2.8 0 0 0-2 2C.1 8.1.1 12 .1 12s0 3.9.5 5.8a2.8 2.8 0 0 0 2 2c1.9.6 9.4.6 9.4.6s7.5 0 9.4-.6a2.8 2.8 0 0 0 2-2c.5-1.9.5-5.8.5-5.8s0-3.9-.5-5.8z"/><path style="fill:#FFFFFF;stroke:none" fill="#FFFFFF" d="M9.6 15.6V8.4L15.8 12z"/></svg>"""
        "github" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="22" height="22" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:#F6E9CA;stroke:none" fill="#F6E9CA" d="M12 .5A11.5 11.5 0 0 0 .5 12c0 5.09 3.29 9.4 7.86 10.92.58.1.79-.25.79-.56v-2.1c-3.2.7-3.88-1.36-3.88-1.36-.52-1.33-1.28-1.68-1.28-1.68-1.05-.71.08-.7.08-.7 1.16.08 1.77 1.19 1.77 1.19 1.03 1.76 2.7 1.25 3.36.96.1-.75.4-1.25.73-1.54-2.55-.29-5.24-1.28-5.24-5.69 0-1.26.45-2.28 1.18-3.09-.12-.29-.5-1.46.12-3.05 0 0 .97-.31 3.17 1.18a11 11 0 0 1 5.76 0c2.2-1.49 3.16-1.18 3.16-1.18.63 1.59.24 2.76.12 3.05.74.81 1.18 1.83 1.18 3.09 0 4.42-2.69 5.39-5.26 5.68.41.36.78 1.06.78 2.14v3.17c0 .31.21.67.8.56A11.5 11.5 0 0 0 23.5 12 11.5 11.5 0 0 0 12 .5z"/></svg>"""
        "google" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="18" height="18" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:#E3B853;stroke:none" fill="#E3B853" d="M21.8 11.2H12v3.1h5.6c-.3 1.5-1.1 2.7-2.3 3.5l3.6 2.8c2.1-2 3.3-5 3.3-8.6 0-.4-.1-.6-.4-.8z"/><path style="fill:#A88534;stroke:none" fill="#A88534" d="M12 22.2c3 0 5.4-1 7.3-2.6l-3.7-2.8c-1 .6-2.2 1-3.6 1-2.8 0-5.2-1.9-6.1-4.5H2.2V16C4 19.8 7.7 22.2 12 22.2z"/><path style="fill:#FBBC05;stroke:none" fill="#FBBC05" d="M5.9 13.3a6.7 6.7 0 0 1 0-4.2V6.2H2.2a11 11 0 0 0 0 10l3.7-2.9z"/><path style="fill:#EA4335;stroke:none" fill="#EA4335" d="M12 4.6c1.6 0 3 .5 4.2 1.6l3.1-3.1C17.4 1.3 15 .2 12 .2 7.7.2 4 2.6 2.2 6.2l3.7 2.9c.9-2.6 3.3-4.5 6.1-4.5z"/></svg>"""
        "instagram" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="22" height="22" style="display:inline-block;vertical-align:middle;flex-shrink:0"><rect x="2" y="2" width="20" height="20" rx="5.5" style="fill:#A6182D;stroke:none" fill="#A6182D"/><rect x="5.3" y="5.3" width="13.4" height="13.4" rx="3.7" style="fill:none;stroke:#FFFFFF;stroke-width:1.9" fill="none" stroke="#FFFFFF" stroke-width="1.9"/><circle cx="12" cy="12" r="3.2" style="fill:none;stroke:#FFFFFF;stroke-width:1.9" fill="none" stroke="#FFFFFF" stroke-width="1.9"/><circle cx="16.1" cy="7.9" r="1.15" style="fill:#FFFFFF;stroke:none" fill="#FFFFFF"/></svg>"""
        "tiktok" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="22" height="22" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:#B80923;stroke:none" fill="#B80923" d="M16.4 3h-2.8v11.5a2.5 2.5 0 1 1-1.7-2.4V9.3a5.3 5.3 0 1 0 4.5 5.2V8.7c1.1.8 2.4 1.3 3.9 1.3V7.2A4.2 4.2 0 0 1 16.4 3z"/><path style="fill:#FE2C55;stroke:none" fill="#FE2C55" d="M17.1 3.6h-2.8v11.5a2.5 2.5 0 1 1-1.7-2.4V9.9a5.3 5.3 0 1 0 4.5 5.2V9.3c1.1.8 2.4 1.3 3.9 1.3V7.8a4.2 4.2 0 0 1-3.9-4.2z"/></svg>"""
        "x" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="21" height="21" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:#F6E9CA;stroke:none" fill="#F6E9CA" d="M18.2 2.2h3.3l-7.2 8.3 8.5 11.2h-6.6l-5.2-6.8-6 6.8H1.7l7.7-8.8L1.3 2.2h6.8l4.7 6.2 5.4-6.2zm-1.1 17.5h1.8L7.1 4.1H5.1l12 15.6z"/></svg>"""
        "facebook" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="22" height="22" style="display:inline-block;vertical-align:middle;flex-shrink:0"><circle cx="12" cy="12" r="10.5" style="fill:#DDA82D;stroke:none" fill="#DDA82D"/><path style="fill:#FFFFFF;stroke:none" fill="#FFFFFF" d="M13.8 13.5h2.3l.7-3.5h-3V8.2c0-1 .4-1.7 1.8-1.7h1.3V3.4c-.6-.1-1.5-.2-2.5-.2-2.5 0-4.1 1.5-4.1 4.3V10H7.7v3.5h2.6v8.8h3.5v-8.8z"/></svg>"""
        "reddit" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="22" height="22" style="display:inline-block;vertical-align:middle;flex-shrink:0"><circle cx="12" cy="12" r="10.5" style="fill:#B2051F;stroke:none" fill="#B2051F"/><path style="fill:#FFFFFF;stroke:none" fill="#FFFFFF" d="M17.8 13.3c0 .2.1.4.1.7 0 2.2-2.6 4-5.9 4s-5.9-1.8-5.9-4c0-.3 0-.5.1-.7-.5-.3-.8-.8-.8-1.5 0-.9.7-1.6 1.6-1.6.5 0 .9.2 1.2.5 1-.7 2.4-1.1 3.8-1.2l.8-3.6c.1-.3.3-.5.6-.4l2.6.6c.3-.4.8-.6 1.3-.6.9 0 1.7.7 1.7 1.6s-.8 1.7-1.7 1.7c-.9 0-1.6-.7-1.7-1.5L13.5 6.8l-.6 2.9c1.5.1 2.8.5 3.8 1.2.3-.3.7-.5 1.2-.5.9 0 1.6.7 1.6 1.6 0 .7-.3 1.2-.8 1.5z"/></svg>"""
        "vimeo" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="22" height="22" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:#A91027;stroke:none" fill="#A91027" d="M22 7.4c-.1 2.1-1.6 5-4.5 8.7-3 3.8-5.5 5.7-7.6 5.7-1.3 0-2.4-1.2-3.3-3.6l-1.8-6.6C4.1 9.2 3.4 8 2.6 8c-.2 0-.8.4-1.8 1.1L0 7.9c1.1-1 2.2-2 3.3-3 1.5-1.3 2.6-2 3.4-2.1 1.8-.2 2.9 1.1 3.3 3.7.5 2.9.8 4.7 1 5.4.5 2.4 1.1 3.6 1.8 3.6.5 0 1.3-.8 2.3-2.4 1-1.6 1.5-2.8 1.6-3.6.1-1.4-.4-2.1-1.6-2.1-.6 0-1.2.1-1.8.4 1.2-3.8 3.5-5.6 6.5-5.5 1.6.1 2.3 1.8 2.2 5.1z"/></svg>"""
        "soundcloud" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="22" height="22" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:#DBA424;stroke:none" fill="#DBA424" d="M17.5 10.5c-.4 0-.8.1-1.2.2C15.8 8 13.4 6 10.5 6c-.8 0-1.5.2-2.2.5V18h9.2a4.5 4.5 0 0 0 0-9zM5.5 8.5H7V18H5.5zm-3 2.5H4v7H2.5z"/></svg>"""
        "archive" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="22" height="22" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:none;stroke:#F3D393;stroke-width:1.9;stroke-linecap:round;stroke-linejoin:round" fill="none" stroke="#F3D393" stroke-width="1.9" d="M3 9h18M4 20h16M6 9v8M10 9v8M14 9v8M18 9v8M12 3L2.5 7.5h19z"/></svg>"""
        "magnet" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="22" height="22" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:none;stroke:#F3E0B3;stroke-width:2.2;stroke-linecap:round;stroke-linejoin:round" fill="none" stroke="#F3E0B3" stroke-width="2.2" d="M6 4v7a6 6 0 0 0 12 0V4M6 8h3M15 8h3"/></svg>"""
        "duckduckgo" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="16" height="16" style="display:inline-block;vertical-align:middle;flex-shrink:0"><circle cx="12" cy="12" r="10" style="fill:#A41A2F;stroke:none" fill="#A41A2F"/><path style="fill:#FFFFFF;stroke:none" fill="#FFFFFF" d="M15.4 10.8c-1 .3-2.4.4-3 .4v2.5c.7 1.4 1.2 3 1.2 4.3H9.9c-.2-2-1-5.5-1-8 0-2.4 1.3-4 3.3-4 1.7 0 3 1 3.2 2.7 1.1.1 2.2.5 2.2 1.1 0 .5-1 .8-2.2 1z"/></svg>"""
        "brave" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="16" height="16" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:#FB542B;stroke:none" fill="#FB542B" d="M19.4 4.2 16.5 2h-9L4.6 4.2 3 8.5l2.2 6.8L12 22l6.8-6.7L21 8.5z"/></svg>"""
        "bing" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="16" height="16" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:#E2B64E;stroke:none" fill="#E2B64E" d="M5 3v14.8L9.6 21l9.4-5.4v-4.2l-6.4-2.3 1.3 3.3 3.1 1.2-7.4 4.2V4.6z"/></svg>"""
        "bookmark" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="16" height="16" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:#F3D393;stroke:none" fill="#F3D393" d="M12 2.5l2.9 5.9 6.5.9-4.7 4.6 1.1 6.5L12 17.3l-5.8 3.1 1.1-6.5L2.6 9.3l6.5-.9z"/></svg>"""
        "history" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="16" height="16" style="display:inline-block;vertical-align:middle;flex-shrink:0"><path style="fill:none;stroke:#BB253B;stroke-width:2.1;stroke-linecap:round;stroke-linejoin:round" fill="none" stroke="#BB253B" stroke-width="2.1" d="M3 12a9 9 0 1 0 3-6.7L3 8M3 3.5V8h4.5M12 7v5l3.5 2"/></svg>"""
        "account" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="16" height="16" style="display:inline-block;vertical-align:middle;flex-shrink:0"><circle cx="12" cy="8" r="3.8" style="fill:none;stroke:#E01634;stroke-width:2.1" fill="none" stroke="#E01634" stroke-width="2.1"/><path style="fill:none;stroke:#E01634;stroke-width:2.1;stroke-linecap:round" fill="none" stroke="#E01634" stroke-width="2.1" d="M4.5 20.5a7.5 7.5 0 0 1 15 0"/></svg>"""
        "fosshub" -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="22" height="22" style="display:inline-block;vertical-align:middle;flex-shrink:0"><rect x="2" y="2" width="20" height="20" rx="5.5" style="fill:#DDA82C;stroke:none" fill="#DDA82C"/><path style="fill:#FFFFFF;stroke:none" fill="#FFFFFF" d="M8 6.5h8.5v2.4h-5.8v2.4h4.8v2.3h-4.8v4H8V6.5z"/></svg>"""
        else -> """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" width="20" height="20" style="display:inline-block;vertical-align:middle;flex-shrink:0"><circle cx="12" cy="12" r="9" style="fill:none;stroke:#BB253B;stroke-width:1.9" fill="none" stroke="#BB253B" stroke-width="1.9"/><path style="fill:none;stroke:#BB253B;stroke-width:1.9" fill="none" stroke="#BB253B" stroke-width="1.9" d="M3.5 12h17M12 3a13.5 13.5 0 0 1 0 18M12 3a13.5 13.5 0 0 0 0 18"/></svg>"""
    }
}
