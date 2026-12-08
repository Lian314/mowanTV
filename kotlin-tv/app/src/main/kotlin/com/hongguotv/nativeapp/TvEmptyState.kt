// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.view.Gravity
import android.widget.*

/** Readable, non-focusable guidance backed by our cinnabar plum-star seal emblem. */
internal class TvEmptyState(context: Context, title: String, detail: String) : LinearLayout(context) {
    val heading = TextView(context)
    val description = TextView(context)
    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        val density = resources.displayMetrics.density
        fun dp(n: Int) = (n * density).toInt()
        setPadding(dp(28), dp(28), dp(28), dp(36))
        val badge = FrameLayout(context).apply {
            background = TvStyle.dockShell(context)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        badge.addView(
            ImageView(context).apply {
                setImageDrawable(FutureIcons.drawable(context, R.drawable.ic_badge_star, dp(42), TvStyle.accent))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            FrameLayout.LayoutParams(dp(42), dp(42)),
        )
        addView(badge, LayoutParams(dp(70), dp(70)).apply { bottomMargin = dp(18) })
        heading.text = title
        heading.textSize = 21f
        heading.setTextColor(TvStyle.text)
        heading.gravity = Gravity.CENTER
        heading.typeface = TvStyle.serifBold
        addView(heading, LayoutParams(-1, -2))
        description.text = detail
        description.textSize = 13.5f
        description.setTextColor(TvStyle.muted)
        description.typeface = TvStyle.serif
        description.gravity = Gravity.CENTER
        description.setLineSpacing(dp(5).toFloat(), 1f)
        addView(description, LayoutParams(-1, -2).apply { topMargin = dp(10) })
    }
}
