// SPDX-License-Identifier: GPL-3.0-only
package com.mowanduanju.mobile

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.mowanduanju.core.Series

/**
 * 魔丸短剧（手机版）首页焦点长卷舞台：
 * 自适应小屏竖屏、大屏直屏与横屏平板；单指轻触立即响应，零裁切溢出。
 */
internal class HomeSpotlight(
    context: Context,
    series: Series,
    status: String,
    resume: Boolean,
    cover: (ImageView, String) -> Unit,
    open: (Boolean) -> Unit,
) : LinearLayout(context) {
    val play: TextView
    val detail: TextView
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    init {
        val narrow = TvStyle.isNarrowWidth(context)
        val tiny = TvStyle.widthDp(context) < 350f
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
        val hPad = dp(if (narrow) 14 else 22)
        val vPad = dp(if (narrow) 14 else 16)
        setPadding(hPad, vPad, hPad, vPad)
        background = TvVisual.heroStage(context)
        TvStyle.roundClip(this, 14f)

        val info = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        fun label(value: String, size: Float, color: Int, lines: Int = 1) = TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            typeface = TvStyle.serif
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }

        // 顶部朱砂精选印章徽标
        val pillRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = TvStyle.glassPill(context, focused = false, selected = true)
            setPadding(dp(8), dp(3), dp(10), dp(3))
        }
        pillRow.addView(
            ImageView(context).apply {
                setImageDrawable(FutureIcons.drawable(context, R.drawable.ic_badge_star, dp(13), TvStyle.accent))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(dp(13), dp(13)).apply { rightMargin = dp(5) },
        )
        pillRow.addView(
            label(if (resume) "续看前缘" else "今日书卷精选", 11.5f, if (TvStyle.isLight) TvStyle.accent else TvStyle.accentSecondary).apply {
                typeface = TvStyle.serifBold
            }
        )
        info.addView(pillRow, LayoutParams(-2, -2))

        // 书卷宋体主剧名
        info.addView(
            label(series.title, if (tiny) 18f else if (narrow) 20f else 25f, TvStyle.text, 2).apply {
                typeface = TvStyle.serifBold
            },
            LayoutParams(-1, -2).apply { topMargin = dp(8) },
        )

        // 标签 / 进度说明
        val metaText = status.ifBlank { series.tags }.ifBlank { "水墨书卷 · 魔丸短剧超清连播" }
        info.addView(
            label(metaText, if (narrow) 12f else 13.5f, TvStyle.muted, 1),
            LayoutParams(-1, -2).apply { topMargin = dp(6) },
        )

        // 操作按钮组：朱砂印章主按钮 + 宣纸/玄墨详情按钮
        val actions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        play = label(if (resume) "▶ 继续观看" else "▶ 开始观看", if (tiny) 13f else 14f, TvStyle.onAccent).apply {
            id = View.generateViewId()
            tag = "home:spotlight:play"
            typeface = TvStyle.serifBold
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            minHeight = dp(40)
            gravity = Gravity.CENTER
            setPadding(dp(if (narrow) 14 else 20), dp(8), dp(if (narrow) 14 else 20), dp(8))
            background = TvStyle.primaryButton(context, false)
            setOnFocusChangeListener { _, focus ->
                background = TvStyle.primaryButton(context, focus)
                TvStyle.focusAnimate(this, focus, 1.04f)
            }
            setOnClickListener { open(true) }
        }
        detail = label(if (narrow) "详情" else "查看详情", if (tiny) 13f else 13.5f, TvStyle.text).apply {
            id = View.generateViewId()
            tag = "home:spotlight:detail"
            typeface = TvStyle.serifBold
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            minHeight = dp(40)
            gravity = Gravity.CENTER
            setPadding(dp(if (narrow) 14 else 18), dp(8), dp(if (narrow) 14 else 18), dp(8))
            background = TvStyle.card(context, false)
            setOnFocusChangeListener { _, focus ->
                background = TvStyle.card(context, focus)
                TvStyle.focusAnimate(this, focus, 1.04f)
            }
            setOnClickListener { open(false) }
        }
        actions.addView(play, if (narrow) LayoutParams(0, -2, 1f) else LayoutParams(-2, -2))
        actions.addView(detail, LayoutParams(-2, -2).apply { leftMargin = dp(if (narrow) 8 else 12) })
        play.nextFocusRightId = detail.id
        detail.nextFocusLeftId = play.id
        info.addView(actions, LayoutParams(-1, -2).apply { topMargin = dp(12) })
        addView(info, LayoutParams(0, -2, 1f))

        // 右侧泥金精裱剧集海报（按屏幕宽度自适应尺寸）
        val posterW = dp(if (tiny) 78 else if (narrow) 88 else 116)
        val posterH = dp(if (tiny) 112 else if (narrow) 126 else 164)
        val posterFrame = FrameLayout(context).apply {
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = TvStyle.shape(
                context,
                TvStyle.withAlpha(TvStyle.raised, 210),
                border = TvStyle.withAlpha(TvStyle.accentSecondary, 185),
                radius = 10,
            )
            elevation = dp(8).toFloat()
            isClickable = true
            setOnClickListener { open(false) }
        }
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            TvStyle.roundClip(this, 8f)
        }
        posterFrame.addView(image, FrameLayout.LayoutParams(-1, -1))
        addView(posterFrame, LayoutParams(posterW, posterH).apply { leftMargin = dp(if (narrow) 12 else 24) })
        cover(image, series.cover)
    }
}
