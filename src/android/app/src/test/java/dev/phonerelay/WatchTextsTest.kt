package dev.phonerelay

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class WatchTextsTest {
    private var clock = 0L
    private val asked = mutableListOf<String?>()
    private val pauses = mutableListOf<Long>()
    private val synced = Channel<Unit>(Channel.CONFLATED)

    /** Answers each request with [answer], given how many were asked; the phone is in use for the first [usedFor]. */
    private fun watch(
        usedFor: Int,
        answer: suspend (Int) -> Collected,
    ) = runBlocking {
        withTimeout(5_000) {
            watchTexts(
                inUse = { asked.size < usedFor },
                pause = {
                    pauses.add(it)
                    clock += it
                },
                synced = synced,
                elapsed = { clock },
            ) { after ->
                asked.add(after)
                answer(asked.size)
            }
        }
    }

    /** Each answer takes [took] and may fail. */
    private fun watch(
        usedFor: Int,
        took: Long = 25_000,
        failures: Set<Int> = emptySet(),
    ) = watch(usedFor) {
        clock += took
        if (it in failures) throw IOException("Offline")
        Collected("v$it")
    }

    /** Holds a request until something ends it; ending it here means nothing else did. */
    private suspend fun held(version: String): Collected {
        withTimeoutOrNull(200) { awaitCancellation() }
        return Collected(version)
    }

    @Test
    fun aPhoneThatIsNotInUseAsksOnceAndDoesNotWait() {
        watch(usedFor = 0)
        assertEquals(listOf<String?>(null), asked)
        assertEquals(emptyList<Long>(), pauses)
    }

    @Test
    fun aPhoneInUseKeepsWaitingForTheNextChangeUntilItIsPutAway() {
        watch(usedFor = 3)
        assertEquals(listOf(null, "v1", "v2"), asked)
        assertEquals(emptyList<Long>(), pauses)
    }

    @Test
    fun quickAnswersAreSpacedOut() {
        watch(usedFor = 2, took = 100)
        assertEquals(listOf(2_900L), pauses)
    }

    @Test
    fun aFailureIsRetriedAfterAPauseFromTheStartAndOnlyWhileInUse() {
        watch(usedFor = 3, failures = setOf(2))
        assertEquals(listOf(null, "v1", null), asked)
        assertEquals(listOf(30_000L), pauses)
        asked.clear()
        watch(usedFor = 1, failures = setOf(1))
        assertEquals(1, asked.size)
    }

    @Test
    fun whatWaitsForASyncHoldsARequestAndIsListedAgainOnlyOnceASyncSucceeded() {
        val ended = CompletableDeferred<Unit>()
        watch(usedFor = 4) {
            when (it) {
                1 -> Collected("v1", awaitsSync = true)
                // Held without a sync: the list isn't asked for over and over.
                2 -> held("v1")
                3 -> {
                    synced.trySend(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        ended.complete(Unit)
                    }
                }
                else -> Collected("v1")
            }
        }
        assertEquals(listOf(null, "v1", "v1", null), asked)
        assertEquals(true, ended.isCompleted)
    }

    @Test
    fun aSyncThatFinishedBeforeTheNextRequestCountsToo() {
        watch(usedFor = 2) {
            synced.trySend(Unit)
            Collected("v1", awaitsSync = it == 1)
        }
        assertEquals(listOf<String?>(null, null), asked)
    }

    @Test
    fun aSyncReplacesARequestHeldForOverAMinuteWhichMayHaveLostItsConnection() {
        watch(usedFor = 3) {
            when (it) {
                1 -> Collected("v1")
                2 -> {
                    clock += 60_000
                    synced.trySend(Unit)
                    awaitCancellation()
                }
                else -> Collected("v2")
            }
        }
        assertEquals(listOf(null, "v1", "v1"), asked)
    }

    @Test
    fun aSyncLeavesAYoungerRequestAlone() {
        watch(usedFor = 3) {
            if (it != 2) return@watch Collected("v1")
            clock += 59_999
            synced.trySend(Unit)
            held("v2")
        }
        assertEquals(listOf(null, "v1", "v2"), asked)
    }
}
