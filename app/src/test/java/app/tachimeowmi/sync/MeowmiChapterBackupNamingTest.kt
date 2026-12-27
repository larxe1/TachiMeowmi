package app.tachimeowmi.sync

import app.tachimeowmi.data.DriveChapterBackupRecord
import app.tachimeowmi.data.MeowmiMetaDatabase
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

@Execution(ExecutionMode.CONCURRENT)
class MeowmiChapterBackupNamingTest {

    @Test
    fun `sanitizeDriveName strips control chars replaces forbidden chars collapses whitespace and trims`() {
        MeowmiChapterBackupManager.sanitizeDriveName("One Piece: Grand Line?", 100) shouldBe
            "One Piece_ Grand Line_"
        MeowmiChapterBackupManager.sanitizeDriveName("  ...Foo<>:\"/\\|?*   Bar...  ", 100) shouldBe
            "Foo_________ Bar"
        MeowmiChapterBackupManager.sanitizeDriveName("Hello\u0000\u0007\t\n\rWorld", 100) shouldBe
            "HelloWorld"
        MeowmiChapterBackupManager.sanitizeDriveName("   ...   ", 100) shouldBe "Untitled"
        MeowmiChapterBackupManager.sanitizeDriveName("", 100) shouldBe "Untitled"
        MeowmiChapterBackupManager.sanitizeDriveName("\u0001\u001F", 100) shouldBe "Untitled"
        MeowmiChapterBackupManager.sanitizeDriveName("進撃の巨人", 100) shouldBe "進撃の巨人"
    }

    @Test
    fun `sanitizeDriveName truncates cleanly to maxLen`() {
        val longName = "A".repeat(150)
        MeowmiChapterBackupManager.sanitizeDriveName(longName, 100) shouldBe "A".repeat(100)
        MeowmiChapterBackupManager.sanitizeDriveName(longName, 115) shouldBe "A".repeat(115)

        val trailingDotBoundary = "A".repeat(99) + ".B"
        MeowmiChapterBackupManager.sanitizeDriveName(trailingDotBoundary, 100) shouldBe "A".repeat(99)
    }

    @Test
    fun `formatChapterCbzName formats chapter numbers and titles with cross-platform parity`() {
        MeowmiChapterBackupManager.formatChapterCbzName(1.0, "Chapter 1") shouldBe "Ch. 001.cbz"
        MeowmiChapterBackupManager.formatChapterCbzName(1.5, "Ch. 1.5 - Extra") shouldBe "Ch. 001.5.cbz"
        MeowmiChapterBackupManager.formatChapterCbzName(42.0, "The Duel") shouldBe "Ch. 042 - The Duel.cbz"
        MeowmiChapterBackupManager.formatChapterCbzName(1000.0, "Final Battle") shouldBe
            "Ch. 1000 - Final Battle.cbz"
        MeowmiChapterBackupManager.formatChapterCbzName(0.0, "Prologue") shouldBe "Ch. 000 - Prologue.cbz"
        MeowmiChapterBackupManager.formatChapterCbzName(5.0, "") shouldBe "Ch. 005.cbz"
        MeowmiChapterBackupManager.formatChapterCbzName(5.0, "   ...   ") shouldBe "Ch. 005.cbz"
        MeowmiChapterBackupManager.formatChapterCbzName(5.0, "Childhood") shouldBe "Ch. 005 - Childhood.cbz"
        MeowmiChapterBackupManager.formatChapterCbzName(5.0, "CHAPTER 5: Awakening") shouldBe "Ch. 005.cbz"
        MeowmiChapterBackupManager.formatChapterCbzName(5.0, "ch.5") shouldBe "Ch. 005.cbz"
        MeowmiChapterBackupManager.formatChapterCbzName(1.1f.toDouble(), "Float Test") shouldBe
            "Ch. 001.1 - Float Test.cbz"
        MeowmiChapterBackupManager.formatChapterCbzName(-1.0, "Oneshot: The Beginning?") shouldBe
            "Oneshot_ The Beginning_.cbz"
        MeowmiChapterBackupManager.formatChapterCbzName(-1.0, "...") shouldBe "Untitled.cbz"

        val veryLong = MeowmiChapterBackupManager.formatChapterCbzName(7.0, "X".repeat(200))
        veryLong.endsWith(".cbz") shouldBe true
        (veryLong.length <= 119) shouldBe true
        veryLong.startsWith("Ch. 007 - ") shouldBe true
    }

