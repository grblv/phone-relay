package dev.phonerelay

import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.CountDownLatch

/** One test per class: the mirroring runtime is process-wide and keeps the first test's application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RevokeIndicatorTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun aRevokeMovesWhileTheReceiverIsAskedAndStandsStillOnceThatFailed() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        SoftwareKeyStore.install()
        pairBrowsers(context, mapOf("laptop" to "Work laptop"))
        val receiver = ReceiverConnections.current!!
        val controller = Robolectric.buildActivity(PairedBrowsersActivity::class.java).setup()
        val answer = CountDownLatch(1)
        try {
            val card = controller.get().findViewById<StatusCard>(R.id.browsers_status)
            val rows = controller.get().findViewById<ViewGroup>(R.id.browsers_rows)
            val pending = context.getString(R.string.browsers_status_pending)

            fun headline() = card.findViewById<TextView>(R.id.status_headline).text.toString()

            fun moves() = shadowOf(card.findViewById<ImageView>(R.id.status_icon).drawable).createdFromResId == R.drawable.ic_loading
            waitFor("the browser") { rows.childCount == 1 && !moves() }
            ReceiverConnections.current = { path, body ->
                answer.await()
                receiver(path, body)
            }
            rows.getChildAt(0).findViewById<Button>(R.id.browser_revoke).performClick()
            ShadowDialog.getLatestDialog().findViewById<Button>(R.id.confirm_yes).performClick()
            waitFor("the revoke") { headline() == pending }
            assertTrue(moves())

            // This receiver takes no revocation, and nothing on the screen tries again by itself.
            answer.countDown()
            waitFor("the failure") { !moves() }
            assertEquals(pending, headline())
        } finally {
            answer.countDown()
            controller.pause().stop().destroy()
        }
    }
}
