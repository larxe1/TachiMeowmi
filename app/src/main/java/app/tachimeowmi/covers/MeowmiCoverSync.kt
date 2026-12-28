package app.tachimeowmi.covers

import java.security.MessageDigest

/**
 * Pure rules shared by cover repair and cover sync. Kept free of Android types so they can be unit tested.
 *
 * The blob name and the image sniffing MUST stay identical to `tools/windows-sync-bridge`, which downloads
 * these blobs into the desktop engine's thumbnail folder.
 */
object MeowmiCoverSync {
    const val COVER_BLOB_PREFIX = "meowmi_cover_v1_"
    const val COVER_BLOB_SUFFIX = ".bin"
    const val COVER_BLOB_MIME_TYPE = "application/octet-stream"
    const val MAX_COVER_BLOB_BYTES = 2 * 1024 * 1024
    const val MAX_UPLOADS_PER_RUN = 80
    const val AUTO_RETRY_INTERVAL_MS = 24L * 60L * 60L * 1000L
    const val SNIFF_BYTES = 32

    private const val SHA256_HEX_LENGTH = 64

    enum class CoverState {
        /** The user picked this cover. Never touched. */
        CUSTOM,

        /** A real image is already cached. Never touched. */
        USABLE,

        /** The cover lives on the device (local source). Nothing to download. */
        NOT_REMOTE,

        /**
         * No address, an address that only works on another device, no cached file, or a cached file
         * that is not an image.
         */
        MISSING,
    }

    data class UploadCandidate(
        val blobName: String,
        val sizeBytes: Long,
    )

    /** One blob per library title, keyed the same way the sync payload identifies a title. */
    fun coverBlobFileName(sourceId: Long, mangaUrl: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$sourceId|$mangaUrl".toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "$COVER_BLOB_PREFIX$hex$COVER_BLOB_SUFFIX"
    }

    fun isCoverBlobFileName(name: String): Boolean {
        if (!name.startsWith(COVER_BLOB_PREFIX) || !name.endsWith(COVER_BLOB_SUFFIX)) return false
        val hex = name.substring(COVER_BLOB_PREFIX.length, name.length - COVER_BLOB_SUFFIX.length)
        return hex.length == SHA256_HEX_LENGTH && hex.all { it in '0'..'9' || it in 'a'..'f' }
    }

    /**
     * Returns the file extension for the image type found in [header] (the first bytes of a file),
     * or null when the bytes are not a known image, for example a saved error page.
     */
    fun sniffImageExtension(header: ByteArray): String? {
        return when {
            header.startsWith(0xFF, 0xD8, 0xFF) -> "jpg"
            header.startsWith(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "png"
            header.hasAscii(0, "GIF87a") || header.hasAscii(0, "GIF89a") -> "gif"
            header.hasAscii(0, "RIFF") && header.hasAscii(8, "WEBP") -> "webp"
            header.hasAscii(4, "ftyp") -> sniffIsoBrand(header)
            header.startsWith(0xFF, 0x0A) -> "jxl"
            header.startsWith(0x00, 0x00, 0x00, 0x0C, 0x4A, 0x58, 0x4C, 0x20, 0x0D, 0x0A, 0x87, 0x0A) -> "jxl"
            else -> null
        }
    }

    /**
     * [coverIsOnThisDevice] is true when a non-web address really is a file on this phone (a local
     * source title, or a file that exists). A non-web address that is not on this phone came from
     * another device through sync, most often the desktop engine's own "/api/v1/manga/12/thumbnail"
     * path. It can never load here, so it counts as missing and gets repaired.
     */
    fun classify(
        hasCustomCover: Boolean,
        thumbnailUrl: String?,
        cachedHeader: ByteArray?,
        coverIsOnThisDevice: Boolean = false,
    ): CoverState {
        if (hasCustomCover) return CoverState.CUSTOM
        val url = thumbnailUrl?.trim().orEmpty()
        if (url.isEmpty()) return CoverState.MISSING
        if (!isRemoteUrl(url)) return if (coverIsOnThisDevice) CoverState.NOT_REMOTE else CoverState.MISSING
        return if (cachedHeader != null && sniffImageExtension(cachedHeader) != null) {
            CoverState.USABLE
        } else {
            CoverState.MISSING
        }
    }

    fun isRemoteUrl(url: String): Boolean {
        return url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
    }

    /**
     * Returns [url] only when it is a web address, the one kind of cover address that works on every
     * device. The desktop engine's local path and files on one phone mean nothing anywhere else, so
     * they are never sent through sync and are ignored when they arrive.
     */
    fun portableCoverUrl(url: String?): String? {
        return url?.takeIf { isRemoteUrl(it.trim()) }
    }

    /**
     * A title whose source is offline or not installed cannot be repaired. Automatic runs retry such a
     * title at most once per [AUTO_RETRY_INTERVAL_MS] so every sync does not hit the same dead source.
     */
    fun shouldAttempt(manual: Boolean, lastAttemptAt: Long, now: Long): Boolean {
        if (manual || lastAttemptAt <= 0L) return true
        val elapsed = now - lastAttemptAt
        return elapsed < 0L || elapsed >= AUTO_RETRY_INTERVAL_MS
    }

    fun planUploads(
        candidates: List<UploadCandidate>,
        alreadyOnDrive: Set<String>,
        maxUploads: Int = MAX_UPLOADS_PER_RUN,
    ): List<UploadCandidate> {
        return candidates.asSequence()
            .filter { it.sizeBytes in 1L..MAX_COVER_BLOB_BYTES.toLong() }
            .filter { it.blobName !in alreadyOnDrive }
            .distinctBy { it.blobName }
            .take(maxUploads.coerceAtLeast(0))
            .toList()
    }

    private fun sniffIsoBrand(header: ByteArray): String? {
        if (header.size < 12) return null
        val major = String(header, 8, 4, Charsets.US_ASCII)
        return when (major) {
            "avif", "avis" -> "avif"
            "heic", "heix", "hevc", "hevx", "heim", "heis" -> "heif"
            "mif1", "msf1" -> {
                // Generic container brand: the compatible brands that follow say which codec it is.
                val compatible = if (header.size > 16) String(header, 16, header.size - 16, Charsets.US_ASCII) else ""
                if (compatible.contains("avif") || compatible.contains("avis")) "avif" else "heif"
            }
            else -> null
        }
    }

    private fun ByteArray.startsWith(vararg prefix: Int): Boolean {
        if (size < prefix.size) return false
        for (i in prefix.indices) {
            if ((this[i].toInt() and 0xFF) != prefix[i]) return false
        }
        return true
    }

    private fun ByteArray.hasAscii(offset: Int, text: String): Boolean {
        if (size < offset + text.length) return false
        for (i in text.indices) {
            if (this[offset + i] != text[i].code.toByte()) return false
        }
        return true
    }
}
