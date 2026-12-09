package com.mowanduanju.mobile

import android.graphics.Bitmap
import android.graphics.Canvas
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
    fun launcherAndBrandResourcesRenderCleanly() {
        val app = RuntimeEnvironment.getApplication()
        val info = app.packageManager.getApplicationInfo(app.packageName, 0)
        val icon = app.resources.getDrawable(info.icon, app.theme)
        assertTrue(icon is BitmapDrawable)
        assertTrue(icon.intrinsicWidth > 0 && icon.intrinsicHeight > 0)

        assertNotNull(app.resources.getDrawable(R.drawable.brand_mark, app.theme))
        assertNotNull(app.resources.getDrawable(R.drawable.brand_title_ink_dark, app.theme))
        assertNotNull(app.resources.getDrawable(R.drawable.brand_title_ink_light, app.theme))

        for (size in listOf(48, 96, 192)) {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            icon.setBounds(0, 0, size, size)
            icon.draw(Canvas(bitmap))
            bitmap.recycle()
        }
    }
}
