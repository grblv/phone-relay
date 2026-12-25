package dev.phonerelay

import android.widget.Button
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** One test per class: the connection checker is process-wide and keeps the first test's application. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SetupIndicatorTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun whileTheReceiverAnswersTheDotsMoveAndTheButtonIsOff() {
        WorkManager.initialize(context, Configuration.Builder().build())
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        SoftwareKeyStore.install()
        pairBrowsers(context, emptyMap())
        val controller = Robolectric.buildActivity(SetupActivity::class.java).setup()
        try {
            val guide = controller.get()
            waitFor("step 2") { guide.said(R.id.setup_title) == "Pair a browser" }
            // As after a scan, which needs a camera.
            val operations =
                SetupActivity::class.java.getDeclaredField("operations").apply { isAccessible = true }.get(guide) as PairingOperations
            val links = guide.findViewById<SetupLinks>(R.id.setup_links)
            val scan = guide.findViewById<Button>(R.id.setup_primary)
            val answer = CompletableDeferred<Unit>()
            operations.runIfIdle { answer.await() }
            waitFor("the dots") { links.moving }
            assertFalse(scan.isEnabled)
            answer.complete(Unit)
            waitFor("the button") { scan.isEnabled }
            assertFalse(links.moving)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
