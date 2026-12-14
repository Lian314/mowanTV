// SPDX-License-Identifier: GPL-3.0-only
package com.mowanduanju.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundPlaybackPolicyTest {
    @Test
    fun viewingPreferencesDefaultAndDecodeBackgroundAudio() {
        assertTrue(ViewingPreferences.decode(emptyMap<String, Any?>()).backgroundAudio)
        assertTrue(ViewingPreferences.decode(mapOf("backgroundAudio" to true)).backgroundAudio)
        assertFalse(ViewingPreferences.decode(mapOf("backgroundAudio" to false)).backgroundAudio)
    }

    @Test
    fun continueInBackgroundRequiresEnabledPlayingPlayer() {
        assertTrue(
            BackgroundPlaybackPolicy.shouldContinueInBackground(
                enabled = true,
                screen = "player",
                hasMedia = true,
                pausedByUser = false,
                playError = false,
            )
        )
        assertFalse(
            BackgroundPlaybackPolicy.shouldContinueInBackground(
                enabled = false,
                screen = "player",
                hasMedia = true,
                pausedByUser = false,
                playError = false,
            )
        )
        assertFalse(
            BackgroundPlaybackPolicy.shouldContinueInBackground(
                enabled = true,
                screen = "detail",
                hasMedia = true,
                pausedByUser = false,
                playError = false,
            )
        )
        assertFalse(
            BackgroundPlaybackPolicy.shouldContinueInBackground(
                enabled = true,
                screen = "player",
                hasMedia = false,
                pausedByUser = false,
                playError = false,
            )
        )
        assertFalse(
            BackgroundPlaybackPolicy.shouldContinueInBackground(
                enabled = true,
                screen = "player",
                hasMedia = true,
                pausedByUser = true,
                playError = false,
            )
        )
        assertFalse(
            BackgroundPlaybackPolicy.shouldContinueInBackground(
                enabled = true,
                screen = "player",
                hasMedia = true,
                pausedByUser = false,
                playError = true,
            )
        )
    }

    @Test
    fun foregroundServiceRunsOnlyWhileBackgroundedAndActive() {
        assertTrue(BackgroundPlaybackPolicy.shouldRunForegroundService(foreground = false, backgroundPlaybackActive = true))
        assertFalse(BackgroundPlaybackPolicy.shouldRunForegroundService(foreground = true, backgroundPlaybackActive = true))
        assertFalse(BackgroundPlaybackPolicy.shouldRunForegroundService(foreground = false, backgroundPlaybackActive = false))
    }
}
