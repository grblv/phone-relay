package dev.phonerelay

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.work.Configuration
import androidx.work.WorkManager
import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.DirectEncrypter
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.time.Duration
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Publishing a notification snapshot through the real mirroring platform, encrypted identity store, signing key
 * lookup, checkpoint journal and receiver client, against an in-process receiver.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SnapshotPublicationTest {
    private val context = RuntimeEnvironment.getApplication()
    private val phone = ECKeyGenerator(Curve.P_256).keyID("phone").generate()
    private val browser = ECKeyGenerator(Curve.P_256).keyID("first").generate()
    private val receiver = PublicationReceiver(phone, browser)
    private lateinit var platform: AndroidMirroringPlatform
    private val notification = MirroringSource("record", "Synthetic", "Title", "Private body", 1)

    @Before
    fun installPairedPhone() {
        SoftwareKeyStore.install()
        SoftwareKeyStore.entries["phone-relay-pairing-storage"] = SecretKeySpec(ByteArray(32) { 3 }, "AES")
        SoftwareKeyStore.entries["phone-relay-notification-checkpoint"] = SecretKeySpec(ByteArray(32) { 5 }, "AES")
        SoftwareKeyStore.entries["phone-relay-pairing-phone"] = phone.toECPrivateKey()
        SoftwareKeyStore.entries["phone-relay-notification-identity-phone"] = SecretKeySpec(ByteArray(32) { 7 }, "HmacSHA256")
        ReceiverConnections.current = receiver::answer
        saveIdentity()
        Settings.Secure.putString(
            context.contentResolver,
            "enabled_notification_listeners",
            ComponentName(context, MirroringNotificationListener::class.java).flattenToString(),
        )
        platform = AndroidMirroringPlatform(context)
        platform.listener = Robolectric.buildService(MirroringNotificationListener::class.java).get()
    }

    @Test
    fun aSyncedPublicationSignsItsRecordAndSnapshotForTheSessionsNextRevision() {
        platform.enabled = true
        assertEquals(1_234L, publish(listOf(notification), "synced"))

        assertEquals(listOf("/api/mirroring/session", "/api/mirroring/records", "/api/mirroring/snapshots"), receiver.requests)
        val record = verified(receiver.records.single())
        val snapshot = verified(receiver.snapshots.single())
        for (command in listOf(record, snapshot)) {
            assertEquals("phone", command.getString("installation"))
            assertEquals(3, command.getLong("epoch"))
            assertEquals(8, command.getLong("revision"))
        }
        assertEquals("first", record.getJSONArray("envelopes").getJSONObject(0).getString("browserId"))
        assertEquals("synced", snapshot.getString("state"))
        assertEquals("record", snapshot.getJSONArray("records").getJSONObject(0).getString("id"))
    }

    @Test
    fun aPairingAwaitingConfirmationStillSendsACleanupButRefusesSyncedContent() {
        saveIdentity { put("pending", JSONObject().put("requestId", "request")) }

        assertThrows(IllegalStateException::class.java) { publish(listOf(notification), "synced") }
        assertTrue(receiver.requests.isEmpty())

        assertEquals(1_234L, publish(emptyList(), "stopped"))
        assertEquals("stopped", verified(receiver.snapshots.single()).getString("state"))
    }

    @Test
    fun anUnenrolledPhoneSkipsACleanupWithoutContactingTheReceiver() {
        saveIdentity { put("enrolled", false) }

        assertEquals(0L, publish(emptyList(), "stopped"))
        assertTrue(receiver.requests.isEmpty())
    }

    @Test
    fun aRecipientChangeWhileARecordIsInFlightStopsThePublicationBeforeTheSnapshot() {
        platform.enabled = true
        receiver.onRecord = { platform.recipientsChanged() }

        assertThrows(IllegalStateException::class.java) { publish(listOf(notification), "synced") }
        assertEquals(1, receiver.records.size)
        assertTrue(receiver.snapshots.isEmpty())
    }

    @Test
    fun aListenerDisconnectedWhileARecordIsInFlightClosesTheCallGateBeforeTheSnapshot() {
        platform.enabled = true
        receiver.onRecord = { platform.listener = null }

        assertThrows(IllegalStateException::class.java) { publish(listOf(notification), "synced") }
        assertEquals(1, receiver.records.size)
        assertTrue(receiver.snapshots.isEmpty())
    }

    @Test
    fun aPassOnAPairedPhoneReadsTheSessionOnceAndPublishesASyncedSnapshot() {
        platform.enabled = true
        val mirror = NotificationMirroring(platform)

        runBlocking { mirror.sourceChanged() }

        assertEquals(listOf("/api/mirroring/session", "/api/mirroring/snapshots"), receiver.requests)
        assertEquals("synced", verified(receiver.snapshots.single()).getString("state"))
        assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
    }

    @Test
    fun theFirstPassAfterSetupTurnsMirroringOnReadsTheSessionOnceAndPublishes() {
        val mirror = NotificationMirroring(platform)

        runBlocking { mirror.sourceChanged() }

        assertTrue(platform.enabled)
        assertEquals(listOf("/api/mirroring/session", "/api/mirroring/snapshots"), receiver.requests)
        assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
    }

    @Test
    fun aPassFinishesAnInterruptedApprovalAndThenPublishes() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        saveIdentity {
            put("lastRequest", "request")
            put("pending", JSONObject().put("path", "/api/mirroring/approvals").put("body", JSONObject().put("jws", "approval")))
        }
        platform.enabled = true
        val mirror = NotificationMirroring(platform)
        receiver.onApproval = { throw IOException("Synthetic offline receiver") }
        runBlocking { mirror.sourceChanged() }
        assertEquals(listOf("/api/mirroring/approvals"), receiver.requests)
        assertEquals(MirroringReadiness.RECIPIENT_CHANGE_PENDING, mirror.status.value.readiness)
        assertTrue("a worker retries it", mirror.retryNeeded)

        receiver.onApproval = {}
        receiver.requests.clear()
        mirror.syncNow()
        runBlocking { mirror.sourceChanged() }
        assertEquals(listOf("/api/mirroring/approvals", "/api/mirroring/session", "/api/mirroring/snapshots"), receiver.requests)
        assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun afterARecipientChangeTheNextPassUploadsEveryRecordAgain() {
        platform.enabled = true
        platform.postTestNotification("sample")
        shadowOf(platform.listener).addActiveNotification(
            context.getSystemService(NotificationManager::class.java).activeNotifications.single(),
        )
        val mirror = NotificationMirroring(platform)
        runBlocking { mirror.sourceChanged() }
        assertEquals(1, receiver.records.size)

        mirror.recipientsChanged()
        runBlocking { mirror.sourceChanged() }

        assertEquals(2, receiver.records.size)
        assertEquals(2, receiver.snapshots.size)
    }

    /** Posts a notification the listener sees, as an app would. */
    private fun post(
        id: Int,
        build: Notification.Builder.() -> Unit,
    ) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("chat", "Chat", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(id, Notification.Builder(context, "chat").setSmallIcon(android.R.drawable.ic_dialog_info).apply(build).build())
        val posted = manager.activeNotifications.single { it.id == id }
        // An app posting again under the same ID replaces its notification.
        platform.listener!!.cancelNotification(posted.key)
        shadowOf(platform.listener!!).addActiveNotification(posted)
    }

    /** A dismissal the paired browser left at the receiver, sealed with the key this phone gave it. */
    private fun leaveDismissal(
        record: String,
        revision: Long,
    ) {
        val content =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("type", "dismissal").put("origin", "https://$RECEIVER_HOST")
                .put("owner", "owner").put("installation", "phone").put("browserId", "first").put("id", "dismissal")
                .put("record", record).put("revision", revision).put("sentAt", System.currentTimeMillis())
        val key =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(ByteArray(32) { 7 }, "HmacSHA256")) }
                .doFinal("text-key:first".toByteArray())
        val jwe =
            JWEObject(JWEHeader.Builder(JWEAlgorithm.DIR, EncryptionMethod.A256GCM).keyID("first").build(), Payload(content.toString()))
                .apply { encrypt(DirectEncrypter(key)) }.serialize()
        receiver.dismissals["dismissal"] =
            JSONObject().put("id", "dismissal").put("browserId", "first").put("record", record).put("revision", revision).put("jwe", jwe)
    }

    private fun titles() = platform.listener!!.activeNotifications.map { it.notification.extras.getString("android.title") }

    /** Syncs as the mirroring loop does, and returns the record IDs in the published snapshot, newest first. */
    private fun sync(mirror: NotificationMirroring): List<String> {
        runBlocking { mirror.sourceChanged() }
        assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
        val records = verified(receiver.snapshots.last()).getJSONArray("records")
        return (0 until records.length()).map { records.getJSONObject(it).getString("id") }
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aDismissalCancelsTheNotificationAtTheSyncedRevisionAndIsDoneOnceTheNextSyncDropsIt() {
        platform.enabled = true
        post(1) { setContentTitle("Ana").setContentText("Lunch?") }
        val mirror = NotificationMirroring(platform)
        val record = sync(mirror).single()
        var changed = 0
        // The owner saw an older revision.
        assertTrue(platform.dismiss(record, 7) { changed++ })
        assertEquals(1, platform.listener!!.activeNotifications.size)
        assertFalse(platform.dismiss(record, 8) { changed++ })
        assertEquals(0, platform.listener!!.activeNotifications.size)
        assertEquals(1, changed)
        // Not done, and not cancelled again, until a sync drops the record.
        assertFalse(platform.dismiss(record, 8) { changed++ })
        assertEquals(1, changed)
        assertEquals(emptyList<String>(), sync(mirror))
        assertTrue(platform.dismiss(record, 8) { changed++ })
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aNotificationThatChangedSinceTheLastSyncSurvivesADismissalOfWhatTheOwnerSaw() {
        platform.enabled = true
        post(1) { setContentTitle("Ana").setContentText("Lunch?") }
        val mirror = NotificationMirroring(platform)
        val record = sync(mirror).single()
        post(1) { setContentTitle("Ana").setContentText("Are you there?") }
        var changed = 0
        assertFalse(platform.dismiss(record, 8) { changed++ })
        assertEquals(listOf("Ana"), titles())
        // The sync that lists its new content is wanted, and settles the dismissal.
        assertEquals(1, changed)
        assertEquals(listOf(record), sync(mirror))
        assertTrue(platform.dismiss(record, 8) { changed++ })
        assertEquals(listOf("Ana"), titles())
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aDismissalWaitsForADisconnectedListenerHoweverLongThatTakes() {
        platform.enabled = true
        post(1) { setContentTitle("Ana") }
        val record = sync(NotificationMirroring(platform)).single()
        val listener = platform.listener
        platform.listener = null
        assertFalse(platform.dismiss(record, 8) {})
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        assertFalse(platform.dismiss(record, 8) {})
        platform.listener = listener
        assertFalse(platform.dismiss(record, 8) {})
        assertEquals(emptyList<String>(), titles())
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aRestartedAppAppliesADismissalBeforeItsFirstSync() {
        platform.enabled = true
        post(1) { setContentTitle("Ana") }
        val record = sync(NotificationMirroring(platform)).single()
        val listener = platform.listener
        platform = AndroidMirroringPlatform(context)
        platform.listener = listener
        leaveDismissal(record, 8)
        runBlocking { platform.collectTexts(null) {} }
        assertEquals(emptyList<String>(), titles())
        assertEquals(setOf("dismissal"), receiver.dismissals.keys)
        sync(NotificationMirroring(platform))
        runBlocking { platform.collectTexts(null) {} }
        assertEquals(emptySet<String>(), receiver.dismissals.keys)
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aNotificationPostedAgainUnchangedEndsItsDismissalAndCanBeDismissedAgain() {
        platform.enabled = true
        post(1) { setContentTitle("Ana").setWhen(1_000) }
        val mirror = NotificationMirroring(platform)
        val record = sync(mirror).single()
        assertFalse(platform.dismiss(record, 8) {})
        assertEquals(emptyList<String>(), titles())
        post(1) { setContentTitle("Ana").setWhen(1_000) }
        // Without a sync since, nobody knows yet whether the record went.
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        assertFalse(platform.dismiss(record, 8) {})
        assertEquals(listOf(record), sync(mirror))
        assertTrue(platform.dismiss(record, 8) {})
        assertEquals(listOf("Ana"), titles())
        // The owner's next attempt cancels it again.
        assertFalse(platform.dismiss(record, 8) {})
        assertEquals(emptyList<String>(), titles())
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun theProcessorStaysAwakeUntilTheSyncADismissalStartedIsReflected() {
        platform.enabled = true
        post(1) { setContentTitle("Ana") }
        val mirror = NotificationMirroring(platform)
        val record = sync(mirror).single()
        leaveDismissal(record, 8)
        runBlocking { platform.collectTexts(null) {} }
        val lock = ShadowPowerManager.getLatestWakeLock()!!
        assertTrue(lock.isHeld)
        // Another listing handled before that sync doesn't end it.
        runBlocking { platform.collectTexts(null) {} }
        assertTrue(lock.isHeld)
        sync(mirror)
        runBlocking { platform.collectTexts(null) {} }
        assertEquals(emptySet<String>(), receiver.dismissals.keys)
        assertFalse(lock.isHeld)
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aDismissalDuringABackoffSyncsAtOnceButOnlyOnceWhileSyncsKeepFailing() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val listener = platform.listener
        val runtime = MirroringRuntime.get(context)
        platform = runtime.platform
        platform.listener = listener
        platform.enabled = true

        fun pass(seconds: Int) =
            repeat(seconds) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                Thread.sleep(20)
            }

        fun passUntil(done: () -> Boolean) = repeat(500) { if (!done()) pass(1) }
        post(1) { setContentTitle("Ana") }
        runtime.changed()
        passUntil { runtime.mirror.status.value.readiness == MirroringReadiness.SYNCED }
        val record = verified(receiver.snapshots.single()).getJSONArray("records").getJSONObject(0).getString("id")

        platform.retryState = MirroringRetryState(failures = 8, notBefore = System.currentTimeMillis() + 3_600_000)
        receiver.onSnapshot = { throw IOException("Synthetic offline receiver") }
        leaveDismissal(record, 8)
        passUntil { receiver.refused > 0 }
        pass(60)
        assertEquals(emptyList<String>(), titles())
        assertEquals(1, receiver.refused)
        assertEquals(setOf("dismissal"), receiver.dismissals.keys)

        receiver.onSnapshot = {}
        runtime.syncNow()
        passUntil { receiver.dismissals.isEmpty() }
        assertEquals(emptySet<String>(), receiver.dismissals.keys)
        platform.enabled = false
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun dismissingTheLastNotificationOfAGroupAlsoDismissesItsSummary() {
        platform.enabled = true
        post(1) { setContentTitle("Ana").setGroup("chats").setWhen(2_000) }
        post(2) { setContentTitle("1 new message").setGroup("chats").setGroupSummary(true).setWhen(1_000) }
        post(3) { setContentTitle("Ben").setGroup("other").setWhen(500) }
        val records = sync(NotificationMirroring(platform))
        assertFalse(platform.dismiss(records.first(), 8) {})
        assertEquals(listOf("Ben"), titles())
    }

    @Test
    fun aDismissedPushedTextLeavesThePhonesList() {
        platform.enabled = true
        platform.pushText("Buy milk")
        val record = sync(NotificationMirroring(platform)).single()
        assertFalse(platform.dismiss(record, 8) {})
        assertEquals(emptyList<PushedText>(), runBlocking { platform.pushedTexts() })
    }

    /** The phone's screen and lock, as Android reports them. */
    private fun phone(
        interactive: Boolean,
        locked: Boolean,
    ) {
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(interactive)
        shadowOf(context.getSystemService(KeyguardManager::class.java)).apply {
            setIsDeviceLocked(locked)
            setKeyguardLocked(locked)
        }
    }

    @Test
    fun aPhoneThatMaySyncWaitsForBrowsersEvenLockedUnlessItSyncsOnlyWhileUnlocked() {
        saveIdentity { put(PairingProtocol.SIGNS_WHILE_LOCKED, true) }
        platform.enabled = true
        phone(interactive = false, locked = true)
        assertTrue(platform.waitsForBrowsers())
        platform.syncOnlyWhileUnlocked = true
        assertFalse(platform.waitsForBrowsers())
        // The screen goes off before the phone locks, and the wait stops then.
        phone(interactive = false, locked = false)
        assertFalse(platform.waitsForBrowsers())
        phone(interactive = true, locked = false)
        assertTrue(platform.waitsForBrowsers())
        platform.enabled = false
        assertFalse(platform.waitsForBrowsers())
    }

    @Test
    fun aListingFromTheReceiverKeepsTheProcessorAwakeOnlyWhileItIsHandled() {
        platform.enabled = true
        assertEquals(null, ShadowPowerManager.getLatestWakeLock())
        assertEquals(Collected("v1"), runBlocking { platform.collectTexts(null) {} })
        val lock = ShadowPowerManager.getLatestWakeLock()!!
        assertEquals(1, shadowOf(lock).timesHeld)
        // Nothing to handle, as when a hold ends unchanged every 10 minutes.
        assertFalse(lock.isHeld)
    }

    private fun saveIdentity(change: JSONObject.() -> Unit = {}) {
        val state =
            JSONObject().put("owner", "owner").put("origin", "https://$RECEIVER_HOST").put("installation", "phone")
                .put("publicKey", JSONObject(phone.toPublicJWK().toJSONString())).put("enrolled", true)
                .put(PairingProtocol.APPROVED_BROWSERS, JSONObject().put("first", JSONObject(browser.toPublicJWK().toJSONString())))
        PairingIdentityStore(context).save(state.apply(change))
    }

    private fun publish(
        records: List<MirroringSource>,
        state: String,
    ) = runBlocking { platform.publish(records, state, 0) { true } }

    private fun verified(jws: String): JSONObject {
        val parsed = JWSObject.parse(jws)
        assertTrue(parsed.verify(ECDSAVerifier(phone.toECPublicKey())))
        return JSONObject(parsed.payload.toString())
    }
}

/** The receiver's session, record and snapshot routes for one phone and one paired browser. */
private class PublicationReceiver(
    private val phone: ECKey,
    private val browser: ECKey,
) {
    val requests = mutableListOf<String>()
    val records = mutableListOf<String>()
    val snapshots = mutableListOf<String>()

    /** Waiting dismissals: ID to their listing. */
    val dismissals = linkedMapOf<String, JSONObject>()
    var onRecord: () -> Unit = {}
    var onApproval: () -> Unit = {}
    var onSnapshot: () -> Unit = {}
    var refused = 0

    @Synchronized
    fun answer(
        path: String,
        body: String,
    ): JSONObject {
        requests.add(path)
        return when (path) {
            "/api/mirroring/session" ->
                JSONObject().put("protocol", PairingProtocol.VERSION).put("owner", "owner").put("origin", "https://$RECEIVER_HOST")
                    .put(
                        "phone",
                        JSONObject().put("installation", "phone").put("publicKey", JSONObject(phone.toPublicJWK().toJSONString()))
                            .put("sequence", 3).put("epoch", 3),
                    )
                    .put("notificationRevision", 7 + snapshots.size)
                    .put(
                        "recipients",
                        JSONArray().put(
                            JSONObject().put("browserId", "first").put("publicKey", JSONObject(browser.toPublicJWK().toJSONString())),
                        ),
                    )
            "/api/mirroring/approvals" -> {
                assertEquals("approval", JSONObject(body).getString("jws"))
                onApproval()
                JSONObject().put("requestId", "request")
            }
            "/api/mirroring/records" -> {
                records.add(JSONObject(body).getString("jws"))
                onRecord()
                JSONObject().put("staged", true)
            }
            "/api/mirroring/snapshots" -> {
                val jws = JSONObject(body).getString("jws")
                refused++
                onSnapshot()
                refused--
                snapshots.add(jws)
                JSONObject().put("jws", jws).put("acceptedAt", 1_234L)
            }
            "/api/mirroring/texts" ->
                JSONObject().put("texts", JSONArray()).put("dismissals", JSONArray(dismissals.values))
                    .put("version", if (dismissals.isEmpty()) "v1" else "v2")
            "/api/mirroring/texts/collected" -> {
                val ids = JSONObject(JWSObject.parse(JSONObject(body).getString("jws")).payload.toString()).getJSONArray("ids")
                (0 until ids.length()).forEach { dismissals.remove(ids.getString(it)) }
                JSONObject().put("collected", true)
            }
            else -> error("Unexpected receiver route $path")
        }
    }
}
