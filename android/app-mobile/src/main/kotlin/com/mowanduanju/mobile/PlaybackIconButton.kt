// SPDX-License-Identifier: GPL-3.0-only
package com.mowanduanju.mobile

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
 * 魔丸短剧（手机版）全屏播放器水墨触控图标按钮：
 * - 单指轻触即刻响应（isFocusableInTouchMode = false）
 * - 图标 + 精致小字双显，在深墨半透遮罩上清晰醒目，支持手动横竖屏旋转（鎏金高亮）与主播放键（朱砂印高亮）。
 */
internal class PlaybackIconButton(context: Context, private val action: String) : TextView(context) {
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = TvStyle.serif
    }
    private val srcRect = Rect()
    private val dstRect = Rect()

    init {
        id = generateViewId()
        isFocusable = true
        isFocusableInTouchMode = false
        isClickable = true
        setOnFocusChangeListener { _, focused ->
            paintFocus()
            TvStyle.focusAnimate(this, focused, 1.05f)
        }
        paintFocus()
    }

    private fun paintFocus() {
        val d = resources.displayMetrics.density
        val focused = hasFocus()
        val isPrimary = action == "transport-play"
        val isRotate = action == "rotate"
        val colors = when {
            focused || isPrimary -> intArrayOf(Color.argb(232, 206, 58, 44), Color.argb(232, 152, 34, 26))
            isRotate -> intArrayOf(Color.argb(185, 42, 36, 24), Color.argb(175, 24, 21, 15))
            else -> intArrayOf(Color.argb(160, 18, 20, 26), Color.argb(145, 12, 14, 19))
        }
        val stroke = when {
            focused -> Color.parseColor("#F5DFAB")
            isPrimary -> Color.argb(200, 232, 198, 134)
            isRotate -> Color.argb(190, 224, 186, 110)
            else -> Color.argb(74, 229, 199, 137)
        }
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
            cornerRadius = 10 * d
            setStroke(maxOf(1, ((if (focused || isRotate) 1.5f else 1f) * d).toInt()), stroke)
        }
        invalidate()
    }

    override fun onTextChanged(text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int) {
        super.onTextChanged(text, start, lengthBefore, lengthAfter)
        contentDescription = text
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        if (action == "speed" || action == "quality" || action == "bg_audio") {
            val label = text.toString().substringAfterLast(' ')
            val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color =
                    if (action == "bg_audio" && label.endsWith("开")) {
                        Color.parseColor("#F3D792")
                    } else {
                        Color.WHITE
                    }
                textSize = when (action) {
                    "bg_audio" -> 13f
                    "quality" -> 14f
                    else -> 16f
                } * resources.displayMetrics.scaledDensity
                typeface = TvStyle.serifBold
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText(label, width / 2f, height / 2f - (pen.ascent() + pen.descent()) / 2f, pen)
            return
        }
        val tint = if (action == "rotate") Color.parseColor("#F3D792") else Color.WHITE
        bitmapPaint.colorFilter = PorterDuffColorFilter(tint, PorterDuff.Mode.SRC_IN)
        val caption = when (action) {
            "transport-play" -> text.toString().ifBlank { "播放" }
            "prev" -> "上集"
            "next" -> "下集"
            "episodes" -> "选集"
            "rotate" -> text.toString().ifBlank { "旋转" }
            "danmaku" -> "弹幕"
            "comments" -> "评论"
            else -> "更多"
        }
        val showCaption = height >= (44 * d).toInt()
        val iconSize = ((if (showCaption) 21 else 26) * d).toInt()
        val left = (width - iconSize) / 2
        val top = if (showCaption) (height - iconSize) / 2 - (6 * d).toInt() else (height - iconSize) / 2
        val bmp = FutureIcons.bitmap(context, FutureIcons.playerRes(action, text.toString()))
        if (bmp != null && !bmp.isRecycled) {
            srcRect.set(0, 0, bmp.width, bmp.height)
            dstRect.set(left, top, left + iconSize, top + iconSize)
            canvas.drawBitmap(bmp, srcRect, dstRect, bitmapPaint)
        } else {
            val kind = when (action) {
                "transport-play" -> if (text.toString() == "暂停") 11 else 10
                "episodes" -> 1
                "danmaku" -> 13
                "comments" -> 14
                else -> 4
            }
            TvGlyph(kind, iconSize, tint).apply {
                setBounds(left, top, left + iconSize, top + iconSize)
                draw(canvas)
            }
        }
        if (showCaption) {
            labelPaint.color = tint
            labelPaint.textSize = 10f * resources.displayMetrics.scaledDensity
            val baseY = top + iconSize + (12f * d)
            canvas.drawText(caption, width / 2f, baseY, labelPaint)
        }
    }
}
