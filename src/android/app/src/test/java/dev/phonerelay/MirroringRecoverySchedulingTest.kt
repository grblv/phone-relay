package dev.phonerelay

import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MirroringRecoverySchedulingTest {
    @Test
    fun renewalAndSourceBurstsUseIndependentConflatedNetworkConstrainedContentFreeWork() {
        val context = RuntimeEnvironment.getApplication()
        WorkManager.initialize(context, Configuration.Builder().build())
        repeat(3) { MirroringRecoveryWorker.scheduleRenewal(context) }
        val renewal =
            WorkManager.getInstance(context).getWorkInfosForUniqueWork("notification-mirroring-renewal")
                .get(10, TimeUnit.SECONDS).filter { !it.state.isFinished }
        assertEquals(1, renewal.size)
        assertEquals(TimeUnit.HOURS.toMillis(12), renewal.single().periodicityInfo?.repeatIntervalMillis)
        assertEquals(NetworkType.CONNECTED, renewal.single().constraints.requiredNetworkType)
        assertEquals(0, renewal.single().outputData.keyValueMap.size)
        repeat(20) { MirroringRecoveryWorker.enqueue(context) }
        val work =
            WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork("notification-mirroring-recovery").get(10, TimeUnit.SECONDS)
        val pending = work.filter { !it.state.isFinished }
        assertEquals(1, pending.size)
        assertEquals(WorkInfo.State.ENQUEUED, pending.single().state)
        assertEquals(0, pending.single().outputData.keyValueMap.size)
        assertEquals(NetworkType.CONNECTED, pending.single().constraints.requiredNetworkType)
        assertTrue(pending.single().initialDelayMillis >= 30_000)
    }
}
