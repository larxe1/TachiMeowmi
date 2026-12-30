package mihon.core.archive

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

internal class MmapLease(
    private val unmap: () -> Unit,
) {
    private val lock = Any()
    private var openStreams = 0
    private var closeRequested = false
    private var unmapped = false

    fun acquire(): (() -> Unit)? {
        synchronized(lock) {
            if (closeRequested || unmapped) return null
            openStreams++
        }
        val released = AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                val shouldUnmap = synchronized(lock) {
                    openStreams--
                    if (closeRequested && openStreams == 0 && !unmapped) {
                        unmapped = true
                        true
                    } else {
                        false
                    }
                }
                if (shouldUnmap) {
                    unmap()
                }
            }
        }
    }

    fun close() {
        val shouldUnmap = synchronized(lock) {
            closeRequested = true
            if (openStreams == 0 && !unmapped) {
                unmapped = true
                true
            } else {
                false
            }
        }
        if (shouldUnmap) {
            unmap()
        }
    }
}

class ArchiveReader(pfd: ParcelFileDescriptor) : Closeable {
    private val size = pfd.statSize
    private val address: Long
    private val lease: MmapLease

    init {
        if (size <= 0L) {
            throw IOException("Archive is empty or unreadable (size=$size)")
        }
        address = Os.mmap(0, size, OsConstants.PROT_READ, OsConstants.MAP_PRIVATE, pfd.fileDescriptor, 0)
        lease = MmapLease { Os.munmap(address, size) }
    }

    private fun openStream(): ArchiveInputStream? {
        val release = lease.acquire() ?: return null
        return try {
            ArchiveInputStream(address, size, onClose = release)
        } catch (t: Throwable) {
            release()
            throw t
        }
    }

    fun <T> useEntries(block: (Sequence<ArchiveEntry>) -> T): T {
        val stream = openStream() ?: throw IOException("ArchiveReader is closed")
        return stream.use {
            block(generateSequence { it.getNextEntry() })
        }
    }

    fun getInputStream(entryName: String): InputStream? {
        val archive = openStream() ?: return null
        try {
            while (true) {
                val entry = archive.getNextEntry() ?: break
                if (entry.name == entryName) {
                    return archive
                }
            }
        } catch (t: Throwable) {
            archive.close()
            throw t
        }
        archive.close()
        return null
    }

    override fun close() {
        lease.close()
    }
}
