package dev.phonerelay

import android.app.AlertDialog
import android.content.DialogInterface
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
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
class ConfirmedRevokeTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun aRevokeConfirmedDuringARefreshIsSavedEvenWhenTheScreenClosesBeforeTheReceiverAnswers() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        SoftwareKeyStore.install()
        pairBrowsers(context, mapOf("laptop" to "Work laptop", "desktop" to null))
        val receiver = ReceiverConnections.current!!
        val controller = Robolectric.buildActivity(PairedBrowsersActivity::class.java).setup()
        val answer = CountDownLatch(1)
        try {
            val rows = controller.get().findViewById<ViewGroup>(R.id.browsers_rows)
            waitFor("both browsers") { rows.childCount == 2 }
            val asked = CountDownLatch(1)
            ReceiverConnections.current = { path, body ->
                asked.countDown()
                answer.await()
                receiver(path, body)
            }
            controller.get().findViewById<Button>(R.id.browsers_refresh).performClick()
            waitFor("the refresh") { asked.count == 0L }
            val laptop =
                (0 until rows.childCount).map(rows::getChildAt).single {
                    it.findViewById<TextView>(R.id.setting_title).text.toString() == "Work laptop"
                }
            laptop.findViewById<Button>(R.id.browser_revoke).performClick()
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()
        } finally {
            controller.pause().stop().destroy()
            answer.countDown()
        }
        waitFor("the saved revoke") { EnrolledInstallation.of(PairingIdentityStore(context).read())!!.revoking == "laptop" }
    }
}
