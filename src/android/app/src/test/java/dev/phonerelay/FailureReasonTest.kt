package dev.phonerelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException

class FailureReasonTest {
    @Test
    fun showsTheUnderlyingReasonForAnAggregateTaskFailure() {
        val failure =
            ExecutionException(
                "1 out of 2 underlying tasks failed",
                IllegalStateException("The receiver is not available yet."),
            )

        assertEquals("The receiver is not available yet.", failureReason(failure))
    }

    @Test
    fun unwrapsMultipleTaskLayersToExposeNetworkFailures() {
        val failure = CompletionException(ExecutionException(IOException("Unable to resolve receiver host")))

        assertEquals("Unable to resolve receiver host", failureReason(failure))
    }

    @Test
    fun namesTheReceiverStatusInsideTaskWrappers() {
        val failure = ExecutionException("1 out of 2 underlying tasks failed", ReceiverOperationRejected(403))

        assertEquals("Receiver rejected the operation [HTTP 403]", failureReason(failure))
    }

    @Test
    fun aPhoneTheReceiverNoLongerKnowsAsksToBeSetUpAgain() {
        val unknown = connectionProblem(ReceiverOperationRejected(401))
        assertTrue(unknown.requiresSetup)
        assertFalse(unknown.retryable)
        // A refused login is the owner's to fix, so the check keeps retrying.
        val login = connectionProblem(ReceiverOperationRejected(401, loginRefused = true))
        assertFalse(login.requiresSetup)
        assertTrue(login.retryable)
    }

    @Test
    fun preservesOperationContextAlongsideTheCause() {
        val failure = IllegalStateException("Could not read the receiver session", IOException("Connection reset"))

        assertEquals("Could not read the receiver session\nCaused by: Connection reset", failureReason(failure))
    }

    @Test
    fun identifiesFailuresWithoutAMessage() {
        assertEquals("IllegalStateException", failureReason(ExecutionException(IllegalStateException())))
    }

    @Test
    fun keepsTheMessageOfAWrapperWithNoCause() {
        assertEquals("Background task failed", failureReason(ExecutionException("Background task failed", null)))
    }

    @Test
    fun doesNotRepeatTheSameReasonAcrossLayers() {
        assertEquals("Connection reset", failureReason(IOException("Connection reset", IOException("Connection reset"))))
    }

    @Test
    fun handlesCyclicCauseChainsWithoutHanging() {
        val first = IllegalStateException("Registration interrupted")
        val second = IOException("Connection closed", first)
        first.initCause(second)

        assertEquals("Registration interrupted\nCaused by: Connection closed", failureReason(first))
    }
}
