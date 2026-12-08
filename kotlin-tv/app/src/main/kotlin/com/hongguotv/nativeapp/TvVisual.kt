// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.widget.Switch
import android.widget.TextView

/** Shared Oriental ink-wash calligraphy visual language for scrolls, dialogs, mountain backdrops and settings controls. */
internal object TvVisual {
    val accent get() = TvStyle.accent
    val value get() = TvStyle.muted
    val primary get() = TvStyle.text
    val focusedValue get() = TvStyle.text

    private var cachedBackdropRes: Int = 0
    private var cachedBackdropBitmap: Bitmap? = null
    private var cachedHeroRes: Int = 0
    private var cachedHeroBitmap: Bitmap? = null

    fun panel(context: Context, modal: Boolean = false): Drawable {
        val d = context.resources.displayMetrics.density
        val start = if (modal) TvStyle.withAlpha(TvStyle.raised, if (TvStyle.isLight) 250 else 244)
            else TvStyle.surface
        val end = if (modal) TvStyle.withAlpha(TvStyle.background, if (TvStyle.isLight) 252 else 248)
            else TvStyle.withAlpha(TvStyle.surface, (Color.alpha(TvStyle.surface) * 0.92f).toInt())
        val stroke = if (modal) TvStyle.withAlpha(TvStyle.accentSecondary, 175)
            else if (TvStyle.isLight) Color.argb(82, 168, 125, 56) else Color.argb(68, 212, 175, 106)
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(start, end)).apply {
            cornerRadius = (if (modal) 14 else 12) * d
            setStroke(maxOf(1, ((if (modal) 1.6f else 1.1f) * d).toInt()), stroke)
        }
    }

    fun styleAlertDialog(dialog: AlertDialog) {
        val context = dialog.context
        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            setTextColor(TvStyle.text)
            typeface = TvStyle.serif
        }
        val titleId = context.resources.getIdentifier("alertTitle", "id", "android")
        if (titleId != 0) dialog.findViewById<TextView>(titleId)?.apply {
            setTextColor(TvStyle.text)
            typeface = TvStyle.serifBold
        }
        val buttonBackground = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(TvStyle.blend(TvStyle.raised, TvStyle.accent, 0.24f), TvStyle.surface),
        )
        for (which in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
            dialog.getButton(which)?.apply {
                setTextColor(TvStyle.text)
                typeface = TvStyle.serifBold
                backgroundTintList = buttonBackground
            }
        }
        dialog.window?.setBackgroundDrawable(panel(context, modal = true))
        dialog.window?.setDimAmount(.68f)
    }

    fun row(context: Context, focused: Boolean, selected: Boolean = false, category: Boolean = false): Drawable {
        if (focused) return TvStyle.card(context, focused = true, selected = selected)
        if (selected) return TvStyle.glassPill(context, focused = false, selected = true)
        val fill = if (category) TvStyle.surface else TvStyle.withAlpha(TvStyle.surface, (Color.alpha(TvStyle.surface) * 0.62f).toInt())
        val border = if (category) (if (TvStyle.isLight) Color.argb(64, 168, 125, 56) else Color.argb(52, 212, 175, 106))
            else Color.TRANSPARENT
        return TvStyle.shape(context, fill, border, radius = 9)
    }

    fun tab(context: Context, focused: Boolean, selected: Boolean): Drawable =
        TvStyle.glassPill(context, focused, selected)

    /** Full-screen Chinese ink-wash landscape scroll backdrop matching the active theme. */
    fun backdrop(context: Context): Drawable {
        val resId = TvStyle.current.backdropRes
        val bmp = loadBackdropBitmap(context, resId)
        return CinemaBackdropDrawable(bmp, TvStyle.background)
    }

    /** Hero spotlight scroll stage using light Xuan-paper or dark night-ink landscape artwork. */
    fun heroStage(context: Context): Drawable {
        val d = context.resources.displayMetrics.density
        val resId = TvStyle.current.heroRes
        val bmp = loadHeroBitmap(context, resId)
        val baseLayer: Drawable = if (bmp != null) {
            CinemaBackdropDrawable(bmp, TvStyle.surface)
        } else {
            GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(TvStyle.raised, TvStyle.surface),
            )
        }
        val frame = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = 14 * d
            setStroke(
                maxOf(1, (1.5f * d).toInt()),
                if (TvStyle.isLight) Color.argb(145, 172, 132, 66) else Color.argb(115, 212, 175, 106),
            )
        }
        return LayerDrawable(arrayOf(baseLayer, frame))
    }

    private fun loadBackdropBitmap(context: Context, resId: Int): Bitmap? {
        if (cachedBackdropRes == resId) {
            cachedBackdropBitmap?.takeIf { !it.isRecycled }?.let { return it }
        }
        return runCatching {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
            BitmapFactory.decodeResource(context.resources, resId, opts)?.also {
                cachedBackdropBitmap = it
                cachedBackdropRes = resId
            }
        }.getOrNull()
    }

    private fun loadHeroBitmap(context: Context, resId: Int): Bitmap? {
        if (cachedHeroRes == resId) {
            cachedHeroBitmap?.takeIf { !it.isRecycled }?.let { return it }
        }
        return runCatching {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
            BitmapFactory.decodeResource(context.resources, resId, opts)?.also {
                cachedHeroBitmap = it
                cachedHeroRes = resId
            }
        }.getOrNull()
    }

    private class CinemaBackdropDrawable(
        private val bmp: Bitmap?,
        private val fallbackColor: Int,
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val src = Rect()

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            val image = bmp?.takeIf { !it.isRecycled }
            if (image == null) {
                paint.color = fallbackColor
                canvas.drawRect(b, paint)
                return
            }
            val bw = image.width.toFloat()
            val bh = image.height.toFloat()
            val scale = maxOf(b.width() / bw, b.height() / bh)
            val cropW = (b.width() / scale).toInt().coerceIn(1, image.width)
            val cropH = (b.height() / scale).toInt().coerceIn(1, image.height)
            val left = ((image.width - cropW) / 2).coerceAtLeast(0)
            val top = ((image.height - cropH) / 2).coerceAtLeast(0)
            src.set(left, top, left + cropW, top + cropH)
            canvas.drawBitmap(image, src, b, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }
}

