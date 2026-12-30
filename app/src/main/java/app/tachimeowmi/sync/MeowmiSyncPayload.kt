package app.tachimeowmi.sync

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

@Serializable
data class SyncEnvelopeV1(
    val schemaVersion: Int = 1,
    val updatedAt: Long = 0L,
    val lastWriterDeviceId: String = "",
    val lastWriterPlatform: String = "android",
    val categories: List<SyncCategoryV1> = emptyList(),
    val deletedCategories: List<SyncCategoryTombstoneV1> = emptyList(),
    val manga: List<SyncMangaV1> = emptyList(),
    val deletedManga: List<SyncMangaTombstoneV1> = emptyList(),
    val unifiedWorks: List<SyncUnifiedWorkV1> = emptyList(),
    val deletedUnifiedWorks: List<SyncWorkTombstoneV1> = emptyList(),
    val panelBookmarks: List<SyncPanelBookmarkV1> = emptyList(),
    val deletedPanelBookmarks: List<SyncBookmarkTombstoneV1> = emptyList(),
    val extensionRepos: List<SyncExtensionRepoV1> = emptyList(),
    val deletedExtensionRepos: List<SyncExtensionRepoTombstoneV1> = emptyList(),
    val extensions: List<SyncExtensionV1> = emptyList(),
    val deletedExtensions: List<SyncExtensionTombstoneV1> = emptyList(),
    val extensionStorePriority: List<String> = emptyList(),
    val extensionStorePriorityUpdatedAt: Long = 0L,
    val sources: List<SyncSourceV1> = emptyList(),
)

@Serializable
data class SyncSourceV1(
    val sourceId: Long,
    val name: String = "",
)

@Serializable
data class SyncCategoryV1(
    val name: String,
    val order: Long = 0L,
    val flags: Long = 0L,
    val shelfKind: String? = null,
    val isHiddenVault: Boolean? = null,
    val updatedAt: Long = 0L,
)

@Serializable
data class SyncCategoryTombstoneV1(
    val name: String,
    val deletedAt: Long = 0L,
)

@Serializable
data class SyncMangaV1(
    val source: Long,
    val url: String,
    val title: String = "",
    val artist: String? = null,
    val author: String? = null,
    val description: String? = null,
    val genre: List<String> = emptyList(),
    val status: Long = 0L,
    val thumbnailUrl: String? = null,
    val favorite: Boolean = true,
    val dateAdded: Long = 0L,
    val viewerFlags: Long = 0L,
    val chapterFlags: Long = 0L,
    val categories: List<String> = emptyList(),
    val updatedAt: Long = 0L,
    val chapters: List<SyncChapterV1> = emptyList(),
    val history: List<SyncHistoryV1> = emptyList(),
    val tracks: List<SyncTrackV1> = emptyList(),
    val notes: String? = null,
    val excludedScanlators: List<String> = emptyList(),
    val updateStrategy: Int = 0,
    val initialized: Boolean = false,
    // Which translation group's uploads the title shows when several groups upload the same chapter: null
    // while no device has chosen, otherwise empty (the app picks), `__all__` (every upload) or a group's
    // name. It has a time of its own, so that choosing a group never competes with the fields above.
    val chapterGroupChoice: String? = null,
    val chapterGroupChoiceUpdatedAt: Long = 0L,
    // Precise scroll/page resume position JSON text (`{chapterUrl,page,pageCount,offsetPpm,updatedAt}`),
    // carrying its own `updatedAt` clock independently of manga metadata and chapter flags.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @Serializable(with = TolerantNullableStringSerializer::class)
    val readingAnchor: String? = null,
    // Independent per-day, per-install counters. Old clients may omit the entire field.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @Serializable(with = TolerantNullableStringSerializer::class)
    val activityV1: String? = null,
)

/**
 * Field-level tolerant nullable string serializer for [SyncMangaV1.readingAnchor] and [SyncMangaV1.activityV1].
 * Decodes non-string JSON values (objects, numbers, booleans, arrays, null) as `null`
 * so a wrong-type optional field never fails envelope deserialization.
 */
