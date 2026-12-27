package app.tachimeowmi.sync

import app.tachimeowmi.data.DriveChapterBackupRecord
import app.tachimeowmi.data.DriveTrashIntentItemRecord
import app.tachimeowmi.data.DriveTrashIntentRecord
import app.tachimeowmi.data.MeowmiMetaDatabase
import app.tachimeowmi.data.ShelfCategoryMeta
import app.tachimeowmi.data.ShelfKind
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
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
import tachiyomi.domain.category.model.Category
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Execution(ExecutionMode.CONCURRENT)
class MeowmiPhase1SafetyTest {

    // -------------------------------------------------------------------------
    // 1A: Cloud Delete Policy Migration, Worker Retirement & Explicit Trash
    // -------------------------------------------------------------------------

    @Test
    fun `1A legacy deleteDriveBackupOnLocalDelete true migrates to false at policy version 2`() {
        val prefsStore = InMemorySyncKeyValueStore()
        val fpStore = InMemorySyncKeyValueStore()
        prefsStore.putBoolean(MeowmiSyncPreferencesCore.KEY_DELETE_DRIVE_BACKUP_ON_LOCAL_DELETE, true)

        val core = MeowmiSyncPreferencesCore(prefsStore, fpStore)
        core.cloudDeletePolicyVersion shouldBe MeowmiSyncPreferences.CURRENT_CLOUD_DELETE_POLICY_VERSION
        core.deleteDriveBackupOnLocalDelete shouldBe false
        prefsStore.getInt(MeowmiSyncPreferencesCore.KEY_CLOUD_DELETE_POLICY_VERSION, 0) shouldBe 2
        prefsStore.getBoolean(MeowmiSyncPreferencesCore.KEY_DELETE_DRIVE_BACKUP_ON_LOCAL_DELETE, true) shouldBe false
    }

    @Test
    fun `1A fresh preferences default deleteDriveBackupOnLocalDelete to false and policy version 2`() {
        val core = MeowmiSyncPreferencesCore(InMemorySyncKeyValueStore(), InMemorySyncKeyValueStore())
        core.cloudDeletePolicyVersion shouldBe 2
        core.deleteDriveBackupOnLocalDelete shouldBe false
    }

    @Test
    fun `1A ACTION_DELETE_CHAPTERS is retired and trash intent WorkManager Data carries only intentId`() {
        MeowmiChapterBackupWorker.isRetiredAction(MeowmiChapterBackupWorker.ACTION_DELETE_CHAPTERS) shouldBe true
        MeowmiChapterBackupWorker.isRetiredAction(MeowmiChapterBackupWorker.ACTION_TRASH_EXPLICIT_CHAPTERS) shouldBe
            false
        MeowmiChapterBackupWorker.isRetiredAction(MeowmiChapterBackupWorker.ACTION_UPLOAD_CHAPTER) shouldBe false
        MeowmiChapterBackupWorker.isRetiredAction(null) shouldBe false

        val data = MeowmiChapterBackupWorker.buildTrashIntentData("intent-uuid-123")
        data.getString(MeowmiChapterBackupWorker.KEY_ACTION) shouldBe
            MeowmiChapterBackupWorker.ACTION_TRASH_EXPLICIT_CHAPTERS
        data.getString(MeowmiChapterBackupWorker.KEY_INTENT_ID) shouldBe "intent-uuid-123"
        data.keyValueMap.size shouldBe 2
    }

    @Test
    fun `1A explicit trash uses PATCH trashed true only and never sends HTTP DELETE`() = runTest {
        val db = MeowmiMetaDatabase.createInMemory()
        val hash = "a1b2c3d4e5f6"
        val mangaKey = "10|/m/safe"
        val fileId = "drive-cbz-1"
        val intentId = "intent-1"

        db.upsertDriveChapterBackup(
            DriveChapterBackupRecord(
                chapterHash = hash,
                mangaKey = mangaKey,
                chapterUrl = "/c/1",
                driveFileId = fileId,
                folderId = "folder-1",
                fileName = "Ch. 001.cbz",
                sizeBytes = 1024L,
                uploadedAt = 1_000L,
            ),
        )
        db.createDriveTrashIntent(
            intent = DriveTrashIntentRecord(
                intentId = intentId,
                accountEmail = "reader@example.com",
                status = MeowmiMetaDatabase.TRASH_INTENT_STATUS_PENDING,
                createdAt = 2_000L,
            ),
            items = listOf(
                DriveTrashIntentItemRecord(
                    intentId = intentId,
                    driveFileId = fileId,
                    chapterHash = hash,
                    mangaKey = mangaKey,
                    status = MeowmiMetaDatabase.TRASH_ITEM_STATUS_PENDING,
                ),
            ),
        )

        val seenMethods = mutableListOf<String>()
        val patchBody = AtomicReference<String?>()
        val driveClient = MeowmiDriveClient(
            fakeOkHttpClient { request ->
                seenMethods.add(request.method)
                request.method shouldNotBe "DELETE"
                when {
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files/$fileId" -> {
                        request.url.queryParameter("fields") shouldBe
                            "id,name,trashed,capabilities(canTrash),appProperties"
                        jsonResponse(
                            request,
                            200,
                            """
                            {
                              "id": "$fileId",
                              "name": "Ch. 001.cbz",
                              "trashed": false,
                              "capabilities": { "canTrash": true },
                              "appProperties": {
                                "tachimeowmiRole": "chapter_cbz",
                                "tachimeowmiMangaKey": "$mangaKey",
                                "tachimeowmiChapterHash": "$hash"
                              }
                            }
                            """.trimIndent(),
                        )
                    }
                    request.method == "PATCH" && request.url.encodedPath == "/drive/v3/files/$fileId" -> {
                        patchBody.set(readRequestUtf8(request))
                        jsonResponse(request, 200, """{"id":"$fileId","trashed":true}""")
                    }
                    else -> error("Unexpected request: ${request.method} ${request.url}")
                }
            },
        )

