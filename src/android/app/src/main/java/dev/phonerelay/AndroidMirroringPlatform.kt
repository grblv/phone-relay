package dev.phonerelay

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.os.UserManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.service.notification.NotificationListenerService.Ranking
import android.service.notification.StatusBarNotification
import android.util.AtomicFile
import androidx.core.app.NotificationManagerCompat
import com.nimbusds.jose.util.Base64URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/**
 * Whether the phone may sign and publish now. Nothing runs before the first unlock after boot.
 * Afterwards a locked phone publishes only when the owner has not chosen to sync only while
 * unlocked and the installation's signing key works while locked. The preference is enforced by
 * the app; an older installation's key enforces unlocked-only use in the Keystore itself.
 */
internal fun publicationAllowed(
    userUnlocked: Boolean,
    deviceLocked: Boolean,
    syncOnlyWhileUnlocked: Boolean,
    signsWhileLocked: () -> Boolean,
): Boolean = userUnlocked && (!deviceLocked || !syncOnlyWhileUnlocked && signsWhileLocked())

/** Android observation, Keystore and HTTPS are hidden from the mirroring screen. */
class AndroidMirroringPlatform(private val context: Context) : MirroringPlatform {
    private val settings = context.getSharedPreferences("notification-mirroring", Context.MODE_PRIVATE)
    private val reset = PhoneResetStore(context)

    @Volatile private var identity: JSONObject? = null

    private val checkpoints get() = NotificationCheckpointStore(context)

    private val pushedTextStore get() = NotificationCheckpointStore(context, pushedTextFile(context))

    private val receivedTextStore get() = NotificationCheckpointStore(context, receivedTextFile(context))
    private val receivedTextNotifications = ReceivedTextNotifications(context)

    private val publicationLock = Any()
    private val appIcons = NotificationAppIcons(context.packageManager)
    private var publicationGeneration = 0L

    init {
        // Recover the crash window between durable intent and local deletion, before reading any retry content.
        if (!enabled || cleanup != null) checkpoints.clear()
        if (!enabled) eraseTexts()
    }

    private fun eraseTexts() {
        pushedTextStore.clear()
        receivedTextStore.clear()
        receivedTextNotifications.keep(emptySet())
    }

    override fun recipientsChanged() {
        synchronized(publicationLock) {
            publicationGeneration++
            checkpoints.clear()
        }
    }

    @Volatile var listener: MirroringNotificationListener? = null
    override var enabled: Boolean
        get() = settings.getBoolean("enabled", false) && !reset.localPending && !reset.connectionPending
        set(value) {
            synchronized(publicationLock) {
                if (value) check(reset.allows(reset.generation))
                val edit = settings.edit().putBoolean("enabled", value)
                if (!value && cleanup?.state != MirroringCleanupState.STOPPED) {
                    edit.putString("cleanup-state", "stopped").putBoolean("cleanup-pending", true)
                }
                check(edit.commit())
                if (!value) {
                    publicationGeneration++
                    checkpoints.clear()
                    eraseTexts()
                }
            }
        }

    override val undecided: Boolean get() = !settings.contains("enabled")

    /** Enrolled through the setup guide and not yet through to its end. */
    var settingUp: Boolean
        get() = settings.getBoolean("setting-up", false)
        set(value) = check(settings.edit().putBoolean("setting-up", value).commit())

    override var appsReviewed: Boolean
        get() = settings.getBoolean("apps-reviewed", false)
        set(value) {
            if (value != appsReviewed) settings.edit().putBoolean("apps-reviewed", value).apply()
        }

    override var cleanup: MirroringCleanup?
        get() =
            settings.getString("cleanup-state", null)?.let { saved ->
                MirroringCleanup(
                    MirroringCleanupState.entries.single { it.wireValue == saved },
                    settings.getBoolean("cleanup-pending", true),
                )
            }
        set(value) {
            synchronized(publicationLock) {
                val previous = cleanup
                if (value == previous) return
                check(
                    settings.edit().putString("cleanup-state", value?.state?.wireValue)
                        .putBoolean("cleanup-pending", value?.pending == true).commit(),
                )
                if (value?.pending == true && value != previous) {
                    publicationGeneration++
                    checkpoints.clear()
                }
            }
        }