    @Test
    fun `computeChapterHash matches sha256 first 32 lowercase hex chars`() {
        val hash = MeowmiChapterBackupManager.computeChapterHash(
            sourceId = 12345L,
            mangaUrl = "/manga/one-piece",
            chapterUrl = "/chapter/1",
        )
        hash.length shouldBe 32
        hash shouldBe MeowmiSyncCodec.sha256Hex("12345|/manga/one-piece|/chapter/1").take(32)
        Regex("^[0-9a-f]{32}$").matches(hash) shouldBe true

        val differentChapter = MeowmiChapterBackupManager.computeChapterHash(
            sourceId = 12345L,
            mangaUrl = "/manga/one-piece",
            chapterUrl = "/chapter/2",
        )
        (hash == differentChapter) shouldBe false
    }

    @Test
    fun `computeMangaKeyProp keeps keys up to 90 utf8 bytes and hashes longer ones`() {
        val shortKey = MeowmiChapterBackupManager.computeMangaKeyProp(42L, "/manga/short")
        shortKey shouldBe "42|/manga/short"

        val exact90Url = "a".repeat(87) // "42|" (3 bytes) + 87 = 90 bytes
        val exactKey = MeowmiChapterBackupManager.computeMangaKeyProp(42L, exact90Url)
        exactKey shouldBe "42|$exact90Url"
        exactKey.toByteArray(Charsets.UTF_8).size shouldBe 90

        val over90Url = "a".repeat(88) // 91 bytes
        val hashedKey = MeowmiChapterBackupManager.computeMangaKeyProp(42L, over90Url)
        hashedKey.length shouldBe 32
        hashedKey shouldBe MeowmiSyncCodec.sha256Hex("42|$over90Url").take(32)

        val multibyteUrl = "あ".repeat(31) // 3 + 93 = 96 UTF-8 bytes
        val hashedMultibyte = MeowmiChapterBackupManager.computeMangaKeyProp(42L, multibyteUrl)
        hashedMultibyte.length shouldBe 32
        hashedMultibyte shouldBe MeowmiSyncCodec.sha256Hex("42|$multibyteUrl").take(32)
    }

    @Test
    fun `meta database drive_chapter_backups CRUD and clearAllSyncMetadata work`() {
        val db = MeowmiMetaDatabase.createInMemory()
        db.countDriveChapterBackups() shouldBe 0
        db.getDriveChapterBackup("abc123").shouldBeNull()

        val record = DriveChapterBackupRecord(
            chapterHash = "abc123",
            mangaKey = "1|/m/test",
            chapterUrl = "/c/1",
            driveFileId = "drive-file-1",
            folderId = "drive-folder-1",
            fileName = "Ch. 001.cbz",
            sizeBytes = 4096L,
            uploadedAt = 1_700_000_000_000L,
        )
        db.upsertDriveChapterBackup(record)
        db.countDriveChapterBackups() shouldBe 1
        db.getDriveChapterBackup("abc123") shouldBe record
        db.getAllDriveChapterBackups() shouldBe listOf(record)

        db.deleteDriveChapterBackup("abc123")
        db.countDriveChapterBackups() shouldBe 0
        db.getDriveChapterBackup("abc123").shouldBeNull()

        db.upsertDriveChapterBackup(record)
        db.clearAllSyncMetadata()
        db.countDriveChapterBackups() shouldBe 0
    }

