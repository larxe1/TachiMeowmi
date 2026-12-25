package app.tachimeowmi.updater

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.io.File
import java.nio.file.Path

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
}
