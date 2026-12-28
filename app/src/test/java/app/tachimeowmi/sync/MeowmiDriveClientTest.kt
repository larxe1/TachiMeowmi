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
    fun `findAppDataFile requests version and md5Checksum and fetchFileVersionSnapshot parses metadata`() = runTest {
        val client = fakeOkHttpClient { request ->
            when {
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> {
                    request.url.queryParameter("fields") shouldBe
                        "files(id,name,version,md5Checksum,modifiedTime,size)"
                    jsonResponse(
                        request,
                        200,
                        """{"files":[{"id":"f1","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}",""" +
                            """"version":"12","md5Checksum":"0123456789abcdef0123456789abcdef",""" +
                            """"modifiedTime":"2026-12-27T00:00:00Z","size":"420"}]}""",
                    )
                }
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files/f1" -> {
                    request.url.queryParameter("fields") shouldBe "id,version,md5Checksum,modifiedTime"
                    jsonResponse(
                        request,
                        200,
                        """{"id":"f1","version":"12","md5Checksum":"0123456789abcdef0123456789abcdef"}""",
                    )
                }
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        }

        val drive = MeowmiDriveClient(client)
        val ref = drive.findAppDataFile("tok", MeowmiSyncCodec.SYNC_FILE_NAME).getOrThrow()
        ref.shouldNotBeNull()
        ref.id shouldBe "f1"
        ref.version shouldBe "12"
        ref.md5Checksum shouldBe "0123456789abcdef0123456789abcdef"
        ref.size shouldBe 420L

        val snapshot = drive.fetchFileVersionSnapshot("tok", "f1").getOrThrow()
        snapshot.etag.shouldBeNull()
        snapshot.version shouldBe "12"
        snapshot.md5Checksum shouldBe "0123456789abcdef0123456789abcdef"
    }

    @Test
    fun `missing ETag on media download uses metadata ETag when present or Drive v3 version snapshot when absent`() =
        runTest {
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

            // Case 2: real Drive v3 appDataFolder omits ETag on both media & metadata GETs;
            // unchanged version + md5Checksum uploads cleanly without If-Match.
            val patchCalls = AtomicInteger(0)
            val noEtagIfMatch = AtomicReference<String?>("sentinel")
            val uploadedBytes = AtomicReference<ByteArray?>()
            val noEtagClient = fakeOkHttpClient { request ->
                when {
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> {
                        jsonResponse(
                            request,
                            200,
                            """{"files":[{"id":"f2","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}",""" +
                                """"version":"7","md5Checksum":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}""",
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
                        jsonResponse(
                            request,
                            200,
                            """{"id":"f2","version":"7","md5Checksum":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}""",
                        )
                    }
                    request.method == "PATCH" && request.url.encodedPath == "/upload/drive/v3/files/f2" -> {
                        patchCalls.incrementAndGet()
                        noEtagIfMatch.set(request.header("If-Match"))
                        uploadedBytes.set(readRequestBytes(request))
                        jsonResponse(request, 200, """{"id":"f2","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}""")
                    }
                    else -> error("Unexpected request: ${request.method} ${request.url}")
                }
            }

            val driveV3Result = MeowmiDriveClient(noEtagClient).syncWithEtagRetry("tok") { remote ->
                (remote ?: SyncEnvelopeV1()).copy(updatedAt = 900L)
            }
            val success = driveV3Result.shouldBeInstanceOf<DriveSyncRetryResult.Success>()
            success.fileId shouldBe "f2"
            success.etag.shouldBeNull()
            success.attempts shouldBe 1
            patchCalls.get() shouldBe 1
            noEtagIfMatch.get().shouldBeNull()
            MeowmiSyncCodec.decodeEnvelopeGzip(uploadedBytes.get().shouldNotBeNull()).updatedAt shouldBe 900L
        }

    @Test
    fun `syncWithEtagRetry detects Drive v3 version or md5 change without ETag and retries cleanly`() = runTest {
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
        val currentVersion = AtomicReference("2")
        val currentMd5 = AtomicReference("11111111111111111111111111111111")
        val mergeCalls = AtomicInteger(0)
        val patchCalls = AtomicInteger(0)
        val capturedIfMatch = AtomicReference<String?>("sentinel")

        val client = fakeOkHttpClient { request ->
            when {
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> {
                    val body = """{"files":[{"id":"sync-v3","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}",""" +
                        """"version":"${currentVersion.get()}","md5Checksum":"${currentMd5.get()}"}]}"""
                    jsonResponse(request, 200, body)
                }
                request.method == "GET" &&
                    request.url.encodedPath == "/drive/v3/files/sync-v3" &&
                    request.url.queryParameter("alt") == "media" -> {
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(currentRemoteBytes.get().toResponseBody("application/gzip".toMediaType()))
                        .build()
                }
                request.method == "GET" && request.url.encodedPath == "/drive/v3/files/sync-v3" -> {
                    val body = """{"id":"sync-v3","version":"${currentVersion.get()}",""" +
                        """"md5Checksum":"${currentMd5.get()}"}"""
                    jsonResponse(request, 200, body)
                }
                request.method == "PATCH" && request.url.encodedPath == "/upload/drive/v3/files/sync-v3" -> {
                    patchCalls.incrementAndGet()
                    capturedIfMatch.set(request.header("If-Match"))
                    currentRemoteBytes.set(readRequestBytes(request))
                    currentVersion.set("4")
                    currentMd5.set("33333333333333333333333333333333")
                    jsonResponse(request, 200, """{"id":"sync-v3","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}""")
                }
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        }

        val result = MeowmiDriveClient(client).syncWithEtagRetry(
            accessToken = "tok",
            maxAttempts = 3,
        ) { remote ->
            if (mergeCalls.incrementAndGet() == 1) {
                // Simulate concurrent update from another device during local merge before PATCH.
                currentRemoteBytes.set(MeowmiSyncCodec.encodeEnvelopeGzip(remoteStateV2))
                currentVersion.set("3")
                currentMd5.set("22222222222222222222222222222222")
            }
            MeowmiSyncMerger.merge(
                local = localState,
                remote = remote ?: SyncEnvelopeV1(),
                writerDeviceId = "android-1",
                now = 3_000L,
            )
        }

        val success = result.shouldBeInstanceOf<DriveSyncRetryResult.Success>()
        success.fileId shouldBe "sync-v3"
        success.attempts shouldBe 2
        mergeCalls.get() shouldBe 2
        patchCalls.get() shouldBe 1
        capturedIfMatch.get().shouldBeNull()
        success.mergedEnvelope.manga.map { it.url } shouldBe listOf("/m/remote1", "/m/remote2", "/m/local3")
    }

    @Test
    fun `updateAppDataFileIfMatch omits If-Match header when etag is null or blank`() = runTest {
        val seenHeaders = mutableListOf<String?>()
        val client = fakeOkHttpClient { request ->
            request.method shouldBe "PATCH"
            seenHeaders.add(request.header("If-Match"))
            jsonResponse(request, 200, """{"id":"f-no-etag","name":"${MeowmiSyncCodec.SYNC_FILE_NAME}"}""")
        }
        val drive = MeowmiDriveClient(client)
        val bytes = MeowmiSyncCodec.encodeEnvelopeGzip(SyncEnvelopeV1(updatedAt = 100L))

        drive.updateAppDataFileIfMatch("tok", "f-no-etag", MeowmiDriveClient.GZIP_MIME_TYPE, bytes, null)
            .shouldBeInstanceOf<DriveUploadResult.Success>()
        drive.updateAppDataFileIfMatch("tok", "f-no-etag", MeowmiDriveClient.GZIP_MIME_TYPE, bytes, "   ")
            .shouldBeInstanceOf<DriveUploadResult.Success>()

        seenHeaders shouldBe listOf(null, null)
    }

    @Test
    fun `listAppDataFileNames follows every page and keeps only true prefix matches`() = runTest {
        val calls = AtomicInteger(0)
        val client = fakeOkHttpClient { request ->
            request.header("Authorization") shouldBe "Bearer token"
            request.url.encodedPath shouldBe "/drive/v3/files"
            request.url.queryParameter("spaces") shouldBe "appDataFolder"
            request.url.queryParameter("q") shouldBe "name contains 'meowmi_cover_v1_' and trashed=false"
            when (calls.incrementAndGet()) {
                1 -> {
                    request.url.queryParameter("pageToken").shouldBeNull()
                    jsonResponse(
                        request,
                        200,
                        """{"nextPageToken":"p2","files":[{"name":"meowmi_cover_v1_aa.bin"},""" +
                            """{"name":"old_meowmi_cover_v1_zz.bin"}]}""",
                    )
                }
                else -> {
                    request.url.queryParameter("pageToken") shouldBe "p2"
                    jsonResponse(
                        request,
                        200,
                        """{"files":[{"name":"meowmi_cover_v1_bb.bin"},{"name":"meowmi_cover_v1_aa.bin"},{}]}""",
                    )
                }
            }
        }

        val names = MeowmiDriveClient(client).listAppDataFileNames("token", "meowmi_cover_v1_").getOrThrow()

        names shouldBe setOf("meowmi_cover_v1_aa.bin", "meowmi_cover_v1_bb.bin")
        calls.get() shouldBe 2
    }

    @Test
    fun `listAppDataFileNames reports an expired sign-in instead of an empty list`() = runTest {
        val client = fakeOkHttpClient { request ->
            jsonResponse(request, 401, """{"error":{"code":401,"message":"Invalid Credentials"}}""")
        }

        val result = MeowmiDriveClient(client).listAppDataFileNames("expired", "meowmi_cover_v1_")

        result.isFailure shouldBe true
        result.exceptionOrNull().shouldBeInstanceOf<DriveUnauthorizedException>()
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
