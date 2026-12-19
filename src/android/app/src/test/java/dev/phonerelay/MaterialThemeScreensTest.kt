package dev.phonerelay

import android.app.Activity
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
import com.google.android.material.color.MaterialColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Every screen opens under the Night Line Material 3 theme with no text above 15 sp, except the home screen's
 * Phone Relay name, which stands out above its buttons; the pairing screens stay secure.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MaterialThemeScreensTest {
    @Test
    fun everyScreenOpensUnderTheNightLineThemeWithSmallTextAndThePairingScreensStaySecure() {
        val context = RuntimeEnvironment.getApplication()
        try {
            WorkManager.getInstance(context)
        } catch (_: IllegalStateException) {
            WorkManager.initialize(context, Configuration.Builder().build())
        }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        saveIdentity(context, enrolled = false)
        val screens: Map<Class<out Activity>, Boolean> =
            mapOf(
                MainActivity::class.java to false,
                PhoneConnectionActivity::class.java to false,
                MirroringActivity::class.java to false,
                MirroringAppsActivity::class.java to false,
                SetupActivity::class.java to true,
                PairedBrowsersActivity::class.java to true,
            )
        for ((screen, secure) in screens) {
            val controller = Robolectric.buildActivity(screen).setup()
            try {
                val activity = controller.get()
                shadowOf(android.os.Looper.getMainLooper()).idle()
                assertEquals(
                    screen.simpleName,
                    context.getColor(R.color.relay_accent),
                    MaterialColors.getColor(activity, androidx.appcompat.R.attr.colorPrimary, 0),
                )
                // The system bars show the page, not the primary colour Material 3 would give them:
                // either the page colour or transparent over it (MainActivity draws edge to edge).
                val page = setOf(context.getColor(R.color.relay_background), android.graphics.Color.TRANSPARENT)
                assertTrue("${screen.simpleName} status bar", activity.window.statusBarColor in page)
                assertTrue("${screen.simpleName} navigation bar", activity.window.navigationBarColor in page)
                val limit = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f, activity.resources.displayMetrics)
                for (text in texts(activity.window.decorView).filter { it.id != R.id.home_brand }) {
                    val name = runCatching { activity.resources.getResourceEntryName(text.id) }.getOrElse { text.text.toString() }
                    assertTrue("${screen.simpleName} $name: ${text.textSize}px", text.textSize <= limit + 0.01f)
                }
                assertEquals(
                    screen.simpleName,
                    secure,
                    activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0,
                )
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }

    /** The text views on screen; hidden ones, such as a text field's unused prefix, are left out. */
    private fun texts(view: View): List<TextView> =
        when {
            view.visibility != View.VISIBLE -> emptyList()
            view is TextView -> listOf(view)
            view is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
            else -> emptyList()
        }
}
