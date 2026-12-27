package app.tachimeowmi.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import mihon.app.di.appGraph
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.TimeUnit

class MeowmiExtensionAutoUpdateWorker(
    private val context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        val graph = context.appGraph
        if (!graph.sourcePreferences.autoUpdateExtensions.get()) {
            return Result.success()
        }

        val extensionManager = graph.extensionManager
        try {
            extensionManager.findAvailableExtensions()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) {
                "MeowmiExtensionAutoUpdateWorker failed to refresh available extensions"
            }
            return Result.success()
        }

        val loaded = extensionManager.loadedExtensionsFlow.first()
        val notLoaded = extensionManager.notLoadedExtensionsFlow.first()
        val updatable = selectAutoUpdatableExtensions(loaded, notLoaded)

        updatable.forEach { ext ->
            try {
                val completed = withTimeoutOrNull(PER_EXTENSION_TIMEOUT_MS) {
                    extensionManager.updateExtension(ext)
                        .takeWhile { step ->
                            step != InstallStep.Installed && step != InstallStep.Error
                        }
                        .collect()
                    true
                }
                if (completed == null) {
                    logcat(LogPriority.WARN) {
                        "MeowmiExtensionAutoUpdateWorker timed out updating ${ext.pkgName}"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) {
                    "MeowmiExtensionAutoUpdateWorker failed updating ${ext.pkgName}"
                }
            }
        }

        return Result.success()
    }

    companion object {
        const val WORK_NAME = "MeowmiExtensionAutoUpdate"
        const val ONE_TIME_WORK_NAME = "MeowmiExtensionAutoUpdateOnce"
        private const val UPDATE_INTERVAL_HOURS = 12L
        private const val PER_EXTENSION_TIMEOUT_MS = 90_000L

        fun setupTask(
            context: Context,
            enabled: Boolean,
        ) {
            if (!enabled) {
                context.workManager.cancelUniqueWork(WORK_NAME)
                context.workManager.cancelUniqueWork(ONE_TIME_WORK_NAME)
                return
            }

            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<MeowmiExtensionAutoUpdateWorker>(
                UPDATE_INTERVAL_HOURS,
                TimeUnit.HOURS,
            )
                .setConstraints(constraints)
                .addTag(WORK_NAME)
                .build()

            context.workManager.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        fun runOnceNow(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<MeowmiExtensionAutoUpdateWorker>()
                .setConstraints(constraints)
                .addTag(ONE_TIME_WORK_NAME)
                .build()

            context.workManager.enqueueUniqueWork(
                ONE_TIME_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }
    }
}

internal fun selectAutoUpdatableExtensions(
    loaded: List<Extension.Loaded>,
    notLoaded: List<Extension.NotLoaded>,
): List<Extension.Installed> = (loaded + notLoaded).filter { it.hasUpdate && !it.isShared }
