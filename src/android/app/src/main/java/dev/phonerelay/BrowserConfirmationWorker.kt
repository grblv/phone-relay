package dev.phonerelay

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * After the receiver acknowledges a browser approval, waits for that browser to confirm and then
 * publishes to the new recipient set, without waiting for an unrelated notification change. It
 * outlives the pairing screen and the screen turning off, and ends with the approval's lifetime.
 * Work data holds only the deadline, never a request, key or credential.
 */
class BrowserConfirmationWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val deadline = inputData.getLong(DEADLINE, 0)
        AndroidPhonePairing.confirmation(
            applicationContext,
            authorized = { AndroidPhoneSecurityReset.get(applicationContext).status.value == PhoneResetStatus.NONE },
            // Publication keeps its own gates; if it is not allowed yet, the existing triggers finish it.
            changed = { withContext(Dispatchers.Main.immediate) { MirroringRuntime.get(applicationContext).recipientsChanged() } },
        ).await(deadline)
        return Result.success()
    }

    companion object {
        private const val WORK = "browser-pairing-confirmation"
        private const val DEADLINE = "deadline"

        fun enqueue(context: Context) {
            val request =
                OneTimeWorkRequestBuilder<BrowserConfirmationWorker>()
                    .setInputData(workDataOf(DEADLINE to System.currentTimeMillis() + PhonePairing.APPROVAL_LIFETIME_MILLIS))
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                    .build()
            // A newer approval replaces the check for an older one.
            WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
