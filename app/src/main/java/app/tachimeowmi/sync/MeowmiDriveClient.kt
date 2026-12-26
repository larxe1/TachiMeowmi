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
                if (response.code == 401 || response.code == 403) {
                    return@withContext Result.failure(
                        DriveUnauthorizedException("Google Drive authorization expired (HTTP ${response.code})."),
                    )
                }
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Failed to fetch Google Drive profile (HTTP ${response.code})."),
                    )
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
                    if (response.code == 401 || response.code == 403) {
                        return@withContext Result.failure(
                            DriveUnauthorizedException("Google Drive authorization expired (HTTP ${response.code})."),
                        )
                    }
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            IllegalStateException("Drive file lookup failed (HTTP ${response.code}): $body"),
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
                    401, 403 -> DriveDownloadResult.Unauthorized
                    else -> DriveDownloadResult.HttpError(
                        code = response.code,
                        body = response.body.string().take(500),
                    )
                }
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
                401, 403 -> DriveUploadResult.Unauthorized
                else -> DriveUploadResult.HttpError(code = response.code, body = body.take(500))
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
            .patch(bytes.toRequestBody(mimeType.toMediaType()))

        if (!etag.isNullOrBlank()) {
            requestBuilder.header("If-Match", etag)
        }

        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            val body = response.body.string()
            when (response.code) {
                in 200..299 -> {
                    val returnedId = runCatching {
                        MeowmiSyncJson.parseToJsonElement(body).jsonObject["id"]?.jsonPrimitive?.contentOrNull
                    }.getOrNull().takeIf { !it.isNullOrBlank() } ?: fileId
                    DriveUploadResult.Success(fileId = returnedId, etag = response.header("ETag"))
                }
                412 -> DriveUploadResult.PreconditionFailed
                401, 403 -> DriveUploadResult.Unauthorized
                else -> DriveUploadResult.HttpError(code = response.code, body = body.take(500))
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
            if (currentFileId == null || attempt > 1) {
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
            }

            var remoteEnvelope: SyncEnvelopeV1? = null
            var remoteEtag: String? = null

            val resolvedId = currentFileId
            if (resolvedId != null) {
                when (val downloaded = downloadWithEtag(accessToken, resolvedId)) {
                    is DriveDownloadResult.Success -> {
                        remoteEtag = downloaded.etag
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
                        // Cached file id no longer exists; fall back to create on this attempt.
                        currentFileId = null
                    }
                    DriveDownloadResult.Unauthorized -> return DriveSyncRetryResult.Unauthorized
                    is DriveDownloadResult.HttpError -> {
                        return DriveSyncRetryResult.Failed(
                            message = "Failed to download cloud sync file (HTTP ${downloaded.code}).",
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
                    if (attempt == attemptsLimit) {
                        return DriveSyncRetryResult.ConflictExhausted(attempts = attemptsLimit)
                    }
                    // Continue loop: re-download latest payload + ETag, re-merge, and re-upload.
                }
                DriveUploadResult.Unauthorized -> return DriveSyncRetryResult.Unauthorized
                is DriveUploadResult.HttpError -> {
                    return DriveSyncRetryResult.Failed(
                        message = "Failed to upload cloud sync file (HTTP ${uploadResult.code}).",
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
            is DriveUploadResult.HttpError -> Result.failure(
                IllegalStateException("Panel snapshot upload failed (HTTP ${uploaded.code})."),
            )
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
            is DriveDownloadResult.HttpError -> Result.failure(
                IllegalStateException("Panel snapshot download failed (HTTP ${downloaded.code})."),
            )
        }
    }

    companion object {
        const val DRIVE_API_HOST = "www.googleapis.com"
        const val APP_DATA_FOLDER = "appDataFolder"
        const val GZIP_MIME_TYPE = "application/gzip"
        const val JPEG_MIME_TYPE = "image/jpeg"
        const val DEFAULT_MAX_ETAG_ATTEMPTS = 3

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build()
        }
    }
}
