package dev.phonerelay

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Base64
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotificationAppIconsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val packages = context.packageManager

    private fun install(
        name: String,
        updated: Long,
        icon: Drawable,
    ) {
        shadowOf(packages).installPackage(
            PackageInfo().apply {
                packageName = name
                lastUpdateTime = updated
                applicationInfo = ApplicationInfo().apply { packageName = name }
            },
        )
        shadowOf(packages).setApplicationIcon(name, icon)
    }

    private fun bitmap(icon: String): Bitmap {
        val bytes = Base64.getDecoder().decode(icon)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    @Test
    fun anAppsIconIsA48PixelPngWithinTheCap() {
        install("com.example.chat", 1, ColorDrawable(Color.RED))
        val icon = NotificationAppIcons(packages).icon("com.example.chat")
        val bytes = Base64.getDecoder().decode(icon)
        assertArrayEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a), bytes.copyOf(8))
        assertTrue(bytes.size <= NotificationAppIcons.MAX_BYTES)
        val drawn = bitmap(icon)
        assertEquals(48, drawn.width)
        assertEquals(48, drawn.height)
        assertEquals(Color.RED, drawn.getPixel(24, 24))
    }

    @Test
    fun anAdaptiveIconIsDrawnInsideItsMask() {
        install("com.example.maps", 1, AdaptiveIconDrawable(ColorDrawable(Color.BLUE), ColorDrawable(Color.BLUE)))
        val drawn = bitmap(NotificationAppIcons(packages).icon("com.example.maps"))
        assertEquals(Color.BLUE, drawn.getPixel(24, 24))
        assertEquals(0, Color.alpha(drawn.getPixel(0, 0)))
    }

    @Test
    fun anAppThatIsNotInstalledHasNoIcon() {
        assertEquals("", NotificationAppIcons(packages).icon("com.example.missing"))
    }

    @Test
    fun anIconLargerThanTheCapIsLeftOut() {
        val random = Random(5)
        val noise =
            Bitmap.createBitmap(IntArray(48 * 48) { random.nextInt() or (0xff shl 24) }, 48, 48, Bitmap.Config.ARGB_8888)
        install("com.example.noise", 1, BitmapDrawable(context.resources, noise))
        assertEquals("", NotificationAppIcons(packages).icon("com.example.noise"))
    }

    @Test
    fun anIconIsDrawnOnceUntilItsAppIsUpdated() {
        val icons = NotificationAppIcons(packages)
        install("com.example.mail", 1, ColorDrawable(Color.RED))
        val first = icons.icon("com.example.mail")
        shadowOf(packages).setApplicationIcon("com.example.mail", ColorDrawable(Color.GREEN))
        assertEquals(first, icons.icon("com.example.mail"))
        install("com.example.mail", 2, ColorDrawable(Color.GREEN))
        assertEquals(Color.GREEN, bitmap(icons.icon("com.example.mail")).getPixel(24, 24))
    }
}