    override var excludedPackages: Set<String>
        get() = settings.getStringSet("excluded-packages", emptySet())!!.toSet()
        set(value) {
            settings.edit().putStringSet("excluded-packages", value.toSet()).apply()
        }

    override var skipSilentNotifications: Boolean
        get() = settings.getBoolean("skip-silent", false)
        set(value) {
            settings.edit().putBoolean("skip-silent", value).apply()
        }

    override var retryState: MirroringRetryState
        get() =
            MirroringRetryState(
                settings.getInt("retry-failures", 0),
                settings.getLong("retry-at", 0),
                settings.getBoolean("credentials-rejected", false),
                MirroringReadiness.entries.firstOrNull { it.name == settings.getString("retry-reason", null) }
                    ?: MirroringReadiness.FAILED,
            )
        set(value) {
            check(
                settings.edit().putInt("retry-failures", value.failures).putLong("retry-at", value.notBefore)
                    .putBoolean("credentials-rejected", value.credentialsRejected).putString("retry-reason", value.reason.name).commit(),
            )
        }

    override fun installedApps(): List<InstalledMirroringApp> =
        context.packageManager.getInstalledApplications(0).map {
            InstalledMirroringApp(it.packageName, context.packageManager.getApplicationLabel(it).toString())
        }

    override fun resetFinished(): Boolean = reset.allows(reset.generation)

    /** Owner preference, off by default: when on, a locked phone waits for unlock before syncing. */
    var syncOnlyWhileUnlocked: Boolean
        get() = settings.getBoolean("sync-only-unlocked", false)
        set(value) {
            check(settings.edit().putBoolean("sync-only-unlocked", value).commit())
        }

    /** Whether this installation's signing key works while locked; false for older or unreadable state. */
    fun signsWhileLocked(): Boolean =
        runCatching { PairingIdentityStore(context).read()?.let(PairingProtocol::signsWhileLocked) }.getOrNull() == true

    fun unlockedOnlyChoice(): UnlockedOnlyChoice = unlockedOnlyChoice { PairingIdentityStore(context).read() }

    override fun storageAvailable(): Boolean =
        publicationAllowed(
            userUnlocked = context.getSystemService(UserManager::class.java).isUserUnlocked,
            deviceLocked = context.getSystemService(KeyguardManager::class.java).isDeviceLocked,
            syncOnlyWhileUnlocked = syncOnlyWhileUnlocked,
            signsWhileLocked = ::signsWhileLocked,
        )

    override fun hasAccess(): Boolean = NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    override fun listenerConnected() = listener != null

    /** Turning mirroring off erases the saved texts; the lock keeps a late write from bringing them back. */
    private fun changePushedTexts(change: (PushedTexts) -> Unit) =
        synchronized(publicationLock) {
            check(enabled)
            change(PushedTexts(pushedTextStore))
        }

    /**
     * The paired browsers, each with the owner's name for it. A browser this phone approved may never have finished
     * pairing, so the receiver must have listed it too; one being revoked no longer counts.
     */
    fun pairedBrowsers(): Map<String, String?> {
        val state = PairingIdentityStore(context).read() ?: return emptyMap()
        val approved = PairingProtocol.approvedBrowsers(state) ?: return emptyMap()
        val names = PairingProtocol.browserNames(state)
        val revoking = state.optJSONObject("revocation")?.getString("browserId")
        return listedBrowsers.filter { approved.has(it) && it != revoking }.associateWith { names[it] }
    }

    private var listedBrowsers: Set<String>
        get() = settings.getStringSet("listed-browsers", emptySet())!!.toSet()
        set(value) {
            if (value != listedBrowsers) check(settings.edit().putStringSet("listed-browsers", value).commit())
        }

    private fun eraseTextsForUnpairedBrowsers() {
        if (!enabled) return
        val browserIds = pairedBrowsers().keys
        changePushedTexts { it.keepFor(browserIds) }
        changeReceivedTexts { it.keepFor(browserIds) }
    }

