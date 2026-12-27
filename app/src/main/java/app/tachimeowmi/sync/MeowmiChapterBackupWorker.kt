package app.tachimeowmi.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.util.system.workManager
import logcat.LogPriority
import mihon.app.di.appGraph
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.TimeUnit

class MeowmiChapterBackupWorker(
    private val context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val action = inputData.getString(KEY_ACTION) ?: return Result.success()
        if (isRetiredAction(action)) {
            logcat(LogPriority.INFO) {
                "MeowmiChapterBackupWorker retired action '$action' ignored as no-op"
            }
            return Result.success()
        }

        val manager = context.appGraph.meowmiChapterBackupManager
        val outcome: kotlin.Result<*> = when (action) {
            ACTION_UPLOAD_CHAPTER -> {
                val mangaId = inputData.getLong(KEY_MANGA_ID, -1L)
                val chapterId = inputData.getLong(KEY_CHAPTER_ID, -1L)
                if (mangaId <= 0L || chapterId <= 0L) {
                    return Result.success()
                }
                manager.backupSingleChapterNow(mangaId = mangaId, chapterId = chapterId)
            }
            ACTION_TRASH_EXPLICIT_CHAPTERS -> {
                val intentId = inputData.getString(KEY_INTENT_ID)?.takeIf { it.isNotBlank() }
                    ?: return Result.success()
                manager.executeExplicitTrashIntentNow(intentId)
            }
            ACTION_BACKUP_ALL -> {
                manager.backupAllExistingDownloadsNow()
            }
            ACTION_RESTORE_ALL -> {
                manager.restoreMissingDownloadsFromDriveNow()
            }
            else -> return Result.success()
        }

        if (outcome.isSuccess) {
            return Result.success()
        }

        val error = outcome.exceptionOrNull()
        if (error is DriveUnauthorizedException || error is DriveApiDisabledException) {
            logcat(LogPriority.INFO) {
                "MeowmiChapterBackupWorker ($action) paused until Google Drive file access is granted"
            }
            return Result.success()
        }

        logcat(LogPriority.WARN, error) {
            "MeowmiChapterBackupWorker ($action) failed (attempt=$runAttemptCount)"
        }
        return if (runAttemptCount < MAX_RETRY_ATTEMPTS) {
            Result.retry()
        } else {
            Result.failure()
        }
    }

    companion object {
        const val TAG_CHAPTER_BACKUP = "meowmi_chapter_backup"
        const val WORK_NAME_BACKUP_ALL = "meowmi_chapter_backup_all"
        const val WORK_NAME_RESTORE_ALL = "meowmi_chapter_restore_all"

        const val KEY_ACTION = "action"
        const val KEY_MANGA_ID = "manga_id"
        const val KEY_CHAPTER_ID = "chapter_id"
        const val KEY_CHAPTER_HASHES = "chapter_hashes"
        const val KEY_INTENT_ID = "intent_id"

        const val ACTION_UPLOAD_CHAPTER = "upload_chapter"
        const val ACTION_DELETE_CHAPTERS = "delete_chapters"
        const val ACTION_TRASH_EXPLICIT_CHAPTERS = "trash_explicit_chapters"
        const val ACTION_BACKUP_ALL = "backup_all"
        const val ACTION_RESTORE_ALL = "restore_all"

        private const val MAX_RETRY_ATTEMPTS = 3

        internal fun isRetiredAction(action: String?): Boolean = action == ACTION_DELETE_CHAPTERS

        internal fun buildTrashIntentData(intentId: String): Data {
            return Data.Builder()
                .putString(KEY_ACTION, ACTION_TRASH_EXPLICIT_CHAPTERS)
                .putString(KEY_INTENT_ID, intentId)
                .build()
        }

        fun enqueueUploadChapter(
            context: Context,
            mangaId: Long,
            chapterId: Long,
            wifiOnly: Boolean,
        ) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()

            val data = Data.Builder()
                .putString(KEY_ACTION, ACTION_UPLOAD_CHAPTER)
                .putLong(KEY_MANGA_ID, mangaId)
                .putLong(KEY_CHAPTER_ID, chapterId)
                .build()

            val request = OneTimeWorkRequestBuilder<MeowmiChapterBackupWorker>()
                .setConstraints(constraints)
                .setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .addTag(TAG_CHAPTER_BACKUP)
                .build()

            context.workManager.enqueueUniqueWork(
                "meowmi_cbz_upload_${mangaId}_$chapterId",
                ExistingWorkPolicy.KEEP,
                request,
            )
        }

        @Suppress("UNUSED_PARAMETER")
        fun enqueueDeleteChapters(
            context: Context,
            chapterHashes: List<String>,
        ) {
            // Retired: automatic local-to-cloud deletion is disabled by policy.
        }

        fun enqueueTrashIntent(
            context: Context,
            intentId: String,
        ) {
            if (intentId.isBlank()) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val data = buildTrashIntentData(intentId)
            val request = OneTimeWorkRequestBuilder<MeowmiChapterBackupWorker>()
                .setConstraints(constraints)
                .setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .addTag(TAG_CHAPTER_BACKUP)
                .build()

            context.workManager.enqueueUniqueWork(
                "meowmi_cbz_trash_$intentId",
                ExistingWorkPolicy.KEEP,
                request,
            )
        }

        fun enqueueBackupAll(
            context: Context,
            wifiOnly: Boolean,
        ) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()

            val data = Data.Builder()
                .putString(KEY_ACTION, ACTION_BACKUP_ALL)
                .build()

            val request = OneTimeWorkRequestBuilder<MeowmiChapterBackupWorker>()
                .setConstraints(constraints)
                .setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
                .addTag(TAG_CHAPTER_BACKUP)
                .build()

            context.workManager.enqueueUniqueWork(
                WORK_NAME_BACKUP_ALL,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }

        fun enqueueRestoreAll(
            context: Context,
            wifiOnly: Boolean,
        ) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()

            val data = Data.Builder()
                .putString(KEY_ACTION, ACTION_RESTORE_ALL)
                .build()

            val request = OneTimeWorkRequestBuilder<MeowmiChapterBackupWorker>()
                .setConstraints(constraints)
                .setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
                .addTag(TAG_CHAPTER_BACKUP)
                .build()

            context.workManager.enqueueUniqueWork(
                WORK_NAME_RESTORE_ALL,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }

        fun cancelAll(context: Context) {
            context.workManager.cancelAllWorkByTag(TAG_CHAPTER_BACKUP)
        }
    }
}
