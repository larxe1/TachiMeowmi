package app.tachimeowmi.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.util.system.workManager
import logcat.LogPriority
import mihon.app.di.appGraph
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.TimeUnit

class MeowmiSyncWorker(
    private val context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val manager = context.appGraph.meowmiCloudSyncManager
        val snapshot = manager.state.value
        if (!snapshot.isSignedIn || !snapshot.autoSyncEnabled) {
            return Result.success()
        }

        val syncResult = manager.syncNow(reason = "background")
        if (manager.state.value.phase == SyncPhase.NEEDS_REAUTH) {
            // Do not crash or loop retries when user interaction is needed to re-authorize.
            logcat(LogPriority.INFO) { "MeowmiSyncWorker paused until user reconnects Google Drive" }
            return Result.success()
        }

        if (syncResult.isSuccess) {
            return Result.success()
        }

        logcat(LogPriority.WARN, syncResult.exceptionOrNull()) {
            "MeowmiSyncWorker sync failed (attempt=$runAttemptCount)"
        }
        return if (runAttemptCount < MAX_RETRY_ATTEMPTS) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    companion object {
        const val WORK_NAME = "meowmi_cloud_sync"
        private const val MAX_RETRY_ATTEMPTS = 2

        fun setupTask(
            context: Context,
            enabled: Boolean,
            intervalHours: Int,
        ) {
            if (!enabled || intervalHours <= 0) {
                cancel(context)
                return
            }
            setupTaskMinutes(
                context = context,
                enabled = true,
                intervalMinutes = intervalHours * 60,
            )
        }

        fun setupTaskMinutes(
            context: Context,
            enabled: Boolean,
            intervalMinutes: Int,
        ) {
            if (!enabled || intervalMinutes <= 0) {
                cancel(context)
                return
            }

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<MeowmiSyncWorker>(
                intervalMinutes.coerceAtLeast(15).toLong(),
                TimeUnit.MINUTES,
            )
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .addTag(WORK_NAME)
                .build()

            context.workManager.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        fun cancel(context: Context) {
            context.workManager.cancelUniqueWork(WORK_NAME)
        }
    }
}