    /** Like [changePushedTexts]; a text that goes takes its notification with it. */
    private fun changeReceivedTexts(change: (ReceivedTexts) -> Unit) =
        synchronized(publicationLock) {
            check(enabled)
            val texts = ReceivedTexts(receivedTextStore)
            change(texts)
            receivedTextNotifications.keep(texts.current().map { it.id }.toSet())
        }

    suspend fun receivedTexts(): List<ReceivedText> =
        withContext(Dispatchers.IO) {
            eraseTextsForUnpairedBrowsers()
            ReceivedTexts(receivedTextStore).current()
        }

    fun removeReceivedText(id: String) = changeReceivedTexts { it.remove(id) }

    fun unlocked() = receivedTextNotifications.unlocked()

    fun collectsTexts() = enabled && hasAccess() && storageAvailable()

    /** Collects what browsers left at the receiver; [after] makes it wait there for the next change. */
    suspend fun collectTexts(
        after: String?,
        received: () -> Unit,
    ): String? =
        withContext(Dispatchers.IO) {
            check(collectsTexts())
            val identities = PairingIdentityStore(context)
            val identity = checkNotNull(identities.read()?.takeIf { it.optBoolean("enrolled") }) { "Pair first" }
            val installation = identity.getString("installation")
            val browsers = pairedBrowsers()
            TextCollector(
                object : TextCollectionPorts {
                    override fun identity() = identity

                    override fun pairedBrowsers() = this@AndroidMirroringPlatform.pairedBrowsers().keys

                    override fun textKey(browserId: String) = textKeyBytes(installation, browserId)

                    override fun sign(command: JSONObject) = PairingProtocol.sign(command, identities.signingKey(installation))

                    override fun knows(id: String) = ReceivedTexts(receivedTextStore).knows(id)

                    override fun receive(text: ReceivedText) {
                        // One lock with the save, so turning mirroring off can't erase the text before it shows.
                        synchronized(publicationLock) {
                            changeReceivedTexts { it.add(text) }
                            receivedTextNotifications.show(text, browsers[text.browserId])
                        }
                        received()
                    }

                    override suspend fun call(
                        path: String,
                        body: JSONObject?,
                    ) = PairingReceiverClient(identity.getString("origin"))
                        .call(path, body, HELD_READ_TIMEOUT_MILLIS) { collectsTexts() && identities.current() }
                },
            ).collect(after)
        }

    fun pushText(
        text: String,
        browserId: String? = null,
    ) {
        require(browserId == null || browserId in pairedBrowsers()) { "That browser is no longer paired" }
        changePushedTexts { it.push(text, browserId) }
    }

    fun removePushedText(id: String) = changePushedTexts { it.remove(id) }

    override suspend fun pushedTexts() =
        withContext(Dispatchers.IO) {
            eraseTextsForUnpairedBrowsers()
            PushedTexts(pushedTextStore).current()
        }

    override suspend fun pushedTextsSynced(ids: Set<String>) {
        withContext(Dispatchers.IO) { if (enabled) changePushedTexts { it.synced(ids) } }
    }

    override fun postTestNotification(attempt: String) = MirroringTestNotifications.post(context, attempt)

    override fun testNotificationStage(
        attempt: String,
        filter: MirroringFilter,
    ): TestNotificationStage {
        if (context.packageName in filter.excludedPackages) return TestNotificationStage.FILTERED_APP
        val listener = listener ?: return TestNotificationStage.NOT_OBSERVED
        val sample =
            listener.activeNotifications?.singleOrNull { MirroringTestNotifications.attempt(context, it) == attempt }
                ?: return TestNotificationStage.NOT_OBSERVED
        val ranking = Ranking()
        val importance = if (listener.currentRanking?.getRanking(sample.key, ranking) == true) ranking.importance else null
        return if (filter.includes(context.packageName, importance)) {
            TestNotificationStage.AWAITING_UPLOAD
        } else {
            TestNotificationStage.FILTERED_IMPORTANCE
        }
    }

