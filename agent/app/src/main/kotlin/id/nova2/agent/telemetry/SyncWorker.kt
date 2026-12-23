package id.nova2.agent.telemetry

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

/**
 * Unique work "nova2-telemetry-sync": periodic 15 min + expedited one-shot on flush.
 * ACK handling in [Outbox.flush]; retry via Result.retry() (exponential backoff), batchId stable.
 * `device_revoked` → [cancelAll] stops everything.
 */
class SyncWorker(
    context: Context,
    params: WorkerParameters,
    private val dbProvider: suspend (Context) -> Nova2Db,
    private val sinkProvider: suspend (Context) -> TelemetrySink,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return try {
            val outbox = Outbox(dbProvider(applicationContext))
            val ok = outbox.flush(sinkProvider(applicationContext))
            if (ok) Result.success() else Result.retry()
        } catch (e: Exception) {
            if (runAttemptCount >= MAX_ATTEMPTS) Result.failure() else Result.retry()
        }
    }

    companion object {
        const val UNIQUE_PERIODIC = "nova2-telemetry-sync"
        const val UNIQUE_EXPEDITED = "nova2-telemetry-sync-once"
        private const val MAX_ATTEMPTS = 10

        private fun constraints() = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        fun schedulePeriodic(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC,
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(constraints())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                    .build(),
            )
        }

        fun enqueueFlush(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_EXPEDITED,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<SyncWorker>()
                    .setConstraints(constraints())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                    .build(),
            )
        }

        /** device_revoked: stop every telemetry job. */
        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_PERIODIC)
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_EXPEDITED)
        }
    }
}
