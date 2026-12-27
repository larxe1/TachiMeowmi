package app.tachimeowmi.sync

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface DriveAuthResult {
    data class Authorized(val accessToken: String) : DriveAuthResult
    data class NeedsResolution(val pendingIntent: PendingIntent) : DriveAuthResult
    data class Unavailable(val message: String) : DriveAuthResult
    data class Failed(val message: String, val cause: Throwable? = null) : DriveAuthResult
}

@Inject
@SingleIn(AppScope::class)
class MeowmiDriveAuthManager(
    private val context: Context,
) {
    private val appContext = context.applicationContext

    suspend fun authorizeDriveAppData(
        activity: Activity? = null,
        includeDriveFile: Boolean = false,
    ): DriveAuthResult {
        val playServicesStatus = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(appContext)
        if (playServicesStatus != ConnectionResult.SUCCESS) {
            return DriveAuthResult.Unavailable(
                "Google Play Services is unavailable on this device (status $playServicesStatus).",
            )
        }

        val scopes = if (includeDriveFile) {
            listOf(Scope(DRIVE_APPDATA_SCOPE), Scope(DRIVE_FILE_SCOPE))
        } else {
            listOf(Scope(DRIVE_APPDATA_SCOPE))
        }
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(scopes)
            .build()

        val client = if (activity != null) {
            Identity.getAuthorizationClient(activity)
        } else {
            Identity.getAuthorizationClient(appContext)
        }

        return try {
            val result = client
                .authorize(request)
                .awaitResult()
            mapAuthorizationResult(result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            DriveAuthResult.Failed(formatApiExceptionMessage(e), e)
        } catch (e: Exception) {
            DriveAuthResult.Failed(
                e.message?.takeIf { it.isNotBlank() } ?: "Google Drive authorization failed.",
                e,
            )
        }
    }

    fun extractFromActivityResult(
        resultCode: Int,
        data: Intent?,
        activity: Activity? = null,
    ): DriveAuthResult {
        val client = if (activity != null) {
            Identity.getAuthorizationClient(activity)
        } else {
            Identity.getAuthorizationClient(appContext)
        }

        if (data != null) {
            try {
                val result = client.getAuthorizationResultFromIntent(data)
                if (resultCode == Activity.RESULT_OK) {
                    return mapAuthorizationResult(result)
                }
                val token = result.accessToken
                if (!token.isNullOrBlank()) {
                    return DriveAuthResult.Authorized(token)
                }
            } catch (e: ApiException) {
                return DriveAuthResult.Failed(formatApiExceptionMessage(e), e)
            } catch (e: Exception) {
                return DriveAuthResult.Failed(
                    e.message?.takeIf { it.isNotBlank() } ?: "Could not read Google Drive authorization result.",
                    e,
                )
            }
        }

        if (resultCode != Activity.RESULT_OK) {
            return DriveAuthResult.Failed(formatCancelledDiagnosticMessage(resultCode, data))
        }

        return DriveAuthResult.Failed("Google Drive returned an empty authorization result.")
    }

    private fun mapAuthorizationResult(result: AuthorizationResult): DriveAuthResult {
        if (result.hasResolution()) {
            val pendingIntent = result.pendingIntent
            if (pendingIntent != null) {
                return DriveAuthResult.NeedsResolution(pendingIntent)
            }
        }
        val token = result.accessToken
        if (!token.isNullOrBlank()) {
            return DriveAuthResult.Authorized(token)
        }
        return DriveAuthResult.Failed("Google Drive did not grant an access token.")
    }

    private fun formatApiExceptionMessage(e: ApiException): String {
        val code = e.statusCode
        val detail = e.statusMessage?.takeIf { it.isNotBlank() }
        val codeLabel = if (detail != null) "code $code: $detail" else "code $code"
        return when (code) {
            CommonStatusCodes.DEVELOPER_ERROR -> {
                val sha1 = getAppSigningSha1(appContext)
                val shaSuffix = if (sha1.isNotBlank()) " (SHA-1: $sha1)" else ""
                "Google Cloud OAuth Android client mismatch for ${appContext.packageName}$shaSuffix " +
                    "[$codeLabel]. Wait 5-10 minutes if you just created the client."
            }
            CommonStatusCodes.CANCELED -> {
                val sha1 = getAppSigningSha1(appContext)
                val shaSuffix = if (sha1.isNotBlank()) " | SHA-1: $sha1" else ""
                "Google Drive sign-in was cancelled [$codeLabel]. " +
                    "Verify the Android OAuth client for ${appContext.packageName}$shaSuffix " +
                    "and wait 5-10 minutes if newly created."
            }
            CommonStatusCodes.NETWORK_ERROR -> "Network error while contacting Google Play Services [$codeLabel]."
            CommonStatusCodes.SIGN_IN_REQUIRED ->
                "Sign in with a Google account on this device to enable sync [$codeLabel]."
            else -> "Google Drive authorization failed [$codeLabel]."
        }
    }

    private fun formatCancelledDiagnosticMessage(resultCode: Int, data: Intent?): String {
        val sha1 = getAppSigningSha1(appContext)
        val safeExtras = extractSafeDiagnosticExtras(data)
        val parts = mutableListOf(
            "resultCode=$resultCode",
            "pkg=${appContext.packageName}",
        )
        if (sha1.isNotBlank()) {
            parts.add("SHA-1=$sha1")
        }
        if (safeExtras.isNotBlank()) {
            parts.add("extras={$safeExtras}")
        }
        return "Google Drive sign-in did not complete (${parts.joinToString(", ")}). " +
            "Verify your Android OAuth client in Google Cloud Console and wait 5-10 minutes if newly created."
    }

    @Suppress("DEPRECATION")
    private fun extractSafeDiagnosticExtras(data: Intent?): String {
        val bundle = data?.extras ?: return ""
        val blockedFragments = listOf("token", "secret", "auth", "password", "credential", "email", "cookie")
        val allowedKeyFragments = listOf("status", "error", "code", "message", "reason")
        val entries = mutableListOf<String>()
        for (key in bundle.keySet()) {
            val lower = key.lowercase()
            if (blockedFragments.any { lower.contains(it) }) continue
            if (allowedKeyFragments.none { lower.contains(it) }) continue
            val value = bundle.get(key) ?: continue
            val formatted = when (value) {
                is Number, is Boolean -> value.toString()
                is String -> value.take(120)
                else -> value::class.java.simpleName
            }
            entries.add("$key=$formatted")
        }
        return entries.joinToString("; ")
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value ->
            if (cont.isActive) cont.resume(value)
        }
        addOnFailureListener { exception ->
            if (cont.isActive) cont.resumeWithException(exception)
        }
        addOnCanceledListener {
            if (cont.isActive) cont.cancel()
        }
    }

    companion object {
        const val DRIVE_APPDATA_SCOPE = "https://www.googleapis.com/auth/drive.appdata"
        const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"

        fun getAppSigningSha1(context: Context): String {
            return runCatching {
                val pm = context.packageManager
                val packageName = context.packageName
                val signatureBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                    val signingInfo = info.signingInfo
                    val signer = signingInfo?.apkContentsSigners?.firstOrNull()
                        ?: signingInfo?.signingCertificateHistory?.firstOrNull()
                    signer?.toByteArray()
                } else {
                    @Suppress("DEPRECATION")
                    val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
                    @Suppress("DEPRECATION")
                    info.signatures?.firstOrNull()?.toByteArray()
                } ?: return@runCatching ""

                val digest = MessageDigest.getInstance("SHA-1").digest(signatureBytes)
                digest.joinToString(separator = ":") { "%02X".format(it) }
            }.getOrDefault("")
        }
    }
}
