package app.tachimeowmi.covers

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.app.di.appGraph
import tachiyomi.core.common.util.system.logcat

/**
 * Repairs library covers that have no usable file, then copies covers to Drive for the desktop app.
 * Runs quietly after a successful sync, or with a result message when the user taps "Fix missing covers".
 */
class MeowmiCoverWorker(
    private val context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val maintenance = context.appGraph.meowmiCoverMaintenance

        val summary = try {
            maintenance.repairMissingCovers(manual)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Cover repair run failed" }
            null
        }
        if (manual) {
            val message = when {
                summary == null -> context.getString(R.string.meowmi_covers_fix_failed)
                summary.missing == 0 -> context.getString(R.string.meowmi_covers_fix_none_missing)
                summary.stillMissing == 0 -> context.getString(R.string.meowmi_covers_fix_all_fixed, summary.fixed)
                else -> context.getString(
                    R.string.meowmi_covers_fix_some_left,
                    summary.fixed,
                    summary.stillMissing,
                )
            }
            withContext(Dispatchers.Main) { context.toast(message) }
        }

        try {
            maintenance.uploadCoversToDrive()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Cover upload run failed" }
        }

        // Both steps are safe to repeat and run again after the next sync, so never ask for a retry.
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "meowmi_cover_maintenance"
        private const val KEY_MANUAL = "manual"

        fun enqueue(context: Context, manual: Boolean) {
            val request = OneTimeWorkRequestBuilder<MeowmiCoverWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setInputData(workDataOf(KEY_MANUAL to manual))
                .addTag(WORK_NAME)
                .build()

            context.workManager.enqueueUniqueWork(
                WORK_NAME,
                // A tap from the user replaces a quiet run so they always get a result message.
                if (manual) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                request,
            )
        }
    }
}
