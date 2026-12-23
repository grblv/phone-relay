package dev.phonerelay

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceivedTextsTest {
    private val store =
        object : NotificationPublicationStore {
            var saved: JSONObject? = null

            override fun read() = saved?.let { JSONObject(it.toString()) }

            override fun write(value: JSONObject) {
                saved = JSONObject(value.toString())
            }
        }
    private val day = 24 * 3_600_000L
    private var now = day
    private val texts get() = ReceivedTexts(store) { now }

    private fun add(
        id: String,
        browserId: String = "laptop",
    ) = texts.add(ReceivedText(id, " text $id\n", browserId, now))

    private fun ids() = texts.current().map { it.id }

    @Test
    fun receivedTextsSurviveARestartExactlyAsSentNewestFirst() {
        add("a")
        now++
        add("b")
        assertEquals(listOf("b", "a"), ids())
        assertEquals(ReceivedText("a", " text a\n", "laptop", day), texts.current().last())
    }

    @Test
    fun aTextIsKeptForADayFromWhenItWasSent() {
        add("a")
        now += day - 1
        assertEquals(listOf("a"), ids())
        now++
        assertEquals(emptyList<String>(), ids())
    }

    @Test
    fun anExpiredTextIsAlsoErasedFromTheStore() {
        add("a")
        now += day
        texts.keepFor(setOf("laptop"))
        assertFalse(store.saved.toString().contains("text a"))
    }

    @Test
    fun aRemovedTextIsStillKnownSoItCannotComeBack() {
        add("a")
        texts.remove("a")
        assertEquals(emptyList<String>(), ids())
        assertTrue(texts.knows("a"))
        assertFalse(store.saved.toString().contains("text a"))
    }

    @Test
    fun aTwentyFirstTextDropsTheOldestWhichStaysKnown() {
        for (index in 1..21) {
            now++
            add("$index")
        }
        assertEquals((21 downTo 2).map { "$it" }, ids())
        assertTrue(texts.knows("1"))
        assertFalse(store.saved.toString().contains(" text 1\\n"))
    }

    @Test
    fun textsFromABrowserThatIsNoLongerPairedAreDeleted() {
        add("a", "laptop")
        add("b", "desktop")
        texts.keepFor(setOf("desktop"))
        assertEquals(listOf("b"), ids())
    }
}
