package dev.phonerelay

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Saved connection-check state, over real preferences. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RegistrationStateStoreTest {
    private val context = RuntimeEnvironment.getApplication()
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
    fun aSavedReceiptStillCountsAfterARestart() =
        runBlocking {
            assertEquals(ConnectionStatus.Registered, checker.check(ConnectionCheck.APP_OPEN))

            val restarted = checker
            assertEquals(ConnectionStatus.Registered, restarted.status.value)
            assertEquals(listOf("owner"), confirmations)
        }
}
