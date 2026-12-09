// SPDX-License-Identifier: GPL-3.0-only
package com.mowanduanju.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.widget.TextView

/**
 * 魔丸短剧 TV 全屏播放器水墨印章图标按钮：
 * 暗墨磨砂底托 + 纯白水墨笔触图标 + 聚焦朱砂泥金边框，确保在任意视频画面上都保持高对比度清晰可读。
 */
internal class PlaybackIconButton(context: Context, private val action: String) : TextView(context) {
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
    }
    private val srcRect = Rect()
    private val dstRect = Rect()

    init {
        id = generateViewId()
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        setOnFocusChangeListener { _, focused ->
            paintFocus()
            TvStyle.focusAnimate(this, focused, 1.08f)
        }
        paintFocus()
    }

    private fun paintFocus() {
        val d = resources.displayMetrics.density
        val focused = hasFocus()
        background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            if (focused) intArrayOf(Color.argb(230, 196, 54, 42), Color.argb(230, 148, 34, 26))
            else intArrayOf(Color.argb(150, 18, 20, 24), Color.argb(135, 12, 14, 18)),
        ).apply {
            cornerRadius = 10 * d
            setStroke(
                maxOf(1, ((if (focused) 2f else 1f) * d).toInt()),
                if (focused) Color.parseColor("#E5C789") else Color.argb(72, 229, 199, 137),
            )
        }
        invalidate()
    }

    override fun onTextChanged(text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int) {
        super.onTextChanged(text, start, lengthBefore, lengthAfter)
        contentDescription = text
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (action == "speed" || action == "quality") {
            val label = text.toString().substringAfterLast(' ')
            val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = (if (action == "quality") 17 else 22) * resources.displayMetrics.scaledDensity
                typeface = TvStyle.serifBold
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText(label, width / 2f, height / 2f - (pen.ascent() + pen.descent()) / 2f, pen)
            return
        }
        val size = (28 * resources.displayMetrics.density).toInt()
        val left = (width - size) / 2
        val top = (height - size) / 2
        val bmp = FutureIcons.bitmap(context, FutureIcons.playerRes(action, text.toString()))
        if (bmp != null && !bmp.isRecycled) {
            srcRect.set(0, 0, bmp.width, bmp.height)
            dstRect.set(left, top, left + size, top + size)
            canvas.drawBitmap(bmp, srcRect, dstRect, bitmapPaint)
            return
        }
        val kind = when (action) {
            "transport-play" -> if (text.toString() == "暂停") 11 else 10
            "episodes" -> 1
            "danmaku" -> 13
            "comments" -> 14
            else -> 4
        }
        TvGlyph(kind, size, Color.WHITE).apply {
            setBounds(left, top, left + size, top + size)
            draw(canvas)
        }
    }
}
