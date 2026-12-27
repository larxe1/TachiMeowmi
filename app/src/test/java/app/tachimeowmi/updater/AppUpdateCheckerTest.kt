package app.tachimeowmi.updater

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.security.MessageDigest

@Execution(ExecutionMode.CONCURRENT)
class AppUpdateCheckerTest {

    @Test
    fun `compareSemver compares versions and strips suffixes`() {
        AppUpdateChecker.compareSemver("0.1.1", "0.1.0") shouldBe 1
        AppUpdateChecker.compareSemver("v0.2.0", "0.1.9") shouldBe 1
        AppUpdateChecker.compareSemver("0.1.0-123", "0.1.0") shouldBe 0
        AppUpdateChecker.compareSemver("0.1.0", "0.1.1") shouldBe -1
        AppUpdateChecker.compareSemver("1.0", "1.0.0") shouldBe 0
    }

    @Test
    fun `isNewerRelease prioritizes build number then semver`() {
        val base = RemoteReleaseInfo(
            version = "0.1.1",
            build = 2L,
            releaseNotes = "",
            apkAssetName = AppUpdateChecker.ARM64_ASSET_NAME,
            apkDownloadUrl = "https://github.com/larxe1/TachiMeowmi/releases/download/v0.1.1/TachiMeowmi-arm64-v8a.apk",
            apkSizeBytes = null,
            sha256 = null,
        )

        AppUpdateChecker.isNewerRelease(base, currentVersion = "0.1.0", currentBuild = 1L) shouldBe true
        AppUpdateChecker.isNewerRelease(
            base.copy(version = "0.1.2", build = 1L),
            currentVersion = "0.1.0",
            currentBuild = 1L,
        ) shouldBe true
        AppUpdateChecker.isNewerRelease(
            base.copy(version = "0.1.0", build = 1L),
            currentVersion = "0.1.0",
            currentBuild = 1L,
        ) shouldBe false
        AppUpdateChecker.isNewerRelease(
            base.copy(version = "0.2.0", build = 1L),
            currentVersion = "0.1.0",
            currentBuild = 2L,
        ) shouldBe false
        AppUpdateChecker.isNewerRelease(
            base.copy(version = "0.1.1", build = 0L),
            currentVersion = "0.1.0",
            currentBuild = 1L,
        ) shouldBe true
    }

    @Test
    fun `parseVersionJson picks abi asset and normalizes sha256`() {
        val json = """
            {
              "version": "v0.2.0",
              "build": 2,
              "releaseNotes": "Editorial update",
              "apkAssetName": "TachiMeowmi-arm64-v8a.apk",
              "apkSizeBytes": 1000,
              "sha256": "ABCDEF0123456789",
              "apkDownloadUrl": "http://10.0.2.2:18080/next.apk",
              "abiAssets": {
                "arm64-v8a": {
                  "apkAssetName": "TachiMeowmi-arm64-v8a.apk",
                  "apkSizeBytes": 1234,
                  "sha256": "AAAABBBB"
                },
                "universal": {
                  "apkAssetName": "TachiMeowmi-universal.apk",
                  "apkSizeBytes": 5678,
                  "sha256": "CCCCDDDD"
                }
              }
            }
        """.trimIndent()

        val arm64 = AppUpdateChecker.parseVersionJson(
            body = json,
            supportedAbis = arrayOf("arm64-v8a", "armeabi-v7a"),
            allowCleartextDownloadUrl = false,
        )
        arm64.shouldNotBeNull()
        arm64.version shouldBe "0.2.0"
        arm64.build shouldBe 2L
        arm64.apkAssetName shouldBe "TachiMeowmi-arm64-v8a.apk"
        arm64.apkSizeBytes shouldBe 1234L
        arm64.sha256 shouldBe "aaaabbbb"
        arm64.apkDownloadUrl shouldBe
            "https://github.com/larxe1/TachiMeowmi/releases/download/v0.2.0/TachiMeowmi-arm64-v8a.apk"

        val x86 = AppUpdateChecker.parseVersionJson(
            body = json,
            supportedAbis = arrayOf("x86_64"),
            allowCleartextDownloadUrl = false,
        )
        x86.shouldNotBeNull()
        x86.apkAssetName shouldBe "TachiMeowmi-universal.apk"
        x86.apkSizeBytes shouldBe 5678L
        x86.sha256 shouldBe "ccccdddd"
        x86.apkDownloadUrl shouldBe
            "https://github.com/larxe1/TachiMeowmi/releases/download/v0.2.0/TachiMeowmi-universal.apk"
    }

