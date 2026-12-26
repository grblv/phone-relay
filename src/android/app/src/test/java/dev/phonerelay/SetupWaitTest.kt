package dev.phonerelay

import android.Manifest
import android.view.View
import android.widget.Button
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/** The browser step against an in-process receiver that is slow, or still waits for the browser. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SetupWaitTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun enroll() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION", Manifest.permission.CAMERA)
        SoftwareKeyStore.install()
        pairBrowsers(context, emptyMap())
    }

    @Test
    fun theSavedStepShowsWhileTheReceiverHasNotAnsweredAndItsButtonIsNotIgnored() {
        val receiver = ReceiverConnections.current!!
        val answer = CountDownLatch(1)
        ReceiverConnections.current = { path, body ->
            answer.await()
            receiver(path, body)
        }
        val controller = Robolectric.buildActivity(SetupActivity::class.java).setup()
        try {
            val guide = controller.get()
            waitFor("step 2") { guide.said(R.id.setup_title) == "Pair a browser" }
            assertEquals("Scan code", guide.said(R.id.setup_primary))
            guide.findViewById<Button>(R.id.setup_primary).performClick()
            answer.countDown()
            waitFor("the camera") { guide.findViewById<View>(R.id.setup_camera).visibility == View.VISIBLE }
        } finally {
            answer.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun rotatingThePhoneKeepsWaitingForAnAddedBrowserUntilItsApprovalEnds() {
        PairingIdentityStore(context).run { save(read()!!.put("lastRequest", "request")) }
        val receiver = ReceiverConnections.current!!
        var request = "approved"
        ReceiverConnections.current = { path, body ->
            if (path == "/api/mirroring/pairings/request") {
                JSONObject().put("requestId", "request").put("status", request)
            } else {
                receiver(path, body)
            }
        }
        val waiting = context.getString(R.string.setup_pair_waiting)
        val controller = Robolectric.buildActivity(SetupActivity::class.java, SetupActivity.pairBrowser(context)).setup()
        try {
            waitFor("the browser step") { controller.get().said(R.id.setup_primary) == "Scan code" }
            // As after an approval, which needs a camera.
            @Suppress("UNCHECKED_CAST")
            val status =
                SetupActivity::class.java.getDeclaredField("status").apply { isAccessible = true }.get(controller.get())
                    as MutableStateFlow<SetupStatus?>
            status.value = SetupStatus(SetupPhase.AWAIT_BROWSER, "https://$RECEIVER_HOST")
            waitFor("the wait") { controller.get().said(R.id.setup_text) == waiting }

            controller.recreate()
            waitFor("the wait after rotating") { controller.get().said(R.id.setup_text) == waiting }
            // Again before anything was read.
            controller.recreate()
            waitFor("the wait after rotating again") { controller.get().said(R.id.setup_text) == waiting }

            request = "cancelled"
            controller.pause().resume()
            waitFor("the end of the wait") {
                shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
                controller.get().said(R.id.setup_problem) == context.getString(R.string.setup_pair_unfinished)
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
