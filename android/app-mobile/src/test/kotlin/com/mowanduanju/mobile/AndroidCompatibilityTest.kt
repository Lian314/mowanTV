package com.mowanduanju.mobile

import android.os.Build
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 26], qualifiers = "port")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class AndroidCompatibilityTest {
    @Test
    fun mainActivityCreatesAndClosesOnSupportedSystems() {
        assertTrue(Build.VERSION.SDK_INT in listOf(23, 26))
        val controller =
            Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        try {
            val content = controller.get().findViewById<FrameLayout>(android.R.id.content)
            assertTrue(content.childCount > 0)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
