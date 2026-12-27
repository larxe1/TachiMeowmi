package app.tachimeowmi.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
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
                    .addQueryParameter("fields", "files(id,name,modifiedTime,size,md5Checksum)")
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
                            md5Checksum = obj["md5Checksum"]?.jsonPrimitive?.contentOrNull,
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

    suspend fun fetchFileMetadataEtag(accessToken: String, fileId: String): Result<String?> =
        withContext(Dispatchers.IO) {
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
                        return@withContext Result.success(null)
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
                    val etag = response.header("ETag")?.takeIf { it.isNotBlank() }
                    Result.success(etag)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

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
        val requiredEtag = etag?.takeIf { it.isNotBlank() }
            ?: return@withContext DriveUploadResult.HttpError(
                code = 428,
                body = "Missing ETag for conditional If-Match update.",
            )

        val url = HttpUrl.Builder()
            .scheme("https")
            .host(DRIVE_API_HOST)
            .addPathSegments("upload/drive/v3/files")
            .addPathSegment(fileId)
            .addQueryParameter("uploadType", "media")
            .addQueryParameter("fields", "id,name")
            .build()

        val request = Request.Builder()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Authorization", "Bearer $accessToken")
            .header("If-Match", requiredEtag)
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
                currentFileId = lookup.getOrNull()?.id
                queriedLookupThisAttempt = true
            }

            var remoteEnvelope: SyncEnvelopeV1? = null
            var remoteEtag: String? = null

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
                    resolvedId = lookup.getOrNull()?.id
                    currentFileId = resolvedId
                    downloaded = if (resolvedId != null) {
                        downloadWithEtag(accessToken, resolvedId)
                    } else {
                        DriveDownloadResult.NotFound
                    }
                }

                when (downloaded) {
                    is DriveDownloadResult.Success -> {
                        remoteEtag = downloaded.etag?.takeIf { it.isNotBlank() }
                        if (remoteEtag == null && resolvedId != null) {
                            val metaResult = fetchFileMetadataEtag(accessToken, resolvedId)
                            val metaError = metaResult.exceptionOrNull()
                            if (metaError != null) {
                                if (metaError is DriveUnauthorizedException) {
                                    return DriveSyncRetryResult.Unauthorized
                                }
                                return DriveSyncRetryResult.Failed(
                                    message = metaError.message ?: "Failed to read cloud sync file ETag.",
                                    cause = metaError,
                                )
                            }
                            remoteEtag = metaResult.getOrNull()?.takeIf { it.isNotBlank() }
                        }
                        if (remoteEtag == null) {
                            return DriveSyncRetryResult.Failed(
                                message = "Google Drive did not return an ETag for cloud sync file; " +
                                    "aborting update to avoid overwriting remote changes.",
                            )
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
            } else {
                updateAppDataFileIfMatch(
                    accessToken = accessToken,
                    fileId = uploadTargetId,
                    mimeType = GZIP_MIME_TYPE,
                    bytes = encodedBytes,
                    etag = remoteEtag,
                )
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

    companion object {
        const val DRIVE_API_HOST = "www.googleapis.com"
        const val APP_DATA_FOLDER = "appDataFolder"
        const val GZIP_MIME_TYPE = "application/gzip"
        const val JPEG_MIME_TYPE = "image/jpeg"
        const val DEFAULT_MAX_ETAG_ATTEMPTS = 3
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
