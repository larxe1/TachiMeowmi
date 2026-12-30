package mihon.core.archive

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

class ArchiveInputStreamTest {

    private fun fakeStream(
        payload: ByteArray,
        bufferSize: Int = ArchiveDataStream.DEFAULT_BUFFER_SIZE,
        onReadChunk: () -> Unit = {},
        onRelease: () -> Unit = {},
        onClose: () -> Unit = {},
    ): ArchiveDataStream {
        var cursor = 0
        return ArchiveDataStream(
            readChunk = { buffer: ByteBuffer ->
                onReadChunk()
                val remaining = payload.size - cursor
                if (remaining > 0 && buffer.hasRemaining()) {
                    val count = minOf(buffer.remaining(), remaining)
                    buffer.put(payload, cursor, count)
                    cursor += count
                }
            },
            release = onRelease,
            onClose = onClose,
            bufferSize = bufferSize,
        )
    }

    @Test
    fun `bitmapFactory header probe reads at most requested length and preserves trailing buffer`() {
        val payload = ByteArray(24_576) { ((it * 31 + 7) and 0xFF).toByte() }
        val stream = fakeStream(payload)
        val sentinel = 0x5A.toByte()
        val buffer = ByteArray(16_384) { sentinel }

        val firstRead = stream.read(buffer, 0, 14)

        assertTrue(firstRead in 1..14)
        assertEquals(14, firstRead)
        assertArrayEquals(payload.copyOfRange(0, 14), buffer.copyOfRange(0, 14))
        for (i in 14 until buffer.size) {
            assertEquals(sentinel, buffer[i], "Byte at index $i was overwritten")
        }

        val combined = ByteArrayOutputStream(payload.size)
        combined.write(buffer, 0, firstRead)
        val chunk = ByteArray(4096)
        while (true) {
            val read = stream.read(chunk, 0, chunk.size)
            if (read == -1) break
            combined.write(chunk, 0, read)
        }
        stream.close()

        assertArrayEquals(payload, combined.toByteArray())
    }

    @Test
    fun `non-zero offset read writes only within requested slice`() {
        val payload = ByteArray(128) { (it + 1).toByte() }
        val stream = fakeStream(payload)
        val sentinel = 0x7E.toByte()
        val buffer = ByteArray(64) { sentinel }

        val bytesRead = stream.read(buffer, 16, 12)

        assertEquals(12, bytesRead)
        for (i in 0 until 16) {
            assertEquals(sentinel, buffer[i], "Leading byte at index $i was modified")
        }
        assertArrayEquals(payload.copyOfRange(0, 12), buffer.copyOfRange(16, 28))
        for (i in 28 until buffer.size) {
            assertEquals(sentinel, buffer[i], "Trailing byte at index $i was modified")
        }
        stream.close()
    }

    @Test
    fun `zero length read does not consume bytes and invalid bounds throw IndexOutOfBoundsException`() {
        val payload = byteArrayOf(10, 20, 30, 40)
        var readChunkCalls = 0
        val stream = fakeStream(payload, onReadChunk = { readChunkCalls++ })
        val buffer = ByteArray(32)

        assertEquals(0, stream.read(buffer, 0, 0))
        assertEquals(0, readChunkCalls)

        assertThrows(IndexOutOfBoundsException::class.java) { stream.read(buffer, -1, 1) }
        assertThrows(IndexOutOfBoundsException::class.java) { stream.read(buffer, 0, -1) }
        assertThrows(IndexOutOfBoundsException::class.java) { stream.read(buffer, 33, 0) }
        assertThrows(IndexOutOfBoundsException::class.java) { stream.read(buffer, 20, 13) }
        assertThrows(IndexOutOfBoundsException::class.java) { stream.read(buffer, Int.MAX_VALUE, 1) }
        assertThrows(IndexOutOfBoundsException::class.java) { stream.read(buffer, 1, Int.MAX_VALUE) }
        assertEquals(0, readChunkCalls)

        assertEquals(10, stream.read())
        stream.close()
    }

    @Test
    fun `multi-chunk round trip across varying chunk sizes matches payload`() {
        val payload = ByteArray(40_000) { ((it * 17 + 53) and 0xFF).toByte() }
        val chunkSizes = listOf(1, 7, 14, 1024, 8192, 16384, 32768)

        for (chunkSize in chunkSizes) {
            val stream = fakeStream(payload)
            val out = ByteArrayOutputStream(payload.size)
            val chunk = ByteArray(chunkSize)
            while (true) {
                val n = stream.read(chunk, 0, chunkSize)
                if (n == -1) break
                assertTrue(n in 1..chunkSize, "Read returned $n for chunkSize=$chunkSize")
                out.write(chunk, 0, n)
            }
            stream.close()
            assertArrayEquals(payload, out.toByteArray(), "Mismatch for chunkSize=$chunkSize")
        }
    }

    @Test
    fun `single byte read returns unsigned values and minus one on EOF`() {
        val payload = byteArrayOf(
            0xFF.toByte(),
            0x80.toByte(),
            0x00.toByte(),
            0x7F.toByte(),
        )
        val stream = fakeStream(payload)

        assertEquals(255, stream.read())
        assertEquals(128, stream.read())
        assertEquals(0, stream.read())
        assertEquals(127, stream.read())
        assertEquals(-1, stream.read())
        assertEquals(-1, stream.read())
        stream.close()
    }

    @Test
    fun `read after close throws IOException and double close releases once`() {
        val payload = ByteArray(64) { it.toByte() }
        var released = false
        var readAfterRelease = 0
        var releaseCalls = 0
        var onCloseCalls = 0
        val events = mutableListOf<String>()

        val stream = fakeStream(
            payload = payload,
            onReadChunk = {
                if (released) {
                    readAfterRelease++
                }
            },
            onRelease = {
                released = true
                releaseCalls++
                events.add("release")
            },
            onClose = {
                onCloseCalls++
                events.add("onClose")
            },
        )

        assertEquals(0, stream.read())
        stream.close()
        stream.close()

        assertEquals(1, releaseCalls)
        assertEquals(1, onCloseCalls)
        assertEquals(listOf("release", "onClose"), events)

        assertThrows(IOException::class.java) { stream.read() }
        assertThrows(IOException::class.java) { stream.read(ByteArray(16), 0, 16) }
        assertThrows(IOException::class.java) { stream.withLock { 1 } }
        assertEquals(0, readAfterRelease)
    }

    @Test
    fun `mmapLease defers unmap until all active streams release and is idempotent`() {
        var unmapCalls = 0
        val lease = MmapLease { unmapCalls++ }

        val release1 = lease.acquire()
        val release2 = lease.acquire()
        assertNotNull(release1)
        assertNotNull(release2)

        lease.close()
        assertEquals(0, unmapCalls)

        lease.close()
        assertEquals(0, unmapCalls)
        assertNull(lease.acquire())

        release1!!()
        assertEquals(0, unmapCalls)

        // Releasing the same token twice must only decrement once.
        release1()
        assertEquals(0, unmapCalls)

        release2!!()
        assertEquals(1, unmapCalls)

        release2()
        lease.close()
        assertEquals(1, unmapCalls)
    }

    @Test
    fun `mmapLease with no active streams unmaps immediately once on close`() {
        var unmapCalls = 0
        val lease = MmapLease { unmapCalls++ }

        lease.close()
        assertEquals(1, unmapCalls)

        lease.close()
        assertEquals(1, unmapCalls)
        assertNull(lease.acquire())
    }
}
