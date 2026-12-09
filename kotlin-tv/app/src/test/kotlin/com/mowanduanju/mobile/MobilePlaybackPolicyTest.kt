// SPDX-License-Identifier: GPL-3.0-only
package com.mowanduanju.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobilePlaybackPolicyTest {
    @Test
    fun longPressBoostsToTwoBelowTwoAndThreeAtOrAboveTwo() {
        assertEquals(2.0f, MobilePlaybackPolicy.longPressBoostSpeed(0.75f), 0.001f)
        assertEquals(2.0f, MobilePlaybackPolicy.longPressBoostSpeed(1.0f), 0.001f)
        assertEquals(2.0f, MobilePlaybackPolicy.longPressBoostSpeed(1.25f), 0.001f)
        assertEquals(2.0f, MobilePlaybackPolicy.longPressBoostSpeed(1.5f), 0.001f)
        assertEquals(2.0f, MobilePlaybackPolicy.longPressBoostSpeed(1.75f), 0.001f)
        assertEquals(3.0f, MobilePlaybackPolicy.longPressBoostSpeed(2.0f), 0.001f)
        assertEquals(3.0f, MobilePlaybackPolicy.longPressBoostSpeed(2.5f), 0.001f)
        assertEquals(3.0f, MobilePlaybackPolicy.longPressBoostSpeed(3.0f), 0.001f)
    }

    @Test
    fun verticalSwipeUpAdvancesNextAndDownGoesPrevious() {
        // 上滑 (dy < 0) -> 下一集 (+1)
        assertEquals(1, MobilePlaybackPolicy.verticalEpisodeSwipeDirection(dx = -20f, dy = -180f, thresholdPx = 120f))
        // 下滑 (dy > 0) -> 上一集 (-1)
        assertEquals(-1, MobilePlaybackPolicy.verticalEpisodeSwipeDirection(dx = 18f, dy = 180f, thresholdPx = 120f))
        // 未达阈值 -> 忽略
        assertEquals(0, MobilePlaybackPolicy.verticalEpisodeSwipeDirection(dx = 5f, dy = 90f, thresholdPx = 120f))
        // 横向拖拽或斜滑角度不够陡 -> 忽略
        assertEquals(0, MobilePlaybackPolicy.verticalEpisodeSwipeDirection(dx = 220f, dy = 160f, thresholdPx = 120f))
        assertEquals(0, MobilePlaybackPolicy.verticalEpisodeSwipeDirection(dx = 130f, dy = 140f, thresholdPx = 120f))
    }

    @Test
    fun verticalSwipeAvoidsTopAndBottomSystemEdges() {
        assertFalse(MobilePlaybackPolicy.isSafeVerticalSwipeOrigin(30f, 2000, topEdgePx = 80, bottomEdgePx = 80))
        assertFalse(MobilePlaybackPolicy.isSafeVerticalSwipeOrigin(1950f, 2000, topEdgePx = 80, bottomEdgePx = 80))
        assertFalse(MobilePlaybackPolicy.isSafeVerticalSwipeOrigin(500f, 0, topEdgePx = 80, bottomEdgePx = 80))
        assertTrue(MobilePlaybackPolicy.isSafeVerticalSwipeOrigin(1000f, 2000, topEdgePx = 80, bottomEdgePx = 80))
    }

    @Test
    fun foldableEffectiveOrientationAndRotateButtonLabelStaySynced() {
        assertFalse(MobilePlaybackPolicy.effectiveLandscape(osLandscape = false, softRotate90 = false))
        assertEquals("横屏", MobilePlaybackPolicy.rotateButtonLabel(false))

        assertTrue(MobilePlaybackPolicy.effectiveLandscape(osLandscape = false, softRotate90 = true))
        assertEquals("竖屏", MobilePlaybackPolicy.rotateButtonLabel(true))

        assertTrue(MobilePlaybackPolicy.effectiveLandscape(osLandscape = true, softRotate90 = false))
        assertEquals("竖屏", MobilePlaybackPolicy.rotateButtonLabel(true))

        assertFalse(MobilePlaybackPolicy.effectiveLandscape(osLandscape = true, softRotate90 = true))
        assertEquals("横屏", MobilePlaybackPolicy.rotateButtonLabel(false))
    }

    @Test
    fun videoContentTopPxHugsActualVideoFrameInsideLetterbox() {
        // 16:9 landscape video in 1080x2400 portrait -> rendered 1080x607.5 -> top = 896
        assertEquals(
            896,
            MobilePlaybackPolicy.videoContentTopPx(1080, 2400, 1920, 1080, 1f, fitMode = true, videoRotationDeg = 0),
        )
        // 9:16 vertical short drama in 1080x2400 portrait -> rendered 1080x1920 -> top = 240
        assertEquals(
            240,
            MobilePlaybackPolicy.videoContentTopPx(1080, 2400, 1080, 1920, 1f, fitMode = true, videoRotationDeg = 0),
        )
        // ZOOM / FILL fills stage height -> top = 0
        assertEquals(
            0,
            MobilePlaybackPolicy.videoContentTopPx(1080, 2400, 1920, 1080, 1f, fitMode = false, videoRotationDeg = 0),
        )
        // 16:9 in 2400x1080 wide landscape -> pillarboxed, touches top -> top = 0
        assertEquals(
            0,
            MobilePlaybackPolicy.videoContentTopPx(2400, 1080, 1920, 1080, 1f, fitMode = true, videoRotationDeg = 0),
        )
        // Rotated 90° swaps 1080x1920 into 16:9 landscape inside portrait -> top = 896
        assertEquals(
            896,
            MobilePlaybackPolicy.videoContentTopPx(1080, 2400, 1080, 1920, 1f, fitMode = true, videoRotationDeg = 90),
        )
    }
}
