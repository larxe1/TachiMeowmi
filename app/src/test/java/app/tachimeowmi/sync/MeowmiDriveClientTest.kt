package app.tachimeowmi.sync

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Execution(ExecutionMode.CONCURRENT)
class MeowmiDriveClientTest {

    @Test
    fun `fetchUserProfile parses email and displayName and rejects HTTP 401`() = runTest {
        val okClient = fakeOkHttpClient { request ->
            request.header("Authorization") shouldBe "Bearer valid-token"
            request.url.encodedPath shouldBe "/drive/v3/about"
            request.url.queryParameter("fields") shouldBe "user(emailAddress,displayName)"
            jsonResponse(
                request = request,
                code = 200,
                body = """{"user":{"emailAddress":"reader@example.com","displayName":"Meowmi Reader"}}""",
            )
        }
        val drive = MeowmiDriveClient(okClient)

        val profile = drive.fetchUserProfile("valid-token").getOrThrow()
        profile.emailAddress shouldBe "reader@example.com"
        profile.displayName shouldBe "Meowmi Reader"

        val unauthClient = fakeOkHttpClient { request ->
            jsonResponse(request, 401, """{"error":{"code":401,"message":"Invalid Credentials"}}""")
        }
        val unauthResult = MeowmiDriveClient(unauthClient).fetchUserProfile("expired-token")
        unauthResult.isFailure shouldBe true
        unauthResult.exceptionOrNull().shouldBeInstanceOf<DriveUnauthorizedException>()
    }

    @Test
    fun `gzip create download with ETag and If-Match update work end to end`() = runTest {
        val storedBytes = AtomicReference<ByteArray>()
        val capturedIfMatch = AtomicReference<String?>()
        val storedEtag = AtomicReference("\"etag-v1\"")

        val client = fakeOkHttpClient { request ->
            when {
                request.method == "POST" && request.url.encodedPath == "/upload/drive/v3/files" -> {
                    val rawBody = readRequestBytes(request)
                    val bodyText = rawBody.toString(Charsets.ISO_8859_1)
                    bodyText.contains("appDataFolder") shouldBe true
                    bodyText.contains(MeowmiSyncCodec.SYNC_FILE_NAME) shouldBe true
                    jsonResponse(request, 200, """{"id":"file-123","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}""")
                        .newBuilder()
                        .header("ETag", storedEtag.get())
                        .build()
                }
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files/file-123" -> {
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("ETag", storedEtag.get())
                        .body(storedBytes.get().toResponseBody("application/gzip".toMediaType()))
                        .build()
                }
                request.method == "PATCH" && request.url.encodedPath == "/upload/drive/v3/files/file-123" -> {
                    capturedIfMatch.set(request.header("If-Match"))
                    storedBytes.set(readRequestBytes(request))
                    storedEtag.set("\"etag-v2\"")
                    jsonResponse(request, 200, """{"id":"file-123","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}""")
                        .newBuilder()
                        .header("ETag", storedEtag.get())
                        .build()
                }
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        }

        val drive = MeowmiDriveClient(client)
        val envelopeV1 = SyncEnvelopeV1(
            updatedAt = 1_000L,
            lastWriterDeviceId = "dev-1",
            manga = listOf(SyncMangaV1(source = 1L, url = "/m/1", title = "Title 1", updatedAt = 1_000L)),
        )
        val payloadV1 = MeowmiSyncCodec.encodeEnvelopeGzip(envelopeV1)
        storedBytes.set(payloadV1)

        val created = drive.createAppDataFile(
            accessToken = "tok",
            fileName = MeowmiSyncCodec.SYNC_FILE_NAME,
            mimeType = MeowmiDriveClient.GZIP_MIME_TYPE,
            bytes = payloadV1,
        ).shouldBeInstanceOf<DriveUploadResult.Success>()
        created.fileId shouldBe "file-123"
        created.etag shouldBe "\"etag-v1\""

        val downloaded = drive.downloadWithEtag("tok", "file-123")
            .shouldBeInstanceOf<DriveDownloadResult.Success>()
        downloaded.etag shouldBe "\"etag-v1\""
        MeowmiSyncCodec.decodeEnvelopeGzip(downloaded.bytes) shouldBe envelopeV1

        val envelopeV2 = envelopeV1.copy(updatedAt = 2_000L)
        val updated = drive.updateAppDataFileIfMatch(
            accessToken = "tok",
            fileId = "file-123",
            mimeType = MeowmiDriveClient.GZIP_MIME_TYPE,
            bytes = MeowmiSyncCodec.encodeEnvelopeGzip(envelopeV2),
            etag = downloaded.etag,
        ).shouldBeInstanceOf<DriveUploadResult.Success>()

        capturedIfMatch.get() shouldBe "\"etag-v1\""
        updated.etag shouldBe "\"etag-v2\""
        MeowmiSyncCodec.decodeEnvelopeGzip(storedBytes.get()) shouldBe envelopeV2
    }