    override suspend fun recoverRecipientChange(): Boolean =
        withContext(Dispatchers.IO) {
            // A revocation may wait for the receiver; the texts for that browser don't.
            eraseTextsForUnpairedBrowsers()
            // Consent was saved by the unlocked management UI. Only finish that exact intent;
            // this path cannot choose a browser or create a new revocation/approval.
            val recovery =
                AndroidPhonePairing.recovery(
                    context,
                    authorized = { resetFinished() && storageAvailable() },
                    changed = { recipientsChanged() },
                )
            when (recovery.recover()) {
                RevocationRecovery.NONE, RevocationRecovery.RECOVERED -> false
                RevocationRecovery.CREDENTIALS_REJECTED -> throw OwnerLoginRefusedException()
                RevocationRecovery.PENDING -> throw RecipientRecoveryPendingException()
                RevocationRecovery.FAILED -> error("Saved recipient state unavailable")
            }
        }

    /** Carries the receiver session the pass read, so its synced publication needs no second read. */
    private class ReceiverPairing(paired: Boolean, val session: JSONObject) : MirroringPairing(paired)

    override suspend fun pairing(): MirroringPairing {
        identity = withContext(Dispatchers.IO) { PairingIdentityStore(context).read() }
        val state = identity ?: return MirroringPairing(false)
        if (!resetFinished() || !state.optBoolean("enrolled") || state.has("pending") || state.has("revocation")) {
            return MirroringPairing(false)
        }
        val session = session(state)
        val listed = PairingProtocol.recipientIds(session).toSet()
        withContext(Dispatchers.IO) { listedBrowsers = listed }
        return ReceiverPairing(listed.isNotEmpty(), session)
    }

    private suspend fun session(state: JSONObject): JSONObject {
        check(resetFinished())
        val session = PairingReceiverClient(state.getString("origin")).call("/api/mirroring/session")
        PairingProtocol.matchSession(state, session)
        return session
    }

    // Up to 200 notifications, each with HMACs, package lookups and icon encoding: kept off the main thread.
    override suspend fun activeNotifications(filter: MirroringFilter): MirroringObservation =
        withContext(Dispatchers.IO) { observe(filter) }

    private fun observe(filter: MirroringFilter): MirroringObservation {
        check(enabled && resetFinished() && hasAccess())
        val identities = opaqueIdentities()
        val listener = listener ?: error("Listener disconnected")
        val active = listener.activeNotifications ?: error("Listener disconnected")
        val rankings = listener.currentRanking
        val redactedText = redactedNotificationText()
        val personal =
            active.filter {
                val ranking = Ranking()
                val importance = if (rankings?.getRanking(it.key, ranking) == true) ranking.importance else null
                it.user == android.os.Process.myUserHandle() && filter.includes(it.packageName, importance) &&
                    !receivedTextNotifications.owns(it)
            }
        val records =
            personal.asSequence()
                .sortedWith(
                    compareByDescending<StatusBarNotification> {
                        normalizedNotificationTime(it.notification.`when`)
                    }.thenBy { it.key },
                )
                .take(200).map { notification ->
                    val app = runCatching { context.packageManager.getApplicationInfo(notification.packageName, 0) }.getOrNull()
                    AndroidNotificationContent.read(
                        notification.notification,
                        identities(notification.key),
                        app?.let { context.packageManager.getApplicationLabel(it) } ?: "Unknown app",
                        identities("app:${notification.packageName}"),
                        if (notification.isGroup) identities("group:${notification.groupKey}") else null,
                        redactedText,
                    ).copy(
                        appIcon = appIcons.icon(notification.packageName),
                        testAttempt = MirroringTestNotifications.attempt(context, notification),
                    )
                }.toList()
        return MirroringObservation(records, maxOf(0, personal.size - records.size))
    }

