package dev.phonerelay

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class WatchTextsTest {
    private var clock = 0L
    private val asked = mutableListOf<String?>()
    private val pauses = mutableListOf<Long>()

    /** Each answer takes [took] and may fail; the phone is in use for the first [usedFor] answers. */
    private fun watch(
        usedFor: Int,
        took: Long = 25_000,
        failures: Set<Int> = emptySet(),
    ) = runBlocking {
        watchTexts(
            inUse = { asked.size < usedFor },
            pause = {
                pauses.add(it)
                clock += it
            },
            elapsed = { clock },
        ) { after ->
            asked.add(after)
            clock += took
            if (asked.size in failures) throw IOException("Offline")
            "v${asked.size}"
        }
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
}
