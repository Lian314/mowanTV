// SPDX-License-Identifier: GPL-3.0-only
package com.mowanduanju.tv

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
 * 魔丸短剧 TV 水墨长卷首页焦点台：
 * 宣纸山水/墨夜流云卷轴底图 + 朱砂梅印精选徽章 + 朱红方印主观看按钮 + 泥金精裱右侧海报。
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
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(dp(26), dp(18), dp(26), dp(18))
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
            setPadding(dp(10), dp(4), dp(12), dp(4))
        }
        pillRow.addView(
            ImageView(context).apply {
                setImageDrawable(FutureIcons.drawable(context, R.drawable.ic_badge_star, dp(14), TvStyle.accent))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(dp(14), dp(14)).apply { rightMargin = dp(6) },
        )
        pillRow.addView(
            label(if (resume) "续看前缘" else "今日书卷精选", 12f, TvStyle.accent).apply {
                typeface = TvStyle.serifBold
            }
        )
        info.addView(pillRow, LayoutParams(-2, -2))

        // 书卷宋体主剧名
        info.addView(
            label(series.title, 28f, TvStyle.text, 2).apply {
                typeface = TvStyle.serifBold
            },
            LayoutParams(-1, -2).apply { topMargin = dp(10) },
        )

        // 标签 / 进度墨字说明
        val metaText = status.ifBlank { series.tags }.ifBlank { "水墨书卷 · 东方影院超清连播" }
        info.addView(
            label(metaText, 13.5f, TvStyle.muted, 1),
            LayoutParams(-1, -2).apply { topMargin = dp(7) },
        )

        // 操作按钮组：朱砂印章主按钮 + 宣纸裱框详情按钮
        val actions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        play = label(if (resume) "▶ 继续观看" else "▶ 开始观看", 14.5f, TvStyle.onAccent).apply {
            id = View.generateViewId()
            tag = "home:spotlight:play"
            typeface = TvStyle.serifBold
            isFocusable = true
            isClickable = true
            minHeight = dp(44)
            gravity = Gravity.CENTER
            setPadding(dp(22), dp(9), dp(22), dp(9))
            background = TvStyle.primaryButton(context, false)
            setOnFocusChangeListener { _, focus ->
                background = TvStyle.primaryButton(context, focus)
                TvStyle.focusAnimate(this, focus, 1.05f)
            }
            setOnClickListener { open(true) }
        }
        detail = label("查看详情", 14f, TvStyle.text).apply {
            id = View.generateViewId()
            tag = "home:spotlight:detail"
            typeface = TvStyle.serifBold
            isFocusable = true
            isClickable = true
            minHeight = dp(44)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(9), dp(18), dp(9))
            background = TvStyle.card(context, false)
            setOnFocusChangeListener { _, focus ->
                background = TvStyle.card(context, focus)
                TvStyle.focusAnimate(this, focus, 1.045f)
            }
            setOnClickListener { open(false) }
        }
        actions.addView(play)
        actions.addView(detail, LayoutParams(-2, -2).apply { leftMargin = dp(14) })
        play.nextFocusRightId = detail.id
        detail.nextFocusLeftId = play.id
        info.addView(actions, LayoutParams(-1, -2).apply { topMargin = dp(16) })
        addView(info, LayoutParams(0, -2, 1f))

        // 右侧泥金精裱剧集海报
        val posterFrame = FrameLayout(context).apply {
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = TvStyle.shape(
                context,
                TvStyle.withAlpha(TvStyle.raised, 210),
                border = TvStyle.withAlpha(TvStyle.accentSecondary, 185),
                radius = 10,
            )
            elevation = dp(10).toFloat()
        }
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            TvStyle.roundClip(this, 8f)
        }
        posterFrame.addView(image, FrameLayout.LayoutParams(-1, -1))
        addView(posterFrame, LayoutParams(dp(122), dp(172)).apply { leftMargin = dp(28) })
        cover(image, series.cover)
    }
}