    @Test
    fun `parseVersionJson falls back to top-level apkAssetName and honors debug override URL`() {
        val json = """
            {
              "version": "9.9.9",
              "build": 101,
              "releaseNotes": "Local test",
              "apkAssetName": "next.apk",
              "apkDownloadUrl": "http://10.0.2.2:18080/next.apk",
              "apkSizeBytes": 42,
              "sha256": "DEADBEEF"
            }
        """.trimIndent()

        val release = AppUpdateChecker.parseVersionJson(
            body = json,
            supportedAbis = arrayOf("x86_64"),
            allowCleartextDownloadUrl = true,
        )
        release.shouldNotBeNull()
        release.apkAssetName shouldBe "next.apk"
        release.apkDownloadUrl shouldBe "http://10.0.2.2:18080/next.apk"
        release.sha256 shouldBe "deadbeef"
    }

    @Test
    fun `parseVersionJson rejects HTML and spaces in asset filename`() {
        AppUpdateChecker.parseVersionJson("<html><body>Captive portal</body></html>").shouldBeNull()
        AppUpdateChecker.parseVersionJson("   ").shouldBeNull()

        val badAsset = """
            {
              "version": "0.2.0",
              "build": 2,
              "apkAssetName": "Tachi Meowmi.apk"
            }
        """.trimIndent()
        assertThrows<IllegalArgumentException> {
            AppUpdateChecker.parseVersionJson(badAsset)
        }
    }

    @Test
    fun `parseLatestReleaseApi selects matching ABI APK and ignores spaced names`() {
        val json = """
            {
              "tag_name": "v0.3.0",
              "body": "API fallback release",
              "assets": [
                { "name": "Bad Name.apk", "size": 100 },
                { "name": "TachiMeowmi-universal.apk", "size": 9000 },
                { "name": "TachiMeowmi-arm64-v8a.apk", "size": 5000 }
              ]
            }
        """.trimIndent()

        val arm64 = AppUpdateChecker.parseLatestReleaseApi(json, supportedAbis = arrayOf("arm64-v8a"))
        arm64.shouldNotBeNull()
        arm64.version shouldBe "0.3.0"
        arm64.build shouldBe 0L
        arm64.apkAssetName shouldBe "TachiMeowmi-arm64-v8a.apk"
        arm64.apkSizeBytes shouldBe 5000L
        arm64.sha256.shouldBeNull()

        val fallback = AppUpdateChecker.parseLatestReleaseApi(json, supportedAbis = arrayOf("armeabi-v7a"))
        fallback.shouldNotBeNull()
        fallback.apkAssetName shouldBe "TachiMeowmi-universal.apk"
    }

