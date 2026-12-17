package dev.phonerelay

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

object PhoneRegistration {
    private const val RECOVERY_WORK = "phone-registration"
    private const val DAILY_WORK = "phone-connection-check"
    private var instance: RegistrationChecker? = null

    @Synchronized
    fun checker(context: Context): RegistrationChecker =
        instance ?: context.applicationContext.let {
            RegistrationChecker(
                ReceiverRegistrationGateway(it),
                RegistrationStateStore(it),
                ConnectionNotifications(it),
            )
        }.also { instance = it }

    suspend fun checkForeground(
        context: Context,
        reason: ConnectionCheck,
    ): ConnectionStatus =
        try {
            withContext(Dispatchers.IO) {
                checker(context).check(reason).also {
                    ensureScheduled(context)
                    if (it is ConnectionStatus.Failed && it.problem.retryable) enqueue(context)
                }
            }
        } catch (cancelled: CancellationException) {
            // Persist recovery if the activity disappears while a check or upload is in flight.
            withContext(NonCancellable + Dispatchers.IO) { enqueue(context) }
            throw cancelled
        }

    /** **Disconnect this phone**: the full security reset, then remote destruction in the background. */
    fun disconnect(context: Context) {
        try {
            // Fence capture before deleting identity/key material; no network operation delays disconnecting.
            MirroringRuntime.get(context).setEnabled(false)
        } finally {
            try {
                AndroidPhoneSecurityReset.get(context).disconnect()
            } finally {
                try {
                    MirroringRuntime.get(context).authorizationChanged()
                } finally {
                    PhoneResetWorker.enqueue(context)
                }
            }
        }
    }

    internal fun forgetConnection(context: Context) {
        checker(context).forget()
        val work = WorkManager.getInstance(context)
        work.cancelUniqueWork(RECOVERY_WORK)
        work.cancelUniqueWork(DAILY_WORK)
    }

    internal fun ensureScheduled(context: Context) {
        if (!checker(context).connected) return
        val daily =
            PeriodicWorkRequestBuilder<PeriodicRegistrationWorker>(CONNECTION_CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS)
                .setInitialDelay(CONNECTION_CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(DAILY_WORK, ExistingPeriodicWorkPolicy.KEEP, daily).result.get()
    }

    /** Also before the first check of a new enrollment, which learns the owner; a phone not set up finishes at once. */
    fun enqueue(context: Context) {
        ensureScheduled(context)
        val work =
            OneTimeWorkRequestBuilder<RegistrationWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
        // Preserve a callback arriving during a running check without cancelling that check.
        WorkManager.getInstance(context).enqueueUniqueWork(RECOVERY_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, work).result.get()
    }
}

class RegistrationWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = checkConnection(applicationContext, ConnectionCheck.UPDATE)
}

class PeriodicRegistrationWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = checkConnection(applicationContext, ConnectionCheck.PERIODIC)
}

private suspend fun checkConnection(
    context: Context,
    reason: ConnectionCheck,
): ListenableWorker.Result =
    withContext(Dispatchers.IO) {
        val result = PhoneRegistration.checker(context).check(reason)
        PhoneRegistration.ensureScheduled(context)
        if (result is ConnectionStatus.Failed && result.problem.retryable) {
            ListenableWorker.Result.retry()
        } else {
            ListenableWorker.Result.success()
        }
    }
