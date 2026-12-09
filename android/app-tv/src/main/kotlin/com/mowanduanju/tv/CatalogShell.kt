// SPDX-License-Identifier: GPL-3.0-only
package com.mowanduanju.tv

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextClock
import android.widget.TextView

internal interface HandlesHorizontalKeys

/**
 * 魔丸短剧 TV 水墨书卷顶部导航壳层。
 * 左侧朱砂「魔丸」方印 + 华文行楷「魔丸短剧 TV」书卷题签；中央宣纸/玄墨主导航岛；右侧寻觅/扫码/设置/深浅模式一键切换工具与古典宋体时钟。
 */
internal class CatalogShell(
    context: Context,
    private val phone: (View) -> Unit = {},
    private val toggleTheme: () -> Unit = {},
    private val navigate: (Int) -> Unit,
) : LinearLayout(context) {
    val body = LinearLayout(context).apply {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
    }
    private val topBar = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
    }
    private val primaryDestinations = listOf(0 to "首页", 8 to "随心看", 1 to "找剧", 2 to "排行榜", 3 to "我的")
    private val utilityDestinations = listOf(
        7 to "搜索",
        9 to "扫码",
        6 to "设置",
        10 to (if (TvStyle.isLight) "深色" else "浅色"),
    )
    private val destinations = primaryDestinations + utilityDestinations
    private val buttons = mutableListOf<TextView>()
    private var themeToggleButton: TextView? = null
    private var remembered: View? = null
    private var selectedDestination = 0

    val navigation: List<TextView>
        get() = (0..8).map { index ->
            buttons[destinations.indexOfFirst { it.first == if (index in 3..5) 3 else index }]
        }

    val hasNavigationFocus: Boolean get() = topBar.hasFocus()

    fun focusThemeToggle(): Boolean = themeToggleButton?.requestFocus() == true

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    init {
        val compact = resources.configuration.screenHeightDp < 480 || resources.configuration.screenWidthDp < 840
        orientation = VERTICAL
        setBackgroundColor(Color.TRANSPARENT)
        clipChildren = false
        clipToPadding = false

        topBar.setPadding(dp(if (compact) 12 else 20), dp(if (compact) 8 else 14), dp(if (compact) 12 else 20), dp(if (compact) 6 else 10))

        // 1. 左侧书卷题签：朱砂印章「魔丸」+ 行楷手书「魔丸短剧 TV」
        val brandRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
        }
        brandRow.addView(
            ImageView(context).apply {
                setImageResource(R.drawable.brand_mark)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = "魔丸短剧 TV"
                isFocusable = false
            },
            LayoutParams(dp(if (compact) 26 else 34), dp(if (compact) 26 else 34)).apply { rightMargin = dp(6) },
        )
        brandRow.addView(
            ImageView(context).apply {
                setImageResource(if (TvStyle.isLight) R.drawable.brand_title_ink_dark else R.drawable.brand_title_ink_light)
                scaleType = ImageView.ScaleType.FIT_START
                contentDescription = "魔丸短剧 TV"
                isFocusable = false
            },
            LayoutParams(dp(if (compact) 102 else 128), dp(if (compact) 23 else 30)),
        )
        topBar.addView(brandRow, LayoutParams(-2, -2))
        topBar.addView(Space(context), LayoutParams(0, 1, 1f))

        fun buildNavButton(index: Int, label: String, isUtility: Boolean): TextView {
            val iconSize = dp(if (compact) 15 else 18)
            return TextView(context).apply {
                id = View.generateViewId()
                tag = index
                text = label
                if (index == 9) contentDescription = "手机扫码控制"
                if (index == 10) contentDescription = if (TvStyle.isLight) "切换深色模式" else "切换浅色模式"
                textSize = if (compact) 12f else 13.5f
                maxLines = 1
                isFocusable = true
                isClickable = true
                gravity = Gravity.CENTER
                includeFontPadding = false
                val hPad = dp(if (compact) 7 else if (isUtility) 9 else 12)
                val vPad = dp(if (compact) 5 else 7)
                setPadding(hPad, vPad, hPad, vPad)
                compoundDrawablePadding = dp(if (compact) 4 else 5)
                val icon = FutureIcons.drawable(context, FutureIcons.navRes(index), iconSize, TvStyle.muted)
                setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
                isSelected = index == selectedDestination
                setOnFocusChangeListener { _, focused ->
                    paintNavigation(this)
                    TvStyle.focusAnimate(this, focused, 1.055f)
                }
                setOnClickListener {
                    when (index) {
                        9 -> phone(this)
                        10 -> toggleTheme()
                        else -> if (index != selectedDestination) navigate(index) else restoreContent()
                    }
                }
                paintNavigation(this)
            }
        }

        // 2. 中央水墨书卷主导航栏
        val primaryDock = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = TvStyle.dockShell(context)
            setPadding(dp(5), dp(4), dp(5), dp(4))
            clipChildren = false
            clipToPadding = false
        }
        primaryDestinations.forEachIndexed { idx, (dest, label) ->
            val btn = buildNavButton(dest, label, isUtility = false)
            buttons += btn
            primaryDock.addView(
                btn,
                LayoutParams(-2, dp(if (compact) 32 else 36)).apply {
                    if (idx < primaryDestinations.lastIndex) rightMargin = dp(if (compact) 2 else 3)
                },
            )
        }
        topBar.addView(primaryDock, LayoutParams(-2, -2))
        topBar.addView(Space(context), LayoutParams(0, 1, 1f))

        // 3. 右侧快捷印章工具（搜索 / 扫码 / 设置 / 深浅一键切） + 书卷宋体时钟
        val utilDock = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = TvStyle.dockShell(context)
            setPadding(dp(5), dp(4), dp(5), dp(4))
            clipChildren = false
            clipToPadding = false
        }
        utilityDestinations.forEachIndexed { idx, (dest, label) ->
            val btn = buildNavButton(dest, label, isUtility = true)
            if (dest == 10) themeToggleButton = btn
            buttons += btn
            utilDock.addView(
                btn,
                LayoutParams(-2, dp(if (compact) 32 else 36)).apply {
                    if (idx < utilityDestinations.lastIndex) rightMargin = dp(2)
                },
            )
        }
        topBar.addView(utilDock, LayoutParams(-2, -2))

        if (!compact) {
            val clock = TextClock(context).apply {
                format12Hour = "HH:mm"
                format24Hour = "HH:mm"
                textSize = 15f
                setTextColor(TvStyle.muted)
                typeface = TvStyle.serifBold
                isFocusable = false
                includeFontPadding = false
            }
            topBar.addView(clock, LayoutParams(-2, -2).apply { leftMargin = dp(12) })
        }

        // 顶部栏左右焦点链路闭环
        buttons.forEachIndexed { i, btn ->
            btn.nextFocusLeftId = buttons.getOrNull(i - 1)?.id ?: btn.id
            btn.nextFocusRightId = buttons.getOrNull(i + 1)?.id ?: btn.id
            btn.nextFocusUpId = btn.id
        }

        addView(topBar, LayoutParams(-1, -2))
        body.setPadding(dp(26), dp(6), dp(26), dp(14))
        addView(body, LayoutParams(-1, 0, 1f))
    }

    private fun paintNavigation(button: TextView) {
        val focused = button.hasFocus()
        val selected = button.isSelected
        val isThemeButton = button.tag == 10
        button.background = TvStyle.glassPill(context, focused, selected)
        val ink = when {
            focused -> TvStyle.onAccent
            selected -> if (TvStyle.isLight) TvStyle.accent else TvStyle.accentSecondary
            isThemeButton -> TvStyle.accentSecondary
            else -> TvStyle.text
        }
        button.setTextColor(ink)
        button.typeface = if (selected || focused || isThemeButton) TvStyle.serifBold else TvStyle.serif
        val icon = button.compoundDrawables[0]
        if (icon is FutureIcons.CrispIconDrawable) {
            icon.tintColor = ink
        }
        icon?.alpha = if (focused || selected || isThemeButton) 255 else 205
    }

    fun select(index: Int) {
        selectedDestination = if (index in 3..5) 3 else index
        buttons.forEachIndexed { i, button ->
            button.isSelected = destinations[i].first == selectedDestination
            paintNavigation(button)
        }
    }

    fun clearBody() {
        remembered = null
        body.removeAllViews()
    }

    private fun inContent(view: View?): Boolean {
        var current = view
        while (current != null) {
            if (current === body) return true
            current = current.parent as? View
        }
        return false
    }

    override fun requestChildFocus(child: View, focused: View) {
        if (inContent(focused)) remembered = focused
        super.requestChildFocus(child, focused)
    }

    fun restoreContent(): Boolean {
        val target = remembered?.takeIf { inContent(it) && it.isShown && it.isFocusable }
            ?: body.getFocusables(FOCUS_FORWARD).firstOrNull()
        return target?.requestFocus() == true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val focused = findFocus()
        val index = buttons.indexOf(focused)
        // 焦点位于顶部导航栏：左右切项，向下直达内容区记忆焦点
        if (index >= 0 && event.keyCode in listOf(
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            )) {
            if (event.action == KeyEvent.ACTION_DOWN) when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> buttons[(index - 1).coerceAtLeast(0)].requestFocus()
                KeyEvent.KEYCODE_DPAD_RIGHT -> buttons[(index + 1).coerceAtMost(buttons.lastIndex)].requestFocus()
                KeyEvent.KEYCODE_DPAD_DOWN -> restoreContent()
            }
            return true
        }
        // 焦点在内容区内：优先在内容区内部上下查找；顶行按上键优雅回到当前高亮的顶部导航项
        val vertical = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
        if (event.action == KeyEvent.ACTION_DOWN && vertical && inContent(focused) &&
            focused !is android.widget.AbsListView) {
            val direction = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) FOCUS_UP else FOCUS_DOWN
            val next = focused?.focusSearch(direction)
            if (next == null || next === focused || !inContent(next)) {
                val contentTarget = android.view.FocusFinder.getInstance()
                    .findNextFocus(body, focused, direction)
                    ?.takeIf { it !== focused && inContent(it) }
                if (contentTarget != null) contentTarget.requestFocus()
                else if (direction == FOCUS_UP) navigation[selectedDestination].requestFocus()
                return true
            }
        }
        val handled = super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && vertical && inContent(focused) && !inContent(findFocus())) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) navigation[selectedDestination].requestFocus()
            else focused?.requestFocus()
            return true
        }
        return handled
    }
}