object TolerantNullableStringSerializer : KSerializer<String?> {
    override val descriptor: SerialDescriptor = String.serializer().nullable.descriptor

    override fun serialize(encoder: Encoder, value: String?) {
        if (value == null) {
            encoder.encodeNull()
        } else {
            encoder.encodeString(value)
        }
    }

    override fun deserialize(decoder: Decoder): String? {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            return (element as? JsonPrimitive)?.takeIf { it.isString }?.content
        }
        return if (decoder.decodeNotNullMark()) decoder.decodeString() else decoder.decodeNull()
    }
}

@Serializable
data class SyncMangaTombstoneV1(
    val source: Long,
    val url: String,
    val deletedAt: Long = 0L,
)

@Serializable
data class SyncChapterV1(
    val url: String,
    val name: String = "",
    val scanlator: String? = null,
    val read: Boolean = false,
    val bookmark: Boolean = false,
    val lastPageRead: Long = 0L,
    val chapterNumber: Double = -1.0,
    val sourceOrder: Long = 0L,
    val dateFetch: Long = 0L,
    val dateUpload: Long = 0L,
    val lastModifiedAt: Long = 0L,
)

@Serializable
data class SyncHistoryV1(
    val chapterUrl: String,
    val lastRead: Long = 0L,
    val readDuration: Long = 0L,
)

@Serializable
data class SyncTrackV1(
    val trackerId: Long,
    val remoteId: Long = 0L,
    val title: String = "",
    val lastChapterRead: Double = 0.0,
    val totalChapters: Long = 0L,
    val status: Long = 0L,
    val score: Double = 0.0,
    val remoteUrl: String = "",
    val startDate: Long = 0L,
    val finishDate: Long = 0L,
    val updatedAt: Long = 0L,
)

@Serializable
data class SyncUnifiedWorkV1(
    val primarySource: Long,
    val primaryUrl: String,
    val downloadMode: String = "WATERFALL_FAILOVER",
    val checkAllSources: Boolean = false,
    val updatedAt: Long = 0L,
    val sources: List<SyncWorkSourceV1> = emptyList(),
)

@Serializable
data class SyncWorkSourceV1(
    val source: Long,
    val url: String,
    val priority: Int = 1,
    /** The linked title's name, so a device that has never opened it can add it by name. */
    val title: String? = null,
)

@Serializable
data class SyncWorkTombstoneV1(
    val primarySource: Long,
    val primaryUrl: String,
    val deletedAt: Long = 0L,
)

@Serializable
data class SyncPanelBookmarkV1(
    val bookmarkKey: String,
    val source: Long,
    val mangaUrl: String,
    val chapterUrl: String,
    val pageIndex: Int = 0,
    val note: String? = null,
    val mangaTitle: String? = null,
    val chapterTitle: String? = null,
    val createdAt: Long = 0L,
    val snapshotFileName: String? = null,
    val snapshotSha256: String? = null,
)

@Serializable
data class SyncBookmarkTombstoneV1(
    val bookmarkKey: String,
    val deletedAt: Long = 0L,
)

@Serializable
data class SyncExtensionRepoV1(
    val indexUrl: String,
    val name: String = "",
    val signingKey: String? = null,
    val isLegacy: Boolean? = null,
    val extensionListUrl: String? = null,
    val updatedAt: Long = 0L,
)

@Serializable
data class SyncExtensionRepoTombstoneV1(
    val indexUrl: String,
    val deletedAt: Long = 0L,
)

@Serializable
data class SyncExtensionV1(
    val pkgName: String,
    val name: String = "",
    val lang: String = "",
    val repoUrl: String? = null,
    val versionCode: Long = 0L,
    val updatedAt: Long = 0L,
)

@Serializable
data class SyncExtensionTombstoneV1(
    val pkgName: String,
    val deletedAt: Long = 0L,
)

val MeowmiSyncJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

