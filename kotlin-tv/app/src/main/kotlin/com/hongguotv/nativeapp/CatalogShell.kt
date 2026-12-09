// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView

internal interface HandlesHorizontalKeys

/**
 * 魔丸短剧（手机版）响应式水墨导航壳层：
 * - 顶部轻盈书卷栏：朱砂「魔丸」印 + 行楷「魔丸短剧」 + 快捷操作（搜索 / 手动横竖屏旋转 / 深浅模式 / 设置）
 * - 底部拇指舒适区五栏切换：首页 / 随心看 / 找剧 / 榜单 / 我的（横屏自动压缩为紧凑横排，最大化内容可视区）
 * - 自动适配状态栏、挖孔屏、刘海屏及底部手势导航栏安全区。
 */
internal class CatalogShell(
    context: Context,
    private val phone: (View) -> Unit = {},
    private val toggleTheme: () -> Unit = {},
    private val toggleOrientation: () -> Unit = {},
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
    private val bottomBar = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    private val primaryDestinations = listOf(
        0 to "首页",
        8 to "随心看",
        1 to "找剧",
        2 to "榜单",
        3 to "我的",
    )
    private val utilityDestinations = listOf(
        7 to "搜索",
        11 to (if (TvStyle.isPortrait(context)) "横屏" else "竖屏"),
        10 to (if (TvStyle.isLight) "深色" else "浅色"),
        6 to "设置",
    )
    private val destinations = primaryDestinations + utilityDestinations
    private val buttons = mutableListOf<TextView>()
    private var themeToggleButton: TextView? = null
    private var rotateToggleButton: TextView? = null
    private var remembered: View? = null
    private var selectedDestination = 0
    private val isPortraitLayout = TvStyle.isPortrait(context)
    private val showUtilLabels = TvStyle.widthDp(context) >= 420f
    private var displayedLandscape = TvStyle.isLandscape(context)

    private var safeLeft = 0
    private var safeTop = 0
    private var safeRight = 0
    private var safeBottom = 0

    val navigation: List<TextView>
        get() = (0..8).map { index ->
            val mapped = if (index in 3..5) 3 else index
            val pos = destinations.indexOfFirst { it.first == mapped }
            buttons[if (pos >= 0) pos else 0]
        }

    val hasNavigationFocus: Boolean get() = topBar.hasFocus() || bottomBar.hasFocus()

    fun focusThemeToggle(): Boolean = themeToggleButton?.requestFocus() == true

    fun focusRotateToggle(): Boolean = rotateToggleButton?.requestFocus() == true

    /** 实时同步横竖屏旋转按钮文字与状态（适配折叠屏重力旋转与手动软旋转）。 */
    fun updateOrientationState(effectiveLandscape: Boolean) {
        displayedLandscape = effectiveLandscape
        val targetLabel = MobilePlaybackPolicy.rotateButtonLabel(effectiveLandscape)
        rotateToggleButton?.apply {
            text = if (showUtilLabels) targetLabel else ""
            contentDescription = "手动切换$targetLabel"
            // 仅图标模式旋转 90° 提示当前方向；带文字模式保持文字正向并实时切换「横屏/竖屏」与配色
            rotation = if (!showUtilLabels && effectiveLandscape) 90f else 0f
            paintNavigation(this)
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.TRANSPARENT)
        clipChildren = false
        clipToPadding = false

        // 1. 顶部品牌与快捷工具栏
        val brandRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
        }
        val compact = !isPortraitLayout || TvStyle.widthDp(context) < 360f
        brandRow.addView(
            ImageView(context).apply {
                setImageResource(R.drawable.brand_mark)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = "魔丸短剧"
                isFocusable = false
            },
            LayoutParams(dp(if (compact) 26 else 30), dp(if (compact) 26 else 30)).apply { rightMargin = dp(6) },
        )
        brandRow.addView(
            ImageView(context).apply {
                setImageResource(if (TvStyle.isLight) R.drawable.brand_title_ink_dark else R.drawable.brand_title_ink_light)
                scaleType = ImageView.ScaleType.FIT_START
                contentDescription = "魔丸短剧"
                isFocusable = false
            },
            LayoutParams(dp(if (compact) 84 else 98), dp(if (compact) 24 else 28)),
        )
        topBar.addView(brandRow, LayoutParams(-2, -2))
        topBar.addView(Space(context), LayoutParams(0, 1, 1f))

        fun buildBottomTab(dest: Int, label: String): TextView {
            val iconSize = dp(if (isPortraitLayout) 21 else 17)
            return TextView(context).apply {
                id = View.generateViewId()
                tag = dest
                text = label
                textSize = if (isPortraitLayout) 11f else 12.5f
                maxLines = 1
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                gravity = Gravity.CENTER
                includeFontPadding = false
                if (isPortraitLayout) {
                    setPadding(dp(4), dp(6), dp(4), dp(5))
                    compoundDrawablePadding = dp(3)
                    val icon = FutureIcons.drawable(context, FutureIcons.navRes(dest), iconSize, TvStyle.muted)
                    setCompoundDrawablesWithIntrinsicBounds(null, icon, null, null)
                } else {
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    compoundDrawablePadding = dp(5)
                    val icon = FutureIcons.drawable(context, FutureIcons.navRes(dest), iconSize, TvStyle.muted)
                    setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
                }
                isSelected = dest == selectedDestination
                setOnFocusChangeListener { _, _ -> paintNavigation(this) }
                setOnClickListener {
                    if (dest != selectedDestination) navigate(dest)
                    else restoreContent()
                }
                paintNavigation(this)
            }
        }

        fun buildUtilityButton(dest: Int, label: String): TextView {
            val iconSize = dp(18)
            return TextView(context).apply {
                id = View.generateViewId()
                tag = dest
                text = if (showUtilLabels) label else ""
                contentDescription = when (dest) {
                    7 -> "搜索剧目"
                    11 -> if (TvStyle.isPortrait(context)) "切换横屏" else "切换竖屏"
                    10 -> if (TvStyle.isLight) "切换深色模式" else "切换浅色模式"
                    6 -> "设置"
                    else -> label
                }
                textSize = 12.5f
                maxLines = 1
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                gravity = Gravity.CENTER
                includeFontPadding = false
                val hPad = dp(if (showUtilLabels) 10 else 9)
                val vPad = dp(7)
                setPadding(hPad, vPad, hPad, vPad)
                minWidth = dp(38)
                minHeight = dp(38)
                compoundDrawablePadding = if (showUtilLabels) dp(4) else 0
                val icon = FutureIcons.drawable(context, FutureIcons.navRes(dest), iconSize, TvStyle.text)
                setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
                isSelected = dest == selectedDestination
                setOnFocusChangeListener { _, _ -> paintNavigation(this) }
                setOnClickListener {
                    when (dest) {
                        9 -> phone(this)
                        10 -> toggleTheme()
                        11 -> toggleOrientation()
                        else -> if (dest != selectedDestination) navigate(dest) else restoreContent()
                    }
                }
                paintNavigation(this)
            }
        }

        // 底部 5 个主栏目
        bottomBar.background = TvStyle.bottomBar(context)
        primaryDestinations.forEach { (dest, label) ->
            val btn = buildBottomTab(dest, label)
            buttons += btn
            bottomBar.addView(
                btn,
                LayoutParams(0, dp(if (isPortraitLayout) 54 else 42), 1f).apply {
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                },
            )
        }

        // 顶部快捷工具（搜索 / 旋转 / 深浅 / 设置）
        val utilDock = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = TvStyle.dockShell(context)
            setPadding(dp(3), dp(2), dp(3), dp(2))
            clipChildren = false
            clipToPadding = false
        }
        utilityDestinations.forEachIndexed { idx, (dest, label) ->
            val btn = buildUtilityButton(dest, label)
            if (dest == 10) themeToggleButton = btn
            if (dest == 11) {
                rotateToggleButton = btn
                btn.rotation = if (!showUtilLabels && displayedLandscape) 90f else 0f
            }
            buttons += btn
            utilDock.addView(
                btn,
                LayoutParams(-2, dp(36)).apply {
                    if (idx < utilityDestinations.lastIndex) rightMargin = dp(2)
                },
            )
        }
        topBar.addView(utilDock, LayoutParams(-2, -2))

        // 遥控器/外接键盘兼容焦点链
        buttons.forEachIndexed { i, btn ->
            btn.nextFocusLeftId = buttons.getOrNull(i - 1)?.id ?: btn.id
            btn.nextFocusRightId = buttons.getOrNull(i + 1)?.id ?: btn.id
        }

        addView(topBar, LayoutParams(-1, -2))
        addView(body, LayoutParams(-1, 0, 1f))
        addView(bottomBar, LayoutParams(-1, -2))
        updatePaddings()
    }

    fun applySafeInsets(left: Int, top: Int, right: Int, bottom: Int) {
        if (left == safeLeft && top == safeTop && right == safeRight && bottom == safeBottom) return
        safeLeft = left
        safeTop = top
        safeRight = right
        safeBottom = bottom
        updatePaddings()
    }

    private fun updatePaddings() {
        val side = dp(if (isPortraitLayout) 12 else 18)
        val topPad = dp(if (isPortraitLayout) 8 else 6)
        topBar.setPadding(side + safeLeft, topPad + safeTop, side + safeRight, dp(6))
        body.setPadding(side + safeLeft, dp(2), side + safeRight, dp(4))
        bottomBar.setPadding(dp(6) + safeLeft, dp(2), dp(6) + safeRight, dp(4) + safeBottom)
    }

    private fun paintNavigation(button: TextView) {
        val focused = button.hasFocus()
        val selected = button.isSelected
        val dest = button.tag as? Int ?: -1
        val isAccentUtil = dest == 10 || dest == 11
        button.background = TvStyle.glassPill(context, focused, selected)
        val ink = when {
            focused -> TvStyle.onAccent
            selected -> if (TvStyle.isLight) TvStyle.accent else TvStyle.accentSecondary
            dest == 11 -> if (displayedLandscape) TvStyle.accent else TvStyle.accentSecondary
            isAccentUtil -> TvStyle.accentSecondary
            else -> if (dest in listOf(0, 8, 1, 2, 3)) TvStyle.muted else TvStyle.text
        }
        button.setTextColor(ink)
        button.typeface = if (selected || focused) TvStyle.serifBold else TvStyle.serif
        button.compoundDrawables.forEach { d ->
            if (d is FutureIcons.CrispIconDrawable) d.tintColor = ink
            d?.alpha = if (focused || selected || isAccentUtil) 255 else 210
        }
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
        if (index >= 0 && event.keyCode in listOf(
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            )) {
            if (event.action == KeyEvent.ACTION_DOWN) when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> buttons[(index - 1).coerceAtLeast(0)].requestFocus()
                KeyEvent.KEYCODE_DPAD_RIGHT -> buttons[(index + 1).coerceAtMost(buttons.lastIndex)].requestFocus()
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> restoreContent()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
