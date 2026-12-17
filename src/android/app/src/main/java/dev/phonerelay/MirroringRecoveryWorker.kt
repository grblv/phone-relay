package dev.phonerelay

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** Durable, conflated reconciliation intent. Work data never contains notification content or credentials. */
class MirroringRecoveryWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val reset = AndroidPhoneSecurityReset.get(applicationContext)
        if (reset.refresh() != PhoneResetStatus.NONE) PhoneResetWorker.enqueue(applicationContext)
        val runtime = MirroringRuntime.get(applicationContext)
        runtime.recover()
        if (reset.refresh() != PhoneResetStatus.NONE) PhoneResetWorker.enqueue(applicationContext)
        return if (runtime.mirror.retryNeeded) Result.retry() else Result.success()
    }

    companion object {
        private const val WORK = "notification-mirroring-recovery"

        fun scheduleRenewal(context: Context) {
            val request =
                PeriodicWorkRequestBuilder<MirroringRecoveryWorker>(12, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "notification-mirroring-renewal",
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }

        fun enqueue(
            context: Context,
            retryDelayMillis: Long = 0,
        ) {
            val request =
                OneTimeWorkRequestBuilder<MirroringRecoveryWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInitialDelay(maxOf(30_000, retryDelayMillis), TimeUnit.MILLISECONDS)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
            // One durable intent, not one worker/event. Foreground/listener callbacks provide the fast path.
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
