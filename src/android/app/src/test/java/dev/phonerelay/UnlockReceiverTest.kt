package dev.phonerelay

import android.content.Context
import android.content.Intent
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class UnlockReceiverTest {
    @Test
    fun unlockBroadcastsSentBySystemUiReachTheRuntime() {
        val context = RuntimeEnvironment.getApplication()
        var unlocks = 0
        MirroringRuntime.registerUnlockReceiver(context) { unlocks++ }
        val registration = shadowOf(context).registeredReceivers.single { it.intentFilter.hasAction(Intent.ACTION_USER_PRESENT) }
        // Android delivers SystemUI's USER_PRESENT only to receivers that accept broadcasts from other apps.
        assertEquals(
            Context.RECEIVER_EXPORTED,
            registration.flags and (Context.RECEIVER_EXPORTED or Context.RECEIVER_NOT_EXPORTED),
        )
        for (action in listOf(Intent.ACTION_USER_PRESENT, Intent.ACTION_USER_UNLOCKED)) {
            context.sendBroadcast(Intent(action))
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(2, unlocks)
    }
}
