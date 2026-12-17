package dev.phonerelay

import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BrowserConfirmationSchedulingTest {
    @Test
    fun eachAcknowledgedApprovalStartsOneImmediateNetworkConstrainedCheckThatReplacesTheLast() {
        val context = RuntimeEnvironment.getApplication()
        // Workers never run here; this covers scheduling only.
        WorkManager.initialize(context, Configuration.Builder().setExecutor {}.build())
        repeat(3) { BrowserConfirmationWorker.enqueue(context) }
        val work =
            WorkManager.getInstance(context).getWorkInfosForUniqueWork("browser-pairing-confirmation")
                .get(10, TimeUnit.SECONDS)
        val pending = work.filter { !it.state.isFinished }
        assertEquals(1, pending.size)
        assertEquals(NetworkType.CONNECTED, pending.single().constraints.requiredNetworkType)
        assertEquals(0, pending.single().initialDelayMillis)
    }
}
