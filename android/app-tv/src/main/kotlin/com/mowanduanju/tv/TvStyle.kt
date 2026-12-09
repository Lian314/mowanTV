// SPDX-License-Identifier: GPL-3.0-only
package com.mowanduanju.tv

// 魔丸短剧 TV 水墨书法视觉设计系统：玄墨鎏金（深色）/ 宣纸山水（浅色）等六套东方墨韵色板、古卷裱框卡片、朱砂印章焦点态与书卷宋体排版。

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.view.ViewOutlineProvider

/** Oriental Ink-Wash & Calligraphy visual system with Obsidian-Gold Dark Mode, Xuan-paper Light Mode, cinnabar seals, and serif typography. */
object TvStyle {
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

    var current: Palette = themes.first()
        private set

    fun load(context: Context) {
        val id = context.getSharedPreferences("appearance", Context.MODE_PRIVATE).getString("theme", "obsidian")
        current = themes.firstOrNull { it.id == id } ?: themes.first()
    }

    fun select(context: Context, palette: Palette) {
        current = palette
        context.getSharedPreferences("appearance", Context.MODE_PRIVATE).edit()
            .putString("theme", palette.id)
            .putString(if (palette.isLight) "last_light_theme" else "last_dark_theme", palette.id)
            .apply()
    }

    /** One-click toggle between Dark Ink-Wash Mode (玄墨鎏金 or last chosen dark) and Light Xuan-Paper Mode (宣纸山水 or last chosen light). */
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
                setStroke(maxOf(1, (1.3f * d).toInt()), border)
            }
        }

    /** Classical Xuan-paper / obsidian ink-silk scroll card: antique-gold hairline at rest, cinnabar-gold seal frame on focus. */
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

    /** Carved cinnabar seal pill for focused navigation items & filter chips; delicate ink wash when selected. */
    fun glassPill(context: Context, focused: Boolean, selected: Boolean = false): Drawable {
        val d = context.resources.displayMetrics.density
        val r = 8 * d
        if (focused) {
            val deepSeal = blend(accent, Color.BLACK, 0.18f)
            return GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(accent, deepSeal),
            ).apply {
                cornerRadius = r
                setStroke(
                    maxOf(1, (1.6f * d).toInt()),
                    if (isLight) Color.argb(215, 245, 224, 182) else Color.argb(235, 244, 224, 178),
                )
            }
        }
        if (selected) {
            return GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(withAlpha(accent, if (isLight) 26 else 56), withAlpha(accentSecondary, if (isLight) 22 else 44)),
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

    /** Translucent Xuan-paper / obsidian ink-silk scroll dock container in the top navigation bar. */
    fun dockShell(context: Context): Drawable {
        val d = context.resources.displayMetrics.density
        val start = if (isLight) Color.argb(218, 251, 246, 236) else Color.argb(202, 16, 19, 27)
        val end = if (isLight) Color.argb(205, 244, 236, 220) else Color.argb(210, 10, 12, 18)
        val stroke = if (isLight) Color.argb(95, 168, 125, 56) else Color.argb(96, 224, 186, 110)
        return GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(start, end)).apply {
            cornerRadius = 12 * d
            setStroke(maxOf(1, (1.2f * d).toInt()), stroke)
        }
    }

    /** Carved cinnabar seal primary CTA button (Hero Watch / Detail Watch Now). */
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

    /** Cinnabar-to-gold vertical brush seal bar for section shelf headers. */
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

    /** Smooth lightweight focus micro-elevation & scale suitable for TV hardware. */
    fun focusAnimate(view: View, focused: Boolean, scale: Float = 1.042f) {
        val target = if (focused) scale else 1f
        val d = view.resources.displayMetrics.density
        view.elevation = if (focused) 8f * d else 0f
        if (view.isAttachedToWindow) {
            view.animate().cancel()
            view.animate().scaleX(target).scaleY(target).setDuration(130).start()
        } else {
            view.scaleX = target
            view.scaleY = target
        }
    }
}
