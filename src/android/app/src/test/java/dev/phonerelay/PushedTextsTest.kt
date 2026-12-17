package dev.phonerelay

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PushedTextsTest {
    private val store =
        object : NotificationPublicationStore {
            var saved: JSONObject? = null

            override fun read() = saved?.let { JSONObject(it.toString()) }

            override fun write(value: JSONObject) {
                saved = JSONObject(value.toString())
            }
        }
    private var now = 1_000_000L
    private val texts = PushedTexts(store) { now }

    private fun PushedTexts.bodies() = current().map { it.text }

    @Test
    fun pushedTextsSurviveARestartExactlyAsWrittenNewestFirst() {
        texts.push("  first\n")
        now++
        texts.push("second 😀")
        val restarted = PushedTexts(store) { now }
        assertEquals(listOf("second 😀", "  first\n"), restarted.bodies())
        assertEquals(listOf(1_000_001L, 1_000_000L), restarted.current().map { it.pushedAt })
    }

    @Test
    fun anIdLooksLikeANotificationsSoTheReceiverCannotTellThemApart() {
        texts.push("same")
        texts.push("same")
        val ids = texts.current().map { it.id }
        assertEquals(2, ids.distinct().size)
        assertTrue(ids.all { Regex("[0-9a-f]{64}").matches(it) })
    }

    @Test
    fun theLimitCountsCharactersNotUtf16UnitsAndRefusesRatherThanCuts() {
        texts.push("😀".repeat(16_000))
        assertThrows(IllegalArgumentException::class.java) { texts.push("a".repeat(16_001)) }
        assertThrows(IllegalArgumentException::class.java) { texts.push(" \n") }
        assertEquals(listOf("😀".repeat(16_000)), texts.bodies())
    }

    @Test
    fun aTwentyFirstPushDropsTheOldest() {
        for (index in 1..21) {
            now++
            texts.push("text $index")
        }
        assertEquals((21 downTo 2).map { "text $it" }, texts.bodies())
    }

    @Test
    fun aTextIsGoneADayAfterItsPushAndTheNextSyncErasesItFromStorage() {
        texts.push("old")
        now += 86_399_999
        assertEquals(listOf("old"), texts.bodies())
        now++
        assertEquals(emptyList<String>(), texts.bodies())
        texts.synced(emptySet())
        assertTrue("old" !in store.saved.toString())
    }

    @Test
    fun removingATextLeavesTheOthers() {
        texts.push("keep")
        texts.push("remove")
        texts.remove(texts.current().single { it.text == "remove" }.id)
        assertEquals(listOf("keep"), texts.bodies())
    }

    @Test
    fun aTextKeepsItsBrowserAcrossARestartAndASync() {
        texts.push("all")
        now++
        texts.push("one", "laptop")
        texts.synced(texts.current().map { it.id }.toSet())
        assertEquals(listOf("laptop", null), PushedTexts(store) { now }.current().map { it.browserId })
    }

    @Test
    fun aTextSavedBeforeBrowsersCouldBeChosenGoesToAll() {
        store.saved =
            JSONObject("""{"texts":[{"id":"old","text":"Buy milk","pushedAt":1000000,"synced":true}]}""")
        assertEquals(PushedText("old", "Buy milk", 1_000_000, synced = true, browserId = null), texts.current().single())
    }

    @Test
    fun onlyTheTextsForABrowserNoLongerPairedAreErased() {
        texts.push("all")
        texts.push("kept", "laptop")
        texts.push("revoked", "desktop")
        texts.keepFor(setOf("laptop"))
        assertEquals(setOf("all", "kept"), texts.bodies().toSet())
        assertTrue("revoked" !in store.saved.toString())
    }

    @Test
    fun aTextIsSyncedOnlyWhileTheLastAcceptedSyncHeldIt() {
        texts.push("first")
        val first = texts.current().single().id
        assertEquals(listOf(false), texts.current().map { it.synced })
        texts.synced(setOf(first))
        now++
        texts.push("second")
        assertEquals(listOf(false, true), texts.current().map { it.synced })
        texts.synced(emptySet())
        assertEquals(listOf(false, false), texts.current().map { it.synced })
    }
}