object MeowmiSyncCodec {
    const val SUPPORTED_SCHEMA_VERSION = 1
    const val LEGACY_SYNC_FILE_NAME = "tachimeowmi_sync_v1.json.gz"
    const val SYNC_FILE_NAME = LEGACY_SYNC_FILE_NAME
    const val DEVICE_SYNC_FILE_PREFIX = "tachimeowmi_device_"
    const val DEVICE_SYNC_FILE_SUFFIX = ".json.gz"
    const val PANEL_FILE_PREFIX = "meowmi_panel_"
    const val PANEL_FILE_SUFFIX = ".jpg"
    const val MAX_PANEL_BLOB_BYTES = 2 * 1024 * 1024

    fun deviceSyncFileName(deviceId: String): String {
        val normalized = deviceId.trim().lowercase(Locale.ROOT)
        return "$DEVICE_SYNC_FILE_PREFIX$normalized$DEVICE_SYNC_FILE_SUFFIX"
    }

    fun isLegacySyncFileName(name: String): Boolean = name == LEGACY_SYNC_FILE_NAME

    fun isDeviceSyncFileName(name: String): Boolean =
        name.startsWith(DEVICE_SYNC_FILE_PREFIX) && name.endsWith(DEVICE_SYNC_FILE_SUFFIX)

    fun isSyncEnvelopeFileName(name: String): Boolean =
        isLegacySyncFileName(name) || name.contains(DEVICE_SYNC_FILE_PREFIX)

    fun gzipCompress(bytes: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { gzip ->
            gzip.write(bytes)
        }
        return output.toByteArray()
    }

    fun gzipDecompress(bytes: ByteArray): ByteArray {
        if (bytes.isEmpty()) return ByteArray(0)
        return GZIPInputStream(ByteArrayInputStream(bytes)).use { gzip ->
            gzip.readBytes()
        }
    }

    fun isGzip(bytes: ByteArray): Boolean {
        return bytes.size >= 2 &&
            bytes[0] == 0x1F.toByte() &&
            bytes[1] == 0x8B.toByte()
    }

    fun encodeEnvelopeGzip(envelope: SyncEnvelopeV1): ByteArray {
        val jsonBytes = MeowmiSyncJson.encodeToString(SyncEnvelopeV1.serializer(), envelope)
            .toByteArray(Charsets.UTF_8)
        return gzipCompress(jsonBytes)
    }

    fun decodeEnvelopeGzip(bytes: ByteArray): SyncEnvelopeV1 {
        val jsonBytes = if (isGzip(bytes)) gzipDecompress(bytes) else bytes
        val text = jsonBytes.toString(Charsets.UTF_8)
        return MeowmiSyncJson.decodeFromString(SyncEnvelopeV1.serializer(), text)
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString(separator = "") { "%02x".format(it) }
    }

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    fun mangaSyncKey(source: Long, url: String): String = "$source|$url"

    fun parseMangaSyncKey(key: String): Pair<Long, String>? {
        val sep = key.indexOf('|')
        if (sep <= 0) return null
        val source = key.substring(0, sep).toLongOrNull() ?: return null
        val url = key.substring(sep + 1)
        return source to url
    }

    fun workSyncKey(primarySource: Long, primaryUrl: String): String = "$primarySource|$primaryUrl"

    fun parseWorkSyncKey(key: String): Pair<Long, String>? = parseMangaSyncKey(key)

    fun bookmarkSyncKey(
        source: Long,
        mangaUrl: String,
        chapterUrl: String,
        pageIndex: Int,
        createdAt: Long,
    ): String = "$source|$mangaUrl|$chapterUrl|$pageIndex|$createdAt"

    fun panelBlobFileName(sha256: String): String = "$PANEL_FILE_PREFIX${sha256.lowercase()}$PANEL_FILE_SUFFIX"

    fun normalizeRepoUrl(indexUrl: String): String = indexUrl.trim().trimEnd('/')

    fun normalizePkgName(pkgName: String): String = pkgName.trim()

    fun normalizeAccountEmail(email: String?): String? =
        email?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
}