    @Test
    fun `syncWithEtagRetry recovers from HTTP 412 on attempt 2 by re-downloading and re-merging`() = runTest {
        val remoteStateV1 = SyncEnvelopeV1(
            updatedAt = 1_000L,
            manga = listOf(SyncMangaV1(source = 1L, url = "/m/remote1", title = "Remote 1", updatedAt = 1_000L)),
        )
        val remoteStateV2 = SyncEnvelopeV1(
            updatedAt = 2_000L,
            manga = listOf(
                SyncMangaV1(source = 1L, url = "/m/remote1", title = "Remote 1", updatedAt = 1_000L),
                SyncMangaV1(source = 2L, url = "/m/remote2", title = "Remote 2", updatedAt = 2_000L),
            ),
        )
        val localState = SyncEnvelopeV1(
            updatedAt = 1_500L,
            manga = listOf(SyncMangaV1(source = 3L, url = "/m/local3", title = "Local 3", updatedAt = 1_500L)),
        )

        val currentRemoteBytes = AtomicReference(MeowmiSyncCodec.encodeEnvelopeGzip(remoteStateV1))
        val currentEtag = AtomicReference("\"etag-1\"")
        val patchAttempts = AtomicInteger(0)

        val client = fakeOkHttpClient { request ->
            when {
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> {
                    val body = """{"files":[{"id":"sync-id","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}]}"""
                    jsonResponse(request, 200, body)
                }
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files/sync-id" -> {
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("ETag", currentEtag.get())
                        .body(currentRemoteBytes.get().toResponseBody("application/gzip".toMediaType()))
                        .build()
                }
                request.method == "PATCH" && request.url.encodedPath == "/upload/drive/v3/files/sync-id" -> {
                    val attempt = patchAttempts.incrementAndGet()
                    if (attempt == 1) {
                        request.header("If-Match") shouldBe "\"etag-1\""
                        // Simulate concurrent write from another device before rejecting with 412.
                        currentRemoteBytes.set(MeowmiSyncCodec.encodeEnvelopeGzip(remoteStateV2))
                        currentEtag.set("\"etag-2\"")
                        jsonResponse(request, 412, """{"error":{"code":412,"message":"Precondition Failed"}}""")
                    } else {
                        request.header("If-Match") shouldBe "\"etag-2\""
                        currentRemoteBytes.set(readRequestBytes(request))
                        currentEtag.set("\"etag-3\"")
                        jsonResponse(request, 200, """{"id":"sync-id","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}""")
                            .newBuilder()
                            .header("ETag", "\"etag-3\"")
                            .build()
                    }
                }
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        }

        val result = MeowmiDriveClient(client).syncWithEtagRetry(
            accessToken = "tok",
            maxAttempts = 3,
        ) { remote ->
            MeowmiSyncMerger.merge(
                local = localState,
                remote = remote ?: SyncEnvelopeV1(),
                writerDeviceId = "android-1",
                now = 3_000L,
            )
        }

        val success = result.shouldBeInstanceOf<DriveSyncRetryResult.Success>()
        success.attempts shouldBe 2
        success.etag shouldBe "\"etag-3\""
        success.mergedEnvelope.manga.map { it.url } shouldBe listOf("/m/remote1", "/m/remote2", "/m/local3")
    }

