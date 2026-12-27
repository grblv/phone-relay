package dev.phonerelay

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.BadParcelableException
import android.os.Build
import android.os.Bundle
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
import org.robolectric.util.ReflectionHelpers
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
    private lateinit var browserRequests: BrowserRequests

    /** How many syncs [browserRequests] asked for. */
    private var asked = 0
    private val notification = MirroringSource("record", "Synthetic", "Title", "Private body", 1)

    @Before
    fun installPairedPhone() {
        MirroringRuntime::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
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

    /** The owner approved a second browser that hasn't confirmed yet, and until it does the receiver refuses every sync. */
    private fun approveSecondBrowser() {
        saveIdentity {
            put("lastRequest", "request").put(PairingProtocol.UNCONFIRMED_BROWSER, "second")
            getJSONObject(PairingProtocol.APPROVED_BROWSERS).put("second", JSONObject())
        }
        receiver.approval = "approved"
        receiver.onSnapshot = { if (receiver.approval == "approved") throw ReceiverOperationRejected(409) }
    }

    @Test
    fun aSyncRefusedWhileAnApprovedBrowserMayStillConfirmWaitsForItAndIsNoFailure() {
        approveSecondBrowser()
        platform.enabled = true
        val mirror = NotificationMirroring(platform)

        repeat(2) { pass ->
            runBlocking { mirror.sourceChanged() }
            assertEquals("pass $pass", MirroringStatus(MirroringReadiness.AWAITING_BROWSER), mirror.status.value)
            assertTrue("a worker retries it", mirror.retryNeeded)
        }
        assertEquals("the second pass keeps to the wait between retries", 1, receiver.refused)
    }

    @Test
    fun aSyncUnderWayWhileTheOwnerApprovesABrowserWaitsForThatBrowserToo() {
        platform.enabled = true
        receiver.onSnapshot = {
            approveSecondBrowser()
            throw ReceiverOperationRejected(409)
        }
        val mirror = NotificationMirroring(platform)
        runBlocking { mirror.sourceChanged() }
        assertEquals(MirroringReadiness.AWAITING_BROWSER, mirror.status.value.readiness)
    }

    @Test
    fun aRefusedCleanupDoesNotWaitForABrowser() {
        approveSecondBrowser()
        assertThrows(ReceiverOperationRejected::class.java) { publish(emptyList(), "stopped") }
    }

    @Test
    fun anyOtherRefusalOfASyncStaysAFailure() {
        platform.enabled = true
        receiver.onSnapshot = { throw ReceiverOperationRejected(409) }
        val withoutApproval = NotificationMirroring(platform)
        runBlocking { withoutApproval.sourceChanged() }
        assertEquals(MirroringReadiness.FAILED, withoutApproval.status.value.readiness)

        approveSecondBrowser()
        receiver.onSnapshot = { throw ReceiverOperationRejected(500) }
        platform.retryState = MirroringRetryState()
        val brokenReceiver = NotificationMirroring(platform)
        runBlocking { brokenReceiver.sourceChanged() }
        assertEquals(MirroringReadiness.FAILED, brokenReceiver.status.value.readiness)
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aSyncThatWaitsForABrowserRunsAsSoonAsItsApprovalHasRunOut() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val listener = platform.listener
        val runtime = MirroringRuntime.get(context)
        platform = runtime.platform
        platform.listener = listener
        approveSecondBrowser()
        platform.enabled = true

        fun readinessAfter(
            seconds: Int,
            until: MirroringReadiness? = null,
        ): MirroringReadiness {
            for (second in 1..seconds) {
                if (runtime.mirror.status.value.readiness == until) break
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                Thread.sleep(20)
            }
            return runtime.mirror.status.value.readiness
        }
        runtime.changed()
        assertEquals(MirroringReadiness.AWAITING_BROWSER, readinessAfter(200, until = MirroringReadiness.AWAITING_BROWSER))
        // By now the wait between retries has grown long.
        readinessAfter(5)
        platform.retryState = platform.retryState.copy(notBefore = System.currentTimeMillis() + 3_600_000)
        assertEquals(MirroringReadiness.AWAITING_BROWSER, readinessAfter(5))

        receiver.approval = null
        val check = AndroidPhonePairing.confirmation(context, authorized = { true }) {}
        assertEquals(BrowserConfirmation.STOPPED, runBlocking { check.await(System.currentTimeMillis() + 60_000) })
        assertEquals(MirroringReadiness.SYNCED, readinessAfter(200, until = MirroringReadiness.SYNCED))
        platform.enabled = false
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

    /** A dismissal of the [record] the paired browser last saw, left at the receiver and sealed with the key this phone gave it. */
    private fun leaveDismissal(
        record: String,
        revision: Long,
    ) {
        val seen = receiver.snapshots.flatMap { records(it) }.last { it.getString("id") == record }.getString("hash")
        val jwe = sealed("dismissal", "dismissal") { put("record", record).put("revision", revision).put("hash", seen) }
        receiver.dismissals["dismissal"] =
            JSONObject().put("id", "dismissal").put("browserId", "first").put("record", record).put("revision", revision).put("jwe", jwe)
    }

    /** What the paired browser seals with the key this phone gave it. */
    private fun sealed(
        type: String,
        id: String,
        change: JSONObject.() -> Unit,
    ): String {
        val content =
            JSONObject().put("protocol", PairingProtocol.VERSION).put("type", type).put("origin", "https://$RECEIVER_HOST")
                .put("owner", "owner").put("installation", "phone").put("browserId", "first").put("id", id)
                .put("sentAt", System.currentTimeMillis()).apply(change)
        return JWEObject(JWEHeader.Builder(JWEAlgorithm.DIR, EncryptionMethod.A256GCM).keyID("first").build(), Payload(content.toString()))
            .apply { encrypt(DirectEncrypter(phoneHmac("text-key:first"))) }.serialize()
    }

    private fun phoneHmac(source: String): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(ByteArray(32) { 7 }, "HmacSHA256")) }.doFinal(source.toByteArray())

    /** As browsers know [packageName] from its records. */
    private fun appId(packageName: String) = phoneHmac("app:$packageName").joinToString("") { "%02x".format(it) }

    /** A mute the paired browser left at the receiver. */
    private fun leaveMute(
        packageName: String = context.packageName,
        id: String = "mute",
    ) {
        val jwe = sealed("mute", id) { put("appId", appId(packageName)) }
        receiver.mutes[id] = JSONObject().put("id", id).put("browserId", "first").put("jwe", jwe)
    }

    /** Mirroring with [browserRequests], connected as the runtime does it. */
    private fun mirroring(): NotificationMirroring {
        lateinit var mirror: NotificationMirroring
        browserRequests =
            BrowserRequests(
                carriedOutMutes(context),
                newPorts = { platform.browserRequestPorts {} },
                turnOff = { mirror.setAppSelected(it, false) },
                sync = { asked++ },
            )
        mirror = NotificationMirroring(platform, browserRequests::syncStarted, browserRequests::syncAccepted)
        return mirror
    }

    /** Starts the app again: what it kept only in memory is gone. */
    private fun restart(): NotificationMirroring {
        val listener = platform.listener
        platform = AndroidMirroringPlatform(context).also { it.listener = listener }
        return mirroring()
    }

    private fun collect() = browserRequests.collectOnce()

    /** Leaves a dismissal of [record], which was synced at [revision], and collects it. True once it is settled. */
    private fun dismiss(
        record: String,
        revision: Long = 8,
    ): Boolean {
        leaveDismissal(record, revision)
        collect()
        return receiver.dismissals.isEmpty()
    }

    private fun titles() = platform.listener!!.activeNotifications.map { it.notification.extras.getString("android.title") }

    /** Syncs as the mirroring loop does, and returns the record IDs in the published snapshot, newest first. */
    private fun sync(mirror: NotificationMirroring): List<String> {
        runBlocking { mirror.sourceChanged() }
        assertEquals(MirroringReadiness.SYNCED, mirror.status.value.readiness)
        return records(receiver.snapshots.last()).map { it.getString("id") }
    }

    private fun records(snapshot: String): List<JSONObject> =
        verified(snapshot).getJSONArray("records").let { records -> (0 until records.length()).map(records::getJSONObject) }

    /** Makes the posted notification [id] throw when its title is read, as one holding its app's own classes can. */
    private fun makeUnreadable(id: Int) =
        platform.listener!!.activeNotifications.single { it.id == id }.notification.extras.putCharSequence(
            Notification.EXTRA_TITLE,
            object : CharSequence {
                override val length get() = throw BadParcelableException("Synthetic")

                override fun get(index: Int) = throw BadParcelableException("Synthetic")

                override fun subSequence(
                    startIndex: Int,
                    endIndex: Int,
                ) = throw BadParcelableException("Synthetic")
            },
        )

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aNotificationThatCannotBeReadIsLeftOutAndCountedWhileTheOthersSync() {
        platform.enabled = true
        post(1) { setContentTitle("Ana") }
        post(2) { setContentTitle("Hostile") }
        makeUnreadable(2)
        assertEquals(1, sync(NotificationMirroring(platform)).size)
        val observed = runBlocking { platform.activeNotifications(MirroringFilter(emptySet(), false)) }
        assertEquals(listOf("Ana"), observed.records.map { it.title })
        assertEquals(1, observed.omitted)
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aCastCardIsLeftOutFromAndroid13WithoutBeingCountedAsMissing() {
        platform.enabled = true
        post(1) { setContentTitle("Security alert") }
        post(2) { addExtras(Bundle().apply { putCharSequence("android.mediaRemoteDevice", "Living room TV") }) }
        assertEquals(2, sync(NotificationMirroring(platform)).size)
        // The fake receiver works with one Android version per class, so only the reported version changes.
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 33)
        val observed =
            try {
                runBlocking { platform.activeNotifications(MirroringFilter(emptySet(), false)) }
            } finally {
                ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 28)
            }
        assertEquals(listOf("Security alert"), observed.records.map { it.title })
        assertEquals(0, observed.omitted)
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aDismissalOfANotificationThatCanNoLongerBeReadWaitsForTheSyncThatLeavesItOut() {
        platform.enabled = true
        post(1) { setContentTitle("Ana") }
        val mirror = mirroring()
        val record = sync(mirror).single()
        makeUnreadable(1)
        assertFalse(dismiss(record))
        assertEquals(1, platform.listener!!.activeNotifications.size)
        assertEquals(emptyList<String>(), sync(mirror))
        assertTrue(dismiss(record))
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aDismissalCancelsTheNotificationAtTheSyncedRevisionAndIsDoneOnceTheNextSyncDropsIt() {
        platform.enabled = true
        post(1) { setContentTitle("Ana").setContentText("Lunch?") }
        val mirror = mirroring()
        val record = sync(mirror).single()
        // The owner saw an older revision.
        assertTrue(dismiss(record, revision = 7))
        assertEquals(1, platform.listener!!.activeNotifications.size)
        assertFalse(dismiss(record))
        assertEquals(0, platform.listener!!.activeNotifications.size)
        assertEquals(1, asked)
        // Not done, and not cancelled again, until a sync drops the record.
        assertFalse(dismiss(record))
        assertEquals(1, asked)
        assertEquals(emptyList<String>(), sync(mirror))
        assertTrue(dismiss(record))
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aNotificationThatChangedSinceTheLastSyncSurvivesADismissalOfWhatTheOwnerSaw() {
        platform.enabled = true
        post(1) { setContentTitle("Ana").setContentText("Lunch?") }
        val mirror = mirroring()
        val record = sync(mirror).single()
        post(1) { setContentTitle("Ana").setContentText("Are you there?") }
        assertFalse(dismiss(record))
        assertEquals(listOf("Ana"), titles())
        // The sync that lists its new content is wanted, and settles the dismissal.
        assertEquals(1, asked)
        assertEquals(listOf(record), sync(mirror))
        assertTrue(dismiss(record))
        assertEquals(listOf("Ana"), titles())
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aDismissalWaitsForADisconnectedListenerHoweverLongThatTakes() {
        platform.enabled = true
        post(1) { setContentTitle("Ana") }
        val record = sync(mirroring()).single()
        val listener = platform.listener
        platform.listener = null
        assertFalse(dismiss(record))
        val lock = ShadowPowerManager.getLatestWakeLock()!!
        assertTrue(lock.isHeld)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(11))
        assertFalse(lock.isHeld)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        assertFalse(dismiss(record))
        platform.listener = listener
        assertFalse(dismiss(record))
        assertEquals(emptyList<String>(), titles())
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aRestartedAppAppliesADismissalBeforeItsFirstSync() {
        platform.enabled = true
        post(1) { setContentTitle("Ana") }
        val record = sync(mirroring()).single()
        val mirror = restart()
        leaveDismissal(record, 8)
        collect()
        assertEquals(emptyList<String>(), titles())
        assertEquals(setOf("dismissal"), receiver.dismissals.keys)
        sync(mirror)
        collect()
        assertEquals(emptySet<String>(), receiver.dismissals.keys)
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aDismissalThatNoSyncFollowsKeepsTheProcessorAwakeForTenSeconds() {
        platform.enabled = true
        post(1) { setContentTitle("Ana") }
        leaveDismissal(sync(mirroring()).single(), 8)
        collect()
        val lock = ShadowPowerManager.getLatestWakeLock()!!
        ShadowSystemClock.advanceBy(Duration.ofSeconds(9))
        assertTrue(lock.isHeld)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        assertFalse(lock.isHeld)
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun theProcessorStaysAwakeUntilADismissalIsAcknowledged() {
        platform.enabled = true
        post(1) { setContentTitle("Ana") }
        val mirror = mirroring()
        val record = sync(mirror).single()
        leaveDismissal(record, 8)
        collect()
        val lock = ShadowPowerManager.getLatestWakeLock()!!
        assertTrue(lock.isHeld)
        // Another listing handled before that sync doesn't end it.
        collect()
        assertTrue(lock.isHeld)
        sync(mirror)
        collect()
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
    fun aSyncThatWaitsOutALongOutageRunsAsSoonAsTheReceiverAnswersAgain() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val listener = platform.listener
        val runtime = MirroringRuntime.get(context)
        platform = runtime.platform
        platform.listener = listener
        platform.enabled = true

        fun passUntil(done: () -> Boolean) =
            repeat(200) {
                if (!done()) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                    Thread.sleep(20)
                }
            }
        receiver.online = false
        platform.retryState = MirroringRetryState(failures = 11, notBefore = System.currentTimeMillis() + 18_000_000)
        runtime.changed()
        passUntil { receiver.requests.size > 1 }
        assertEquals(setOf("/api/mirroring/texts"), receiver.requests.toSet())
        assertEquals(MirroringReadiness.FAILED, runtime.mirror.status.value.readiness)

        receiver.online = true
        passUntil { runtime.mirror.status.value.readiness == MirroringReadiness.SYNCED }
        assertEquals(1, receiver.snapshots.size)
        platform.enabled = false
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun dismissingTheLastNotificationOfAGroupAlsoDismissesItsSummary() {
        platform.enabled = true
        post(1) { setContentTitle("Ana").setGroup("chats").setWhen(2_000) }
        post(2) { setContentTitle("1 new message").setGroup("chats").setGroupSummary(true).setWhen(1_000) }
        post(3) { setContentTitle("Ben").setGroup("other").setWhen(500) }
        val records = sync(mirroring())
        assertFalse(dismiss(records.first()))
        assertEquals(listOf("Ben"), titles())
    }

    @Test
    fun aDismissedPushedTextLeavesThePhonesList() {
        platform.enabled = true
        platform.pushText("Buy milk")
        val record = sync(mirroring()).single()
        assertFalse(dismiss(record))
        assertEquals(emptyList<PushedText>(), runBlocking { platform.pushedTexts() })
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aMuteTurnsTheAppOffAndIsAcknowledgedOnceASyncLeavesAllOfItsRecordsOut() {
        platform.enabled = true
        post(1) { setContentTitle("Ana") }
        post(2) { setContentTitle("Song").setOngoing(true) }
        val mirror = mirroring()
        assertEquals(2, sync(mirror).size)
        leaveMute()
        collect()
        assertEquals(1, asked)
        assertEquals(setOf(context.packageName), platform.excludedPackages)
        // Saved, not only in memory, before the receiver forgets the mute.
        assertEquals(setOf(context.packageName), AndroidMirroringPlatform(context).excludedPackages)
        assertEquals(setOf("mute"), receiver.mutes.keys)
        val lock = ShadowPowerManager.getLatestWakeLock()!!
        assertTrue(lock.isHeld)

        receiver.onSnapshot = { throw IOException("Synthetic offline receiver") }
        runBlocking { mirror.sourceChanged() }
        collect()
        assertEquals(1, asked)
        assertEquals(setOf("mute"), receiver.mutes.keys)

        receiver.onSnapshot = {}
        mirror.syncNow()
        assertEquals(emptyList<String>(), sync(mirror))
        collect()
        assertEquals(1, asked)
        assertEquals(emptySet<String>(), receiver.mutes.keys)
        assertFalse(lock.isHeld)
        // The phone itself still shows them.
        assertEquals(setOf("Ana", "Song"), titles().toSet())
    }

    @Test
    fun disconnectingThePhoneForgetsTheMutesItCarriedOut() {
        platform.enabled = true
        val mirror = mirroring()
        sync(mirror)
        leaveMute()
        collect()
        // Turning mirroring off keeps them: the receiver may list the mute again once it is back on.
        platform.enabled = false
        assertEquals(setOf("mute"), carriedOutMutes(context).all.keys)
        PhoneResetStore(context).run {
            begin { }
            finishLocal()
        }
        assertEquals(emptySet<String>(), carriedOutMutes(context).all.keys)
    }

    @Test
    fun mutesInOneListingTurnOffAppsThatHaveNoNotification() {
        platform.enabled = true
        val apps = setOf("com.example.camera", "com.example.maps")
        apps.forEach { shadowOf(context.packageManager).installPackage(installed(it)) }
        val mirror = mirroring()
        sync(mirror)
        apps.forEach { leaveMute(it, id = it.substringAfterLast('.')) }
        collect()
        assertEquals(apps, platform.excludedPackages)
        sync(mirror)
        collect()
        assertEquals(emptySet<String>(), receiver.mutes.keys)
    }

    private fun installed(name: String) =
        PackageInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply { packageName = name }
        }

    @Test
    fun aMuteForAnAppThatIsAlreadyOffKeepsItOffAndIsAcknowledgedAfterTheNextSync() {
        platform.enabled = true
        val mirror = mirroring()
        mirror.setAppSelected(context.packageName, false)
        sync(mirror)
        leaveMute()
        collect()
        assertEquals(1, asked)
        sync(mirror)
        collect()
        assertEquals(setOf(context.packageName), platform.excludedPackages)
        assertEquals(emptySet<String>(), receiver.mutes.keys)
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aMuteReachesALockedPhoneAndKeepsTheOwnersChangeMadeAtTheSameTime() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        saveIdentity { put(PairingProtocol.SIGNS_WHILE_LOCKED, true) }
        val listener = platform.listener
        val runtime = MirroringRuntime.get(context)
        platform = runtime.platform
        platform.listener = listener
        platform.enabled = true
        phone(interactive = false, locked = true)

        fun passUntil(done: () -> Boolean) =
            repeat(500) {
                if (!done()) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                    Thread.sleep(20)
                }
            }
        post(1) { setContentTitle("Ana") }
        leaveMute()
        runtime.changed()
        // The mute waits for the main thread, where the owner's change comes first.
        passUntil { receiver.requests.contains("/api/mirroring/texts") }
        runtime.setAppSelected("com.example.other", false)
        passUntil { receiver.mutes.isEmpty() }
        assertEquals(emptySet<String>(), receiver.mutes.keys)
        assertEquals(setOf(context.packageName, "com.example.other"), platform.excludedPackages)
        assertEquals(0, verified(receiver.snapshots.last()).getJSONArray("records").length())
        assertEquals(1, context.getSystemService(NotificationManager::class.java).activeNotifications.size)
        platform.enabled = false
    }

    @Test
    @Config(sdk = [28], shadows = [MirroringTestNotificationsTest.ListenerWithoutRanking::class])
    fun aDismissalThatWaitsForTheListenerIsNotCollectedOverAndOver() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        shadowOf(context).grantPermissions("${context.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val listener = platform.listener
        val runtime = MirroringRuntime.get(context)
        platform = runtime.platform
        platform.listener = listener
        platform.enabled = true

        post(1) { setContentTitle("Ana") }

        fun collections() = receiver.requests.toList().count { it == "/api/mirroring/texts" }

        fun passUntil(done: () -> Boolean) = repeat(500) { if (!done()) pass(1) }
        // The screen is off and the phone not locked yet: it collects after each attempt to sync, but doesn't wait for more.
        platform.syncOnlyWhileUnlocked = true
        phone(interactive = false, locked = false)
        runtime.changed()
        passUntil { runtime.mirror.status.value.readiness == MirroringReadiness.SYNCED && collections() > 0 }
        pass(5)
        val record = verified(receiver.snapshots.single()).getJSONArray("records").getJSONObject(0).getString("id")
        platform.listener = null
        leaveDismissal(record, 8)
        receiver.requests.clear()
        runtime.changed()
        // Once for the change, and once for the sync that the dismissal asked for, which can't run without the listener.
        passUntil { collections() == 2 }
        pass(30)
        assertEquals(2, collections())
        assertEquals(setOf("dismissal"), receiver.dismissals.keys)
        platform.enabled = false
    }

    /** Lets the app run for [seconds] of its own time. */
    private fun pass(seconds: Int) =
        repeat(seconds) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            Thread.sleep(20)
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
        mirroring()
        assertEquals(null, ShadowPowerManager.getLatestWakeLock())
        collect()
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

    /** Waiting mutes: ID to their listing. */
    val mutes = linkedMapOf<String, JSONObject>()

    /** How the approval of the browser "second" stands; null once it has run out. */
    var approval: String? = null
    var onRecord: () -> Unit = {}
    var onApproval: () -> Unit = {}
    var onSnapshot: () -> Unit = {}
    var refused = 0
    var online = true

    @Synchronized
    fun answer(
        path: String,
        body: String,
    ): JSONObject {
        requests.add(path)
        if (!online) throw IOException("Synthetic offline receiver")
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
            "/api/mirroring/pairings/request" ->
                JSONObject().put("requestId", "request").put("browserId", "second")
                    .put("status", approval ?: throw ReceiverOperationRejected(410))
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
                JSONObject().put("texts", JSONArray()).put("dismissals", JSONArray(dismissals.values)).put("mutes", JSONArray(mutes.values))
                    .put("version", if (dismissals.isEmpty() && mutes.isEmpty()) "v1" else "v2")
            "/api/mirroring/texts/collected" -> {
                val ids = JSONObject(JWSObject.parse(JSONObject(body).getString("jws")).payload.toString()).getJSONArray("ids")
                (0 until ids.length()).forEach {
                    dismissals.remove(ids.getString(it))
                    mutes.remove(ids.getString(it))
                }
                JSONObject().put("collected", true)
            }
            else -> error("Unexpected receiver route $path")
        }
    }
}
