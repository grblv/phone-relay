package dev.phonerelay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One process-local runner coalesces source events; source plaintext is never queued on disk. */
class MirroringRuntime private constructor(private val context: Context) {
    val platform = AndroidMirroringPlatform(context.applicationContext)
    val mirror = NotificationMirroring(platform)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var running = false
    private var dirty = false
    private val mutableInventoryVersion = MutableStateFlow(0L)
    val inventoryVersion: StateFlow<Long> = mutableInventoryVersion
    private var watchingTexts: Job? = null

    /** A pass while the wait pauses after a failure, which ends the pause: a delay doesn't count while the phone sleeps. */
    private val passedWhilePaused = Channel<Unit>(Channel.CONFLATED)

    /** A sync the receiver accepted while a request waits there. */
    private val synced = Channel<Unit>(Channel.CONFLATED)
    private val mutableReceivedTextVersion = MutableStateFlow(0L)

    /** Advances when a text arrives, and after each sync: a text may be gone by then while the status stays the same. */
    val receivedTextVersion: StateFlow<Long> = mutableReceivedTextVersion

    private val mutableMuteVersion = MutableStateFlow(0L)

    /** Advances when a browser mutes an app. */
    val muteVersion: StateFlow<Long> = mutableMuteVersion

    init {
        MirroringRecoveryWorker.scheduleRenewal(context)
        scope.launch {
            withContext(Dispatchers.IO) {
                val reset = AndroidPhoneSecurityReset.get(context)
                try {
                    reset.resumeLocalReset()
                } catch (exception: Exception) {
                    if (exception is CancellationException) throw exception
                    // The durable journal keeps capture fenced and exposes incomplete local cleanup.
                } finally {
                    if (reset.status.value != PhoneResetStatus.NONE) PhoneResetWorker.enqueue(context)
                }
                try {
                    platform.eraseOldTexts()
                } catch (exception: Exception) {
                    if (exception is CancellationException) throw exception
                    // Unreadable now; the next sync or collection tries again.
                }
            }
        }
        context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scope.launch { changed() }
                }
            },
        )
        registerUnlockReceiver(context) {
            platform.unlocked()
            changed()
        }
        // The held request would otherwise outlast the screen by up to 10 minutes. The screen may come back on before the
        // phone locks, which Android doesn't announce as an unlock.
        ContextCompat.registerReceiver(
            context.applicationContext,
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    if (!platform.syncOnlyWhileUnlocked) return
                    if (intent.action == Intent.ACTION_SCREEN_OFF) {
                        watchingTexts?.cancel()
                    } else if (platform.waitsForBrowsers()) {
                        collectTexts()
                    }
                }
            },
            IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Dynamic registration works while the listener/runtime is alive, including when settings are closed.
        // A fresh process/listener connection always rebuilds current state and the full inventory.
        ContextCompat.registerReceiver(
            context.applicationContext,
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    mutableInventoryVersion.value++
                    changed()
                }
            },
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    fun changed() {
        mirror.sourceObserved()
        MirroringRecoveryWorker.enqueue(context, mirror.retryDelayMillis)
        // Main.immediate runs this at once on the main thread and hands any other caller's wake-up over to it,
        // so only the main thread touches the loop's flags.
        scope.launch {
            dirty = true
            if (running) return@launch
            running = true
            try {
                while (dirty) {
                    delay(300)
                    dirty = false
                    mirror.sourceChanged()
                    collectTexts()
                    withContext(Dispatchers.IO) {
                        if (AndroidPhoneSecurityReset.get(context).refresh() != PhoneResetStatus.NONE) PhoneResetWorker.enqueue(context)
                    }
                }
            } finally {
                running = false
            }
        }
    }

    suspend fun recover() =
        withContext(Dispatchers.Main.immediate) {
            if (platform.enabled && !platform.listenerConnected()) platform.requestListener()
            mirror.sourceChanged()
            collectTexts()
        }

    /** Follows each sync, as a phone that can't sync can't collect either. An unlock syncs, so it starts the waiting. */
    private fun collectTexts() {
        mutableReceivedTextVersion.update { it + 1 }
        if (watchingTexts?.isActive == true) {
            passedWhilePaused.trySend(Unit)
            if (mirror.status.value.readiness == MirroringReadiness.SYNCED) synced.trySend(Unit)
            return
        }
        if (!platform.collectsTexts()) return
        watchingTexts =
            scope.launch {
                watchTexts(
                    inUse = platform::waitsForBrowsers,
                    pause = { millis ->
                        passedWhilePaused.tryReceive()
                        delay(minOf(millis, 3_000))
                        withTimeoutOrNull(millis - 3_000) { passedWhilePaused.receive() }
                    },
                    synced = synced,
                    elapsed = SystemClock::elapsedRealtime,
                ) { after ->
                    val collected =
                        try {
                            platform.collectTexts(after, changed = ::syncWithoutWaiting, mute = ::mute) {
                                mutableReceivedTextVersion.update { it + 1 }
                            }
                        } catch (exception: Exception) {
                            if (exception !is CancellationException) mirror.receiverAnswered(false)
                            throw exception
                        }
                    if (mirror.receiverAnswered(true)) changed()
                    collected
                }
            }
    }

    /** Turns an app off for a browser: on the main thread, like the owner's own choices, so neither overwrites the other. */
    internal suspend fun mute(packageName: String) =
        withContext(Dispatchers.Main.immediate) {
            mirror.setAppSelected(packageName, false)
            mutableMuteVersion.value++
        }

    /**
     * Syncs without the rest of a wait between retries, which has become pointless: a browser's request just came through
     * the receiver, or the phone gave up an approval that kept syncs waiting.
     */
    internal fun syncWithoutWaiting() {
        scope.launch {
            mirror.retryNow()
            changed()
        }
    }

    /** A security reset began or finished: fence work started under the old authority, then rebuild. */
    fun authorizationChanged() {
        mirror.authorizationChanged()
        changed()
    }

    fun syncNow() {
        mirror.syncNow()
        changed()
    }

    fun setEnabled(enabled: Boolean) {
        mirror.settingsChanged(enabled)
        if (enabled) platform.requestListener()
        changed()
    }

    fun recipientsChanged() {
        mirror.recipientsChanged()
        changed()
    }

    fun setAppSelected(
        packageName: String,
        selected: Boolean,
    ) {
        mirror.setAppSelected(packageName, selected)
        changed()
    }

    fun setAppsSelected(
        packageNames: Collection<String>,
        selected: Boolean,
    ) {
        mirror.setAppsSelected(packageNames, selected)
        changed()
    }

    fun setSkipSilentNotifications(skip: Boolean) {
        mirror.setSkipSilentNotifications(skip)
        changed()
    }

    fun setSyncOnlyWhileUnlocked(only: Boolean) {
        platform.syncOnlyWhileUnlocked = only
        mirror.observationChanged()
        changed()
    }

    /** The owner is waiting for a push or removal, so it skips the wait between retries. The last result stays until the next. */
    private fun ownerAsked() {
        mirror.ownerAsked()
        changed()
    }

    suspend fun pushText(
        text: String,
        browserId: String?,
    ) {
        withContext(Dispatchers.IO) { platform.pushText(text, browserId) }
        ownerAsked()
    }

    suspend fun removePushedText(id: String) {
        withContext(Dispatchers.IO) { platform.removePushedText(id) }
        ownerAsked()
    }

    suspend fun removeReceivedText(id: String) = withContext(Dispatchers.IO) { platform.removeReceivedText(id) }

    fun sendTestNotification() {
        mirror.sendTestNotification()
        changed()
    }

    companion object {
        @Volatile private var instance: MirroringRuntime? = null

        /**
         * SystemUI, not the system process, sends `USER_PRESENT`, so a not-exported receiver never
         * receives it. Both actions are protected broadcasts that other apps cannot send, and an
         * unlock only starts an ordinary current-state reconciliation.
         */
        internal fun registerUnlockReceiver(
            context: Context,
            unlocked: () -> Unit,
        ) {
            ContextCompat.registerReceiver(
                context,
                object : BroadcastReceiver() {
                    override fun onReceive(
                        context: Context,
                        intent: Intent,
                    ) = unlocked()
                },
                IntentFilter().apply {
                    addAction(Intent.ACTION_USER_UNLOCKED)
                    addAction(Intent.ACTION_USER_PRESENT)
                },
                ContextCompat.RECEIVER_EXPORTED,
            )
        }

        fun get(context: Context): MirroringRuntime =
            instance ?: synchronized(this) {
                instance ?: MirroringRuntime(context).also { instance = it }
            }
    }
}
