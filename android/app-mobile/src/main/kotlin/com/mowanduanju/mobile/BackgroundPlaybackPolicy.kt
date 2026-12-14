// SPDX-License-Identifier: GPL-3.0-only
package com.mowanduanju.mobile

/** Pure decision logic for mobile background audio playback lifecycle and foreground service state. */
internal object BackgroundPlaybackPolicy {
    fun shouldContinueInBackground(
        enabled: Boolean,
        screen: String,
        hasMedia: Boolean,
        pausedByUser: Boolean,
        playError: Boolean,
    ): Boolean = enabled && screen == "player" && hasMedia && !pausedByUser && !playError

    fun shouldRunForegroundService(
        foreground: Boolean,
        backgroundPlaybackActive: Boolean,
    ): Boolean = !foreground && backgroundPlaybackActive
}
