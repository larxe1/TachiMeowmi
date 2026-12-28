package app.tachimeowmi.covers

import app.tachimeowmi.covers.MeowmiCoverSync.CoverState
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

@Execution(ExecutionMode.CONCURRENT)
class MeowmiCoverSyncTest {

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0x10, 0x4A, 0x46)
    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D)
    private val gif = "GIF89a".toByteArray(Charsets.US_ASCII) + byteArrayOf(1, 0, 1, 0)
    private val webp = "RIFF".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x24, 0, 0, 0) +
        "WEBPVP8 ".toByteArray(Charsets.US_ASCII)
    private val avif = byteArrayOf(0, 0, 0, 0x1C) + "ftypavif".toByteArray(Charsets.US_ASCII) + ByteArray(8)
    private val heic = byteArrayOf(0, 0, 0, 0x18) + "ftypheic".toByteArray(Charsets.US_ASCII) + ByteArray(8)
    private val mif1Avif = byteArrayOf(0, 0, 0, 0x1C) + "ftypmif1".toByteArray(Charsets.US_ASCII) +
        ByteArray(4) + "mif1avif".toByteArray(Charsets.US_ASCII)
    private val jxlCodestream = byteArrayOf(0xFF.toByte(), 0x0A, 0, 0, 0, 0)
    private val html = "<!DOCTYPE html><html><head><title>Just a moment...</title>".toByteArray(Charsets.US_ASCII)

    // The same two vectors are asserted in tools/windows-sync-bridge/tests/test_sync_bridge.py.
    // If either side changes, phone uploads and PC downloads stop matching.
    @Test
    fun `blob name matches the cross-platform vectors`() {
        MeowmiCoverSync.coverBlobFileName(6750082404202711318L, "/g/123456/") shouldBe
            "meowmi_cover_v1_3e03ff5626a6b66bbb61da4d3b75ad3814d6897071208b6238bce791f3fd87bb.bin"
        MeowmiCoverSync.coverBlobFileName(1L, "/manga/\u65E5\u672C\u8A9E") shouldBe
            "meowmi_cover_v1_076c91d22d43fe510e0d9678ec5b89d55074dcd3dac0789589a1c80204bb735f.bin"
    }

    @Test
    fun `blob name check accepts only the exact shape`() {
        val good = MeowmiCoverSync.coverBlobFileName(5L, "/a")
        MeowmiCoverSync.isCoverBlobFileName(good) shouldBe true
        MeowmiCoverSync.isCoverBlobFileName(good.uppercase()) shouldBe false
        MeowmiCoverSync.isCoverBlobFileName(good.removeSuffix(".bin")) shouldBe false
        MeowmiCoverSync.isCoverBlobFileName("meowmi_cover_v1_abc.bin") shouldBe false
        MeowmiCoverSync.isCoverBlobFileName("meowmi_panel_${"a".repeat(64)}.jpg") shouldBe false
        MeowmiCoverSync.isCoverBlobFileName("tachimeowmi_device_x.json.gz") shouldBe false
    }

    @Test
    fun `image sniffing recognises real formats and rejects web pages`() {
        MeowmiCoverSync.sniffImageExtension(jpeg) shouldBe "jpg"
        MeowmiCoverSync.sniffImageExtension(png) shouldBe "png"
        MeowmiCoverSync.sniffImageExtension(gif) shouldBe "gif"
        MeowmiCoverSync.sniffImageExtension(webp) shouldBe "webp"
        MeowmiCoverSync.sniffImageExtension(avif) shouldBe "avif"
        MeowmiCoverSync.sniffImageExtension(heic) shouldBe "heif"
        MeowmiCoverSync.sniffImageExtension(mif1Avif) shouldBe "avif"
        MeowmiCoverSync.sniffImageExtension(jxlCodestream) shouldBe "jxl"
        MeowmiCoverSync.sniffImageExtension(html) shouldBe null
        MeowmiCoverSync.sniffImageExtension(ByteArray(0)) shouldBe null
        MeowmiCoverSync.sniffImageExtension(byteArrayOf(0xFF.toByte(), 0xD8.toByte())) shouldBe null
        // "RIFF" alone is also used by WAV and AVI.
        MeowmiCoverSync.sniffImageExtension("RIFF....WAVEfmt ".toByteArray(Charsets.US_ASCII)) shouldBe null
    }

    @Test
    fun `a custom cover is never treated as missing`() {
        MeowmiCoverSync.classify(hasCustomCover = true, thumbnailUrl = null, cachedHeader = null) shouldBe
            CoverState.CUSTOM
        MeowmiCoverSync.classify(hasCustomCover = true, thumbnailUrl = "https://x/y.jpg", cachedHeader = html) shouldBe
            CoverState.CUSTOM
    }

    @Test
    fun `a cached image is usable and is left alone`() {
        MeowmiCoverSync.classify(false, "https://x/y.jpg", jpeg) shouldBe CoverState.USABLE
        MeowmiCoverSync.classify(false, "HTTP://x/y.webp", webp) shouldBe CoverState.USABLE
    }

    @Test
    fun `no file, an empty file or a saved web page counts as missing`() {
        MeowmiCoverSync.classify(false, "https://x/y.jpg", null) shouldBe CoverState.MISSING
        MeowmiCoverSync.classify(false, "https://x/y.jpg", ByteArray(0)) shouldBe CoverState.MISSING
        MeowmiCoverSync.classify(false, "https://x/y.jpg", html) shouldBe CoverState.MISSING
        MeowmiCoverSync.classify(false, null, null) shouldBe CoverState.MISSING
        MeowmiCoverSync.classify(false, "  ", null) shouldBe CoverState.MISSING
    }

    @Test
    fun `covers stored on the device itself are not repair targets`() {
        val onDevice = listOf(
            "file:///storage/emulated/0/cover.jpg",
            "/storage/emulated/0/cover.jpg",
            "content://media/external/1",
        )
        onDevice.forEach { address ->
            MeowmiCoverSync.classify(false, address, null, coverIsOnThisDevice = true) shouldBe CoverState.NOT_REMOTE
        }
    }

    // Regression: the desktop engine's own cover path reached the phone through sync and blanked every
    // cover, and repair skipped those titles because the address did not look like a web address.
    @Test
    fun `a cover address that only works on another device counts as missing`() {
        MeowmiCoverSync.classify(false, "/api/v1/manga/44/thumbnail", null) shouldBe CoverState.MISSING
        MeowmiCoverSync.classify(false, "/api/v1/manga/44/thumbnail", jpeg) shouldBe CoverState.MISSING
        MeowmiCoverSync.classify(false, "/storage/emulated/0/gone.jpg", null, coverIsOnThisDevice = false) shouldBe
            CoverState.MISSING
        MeowmiCoverSync.classify(true, "/api/v1/manga/44/thumbnail", null) shouldBe CoverState.CUSTOM
    }

    @Test
    fun `only web addresses are sent to or accepted from other devices`() {
        val webAddress = "https://cdn.example/covers/44.jpg"
        MeowmiCoverSync.portableCoverUrl(webAddress) shouldBe webAddress
        MeowmiCoverSync.portableCoverUrl("HTTP://cdn.example/a.png") shouldBe "HTTP://cdn.example/a.png"
        MeowmiCoverSync.portableCoverUrl("/api/v1/manga/44/thumbnail") shouldBe null
        MeowmiCoverSync.portableCoverUrl("file:///storage/emulated/0/cover.jpg") shouldBe null
        MeowmiCoverSync.portableCoverUrl("/storage/emulated/0/cover.jpg") shouldBe null
        MeowmiCoverSync.portableCoverUrl("content://media/external/1") shouldBe null
        MeowmiCoverSync.portableCoverUrl("   ") shouldBe null
        MeowmiCoverSync.portableCoverUrl("") shouldBe null
        MeowmiCoverSync.portableCoverUrl(null) shouldBe null
    }

    @Test
    fun `automatic repair waits a day before retrying a title, manual repair never waits`() {
        val now = 1_800_000_000_000L
        val hour = 60L * 60L * 1000L
        MeowmiCoverSync.shouldAttempt(manual = false, lastAttemptAt = 0L, now = now) shouldBe true
        MeowmiCoverSync.shouldAttempt(manual = false, lastAttemptAt = now - hour, now = now) shouldBe false
        MeowmiCoverSync.shouldAttempt(manual = false, lastAttemptAt = now - 24 * hour, now = now) shouldBe true
        MeowmiCoverSync.shouldAttempt(manual = true, lastAttemptAt = now - hour, now = now) shouldBe true
        // A clock that moved backwards must not block repairs forever.
        MeowmiCoverSync.shouldAttempt(manual = false, lastAttemptAt = now + 48 * hour, now = now) shouldBe true
    }

    @Test
    fun `upload plan skips covers already on Drive, oversized covers and duplicates`() {
        val a = MeowmiCoverSync.UploadCandidate("meowmi_cover_v1_a.bin", sizeBytes = 100_000L)
        val b = MeowmiCoverSync.UploadCandidate("meowmi_cover_v1_b.bin", sizeBytes = 200_000L)
        val tooBig = MeowmiCoverSync.UploadCandidate(
            "meowmi_cover_v1_c.bin",
            sizeBytes = MeowmiCoverSync.MAX_COVER_BLOB_BYTES + 1L,
        )
        val empty = MeowmiCoverSync.UploadCandidate("meowmi_cover_v1_d.bin", sizeBytes = 0L)
        val plan = MeowmiCoverSync.planUploads(
            candidates = listOf(a, b, a, tooBig, empty),
            alreadyOnDrive = setOf("meowmi_cover_v1_b.bin"),
            maxUploads = 10,
        )
        plan shouldBe listOf(a)
    }

    @Test
    fun `upload plan respects the per-run limit`() {
        val many = (1..50).map { MeowmiCoverSync.UploadCandidate("meowmi_cover_v1_$it.bin", sizeBytes = 10L) }
        MeowmiCoverSync.planUploads(many, alreadyOnDrive = emptySet(), maxUploads = 7) shouldBe many.take(7)
    }
}