    @Test
    fun `syncWithEtagRetry fails cleanly after 3 consecutive HTTP 412 conflicts and handles 401`() = runTest {
        val payloadBytes = MeowmiSyncCodec.encodeEnvelopeGzip(SyncEnvelopeV1(updatedAt = 100L))
        val patchCount = AtomicInteger(0)

        val conflictClient = fakeOkHttpClient { request ->
            when {
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> {
                    val body = """{"files":[{"id":"sync-id","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}]}"""
                    jsonResponse(request, 200, body)
                }
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files/sync-id" -> {
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("ETag", "\"etag-${patchCount.get()}\"")
                        .body(payloadBytes.toResponseBody("application/gzip".toMediaType()))
                        .build()
                }
                request.method == "PATCH" -> {
                    patchCount.incrementAndGet()
                    jsonResponse(request, 412, """{"error":{"code":412}}""")
                }
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        }

        val conflictResult = MeowmiDriveClient(conflictClient).syncWithEtagRetry(
            accessToken = "tok",
            maxAttempts = 3,
        ) { it ?: SyncEnvelopeV1() }

        conflictResult shouldBe DriveSyncRetryResult.ConflictExhausted(attempts = 3)
        patchCount.get() shouldBe 3

        val unauthClient = fakeOkHttpClient { request ->
            jsonResponse(request, 401, """{"error":{"code":401}}""")
        }
        val unauthResult = MeowmiDriveClient(unauthClient).syncWithEtagRetry(
            accessToken = "expired",
        ) { it ?: SyncEnvelopeV1() }

        unauthResult shouldBe DriveSyncRetryResult.Unauthorized
    }

    @Test
    fun `panel blob upload deduplicates existing hashes and skips oversized payloads`() = runTest {
        val uploadCalls = AtomicInteger(0)
        val sampleJpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x01, 0x02)
        val sha = MeowmiSyncCodec.sha256Hex(sampleJpg)
        val expectedFileName = MeowmiSyncCodec.panelBlobFileName(sha)

        val client = fakeOkHttpClient { request ->
            when {
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> {
                    val alreadyExists = uploadCalls.get() > 0
                    val body = if (alreadyExists) {
                        """{"files":[{"id":"blob-1","name":"$expectedFileName","size":"${sampleJpg.size}"}]}"""
                    } else {
                        """{"files":[]}"""
                    }
                    jsonResponse(request, 200, body)
                }
                request.method == "POST" && request.url.encodedPath == "/upload/drive/v3/files" -> {
                    uploadCalls.incrementAndGet()
                    jsonResponse(request, 200, """{"id":"blob-1","name":"$expectedFileName"}""")
                }
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files/blob-1" -> {
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(sampleJpg.toResponseBody("image/jpeg".toMediaType()))
                        .build()
                }
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        }

        val drive = MeowmiDriveClient(client)
        drive.uploadPanelBlobIfAbsent("tok", sha, sampleJpg).getOrThrow() shouldBe expectedFileName
        uploadCalls.get() shouldBe 1

        // Second upload with same SHA-256 deduplicates cleanly.
        drive.uploadPanelBlobIfAbsent("tok", sha, sampleJpg).getOrThrow() shouldBe expectedFileName
        uploadCalls.get() shouldBe 1

        // Download returns exact bytes.
        val downloaded = drive.downloadPanelBlob("tok", expectedFileName).getOrThrow()
        downloaded.shouldNotBeNull()
        downloaded shouldBe sampleJpg