        val result = MeowmiChapterBackupManager.executeExplicitTrashIntent(
            intentId = intentId,
            activeAccountEmail = "READER@EXAMPLE.COM",
            hasDriveFileAccess = true,
            metaDatabase = db,
            driveClient = driveClient,
            acquireToken = { Result.success("tok") },
            now = 5_000L,
        )

        result.getOrThrow() shouldBe 1
        seenMethods shouldContainExactly listOf("GET", "PATCH")
        patchBody.get() shouldBe """{"trashed":true}"""
        db.getDriveChapterBackup(hash).shouldBeNull()
        db.getDriveTrashIntent(intentId)?.apply {
            status shouldBe MeowmiMetaDatabase.TRASH_INTENT_STATUS_COMPLETED
            completedAt shouldBe 5_000L
        }
        db.getDriveTrashIntentItems(intentId).single().status shouldBe MeowmiMetaDatabase.TRASH_ITEM_STATUS_TRASHED

        // Replay protection: a restored copy with a new driveFileId must NEVER be trashed or cleared.
        val restoredRecord = DriveChapterBackupRecord(
            chapterHash = hash,
            mangaKey = mangaKey,
            chapterUrl = "/c/1",
            driveFileId = "drive-cbz-restored-2",
            folderId = "folder-1",
            fileName = "Ch. 001.cbz",
            sizeBytes = 1024L,
            uploadedAt = 6_000L,
        )
        db.upsertDriveChapterBackup(restoredRecord)
        val replayResult = MeowmiChapterBackupManager.executeExplicitTrashIntent(
            intentId = intentId,
            activeAccountEmail = "reader@example.com",
            hasDriveFileAccess = true,
            metaDatabase = db,
            driveClient = driveClient,
            acquireToken = { Result.success("tok") },
            now = 7_000L,
        )
        replayResult.getOrThrow() shouldBe 0
        seenMethods shouldHaveSize 2
        db.getDriveChapterBackup(hash) shouldBe restoredRecord
    }

    @Test
    fun `1A explicit trash denies account mismatch missing scope canTrash false role and hash mismatch`() = runTest {
        val hash = "hash-abc"
        val mangaKey = "10|/m/one"
        val fileId = "file-deny"
        val intentId = "intent-guard"

        fun seedDb(): MeowmiMetaDatabase {
            val db = MeowmiMetaDatabase.createInMemory()
            db.upsertDriveChapterBackup(
                DriveChapterBackupRecord(
                    chapterHash = hash,
                    mangaKey = mangaKey,
                    chapterUrl = "/c/1",
                    driveFileId = fileId,
                    folderId = "f1",
                    fileName = "Ch. 001.cbz",
                    sizeBytes = 100L,
                    uploadedAt = 100L,
                ),
            )
            db.createDriveTrashIntent(
                intent = DriveTrashIntentRecord(
                    intentId = intentId,
                    accountEmail = "owner@example.com",
                    status = MeowmiMetaDatabase.TRASH_INTENT_STATUS_PENDING,
                    createdAt = 200L,
                ),
                items = listOf(
                    DriveTrashIntentItemRecord(
                        intentId = intentId,
                        driveFileId = fileId,
                        chapterHash = hash,
                        mangaKey = mangaKey,
                        status = MeowmiMetaDatabase.TRASH_ITEM_STATUS_PENDING,
                    ),
                ),
            )
            return db
        }

        // 1. Account mismatch -> zero HTTP calls, local backup preserved
        val httpCalls = AtomicInteger(0)
        val countingClient = MeowmiDriveClient(
            fakeOkHttpClient { request ->
                httpCalls.incrementAndGet()
                error("Should not issue HTTP request: ${request.method} ${request.url}")
            },
        )
        val dbAcct = seedDb()
        val acctRes = MeowmiChapterBackupManager.executeExplicitTrashIntent(
            intentId = intentId,
            activeAccountEmail = "other@example.com",
            hasDriveFileAccess = true,
            metaDatabase = dbAcct,
            driveClient = countingClient,
            acquireToken = { Result.success("tok") },
        )
        acctRes.isFailure shouldBe true
        httpCalls.get() shouldBe 0
        dbAcct.getDriveChapterBackup(hash).shouldNotBeNull()

        // 2. Missing drive.file access -> zero HTTP calls, local backup preserved
        val dbScope = seedDb()
        val scopeRes = MeowmiChapterBackupManager.executeExplicitTrashIntent(
            intentId = intentId,
            activeAccountEmail = "owner@example.com",
            hasDriveFileAccess = false,
            metaDatabase = dbScope,
            driveClient = countingClient,
            acquireToken = { Result.success("tok") },
        )
        scopeRes.isFailure shouldBe true
        scopeRes.exceptionOrNull().shouldBeInstanceOf<DriveUnauthorizedException>()
        httpCalls.get() shouldBe 0
        dbScope.getDriveChapterBackup(hash).shouldNotBeNull()

        // 3. Metadata denials: canTrash=false, wrong role, wrong mangaKey, wrong chapterHash
        val denialCases = listOf(
            "canTrash=false" to """
                {
                  "id": "$fileId",
                  "trashed": false,
                  "capabilities": { "canTrash": false },
                  "appProperties": {
                    "tachimeowmiRole": "chapter_cbz",
                    "tachimeowmiMangaKey": "$mangaKey",
                    "tachimeowmiChapterHash": "$hash"
                  }
                }
            """.trimIndent(),
            "role mismatch" to """
                {
                  "id": "$fileId",
                  "trashed": false,
                  "capabilities": { "canTrash": true },
                  "appProperties": {
                    "tachimeowmiRole": "manga_folder",
                    "tachimeowmiMangaKey": "$mangaKey",
                    "tachimeowmiChapterHash": "$hash"
                  }
                }
            """.trimIndent(),
            "mangaKey mismatch" to """
                {
                  "id": "$fileId",
                  "trashed": false,
                  "capabilities": { "canTrash": true },
                  "appProperties": {
                    "tachimeowmiRole": "chapter_cbz",
                    "tachimeowmiMangaKey": "99|/m/other",
                    "tachimeowmiChapterHash": "$hash"
                  }
                }
            """.trimIndent(),
            "chapterHash mismatch" to """
                {
                  "id": "$fileId",
                  "trashed": false,
                  "capabilities": { "canTrash": true },
                  "appProperties": {
                    "tachimeowmiRole": "chapter_cbz",
                    "tachimeowmiMangaKey": "$mangaKey",
                    "tachimeowmiChapterHash": "wrong-hash"
                  }
                }
            """.trimIndent(),
        )

        for ((label, metaJson) in denialCases) {
            val db = seedDb()
            val patchCount = AtomicInteger(0)
            val client = MeowmiDriveClient(
                fakeOkHttpClient { request ->
                    if (request.method != "GET") {
                        patchCount.incrementAndGet()
                        error("[$label] must never issue ${request.method}")
                    }
                    jsonResponse(request, 200, metaJson)
                },
            )
            val res = MeowmiChapterBackupManager.executeExplicitTrashIntent(
                intentId = intentId,
                activeAccountEmail = "owner@example.com",
                hasDriveFileAccess = true,
                metaDatabase = db,
                driveClient = client,
                acquireToken = { Result.success("tok") },
                now = 999L,
            )
            res.getOrThrow() shouldBe 0
            patchCount.get() shouldBe 0
            db.getDriveChapterBackup(hash).shouldNotBeNull()
            db.getDriveTrashIntent(intentId)?.status shouldBe MeowmiMetaDatabase.TRASH_INTENT_STATUS_DENIED
            db.getDriveTrashIntentItems(intentId).single().status shouldBe MeowmiMetaDatabase.TRASH_ITEM_STATUS_DENIED
        }
    }

    @Test
    fun `1A already trashed file skips PATCH and clears matching local backup record only`() = runTest {
        val db = MeowmiMetaDatabase.createInMemory()
        val hash = "h-already"
        val mangaKey = "5|/m/done"
        val fileId = "f-already"
        val intentId = "i-already"
        db.upsertDriveChapterBackup(
            DriveChapterBackupRecord(hash, mangaKey, "/c/1", fileId, "dir", "Ch. 001.cbz", 10L, 100L),
        )
        db.createDriveTrashIntent(
            DriveTrashIntentRecord(intentId, "a@b.com", MeowmiMetaDatabase.TRASH_INTENT_STATUS_PENDING, 100L),
            listOf(
                DriveTrashIntentItemRecord(
                    intentId,
                    fileId,
                    hash,
                    mangaKey,
                    MeowmiMetaDatabase.TRASH_ITEM_STATUS_PENDING,
                ),
            ),
        )

        val methods = mutableListOf<String>()
        val client = MeowmiDriveClient(
            fakeOkHttpClient { request ->
                methods.add(request.method)
                jsonResponse(
                    request,
                    200,
                    """
                    {
                      "id": "$fileId",
                      "trashed": true,
                      "capabilities": { "canTrash": false },
                      "appProperties": {
                        "tachimeowmiRole": "chapter_cbz",
                        "tachimeowmiMangaKey": "$mangaKey",
                        "tachimeowmiChapterHash": "$hash"
                      }
                    }
                    """.trimIndent(),
                )
            },
        )
        val res = MeowmiChapterBackupManager.executeExplicitTrashIntent(
            intentId = intentId,
            activeAccountEmail = "a@b.com",
            hasDriveFileAccess = true,
            metaDatabase = db,
            driveClient = client,
            acquireToken = { Result.success("tok") },
            now = 500L,
        )
        res.getOrThrow() shouldBe 1
        methods shouldContainExactly listOf("GET")
        db.getDriveChapterBackup(hash).shouldBeNull()
        db.getDriveTrashIntent(intentId)?.status shouldBe MeowmiMetaDatabase.TRASH_INTENT_STATUS_COMPLETED
    }

    // -------------------------------------------------------------------------
    // 1C: Vault Option B Boundary when syncShelves == false
    // -------------------------------------------------------------------------

    @Test
    fun `1C syncShelves false still protects hidden Vault category metadata when syncLibrary is true`() {
        val publicCat = Category(id = 1L, name = "Reading", order = 0L, flags = 0L)
        val vaultCat = Category(id = 2L, name = "Private Vault", order = 1L, flags = 8L)
        val shelfMeta = mapOf(
            1L to ShelfCategoryMeta(categoryId = 1L, shelfKind = ShelfKind.READING, isHiddenVault = false),
            2L to ShelfCategoryMeta(categoryId = 2L, shelfKind = ShelfKind.COLLECTION, isHiddenVault = true),
        )

        val protected = MeowmiCloudSyncManager.collectVaultProtectedCategories(
            localCategories = listOf(publicCat, vaultCat),
            shelfMetaById = shelfMeta,
            prevCatSnapshots = emptyMap(),
            categoryMetaHashes = emptyMap(),
            now = 10_000L,
        )
        protected shouldHaveSize 1
        protected.single().apply {
            name shouldBe "Private Vault"
            isHiddenVault shouldBe true
            shelfKind shouldBe "COLLECTION"
            flags shouldBe 8L
            updatedAt shouldBe 10_000L
        }

        val remote = SyncEnvelopeV1(
            categories = listOf(
                SyncCategoryV1(name = "Remote Public", order = 0L, isHiddenVault = false, updatedAt = 5_000L),
            ),
        )
        val merged = MeowmiSyncMerger.reduceEnvelopes(
            listOf(
                remote,
                SyncEnvelopeV1(categories = protected, updatedAt = 10_000L),
            ),
        )

        // syncLibrary=true, syncShelves=false MUST retain the Vault category in the uploaded envelope.
        val scoped = MeowmiCloudSyncManager.applyScopePreservation(
            merged = merged,
            remote = remote,
            syncLibrary = true,
            syncShelves = false,
            syncWorks = false,
            syncBookmarks = false,
        )
        scoped.categories.map { it.name } shouldContainExactly listOf("Private Vault", "Remote Public")
        scoped.categories.first { it.name == "Private Vault" }.isHiddenVault shouldBe true

        // syncLibrary=false, syncShelves=false leaves remote categories untouched.
        val neitherScoped = MeowmiCloudSyncManager.applyScopePreservation(
            merged = merged,
            remote = remote,
            syncLibrary = false,
            syncShelves = false,
            syncWorks = false,
            syncBookmarks = false,
        )
        neitherScoped.categories.map { it.name } shouldContainExactly listOf("Remote Public")
    }

    // -------------------------------------------------------------------------
    // 1D: Per-Device Files, Commutative N-Way Convergence & Guards
    // -------------------------------------------------------------------------

    @Test
    fun `1D deviceId rotates on fingerprint change and fileIds are isolated per normalized account`() {
        val prefs = InMemorySyncKeyValueStore()
        val fps = InMemorySyncKeyValueStore()
        val activeFp = AtomicReference("fp-phone-a")
        val core = MeowmiSyncPreferencesCore(prefs, fps, deviceFingerprintProvider = { activeFp.get() })

        val firstId = core.deviceId
        UUID.fromString(firstId).toString() shouldBe firstId
        core.deviceId shouldBe firstId

        // Simulate restore onto a different device (ANDROID_ID hash changed).
        activeFp.set("fp-phone-b")
        val rotatedId = core.deviceId
        rotatedId shouldNotBe firstId
        UUID.fromString(rotatedId).toString() shouldBe rotatedId

        // Account-scoped file ID map keeps Alice and Bob isolated.
        core.setDeviceSyncFileId("Alice@Example.com", "alice-file-1", rotatedId)
        core.setDeviceSyncFileId("bob@example.com", "bob-file-2", rotatedId)
        core.getDeviceSyncFileId("alice@example.com", rotatedId) shouldBe "alice-file-1"
        core.getDeviceSyncFileId("BOB@EXAMPLE.COM", rotatedId) shouldBe "bob-file-2"
        core.getDeviceSyncFileId("carol@example.com", rotatedId).shouldBeNull()

        // Legacy fingerprints are also account-scoped and distinguish null (uninitialized) vs emptyMap().
        core.getLegacySyncFileFingerprints("alice@example.com").shouldBeNull()
        core.setLegacySyncFileFingerprints("alice@example.com", emptyMap())
        core.getLegacySyncFileFingerprints("alice@example.com") shouldBe emptyMap()
        core.getLegacySyncFileFingerprints("bob@example.com").shouldBeNull()

        core.setLegacySyncFileFingerprints("Alice@Example.com", mapOf("leg-1" to "md5a|t1"))
        core.setLegacySyncFileFingerprints("bob@example.com", mapOf("leg-2" to "md5b|t2"))
        core.getLegacySyncFileFingerprints("alice@example.com") shouldBe mapOf("leg-1" to "md5a|t1")
        core.getLegacySyncFileFingerprints("bob@example.com") shouldBe mapOf("leg-2" to "md5b|t2")
    }

    @Test
    fun `1D reduceEnvelopes is commutative associative and idempotent across vault tie-breakers`() {
        val envX = SyncEnvelopeV1(
            updatedAt = 100L,
            lastWriterDeviceId = "dev-x",
            categories = listOf(
                SyncCategoryV1(
                    name = "Shared",
                    order = 6L,
                    flags = 4L,
                    shelfKind = "READING",
                    isHiddenVault = true,
                    updatedAt = 100L,
                ),
            ),
        )
        val envYPublicOlder = SyncEnvelopeV1(
            updatedAt = 99L,
            lastWriterDeviceId = "dev-y",
            categories = listOf(
                SyncCategoryV1(
                    name = "Shared",
                    order = 2L,
                    flags = 12L,
                    shelfKind = "COLLECTION",
                    isHiddenVault = false,
                    updatedAt = 99L,
                ),
            ),
        )

        // X hidden @100 vs Y public @99 -> identical in both orders!
        val xy = MeowmiSyncMerger.reduceEnvelopes(listOf(envX, envYPublicOlder))
        val yx = MeowmiSyncMerger.reduceEnvelopes(listOf(envYPublicOlder, envX))
        xy shouldBe yx
        xy.categories.single().apply {
            isHiddenVault shouldBe true
            order shouldBe 6L
            flags shouldBe 4L
            shelfKind shouldBe "READING"
            updatedAt shouldBe 100L
        }

        // Null NEVER clears true even when null carries a strictly newer updatedAt!
        val envNullNewer = SyncEnvelopeV1(
            updatedAt = 200L,
            categories = listOf(
                SyncCategoryV1(name = "Shared", order = 1L, isHiddenVault = null, updatedAt = 200L),
            ),
        )
        MeowmiSyncMerger.reduceEnvelopes(listOf(envX, envNullNewer)).categories.single().isHiddenVault shouldBe true
        MeowmiSyncMerger.reduceEnvelopes(listOf(envNullNewer, envX)).categories.single().isHiddenVault shouldBe true

        // Explicit false with strictly newer updatedAt DOES clear true.
        val envFalseNewer = SyncEnvelopeV1(
            updatedAt = 200L,
            categories = listOf(
                SyncCategoryV1(name = "Shared", order = 1L, isHiddenVault = false, updatedAt = 200L),
            ),
        )
        MeowmiSyncMerger.reduceEnvelopes(listOf(envX, envFalseNewer)).categories.single().isHiddenVault shouldBe false

        // Equal timestamp: order 6 vs 2 -> min (2), flags 4 vs 12 -> max (12),
        // isHiddenVault true vs false -> true (privacy wins), shelfKind min non-null ("COLLECTION").
        val envYTie = envYPublicOlder.copy(
            updatedAt = 100L,
            categories = listOf(envYPublicOlder.categories.single().copy(updatedAt = 100L)),
        )
        val tieXY = MeowmiSyncMerger.reduceEnvelopes(listOf(envX, envYTie))
        val tieYX = MeowmiSyncMerger.reduceEnvelopes(listOf(envYTie, envX))
        tieXY shouldBe tieYX
        tieXY.categories.single().apply {
            order shouldBe 2L
            flags shouldBe 12L
            isHiddenVault shouldBe true
            shelfKind shouldBe "COLLECTION"
        }

        // Idempotence
        MeowmiSyncMerger.reduceEnvelopes(listOf(tieXY, tieXY)) shouldBe tieXY

        // 3-way associativity: (100,true), (200,null,blank shelf), (150,false,"COMPLETED")
        // MUST yield isHiddenVault=false and shelfKind="COMPLETED" in ALL 6 permutations!
        val eTrue100 = SyncEnvelopeV1(
            updatedAt = 100L,
            categories = listOf(
                SyncCategoryV1(name = "V", shelfKind = "READING", isHiddenVault = true, updatedAt = 100L),
            ),
        )
        val eNull200 = SyncEnvelopeV1(
            updatedAt = 200L,
            categories = listOf(
                SyncCategoryV1(name = "V", shelfKind = "   ", isHiddenVault = null, updatedAt = 200L),
            ),
        )
        val eFalse150 = SyncEnvelopeV1(
            updatedAt = 150L,
            categories = listOf(
                SyncCategoryV1(name = "V", shelfKind = "COMPLETED", isHiddenVault = false, updatedAt = 150L),
            ),
        )
        val threeWayPerms = listOf(
            listOf(eTrue100, eNull200, eFalse150),
            listOf(eTrue100, eFalse150, eNull200),
            listOf(eNull200, eTrue100, eFalse150),
            listOf(eNull200, eFalse150, eTrue100),
            listOf(eFalse150, eTrue100, eNull200),
            listOf(eFalse150, eNull200, eTrue100),
        )
        val firstThreeWay = MeowmiSyncMerger.reduceEnvelopes(threeWayPerms.first())
        for (perm in threeWayPerms) {
            val res = MeowmiSyncMerger.reduceEnvelopes(perm)
            res shouldBe firstThreeWay
            res.categories.single().isHiddenVault shouldBe false
            res.categories.single().shelfKind shouldBe "COMPLETED"
        }
    }

    @Test
    fun `1D symmetric tie-breaks align unified works bookmarks tracks and element-wise lists with Python`() {
        // Unified works equal updatedAt -> union sources (min priority), min downloadMode, OR checkAllSources
        val workA = SyncUnifiedWorkV1(
            primarySource = 1L,
            primaryUrl = "/m/w",
            downloadMode = "WATERFALL_FAILOVER",
            checkAllSources = false,
            updatedAt = 500L,
            sources = listOf(
                SyncWorkSourceV1(source = 1L, url = "/m/w", priority = 2),
                SyncWorkSourceV1(source = 2L, url = "/m/mirror-a", priority = 1),
            ),
        )
        val workB = SyncUnifiedWorkV1(
            primarySource = 1L,
            primaryUrl = "/m/w",
            downloadMode = "SPREAD_ANTI_THROTTLE",
            checkAllSources = true,
            updatedAt = 500L,
            sources = listOf(
                SyncWorkSourceV1(source = 1L, url = "/m/w", priority = 0),
                SyncWorkSourceV1(source = 3L, url = "/m/mirror-b", priority = 1),
            ),
        )
        val wAB = MeowmiSyncMerger.reduceEnvelopes(
            listOf(SyncEnvelopeV1(unifiedWorks = listOf(workA)), SyncEnvelopeV1(unifiedWorks = listOf(workB))),
        )
        val wBA = MeowmiSyncMerger.reduceEnvelopes(
            listOf(SyncEnvelopeV1(unifiedWorks = listOf(workB)), SyncEnvelopeV1(unifiedWorks = listOf(workA))),
        )
        wAB shouldBe wBA
        wAB.unifiedWorks.single().apply {
            downloadMode shouldBe "SPREAD_ANTI_THROTTLE"
            checkAllSources shouldBe true
            sources shouldContainExactly listOf(
                SyncWorkSourceV1(source = 1L, url = "/m/w", priority = 0),
                SyncWorkSourceV1(source = 2L, url = "/m/mirror-a", priority = 1),
                SyncWorkSourceV1(source = 3L, url = "/m/mirror-b", priority = 1),
            )
        }

        // Panel bookmarks: newer createdAt wins even when note is lex greater; equal createdAt uses symmetric min
        val bmOlder = SyncPanelBookmarkV1(
            bookmarkKey = "1|/m|/c|1|10",
            source = 1L,
            mangaUrl = "/m",
            chapterUrl = "/c",
            pageIndex = 1,
            note = "AAA old",
            createdAt = 100L,
        )
        val bmNewer = bmOlder.copy(note = "ZZZ new", createdAt = 200L)
        MeowmiSyncMerger.reduceEnvelopes(
            listOf(
                SyncEnvelopeV1(panelBookmarks = listOf(bmOlder)),
                SyncEnvelopeV1(panelBookmarks = listOf(bmNewer)),
            ),
        ).panelBookmarks.single().note shouldBe "ZZZ new"
        MeowmiSyncMerger.reduceEnvelopes(
            listOf(
                SyncEnvelopeV1(panelBookmarks = listOf(bmNewer)),
                SyncEnvelopeV1(panelBookmarks = listOf(bmOlder)),
            ),
        ).panelBookmarks.single().note shouldBe "ZZZ new"

        val bmTieA = bmOlder.copy(source = 5L, pageIndex = 9, note = "beta", createdAt = 100L)
        val bmTieB = bmOlder.copy(source = 2L, pageIndex = 3, note = "alpha", createdAt = 100L)
        val bmTieAB = MeowmiSyncMerger.reduceEnvelopes(
            listOf(SyncEnvelopeV1(panelBookmarks = listOf(bmTieA)), SyncEnvelopeV1(panelBookmarks = listOf(bmTieB))),
        )
        val bmTieBA = MeowmiSyncMerger.reduceEnvelopes(
            listOf(SyncEnvelopeV1(panelBookmarks = listOf(bmTieB)), SyncEnvelopeV1(panelBookmarks = listOf(bmTieA))),
        )
        bmTieAB shouldBe bmTieBA
        bmTieAB.panelBookmarks.single().apply {
            source shouldBe 2L
            pageIndex shouldBe 3
            note shouldBe "alpha"
        }

        // Track equal-ts tie-break compares numeric remoteId (9 < 10, NOT "10" < "9")
        val tr9 = SyncTrackV1(trackerId = 1L, remoteId = 9L, lastChapterRead = 5.0, updatedAt = 100L)
        val tr10 = SyncTrackV1(trackerId = 1L, remoteId = 10L, lastChapterRead = 5.0, updatedAt = 100L)
        val m9 = SyncMangaV1(source = 1L, url = "/m", tracks = listOf(tr9), updatedAt = 100L)
        val m10 = SyncMangaV1(source = 1L, url = "/m", tracks = listOf(tr10), updatedAt = 100L)
        MeowmiSyncMerger.reduceEnvelopes(
            listOf(SyncEnvelopeV1(manga = listOf(m10)), SyncEnvelopeV1(manga = listOf(m9))),
        ).manga.single().tracks.single().remoteId shouldBe 9L

        // Element-wise list comparison matches Python list <= list ("a" < "a0").
        val mgA = SyncMangaV1(source = 1L, url = "/l", genre = listOf("a", "b"), updatedAt = 100L)
        val mgB = SyncMangaV1(source = 1L, url = "/l", genre = listOf("a0"), updatedAt = 100L)
        MeowmiSyncMerger.reduceEnvelopes(
            listOf(SyncEnvelopeV1(manga = listOf(mgB)), SyncEnvelopeV1(manga = listOf(mgA))),
        ).manga.single().genre shouldContainExactly listOf("a", "b")
    }

    @Test
    fun `1D independent panel bookmark removals and canonical chapter order converge across all orders`() {
        val bm1 = SyncPanelBookmarkV1("1|/m|/c1|1|10", 1L, "/m", "/c1", 1, createdAt = 10L)
        val bm2 = SyncPanelBookmarkV1("1|/m|/c2|2|20", 1L, "/m", "/c2", 2, createdAt = 20L)
        val bm3 = SyncPanelBookmarkV1("1|/m|/c3|3|30", 1L, "/m", "/c3", 3, createdAt = 30L)

        val base = SyncEnvelopeV1(
            updatedAt = 50L,
            lastWriterDeviceId = "base",
            manga = listOf(
                SyncMangaV1(
                    source = 1L,
                    url = "/m",
                    title = "Series",
                    updatedAt = 50L,
                    chapters = listOf(
                        SyncChapterV1(url = "/c3", sourceOrder = 3L),
                        SyncChapterV1(url = "/c1", sourceOrder = 1L),
                        SyncChapterV1(url = "/c2-b", sourceOrder = 2L),
                        SyncChapterV1(url = "/c2-a", sourceOrder = 2L),
                    ),
                ),
            ),
            panelBookmarks = listOf(bm3, bm1, bm2),
        )
        val devA = SyncEnvelopeV1(
            updatedAt = 60L,
            lastWriterDeviceId = "dev-a",
            panelBookmarks = listOf(bm2, bm3),
            deletedPanelBookmarks = listOf(SyncBookmarkTombstoneV1(bm1.bookmarkKey, deletedAt = 60L)),
        )
        val devB = SyncEnvelopeV1(
            updatedAt = 70L,
            lastWriterDeviceId = "dev-b",
            panelBookmarks = listOf(bm1, bm3),
            deletedPanelBookmarks = listOf(SyncBookmarkTombstoneV1(bm2.bookmarkKey, deletedAt = 70L)),
        )

        val permutations = listOf(
            listOf(base, devA, devB),
            listOf(base, devB, devA),
            listOf(devA, base, devB),
            listOf(devA, devB, base),
            listOf(devB, base, devA),
            listOf(devB, devA, base),
        )
        val reduced = permutations.map { MeowmiSyncMerger.reduceEnvelopes(it) }
        val expected = reduced.first()
        for (candidate in reduced) {
            candidate shouldBe expected
        }
        expected.panelBookmarks.map { it.bookmarkKey } shouldContainExactly listOf(bm3.bookmarkKey)
        expected.deletedPanelBookmarks.map { it.bookmarkKey } shouldContainExactly listOf(
            bm1.bookmarkKey,
            bm2.bookmarkKey,
        )
        expected.manga.single().chapters.map { it.url } shouldContainExactly listOf("/c1", "/c2-a", "/c2-b", "/c3")
    }

    @Test
    fun `1D listAllAppDataSyncFiles paginates nextPageToken and retains duplicate legacy copies`() = runTest {
        val client = MeowmiDriveClient(
            fakeOkHttpClient { request ->
                request.url.encodedPath shouldBe "/drive/v3/files"
                request.url.queryParameter("spaces") shouldBe "appDataFolder"
                when (request.url.queryParameter("pageToken")) {
                    null -> jsonResponse(
                        request,
                        200,
                        """
                        {
                          "nextPageToken": "page-2",
                          "files": [
                            {
                              "id": "leg-1",
                              "name": "tachimeowmi_sync_v1.json.gz",
                              "md5Checksum": "m1",
                              "modifiedTime": "2026-01-01T00:00:00Z"
                            },
                            {
                              "id": "leg-2",
                              "name": "tachimeowmi_sync_v1.json.gz",
                              "md5Checksum": "m2",
                              "modifiedTime": "2026-01-02T00:00:00Z"
                            },
                            {"id":"other","name":"meowmi_panel_abc.jpg","size":"123"}
                          ]
                        }
                        """.trimIndent(),
                    )
                    "page-2" -> jsonResponse(
                        request,
                        200,
                        """
                        {
                          "files": [
                            {
                              "id": "dev-a",
                              "name": "tachimeowmi_device_11111111-1111-4111-8111-111111111111.json.gz",
                              "modifiedTime": "2026-01-03T00:00:00Z"
                            }
                          ]
                        }
                        """.trimIndent(),
                    )
                    else -> error("Unexpected pageToken")
                }
            },
        )

        val files = client.listAllAppDataSyncFiles("tok").getOrThrow()
        files.map { it.id } shouldContainExactly listOf("leg-1", "leg-2", "dev-a")

        // Repeated pageToken cycle fails cleanly instead of silently truncating.
        val cycleClient = MeowmiDriveClient(
            fakeOkHttpClient { request ->
                jsonResponse(
                    request,
                    200,
                    """{"nextPageToken":"loop-tok","files":[{"id":"f1","name":"tachimeowmi_sync_v1.json.gz"}]}""",
                )
            },
        )
        cycleClient.listAllAppDataSyncFiles("tok").isFailure shouldBe true

        // Remaining nextPageToken after maxPages fails cleanly instead of silently truncating.
        val pageCounter = AtomicInteger(0)
        val overflowClient = MeowmiDriveClient(
            fakeOkHttpClient { request ->
                val idx = pageCounter.incrementAndGet()
                jsonResponse(
                    request,
                    200,
                    """{"nextPageToken":"tok-$idx","files":[{"id":"f$idx","name":"tachimeowmi_sync_v1.json.gz"}]}""",
                )
            },
        )
        overflowClient.listAllAppDataSyncFiles("tok", maxPages = 2).isFailure shouldBe true
    }

    @Test
    fun `1D syncPerDevice pauses on corrupt payload and schemaVersion 2 without writing`() = runTest {
        // Case 1: corrupt bytes
        val corruptWrites = AtomicInteger(0)
        val corruptClient = MeowmiDriveClient(
            fakeOkHttpClient { request ->
                when {
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> jsonResponse(
                        request,
                        200,
                        """{"files":[{"id":"bad-1","name":"tachimeowmi_sync_v1.json.gz"}]}""",
                    )
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files/bad-1" ->
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("not-valid-json-or-gzip".toResponseBody("application/gzip".toMediaType()))
                            .build()
                    else -> {
                        corruptWrites.incrementAndGet()
                        error("Must never write when decode fails: ${request.method} ${request.url}")
                    }
                }
            },
        )
        val corruptRes = corruptClient.syncPerDevice("tok", "dev-local") { it }
        corruptRes.shouldBeInstanceOf<DrivePerDeviceSyncResult.Paused>()
        corruptWrites.get() shouldBe 0

        // Case 2: schemaVersion = 2
        val futureBytes = MeowmiSyncCodec.encodeEnvelopeGzip(SyncEnvelopeV1(schemaVersion = 2, updatedAt = 999L))
        val futureWrites = AtomicInteger(0)
        val futureClient = MeowmiDriveClient(
            fakeOkHttpClient { request ->
                when {
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> jsonResponse(
                        request,
                        200,
                        """{"files":[{"id":"future-1","name":"tachimeowmi_device_other.json.gz"}]}""",
                    )
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files/future-1" ->
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(futureBytes.toResponseBody("application/gzip".toMediaType()))
                            .build()
                    else -> {
                        futureWrites.incrementAndGet()
                        error("Must never write when schemaVersion > 1: ${request.method} ${request.url}")
                    }
                }
            },
        )
        val futureRes = futureClient.syncPerDevice("tok", "dev-local") { it }
        val paused = futureRes.shouldBeInstanceOf<DrivePerDeviceSyncResult.Paused>()
        paused.reason shouldContain "schema version 2"
        futureWrites.get() shouldBe 0

        // Case 3: 0-byte empty remote sync file MUST pause instead of silently skipping
        val emptyWrites = AtomicInteger(0)
        val emptyClient = MeowmiDriveClient(
            fakeOkHttpClient { request ->
                when {
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> jsonResponse(
                        request,
                        200,
                        """{"files":[{"id":"empty-1","name":"tachimeowmi_sync_v1.json.gz"}]}""",
                    )
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files/empty-1" ->
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(ByteArray(0).toResponseBody("application/gzip".toMediaType()))
                            .build()
                    else -> {
                        emptyWrites.incrementAndGet()
                        error("Must never write when remote sync file is 0 bytes")
                    }
                }
            },
        )
        val emptyRes = emptyClient.syncPerDevice("tok", "dev-local") { it }
        emptyRes.shouldBeInstanceOf<DrivePerDeviceSyncResult.Paused>()
        emptyWrites.get() shouldBe 0
    }

    @Test
    fun `1D brand new legacy file after initialized emptyMap baseline emits oldWriterWarning`() = runTest {
        val localDeviceId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        val legacyBytes = MeowmiSyncCodec.encodeEnvelopeGzip(SyncEnvelopeV1(updatedAt = 500L))
        val client = MeowmiDriveClient(
            fakeOkHttpClient { request ->
                when {
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> jsonResponse(
                        request,
                        200,
                        """{"files":[{"id":"new-leg","name":"tachimeowmi_sync_v1.json.gz","md5Checksum":"m1"}]}""",
                    )
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files/new-leg" ->
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(legacyBytes.toResponseBody("application/gzip".toMediaType()))
                            .build()
                    request.method == "POST" && request.url.encodedPath == "/upload/drive/v3/files" ->
                        jsonResponse(request, 200, """{"id":"dev-c"}""")
                    else -> error("Unexpected request: ${request.method} ${request.url}")
                }
            },
        )

        val firstSync = client.syncPerDevice("tok", localDeviceId, previousLegacyFingerprints = null) { it }
        firstSync.shouldBeInstanceOf<DrivePerDeviceSyncResult.Success>().oldWriterWarning.shouldBeNull()

        val afterEmptyBaseline = client.syncPerDevice(
            "tok",
            localDeviceId,
            previousLegacyFingerprints = emptyMap(),
        ) { it }
        afterEmptyBaseline.shouldBeInstanceOf<DrivePerDeviceSyncResult.Success>().oldWriterWarning.shouldNotBeNull()
    }

    @Test
    fun `1D syncPerDevice writes only local device file and emits oldWriterWarning when legacy changes`() = runTest {
        val localDeviceId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val expectedLocalName = MeowmiSyncCodec.deviceSyncFileName(localDeviceId)
        val legacyEnv = SyncEnvelopeV1(
            updatedAt = 2_000L,
            manga = listOf(SyncMangaV1(source = 1L, url = "/m/from-legacy", title = "Legacy", updatedAt = 2_000L)),
        )
        val peerEnv = SyncEnvelopeV1(
            updatedAt = 2_500L,
            lastWriterDeviceId = "peer",
            manga = listOf(SyncMangaV1(source = 2L, url = "/m/from-peer", title = "Peer", updatedAt = 2_500L)),
        )
        val legacyBytes = MeowmiSyncCodec.encodeEnvelopeGzip(legacyEnv)
        val peerBytes = MeowmiSyncCodec.encodeEnvelopeGzip(peerEnv)
        val uploadedFileName = AtomicReference<String?>()
        val patchedLegacy = AtomicInteger(0)

        val client = MeowmiDriveClient(
            fakeOkHttpClient { request ->
                when {
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files" -> jsonResponse(
                        request,
                        200,
                        """
                        {
                          "files": [
                            {
                              "id": "leg-1",
                              "name": "tachimeowmi_sync_v1.json.gz",
                              "md5Checksum": "new-md5",
                              "modifiedTime": "2026-12-27T01:00:00Z"
                            },
                            {"id":"peer-1","name":"tachimeowmi_device_bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb.json.gz"}
                          ]
                        }
                        """.trimIndent(),
                    )
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files/leg-1" ->
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(legacyBytes.toResponseBody("application/gzip".toMediaType()))
                            .build()
                    request.method == "GET" && request.url.encodedPath == "/drive/v3/files/peer-1" ->
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(peerBytes.toResponseBody("application/gzip".toMediaType()))
                            .build()
                    request.method == "POST" && request.url.encodedPath == "/upload/drive/v3/files" -> {
                        val bodyText = readRequestUtf8(request)
                        uploadedFileName.set(bodyText)
                        bodyText shouldContain expectedLocalName
                        jsonResponse(request, 200, """{"id":"local-dev-id","name":"$expectedLocalName"}""")
                    }
                    request.method == "PATCH" && request.url.encodedPath.contains("leg-1") -> {
                        patchedLegacy.incrementAndGet()
                        error("Must NEVER write to legacy file!")
                    }
                    else -> error("Unexpected request: ${request.method} ${request.url}")
                }
            },
        )

        val res = client.syncPerDevice(
            accessToken = "tok",
            deviceId = localDeviceId,
            knownLocalFileId = null,
            previousLegacyFingerprints = mapOf("leg-1" to "old-md5|2026-12-20T00:00:00Z"),
        ) { remoteReduced ->
            MeowmiSyncMerger.reduceEnvelopes(
                listOf(
                    remoteReduced,
                    SyncEnvelopeV1(
                        updatedAt = 3_000L,
                        lastWriterDeviceId = localDeviceId,
                        manga = listOf(SyncMangaV1(source = 3L, url = "/m/local", title = "Local", updatedAt = 3_000L)),
                    ),
                ),
            )
        }

        val success = res.shouldBeInstanceOf<DrivePerDeviceSyncResult.Success>()
        success.localDeviceFileId shouldBe "local-dev-id"
        success.localDeviceFileName shouldBe expectedLocalName
        success.oldWriterWarning.shouldNotBeNull()
        success.legacyFingerprints shouldBe mapOf("leg-1" to "new-md5|2026-12-27T01:00:00Z")
        success.mergedEnvelope.manga.map { it.url } shouldContainExactly listOf(
            "/m/from-legacy",
            "/m/from-peer",
            "/m/local",
        )
        patchedLegacy.get() shouldBe 0
    }

    private class InMemorySyncKeyValueStore : SyncKeyValueStore {
        private val map = LinkedHashMap<String, Any?>()

        override fun getString(key: String, defaultValue: String?): String? =
            if (map.containsKey(key)) map[key] as? String else defaultValue

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            (map[key] as? Boolean) ?: defaultValue

        override fun getInt(key: String, defaultValue: Int): Int =
            (map[key] as? Int) ?: defaultValue

        override fun getLong(key: String, defaultValue: Long): Long =
            (map[key] as? Long) ?: defaultValue

        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }

        override fun putBoolean(key: String, value: Boolean) {
            map[key] = value
        }

        override fun putInt(key: String, value: Int) {
            map[key] = value
        }

        override fun putLong(key: String, value: Long) {
            map[key] = value
        }

        override fun remove(key: String) {
            map.remove(key)
        }

        override fun clear() {
            map.clear()
        }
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

    private fun readRequestUtf8(request: Request): String {
        val body = request.body ?: return ""
        val buffer = Buffer()
        body.writeTo(buffer)
        return buffer.readUtf8()
    }
}
