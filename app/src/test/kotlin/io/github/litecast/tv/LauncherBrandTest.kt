package io.github.litecast.tv

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.test.core.app.ApplicationProvider
import io.github.jqssun.airplay.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "xhdpi")
class LauncherBrandTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test @Config(sdk = [23])
    fun legacyLauncherAndRoundIconAreDensitySpecificBitmaps() {
        for (res in listOf(R.mipmap.ic_launcher, R.mipmap.ic_launcher_round)) {
            val icon = context.getDrawable(res) as BitmapDrawable
            assertEquals(96, icon.intrinsicWidth)
            assertEquals(96, icon.intrinsicHeight)
        }
    }

    @Test @Config(sdk = [35]) @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun installedIconsContainTheHomeMarkAndTvBannerIs320By180Dp() {
        val resources = context.resources
        val installed = context.packageManager.getApplicationInfo(context.packageName, 0)
        val pm = context.packageManager
        val icons = listOf(installed.loadIcon(pm), context.getDrawable(R.mipmap.ic_launcher_round)!!)
        for (icon in icons) {
            assertTrue(icon is AdaptiveIconDrawable)
            icon as AdaptiveIconDrawable
            assertNotNull(icon.monochrome)
            val pixels = rendered(icon, 128, 128)
            val ink = Color.rgb(0x8E, 0x99, 0xA4)
            assertTrue("Home mark missing or incorrectly scaled", pixels.count { it == ink } in 800..6500)
            assertFalse("Legacy green", pixels.any { Color.green(it) - Color.red(it) > 60 })
        }
        val banner = installed.loadBanner(pm)
        assertNotNull(banner)
        assertEquals((320 * resources.displayMetrics.density).toInt(), banner.intrinsicWidth)
        assertEquals((180 * resources.displayMetrics.density).toInt(), banner.intrinsicHeight)
        val pixels = rendered(banner, 320, 180)
        assertTrue(pixels.any { it == Color.rgb(0x8E, 0x99, 0xA4) })
        assertFalse(pixels.any { Color.green(it) - Color.red(it) > 60 })
    }

    private fun rendered(drawable: Drawable, w: Int, h: Int): IntArray {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(Canvas(bitmap))
        return IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
    }
}