    @Test
    fun `hasZipMagic accepts PK header and rejects HTML pages`(@TempDir tempDir: Path) {
        val validZip = File(tempDir.toFile(), "valid.apk")
        validZip.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00))
        AppUpdateChecker.hasZipMagic(validZip) shouldBe true

        val htmlPage = File(tempDir.toFile(), "portal.apk")
        htmlPage.writeText("<!DOCTYPE html><html>Login required</html>")
        AppUpdateChecker.hasZipMagic(htmlPage) shouldBe false

        val tooShort = File(tempDir.toFile(), "tiny.apk")
        tooShort.writeBytes(byteArrayOf(0x50, 0x4B))
        AppUpdateChecker.hasZipMagic(tooShort) shouldBe false
    }

    @Test
    fun `sha256 computation and verification handle matching and mismatched hashes`(@TempDir tempDir: Path) {
        val file = File(tempDir.toFile(), "sample.apk")
        file.writeText("tachimeowmi", Charsets.UTF_8)

        val expected = AppUpdateChecker.computeSha256(file)
        expected.length shouldBe 64
        AppUpdateChecker.verifySha256(file, expected) shouldBe true
        AppUpdateChecker.verifySha256(file, expected.uppercase()) shouldBe true
        AppUpdateChecker.verifySha256(file, "0".repeat(64)) shouldBe false
        AppUpdateChecker.verifySha256(file, null) shouldBe true
        AppUpdateChecker.verifySha256(file, "   ") shouldBe true
    }

    @Test
    fun `checkForUpdate returns NoPublishedRelease when GitHub and Drive all return 404`() = runTest {
        val client = stubHttpClient { url ->
            when {
                url.contains("releases/latest/download/version.json") -> 404 to "Not Found"
                url.contains("api.github.com/repos/") -> 404 to """{"message":"Not Found"}"""
                url.contains("drive.usercontent.google.com/download") -> 404 to "Not Found"
                else -> error("Unexpected URL: $url")
            }
        }
        val checker = AppUpdateChecker(httpClient = client, supportedAbisProvider = { arrayOf("arm64-v8a") })

        val result = checker.checkForUpdate(currentVersion = "0.1.0", currentBuild = 1L)

        result.isSuccess shouldBe true
        result.getOrNull() shouldBe UpdateCheckResult.NoPublishedRelease
    }

    @Test
    fun `checkForUpdate checks Google Drive manifest first and attaches GitHub fallback URL`() = runTest {
        val requestedUrls = mutableListOf<String>()
        val driveJson = """
            {
              "version": "1.0.7",
              "build": 12,
              "releaseNotes": "Drive primary release",
              "apkAssetName": "TachiMeowmi-arm64-v8a-release.apk",
              "apkSizeBytes": 123456,
              "sha256": "ABCDEF0123456789",
              "driveApkFileId": "1sdru2mXnHp9Yw9ztJwny8aksjxiOQBgJ"
            }
        """.trimIndent()
        val client = stubHttpClient { url ->
            requestedUrls.add(url)
            when {
                url.contains(AppUpdateChecker.DEFAULT_DRIVE_VERSION_JSON_FILE_ID) -> 200 to driveJson
                else -> error("GitHub must not be queried when Drive succeeds: $url")
            }
        }
        val checker = AppUpdateChecker(httpClient = client, supportedAbisProvider = { arrayOf("arm64-v8a") })

        val newerResult = checker.checkForUpdate(currentVersion = "1.0.6", currentBuild = 11L)
        val update = newerResult.getOrNull().shouldBeInstanceOf<UpdateCheckResult.UpdateAvailable>()
        update.release.version shouldBe "1.0.7"
        update.release.build shouldBe 12L
        update.release.apkAssetName shouldBe "TachiMeowmi-arm64-v8a-release.apk"
        update.release.apkSizeBytes shouldBe 123456L
        update.release.sha256 shouldBe "abcdef0123456789"
        update.release.apkDownloadUrl shouldBe
            AppUpdateChecker.driveDirectDownloadUrl("1sdru2mXnHp9Yw9ztJwny8aksjxiOQBgJ")
        update.release.fallbackDownloadUrl shouldBe
            "https://github.com/larxe1/TachiMeowmi/releases/download/v1.0.7/TachiMeowmi-arm64-v8a-release.apk"
        requestedUrls.size shouldBe 1
        requestedUrls.first().shouldContain("&t=")

        val currentResult = checker.checkForUpdate(currentVersion = "1.0.7", currentBuild = 12L)
        currentResult.getOrNull() shouldBe UpdateCheckResult.UpToDate
    }

    @Test
    fun `checkForUpdate falls back to GitHub version json and attaches Drive fallback URL when Drive fails`() =
        runTest {
            val githubJson = """
                {
                  "version": "0.3.0",
                  "build": 3,
                  "releaseNotes": "GitHub fallback release"
                }
            """.trimIndent()

            val failureCases: List<Pair<Int, String>> = listOf(
                404 to "Not Found",
                403 to "Access denied",
                500 to "Internal Server Error",
                200 to "<html><body>Drive quota warning</body></html>",
                200 to "   ",
                200 to "{malformed json",
            )

            for ((statusCode, driveBody) in failureCases) {
                val requestedUrls = mutableListOf<String>()
                val client = stubHttpClient { url ->
                    requestedUrls.add(url)
                    when {
                        url.contains("drive.usercontent.google.com/download") -> statusCode to driveBody
                        url.contains("releases/latest/download/version.json") -> 200 to githubJson
                        else -> error("Unexpected URL: $url")
                    }
                }
                val checker = AppUpdateChecker(httpClient = client, supportedAbisProvider = { arrayOf("arm64-v8a") })

                val result = checker.checkForUpdate(currentVersion = "0.2.0", currentBuild = 2L)

                val update = result.getOrNull().shouldBeInstanceOf<UpdateCheckResult.UpdateAvailable>()
                update.release.apkDownloadUrl shouldBe
                    "https://github.com/larxe1/TachiMeowmi/releases/download/v0.3.0/TachiMeowmi-arm64-v8a.apk"
                update.release.fallbackDownloadUrl shouldBe
                    AppUpdateChecker.driveDirectDownloadUrl(AppUpdateChecker.DEFAULT_DRIVE_APK_FILE_ID)
                requestedUrls.size shouldBe 2
                requestedUrls[0].shouldContain("drive.usercontent.google.com/download")
                requestedUrls[1].shouldContain("releases/latest/download/version.json")
            }
        }

    @Test
    fun `checkForUpdate falls back to GitHub API when Drive and GitHub version json fail`() = runTest {
        val apiJson = """
            {
              "tag_name": "v0.2.0",
              "body": "Fallback release",
              "assets": [
                { "name": "TachiMeowmi-arm64-v8a.apk", "size": 5000 }
              ]
            }
        """.trimIndent()
        val client = stubHttpClient { url ->
            when {
                url.contains("drive.usercontent.google.com/download") -> 503 to "Service Unavailable"
                url.contains("releases/latest/download/version.json") -> 404 to "Not Found"
                url.contains("api.github.com/repos/") -> 200 to apiJson
                else -> error("Unexpected URL: $url")
            }
        }
        val checker = AppUpdateChecker(httpClient = client, supportedAbisProvider = { arrayOf("arm64-v8a") })

        val result = checker.checkForUpdate(currentVersion = "0.1.0", currentBuild = 1L)

        val update = result.getOrNull().shouldBeInstanceOf<UpdateCheckResult.UpdateAvailable>()
        update.release.version shouldBe "0.2.0"
        update.release.apkAssetName shouldBe AppUpdateChecker.ARM64_ASSET_NAME
        update.release.apkDownloadUrl shouldBe
            "https://github.com/larxe1/TachiMeowmi/releases/download/v0.2.0/TachiMeowmi-arm64-v8a.apk"
        update.release.fallbackDownloadUrl shouldBe
            AppUpdateChecker.driveDirectDownloadUrl(AppUpdateChecker.DEFAULT_DRIVE_APK_FILE_ID)
    }

    @Test
    fun `checkForUpdate falls back to GitHub manifest on Drive IOException`() = runTest {
        val githubJson = """
            {
              "version": "0.2.0",
              "build": 2,
              "releaseNotes": "Network fallback",
              "apkAssetName": "TachiMeowmi-arm64-v8a.apk"
            }
        """.trimIndent()
        val jsonType = "application/json".toMediaType()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val url = request.url.toString()
                if (url.contains("drive.usercontent.google.com/download")) {
                    throw IOException("Google Drive unreachable")
                } else if (url.contains("releases/latest/download/version.json")) {
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(githubJson.toResponseBody(jsonType))
                        .build()
                } else {
                    error("Unexpected URL: $url")
                }
            }
            .build()
        val checker = AppUpdateChecker(httpClient = client, supportedAbisProvider = { arrayOf("arm64-v8a") })

        val result = checker.checkForUpdate(currentVersion = "0.1.0", currentBuild = 1L)
        val update = result.getOrNull().shouldBeInstanceOf<UpdateCheckResult.UpdateAvailable>()
        update.release.version shouldBe "0.2.0"
        update.release.apkDownloadUrl shouldBe
            "https://github.com/larxe1/TachiMeowmi/releases/download/v0.2.0/TachiMeowmi-arm64-v8a.apk"
        update.release.fallbackDownloadUrl shouldBe
            AppUpdateChecker.driveDirectDownloadUrl(AppUpdateChecker.DEFAULT_DRIVE_APK_FILE_ID)
    }

    @Test
    fun `parseVersionJson rejects invalid driveApkFileId and pairs GitHub fallback on Drive mirror`() {
        val badDriveJson = """
            {
              "version": "0.2.0",
              "build": 2,
              "driveApkFileId": "123&evil=1"
            }
        """.trimIndent()
        AppUpdateChecker.parseVersionJson(body = badDriveJson, isDriveMirror = true).shouldBeNull()

        val validDriveJson = """
            {
              "version": "1.0.7",
              "build": 12,
              "apkAssetName": "TachiMeowmi-arm64-v8a-release.apk"
            }
        """.trimIndent()
        val parsed = AppUpdateChecker.parseVersionJson(body = validDriveJson, isDriveMirror = true)
        parsed.shouldNotBeNull()
        parsed.apkDownloadUrl shouldBe
            AppUpdateChecker.driveDirectDownloadUrl(AppUpdateChecker.DEFAULT_DRIVE_APK_FILE_ID)
        parsed.fallbackDownloadUrl shouldBe
            "https://github.com/larxe1/TachiMeowmi/releases/download/v1.0.7/TachiMeowmi-arm64-v8a-release.apk"
    }

    @Test
    fun `downloadAndVerifyApk falls back from Drive primary to GitHub fallback URL`(@TempDir tempDir: Path) = runTest {
        val validApkBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00)
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(validApkBytes)
            .joinToString("") { "%02x".format(it) }
        val drivePrimaryUrl = AppUpdateChecker.driveDirectDownloadUrl(AppUpdateChecker.DEFAULT_DRIVE_APK_FILE_ID)
        val githubFallbackUrl =
            "https://github.com/larxe1/TachiMeowmi/releases/download/v1.0.7/TachiMeowmi-arm64-v8a-release.apk"

        val client = stubBinaryHttpClient { url ->
            when (url) {
                drivePrimaryUrl -> 503 to "text/plain".toMediaType() to "Drive busy".toByteArray()
                githubFallbackUrl -> 200 to "application/vnd.android.package-archive".toMediaType() to validApkBytes
                else -> error("Unexpected URL: $url")
            }
        }
        val checker = AppUpdateChecker(httpClient = client)
        val release = RemoteReleaseInfo(
            version = "1.0.7",
            build = 12L,
            releaseNotes = "",
            apkAssetName = "TachiMeowmi-arm64-v8a-release.apk",
            apkDownloadUrl = drivePrimaryUrl,
            apkSizeBytes = validApkBytes.size.toLong(),
            sha256 = expectedSha,
            fallbackDownloadUrl = githubFallbackUrl,
        )

        val result = checker.downloadAndVerifyApk(release, tempDir.toFile()) { _, _ -> }

        result.isSuccess shouldBe true
        result.getOrNull().shouldNotBeNull().readBytes() shouldBe validApkBytes
    }

    @Test
    fun `downloadAndVerifyApk falls back to Drive URL on primary failure`(@TempDir tempDir: Path) = runTest {
        val validApkBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00)
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(validApkBytes)
            .joinToString("") { "%02x".format(it) }
        val primaryUrl = "https://github.com/larxe1/TachiMeowmi/releases/download/v0.2.0/TachiMeowmi-arm64-v8a.apk"
        val fallbackUrl = AppUpdateChecker.driveDirectDownloadUrl(AppUpdateChecker.DEFAULT_DRIVE_APK_FILE_ID)

        val client = stubBinaryHttpClient { url ->
            when (url) {
                primaryUrl -> 503 to "text/plain".toMediaType() to "Unavailable".toByteArray()
                fallbackUrl -> 200 to "application/vnd.android.package-archive".toMediaType() to validApkBytes
                else -> error("Unexpected URL: $url")
            }
        }
        val checker = AppUpdateChecker(httpClient = client)
        val release = RemoteReleaseInfo(
            version = "0.2.0",
            build = 2L,
            releaseNotes = "",
            apkAssetName = "TachiMeowmi-arm64-v8a-release.apk",
            apkDownloadUrl = primaryUrl,
            apkSizeBytes = validApkBytes.size.toLong(),
            sha256 = expectedSha,
            fallbackDownloadUrl = fallbackUrl,
        )

        val result = checker.downloadAndVerifyApk(release, tempDir.toFile()) { _, _ -> }

        result.isSuccess shouldBe true
        result.getOrNull().shouldNotBeNull().readBytes() shouldBe validApkBytes
    }

    @Test
    fun `downloadAndVerifyApk rejects HTML and bad SHA-256 on Drive fallback`(@TempDir tempDir: Path) = runTest {
        val validApkBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00)
        val primaryUrl = "https://github.com/larxe1/TachiMeowmi/releases/download/v0.2.0/TachiMeowmi-arm64-v8a.apk"
        val fallbackUrl = AppUpdateChecker.driveDirectDownloadUrl(AppUpdateChecker.DEFAULT_DRIVE_APK_FILE_ID)

        val htmlClient = stubBinaryHttpClient { url ->
            when (url) {
                primaryUrl -> 404 to "text/plain".toMediaType() to "Not Found".toByteArray()
                fallbackUrl -> 200 to "text/html".toMediaType() to "<html>Virus scan warning</html>".toByteArray()
                else -> error("Unexpected URL: $url")
            }
        }
        val htmlChecker = AppUpdateChecker(httpClient = htmlClient)
        val htmlRelease = RemoteReleaseInfo(
            version = "0.2.0",
            build = 2L,
            releaseNotes = "",
            apkAssetName = "TachiMeowmi-arm64-v8a-release.apk",
            apkDownloadUrl = primaryUrl,
            apkSizeBytes = null,
            sha256 = null,
            fallbackDownloadUrl = fallbackUrl,
        )
        val htmlResult = htmlChecker.downloadAndVerifyApk(htmlRelease, tempDir.toFile()) { _, _ -> }
        htmlResult.isFailure shouldBe true
        htmlResult.exceptionOrNull()?.message.shouldNotBeNull().shouldContain("not a valid APK archive")

        val badShaClient = stubBinaryHttpClient { url ->
            when (url) {
                primaryUrl -> 500 to "text/plain".toMediaType() to "Error".toByteArray()
                fallbackUrl -> 200 to "application/vnd.android.package-archive".toMediaType() to validApkBytes
                else -> error("Unexpected URL: $url")
            }
        }
        val badShaChecker = AppUpdateChecker(httpClient = badShaClient)
        val badShaRelease = htmlRelease.copy(
            apkSizeBytes = validApkBytes.size.toLong(),
            sha256 = "0".repeat(64),
        )
        val badShaResult = badShaChecker.downloadAndVerifyApk(badShaRelease, tempDir.toFile()) { _, _ -> }
        badShaResult.isFailure shouldBe true
        badShaResult.exceptionOrNull()?.message.shouldNotBeNull().shouldContain("SHA-256")
    }

    @Test
    fun `checkForUpdate returns failure on HTTP 500`() = runTest {
        val client = stubHttpClient { 500 to "Internal Server Error" }
        val checker = AppUpdateChecker(httpClient = client, supportedAbisProvider = { arrayOf("arm64-v8a") })

        val result = checker.checkForUpdate(currentVersion = "0.1.0", currentBuild = 1L)

        result.isFailure shouldBe true
        result.exceptionOrNull()?.message.shouldNotBeNull().shouldContain("500")
    }

    @Test
    fun `checkForUpdate returns failure on HTTP 403 rate limit from API`() = runTest {
        val client = stubHttpClient { url ->
            when {
                url.contains("releases/latest/download/version.json") -> 404 to "Not Found"
                url.contains("api.github.com/repos/") -> 403 to """{"message":"API rate limit exceeded"}"""
                url.contains("drive.usercontent.google.com/download") -> 404 to "Not Found"
                else -> error("Unexpected URL: $url")
            }
        }
        val checker = AppUpdateChecker(httpClient = client, supportedAbisProvider = { arrayOf("arm64-v8a") })

        val result = checker.checkForUpdate(currentVersion = "0.1.0", currentBuild = 1L)

        result.isFailure shouldBe true
        result.exceptionOrNull()?.message.shouldNotBeNull().shouldContain("403")
    }

    @Test
    fun `checkForUpdate returns failure on malformed JSON response`() = runTest {
        val client = stubHttpClient { 200 to "{invalid json" }
        val checker = AppUpdateChecker(httpClient = client, supportedAbisProvider = { arrayOf("arm64-v8a") })

        val result = checker.checkForUpdate(currentVersion = "0.1.0", currentBuild = 1L)

        result.isFailure shouldBe true
        result.exceptionOrNull()?.message.shouldNotBeNull().shouldContain("Invalid release metadata")
    }

    @Test
    fun `checkForUpdate returns failure on IOException`() = runTest {
        val client = OkHttpClient.Builder()
            .addInterceptor { throw IOException("DNS lookup failed") }
            .build()
        val checker = AppUpdateChecker(httpClient = client, supportedAbisProvider = { arrayOf("arm64-v8a") })

        val result = checker.checkForUpdate(currentVersion = "0.1.0", currentBuild = 1L)

        result.isFailure shouldBe true
        result.exceptionOrNull().shouldBeInstanceOf<IOException>()
    }

    @Test
    fun `checkForUpdate honors debug manifest override and fails on override 404`() = runTest {
        val manifestJson = """
            {
              "version": "0.2.0",
              "build": 2,
              "apkAssetName": "next.apk",
              "apkDownloadUrl": "http://10.0.2.2:18080/next.apk"
            }
        """.trimIndent()
        val okClient = stubHttpClient { 200 to manifestJson }
        val okChecker = AppUpdateChecker(
            httpClient = okClient,
            supportedAbisProvider = { arrayOf("x86_64") },
            allowDebugCleartext = true,
        )
        val okResult = okChecker.checkForUpdate(
            currentVersion = "0.1.0",
            currentBuild = 1L,
            versionJsonUrlOverride = "http://10.0.2.2:18080/version.json",
        )
        val update = okResult.getOrNull().shouldBeInstanceOf<UpdateCheckResult.UpdateAvailable>()
        update.release.apkDownloadUrl shouldBe "http://10.0.2.2:18080/next.apk"

        val missingClient = stubHttpClient { 404 to "Not Found" }
        val missingChecker = AppUpdateChecker(
            httpClient = missingClient,
            supportedAbisProvider = { arrayOf("x86_64") },
            allowDebugCleartext = true,
        )
        val missingResult = missingChecker.checkForUpdate(
            currentVersion = "0.1.0",
            currentBuild = 1L,
            versionJsonUrlOverride = "http://10.0.2.2:18080/version.json",
        )
        missingResult.isFailure shouldBe true
        missingResult.exceptionOrNull()?.message.shouldNotBeNull().shouldContain("404")
    }

    private fun stubHttpClient(handler: (String) -> Pair<Int, String>): OkHttpClient {
        val jsonType = "application/json".toMediaType()
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val (code, body) = handler(request.url.toString())
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "Error $code")
                    .body(body.toResponseBody(jsonType))
                    .build()
            }
            .build()
    }

    private fun stubBinaryHttpClient(handler: (String) -> Pair<Pair<Int, MediaType>, ByteArray>): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val (meta, bytes) = handler(request.url.toString())
                val (code, mediaType) = meta
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code in 200..299) "OK" else "Error $code")
                    .body(bytes.toResponseBody(mediaType))
                    .build()
            }
            .build()
    }
}
