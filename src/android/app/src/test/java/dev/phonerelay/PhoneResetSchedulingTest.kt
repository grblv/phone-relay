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
class PhoneResetSchedulingTest {
    @Test
    fun repeatedTriggersKeepTheSameNetworkConstrainedContentFreeResetWork() {
        val context = RuntimeEnvironment.getApplication()
        WorkManager.initialize(context, Configuration.Builder().build())
        PhoneResetWorker.enqueue(context)
        val work = WorkManager.getInstance(context)
        val original = work.getWorkInfosForUniqueWork("phone-security-reset").get(10, TimeUnit.SECONDS).single()
        repeat(20) { PhoneResetWorker.enqueue(context) }
        val pending = work.getWorkInfosForUniqueWork("phone-security-reset").get(10, TimeUnit.SECONDS).filter { !it.state.isFinished }
        assertEquals(listOf(original.id), pending.map { it.id })
        assertEquals(NetworkType.CONNECTED, pending.single().constraints.requiredNetworkType)
        assertEquals(0, pending.single().outputData.keyValueMap.size)
    }
}
