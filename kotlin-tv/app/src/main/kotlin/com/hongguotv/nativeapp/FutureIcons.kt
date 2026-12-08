// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.drawable.Drawable

/**
 * 未来短剧TV 水墨笔触图标加载与动态着色器。
 * 每枚水墨白底透明笔触图标仅解码一次，按当前宣纸/墨夜主题与聚焦朱砂印态实时着色，清晰轻盈。
 */
internal object FutureIcons {
    private val cache = HashMap<Int, Bitmap>()

    fun navRes(destination: Int): Int = when (destination) {
        0 -> R.drawable.ic_nav_home
        8 -> R.drawable.ic_nav_feed
        1 -> R.drawable.ic_nav_discover
        2 -> R.drawable.ic_nav_rank
        3 -> R.drawable.ic_nav_mine
        7 -> R.drawable.ic_nav_search
        9 -> R.drawable.ic_nav_qr
        6 -> R.drawable.ic_nav_settings
        10 -> if (TvStyle.isLight) R.drawable.ic_nav_theme_dark else R.drawable.ic_nav_theme_light
        11 -> R.drawable.ic_act_rotate
        12 -> R.drawable.ic_act_back
        else -> R.drawable.ic_badge_star
    }

    fun playerRes(action: String, playingLabel: String = ""): Int = when (action) {
        "transport-play" -> if (playingLabel == "暂停") R.drawable.ic_act_pause else R.drawable.ic_act_play
        "prev" -> R.drawable.ic_act_prev
        "next" -> R.drawable.ic_act_next
        "rotate" -> R.drawable.ic_act_rotate
        "back" -> R.drawable.ic_act_back
        "episodes" -> R.drawable.ic_act_episodes
        "danmaku" -> R.drawable.ic_act_danmaku
        "comments" -> R.drawable.ic_act_comments
        else -> R.drawable.ic_act_more
    }

    fun bitmap(context: Context, resId: Int): Bitmap? {
        cache[resId]?.takeIf { !it.isRecycled }?.let { return it }
        return runCatching {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            BitmapFactory.decodeResource(context.resources, resId, opts)?.also { cache[resId] = it }
        }.getOrNull()
    }

    fun drawable(
        context: Context,
        resId: Int,
        sizePx: Int,
        tintColor: Int = TvStyle.text,
        alpha: Int = 255,
    ): Drawable {
        val bmp = bitmap(context, resId)
        if (bmp == null) return TvGlyph(0, sizePx, tintColor)
        return CrispIconDrawable(bmp, sizePx, tintColor, alpha)
    }

    internal class CrispIconDrawable(
        private val bmp: Bitmap,
        private val sizePx: Int,
        initialTint: Int = TvStyle.text,
        initialAlpha: Int = 255,
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = initialAlpha
            colorFilter = PorterDuffColorFilter(initialTint, PorterDuff.Mode.SRC_IN)
        }
        private val src = Rect(0, 0, bmp.width, bmp.height)

        var tintColor: Int = initialTint
            set(value) {
                if (field != value) {
                    field = value
                    paint.colorFilter = PorterDuffColorFilter(value, PorterDuff.Mode.SRC_IN)
                    invalidateSelf()
                }
            }

        init {
            setBounds(0, 0, sizePx, sizePx)
        }

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun draw(canvas: Canvas) {
            if (!bmp.isRecycled) canvas.drawBitmap(bmp, src, bounds, paint)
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
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