/** Keeps the complete label as accessible text; draws label and current value separately. */
internal class SettingsValueView(context: Context) : TextView(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    init {
        setSingleLine(true)
        typeface = TvStyle.serif
    }
    override fun onDraw(canvas: Canvas) {
        val parts = text.toString().split("  ·  ", limit = 2)
        val right = parts.getOrNull(1) ?: "›"
        ink.typeface = typeface
        ink.textSize = textSize
        val available = (width - paddingLeft - paddingRight).toFloat().coerceAtLeast(0f)
        val valueText = TextUtils.ellipsize(right, android.text.TextPaint(ink), available * .45f, TextUtils.TruncateAt.END).toString()
        val valueWidth = ink.measureText(valueText)
        val gap = 18 * resources.displayMetrics.density
        val title = TextUtils.ellipsize(parts[0], android.text.TextPaint(ink),
            (available - valueWidth - gap).coerceAtLeast(0f), TextUtils.TruncateAt.END).toString()
        val baseline = height / 2f - (ink.fontMetrics.ascent + ink.fontMetrics.descent) / 2
        ink.color = TvVisual.primary
        canvas.drawText(title, paddingLeft.toFloat(), baseline, ink)
        ink.color = if (hasFocus()) TvStyle.accent else TvVisual.value
        canvas.drawText(valueText, width - paddingRight - valueWidth, baseline, ink)
    }
}

/** One focus target per settings row; draws a cinnabar seal switch track with warm ivory thumb. */
internal class SettingsSwitch(context: Context) : Switch(context) {
    var rowFocused: Boolean = false
        set(value) { field = value; invalidate() }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val d = resources.displayMetrics.density
        setMeasuredDimension(resolveSize((56 * d).toInt(), widthMeasureSpec), resolveSize((30 * d).toInt(), heightMeasureSpec))
    }
    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val h = minOf(height.toFloat(), 26 * d)
        val top = (height - h) / 2
        val inset = 2 * d
        val rect = RectF(inset, top + inset, width - inset, top + h - inset)
        if (isChecked) {
            ink.shader = LinearGradient(rect.left, rect.top, rect.right, rect.bottom,
                TvStyle.accent, TvStyle.blend(TvStyle.accent, Color.BLACK, 0.18f), Shader.TileMode.CLAMP)
        } else {
            ink.shader = null
            ink.color = TvStyle.outline
        }
        canvas.drawRoundRect(rect, h / 2, h / 2, ink)
        ink.shader = null
        if (rowFocused) {
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = 1.4f * d
            ink.color = TvStyle.accent
            canvas.drawRoundRect(RectF(d / 2, top + d / 2, width - d / 2, top + h - d / 2), h / 2, h / 2, ink)
            ink.style = Paint.Style.FILL
        }
        val radius = h / 2 - 4.5f * d
        ink.color = Color.parseColor("#FFFDF8")
        canvas.drawCircle(if (isChecked) width - h / 2 else h / 2, height / 2f, radius, ink)
    }
}
