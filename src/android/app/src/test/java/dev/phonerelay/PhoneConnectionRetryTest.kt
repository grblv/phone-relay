package dev.phonerelay

import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.work.Configuration
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.IOException

/** One test per class: the connection checker is process-wide and keeps the first test's application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PhoneConnectionRetryTest {
    private val context = RuntimeEnvironment.getApplication()
    private val failed = context.getString(R.string.home_phone_failed)
    private val checking = context.getString(R.string.home_phone_checking)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun tryAgainShowsTheCheckItStarts() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        saveIdentity(context, enrolled = true)
        ReceiverConnections.current = { _, _ -> throw IOException("Synthetic offline receiver") }
        RegistrationStateStore(context).update {
            it.copy(expectedOwner = "owner", problem = ConnectionProblem("HTTP 502", requiresSetup = false, retryable = true))
        }
        onThePhoneConnectionScreen()
        onTheHomeScreen()
    }

    private fun onThePhoneConnectionScreen() {
        val controller = Robolectric.buildActivity(PhoneConnectionActivity::class.java, Intent()).setup()
        try {
            idle()
            val card = controller.get().findViewById<StatusCard>(R.id.phone_connection_status)

            fun headline() = card.findViewById<TextView>(R.id.status_headline).text.toString()
            assertEquals(failed, headline())
            card.performClick()
            idle()
            whileBackgroundWaits {
                ShadowDialog.getLatestDialog().findViewById<Button>(R.id.status_details_action).performClick()
                idle()
                assertEquals(checking, headline())
                val icon = card.findViewById<ImageView>(R.id.status_icon)
                assertEquals(R.drawable.ic_loading, shadowOf(icon.drawable).createdFromResId)
            }
            waitFor("the answer") { headline() == failed }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun onTheHomeScreen() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val home = controller.get()
            val problem = home.findViewById<View>(R.id.chat_problem)
            val headline = home.findViewById<TextView>(R.id.chat_problem_headline)
            waitFor("the problem") { problem.visibility == View.VISIBLE && headline.text.toString() == failed }
            whileBackgroundWaits {
                // Ends the unseen check that opening the screen started.
                idle()
                home.findViewById<Button>(R.id.chat_problem_action).performClick()
                idle()
                assertEquals(View.GONE, problem.visibility)
                assertEquals(checking, home.findViewById<TextView>(R.id.chat_rest_headline).text.toString())
            }
            waitFor("the answer") { problem.visibility == View.VISIBLE }
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
