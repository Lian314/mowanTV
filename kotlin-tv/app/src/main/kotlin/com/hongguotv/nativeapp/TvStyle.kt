// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 魔丸短剧（手机版）水墨书法视觉设计系统：默认跟随系统深浅色（玄墨鎏金/宣纸山水），全机型响应式栅格与安全区适配工具。

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.view.ViewOutlineProvider

/** Oriental Ink-Wash & Calligraphy mobile visual system with automatic system night-mode following and multi-device breakpoints. */
object TvStyle {
    const val SYSTEM_THEME_ID = "system"

    data class Palette(
        val id: String,
        val label: String,
        val background: Int,
        val surface: Int,
        val raised: Int,
        val accent: Int,
        val text: Int,
        val muted: Int,
        val outline: Int,
        val accentSecondary: Int = accent,
        val onAccent: Int = Color.parseColor("#FFFBF2"),
        val isLight: Boolean = false,
        val backdropRes: Int = R.drawable.bg_ink_obsidian,
        val heroRes: Int = R.drawable.hero_ink_obsidian,
    )

    private fun palette(
        id: String,
        label: String,
        bg: String,
        surface: String,
        raised: String,
        accent: String,
        text: String,
        muted: String,
        outline: String,
        accentSecondary: String,
        onAccent: String,
        isLight: Boolean,
        backdropRes: Int,
        heroRes: Int,
    ) = Palette(
        id = id,
        label = label,
        background = Color.parseColor(bg),
        surface = Color.parseColor(surface),
        raised = Color.parseColor(raised),
        accent = Color.parseColor(accent),
        text = Color.parseColor(text),
        muted = Color.parseColor(muted),
        outline = Color.parseColor(outline),
        accentSecondary = Color.parseColor(accentSecondary),
        onAccent = Color.parseColor(onAccent),
        isLight = isLight,
        backdropRes = backdropRes,
        heroRes = heroRes,
    )

    val themes = listOf(
        palette(
            "obsidian", "玄墨鎏金（深色）",
            "#07080C", "#CC11141B", "#F21B202B",
            "#D64234", "#F5F0E6", "#A49D90", "#66E0BA6E",
            "#E0BA6E", "#FFFBF2", false,
            R.drawable.bg_ink_obsidian, R.drawable.hero_ink_obsidian,
        ),
        palette(
            "xuan", "宣纸山水（浅色）",
            "#EFE7D8", "#E3FAF5EA", "#FAFFFDF6",
            "#B82E26", "#1B1916", "#635B4E", "#5CA87D38",
            "#A87D38", "#FFFBF2", true,
            R.drawable.bg_cinema_warm, R.drawable.hero_ink_light,
        ),
        palette(
            "dark", "徽墨夜山（深色）",
            "#0E1116", "#CE171C24", "#F0242C37",
            "#C83E2F", "#F4EFE4", "#9FA5AE", "#5CD4AF6A",
            "#D4AF6A", "#FFFBF2", false,
            R.drawable.bg_cinema_dark, R.drawable.hero_stage_bg,
        ),
        palette(
            "ocean", "青绿千里（深色）",
            "#09151A", "#CE10232B", "#F0193440",
            "#3AB5A5", "#EFF7F5", "#95B5B2", "#5C3AB5A5",
            "#D4A556", "#081418", false,
            R.drawable.bg_cinema_ocean, R.drawable.hero_stage_bg,
        ),
        palette(
            "forest", "墨竹松烟（深色）",
            "#0A1410", "#CE13241D", "#F01D362C",
            "#68BE94", "#EFF6F1", "#97B2A3", "#5C68BE94",
            "#D68356", "#091410", false,
            R.drawable.bg_cinema_forest, R.drawable.hero_stage_bg,
        ),
        palette(
            "light", "月白素笺（浅色）",
            "#F3F4F0", "#E4FCFCF9", "#FAFFFFFF",
            "#A82A23", "#1A1D20", "#5F6872", "#525A6672",
            "#5A6672", "#FFFBF2", true,
            R.drawable.bg_cinema_light, R.drawable.hero_ink_light,
        ),
    )

