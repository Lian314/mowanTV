package com.mowanduanju.mobile

import com.mowanduanju.core.DeviceRegister
import com.mowanduanju.core.PlaybackDeviceSession

internal fun testPlaybackDeviceSession() = PlaybackDeviceSession {
    DeviceRegister.Registered("333", "444")
}