    /**
     * The text Android 15+ puts in a notification it redacted from this listener, in the system language.
     * shortcut: Android gives listeners no public redaction flag, so this reads a private framework string; recheck it on each new Android version.
     */
    @SuppressLint("DiscouragedApi")
    private fun redactedNotificationText(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return null
        val system = Resources.getSystem()
        val id = system.getIdentifier("redacted_notification_message", "string", "android")
        return if (id == 0) null else system.getString(id)
    }

    /** Loads the identity key once per observation rather than once per notification. */
    private fun opaqueIdentities(): (String) -> String {
        val mac = identityMac(identity?.getString("installation") ?: error("Pair first"))
        return { source -> mac.doFinal(source.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) } }
    }

    /** Secret to this phone and [browserId]. No notification identity starts with "text-key:", so none can equal it. */
    private fun textKeyBytes(
        installation: String,
        browserId: String,
    ): ByteArray = identityMac(installation).doFinal("text-key:$browserId".toByteArray(Charsets.UTF_8))

    private fun identityMac(installation: String): Mac {
        val alias = "phone-relay-notification-identity-$installation"
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keys.containsAlias(alias)) {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).build())
            }.generateKey()
        }
        return Mac.getInstance("HmacSHA256").apply { init(keys.getKey(alias, null) as SecretKey) }
    }

    override suspend fun publish(
        records: List<MirroringSource>,
        state: String,
        omitted: Int,
        pairing: MirroringPairing?,
        isCurrent: () -> Boolean,
    ): Long =
        withContext(Dispatchers.IO) {
            SnapshotPublisher(publicationPorts()).publish(records, state, omitted, (pairing as? ReceiverPairing)?.session, isCurrent)
        }

    private fun publicationPorts() =
        object : SnapshotPublicationPorts {
            // Captures the identity task's generation, not a newer generation observed after key loss.
            private val identities = PairingIdentityStore(context)

            override fun identity() = identities.read()?.also { this@AndroidMirroringPlatform.identity = it }

            override fun identityCurrent() = identities.current()

            override fun signingKey(installation: String) = identities.signingKey(installation)

            override fun textKey(
                installation: String,
                browserId: String,
            ) = Base64URL.encode(textKeyBytes(installation, browserId)).toString()

            override fun resetFinished() = this@AndroidMirroringPlatform.resetFinished()

            override fun capturing() = enabled && hasAccess() && listenerConnected()

            override fun checkpoint(synced: Boolean) =
                NotificationCheckpointStore(
                    context,
                    AtomicFile(File(context.noBackupFilesDir, if (synced) "notification-publication" else "notification-cleanup")),
                    generation = identities.generation,
                )

            override fun publicationGeneration() = synchronized(publicationLock) { publicationGeneration }

            override fun <T> fenced(
                generation: Long,
                block: () -> T,
            ): T =
                synchronized(publicationLock) {
                    check(generation == publicationGeneration)
                    block()
                }

            override suspend fun call(
                origin: String,
                path: String,
                body: JSONObject?,
                isCurrent: () -> Boolean,
            ) = PairingReceiverClient(origin).call(path, body, isCurrent = isCurrent)
        }

    fun requestListener() =
        android.service.notification.NotificationListenerService.requestRebind(
            ComponentName(context, MirroringNotificationListener::class.java),
        )
}

/** The receiver holds a request for up to 25 seconds. */
private const val HELD_READ_TIMEOUT_MILLIS = 40_000

enum class UnlockedOnlyChoice { NOT_ENROLLED, CHOOSABLE, FIXED_ON }

/**
 * What the saved identity allows for **Sync only while unlocked**. Older installations' keys only sign while
 * unlocked, and publication treats unreadable state the same way.
 */
internal fun unlockedOnlyChoice(read: () -> JSONObject?): UnlockedOnlyChoice {
    val state =
        try {
            read()
        } catch (_: Exception) {
            return UnlockedOnlyChoice.FIXED_ON
        }
    return when {
        state == null || !state.optBoolean("enrolled") -> UnlockedOnlyChoice.NOT_ENROLLED
        PairingProtocol.signsWhileLocked(state) -> UnlockedOnlyChoice.CHOOSABLE
        else -> UnlockedOnlyChoice.FIXED_ON
    }
}
