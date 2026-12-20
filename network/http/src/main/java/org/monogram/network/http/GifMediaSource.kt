package org.monogram.network.http

import android.media.MediaDataSource
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.monogram.core.common.Outcome

class GifMediaSource internal constructor(
    private val size: Long,
    private val partSize: Long,
    private val fetchPart: suspend (Long) -> Outcome<FileCache.Lease>,
) : MediaDataSource() {
    private val job = Job()
    private val parts = LinkedHashMap<Long, Part>(2, 0.75f, true)

    private class Part(val lease: FileCache.Lease, val file: RandomAccessFile) {
        fun close() {
            try {
                file.close()
            } finally {
                lease.close()
            }
        }
    }

    override fun getSize(): Long = size

    fun cancel() = job.cancel()

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (!job.isActive || position < 0L || position >= this.size) return -1
        val start = position - position % partSize
        val part = parts[start] ?: openPart(start).also {
            parts[start] = it
            if (parts.size > 2) {
                val oldest = parts.entries.iterator()
                oldest.next().value.close()
                oldest.remove()
            }
        }
        val at = position - start
        part.file.seek(at)
        return part.file.read(buffer, offset, minOf(size.toLong(), part.file.length() - at).toInt())
    }

    private fun openPart(offset: Long): Part {
        val result = try {
            runBlocking(job) { withTimeout(12_000L) { fetchPart(offset) } }
        } catch (cancelled: CancellationException) {
            throw IOException("GIF range cancelled", cancelled)
        }
        val lease = when (result) {
            is Outcome.Ok -> result.value
            is Outcome.Err -> throw IOException("GIF range unavailable")
        }
        return try {
            Part(lease, RandomAccessFile(lease.file, "r"))
        } catch (error: IOException) {
            lease.close()
            throw error
        }
    }

    override fun close() {
        cancel()
        synchronized(this) {
            parts.values.forEach { it.close() }
            parts.clear()
        }
    }
}
