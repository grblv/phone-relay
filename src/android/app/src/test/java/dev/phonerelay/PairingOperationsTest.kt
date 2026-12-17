package dev.phonerelay

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class PairingOperationsTest {
    @Test
    fun aScanArrivingWhileTheScreenIsStillLoadingRunsAfterItInsteadOfBeingDropped() =
        runBlocking {
            val ran = mutableListOf<String>()
            val loading = CompletableDeferred<Unit>()
            val operations = PairingOperations(this) { ran += "failed" }

            operations.runIfIdle {
                loading.await()
                ran += "loaded"
            }
            operations.runAfterCurrent { ran += "scan" }
            yield()
            assertEquals(emptyList<String>(), ran)

            loading.complete(Unit)
            operations.runAfterCurrent { ran += "second scan" }
            yieldUntil { ran.size == 3 }
            assertEquals(listOf("loaded", "scan", "second scan"), ran)
        }

    @Test
    fun aTapWhileAnOperationRunsIsIgnoredSoAButtonCannotSubmitTwice() =
        runBlocking {
            val ran = mutableListOf<String>()
            val approving = CompletableDeferred<Unit>()
            val operations = PairingOperations(this) { ran += "failed" }

            operations.runIfIdle {
                approving.await()
                ran += "approve"
            }
            operations.runIfIdle { ran += "approve again" }
            approving.complete(Unit)
            yieldUntil { ran.isNotEmpty() }
            operations.runIfIdle { ran += "later tap" }
            yieldUntil { ran.size == 2 }
            assertEquals(listOf("approve", "later tap"), ran)
        }

    @Test
    fun aFailedOperationReportsOnceAndAQueuedScanStillRuns() =
        runBlocking {
            val ran = mutableListOf<String>()
            val operations = PairingOperations(this) { ran += "failed" }

            operations.runIfIdle { error("synthetic failure") }
            operations.runAfterCurrent { ran += "scan" }
            yieldUntil { ran.size == 2 }
            assertEquals(listOf("failed", "scan"), ran)
        }

    private suspend fun yieldUntil(done: () -> Boolean) {
        repeat(100) {
            if (done()) return
            yield()
        }
    }
}
