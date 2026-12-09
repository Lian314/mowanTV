// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import kotlin.math.abs

/**
 * 魔丸短剧（手机/折叠屏版）播放器手势与旋转纯逻辑策略（便于单元测试验证）：
 * - 长按倍速：当前倍速 < 2× 时加速至 2×；当前倍速 ≥ 2× 时加速至 3×。
 * - 纵滑切集：下滑（dy > 0）切下一集（+1）；上滑（dy < 0）切上一集（-1），并避开顶部/底部系统手势边缘。
 * - 折叠屏有效方向：综合系统实际方向与应用内软旋转状态，保证按钮标签与实际画面始终一致。
 */
internal object MobilePlaybackPolicy {
    fun longPressBoostSpeed(currentSpeed: Float): Float =
        if (currentSpeed < 2.0f) 2.0f else 3.0f

    /** Returns +1 for swipe down (next episode), -1 for swipe up (previous episode), or 0 if below threshold / not vertical. */
    fun verticalEpisodeSwipeDirection(dx: Float, dy: Float, thresholdPx: Float): Int {
        if (abs(dy) < thresholdPx) return 0
        if (abs(dy) <= abs(dx) * 1.15f) return 0
        return if (dy > 0f) 1 else -1
    }

    /** Avoids intercepting Android top notification pull-down and bottom home gesture bar. */
    fun isSafeVerticalSwipeOrigin(startY: Float, viewHeight: Int, topEdgePx: Int, bottomEdgePx: Int): Boolean {
        if (viewHeight <= 0) return false
        return startY > topEdgePx && startY < (viewHeight - bottomEdgePx)
    }

    fun effectiveLandscape(osLandscape: Boolean, softRotate90: Boolean): Boolean =
        if (softRotate90) !osLandscape else osLandscape

    fun rotateButtonLabel(effectiveLandscape: Boolean): String =
        if (effectiveLandscape) "竖屏" else "横屏"
}
