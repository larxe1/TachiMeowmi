package mihon.core.archive

import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import mihon.core.archive.ArchiveEntry as MihonArchiveEntry

internal class ArchiveDataStream(
    private val readChunk: (ByteBuffer) -> Unit,
    private val release: () -> Unit,
    private val onClose: () -> Unit = {},
    bufferSize: Int = DEFAULT_BUFFER_SIZE,
) : InputStream() {
    init {
        require(bufferSize > 0) { "bufferSize must be positive: $bufferSize" }
    }

    private val lock = Any()
    private var isClosed = false
    private val readBuffer = ByteBuffer.allocateDirect(bufferSize)

    override fun read(): Int = synchronized(lock) {
        if (isClosed) throw IOException("Archive stream is closed")
        readBuffer.clear()
        readBuffer.limit(1)
        readChunk(readBuffer)
        readBuffer.flip()
        if (readBuffer.hasRemaining()) readBuffer.get().toUByte().toInt() else -1
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || len > b.size - off) {
            throw IndexOutOfBoundsException("off=$off, len=$len, size=${b.size}")
        }
        if (len == 0) return 0

        return synchronized(lock) {
            if (isClosed) throw IOException("Archive stream is closed")
            val toRead = minOf(len, readBuffer.capacity())
            readBuffer.clear()
            readBuffer.limit(toRead)
            readChunk(readBuffer)
            readBuffer.flip()
            val bytesRead = readBuffer.remaining()
            if (bytesRead == 0) return@synchronized -1
            val clamped = minOf(bytesRead, toRead)
            readBuffer.get(b, off, clamped)
            clamped
        }
    }

    internal fun <T> withLock(block: () -> T): T = synchronized(lock) {
        if (isClosed) throw IOException("Archive stream is closed")
        block()
    }

    override fun close() {
        var shouldInvokeOnClose = false
        try {
            synchronized(lock) {
                if (isClosed) return
                isClosed = true
                shouldInvokeOnClose = true
                release()
            }
        } finally {
            if (shouldInvokeOnClose) {
                onClose()
            }
        }
    }

    companion object {
        internal const val DEFAULT_BUFFER_SIZE = 8192
    }
}

internal class ArchiveInputStream(
    buffer: Long,
    size: Long,
    onClose: () -> Unit = {},
) : InputStream() {
    private val archive = Archive.readNew()
    private val dataStream: ArchiveDataStream

    init {
        dataStream = try {
            Archive.setCharset(archive, Charsets.UTF_8.name().toByteArray())
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormatAll(archive)
            Archive.readOpenMemoryUnsafe(archive, buffer, size)
            ArchiveDataStream(
                readChunk = { Archive.readData(archive, it) },
                release = { Archive.readFree(archive) },
                onClose = onClose,
            )
        } catch (e: Throwable) {
            Archive.readFree(archive)
            throw e
        }
    }

    override fun read(): Int = dataStream.read()

    override fun read(b: ByteArray, off: Int, len: Int): Int = dataStream.read(b, off, len)

    override fun close() = dataStream.close()

    fun getNextEntry(): MihonArchiveEntry? = dataStream.withLock {
        Archive.readNextHeader(archive).takeUnless { it == 0L }?.let { entry ->
            val name = ArchiveEntry.pathnameUtf8(entry)
                ?: ArchiveEntry.pathname(entry)?.decodeToString()
                ?: return@withLock null
            val isFile = ArchiveEntry.filetype(entry) == ArchiveEntry.AE_IFREG
            MihonArchiveEntry(name, isFile)
        }
    }
}
