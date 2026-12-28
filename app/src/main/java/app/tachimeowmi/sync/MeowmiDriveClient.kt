package app.tachimeowmi.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.TimeUnit

data class DriveUserProfile(
    val emailAddress: String?,
    val displayName: String?,
)

data class DriveFileRef(
    val id: String,
    val name: String,
    val modifiedTime: String? = null,
    val size: Long? = null,
    val md5Checksum: String? = null,
    val version: String? = null,
)

data class DriveFileVersionSnapshot(
    val etag: String? = null,
    val version: String? = null,
    val md5Checksum: String? = null,
)

data class DriveLibraryFile(
    val id: String,
    val name: String,
    val mimeType: String? = null,
    val size: Long? = null,
    val modifiedTime: String? = null,
    val parents: List<String> = emptyList(),
    val appProperties: Map<String, String> = emptyMap(),
)

class DriveUnauthorizedException(message: String) : IllegalStateException(message)

class DriveRateLimitException(message: String) : IllegalStateException(message)

class DriveApiDisabledException(message: String) : IllegalStateException(message)

sealed interface DriveDownloadResult {
    data class Success(val bytes: ByteArray, val etag: String?) : DriveDownloadResult {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Success) return false
            return bytes.contentEquals(other.bytes) && etag == other.etag
        }

        override fun hashCode(): Int {
            return 31 * bytes.contentHashCode() + (etag?.hashCode() ?: 0)
        }
    }

    data object NotFound : DriveDownloadResult
    data object Unauthorized : DriveDownloadResult
    data class HttpError(val code: Int, val body: String) : DriveDownloadResult
}

sealed interface DriveUploadResult {
    data class Success(val fileId: String, val etag: String?) : DriveUploadResult
    data object PreconditionFailed : DriveUploadResult
    data object Unauthorized : DriveUploadResult
    data class HttpError(val code: Int, val body: String) : DriveUploadResult
}

sealed interface DriveSyncRetryResult {
    data class Success(
        val fileId: String,
        val etag: String?,
        val mergedEnvelope: SyncEnvelopeV1,
        val attempts: Int,
    ) : DriveSyncRetryResult

    data object Unauthorized : DriveSyncRetryResult
    data class ConflictExhausted(val attempts: Int) : DriveSyncRetryResult
    data class Failed(val message: String, val cause: Throwable? = null) : DriveSyncRetryResult
}

sealed interface DrivePerDeviceSyncResult {
    data class Success(
        val localDeviceFileId: String,
        val localDeviceFileName: String,
        val etag: String?,
        val mergedEnvelope: SyncEnvelopeV1,
        val remoteEnvelope: SyncEnvelopeV1,
        val legacyFingerprints: Map<String, String>,
        val oldWriterWarning: String?,
        val attempts: Int,
    ) : DrivePerDeviceSyncResult

    data class Paused(val reason: String, val cause: Throwable? = null) : DrivePerDeviceSyncResult
    data object Unauthorized : DrivePerDeviceSyncResult
    data class ConflictExhausted(val attempts: Int) : DrivePerDeviceSyncResult
    data class Failed(val message: String, val cause: Throwable? = null) : DrivePerDeviceSyncResult
}

sealed interface DriveTrashResult {
    data class Trashed(val fileId: String) : DriveTrashResult
    data class AlreadyTrashed(val fileId: String) : DriveTrashResult
    data class Denied(val reason: String) : DriveTrashResult
    data object NotFound : DriveTrashResult
    data object Unauthorized : DriveTrashResult
    data class Failed(val message: String, val cause: Throwable? = null) : DriveTrashResult
}

class MeowmiDriveClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
) {

    suspend fun fetchUserProfile(accessToken: String): Result<DriveUserProfile> = withContext(Dispatchers.IO) {
        try {
            val url = HttpUrl.Builder()
                .scheme("https")
                .host(DRIVE_API_HOST)
                .addPathSegments("drive/v3/about")
                .addQueryParameter("fields", "user(emailAddress,displayName)")
                .build()

            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (isRateLimitOrQuotaError(response.code, body)) {
                    return@withContext Result.failure(
                        DriveRateLimitException(
                            "Google Drive rate limit or quota exceeded (HTTP ${response.code}).",
                        ),
                    )
                }
                if (isApiDisabledError(response.code, body)) {
                    return@withContext Result.failure(
                        DriveApiDisabledException(
                            extractGoogleErrorMessage(body)
                                ?: "Google Drive API is disabled for this project (HTTP ${response.code}).",
                        ),
                    )
                }
                if (isUnauthorizedHttpError(response.code, body)) {
                    return@withContext Result.failure(
                        DriveUnauthorizedException("Google Drive authorization expired (HTTP ${response.code})."),
                    )
                }
                if (!response.isSuccessful) {
                    val detail = extractGoogleErrorMessage(body)
                    val message = if (detail != null) {
                        "Failed to fetch Google Drive profile (HTTP ${response.code}): $detail"
                    } else {
                        "Failed to fetch Google Drive profile (HTTP ${response.code})."
                    }
                    return@withContext Result.failure(IllegalStateException(message))
                }
                val root = MeowmiSyncJson.parseToJsonElement(body).jsonObject
                val user = root["user"]?.jsonObject
                val email = user?.get("emailAddress")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val displayName = user?.get("displayName")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                Result.success(
                    DriveUserProfile(
                        emailAddress = email,
                        displayName = displayName,
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun listAllAppDataSyncFiles(
        accessToken: String,
        maxPages: Int = MAX_LIST_PAGES,
    ): Result<List<DriveFileRef>> =
        withContext(Dispatchers.IO) {
            try {
                val pageLimit = maxPages.coerceAtLeast(1)
                val query = "(name='${MeowmiSyncCodec.LEGACY_SYNC_FILE_NAME}' or " +
                    "name contains '${MeowmiSyncCodec.DEVICE_SYNC_FILE_PREFIX}') and trashed=false"
                val collected = LinkedHashMap<String, DriveFileRef>()
                val seenPageTokens = HashSet<String>()
                var pageToken: String? = null
                var pages = 0

                do {
                    val urlBuilder = HttpUrl.Builder()
                        .scheme("https")
                        .host(DRIVE_API_HOST)
                        .addPathSegments("drive/v3/files")
                        .addQueryParameter("spaces", APP_DATA_FOLDER)
                        .addQueryParameter("q", query)
                        .addQueryParameter(
                            "fields",
                            "nextPageToken,files(id,name,version,md5Checksum,modifiedTime,size)",
                        )
                        .addQueryParameter("pageSize", "100")
                    if (!pageToken.isNullOrBlank()) {
                        urlBuilder.addQueryParameter("pageToken", pageToken)
                    }

                    val request = Request.Builder()
                        .url(urlBuilder.build())
                        .cacheControl(CacheControl.FORCE_NETWORK)
                        .header("Authorization", "Bearer $accessToken")
                        .get()
                        .build()

                    httpClient.newCall(request).execute().use { response ->
                        val body = response.body.string()
                        if (!response.isSuccessful) {
                            return@withContext Result.failure(
                                mapDriveHttpFailure(response.code, body, "Drive sync file listing failed"),
                            )
                        }
                        val root = MeowmiSyncJson.parseToJsonElement(body).jsonObject
                        val files = root["files"]?.jsonArray.orEmpty()
                        for (element in files) {
                            val obj = element.jsonObject
                            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                ?: continue
                            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: ""
                            if (!MeowmiSyncCodec.isSyncEnvelopeFileName(name)) continue
                            collected[id] = DriveFileRef(
                                id = id,
                                name = name,
                                modifiedTime = obj["modifiedTime"]?.jsonPrimitive?.contentOrNull,
                                size = obj["size"]?.jsonPrimitive?.longOrNull
                                    ?: obj["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull(),
                                md5Checksum = obj["md5Checksum"]?.jsonPrimitive?.contentOrNull
                                    ?.takeIf { it.isNotBlank() },
                                version = obj["version"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                            )
                        }
                        val nextToken = root["nextPageToken"]?.jsonPrimitive?.contentOrNull
                            ?.takeIf { it.isNotBlank() }
                        if (nextToken != null && !seenPageTokens.add(nextToken)) {
                            return@withContext Result.failure(
                                IllegalStateException(
                                    "Drive sync file listing failed: repeated nextPageToken cycle detected.",
                                ),
                            )
                        }
                        pageToken = nextToken
                    }
                    pages++
                } while (pageToken != null && pages < pageLimit)

                if (pageToken != null) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            "Drive sync file listing incomplete: exceeded $pageLimit pages.",
                        ),
                    )
                }

                Result.success(collected.values.toList())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /**
     * Lists the names of appDataFolder files that start with [namePrefix] (every page).
     * Used for small content blobs such as synced covers, where one listing replaces a lookup per file.
     */
    suspend fun listAppDataFileNames(
        accessToken: String,
        namePrefix: String,
        maxPages: Int = MAX_LIST_PAGES,
    ): Result<Set<String>> =
        withContext(Dispatchers.IO) {
            try {
                val pageLimit = maxPages.coerceAtLeast(1)
                val query = "name contains '${escapeDriveQueryValue(namePrefix)}' and trashed=false"
                val names = LinkedHashSet<String>()
                val seenPageTokens = HashSet<String>()
                var pageToken: String? = null
                var pages = 0

                do {
                    val urlBuilder = HttpUrl.Builder()
                        .scheme("https")
                        .host(DRIVE_API_HOST)
                        .addPathSegments("drive/v3/files")
                        .addQueryParameter("spaces", APP_DATA_FOLDER)
                        .addQueryParameter("q", query)
                        .addQueryParameter("fields", "nextPageToken,files(name)")
                        .addQueryParameter("pageSize", "1000")
                    if (!pageToken.isNullOrBlank()) {
                        urlBuilder.addQueryParameter("pageToken", pageToken)
                    }

                    val request = Request.Builder()
                        .url(urlBuilder.build())
                        .cacheControl(CacheControl.FORCE_NETWORK)
                        .header("Authorization", "Bearer $accessToken")
                        .get()
                        .build()

                    httpClient.newCall(request).execute().use { response ->
                        val body = response.body.string()
                        if (!response.isSuccessful) {
                            return@withContext Result.failure(
                                mapDriveHttpFailure(response.code, body, "Drive file name listing failed"),
                            )
                        }
                        val root = MeowmiSyncJson.parseToJsonElement(body).jsonObject
                        for (element in root["files"]?.jsonArray.orEmpty()) {
                            val name = element.jsonObject["name"]?.jsonPrimitive?.contentOrNull ?: continue
                            // Drive matches "contains" loosely, so keep only true prefix matches.
                            if (name.startsWith(namePrefix)) names.add(name)
                        }
                        val nextToken = root["nextPageToken"]?.jsonPrimitive?.contentOrNull
                            ?.takeIf { it.isNotBlank() }
                        if (nextToken != null && !seenPageTokens.add(nextToken)) {
                            return@withContext Result.failure(
                                IllegalStateException(
                                    "Drive file name listing failed: repeated nextPageToken cycle detected.",
                                ),
                            )
                        }
                        pageToken = nextToken
                    }
                    pages++
                } while (pageToken != null && pages < pageLimit)

                if (pageToken != null) {
                    return@withContext Result.failure(
                        IllegalStateException("Drive file name listing incomplete: exceeded $pageLimit pages."),
                    )
                }

                Result.success(names)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun syncPerDevice(
        accessToken: String,
        deviceId: String,
        knownLocalFileId: String? = null,
        previousLegacyFingerprints: Map<String, String>? = null,
        maxAttempts: Int = DEFAULT_MAX_ETAG_ATTEMPTS,
        mergeWithRemote: suspend (remoteReduced: SyncEnvelopeV1) -> SyncEnvelopeV1,
    ): DrivePerDeviceSyncResult {
        val attemptsLimit = maxAttempts.coerceAtLeast(1)
        val localFileName = MeowmiSyncCodec.deviceSyncFileName(deviceId)
        var preferredLocalFileId = knownLocalFileId?.takeIf { it.isNotBlank() }

        for (attempt in 1..attemptsLimit) {
            val listResult = listAllAppDataSyncFiles(accessToken)
            val listError = listResult.exceptionOrNull()
            if (listError != null) {
                if (listError is DriveUnauthorizedException) {
                    return DrivePerDeviceSyncResult.Unauthorized
                }
                return DrivePerDeviceSyncResult.Failed(
                    message = listError.message ?: "Failed to list cloud sync files.",
                    cause = listError,
                )
            }

            val allFiles = listResult.getOrNull().orEmpty()
            val legacyFiles = allFiles.filter { MeowmiSyncCodec.isLegacySyncFileName(it.name) }
            val deviceFiles = allFiles.filter { it.name.contains(MeowmiSyncCodec.DEVICE_SYNC_FILE_PREFIX) }

            val localTargetRef = preferredLocalFileId?.let { id ->
                deviceFiles.firstOrNull { it.id == id && it.name == localFileName }
            } ?: deviceFiles
                .filter { it.name == localFileName }
                .maxByOrNull { it.modifiedTime.orEmpty() }

            val decodedEnvelopes = mutableListOf<SyncEnvelopeV1>()
            var localRemoteEtag: String? = null
            var localBaselineVersion = localTargetRef?.version?.takeIf { it.isNotBlank() }
            var localBaselineMd5 = localTargetRef?.md5Checksum?.takeIf { it.isNotBlank() }

            val filesToRead = LinkedHashMap<String, DriveFileRef>()
            for (file in legacyFiles) {
                filesToRead[file.id] = file
            }
            for (file in deviceFiles) {
                filesToRead[file.id] = file
            }

            for (file in filesToRead.values) {
                val downloaded = downloadWithEtag(accessToken, file.id)
                when (downloaded) {
                    is DriveDownloadResult.Success -> {
                        if (file.id == localTargetRef?.id) {
                            localRemoteEtag = downloaded.etag?.takeIf { it.isNotBlank() }
                            if (
                                localRemoteEtag == null &&
                                localBaselineVersion == null &&
                                localBaselineMd5 == null
                            ) {
                                val snapshotResult = fetchFileVersionSnapshot(accessToken, file.id)
                                val snapshotError = snapshotResult.exceptionOrNull()
                                if (snapshotError != null) {
                                    if (snapshotError is DriveUnauthorizedException) {
                                        return DrivePerDeviceSyncResult.Unauthorized
                                    }
                                    return DrivePerDeviceSyncResult.Failed(
                                        message = snapshotError.message
                                            ?: "Failed to read cloud sync file metadata.",
                                        cause = snapshotError,
                                    )
                                }
                                val snapshot = snapshotResult.getOrNull()
                                localRemoteEtag = snapshot?.etag?.takeIf { it.isNotBlank() }
                                localBaselineVersion = snapshot?.version?.takeIf { it.isNotBlank() }
                                localBaselineMd5 = snapshot?.md5Checksum?.takeIf { it.isNotBlank() }
                            }
                        }

                        if (downloaded.bytes.isEmpty()) {
                            return DrivePerDeviceSyncResult.Paused(
                                reason = "Cloud sync paused: '${file.name}' is empty or unreadable. " +
                                    "Existing cloud files were left untouched.",
                            )
                        }

                        val decoded = try {
                            MeowmiSyncCodec.decodeEnvelopeGzip(downloaded.bytes)
                        } catch (e: Exception) {
                            return DrivePerDeviceSyncResult.Paused(
                                reason = "Cloud sync paused: could not decode '${file.name}'. " +
                                    "Existing cloud files were left untouched.",
                                cause = e,
                            )
                        }

                        if (decoded.schemaVersion > MeowmiSyncCodec.SUPPORTED_SCHEMA_VERSION) {
                            return DrivePerDeviceSyncResult.Paused(
                                reason = "Cloud sync paused: '${file.name}' uses newer schema version " +
                                    "${decoded.schemaVersion}. Update TachiMeowmi to continue syncing. " +
                                    "Existing cloud files were left untouched.",
                            )
                        }

                        decodedEnvelopes.add(decoded)
                    }
                    DriveDownloadResult.NotFound -> {
                        if (file.id == localTargetRef?.id) {
                            preferredLocalFileId = null
                        }
                    }
                    DriveDownloadResult.Unauthorized -> return DrivePerDeviceSyncResult.Unauthorized
                    is DriveDownloadResult.HttpError -> {
                        val apiDisabled = isApiDisabledError(downloaded.code, downloaded.body)
                        val message = when {
                            apiDisabled -> extractGoogleErrorMessage(downloaded.body)
                                ?: "Google Drive API is disabled for this project (HTTP ${downloaded.code})."
                            isRateLimitOrQuotaError(downloaded.code, downloaded.body) ->
                                "Google Drive rate limit or quota exceeded (HTTP ${downloaded.code}). " +
                                    "Try again shortly."
                            else -> extractGoogleErrorMessage(downloaded.body)
                                ?: "Failed to download cloud sync file (HTTP ${downloaded.code})."
                        }
                        return DrivePerDeviceSyncResult.Failed(
                            message = message,
                            cause = if (apiDisabled) DriveApiDisabledException(message) else null,
                        )
                    }
                }
            }

            val currentLegacyFingerprints = LinkedHashMap<String, String>()
            for (legacy in legacyFiles) {
                val fingerprint = "${legacy.md5Checksum.orEmpty()}|${legacy.modifiedTime.orEmpty()}"
                currentLegacyFingerprints[legacy.id] = fingerprint
            }

            val legacyChanged = previousLegacyFingerprints != null &&
                currentLegacyFingerprints.any { (id, fp) ->
                    val prev = previousLegacyFingerprints[id]
                    prev == null || prev != fp
                }
            val oldWriterWarning = if (legacyChanged) OLD_WRITER_WARNING_MESSAGE else null

            val remoteReduced = MeowmiSyncMerger.reduceEnvelopes(decodedEnvelopes)
            val merged = mergeWithRemote(remoteReduced)
            val encodedBytes = MeowmiSyncCodec.encodeEnvelopeGzip(merged)

            val uploadTargetId = localTargetRef?.id
            val uploadResult = if (uploadTargetId == null) {
                createAppDataFile(
                    accessToken = accessToken,
                    fileName = localFileName,
                    mimeType = GZIP_MIME_TYPE,
                    bytes = encodedBytes,
                )
            } else if (localRemoteEtag != null) {
                updateAppDataFileIfMatch(
                    accessToken = accessToken,
                    fileId = uploadTargetId,
                    mimeType = GZIP_MIME_TYPE,
                    bytes = encodedBytes,
                    etag = localRemoteEtag,
                )
            } else {
                val prePatchSnapshotResult = fetchFileVersionSnapshot(accessToken, uploadTargetId)
                val prePatchError = prePatchSnapshotResult.exceptionOrNull()
                if (prePatchError != null) {
                    if (prePatchError is DriveUnauthorizedException) {
                        return DrivePerDeviceSyncResult.Unauthorized
                    }
                    return DrivePerDeviceSyncResult.Failed(
                        message = prePatchError.message ?: "Failed to verify cloud sync file version.",
                        cause = prePatchError,
                    )
                }
                val currentSnapshot = prePatchSnapshotResult.getOrNull()
                val currentVersion = currentSnapshot?.version?.takeIf { it.isNotBlank() }
                val currentMd5 = currentSnapshot?.md5Checksum?.takeIf { it.isNotBlank() }
                val versionChanged = localBaselineVersion != null &&
                    currentVersion != null &&
                    currentVersion != localBaselineVersion
                val md5Changed = localBaselineMd5 != null &&
                    currentMd5 != null &&
                    currentMd5 != localBaselineMd5
                if (versionChanged || md5Changed) {
                    DriveUploadResult.PreconditionFailed
                } else {
                    updateAppDataFileIfMatch(
                        accessToken = accessToken,
                        fileId = uploadTargetId,
                        mimeType = GZIP_MIME_TYPE,
                        bytes = encodedBytes,
                        etag = null,
                    )
                }
            }

            when (uploadResult) {
                is DriveUploadResult.Success -> {
                    return DrivePerDeviceSyncResult.Success(
                        localDeviceFileId = uploadResult.fileId,
                        localDeviceFileName = localFileName,
                        etag = uploadResult.etag,
                        mergedEnvelope = merged,
                        remoteEnvelope = remoteReduced,
                        legacyFingerprints = currentLegacyFingerprints,
                        oldWriterWarning = oldWriterWarning,
                        attempts = attempt,
                    )
                }
                DriveUploadResult.PreconditionFailed -> {
                    preferredLocalFileId = null
                    if (attempt == attemptsLimit) {
                        return DrivePerDeviceSyncResult.ConflictExhausted(attempts = attemptsLimit)
                    }
                }
                DriveUploadResult.Unauthorized -> return DrivePerDeviceSyncResult.Unauthorized
                is DriveUploadResult.HttpError -> {
                    if (uploadResult.code == 404 && attempt < attemptsLimit) {
                        preferredLocalFileId = null
                        continue
                    }
                    val apiDisabled = isApiDisabledError(uploadResult.code, uploadResult.body)
                    val message = when {
                        apiDisabled -> extractGoogleErrorMessage(uploadResult.body)
                            ?: "Google Drive API is disabled for this project (HTTP ${uploadResult.code})."
                        isRateLimitOrQuotaError(uploadResult.code, uploadResult.body) ->
                            "Google Drive rate limit or quota exceeded (HTTP ${uploadResult.code}). " +
                                "Try again shortly."
                        else -> extractGoogleErrorMessage(uploadResult.body)
                            ?: "Failed to upload cloud sync file (HTTP ${uploadResult.code})."
                    }
                    return DrivePerDeviceSyncResult.Failed(
                        message = message,
                        cause = if (apiDisabled) DriveApiDisabledException(message) else null,
                    )
                }
            }
        }

        return DrivePerDeviceSyncResult.ConflictExhausted(attempts = attemptsLimit)
    }

    suspend fun findAppDataFile(accessToken: String, fileName: String): Result<DriveFileRef?> =
        withContext(Dispatchers.IO) {
            try {
                val escapedName = fileName
                    .replace("\\", "\\\\")
                    .replace("'", "\\'")
                val query = "name='$escapedName' and trashed=false"
                val url = HttpUrl.Builder()
                    .scheme("https")
                    .host(DRIVE_API_HOST)
                    .addPathSegments("drive/v3/files")
                    .addQueryParameter("spaces", APP_DATA_FOLDER)
                    .addQueryParameter("q", query)
                    .addQueryParameter("fields", "files(id,name,version,md5Checksum,modifiedTime,size)")
                    .addQueryParameter("orderBy", "modifiedTime desc")
                    .addQueryParameter("pageSize", "10")
                    .build()

                val request = Request.Builder()
                    .url(url)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("Authorization", "Bearer $accessToken")
                    .get()
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val body = response.body.string()
                    if (isRateLimitOrQuotaError(response.code, body)) {
                        return@withContext Result.failure(
                            DriveRateLimitException(
                                "Google Drive rate limit or quota exceeded (HTTP ${response.code}).",
                            ),
                        )
                    }
                    if (isApiDisabledError(response.code, body)) {
                        return@withContext Result.failure(
                            DriveApiDisabledException(
                                extractGoogleErrorMessage(body)
                                    ?: "Google Drive API is disabled for this project (HTTP ${response.code}).",
                            ),
                        )
                    }
                    if (isUnauthorizedHttpError(response.code, body)) {
                        return@withContext Result.failure(
                            DriveUnauthorizedException("Google Drive authorization expired (HTTP ${response.code})."),
                        )
                    }
                    if (!response.isSuccessful) {
                        val detail = extractGoogleErrorMessage(body) ?: body.take(MAX_ERROR_BODY_CHARS)
                        return@withContext Result.failure(
                            IllegalStateException("Drive file lookup failed (HTTP ${response.code}): $detail"),
                        )
                    }
                    val root = MeowmiSyncJson.parseToJsonElement(body).jsonObject
                    val files = root["files"]?.jsonArray.orEmpty()
                    val parsed = files.mapNotNull { element ->
                        val obj = element.jsonObject
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                            ?: return@mapNotNull null
                        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: ""
                        DriveFileRef(
                            id = id,
                            name = name,
                            modifiedTime = obj["modifiedTime"]?.jsonPrimitive?.contentOrNull,
                            size = obj["size"]?.jsonPrimitive?.longOrNull
                                ?: obj["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull(),
                            md5Checksum = obj["md5Checksum"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                            version = obj["version"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                        )
                    }
                    val match = parsed.firstOrNull { it.name == fileName } ?: parsed.firstOrNull()
                    Result.success(match)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun downloadWithEtag(accessToken: String, fileId: String): DriveDownloadResult =
        withContext(Dispatchers.IO) {
            val url = HttpUrl.Builder()
                .scheme("https")
                .host(DRIVE_API_HOST)
                .addPathSegments("drive/v3/files")
                .addPathSegment(fileId)
                .addQueryParameter("alt", "media")
                .build()

            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                when (response.code) {
                    in 200..299 -> DriveDownloadResult.Success(
                        bytes = response.body.bytes(),
                        etag = response.header("ETag"),
                    )
                    404 -> DriveDownloadResult.NotFound
                    401 -> DriveDownloadResult.Unauthorized
                    403 -> {
                        val body = response.body.string()
                        if (isApiDisabledError(response.code, body) || isRateLimitOrQuotaError(response.code, body)) {
                            DriveDownloadResult.HttpError(code = 403, body = body.take(MAX_ERROR_BODY_CHARS))
                        } else {
                            DriveDownloadResult.Unauthorized
                        }
                    }
                    else -> DriveDownloadResult.HttpError(
                        code = response.code,
                        body = response.body.string().take(MAX_ERROR_BODY_CHARS),
                    )
                }
            }
        }

    suspend fun fetchFileVersionSnapshot(
        accessToken: String,
        fileId: String,
    ): Result<DriveFileVersionSnapshot> = withContext(Dispatchers.IO) {
        try {
            val url = HttpUrl.Builder()
                .scheme("https")
                .host(DRIVE_API_HOST)
                .addPathSegments("drive/v3/files")
                .addPathSegment(fileId)
                .addQueryParameter("fields", "id,version,md5Checksum,modifiedTime")
                .build()

            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (response.code == 404) {
                    return@withContext Result.success(DriveFileVersionSnapshot())
                }
                if (isRateLimitOrQuotaError(response.code, body)) {
                    return@withContext Result.failure(
                        DriveRateLimitException(
                            "Google Drive rate limit or quota exceeded (HTTP ${response.code}).",
                        ),
                    )
                }
                if (isApiDisabledError(response.code, body)) {
                    return@withContext Result.failure(
                        DriveApiDisabledException(
                            extractGoogleErrorMessage(body)
                                ?: "Google Drive API is disabled for this project (HTTP ${response.code}).",
                        ),
                    )
                }
                if (isUnauthorizedHttpError(response.code, body)) {
                    return@withContext Result.failure(
                        DriveUnauthorizedException("Google Drive authorization expired (HTTP ${response.code})."),
                    )
                }
                if (!response.isSuccessful) {
                    val detail = extractGoogleErrorMessage(body)
                    val message = if (detail != null) {
                        "Failed to fetch cloud sync file metadata (HTTP ${response.code}): $detail"
                    } else {
                        "Failed to fetch cloud sync file metadata (HTTP ${response.code})."
                    }
                    return@withContext Result.failure(IllegalStateException(message))
                }
                val root = runCatching { MeowmiSyncJson.parseToJsonElement(body).jsonObject }.getOrNull()
                val etag = response.header("ETag")?.takeIf { it.isNotBlank() }
                val version = (root?.get("version") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                val md5Checksum = (root?.get("md5Checksum") as? JsonPrimitive)
                    ?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                Result.success(
                    DriveFileVersionSnapshot(
                        etag = etag,
                        version = version,
                        md5Checksum = md5Checksum,
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun fetchFileMetadataEtag(accessToken: String, fileId: String): Result<String?> =
        fetchFileVersionSnapshot(accessToken, fileId).map { it.etag }

    suspend fun createAppDataFile(
        accessToken: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): DriveUploadResult = withContext(Dispatchers.IO) {
        val boundary = "tachimeowmi_drive_${UUID.randomUUID().toString().replace("-", "")}"
        val metadataJson = buildJsonObject {
            put("name", fileName)
            put("parents", JsonArray(listOf(JsonPrimitive(APP_DATA_FOLDER))))
        }.toString()

        val multipartBytes = ByteArrayOutputStream().use { out ->
            out.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
            out.write("Content-Type: application/json; charset=UTF-8\r\n\r\n".toByteArray(Charsets.UTF_8))
            out.write(metadataJson.toByteArray(Charsets.UTF_8))
            out.write("\r\n--$boundary\r\n".toByteArray(Charsets.UTF_8))
            out.write("Content-Type: $mimeType\r\n\r\n".toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
            out.toByteArray()
        }

        val url = HttpUrl.Builder()
            .scheme("https")
            .host(DRIVE_API_HOST)
            .addPathSegments("upload/drive/v3/files")
            .addQueryParameter("uploadType", "multipart")
            .addQueryParameter("fields", "id,name")
            .build()

        val request = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Authorization", "Bearer $accessToken")
            .post(multipartBytes.toRequestBody("multipart/related; boundary=$boundary".toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val body = response.body.string()
            when (response.code) {
                in 200..299 -> {
                    val fileId = runCatching {
                        MeowmiSyncJson.parseToJsonElement(body).jsonObject["id"]?.jsonPrimitive?.contentOrNull
                    }.getOrNull().orEmpty()
                    if (fileId.isBlank()) {
                        DriveUploadResult.HttpError(response.code, "Missing file id in create response.")
                    } else {
                        DriveUploadResult.Success(fileId = fileId, etag = response.header("ETag"))
                    }
                }
                412 -> DriveUploadResult.PreconditionFailed
                401 -> DriveUploadResult.Unauthorized
                403 -> {
                    if (isApiDisabledError(response.code, body) || isRateLimitOrQuotaError(response.code, body)) {
                        DriveUploadResult.HttpError(code = 403, body = body.take(MAX_ERROR_BODY_CHARS))
                    } else {
                        DriveUploadResult.Unauthorized
                    }
                }
                else -> DriveUploadResult.HttpError(code = response.code, body = body.take(MAX_ERROR_BODY_CHARS))
            }
        }
    }

    suspend fun updateAppDataFileIfMatch(
        accessToken: String,
        fileId: String,
        mimeType: String,
        bytes: ByteArray,
        etag: String?,
    ): DriveUploadResult = withContext(Dispatchers.IO) {
        val normalizedEtag = etag?.takeIf { it.isNotBlank() }

        val url = HttpUrl.Builder()
            .scheme("https")
            .host(DRIVE_API_HOST)
            .addPathSegments("upload/drive/v3/files")
            .addPathSegment(fileId)
            .addQueryParameter("uploadType", "media")
            .addQueryParameter("fields", "id,name")
            .build()

        val requestBuilder = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Authorization", "Bearer $accessToken")
        if (normalizedEtag != null) {
            requestBuilder.header("If-Match", normalizedEtag)
        }
        val request = requestBuilder
            .patch(bytes.toRequestBody(mimeType.toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val body = response.body.string()
            when (response.code) {
                in 200..299 -> {
                    val returnedId = runCatching {
                        MeowmiSyncJson.parseToJsonElement(body).jsonObject["id"]?.jsonPrimitive?.contentOrNull
                    }.getOrNull().takeIf { !it.isNullOrBlank() } ?: fileId
                    DriveUploadResult.Success(fileId = returnedId, etag = response.header("ETag"))
                }
                412 -> DriveUploadResult.PreconditionFailed
                401 -> DriveUploadResult.Unauthorized
                403 -> {
                    if (isApiDisabledError(response.code, body) || isRateLimitOrQuotaError(response.code, body)) {
                        DriveUploadResult.HttpError(code = 403, body = body.take(MAX_ERROR_BODY_CHARS))
                    } else {
                        DriveUploadResult.Unauthorized
                    }
                }
                else -> DriveUploadResult.HttpError(code = response.code, body = body.take(MAX_ERROR_BODY_CHARS))
            }
        }
    }

    suspend fun syncWithEtagRetry(
        accessToken: String,
        fileName: String = MeowmiSyncCodec.SYNC_FILE_NAME,
        knownFileId: String? = null,
        maxAttempts: Int = DEFAULT_MAX_ETAG_ATTEMPTS,
        mergeWithRemote: suspend (remote: SyncEnvelopeV1?) -> SyncEnvelopeV1,
    ): DriveSyncRetryResult {
        val attemptsLimit = maxAttempts.coerceAtLeast(1)
        var currentFileId = knownFileId?.takeIf { it.isNotBlank() }

        for (attempt in 1..attemptsLimit) {
            var queriedLookupThisAttempt = false
            var existingRef: DriveFileRef? = null
            if (currentFileId == null || attempt > 1) {
                currentFileId = null
                val lookup = findAppDataFile(accessToken, fileName)
                val lookupError = lookup.exceptionOrNull()
                if (lookupError != null) {
                    if (lookupError is DriveUnauthorizedException) {
                        return DriveSyncRetryResult.Unauthorized
                    }
                    return DriveSyncRetryResult.Failed(
                        message = lookupError.message ?: "Failed to locate cloud sync file.",
                        cause = lookupError,
                    )
                }
                existingRef = lookup.getOrNull()
                currentFileId = existingRef?.id
                queriedLookupThisAttempt = true
            }

            var remoteEnvelope: SyncEnvelopeV1? = null
            var remoteEtag: String? = null
            var baselineVersion: String? = existingRef?.version?.takeIf { it.isNotBlank() }
            var baselineMd5: String? = existingRef?.md5Checksum?.takeIf { it.isNotBlank() }

            var resolvedId = currentFileId
            if (resolvedId != null) {
                var downloaded = downloadWithEtag(accessToken, resolvedId)
                if (downloaded is DriveDownloadResult.NotFound && !queriedLookupThisAttempt) {
                    // Cached file id is stale; re-query Drive before assuming no file exists.
                    currentFileId = null
                    val lookup = findAppDataFile(accessToken, fileName)
                    val lookupError = lookup.exceptionOrNull()
                    if (lookupError != null) {
                        if (lookupError is DriveUnauthorizedException) {
                            return DriveSyncRetryResult.Unauthorized
                        }
                        return DriveSyncRetryResult.Failed(
                            message = lookupError.message ?: "Failed to re-locate cloud sync file.",
                            cause = lookupError,
                        )
                    }
                    existingRef = lookup.getOrNull()
                    resolvedId = existingRef?.id
                    currentFileId = resolvedId
                    baselineVersion = existingRef?.version?.takeIf { it.isNotBlank() }
                    baselineMd5 = existingRef?.md5Checksum?.takeIf { it.isNotBlank() }
                    downloaded = if (resolvedId != null) {
                        downloadWithEtag(accessToken, resolvedId)
                    } else {
                        DriveDownloadResult.NotFound
                    }
                }

                when (downloaded) {
                    is DriveDownloadResult.Success -> {
                        remoteEtag = downloaded.etag?.takeIf { it.isNotBlank() }
                        if (
                            remoteEtag == null &&
                            resolvedId != null &&
                            baselineVersion == null &&
                            baselineMd5 == null
                        ) {
                            val snapshotResult = fetchFileVersionSnapshot(accessToken, resolvedId)
                            val snapshotError = snapshotResult.exceptionOrNull()
                            if (snapshotError != null) {
                                if (snapshotError is DriveUnauthorizedException) {
                                    return DriveSyncRetryResult.Unauthorized
                                }
                                return DriveSyncRetryResult.Failed(
                                    message = snapshotError.message ?: "Failed to read cloud sync file metadata.",
                                    cause = snapshotError,
                                )
                            }
                            val snapshot = snapshotResult.getOrNull()
                            remoteEtag = snapshot?.etag?.takeIf { it.isNotBlank() }
                            baselineVersion = snapshot?.version?.takeIf { it.isNotBlank() }
                            baselineMd5 = snapshot?.md5Checksum?.takeIf { it.isNotBlank() }
                        }
                        remoteEnvelope = try {
                            if (downloaded.bytes.isEmpty()) {
                                null
                            } else {
                                MeowmiSyncCodec.decodeEnvelopeGzip(downloaded.bytes)
                            }
                        } catch (e: Exception) {
                            return DriveSyncRetryResult.Failed(
                                message = "Cloud sync payload could not be decoded: ${e.message}",
                                cause = e,
                            )
                        }
                    }
                    DriveDownloadResult.NotFound -> {
                        currentFileId = null
                    }
                    DriveDownloadResult.Unauthorized -> return DriveSyncRetryResult.Unauthorized
                    is DriveDownloadResult.HttpError -> {
                        val apiDisabled = isApiDisabledError(downloaded.code, downloaded.body)
                        val message = when {
                            apiDisabled -> extractGoogleErrorMessage(downloaded.body)
                                ?: "Google Drive API is disabled for this project (HTTP ${downloaded.code})."
                            isRateLimitOrQuotaError(downloaded.code, downloaded.body) ->
                                "Google Drive rate limit or quota exceeded (HTTP ${downloaded.code}). " +
                                    "Try again shortly."
                            else -> extractGoogleErrorMessage(downloaded.body)
                                ?: "Failed to download cloud sync file (HTTP ${downloaded.code})."
                        }
                        return DriveSyncRetryResult.Failed(
                            message = message,
                            cause = if (apiDisabled) DriveApiDisabledException(message) else null,
                        )
                    }
                }
            }

            val merged = mergeWithRemote(remoteEnvelope)
            val encodedBytes = MeowmiSyncCodec.encodeEnvelopeGzip(merged)

            val uploadTargetId = currentFileId
            val uploadResult = if (uploadTargetId == null) {
                createAppDataFile(
                    accessToken = accessToken,
                    fileName = fileName,
                    mimeType = GZIP_MIME_TYPE,
                    bytes = encodedBytes,
                )
            } else if (remoteEtag != null) {
                updateAppDataFileIfMatch(
                    accessToken = accessToken,
                    fileId = uploadTargetId,
                    mimeType = GZIP_MIME_TYPE,
                    bytes = encodedBytes,
                    etag = remoteEtag,
                )
            } else {
                val prePatchSnapshotResult = fetchFileVersionSnapshot(accessToken, uploadTargetId)
                val prePatchError = prePatchSnapshotResult.exceptionOrNull()
                if (prePatchError != null) {
                    if (prePatchError is DriveUnauthorizedException) {
                        return DriveSyncRetryResult.Unauthorized
                    }
                    return DriveSyncRetryResult.Failed(
                        message = prePatchError.message ?: "Failed to verify cloud sync file version.",
                        cause = prePatchError,
                    )
                }
                val currentSnapshot = prePatchSnapshotResult.getOrNull()
                val currentVersion = currentSnapshot?.version?.takeIf { it.isNotBlank() }
                val currentMd5 = currentSnapshot?.md5Checksum?.takeIf { it.isNotBlank() }
                val versionChanged = baselineVersion != null &&
                    currentVersion != null &&
                    currentVersion != baselineVersion
                val md5Changed = baselineMd5 != null &&
                    currentMd5 != null &&
                    currentMd5 != baselineMd5
                if (versionChanged || md5Changed) {
                    DriveUploadResult.PreconditionFailed
                } else {
                    updateAppDataFileIfMatch(
                        accessToken = accessToken,
                        fileId = uploadTargetId,
                        mimeType = GZIP_MIME_TYPE,
                        bytes = encodedBytes,
                        etag = null,
                    )
                }
            }

            when (uploadResult) {
                is DriveUploadResult.Success -> {
                    return DriveSyncRetryResult.Success(
                        fileId = uploadResult.fileId,
                        etag = uploadResult.etag,
                        mergedEnvelope = merged,
                        attempts = attempt,
                    )
                }
                DriveUploadResult.PreconditionFailed -> {
                    currentFileId = null
                    if (attempt == attemptsLimit) {
                        return DriveSyncRetryResult.ConflictExhausted(attempts = attemptsLimit)
                    }
                    // Continue loop: re-query file id, re-download latest payload + ETag, re-merge, and re-upload.
                }
                DriveUploadResult.Unauthorized -> return DriveSyncRetryResult.Unauthorized
                is DriveUploadResult.HttpError -> {
                    if (uploadResult.code == 404 && attempt < attemptsLimit) {
                        currentFileId = null
                        continue
                    }
                    val apiDisabled = isApiDisabledError(uploadResult.code, uploadResult.body)
                    val message = when {
                        apiDisabled -> extractGoogleErrorMessage(uploadResult.body)
                            ?: "Google Drive API is disabled for this project (HTTP ${uploadResult.code})."
                        isRateLimitOrQuotaError(uploadResult.code, uploadResult.body) ->
                            "Google Drive rate limit or quota exceeded (HTTP ${uploadResult.code}). Try again shortly."
                        else -> extractGoogleErrorMessage(uploadResult.body)
                            ?: "Failed to upload cloud sync file (HTTP ${uploadResult.code})."
                    }
                    return DriveSyncRetryResult.Failed(
                        message = message,
                        cause = if (apiDisabled) DriveApiDisabledException(message) else null,
                    )
                }
            }
        }

        return DriveSyncRetryResult.ConflictExhausted(attempts = attemptsLimit)
    }

    suspend fun uploadPanelBlobIfAbsent(
        accessToken: String,
        sha256: String,
        bytes: ByteArray,
    ): Result<String?> {
        if (bytes.isEmpty() || bytes.size > MeowmiSyncCodec.MAX_PANEL_BLOB_BYTES) {
            return Result.success(null)
        }
        val fileName = MeowmiSyncCodec.panelBlobFileName(sha256)
        val existing = findAppDataFile(accessToken, fileName)
        val existingErr = existing.exceptionOrNull()
        if (existingErr != null) {
            return Result.failure(existingErr)
        }
        if (existing.getOrNull() != null) {
            return Result.success(fileName)
        }
        return when (val uploaded = createAppDataFile(accessToken, fileName, JPEG_MIME_TYPE, bytes)) {
            is DriveUploadResult.Success -> Result.success(fileName)
            DriveUploadResult.Unauthorized -> Result.failure(
                DriveUnauthorizedException("Google Drive authorization expired while uploading panel snapshot."),
            )
            DriveUploadResult.PreconditionFailed -> Result.success(fileName)
            is DriveUploadResult.HttpError -> {
                val apiDisabled = isApiDisabledError(uploaded.code, uploaded.body)
                val message = extractGoogleErrorMessage(uploaded.body)
                    ?: if (apiDisabled) {
                        "Google Drive API is disabled for this project (HTTP ${uploaded.code})."
                    } else {
                        "Panel snapshot upload failed (HTTP ${uploaded.code})."
                    }
                Result.failure(
                    if (apiDisabled) DriveApiDisabledException(message) else IllegalStateException(message),
                )
            }
        }
    }

    suspend fun downloadPanelBlob(
        accessToken: String,
        fileName: String,
    ): Result<ByteArray?> {
        val refResult = findAppDataFile(accessToken, fileName)
        val refErr = refResult.exceptionOrNull()
        if (refErr != null) {
            return Result.failure(refErr)
        }
        val ref = refResult.getOrNull() ?: return Result.success(null)
        val reportedSize = ref.size
        if (reportedSize != null && reportedSize > MeowmiSyncCodec.MAX_PANEL_BLOB_BYTES) {
            return Result.success(null)
        }
        return when (val downloaded = downloadWithEtag(accessToken, ref.id)) {
            is DriveDownloadResult.Success -> {
                if (downloaded.bytes.size > MeowmiSyncCodec.MAX_PANEL_BLOB_BYTES) {
                    Result.success(null)
                } else {
                    Result.success(downloaded.bytes)
                }
            }
            DriveDownloadResult.NotFound -> Result.success(null)
            DriveDownloadResult.Unauthorized -> Result.failure(
                DriveUnauthorizedException("Google Drive authorization expired while downloading panel snapshot."),
            )
            is DriveDownloadResult.HttpError -> {
                val apiDisabled = isApiDisabledError(downloaded.code, downloaded.body)
                val message = extractGoogleErrorMessage(downloaded.body)
                    ?: if (apiDisabled) {
                        "Google Drive API is disabled for this project (HTTP ${downloaded.code})."
                    } else {
                        "Panel snapshot download failed (HTTP ${downloaded.code})."
                    }
                Result.failure(
                    if (apiDisabled) DriveApiDisabledException(message) else IllegalStateException(message),
                )
            }
        }
    }

    suspend fun findOrCreateDriveFolder(
        accessToken: String,
        name: String,
        parentId: String? = null,
        appProperties: Map<String, String> = emptyMap(),
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val parentClause = parentId?.takeIf { it.isNotBlank() }?.let {
                " and '${escapeDriveQueryValue(it)}' in parents"
            }.orEmpty()

            if (appProperties.isNotEmpty()) {
                val propClauses = appProperties.entries.joinToString(" and ") { (k, v) ->
                    "appProperties has { key='${escapeDriveQueryValue(k)}' and value='${escapeDriveQueryValue(v)}' }"
                }
                val propQuery = "$propClauses and mimeType='$FOLDER_MIME_TYPE' and trashed=false$parentClause"
                val byProp = queryDriveFiles(accessToken, propQuery, pageSize = 5).getOrThrow()
                val existing = byProp.firstOrNull()
                if (existing != null) {
                    return@withContext Result.success(existing.id)
                }
            }

            val nameQuery = "name='${escapeDriveQueryValue(name)}' and " +
                "mimeType='$FOLDER_MIME_TYPE' and trashed=false$parentClause"
            val byName = queryDriveFiles(accessToken, nameQuery, pageSize = 5).getOrThrow()
            val existingByName = byName.firstOrNull { it.name == name } ?: byName.firstOrNull()
            if (existingByName != null) {
                return@withContext Result.success(existingByName.id)
            }

            val metadataJson = buildJsonObject {
                put("name", name)
                put("mimeType", FOLDER_MIME_TYPE)
                if (!parentId.isNullOrBlank()) {
                    put("parents", JsonArray(listOf(JsonPrimitive(parentId))))
                }
                if (appProperties.isNotEmpty()) {
                    put(
                        "appProperties",
                        buildJsonObject {
                            appProperties.forEach { (k, v) -> put(k, v) }
                        },
                    )
                }
            }.toString()

            val url = HttpUrl.Builder()
                .scheme("https")
                .host(DRIVE_API_HOST)
                .addPathSegments("drive/v3/files")
                .addQueryParameter("fields", DRIVE_LIBRARY_FILE_FIELDS)
                .build()

            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Authorization", "Bearer $accessToken")
                .post(metadataJson.toRequestBody(JSON_MIME_TYPE.toMediaType()))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        mapDriveHttpFailure(response.code, body, "Failed to create Google Drive folder"),
                    )
                }
                val created = parseDriveLibraryFile(MeowmiSyncJson.parseToJsonElement(body).jsonObject)
                    ?: return@withContext Result.failure(
                        IllegalStateException("Missing folder id in Drive folder create response."),
                    )
                Result.success(created.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun findDriveFileByAppProperty(
        accessToken: String,
        key: String,
        value: String,
    ): Result<DriveLibraryFile?> = withContext(Dispatchers.IO) {
        try {
            val query = "appProperties has { key='${escapeDriveQueryValue(key)}' and " +
                "value='${escapeDriveQueryValue(value)}' } and trashed=false"
            val files = queryDriveFiles(
                accessToken = accessToken,
                query = query,
                pageSize = 10,
                orderBy = "modifiedTime desc",
            ).getOrThrow()
            Result.success(files.firstOrNull())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun listDriveFilesInFolder(
        accessToken: String,
        folderId: String,
        mimeTypeFilter: String? = null,
    ): Result<List<DriveLibraryFile>> = withContext(Dispatchers.IO) {
        try {
            val mimeClause = mimeTypeFilter?.takeIf { it.isNotBlank() }?.let {
                " and mimeType='${escapeDriveQueryValue(it)}'"
            }.orEmpty()
            val query = "'${escapeDriveQueryValue(folderId)}' in parents and trashed=false$mimeClause"
            val collected = mutableListOf<DriveLibraryFile>()
            var pageToken: String? = null
            var pages = 0

            do {
                val urlBuilder = HttpUrl.Builder()
                    .scheme("https")
                    .host(DRIVE_API_HOST)
                    .addPathSegments("drive/v3/files")
                    .addQueryParameter("spaces", DRIVE_SPACE)
                    .addQueryParameter("q", query)
                    .addQueryParameter("fields", "nextPageToken,files($DRIVE_LIBRARY_FILE_FIELDS)")
                    .addQueryParameter("orderBy", "name")
                    .addQueryParameter("pageSize", "100")
                if (!pageToken.isNullOrBlank()) {
                    urlBuilder.addQueryParameter("pageToken", pageToken)
                }

                val request = Request.Builder()
                    .url(urlBuilder.build())
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("Authorization", "Bearer $accessToken")
                    .get()
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val body = response.body.string()
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            mapDriveHttpFailure(response.code, body, "Failed to list Google Drive folder"),
                        )
                    }
                    val root = MeowmiSyncJson.parseToJsonElement(body).jsonObject
                    val files = root["files"]?.jsonArray.orEmpty()
                    for (element in files) {
                        parseDriveLibraryFile(element.jsonObject)?.let(collected::add)
                    }
                    pageToken = root["nextPageToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                }
                pages++
            } while (pageToken != null && pages < MAX_LIST_PAGES)

            Result.success(collected)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun uploadCbzResumable(
        accessToken: String,
        parentFolderId: String,
        fileName: String,
        cbzFile: File,
        appProperties: Map<String, String> = emptyMap(),
        existingFileId: String? = null,
    ): Result<DriveLibraryFile> = withContext(Dispatchers.IO) {
        try {
            if (!cbzFile.exists() || !cbzFile.isFile) {
                return@withContext Result.failure(
                    IllegalArgumentException("CBZ file does not exist: ${cbzFile.absolutePath}"),
                )
            }

            val totalBytes = cbzFile.length()
            val updateFileId = existingFileId?.takeIf { it.isNotBlank() }
            val metadataJson = buildJsonObject {
                put("name", fileName)
                put("mimeType", CBZ_MIME_TYPE)
                if (updateFileId == null) {
                    put("parents", JsonArray(listOf(JsonPrimitive(parentFolderId))))
                }
                if (appProperties.isNotEmpty()) {
                    put(
                        "appProperties",
                        buildJsonObject {
                            appProperties.forEach { (k, v) -> put(k, v) }
                        },
                    )
                }
            }.toString()

            val initUrlBuilder = HttpUrl.Builder()
                .scheme("https")
                .host(DRIVE_API_HOST)
                .addPathSegments("upload/drive/v3/files")
            if (updateFileId != null) {
                initUrlBuilder.addPathSegment(updateFileId)
            }
            val initUrl = initUrlBuilder
                .addQueryParameter("uploadType", "resumable")
                .addQueryParameter("fields", DRIVE_LIBRARY_FILE_FIELDS)
                .build()

            val metadataBody = metadataJson.toRequestBody(JSON_MIME_TYPE.toMediaType())
            val initRequestBuilder = Request.Builder()
                .url(initUrl)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Authorization", "Bearer $accessToken")
                .header("X-Upload-Content-Type", CBZ_MIME_TYPE)
                .header("X-Upload-Content-Length", totalBytes.toString())
            val initRequest = if (updateFileId != null) {
                initRequestBuilder.patch(metadataBody).build()
            } else {
                initRequestBuilder.post(metadataBody).build()
            }

            val sessionUri = httpClient.newCall(initRequest).execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        mapDriveHttpFailure(response.code, body, "Failed to initiate resumable CBZ upload"),
                    )
                }
                response.header("Location")?.takeIf { it.isNotBlank() }
                    ?: return@withContext Result.failure(
                        IllegalStateException("Google Drive did not return a resumable upload Location header."),
                    )
            }

            if (totalBytes == 0L) {
                val emptyRequest = Request.Builder()
                    .url(sessionUri)
                    .cacheControl(CacheControl.FORCE_NETWORK)
                    .header("Authorization", "Bearer $accessToken")
                    .put(ByteArray(0).toRequestBody(CBZ_MIME_TYPE.toMediaType()))
                    .build()

                return@withContext httpClient.newCall(emptyRequest).execute().use { response ->
                    val body = response.body.string()
                    if (!response.isSuccessful) {
                        return@use Result.failure(
                            mapDriveHttpFailure(response.code, body, "Failed to upload empty CBZ file"),
                        )
                    }
                    val uploaded = parseDriveLibraryFile(MeowmiSyncJson.parseToJsonElement(body).jsonObject)
                        ?: return@use Result.failure(
                            IllegalStateException("Missing file metadata in CBZ upload response."),
                        )
                    Result.success(uploaded)
                }
            }

            val chunkBuffer = ByteArray(minOf(RESUMABLE_CHUNK_BYTES.toLong(), totalBytes).toInt())
            RandomAccessFile(cbzFile, "r").use { raf ->
                var offset = 0L
                while (offset < totalBytes) {
                    raf.seek(offset)
                    val targetLen = minOf(chunkBuffer.size.toLong(), totalBytes - offset).toInt()
                    var filled = 0
                    while (filled < targetLen) {
                        val read = raf.read(chunkBuffer, filled, targetLen - filled)
                        if (read <= 0) break
                        filled += read
                    }
                    if (filled <= 0) {
                        return@withContext Result.failure(
                            IllegalStateException("Unexpected EOF while streaming CBZ upload at offset $offset."),
                        )
                    }

                    val endByte = offset + filled - 1
                    val chunkRequest = Request.Builder()
                        .url(sessionUri)
                        .cacheControl(CacheControl.FORCE_NETWORK)
                        .header("Authorization", "Bearer $accessToken")
                        .header("Content-Range", "bytes $offset-$endByte/$totalBytes")
                        .put(chunkBuffer.toRequestBody(CBZ_MIME_TYPE.toMediaType(), 0, filled))
                        .build()

                    val completedFile = httpClient.newCall(chunkRequest).execute().use { response ->
                        val body = response.body.string()
                        when (response.code) {
                            308 -> {
                                val rangeHeader = response.header("Range")
                                val nextOffset = parseNextOffsetFromRangeHeader(rangeHeader) ?: (offset + filled)
                                if (nextOffset <= offset) {
                                    return@withContext Result.failure(
                                        IllegalStateException(
                                            "Resumable CBZ upload stalled at byte $offset (Range=$rangeHeader).",
                                        ),
                                    )
                                }
                                offset = nextOffset
                                null
                            }
                            in 200..299 -> {
                                parseDriveLibraryFile(MeowmiSyncJson.parseToJsonElement(body).jsonObject)
                                    ?: return@withContext Result.failure(
                                        IllegalStateException("Missing file metadata in CBZ upload response."),
                                    )
                            }
                            else -> {
                                return@withContext Result.failure(
                                    mapDriveHttpFailure(response.code, body, "Resumable CBZ upload chunk failed"),
                                )
                            }
                        }
                    }

                    if (completedFile != null) {
                        return@withContext Result.success(completedFile)
                    }
                }
            }

            Result.failure(IllegalStateException("Resumable CBZ upload ended without a final response from Drive."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadDriveFileToFile(
        accessToken: String,
        fileId: String,
        destFile: File,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val url = HttpUrl.Builder()
                .scheme("https")
                .host(DRIVE_API_HOST)
                .addPathSegments("drive/v3/files")
                .addPathSegment(fileId)
                .addQueryParameter("alt", "media")
                .build()

            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val body = response.body.string()
                    return@withContext Result.failure(
                        mapDriveHttpFailure(response.code, body, "Failed to download Google Drive file"),
                    )
                }
                destFile.parentFile?.mkdirs()
                try {
                    response.body.byteStream().use { input ->
                        FileOutputStream(destFile).use { output ->
                            input.copyTo(output, bufferSize = STREAM_BUFFER_BYTES)
                        }
                    }
                } catch (e: Exception) {
                    destFile.delete()
                    throw e
                }
                Result.success(Unit)
            }
        } catch (e: CancellationException) {
            destFile.delete()
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Revalidates target metadata via `files.get` and moves a chapter backup CBZ to Google Drive Trash
     * using `PATCH {"trashed": true}` only. Never falls back to HTTP DELETE and never targets appDataFolder.
     */
    suspend fun trashDriveFile(
        accessToken: String,
        fileId: String,
        expectedMangaKey: String,
        expectedChapterHash: String,
    ): DriveTrashResult = withContext(Dispatchers.IO) {
        val cleanFileId = fileId.trim()
        val cleanMangaKey = expectedMangaKey.trim()
        val cleanChapterHash = expectedChapterHash.trim()
        if (cleanFileId.isEmpty() || cleanMangaKey.isEmpty() || cleanChapterHash.isEmpty()) {
            return@withContext DriveTrashResult.Denied(
                "Missing required file identifier, manga key, or chapter hash for Drive Trash.",
            )
        }

        try {
            val getUrl = HttpUrl.Builder()
                .scheme("https")
                .host(DRIVE_API_HOST)
                .addPathSegments("drive/v3/files")
                .addPathSegment(cleanFileId)
                .addQueryParameter("fields", "id,name,trashed,capabilities(canTrash),appProperties")
                .build()

            val getRequest = Request.Builder()
                .url(getUrl)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()

            val metadataObj = httpClient.newCall(getRequest).execute().use { response ->
                val body = response.body.string()
                when {
                    response.code == 404 -> return@withContext DriveTrashResult.NotFound
                    isRateLimitOrQuotaError(response.code, body) -> return@withContext DriveTrashResult.Failed(
                        "Google Drive rate limit or quota exceeded (HTTP ${response.code}).",
                        DriveRateLimitException("Google Drive rate limit or quota exceeded (HTTP ${response.code})."),
                    )
                    isApiDisabledError(response.code, body) -> {
                        val msg = extractGoogleErrorMessage(body)
                            ?: "Google Drive API is disabled for this project (HTTP ${response.code})."
                        return@withContext DriveTrashResult.Failed(msg, DriveApiDisabledException(msg))
                    }
                    isUnauthorizedHttpError(response.code, body) -> return@withContext DriveTrashResult.Unauthorized
                    !response.isSuccessful -> {
                        val detail = extractGoogleErrorMessage(body) ?: body.take(MAX_ERROR_BODY_CHARS)
                        return@withContext DriveTrashResult.Failed(
                            "Failed to verify Drive file metadata before trashing (HTTP ${response.code}): $detail",
                        )
                    }
                    else -> runCatching { MeowmiSyncJson.parseToJsonElement(body).jsonObject }.getOrNull()
                        ?: return@withContext DriveTrashResult.Failed(
                            "Google Drive returned unreadable metadata while verifying file before trashing.",
                        )
                }
            }

            val appProperties = (metadataObj["appProperties"] as? JsonObject)
                ?.mapNotNull { (key, value) -> value.jsonPrimitive.contentOrNull?.let { key to it } }
                ?.toMap()
                .orEmpty()

            val role = appProperties[MeowmiChapterBackupManager.PROP_ROLE]
            if (role != MeowmiChapterBackupManager.ROLE_CHAPTER_CBZ) {
                return@withContext DriveTrashResult.Denied(
                    "Refused to trash Drive file: unexpected role '${role.orEmpty()}'.",
                )
            }
            val actualMangaKey = appProperties[MeowmiChapterBackupManager.PROP_MANGA_KEY]
            if (actualMangaKey != cleanMangaKey) {
                return@withContext DriveTrashResult.Denied(
                    "Refused to trash Drive file: manga key mismatch.",
                )
            }
            val actualChapterHash = appProperties[MeowmiChapterBackupManager.PROP_CHAPTER_HASH]
            if (actualChapterHash != cleanChapterHash) {
                return@withContext DriveTrashResult.Denied(
                    "Refused to trash Drive file: chapter hash mismatch.",
                )
            }

            val alreadyTrashed = (metadataObj["trashed"] as? JsonPrimitive)?.booleanOrNull == true
            if (alreadyTrashed) {
                return@withContext DriveTrashResult.AlreadyTrashed(cleanFileId)
            }

            val canTrash = ((metadataObj["capabilities"] as? JsonObject)?.get("canTrash") as? JsonPrimitive)
                ?.booleanOrNull == true
            if (!canTrash) {
                return@withContext DriveTrashResult.Denied(
                    "Google Drive denied trashing this file (canTrash=false).",
                )
            }

            val patchUrl = HttpUrl.Builder()
                .scheme("https")
                .host(DRIVE_API_HOST)
                .addPathSegments("drive/v3/files")
                .addPathSegment(cleanFileId)
                .addQueryParameter("fields", "id,trashed")
                .build()

            val patchBody = buildJsonObject {
                put("trashed", true)
            }.toString()

            val patchRequest = Request.Builder()
                .url(patchUrl)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Authorization", "Bearer $accessToken")
                .patch(patchBody.toRequestBody(JSON_MIME_TYPE.toMediaType()))
                .build()

            httpClient.newCall(patchRequest).execute().use { response ->
                val body = response.body.string()
                when {
                    response.code == 404 -> DriveTrashResult.NotFound
                    isRateLimitOrQuotaError(response.code, body) -> DriveTrashResult.Failed(
                        "Google Drive rate limit or quota exceeded (HTTP ${response.code}).",
                        DriveRateLimitException("Google Drive rate limit or quota exceeded (HTTP ${response.code})."),
                    )
                    isApiDisabledError(response.code, body) -> {
                        val msg = extractGoogleErrorMessage(body)
                            ?: "Google Drive API is disabled for this project (HTTP ${response.code})."
                        DriveTrashResult.Failed(msg, DriveApiDisabledException(msg))
                    }
                    response.code == 401 -> DriveTrashResult.Unauthorized
                    response.code == 403 -> DriveTrashResult.Denied(
                        extractGoogleErrorMessage(body) ?: "Google Drive denied moving this file to Trash (HTTP 403).",
                    )
                    !response.isSuccessful -> {
                        val detail = extractGoogleErrorMessage(body) ?: body.take(MAX_ERROR_BODY_CHARS)
                        DriveTrashResult.Failed("Failed to move Drive file to Trash (HTTP ${response.code}): $detail")
                    }
                    else -> {
                        val parsed = runCatching { MeowmiSyncJson.parseToJsonElement(body).jsonObject }.getOrNull()
                        val trashedFlag = (parsed?.get("trashed") as? JsonPrimitive)?.booleanOrNull
                        if (trashedFlag == false) {
                            DriveTrashResult.Denied("Google Drive did not move this file to Trash.")
                        } else {
                            DriveTrashResult.Trashed(cleanFileId)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DriveTrashResult.Failed(e.message ?: "Failed to move Drive file to Trash.", e)
        }
    }

    private fun queryDriveFiles(
        accessToken: String,
        query: String,
        pageSize: Int,
        orderBy: String? = null,
    ): Result<List<DriveLibraryFile>> {
        val urlBuilder = HttpUrl.Builder()
            .scheme("https")
            .host(DRIVE_API_HOST)
            .addPathSegments("drive/v3/files")
            .addQueryParameter("spaces", DRIVE_SPACE)
            .addQueryParameter("q", query)
            .addQueryParameter("fields", "files($DRIVE_LIBRARY_FILE_FIELDS)")
            .addQueryParameter("pageSize", pageSize.toString())
        if (!orderBy.isNullOrBlank()) {
            urlBuilder.addQueryParameter("orderBy", orderBy)
        }

        val request = Request.Builder()
            .url(urlBuilder.build())
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()

        return httpClient.newCall(request).execute().use { response ->
            val body = response.body.string()
            if (!response.isSuccessful) {
                return@use Result.failure(
                    mapDriveHttpFailure(response.code, body, "Google Drive file query failed"),
                )
            }
            val root = MeowmiSyncJson.parseToJsonElement(body).jsonObject
            val files = root["files"]?.jsonArray.orEmpty()
                .mapNotNull { parseDriveLibraryFile(it.jsonObject) }
            Result.success(files)
        }
    }

    private fun mapDriveHttpFailure(code: Int, body: String, actionDescription: String): Throwable {
        if (isRateLimitOrQuotaError(code, body)) {
            return DriveRateLimitException("Google Drive rate limit or quota exceeded (HTTP $code).")
        }
        if (isApiDisabledError(code, body)) {
            return DriveApiDisabledException(
                extractGoogleErrorMessage(body)
                    ?: "Google Drive API is disabled for this project (HTTP $code).",
            )
        }
        if (isUnauthorizedHttpError(code, body)) {
            return DriveUnauthorizedException("Google Drive authorization expired (HTTP $code).")
        }
        val detail = extractGoogleErrorMessage(body) ?: body.take(MAX_ERROR_BODY_CHARS)
        return IllegalStateException("$actionDescription (HTTP $code): $detail")
    }

    private fun parseDriveLibraryFile(obj: JsonObject): DriveLibraryFile? {
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: ""
        val mimeType = obj["mimeType"]?.jsonPrimitive?.contentOrNull
        val size = obj["size"]?.jsonPrimitive?.longOrNull
            ?: obj["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val modifiedTime = obj["modifiedTime"]?.jsonPrimitive?.contentOrNull
        val parents = (obj["parents"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { parent -> parent.isNotBlank() } }
            .orEmpty()
        val appProperties = (obj["appProperties"] as? JsonObject)
            ?.mapNotNull { (key, value) -> value.jsonPrimitive.contentOrNull?.let { key to it } }
            ?.toMap()
            .orEmpty()
        return DriveLibraryFile(
            id = id,
            name = name,
            mimeType = mimeType,
            size = size,
            modifiedTime = modifiedTime,
            parents = parents,
            appProperties = appProperties,
        )
    }

    private fun parseNextOffsetFromRangeHeader(rangeHeader: String?): Long? {
        if (rangeHeader.isNullOrBlank()) return null
        val dashIdx = rangeHeader.lastIndexOf('-')
        if (dashIdx < 0 || dashIdx >= rangeHeader.lastIndex) return null
        val endByte = rangeHeader.substring(dashIdx + 1).trim().toLongOrNull() ?: return null
        return endByte + 1L
    }

    private fun escapeDriveQueryValue(value: String): String {
        return value.replace("\\", "\\\\").replace("'", "\\'")
    }

    companion object {
        const val DRIVE_API_HOST = "www.googleapis.com"
        const val APP_DATA_FOLDER = "appDataFolder"
        const val DRIVE_SPACE = "drive"
        const val GZIP_MIME_TYPE = "application/gzip"
        const val JPEG_MIME_TYPE = "image/jpeg"
        const val JSON_MIME_TYPE = "application/json; charset=UTF-8"
        const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
        const val CBZ_MIME_TYPE = "application/vnd.comicbook+zip"
        const val DEFAULT_MAX_ETAG_ATTEMPTS = 3
        const val OLD_WRITER_WARNING_MESSAGE =
            "An older version of TachiMeowmi synced to the legacy cloud file. " +
                "Its changes were merged safely. Update all devices to the latest version."
        private const val DRIVE_LIBRARY_FILE_FIELDS = "id,name,mimeType,size,modifiedTime,parents,appProperties"
        private const val RESUMABLE_CHUNK_BYTES = 5 * 1024 * 1024
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val MAX_LIST_PAGES = 100
        private const val MAX_ERROR_BODY_CHARS = 4096

        private val RATE_LIMIT_REASONS = setOf(
            "ratelimitexceeded",
            "userratelimitexceeded",
            "quotaexceeded",
            "dailylimitexceeded",
            "sharingratelimitexceeded",
            "backenderror",
        )

        private val API_DISABLED_REASONS = setOf(
            "accessnotconfigured",
            "service_disabled",
        )

        internal fun extractGoogleErrorMessage(body: String): String? {
            if (body.isBlank()) return null
            val root = runCatching { MeowmiSyncJson.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: return null
            val errorObj = root["error"]?.jsonObject
            val topMessage = errorObj?.get("message")?.jsonPrimitive?.contentOrNull?.trim()
            if (!topMessage.isNullOrEmpty()) return topMessage

            val errors = errorObj?.get("errors")?.jsonArray.orEmpty()
            for (entry in errors) {
                val msg = runCatching {
                    entry.jsonObject["message"]?.jsonPrimitive?.contentOrNull?.trim()
                }.getOrNull()
                if (!msg.isNullOrEmpty()) return msg
            }

            val oauthDesc = root["error_description"]?.jsonPrimitive?.contentOrNull?.trim()
            return oauthDesc?.takeIf { it.isNotEmpty() }
        }

        internal fun isApiDisabledError(code: Int, body: String): Boolean {
            if (code != 403 || body.isBlank()) return false
            val root = runCatching { MeowmiSyncJson.parseToJsonElement(body).jsonObject }.getOrNull()
            if (root != null) {
                val errorObj = root["error"]?.jsonObject
                if (errorObj != null) {
                    val errors = errorObj["errors"]?.jsonArray.orEmpty()
                    for (entry in errors) {
                        val reason = runCatching {
                            entry.jsonObject["reason"]?.jsonPrimitive?.contentOrNull
                        }.getOrNull()
                        if (!reason.isNullOrBlank() && reason.lowercase() in API_DISABLED_REASONS) {
                            return true
                        }
                    }
                    val details = errorObj["details"]?.jsonArray.orEmpty()
                    for (entry in details) {
                        val reason = runCatching {
                            entry.jsonObject["reason"]?.jsonPrimitive?.contentOrNull
                        }.getOrNull()
                        if (!reason.isNullOrBlank() && reason.lowercase() in API_DISABLED_REASONS) {
                            return true
                        }
                    }
                }
            }
            val message = (extractGoogleErrorMessage(body) ?: body).lowercase()
            return "has not been used in project" in message ||
                "is disabled" in message ||
                "service_disabled" in message ||
                "accessnotconfigured" in message
        }

        internal fun isRateLimitOrQuotaError(code: Int, body: String): Boolean {
            if (code == 429) return true
            if (code != 403 || body.isBlank()) return false
            val root = runCatching { MeowmiSyncJson.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: return false
            val errorObj = root["error"]?.jsonObject ?: return false
            val errors = errorObj["errors"]?.jsonArray.orEmpty()
            for (entry in errors) {
                val reason = runCatching {
                    entry.jsonObject["reason"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                if (!reason.isNullOrBlank() && reason.lowercase() in RATE_LIMIT_REASONS) {
                    return true
                }
            }
            val status = errorObj["status"]?.jsonPrimitive?.contentOrNull?.lowercase()
            return status == "resource_exhausted"
        }

        internal fun isUnauthorizedHttpError(code: Int, body: String): Boolean {
            return when (code) {
                401 -> true
                403 -> !isApiDisabledError(code, body) && !isRateLimitOrQuotaError(code, body)
                else -> false
            }
        }

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build()
        }
    }
}