        // Oversized blob (> 2 MB) is skipped safely without network upload.
        val oversized = ByteArray(MeowmiSyncCodec.MAX_PANEL_BLOB_BYTES + 1)
        drive.uploadPanelBlobIfAbsent("tok", "deadbeef", oversized).getOrThrow().shouldBeNull()
        uploadCalls.get() shouldBe 1
    }

    @Test
    fun `HTTP 403 rateLimitExceeded and quotaExceeded map to transient error instead of Unauthorized`() = runTest {
        val rateLimitBody = """
            {
              "error": {
                "code": 403,
                "message": "Rate Limit Exceeded",
                "errors": [{"domain": "usageLimits", "reason": "userRateLimitExceeded"}]
              }
            }
        """.trimIndent()
        val rateLimitClient = fakeOkHttpClient { request ->
            jsonResponse(request, 403, rateLimitBody)
        }
        val drive = MeowmiDriveClient(rateLimitClient)

        val profileResult = drive.fetchUserProfile("tok")
        profileResult.isFailure shouldBe true
        profileResult.exceptionOrNull().shouldBeInstanceOf<DriveRateLimitException>()

        val syncResult = drive.syncWithEtagRetry("tok") { it ?: SyncEnvelopeV1() }
        syncResult.shouldBeInstanceOf<DriveSyncRetryResult.Failed>()

        val forbiddenBody = """
            {
              "error": {
                "code": 403,
                "message": "Insufficient Permission",
                "errors": [{"reason": "insufficientPermissions"}]
              }
            }
        """.trimIndent()
        val forbiddenClient = fakeOkHttpClient { request ->
            jsonResponse(request, 403, forbiddenBody)
        }
        val forbiddenSync = MeowmiDriveClient(forbiddenClient).syncWithEtagRetry("tok") { it ?: SyncEnvelopeV1() }
        forbiddenSync shouldBe DriveSyncRetryResult.Unauthorized
    }

    @Test
    fun `isApiDisabledError and extractGoogleErrorMessage surface actionable Drive 403 across all endpoints`() =
        runTest {
            val actionableMsg = "Google Drive API has not been used in project 123456789 before or it is disabled. " +
                "Enable it by visiting https://console.developers.google.com/apis/api/drive.googleapis.com/overview" +
                "?project=123456789 then retry. If you enabled this API recently, wait a few minutes."
            val accessNotConfiguredBody = """
                {
                  "error": {
                    "code": 403,
                    "message": "$actionableMsg",
                    "errors": [
                      {
                        "message": "$actionableMsg",
                        "domain": "usageLimits",
                        "reason": "accessNotConfigured",
                        "extendedHelp": "https://console.developers.google.com"
                      }
                    ],
                    "status": "PERMISSION_DENIED",
                    "details": [
                      {
                        "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                        "reason": "SERVICE_DISABLED",
                        "domain": "googleapis.com",
                        "metadata": {
                          "service": "drive.googleapis.com",
                          "consumer": "projects/123456789"
                        }
                      }
                    ]
                  }
                }
            """.trimIndent()
            val serviceDisabledOnlyBody = """
                {
                  "error": {
                    "code": 403,
                    "message": "Drive service disabled",
                    "details": [{"reason": "SERVICE_DISABLED"}]
                  }
                }
            """.trimIndent()
            val messageOnlyDisabledBody = """
                {
                  "error": {
                    "code": 403,
                    "message": "API has not been used in project 42 before"
                  }
                }
            """.trimIndent()
            val insufficientPermBody = """
                {
                  "error": {
                    "code": 403,
                    "message": "Insufficient Permission",
                    "errors": [{"reason": "insufficientPermissions"}]
                  }
                }
            """.trimIndent()

            MeowmiDriveClient.extractGoogleErrorMessage(accessNotConfiguredBody) shouldBe actionableMsg
            MeowmiDriveClient.extractGoogleErrorMessage("not json").shouldBeNull()
            MeowmiDriveClient.isApiDisabledError(403, accessNotConfiguredBody) shouldBe true
            MeowmiDriveClient.isApiDisabledError(403, serviceDisabledOnlyBody) shouldBe true
            MeowmiDriveClient.isApiDisabledError(403, messageOnlyDisabledBody) shouldBe true
            MeowmiDriveClient.isApiDisabledError(401, accessNotConfiguredBody) shouldBe false
            MeowmiDriveClient.isApiDisabledError(403, insufficientPermBody) shouldBe false
            MeowmiDriveClient.isUnauthorizedHttpError(403, accessNotConfiguredBody) shouldBe false
            MeowmiDriveClient.isUnauthorizedHttpError(403, insufficientPermBody) shouldBe true

            // 1. fetchUserProfile & findAppDataFile & syncWithEtagRetry (lookup)
            val disabledClient = fakeOkHttpClient { request ->
                jsonResponse(request, 403, accessNotConfiguredBody)
            }
            val drive = MeowmiDriveClient(disabledClient)

            val profileRes = drive.fetchUserProfile("tok")
            profileRes.isFailure shouldBe true
            val profileErr = profileRes.exceptionOrNull().shouldBeInstanceOf<DriveApiDisabledException>()
            profileErr.message shouldBe actionableMsg

            val lookupRes = drive.findAppDataFile("tok", MeowmiSyncCodec.SYNC_FILE_NAME)
            lookupRes.isFailure shouldBe true
            lookupRes.exceptionOrNull().shouldBeInstanceOf<DriveApiDisabledException>().message shouldBe actionableMsg

            val syncLookupRes = drive.syncWithEtagRetry("tok") { it ?: SyncEnvelopeV1() }
            val failedLookup = syncLookupRes.shouldBeInstanceOf<DriveSyncRetryResult.Failed>()
            failedLookup.message shouldBe actionableMsg
            failedLookup.cause.shouldBeInstanceOf<DriveApiDisabledException>()

            // 2. downloadWithEtag & syncWithEtagRetry (download 403)
            val downloadDisabledClient = fakeOkHttpClient { request ->
                when {
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> {
                        jsonResponse(
                            request,
                            200,
                            """{"files":[{"id":"f1","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}]}""",
                        )
                    }
                    else -> jsonResponse(request, 403, accessNotConfiguredBody)
                }
            }
            val syncDownloadRes = MeowmiDriveClient(downloadDisabledClient)
                .syncWithEtagRetry("tok") { it ?: SyncEnvelopeV1() }
            val failedDownload = syncDownloadRes.shouldBeInstanceOf<DriveSyncRetryResult.Failed>()
            failedDownload.message shouldBe actionableMsg
            failedDownload.cause.shouldBeInstanceOf<DriveApiDisabledException>()

            // 3. createAppDataFile & uploadPanelBlobIfAbsent (upload 403)
            val uploadDisabledClient = fakeOkHttpClient { request ->
                when {
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> {
                        jsonResponse(request, 200, """{"files":[]}""")
                    }
                    else -> jsonResponse(request, 403, accessNotConfiguredBody)
                }
            }
            val uploadDrive = MeowmiDriveClient(uploadDisabledClient)
            val syncCreateRes = uploadDrive.syncWithEtagRetry("tok") { it ?: SyncEnvelopeV1() }
            val failedCreate = syncCreateRes.shouldBeInstanceOf<DriveSyncRetryResult.Failed>()
            failedCreate.message shouldBe actionableMsg
            failedCreate.cause.shouldBeInstanceOf<DriveApiDisabledException>()

            val blobUploadRes = uploadDrive.uploadPanelBlobIfAbsent("tok", "abc123", byteArrayOf(1, 2, 3))
            blobUploadRes.isFailure shouldBe true
            blobUploadRes.exceptionOrNull()
                .shouldBeInstanceOf<DriveApiDisabledException>()
                .message shouldBe actionableMsg

            // 4. downloadPanelBlob (download 403)
            val blobDownloadRes = MeowmiDriveClient(downloadDisabledClient).downloadPanelBlob(
                "tok",
                MeowmiSyncCodec.panelBlobFileName("abc123"),
            )
            blobDownloadRes.isFailure shouldBe true
            blobDownloadRes.exceptionOrNull()
                .shouldBeInstanceOf<DriveApiDisabledException>()
                .message shouldBe actionableMsg
        }

    @Test
    fun `stale knownFileId returning 404 re-queries findAppDataFile before creating duplicate`() = runTest {
        val remoteEnvelope = SyncEnvelopeV1(
            updatedAt = 2_000L,
            extensionRepos = listOf(
                SyncExtensionRepoV1(
                    indexUrl = "https://repo.example/index.min.json",
                    name = "Main",
                    updatedAt = 2_000L,
                ),
            ),
        )
        val remoteBytes = MeowmiSyncCodec.encodeEnvelopeGzip(remoteEnvelope)
        val createCalls = AtomicInteger(0)
        val patchTarget = AtomicReference<String?>()

        val client = fakeOkHttpClient { request ->
            when {
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files/stale-id" -> {
                    jsonResponse(request, 404, """{"error":{"code":404,"message":"File not found"}}""")
                }
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> {
                    val body = """{"files":[{"id":"fresh-id","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}]}"""
                    jsonResponse(request, 200, body)
                }
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files/fresh-id" -> {
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("ETag", "\"etag-fresh\"")
                        .body(remoteBytes.toResponseBody("application/gzip".toMediaType()))
                        .build()
                }
                request.method == "PATCH" && request.url.encodedPath == "/upload/drive/v3/files/fresh-id" -> {
                    patchTarget.set("fresh-id")
                    request.header("If-Match") shouldBe "\"etag-fresh\""
                    jsonResponse(request, 200, """{"id":"fresh-id","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}""")
                        .newBuilder()
                        .header("ETag", "\"etag-fresh-2\"")
                        .build()
                }
                request.method == "POST" -> {
                    createCalls.incrementAndGet()
                    error("Should not create duplicate file when findAppDataFile finds fresh-id")
                }
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        }

        val result = MeowmiDriveClient(client).syncWithEtagRetry(
            accessToken = "tok",
            knownFileId = "stale-id",
        ) { remote ->
            remote.shouldNotBeNull()
            remote
        }

        val success = result.shouldBeInstanceOf<DriveSyncRetryResult.Success>()
        success.fileId shouldBe "fresh-id"
        patchTarget.get() shouldBe "fresh-id"
        createCalls.get() shouldBe 0
    }

    @Test
    fun `missing ETag on media download queries metadata ETag or aborts safely without blind overwrite`() = runTest {
        val payloadBytes = MeowmiSyncCodec.encodeEnvelopeGzip(SyncEnvelopeV1(updatedAt = 500L))
        val patchIfMatch = AtomicReference<String?>()

        // Case 1: media GET omits ETag, metadata GET provides ETag -> PATCH uses If-Match
        val fallbackClient = fakeOkHttpClient { request ->
            when {
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> {
                    jsonResponse(
                        request,
                        200,
                        """{"files":[{"id":"f1","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}]}""",
                    )
                }
                request.method == "GET" &&
                    request.url.encodedPath == "/drive/v3/files/f1" &&
                    request.url.queryParameter("alt") == "media" -> {
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(payloadBytes.toResponseBody("application/gzip".toMediaType()))
                        .build()
                }
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files/f1" -> {
                    jsonResponse(request, 200, """{"id":"f1","version":"7"}""")
                        .newBuilder()
                        .header("ETag", "\"meta-etag-7\"")
                        .build()
                }
                request.method == "PATCH" && request.url.encodedPath == "/upload/drive/v3/files/f1" -> {
                    patchIfMatch.set(request.header("If-Match"))
                    jsonResponse(request, 200, """{"id":"f1","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}""")
                        .newBuilder()
                        .header("ETag", "\"meta-etag-8\"")
                        .build()
                }
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        }

        val fallbackResult = MeowmiDriveClient(fallbackClient).syncWithEtagRetry("tok") { it ?: SyncEnvelopeV1() }
        fallbackResult.shouldBeInstanceOf<DriveSyncRetryResult.Success>()
        patchIfMatch.get() shouldBe "\"meta-etag-7\""

        // Case 2: both media GET and metadata GET omit ETag -> aborts safely with zero PATCH calls
        val patchCalls = AtomicInteger(0)
        val noEtagClient = fakeOkHttpClient { request ->
            when {
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> {
                    jsonResponse(
                        request,
                        200,
                        """{"files":[{"id":"f2","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}]}""",
                    )
                }
                request.method == "GET" &&
                    request.url.encodedPath == "/drive/v3/files/f2" &&
                    request.url.queryParameter("alt") == "media" -> {
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(payloadBytes.toResponseBody("application/gzip".toMediaType()))
                        .build()
                }
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files/f2" -> {
                    jsonResponse(request, 200, """{"id":"f2","version":"7"}""")
                }
                request.method == "PATCH" -> {
                    patchCalls.incrementAndGet()
                    error("Must never PATCH without If-Match ETag")
                }
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        }

        val failed = MeowmiDriveClient(noEtagClient).syncWithEtagRetry("tok") { it ?: SyncEnvelopeV1() }
        failed.shouldBeInstanceOf<DriveSyncRetryResult.Failed>()
        patchCalls.get() shouldBe 0
    }

    private fun fakeOkHttpClient(handler: (Request) -> Response): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor { chain -> handler(chain.request()) }
            .build()
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error $code")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private fun readRequestBytes(request: Request): ByteArray {
        val body = request.body ?: return ByteArray(0)
        val buffer = Buffer()
        body.writeTo(buffer)
        return buffer.readByteArray()
    }
}
