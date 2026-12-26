package dev.phonerelay

import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.DirectEncrypter
import com.nimbusds.jose.util.Base64URL
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/** With Robolectric for Android's own JSON parser: the desktop library's has a depth limit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TextCollectorTest {
    private val now = 1_800_000_000_000L
    private val keys = mapOf("laptop" to ByteArray(32) { 1 }, "desktop" to ByteArray(32) { 2 })

    /** The receiver's waiting texts: ID to browser and JWE. */
    private val waiting = linkedMapOf<String, Pair<String, String>>()
    private val requests = mutableListOf<String>()
    private val received = mutableListOf<ReceivedText>()
    private var acknowledge = true

    /** The receiver's waiting dismissals: ID to their listing. */
    private val dismissals = linkedMapOf<String, JSONObject>()

    /** What the phone was asked to dismiss, and whether its snapshot no longer has it. */
    private val dismissed = mutableListOf<Triple<String, Long, String?>>()
    private var snapshotDropsIt = false

    /** The receiver's waiting mutes: ID to their listing. */
    private val mutes = linkedMapOf<String, JSONObject>()

    /** What the phone was asked to mute, and whether it has synced since. */
    private val muted = mutableListOf<Triple<String, String, Long>>()
    private var syncedWithoutIt = false

    private val ports =
        object : TextCollectionPorts {
            override fun installation() =
                EnrolledInstallation.of(
                    JSONObject().put("origin", "https://receiver.example.ts.net").put("owner", "owner").put("installation", "phone")
                        .put("enrolled", true),
                )!!

            override fun pairedBrowsers() = keys.keys

            override fun textKey(browserId: String) = keys.getValue(browserId)

            override fun sign(command: JSONObject) = command.toString()

            override fun knows(id: String) = received.any { it.id == id }

            override fun dismiss(
                record: String,
                revision: Long,
                hash: String?,
            ): Boolean {
                dismissed.add(Triple(record, revision, hash))
                return snapshotDropsIt
            }

            override suspend fun mute(
                id: String,
                appId: String,
                sentAt: Long,
            ): Boolean {
                muted.add(Triple(id, appId, sentAt))
                return syncedWithoutIt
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
                    else ->
                        JSONObject().put("version", "v1").put(
                            "texts",
                            JSONArray(waiting.map { (id, text) -> JSONObject().put("id", id).put("browserId", text.first) }),
                        ).put("dismissals", JSONArray(dismissals.values)).put("mutes", JSONArray(mutes.values))
                }
            }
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

    private fun collect(after: String? = null) = runBlocking { TextCollector(ports) { now }.collect(after) }

    @Test
    fun aWaitingTextIsSavedAsSentAndThenAcknowledged() {
        send("a")
        assertEquals(Collected("v1"), collect("v0"))
        assertEquals("/api/mirroring/texts?after=v0", requests.first())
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
        snapshotDropsIt = true
        mutes["mute"] =
            JSONObject().put("id", "mute").put("browserId", sealed.getString("browserId")).put("jwe", sealed.getString("mute"))
        val dashboard =
            object : TextCollectionPorts by ports {
                override fun installation() =
                    EnrolledInstallation.of(
                        JSONObject().put("origin", sealed.getString("origin")).put("owner", sealed.getString("owner"))
                            .put("installation", "phone").put("enrolled", true),
                    )!!

                override fun textKey(browserId: String) = Base64URL(sealed.getString("textKey")).decode()
            }
        runBlocking { TextCollector(dashboard).collect() }
        assertEquals(" Zażółć 😀\n\"https://example.com\"\u0001 ", received.single().text)
        assertEquals(listOf(Triple("chat", 4L, "f".repeat(64))), dismissed)
        assertEquals(listOf("mute" to "chat-app"), muted.map { it.first to it.second })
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
        snapshotDropsIt = true
        syncedWithoutIt = true
        for ((id, sentAt) in mapOf("within-a-day" to now + day, "later" to now + day + 1, "overflow" to Long.MIN_VALUE + now)) {
            send("text-$id") { put("sentAt", sentAt) }
            dismissal("dismissal-$id") { put("sentAt", sentAt) }
            mute("mute-$id") { put("sentAt", sentAt) }
        }
        collect()
        assertEquals(listOf("text-within-a-day"), received.map { it.id })
        assertEquals(1, dismissed.size)
        assertEquals(listOf("mute-within-a-day"), muted.map { it.first })
    }

    @Test
    fun anUnchangedListIsNotReadAgain() {
        send("forged", key = keys.getValue("desktop"))
        collect("v1")
        assertEquals(listOf("/api/mirroring/texts?after=v1"), requests)
    }

    @Test
    fun aTextFromABrowserThisPhoneHasNotListedYetIsReadAgainOnceItIs() {
        send("a", browserId = "desktop", key = keys.getValue("desktop"))
        var paired = setOf("laptop")
        val listing =
            object : TextCollectionPorts by ports {
                override fun pairedBrowsers() = paired
            }
        // The receiver's list is unchanged after that sync, so waiting on its version would hold until the next text.
        assertEquals(Collected("v1", awaitsSync = true), runBlocking { TextCollector(listing) { now }.collect("v0") })
        assertEquals(emptyList<ReceivedText>(), received)
        paired = keys.keys
        runBlocking { TextCollector(listing) { now }.collect() }
        assertEquals(listOf("a"), received.map { it.id })
    }

    @Test
    fun aTextRemovedInTheBrowserMeanwhileIsSkipped() {
        send("a")
        send("b")
        val listing = waiting.toMap()
        val racing =
            object : TextCollectionPorts by ports {
                override suspend fun call(
                    path: String,
                    body: JSONObject?,
                ) = ports.call(path, body).also { if (path == "/api/mirroring/texts") waiting.remove("a") }
            }
        runBlocking { TextCollector(racing) { now }.collect() }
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
        assertEquals(Collected("v1", awaitsSync = true), collect("v0"))
        assertEquals(listOf(Triple("chat", 4L, "signed")), dismissed)
        assertEquals(setOf("d"), dismissals.keys)
        snapshotDropsIt = true
        assertEquals(Collected("v1"), collect())
        assertEquals(emptySet<String>(), dismissals.keys)
    }

    @Test
    fun aDismissalThatIsNotAuthenticIsNeitherAppliedNorAcknowledged() {
        snapshotDropsIt = true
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
        assertEquals(emptyList<Triple<String, Long, String?>>(), dismissed)
        assertEquals(9, dismissals.size)
    }

    @Test
    fun aDismissalFromADashboardThatSendsNoHashYetIsStillHandled() {
        dismissal("d") { remove("hash") }
        collect()
        assertEquals(listOf(Triple("chat", 4L, null)), dismissed)
    }

    @Test
    fun aDismissalFromABrowserThisPhoneHasNotListedYetWaits() {
        snapshotDropsIt = true
        dismissal("d", browserId = "tablet", key = ByteArray(32) { 3 })
        assertEquals(Collected("v1", awaitsSync = true), collect())
        assertEquals(emptyList<Triple<String, Long, String?>>(), dismissed)
        assertEquals(setOf("d"), dismissals.keys)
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
        assertEquals(Collected("v1", awaitsSync = true), collect("v0"))
        assertEquals(listOf(Triple("m", "chat-app", now - 1_000)), muted)
        assertEquals(setOf("m"), mutes.keys)
        syncedWithoutIt = true
        assertEquals(Collected("v1"), collect())
        assertEquals(emptySet<String>(), mutes.keys)
    }

    @Test
    fun aMuteThatIsNotAuthenticIsNeitherCarriedOutNorAcknowledged() {
        syncedWithoutIt = true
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
        assertEquals(listOf(Triple("good", "chat-app", now - 1_000)), muted)
        assertEquals(sent, mutes.keys)
    }

    @Test
    fun aMuteFromABrowserThisPhoneHasNotListedYetWaits() {
        syncedWithoutIt = true
        mute("m", browserId = "tablet", key = ByteArray(32) { 3 })
        assertEquals(Collected("v1", awaitsSync = true), collect())
        assertEquals(emptyList<Triple<String, String, Long>>(), muted)
        assertEquals(setOf("m"), mutes.keys)
    }
}
