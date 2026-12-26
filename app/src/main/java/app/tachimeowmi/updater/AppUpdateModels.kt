package app.tachimeowmi.updater

import android.content.Intent

data class RemoteReleaseInfo(
    val version: String,
    val build: Long,
    val releaseNotes: String,
    val apkAssetName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long?,
    val sha256: String?,
    val fallbackDownloadUrl: String? = null,
)

sealed interface UpdateCheckResult {
    data class UpdateAvailable(val release: RemoteReleaseInfo) : UpdateCheckResult
    data object UpToDate : UpdateCheckResult
    data object NoPublishedRelease : UpdateCheckResult
}

sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(
        val currentVersion: String,
        val currentBuild: Long,
        val noPublishedRelease: Boolean = false,
    ) : AppUpdateState
    data class Available(val release: RemoteReleaseInfo) : AppUpdateState
    data class Downloading(
        val release: RemoteReleaseInfo,
        val bytesDownloaded: Long,
        val totalBytes: Long,
    ) : AppUpdateState
    data class Verifying(val release: RemoteReleaseInfo) : AppUpdateState
    data class PermissionRequired(val release: RemoteReleaseInfo, val apkPath: String) : AppUpdateState
    data class Installing(val release: RemoteReleaseInfo) : AppUpdateState
    data class UserConfirmationRequired(
        val release: RemoteReleaseInfo,
        val apkPath: String,
        val confirmIntent: Intent?,
    ) : AppUpdateState
    data class Error(
        val message: String,
        val retryable: Boolean = true,
        val uninstallRequired: Boolean = false,
        val apkPath: String? = null,
    ) : AppUpdateState
}
