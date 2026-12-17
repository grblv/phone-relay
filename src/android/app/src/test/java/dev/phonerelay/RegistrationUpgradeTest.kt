package dev.phonerelay

import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Saved connection-check state across upgrades from the signed-in and push-registration apps, over real preferences. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RegistrationUpgradeTest {
    private val context = RuntimeEnvironment.getApplication()
    private val preferences = context.getSharedPreferences("connection-check", Context.MODE_PRIVATE)
    private val confirmations = mutableListOf<String>()
    private val checker
        get() =
            RegistrationChecker(
                object : RegistrationGateway {
                    override suspend fun currentOwner() = "owner"

                    override suspend fun confirm(owner: String) {
                        confirmations += owner
                    }
                },
                RegistrationStateStore(context),
                object : ConnectionAlerts {
                    override fun show(problem: ConnectionProblem) = true

                    override fun clear() = Unit
                },
            )

    @Test
    fun aReceiptFromTheFirebaseBackendIsNotReusedSoTheFirstCheckConfirmsWithTheReceiver() =
        runBlocking {
            // As the signed-in app left it: Firebase acknowledged push revision 4 for this owner.
            preferences.edit()
                .putString("expectedUser", "owner").putLong("generation", 3)
                .putString("receiptUser", "owner").putLong("receiptRevision", 4)
                .putLong("validatedAt", 1_800_000_000_000).putBoolean("requiresSignIn", false).commit()

            val checker = checker
            assertEquals(ConnectionStatus.Unregistered, checker.status.value)
            assertEquals(ConnectionStatus.Registered, checker.check(ConnectionCheck.APP_OPEN))
            assertEquals(listOf("owner"), confirmations)
            assertEquals("owner", RegistrationStateStore(context).read().expectedOwner)
        }

    @Test
    fun aPushRegistrationReceiptStillCountsAndItsRevisionIsDropped() =
        runBlocking {
            // As the push-registration app left it: the receiver acknowledged push revision 4 for this owner.
            preferences.edit()
                .putString("expectedUser", "owner").putLong("generation", 3)
                .putString("receiverReceiptOwner", "owner").putLong("receiverReceiptRevision", 4).commit()

            val checker = checker
            assertEquals(ConnectionStatus.Registered, checker.status.value)
            assertEquals(ConnectionStatus.Registered, checker.check(ConnectionCheck.APP_OPEN))
            assertEquals(listOf("owner"), confirmations)
            assertFalse(preferences.contains("receiverReceiptRevision"))
        }
}
