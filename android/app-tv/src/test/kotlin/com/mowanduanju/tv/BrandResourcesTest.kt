package com.mowanduanju.tv

import android.graphics.drawable.BitmapDrawable
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 33], qualifiers = "mdpi")
class BrandResourcesTest {
    @Test
    fun tvLauncherIconAndLeanbackBannerLoadCleanly() {
        val app = RuntimeEnvironment.getApplication()
        val info = app.packageManager.getApplicationInfo(app.packageName, 0)
        val icon = app.resources.getDrawable(info.icon, app.theme)
        assertTrue(icon is BitmapDrawable)
        assertTrue(icon.intrinsicWidth > 0 && icon.intrinsicHeight > 0)

        val banner = app.resources.getDrawable(info.banner, app.theme)
        assertTrue(banner is BitmapDrawable)
        assertTrue(banner.intrinsicWidth > banner.intrinsicHeight)

        assertNotNull(app.resources.getDrawable(R.drawable.brand_mark, app.theme))
        assertNotNull(app.resources.getDrawable(R.drawable.brand_title_ink_dark, app.theme))
        assertNotNull(app.resources.getDrawable(R.drawable.brand_title_ink_light, app.theme))
    }
}