    val serif: Typeface = Typeface.SERIF
    val serifBold: Typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)

    var followingSystem: Boolean = true
        private set

    var current: Palette = themes.first()
        private set

    fun isSystemDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun resolveSystemPalette(context: Context): Palette {
        val prefs = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
        return if (isSystemDark(context)) {
            val id = prefs.getString("last_dark_theme", "obsidian")
            themes.firstOrNull { it.id == id && !it.isLight } ?: themes.first { !it.isLight }
        } else {
            val id = prefs.getString("last_light_theme", "xuan")
            themes.firstOrNull { it.id == id && it.isLight } ?: themes.first { it.isLight }
        }
    }

    fun load(context: Context) {
        val prefs = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
        val id = prefs.getString("theme", SYSTEM_THEME_ID)
        if (id == SYSTEM_THEME_ID || id.isNullOrBlank()) {
            followingSystem = true
            current = resolveSystemPalette(context)
        } else {
            val matched = themes.firstOrNull { it.id == id }
            if (matched != null) {
                followingSystem = false
                current = matched
            } else {
                followingSystem = true
                current = resolveSystemPalette(context)
            }
        }
    }

    fun selectSystem(context: Context): Palette {
        followingSystem = true
        current = resolveSystemPalette(context)
        context.getSharedPreferences("appearance", Context.MODE_PRIVATE).edit()
            .putString("theme", SYSTEM_THEME_ID)
            .apply()
        return current
    }

    fun select(context: Context, palette: Palette) {
        followingSystem = false
        current = palette
        context.getSharedPreferences("appearance", Context.MODE_PRIVATE).edit()
            .putString("theme", palette.id)
            .putString(if (palette.isLight) "last_light_theme" else "last_dark_theme", palette.id)
            .apply()
    }

    /** One-click toggle between Dark Ink-Wash Mode and Light Xuan-Paper Mode. */
    fun toggleDarkMode(context: Context): Palette {
        val prefs = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
        val target = if (current.isLight) {
            val id = prefs.getString("last_dark_theme", "obsidian")
            themes.firstOrNull { it.id == id && !it.isLight } ?: themes.first { !it.isLight }
        } else {
            val id = prefs.getString("last_light_theme", "xuan")
            themes.firstOrNull { it.id == id && it.isLight } ?: themes.first { it.isLight }
        }
        select(context, target)
        return target
    }

    fun currentThemeSummary(): String =
        if (followingSystem) "跟随系统（${current.label.substringBefore('（')}）" else current.label

    // ---- Responsive multi-device screen helpers (small phones -> tall 21:9 -> foldables -> tablets) ----
    fun widthDp(context: Context): Float =
        context.resources.displayMetrics.widthPixels / context.resources.displayMetrics.density

    fun heightDp(context: Context): Float =
        context.resources.displayMetrics.heightPixels / context.resources.displayMetrics.density

    fun isPortrait(context: Context): Boolean = when (context.resources.configuration.orientation) {
        Configuration.ORIENTATION_PORTRAIT -> true
        Configuration.ORIENTATION_LANDSCAPE -> false
        else -> context.resources.configuration.screenHeightDp >= context.resources.configuration.screenWidthDp
    }

    fun isLandscape(context: Context): Boolean = !isPortrait(context)

    fun isLargeScreen(context: Context): Boolean =
        context.resources.configuration.smallestScreenWidthDp >= 600

    fun isPhoneLayout(context: Context): Boolean = minOf(widthDp(context), heightDp(context)) < 600f

    fun isNarrowWidth(context: Context): Boolean = widthDp(context) < 600f

    fun gridColumns(context: Context): Int {
        val w = widthDp(context)
        return when {
            w < 330f -> 2
            w < 580f -> 3
            w < 760f -> 4
            w < 960f -> 5
            else -> 6
        }
    }

    fun searchColumns(context: Context): Int = if (widthDp(context) < 620f) 1 else 2

    fun episodeColumns(context: Context): Int {
        val w = widthDp(context)
        return when {
            w < 340f -> 4
            w < 580f -> 5
            w < 840f -> 8
            else -> 10
        }
    }

    fun shelfCardWidthPx(context: Context): Int {
        val dm = context.resources.displayMetrics
        val d = dm.density
        val wDp = dm.widthPixels / d
        val targetDp = when {
            wDp < 350f -> ((wDp - 36f) / 2.35f).coerceIn(104f, 128f)
            wDp < 580f -> ((wDp - 42f) / 2.75f).coerceIn(112f, 140f)
            wDp < 840f -> ((wDp - 64f) / 4.6f).coerceIn(120f, 148f)
            else -> ((wDp - 90f) / 6f).coerceIn(124f, 158f)
        }
        return (targetDp * d).toInt()
    }

    val background get() = current.background
    val surface get() = current.surface
    val raised get() = current.raised
    val accent get() = current.accent
    val accentSecondary get() = current.accentSecondary
    val onAccent get() = current.onAccent
    val text get() = current.text
    val muted get() = current.muted
    val outline get() = current.outline
    val isLight get() = current.isLight
    const val POSTER_ASPECT = .7f

    internal fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    internal fun blend(base: Int, tint: Int, ratio: Float): Int {
        val r = ratio.coerceIn(0f, 1f)
        val inv = 1f - r
        return Color.argb(
            (Color.alpha(base) * inv + Color.alpha(tint) * r).toInt().coerceIn(0, 255),
            (Color.red(base) * inv + Color.red(tint) * r).toInt().coerceIn(0, 255),
            (Color.green(base) * inv + Color.green(tint) * r).toInt().coerceIn(0, 255),
            (Color.blue(base) * inv + Color.blue(tint) * r).toInt().coerceIn(0, 255),
        )
    }

    fun shape(context: Context, color: Int, border: Int = Color.TRANSPARENT, radius: Int = 10) =
        GradientDrawable().apply {
            setColor(color)
            val d = context.resources.displayMetrics.density
            cornerRadius = radius * d
            if (border != Color.TRANSPARENT) {
                setStroke(maxOf(1, (1.2f * d).toInt()), border)
            }
        }

    /** Classical Xuan-paper / obsidian ink-silk scroll card. */
    fun card(context: Context, focused: Boolean, selected: Boolean = false): Drawable {
        val d = context.resources.displayMetrics.density
        val r = 10 * d
        if (!focused) {
            val hairline = if (selected) withAlpha(accent, 215)
                else if (isLight) Color.argb(72, 168, 125, 56) else Color.argb(60, 224, 186, 110)
            val fillStart = if (selected) blend(raised, accent, 0.12f) else surface
            val fillEnd = if (selected) blend(surface, accentSecondary, 0.14f)
                else withAlpha(surface, (Color.alpha(surface) * 0.94f).toInt())
            return GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(fillStart, fillEnd)).apply {
                cornerRadius = r
                setStroke(maxOf(1, ((if (selected) 1.5f else 1f) * d).toInt()), hairline)
            }
        }
        val halo = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(withAlpha(accent, if (isLight) 76 else 102), withAlpha(accentSecondary, if (isLight) 66 else 96)),
        ).apply {
            cornerRadius = r + 2 * d
        }
        val inner = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                blend(raised, accent, if (isLight) 0.06f else 0.16f),
                blend(raised, accentSecondary, if (isLight) 0.08f else 0.14f),
            ),
        ).apply {
            cornerRadius = r
            setStroke(maxOf(2, (2.2f * d).toInt()), if (isLight) accent else accentSecondary)
        }
        val inset = maxOf(2, (2.4f * d).toInt())
        return LayerDrawable(arrayOf(halo, inner)).apply {
            setLayerInset(1, inset, inset, inset, inset)
        }
    }

    /** Carved cinnabar seal pill for focused/selected navigation items & filter chips. */
    fun glassPill(context: Context, focused: Boolean, selected: Boolean = false): Drawable {
        val d = context.resources.displayMetrics.density
        val r = 9 * d
        if (focused) {
            val deepSeal = blend(accent, Color.BLACK, 0.18f)
            return GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(accent, deepSeal),
            ).apply {
                cornerRadius = r
                setStroke(
                    maxOf(1, (1.5f * d).toInt()),
                    if (isLight) Color.argb(215, 245, 224, 182) else Color.argb(235, 244, 224, 178),
                )
            }
        }
        if (selected) {
            return GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(withAlpha(accent, if (isLight) 28 else 58), withAlpha(accentSecondary, if (isLight) 22 else 44)),
            ).apply {
                cornerRadius = r
                setStroke(maxOf(1, (1.2f * d).toInt()), withAlpha(if (isLight) accent else accentSecondary, 185))
            }
        }
        return GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = r
        }
    }

    /** Translucent Xuan-paper / obsidian ink-silk bar surface. */
    fun dockShell(context: Context): Drawable {
        val d = context.resources.displayMetrics.density
        val start = if (isLight) Color.argb(232, 251, 246, 236) else Color.argb(226, 15, 18, 25)
        val end = if (isLight) Color.argb(224, 244, 236, 220) else Color.argb(232, 10, 12, 18)
        val stroke = if (isLight) Color.argb(95, 168, 125, 56) else Color.argb(88, 224, 186, 110)
        return GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(start, end)).apply {
            cornerRadius = 12 * d
            setStroke(maxOf(1, (1.1f * d).toInt()), stroke)
        }
    }

    /** Full-width translucent bottom tab bar with crisp antique-gold top rule. */
    fun bottomBar(context: Context): Drawable {
        val d = context.resources.displayMetrics.density
        val topLine = GradientDrawable().apply {
            setColor(if (isLight) Color.argb(115, 168, 125, 56) else Color.argb(110, 224, 186, 110))
        }
        val fill = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            if (isLight) intArrayOf(Color.argb(242, 250, 244, 233), Color.argb(252, 242, 234, 219))
            else intArrayOf(Color.argb(242, 16, 19, 27), Color.argb(252, 9, 11, 16)),
        )
        return LayerDrawable(arrayOf(topLine, fill)).apply {
            setLayerInset(1, 0, maxOf(1, (1f * d).toInt()), 0, 0)
        }
    }

    /** Carved cinnabar seal primary CTA button. */
    fun primaryButton(context: Context, focused: Boolean): Drawable {
        val d = context.resources.displayMetrics.density
        val r = 9 * d
        val deepSeal = blend(accent, Color.BLACK, 0.20f)
        if (!focused) {
            return GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(accent, deepSeal),
            ).apply {
                cornerRadius = r
                setStroke(maxOf(1, (1.2f * d).toInt()), withAlpha(accentSecondary, 195))
            }
        }
        val halo = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(withAlpha(accent, 110), withAlpha(accentSecondary, 125)),
        ).apply { cornerRadius = r + 3 * d }
        val inner = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(blend(accent, Color.WHITE, 0.12f), accent),
        ).apply {
            cornerRadius = r
            setStroke(maxOf(2, (2f * d).toInt()), Color.parseColor("#F5E2B8"))
        }
        val inset = maxOf(2, (2.6f * d).toInt())
        return LayerDrawable(arrayOf(halo, inner)).apply {
            setLayerInset(1, inset, inset, inset, inset)
        }
    }

    /** Cinnabar-to-gold vertical brush seal bar for section headers. */
    fun accentBar(context: Context): Drawable {
        val d = context.resources.displayMetrics.density
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(accent, accentSecondary),
        ).apply {
            cornerRadius = 2 * d
        }
    }

    /** Clips an ImageView or container to crisp scroll-rounded corners (API 21+). */
    fun roundClip(view: View, radiusDp: Float = 8f) {
        val radiusPx = radiusDp * view.resources.displayMetrics.density
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(target: View, outline: Outline) {
                outline.setRoundRect(0, 0, target.width, target.height, radiusPx)
            }
        }
        view.clipToOutline = true
    }

    /** Smooth lightweight focus micro-elevation & scale. */
    fun focusAnimate(view: View, focused: Boolean, scale: Float = 1.035f) {
        val target = if (focused) scale else 1f
        val d = view.resources.displayMetrics.density
        view.elevation = if (focused) 6f * d else 0f
        if (view.isAttachedToWindow) {
            view.animate().cancel()
            view.animate().scaleX(target).scaleY(target).setDuration(120).start()
        } else {
            view.scaleX = target
            view.scaleY = target
        }
    }
}
