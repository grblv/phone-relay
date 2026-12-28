package dev.phonerelay

import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.DirectEncrypter
import com.nimbusds.jose.util.Base64URL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/** Collects as a phone that is not in use does: without waiting for more. */
internal fun BrowserRequests.collectOnce() {
    var failed: Exception? = null
    runBlocking { watch(inUse = { false }, pause = {}, collected = { failed = it }) }
    failed?.let { throw it }
}

/** With Robolectric for Android's own JSON parser: the desktop library's has a depth limit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BrowserRequestsTest {
    private val now = 1_800_000_000_000L
    private val keys = mapOf("laptop" to ByteArray(32) { 1 }, "desktop" to ByteArray(32) { 2 })

    /** The receiver's waiting texts: ID to browser and JWE. */
    private val waiting = linkedMapOf<String, Pair<String, String>>()
    private val requests = mutableListOf<String>()
    private val received = mutableListOf<ReceivedText>()
    private var acknowledge = true

    /** The receiver's waiting dismissals: ID to their listing. */
    private val dismissals = linkedMapOf<String, JSONObject>()

    /** The snapshot this phone last synced, by record; null while nobody knows it. */
    private var synced: Map<String, NotificationPublication.Reference>? = listing("signed")

    /** The records removed from the phone, and what happens at each attempt: false when it has to wait. */
    private val removed = mutableListOf<String>()
    private var onRemove: () -> Boolean = { true }

    /** The receiver's waiting mutes: ID to their listing. */
    private val mutes = linkedMapOf<String, JSONObject>()

    /** The installed apps, by the identity browsers know them by, and the ones that are off. */
    private var apps = mapOf("chat-app" to "com.example.chat")
    private val off = mutableSetOf<String>()
    private var onTurnOff: suspend () -> Unit = {}

    /** The dismissals and mutes the receiver still had each time the module said that nothing is left to acknowledge. */
    private val leftAtTheEnd = mutableListOf<Set<String>>()

    /** How many syncs were asked for. */
    private var asked = 0

    /** The version each request for the list was sent with, and the one it is answered with, given how many there were. */
    private val askedAfter = mutableListOf<String?>()
    private var onList: suspend (Int) -> String = { "v1" }
    private var clock = 0L
    private val pauses = mutableListOf<Long>()

    private val phone =
        object : BrowserRequestPorts {
            override fun installation() =
                EnrolledInstallation.of(
                    JSONObject().put("origin", "https://receiver.example.ts.net").put("owner", "owner").put("installation", "phone")
                        .put("enrolled", true),
                )!!

            override fun pairedBrowsers() = keys.keys

            override fun textKey(browserId: String) = keys.getValue(browserId)

            override fun sign(command: JSONObject) = command.toString()

            override fun knows(id: String) = received.any { it.id == id }

            override fun synced() = synced

            override fun remove(
                record: String,
                shown: NotificationPublication.Reference,
            ) = onRemove().also { if (it) removed.add(record) }

            override fun installed(appId: String) = apps[appId]

            override fun nothingToAcknowledge() {
                leftAtTheEnd.add(dismissals.keys + mutes.keys)
            }

            override fun receive(text: ReceivedText) {
                received.add(text)
            }

            override suspend fun call(
                path: String,
                body: JSONObject?,
            ): JSONObject {
                requests.add(path)
                return when {
                    path.startsWith("/api/mirroring/texts/collected") -> {
                        if (!acknowledge) throw IOException("Lost")
                        val command = JSONObject(body!!.getString("jws"))
                        assertEquals("collect-texts", command.getString("type"))
                        assertEquals("phone", command.getString("installation"))
                        val ids = command.getJSONArray("ids")
                        for (index in 0 until ids.length()) {
                            waiting.remove(ids.getString(index))
                            dismissals.remove(ids.getString(index))
                            mutes.remove(ids.getString(index))
                        }
                        JSONObject().put("collected", true)
                    }
                    path.startsWith("/api/mirroring/texts/") ->
                        JSONObject().put("jwe", waiting[path.substringAfterLast('/')]?.second ?: throw ReceiverOperationRejected(404))
                    else -> {
                        askedAfter.add(path.substringAfter("?after=", "").ifEmpty { null })
                        JSONObject().put("version", onList(askedAfter.size)).put(
                            "texts",
                            JSONArray(waiting.map { (id, text) -> JSONObject().put("id", id).put("browserId", text.first) }),
                        ).put("dismissals", JSONArray(dismissals.values)).put("mutes", JSONArray(mutes.values))
                    }
                }
            }
        }

    /** Has a sync accepted while each acknowledgement is under way. */
    private val syncsWhileAcknowledging =
        object : BrowserRequestPorts by phone {
            override suspend fun call(
                path: String,
                body: JSONObject?,
            ): JSONObject {
                if (path.endsWith("/collected")) sync()
                return phone.call(path, body)
            }
        }

    private var ports: BrowserRequestPorts = phone
    private val remembered = carriedOutMutes(RuntimeEnvironment.getApplication())
    private var browserRequests = start()

    /** The app starts: what it kept only in memory is gone. */
    private fun start(now: () -> Long = { this.now }) =
        BrowserRequests(
            remembered,
            newPorts = { ports },
            turnOff = {
                off.add(it)
                onTurnOff()
            },
            sync = { asked++ },
            now = now,
            elapsed = { clock },
        )

    /** The snapshot of a sync that has the chat at revision 4. */
    private fun listing(hash: String) = mapOf("chat" to NotificationPublication.Reference("fingerprint", 4, hash))

    /** A sync the receiver accepts, whose snapshot is [snapshot]. */
    private fun sync(snapshot: Map<String, NotificationPublication.Reference> = emptyMap()) {
        browserRequests.syncStarted()
        synced = snapshot
        browserRequests.syncAccepted()
    }

    private fun send(
        id: String,
        browserId: String = "laptop",
        key: ByteArray = keys.getValue("laptop"),
        extra: String = "",
        change: JSONObject.() -> Unit = {},
    ) {
        val content =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "text-to-phone")
                .put("origin", "https://receiver.example.ts.net").put("owner", "owner").put("installation", "phone")
                .put("browserId", browserId).put("id", id).put("text", " Buy milk\n").put("sentAt", now - 1_000).apply(change)
        val payload = Payload(content.toString().dropLast(1) + extra + "}")
        val jwe =
            JWEObject(JWEHeader.Builder(JWEAlgorithm.DIR, EncryptionMethod.A256GCM).keyID(browserId).build(), payload)
                .apply { encrypt(DirectEncrypter(key)) }.serialize()
        waiting[id] = browserId to jwe
    }

    private fun collect() = browserRequests.collectOnce()

    /**
     * Waits for what browsers leave. The phone is in use for the first [usedFor] requests for the list, and [between] runs in
     * each pause, given how many there were. Returns what was reported of each collection, of which [failures] failed.
     */
    private fun watch(
        usedFor: Int,
        failures: Int = 0,
        between: (Int) -> Unit = {},
    ): List<String?> {
        val reported = mutableListOf<String?>()
        runBlocking {
            withTimeout(5_000) {
                browserRequests.watch(
                    inUse = { askedAfter.size < usedFor },
                    pause = {
                        pauses.add(it)
                        clock += it
                        between(askedAfter.size)
                    },
                    collected = { reported.add(it?.toString()) },
                )
            }
        }
        assertEquals("$reported", failures, reported.count { it != null })
        return reported
    }

    /** Holds a request until something ends it; ending it here means nothing else did. */
    private suspend fun held(version: String): String {
        withTimeoutOrNull(200) { awaitCancellation() }
        return version
    }

    @Test
    fun aPhoneThatIsNotInUseAsksOnceAndDoesNotWait() {
        watch(usedFor = 0)
        assertEquals(listOf<String?>(null), askedAfter)
        assertEquals(emptyList<Long>(), pauses)
    }

    @Test
    fun aPhoneInUseKeepsWaitingForTheNextChangeUntilItIsPutAway() {
        onList = {
            clock += 25_000
            "v$it"
        }
        watch(usedFor = 3)
        assertEquals(listOf(null, "v1", "v2"), askedAfter)
        assertEquals(emptyList<Long>(), pauses)
    }

    @Test
    fun quickAnswersAreSpacedOut() {
        onList = {
            clock += 100
            "v$it"
        }
        watch(usedFor = 2)
        assertEquals(listOf(2_900L), pauses)
    }

    @Test
    fun aFailureIsReportedAndRetriedAfterAPauseFromTheStartAndOnlyWhileInUse() {
        onList = {
            clock += 25_000
            if (it == 2) throw IOException("Offline")
            "v$it"
        }
        assertEquals(listOf(null, "java.io.IOException: Offline", null), watch(usedFor = 3, failures = 1))
        assertEquals(listOf(null, "v1", null), askedAfter)
        assertEquals(listOf(30_000L), pauses)
        askedAfter.clear()
        onList = { throw IOException("Offline") }
        watch(usedFor = 1, failures = 1)
        assertEquals(1, askedAfter.size)
        assertEquals(1, pauses.size)
    }

    @Test
    fun whatWaitsForASyncHoldsARequestAndIsListedAgainOnlyOnceASyncWasAccepted() {
        mute("m")
        onList = {
            when (it) {
                // Held without a sync: the list isn't asked for over and over.
                2 -> held("v1")
                3 -> {
                    sync()
                    awaitCancellation()
                }
                else -> "v1"
            }
        }
        watch(usedFor = 4)
        assertEquals(listOf(null, "v1", "v1", null), askedAfter)
        assertEquals(emptySet<String>(), mutes.keys)
    }

    @Test
    fun whatASyncSettlesWhileARequestIsHeldStillHasToBeAcknowledged() {
        dismissal("d")
        mute("m")
        onList = {
            if (it == 2) {
                sync()
                awaitCancellation()
            }
            "v1"
        }
        watch(usedFor = 3)
        assertEquals(listOf(emptySet<String>()), leftAtTheEnd)
    }

    @Test
    fun whatASyncSettlesWhileACollectionEndsStillHasToBeAcknowledged() {
        send("a")
        dismissal("d")
        ports = syncsWhileAcknowledging
        watch(usedFor = 2)
        assertEquals(listOf(emptySet<String>()), leftAtTheEnd)
    }

    @Test
    fun aSyncAcceptedWhileTheListIsHandledCountsToo() {
        mute("m")
        // It began before the app was off, so the mute still waits for the one after it.
        onTurnOff = { sync() }
        watch(usedFor = 3) {
            assertEquals(setOf("m"), mutes.keys)
            if (it == 2) sync()
        }
        assertEquals(listOf<String?>(null, null, null), askedAfter)
        assertEquals(emptySet<String>(), mutes.keys)
    }

    @Test
    fun aSyncFromBeforeTheWaitingDoesNotCount() {
        mute("m")
        sync()
        onList = { if (it == 2) held("v2") else "v1" }
        watch(usedFor = 3)
        assertEquals(listOf(null, "v1", "v2"), askedAfter)
    }

    @Test
    fun aSyncReplacesARequestHeldForOverAMinuteWhichMayHaveLostItsConnection() {
        onList = {
            if (it == 2) {
                clock += 60_000
                sync()
                awaitCancellation()
            }
            "v$it"
        }
        // The replaced one is not reported: it says nothing about the receiver.
        assertEquals(listOf(null, null), watch(usedFor = 3))
        assertEquals(listOf(null, "v1", "v1"), askedAfter)
    }

    @Test
    fun aSyncLeavesAYoungerRequestAlone() {
        onList = {
            if (it == 2) {
                clock += 59_999
                sync()
                held("v2")
            } else {
                "v1"
            }
        }
        watch(usedFor = 3)
        assertEquals(listOf(null, "v1", "v2"), askedAfter)
    }

    @Test
    fun aWaitingTextIsSavedAsSentAndThenAcknowledged() {
        send("a")
        watch(usedFor = 2) { sync() }
        // Nothing waits for a sync, so the list isn't read again after one.
        assertEquals(listOf(null, "v1"), askedAfter)
        assertEquals(listOf(ReceivedText("a", " Buy milk\n", "laptop", now - 1_000)), received)
        assertEquals(emptySet<String>(), waiting.keys)
    }

    /** Part of `scripts/test-interop`, which checks that this ran. */
    @Test
    fun theAppOpensATextThatTheDashboardsOwnCodeSealed() {
        val file = System.getenv("TEXT_INTEROP_FILE")
        assumeTrue(file != null)
        val sealed = JSONObject(File(file!!).readText())
        waiting["sealed"] = sealed.getString("browserId") to sealed.getString("jwe")
        dismissals["dismissal"] =
            JSONObject().put("id", "dismissal").put("browserId", sealed.getString("browserId")).put("record", "chat")
                .put("revision", 4).put("jwe", sealed.getString("dismissal"))
        synced = listing("f".repeat(64))
        mutes["mute"] =
            JSONObject().put("id", "mute").put("browserId", sealed.getString("browserId")).put("jwe", sealed.getString("mute"))
        ports =
            object : BrowserRequestPorts by phone {
                override fun installation() =
                    EnrolledInstallation.of(
                        JSONObject().put("origin", sealed.getString("origin")).put("owner", sealed.getString("owner"))
                            .put("installation", "phone").put("enrolled", true),
                    )!!

                override fun textKey(browserId: String) = Base64URL(sealed.getString("textKey")).decode()
            }
        browserRequests = start(System::currentTimeMillis)
        collect()
        assertEquals(" Zażółć 😀\n\"https://example.com\"\u0001 ", received.single().text)
        assertEquals(listOf("chat"), removed)
        assertEquals(setOf("com.example.chat"), off)
        // Once the phone shows something else at that revision, the dismissal is done: the phone read the hash.
        synced = listing("0".repeat(64))
        collect()
        assertEquals(emptySet<String>(), dismissals.keys)
        File(System.getenv("TEXT_OPENED_FILE")!!).writeText(received.single().text)
    }

    @Test
    fun withNothingWaitingThereIsNothingToAcknowledge() {
        collect()
        assertEquals(listOf("/api/mirroring/texts"), requests)
    }

    @Test
    fun aLostAcknowledgementIsSentAgainWithoutReceivingTheTextTwice() {
        send("a")
        acknowledge = false
        assertThrows(IOException::class.java) { collect() }
        assertEquals(1, received.size)
        acknowledge = true
        collect()
        assertEquals(1, received.size)
        assertEquals(emptySet<String>(), waiting.keys)
    }

    @Test
    fun aTextThatIsNotAuthenticIsNeitherShownNorAcknowledged() {
        send("stranger", browserId = "stranger")
        // Written with another browser's key.
        send("forged", key = keys.getValue("desktop"))
        send("renamed") { put("id", "a") }
        send("moved") { put("browserId", "desktop") }
        send("elsewhere") { put("installation", "another") }
        send("other-type") { put("type", "notification-details") }
        send("blank") { put("text", " \n") }
        send("long") { put("text", "a".repeat(16_001)) }
        send("old") { put("sentAt", now - 24 * 3_600_000L) }
        waiting["garbage"] = "laptop" to "a.b.c"
        val sent = waiting.keys.toSet()
        send("good")
        collect()
        assertEquals(listOf("good"), received.map { it.id })
        assertEquals(sent, waiting.keys)
    }

    @Test
    fun aTextNestedTooDeeplyToReadIsSkippedAndTheNextOneStillArrives() {
        send("deep", extra = ",\"deep\":" + "[".repeat(20_000) + "]".repeat(20_000))
        send("b")
        collect()
        assertEquals(listOf("b"), received.map { it.id })
        assertEquals(setOf("deep"), waiting.keys)
    }

    @Test
    fun whatIsDatedMoreThanADayAheadOfThisPhoneIsRefused() {
        val day = 24 * 3_600_000L
        // Settles a dismissal at once.
        synced = emptyMap()
        for ((id, sentAt) in mapOf("within-a-day" to now + day, "later" to now + day + 1, "overflow" to Long.MIN_VALUE + now)) {
            send("text-$id") { put("sentAt", sentAt) }
            dismissal("dismissal-$id") { put("sentAt", sentAt) }
            mute("mute-$id") { put("sentAt", sentAt) }
        }
        collect()
        assertEquals(listOf("text-within-a-day"), received.map { it.id })
        assertEquals(setOf("dismissal-later", "dismissal-overflow"), dismissals.keys)
        assertEquals(setOf("mute-within-a-day"), remembered.all.keys)
    }

    @Test
    fun anUnchangedListIsNotReadAgain() {
        send("forged", key = keys.getValue("desktop"))
        watch(usedFor = 2) { requests.clear() }
        assertEquals(listOf("/api/mirroring/texts?after=v1"), requests)
    }

    @Test
    fun aTextFromABrowserThisPhoneHasNotListedYetIsReadAgainOnceItIs() {
        send("a", browserId = "desktop", key = keys.getValue("desktop"))
        var paired = setOf("laptop")
        ports =
            object : BrowserRequestPorts by phone {
                override fun pairedBrowsers() = paired
            }
        // The receiver's list is unchanged after that sync, so waiting on its version would hold until the next text.
        watch(usedFor = 2) {
            assertEquals(emptyList<ReceivedText>(), received)
            paired = keys.keys
            sync()
        }
        assertEquals(listOf("a"), received.map { it.id })
    }

    @Test
    fun aTextRemovedInTheBrowserMeanwhileIsSkipped() {
        send("a")
        send("b")
        val listing = waiting.toMap()
        ports =
            object : BrowserRequestPorts by phone {
                override suspend fun call(
                    path: String,
                    body: JSONObject?,
                ) = phone.call(path, body).also { if (path == "/api/mirroring/texts") waiting.remove("a") }
            }
        collect()
        assertEquals(setOf("a", "b"), listing.keys)
        assertEquals(listOf("b"), received.map { it.id })
    }

    private fun dismissal(
        id: String,
        browserId: String = "laptop",
        key: ByteArray = keys.getValue("laptop"),
        change: JSONObject.() -> Unit = {},
    ) {
        val content =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "dismissal")
                .put("origin", "https://receiver.example.ts.net").put("owner", "owner").put("installation", "phone")
                .put("browserId", browserId).put("id", id).put("record", "chat").put("revision", 4).put("hash", "signed")
                .put("sentAt", now - 1_000).apply(change)
        val jwe =
            JWEObject(JWEHeader.Builder(JWEAlgorithm.DIR, EncryptionMethod.A256GCM).keyID(browserId).build(), Payload(content.toString()))
                .apply { encrypt(DirectEncrypter(key)) }.serialize()
        dismissals[id] =
            JSONObject().put("id", id).put("browserId", browserId).put("record", "chat").put("revision", 4).put("jwe", jwe)
    }

    @Test
    fun aDismissalIsAppliedAndAcknowledgedOnlyOnceTheSyncedSnapshotNoLongerHasThatRevision() {
        dismissal("d")
        watch(usedFor = 3) {
            assertEquals(listOf("chat"), removed)
            assertEquals(if (it == 1) setOf("d") else emptySet(), dismissals.keys)
            sync()
        }
        // Once settled, it no longer has the list read again after a sync.
        assertEquals(listOf(null, null, "v1"), askedAfter)
    }

    @Test
    fun aDismissalThatIsNotAuthenticIsNeitherAppliedNorAcknowledged() {
        dismissal("other-key", key = keys.getValue("desktop"))
        dismissal("text") { put("type", "text-to-phone") }
        dismissal("other-record") { put("record", "mail") }
        dismissal("other-revision") { put("revision", 5) }
        dismissal("other-browser") { put("browserId", "desktop") }
        dismissal("other-id") { put("id", "x") }
        dismissal("other-phone") { put("installation", "tablet") }
        dismissal("a-day-old") { put("sentAt", now - 24 * 3_600_000L) }
        dismissal("no-text-as-hash") { put("hash", 1) }
        collect()
        assertEquals(emptyList<String>(), removed)
        assertEquals(9, dismissals.size)
    }

    @Test
    fun aDismissalFromADashboardThatSendsNoHashYetIsStillHandled() {
        dismissal("d") { remove("hash") }
        collect()
        assertEquals(listOf("chat"), removed)
    }

    @Test
    fun aDismissalFromABrowserThisPhoneHasNotListedYetWaits() {
        dismissal("d", browserId = "tablet", key = ByteArray(32) { 3 })
        watch(usedFor = 2) { sync() }
        assertEquals(listOf<String?>(null, null), askedAfter)
        assertEquals(emptyList<String>(), removed)
        assertEquals(setOf("d"), dismissals.keys)
    }

    @Test
    fun aDismissalOfWhatThePhoneNoLongerShowsIsDoneWithoutRemovingAnything() {
        dismissal("d") { put("hash", "0".repeat(64)) }
        collect()
        assertEquals(emptyList<String>(), removed)
        assertEquals(emptySet<String>(), dismissals.keys)
        assertEquals(0, asked)
    }

    @Test
    fun aDismissalThatHasToWaitAsksForASyncAndIsTriedAgain() {
        dismissal("d")
        synced = null
        watch(usedFor = 3) {
            assertEquals(it, asked)
            assertEquals(emptyList<String>(), removed)
            // The first sync tells what the phone shows, and only after the second can the record go.
            onRemove = { it == 2 }
            sync(listing("signed"))
        }
        assertEquals(listOf("chat"), removed)
        assertEquals(setOf("d"), dismissals.keys)
    }

    @Test
    fun aDismissalThatHasToWaitStillHasToBeAcknowledged() {
        for (known in listOf(null, listing("signed"))) {
            dismissal("d")
            synced = known
            onRemove = { false }
            leftAtTheEnd.clear()
            askedAfter.clear()
            watch(usedFor = 2) { sync() }
            assertEquals("$known", listOf(emptySet<String>()), leftAtTheEnd)
        }
    }

    @Test
    fun aDismissalThatASyncAlreadyRunningSettlesLeavesNothingToAcknowledge() {
        dismissal("d")
        onRemove = {
            browserRequests.syncStarted()
            false
        }
        watch(usedFor = 2) {
            synced = emptyMap()
            browserRequests.syncAccepted()
        }
        assertEquals(listOf(emptySet<String>()), leftAtTheEnd)
    }

    @Test
    fun aDismissalThatHasToWaitAsksForOneSyncUntilOneIsAccepted() {
        dismissal("d")
        onRemove = { false }
        collect()
        collect()
        assertEquals(1, asked)
        // It is still tried again each time, and once it is carried out, that takes another sync to show.
        onRemove = { true }
        collect()
        assertEquals(listOf("chat"), removed)
        assertEquals(2, asked)
    }

    @Test
    fun aPhoneThatDoesNotWaitStillAcknowledgesWhatASyncSettledMeanwhile() {
        send("a")
        dismissal("d")
        ports = syncsWhileAcknowledging
        watch(usedFor = 0)
        assertEquals(emptySet<String>(), dismissals.keys)
        assertEquals(listOf<String?>(null, null), askedAfter)
    }

    @Test
    fun aPhoneThatDoesNotWaitTriesAgainWhenAnAcknowledgementFailedButASyncWasAccepted() {
        send("a")
        dismissal("d")
        ports = syncsWhileAcknowledging
        onList = {
            acknowledge = it == 2
            "v1"
        }
        watch(usedFor = 0, failures = 1)
        assertEquals(emptySet<String>(), dismissals.keys)
        assertEquals(listOf<String?>(null, null), askedAfter)
    }

    @Test
    fun aDismissalThatHasToWaitAsksForASyncOfItsOwnAlsoForTheSameNotification() {
        dismissal("d")
        onRemove = { false }
        collect()
        dismissal("another")
        collect()
        collect()
        assertEquals(2, asked)
    }

    @Test
    fun anOutdatedDismissalDoesNotEndTheWaitOfAnotherForTheSameNotification() {
        dismissal("d")
        dismissal("outdated") { put("hash", "0".repeat(64)) }
        onRemove = { false }
        collect()
        assertEquals(setOf("d"), dismissals.keys)
        assertEquals(emptyList<Set<String>>(), leftAtTheEnd)
    }

    @Test
    fun aRecordPostedAgainUnchangedEndsItsDismissalAndCanBeDismissedAgain() {
        dismissal("d")
        collect()
        // Without a sync since, nobody knows yet whether the record went, and it is not removed again.
        collect()
        assertEquals(listOf("chat"), removed)
        assertEquals(1, asked)
        assertEquals(setOf("d"), dismissals.keys)
        sync(listing("signed"))
        collect()
        assertEquals(listOf("chat"), removed)
        assertEquals(emptySet<String>(), dismissals.keys)
        // The owner's next attempt removes it again.
        dismissal("another")
        collect()
        assertEquals(listOf("chat", "chat"), removed)
    }

    @Test
    fun aDismissalThatIsNeverListedAgainDoesNotSettleTheNextOneForTheSameNotification() {
        dismissal("d")
        collect()
        // The phone was offline until the receiver dropped it, and then the app posted the notification again.
        dismissals.clear()
        sync(listing("signed"))
        dismissal("another")
        collect()
        assertEquals(listOf("chat", "chat"), removed)
        assertEquals(setOf("another"), dismissals.keys)
        sync()
        collect()
        assertEquals(emptySet<String>(), dismissals.keys)
    }

    @Test
    fun aDismissalListedAgainAfterItWasSettledDoesNotRemoveTheNotificationAgain() {
        dismissal("d")
        collect()
        sync(listing("signed"))
        acknowledge = false
        assertThrows(IOException::class.java) { collect() }
        acknowledge = true
        collect()
        assertEquals(listOf("chat"), removed)
        assertEquals(emptySet<String>(), dismissals.keys)
    }

    @Test
    fun aDismissalCollectedDuringTheSyncThatSettlesItLeavesNothingToAcknowledge() {
        dismissal("d")
        collect()
        browserRequests.syncStarted()
        // Nobody knows which snapshot the receiver has until it answers.
        synced = null
        collect()
        synced = listing("signed")
        browserRequests.syncAccepted()
        collect()
        assertEquals(emptySet<String>(), dismissals.keys)
        assertEquals(listOf(emptySet<String>()), leftAtTheEnd)
    }

    @Test
    fun anOutdatedDismissalDoesNotMakeThePhoneForgetWhatAnotherRemoved() {
        dismissal("d")
        dismissal("outdated") { put("hash", "0".repeat(64)) }
        collect()
        assertEquals(emptyList<Set<String>>(), leftAtTheEnd)
        collect()
        assertEquals(listOf("chat"), removed)
        assertEquals(1, asked)
        assertEquals(setOf("d"), dismissals.keys)
    }

    @Test
    fun dismissalsOfTheSameNotificationFromTwoBrowsersAreBothSettledByASync() {
        dismissal("d")
        dismissal("other-browser", browserId = "desktop", key = keys.getValue("desktop"))
        collect()
        collect()
        assertEquals(setOf("d", "other-browser"), dismissals.keys)
        assertEquals("each asks for a sync, once", 2, asked)
        sync()
        collect()
        assertEquals(emptySet<String>(), dismissals.keys)
        assertEquals(listOf(emptySet<String>()), leftAtTheEnd)
    }

    @Test
    fun aSyncThatReadTheNotificationsWhileADismissalRemovedOneDoesNotSettleIt() {
        dismissal("d")
        onRemove = {
            browserRequests.syncStarted()
            true
        }
        collect()
        // That sync's snapshot still has the record.
        browserRequests.syncAccepted()
        collect()
        assertEquals(setOf("d"), dismissals.keys)
        sync()
        collect()
        assertEquals(emptySet<String>(), dismissals.keys)
        assertEquals(listOf("chat"), removed)
    }

    private fun mute(
        id: String,
        browserId: String = "laptop",
        key: ByteArray = keys.getValue("laptop"),
        change: JSONObject.() -> Unit = {},
    ) {
        val content =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "mute")
                .put("origin", "https://receiver.example.ts.net").put("owner", "owner").put("installation", "phone")
                .put("browserId", browserId).put("id", id).put("appId", "chat-app").put("sentAt", now - 1_000).apply(change)
        val jwe =
            JWEObject(JWEHeader.Builder(JWEAlgorithm.DIR, EncryptionMethod.A256GCM).keyID(browserId).build(), Payload(content.toString()))
                .apply { encrypt(DirectEncrypter(key)) }.serialize()
        mutes[id] = JSONObject().put("id", id).put("browserId", browserId).put("jwe", jwe)
    }

    @Test
    fun aMuteIsCarriedOutAndAcknowledgedOnlyOnceThePhoneHasSyncedSince() {
        mute("m")
        watch(usedFor = 3) {
            assertEquals(setOf("com.example.chat"), off)
            assertEquals(if (it == 1) setOf("m") else emptySet(), mutes.keys)
            assertEquals(1, asked)
            sync()
        }
        // Once settled, it no longer has the list read again after a sync.
        assertEquals(listOf(null, null, "v1"), askedAfter)
    }

    @Test
    fun aMuteThatIsNotAuthenticIsNeitherCarriedOutNorAcknowledged() {
        mute("other-key", key = keys.getValue("desktop"))
        mute("dismissal") { put("type", "dismissal") }
        mute("no-app") { remove("appId") }
        mute("other-browser") { put("browserId", "desktop") }
        mute("other-id") { put("id", "x") }
        mute("other-phone") { put("installation", "tablet") }
        mute("other-owner") { put("owner", "x") }
        mute("other-receiver") { put("origin", "https://x.example.ts.net") }
        mute("a-day-old") { put("sentAt", now - 24 * 3_600_000L) }
        mute("undated") { remove("sentAt") }
        val sent = mutes.keys.toSet()
        mute("good")
        collect()
        assertEquals(mapOf("good" to now - 1_000), remembered.all)
        sync()
        collect()
        assertEquals(sent, mutes.keys)
    }

    @Test
    fun aMuteFromABrowserThisPhoneHasNotListedYetWaits() {
        mute("m", browserId = "tablet", key = ByteArray(32) { 3 })
        watch(usedFor = 2) { sync() }
        assertEquals(listOf<String?>(null, null), askedAfter)
        assertEquals(emptySet<String>(), off)
        assertEquals(setOf("m"), mutes.keys)
    }

    @Test
    fun anAppTurnedOnAgainStaysOnThoughItsMuteStillWaits() {
        mute("m")
        collect()
        // The owner turns it on again.
        off.clear()
        collect()
        assertEquals(emptySet<String>(), off)
        assertEquals(1, asked)
        assertEquals(setOf("m"), mutes.keys)
        sync()
        collect()
        assertEquals(emptySet<String>(), mutes.keys)

        // The acknowledgement was lost, so the receiver lists it again.
        mute("m")
        collect()
        assertEquals(emptySet<String>(), off)
        assertEquals(1, asked)
        assertEquals(emptySet<String>(), mutes.keys)
        // Muting it anew works.
        mute("another")
        collect()
        assertEquals(setOf("com.example.chat"), off)
    }

    @Test
    fun anAppTurnedOnAgainStaysOnAfterARestartThoughItsMuteStillWaits() {
        mute("m")
        collect()
        off.clear()

        browserRequests = start()
        collect()
        assertEquals(emptySet<String>(), off)
        // The receiver may not have a sync from after the mute yet, so it still waits for one.
        assertEquals(2, asked)
        assertEquals(setOf("m"), mutes.keys)
        sync()
        collect()
        assertEquals(emptySet<String>(), mutes.keys)
    }

    @Test
    fun aMuteLeftAgainAfterItWasSettledAndTheAppRestartedDoesNotTurnTheAppOffAgain() {
        mute("m")
        collect()
        sync()
        collect()
        assertEquals(emptySet<String>(), mutes.keys)
        off.clear()

        browserRequests = start()
        mute("m")
        collect()
        assertEquals(emptySet<String>(), off)
        // Muting it anew works.
        mute("another")
        collect()
        assertEquals(setOf("com.example.chat"), off)
    }

    @Test
    fun aCarriedOutMuteIsRememberedUntilADayAfterItWasSentWhichIsWhenThePhoneRefusesIt() {
        val (dayOld, recent) = listOf(24, 23).map { now - it * 3_600_000L }
        remembered.edit().putLong("day-old", dayOld).putLong("recent", recent).commit()

        // The phone's clock is behind the receiver's, so it accepts this one for longer than a day.
        val ahead = now + 20 * 3_600_000L
        mute("m") { put("sentAt", ahead) }
        collect()
        assertEquals(mapOf("recent" to recent, "m" to ahead), remembered.all)
    }

    @Test
    fun aMuteThatCouldNotBeRememberedIsSavedAtTheNextTryAndNotCarriedOutTwice() {
        val saved = File(RuntimeEnvironment.getApplication().dataDir, "shared_prefs/carried-out-mutes.xml")
        // Stands in for a full disk: Android can't write a file where this folder is.
        assertTrue(File(saved, "blocked").mkdirs())
        val backup = File("$saved.bak").apply { writeText("") }
        mute("m")
        assertThrows(IllegalStateException::class.java) { collect() }
        assertEquals(setOf("com.example.chat"), off)
        assertEquals(setOf("m"), mutes.keys)

        off.clear()
        saved.deleteRecursively()
        backup.delete()
        collect()
        assertEquals(emptySet<String>(), off)
        assertTrue(saved.readText().contains("\"m\""))
    }

    @Test
    fun aMuteForAnAppThatIsNotInstalledChangesNothingAndIsAcknowledged() {
        apps = emptyMap()
        mute("m")
        collect()
        // The receiver may still hold what the app showed before it was removed, so this waits for a sync too.
        assertEquals(1, asked)
        assertEquals(setOf("m"), mutes.keys)
        sync()
        collect()
        assertEquals(1, asked)
        assertEquals(emptySet<String>(), off)
        assertEquals(emptySet<String>(), mutes.keys)
    }

    @Test
    fun aMuteCutOffWhileItTurnsTheAppOffIsStillCarriedOutOnlyOnce() {
        mute("m")
        runBlocking {
            lateinit var collecting: Job
            // The screen turns off here, with Sync only while unlocked on.
            onTurnOff = { withContext(Dispatchers.IO) { collecting.cancel() } }
            collecting = launch(start = CoroutineStart.LAZY) { browserRequests.watch(inUse = { false }, pause = {}, collected = {}) }
            collecting.join()
        }
        assertEquals(setOf("com.example.chat"), off)
        assertEquals(1, asked)
        off.clear()
        collect()
        assertEquals(emptySet<String>(), off)
    }

    @Test
    fun anAppTurnedOnAgainStaysOnWhenTheNextCollectionStartsWhileItsMuteIsBeingCarriedOut() {
        mute("m")
        runBlocking {
            withTimeout(5_000) {
                val turningOff = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                onTurnOff = {
                    turningOff.complete(Unit)
                    finish.await()
                }

                fun collecting() = launch { browserRequests.watch(inUse = { false }, pause = {}, collected = {}) }
                val cutOff = collecting()
                turningOff.await()
                // The screen turns off, with Sync only while unlocked on, and the owner turns the app on again.
                cutOff.cancel()
                off.clear()
                val next = collecting()
                withTimeoutOrNull(200) { next.join() }
                finish.complete(Unit)
                joinAll(cutOff, next)
            }
        }
        assertEquals(emptySet<String>(), off)
        assertEquals(1, asked)
        sync()
        collect()
        assertEquals(emptySet<String>(), mutes.keys)
    }

    @Test
    fun aSyncThatReadTheNotificationsBeforeAMuteDoesNotSettleIt() {
        mute("m")
        onTurnOff = browserRequests::syncStarted
        collect()
        // The receiver takes this snapshot, which still has the app's records.
        browserRequests.syncAccepted()
        collect()
        assertEquals(setOf("m"), mutes.keys)
        sync()
        collect()
        assertEquals(emptySet<String>(), mutes.keys)
    }
}