    @Test
    fun `drive client resumable upload download to file and trashDriveFile uses PATCH only`(
        @TempDir tempDir: Path,
    ) = runTest {
        val sourceFile = File(tempDir.toFile(), "chapter.cbz")
        val payload = ByteArray(128 * 1024) { idx -> (idx % 251).toByte() }
        sourceFile.writeBytes(payload)

        val received = ByteArrayOutputStream()
        val uploadCalls = AtomicInteger(0)
        val trashPatchCalls = AtomicInteger(0)
        val expectedMangaKey = "1|/m/test"
        val expectedChapterHash = "abc123def456"

        val okClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when {
                    request.method == "POST" && request.url.encodedPath == "/upload/drive/v3/files" -> {
                        request.url.queryParameter("uploadType") shouldBe "resumable"
                        request.header("X-Upload-Content-Type") shouldBe MeowmiDriveClient.CBZ_MIME_TYPE
                        request.header("X-Upload-Content-Length") shouldBe payload.size.toString()
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Location", "https://www.googleapis.com/upload/drive/v3/session/abc")
                            .body("".toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    request.method == "PUT" && request.url.encodedPath == "/upload/drive/v3/session/abc" -> {
                        uploadCalls.incrementAndGet()
                        val buf = Buffer()
                        request.body?.writeTo(buf)
                        received.write(buf.readByteArray())
                        val responseJson =
                            """{"id":"cbz-id-1","name":"Ch. 001.cbz",""" +
                                """"mimeType":"application/vnd.comicbook+zip","size":"${payload.size}"}"""
                        jsonResponse(
                            request = request,
                            code = 200,
                            body = responseJson,
                        )
                    }
                    request.method == "GET" &&
                        request.url.encodedPath == "/drive/v3/files/cbz-id-1" &&
                        request.url.queryParameter("alt") == "media" -> {
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(payload.toResponseBody(MeowmiDriveClient.CBZ_MIME_TYPE.toMediaType()))
                            .build()
                    }
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files/cbz-id-1" -> {
                        val meta = """
                            {
                              "id": "cbz-id-1",
                              "name": "Ch. 001.cbz",
                              "trashed": false,
                              "capabilities": { "canTrash": true },
                              "appProperties": {
                                "${MeowmiChapterBackupManager.PROP_ROLE}":
                                    "${MeowmiChapterBackupManager.ROLE_CHAPTER_CBZ}",
                                "${MeowmiChapterBackupManager.PROP_MANGA_KEY}": "$expectedMangaKey",
                                "${MeowmiChapterBackupManager.PROP_CHAPTER_HASH}": "$expectedChapterHash"
                              }
                            }
                        """.trimIndent()
                        jsonResponse(request, 200, meta)
                    }
                    request.method == "PATCH" && request.url.encodedPath == "/drive/v3/files/cbz-id-1" -> {
                        trashPatchCalls.incrementAndGet()
                        val buf = Buffer()
                        request.body?.writeTo(buf)
                        buf.readUtf8() shouldBe """{"trashed":true}"""
                        jsonResponse(request, 200, """{"id":"cbz-id-1","trashed":true}""")
                    }
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files/missing-id" -> {
                        jsonResponse(request, 404, """{"error":{"code":404,"message":"File not found"}}""")
                    }
                    else -> error("Unexpected request: ${request.method} ${request.url}")
                }
            }
            .build()

        val client = MeowmiDriveClient(okClient)
        val uploaded = client.uploadCbzResumable(
            accessToken = "tok",
            parentFolderId = "folder-1",
            fileName = "Ch. 001.cbz",
            cbzFile = sourceFile,
            appProperties = mapOf(MeowmiChapterBackupManager.PROP_ROLE to MeowmiChapterBackupManager.ROLE_CHAPTER_CBZ),
        ).getOrThrow()

        uploaded.id shouldBe "cbz-id-1"
        uploaded.name shouldBe "Ch. 001.cbz"
        uploadCalls.get() shouldBe 1
        received.toByteArray().contentEquals(payload) shouldBe true

        val destFile = File(tempDir.toFile(), "downloaded.cbz")
        client.downloadDriveFileToFile("tok", "cbz-id-1", destFile).getOrThrow()
        destFile.readBytes().contentEquals(payload) shouldBe true

        client.trashDriveFile("tok", "cbz-id-1", expectedMangaKey, expectedChapterHash) shouldBe
            DriveTrashResult.Trashed("cbz-id-1")
        trashPatchCalls.get() shouldBe 1
        client.trashDriveFile("tok", "missing-id", expectedMangaKey, expectedChapterHash) shouldBe
            DriveTrashResult.NotFound
    }

    private fun jsonResponse(request: Request, code: Int, body: String): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }
}
