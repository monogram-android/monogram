package org.monogram.network.http

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.monogram.core.common.AppLog
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.models.Message
import org.monogram.core.models.PeerId
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

fun interface TelegramChunkFetcher {
    suspend fun fetch(
        chatId: PeerId,
        messageId: Int,
        destPath: String,
        offset: Long,
    ): Outcome<String>

    suspend fun fetchExpected(
        chatId: PeerId,
        messageId: Int,
        destPath: String,
        offset: Long,
        expectedCacheKey: String,
    ): Outcome<String> = fetch(chatId, messageId, destPath, offset)
}

/** One aligned 512 KiB part on disk; reads stream from it instead of a heap copy. */
@UnstableApi
class TelegramVideoDataSource private constructor(
    private val message: Message,
    private val directory: File,
    private val fetcher: TelegramChunkFetcher?,
    private val cache: FileCache?,
    private val awaitPart: (suspend (Long) -> Unit)?,
    private val prefetchPart: (suspend (Long) -> Unit)?,
) : BaseDataSource(true) {
    class Factory(
        private val message: Message,
        private val directory: File,
        private val fetcher: TelegramChunkFetcher?,
        private val cache: FileCache? = null,
        private val awaitPart: (suspend (Long) -> Unit)? = null,
        private val prefetchPart: (suspend (Long) -> Unit)? = null,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = TelegramVideoDataSource(message, directory, fetcher, cache, awaitPart, prefetchPart)
    }

    private var uri: Uri? = null
    private var position = 0L
    private var remaining = C.LENGTH_UNSET.toLong()
    private var partOffset = -1L
    private var partLength = 0L
    private var partFile: File? = null
    private var partIsPrefix = false
    private var partHandle: RandomAccessFile? = null
    private var partLease: FileCache.Lease? = null

    private class Request {
        val job = Job()
        val lookahead = LinkedHashMap<Long, Job>()
    }

    @Volatile private var request: Request? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val length = openRange(dataSpec.position, dataSpec.length)
        uri = dataSpec.uri
        transferStarted(dataSpec)
        return length
    }

    internal fun openRange(start: Long, length: Long): Long {
        if (fetcher == null) throw IOException("Media streaming unavailable")
        val size = message.fileSize?.takeIf { it > 0 }
        if (size != null && start > size) throw IOException("Position exceeds media size")
        position = start
        remaining =
            when {
                size != null && length != C.LENGTH_UNSET.toLong() -> {
                    minOf(
                        size - position,
                        length,
                    )
                }

                size != null -> {
                    size - position
                }

                else -> {
                    length
                }
            }
        request?.job?.cancel()
        releasePart()
        request = Request()
        return remaining
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val active = request ?: throw IOException("Media source closed")
        if (!active.job.isActive) throw IOException("Media read cancelled")
        if (partOffset < 0 || position < partOffset || position >= partLength) {
            val aligned = position / PART_SIZE * PART_SIZE
            active.lookahead.remove(aligned)?.let { lookahead ->
                val await = awaitPart
                if (await == null) lookahead.cancel() else runBlocking(active.job) { await(aligned) }
            }
            openPart(aligned, active.job)
            refillLookahead(aligned, active)
        }
        if (position >= partLength) {
            if (remaining > 0) throw IOException("Unexpected end of media")
            return C.RESULT_END_OF_INPUT
        }
        val take = if (remaining < 0) Long.MAX_VALUE else remaining
        val count = minOf(length.toLong(), partLength - position, take).toInt().coerceAtLeast(1)
        val handle = partHandle ?: throw IOException("Media part unavailable")
        handle.seek(position - partOffset)
        val read = handle.read(buffer, offset, count)
        if (read <= 0) {
            if (remaining > 0) throw IOException("Unexpected end of media")
            return C.RESULT_END_OF_INPUT
        }
        position += read
        if (remaining > 0) remaining -= read
        bytesTransferred(read)
        return read
    }

    private fun refillLookahead(aligned: Long, active: Request) {
        val prefetch = prefetchPart ?: return
        val size = message.fileSize?.takeIf { it > 0 } ?: return
        if (partLength - aligned != PART_SIZE) return
        val end = if (remaining < 0) size else minOf(size, position + remaining)
        val scope = CoroutineScope(active.job + Dispatchers.IO)
        val lookahead = active.lookahead
        for (next in streamLookaheadOffsets(aligned, end)) {
            if (next in lookahead) continue
            lookahead[next] = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    ensureActive()
                    prefetch(next)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // The on-demand read can retry a failed prefetch.
                }
            }
        }
    }

    private fun openPart(
        offset: Long,
        active: Job,
    ) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create media buffer")
        releasePart()
        val mediaKey = streamMediaKey(message)
        val key = mediaKey?.let { streamPartKey(it, offset) }
        val acquired = key?.let { cache?.acquire(it) }
        val reused = reusableStreamPrefix(acquired?.file, offset, message.fileSize)
        if (reused == null) acquired?.close() else partLease = acquired
        val file = reused ?: File.createTempFile("video-", ".part", directory)
        partIsPrefix = reused != null
        if (reused != null) {
            AppLog.api("stream", "prefix-hit offset=$offset bytes=${reused.length()}")
        }
        val started = PerfLog.nowMs()
        try {
            if (reused == null) {
                runBlocking(active) {
                    when (
                        val result =
                            checkNotNull(fetcher).fetchExpected(
                                message.id.chatId,
                                message.id.id,
                                file.absolutePath,
                                offset,
                                message.mediaCacheKey
                                    ?: throw IOException("Media identity unavailable"),
                            )
                    ) {
                        is Outcome.Err -> {
                            throw IOException(result.message)
                        }

                        is Outcome.Ok -> {
                            if (File(result.value).canonicalFile != file.canonicalFile) {
                                throw IOException("Unexpected media part path")
                            }
                        }
                    }
                }
            }
            if (!active.isActive) throw IOException("Media read cancelled")
            val length = file.length()
            if (length !in 1L..PART_SIZE) throw IOException("Invalid media part: length=$length offset=$offset")
            if (key != null && message.fileSize?.takeIf { it > 0 } != null && reusableStreamPrefix(
                    file,
                    offset,
                    message.fileSize,
                ) == null
            ) {
                throw IOException("Incomplete media part")
            }
            if (reused == null) RandomAccessFile(file, "rw").use { it.fd.sync() }
            if (!active.isActive) throw IOException("Media read cancelled")
            if (reused == null && key != null && cache != null) {
                try {
                    partLease =
                        cache.publishLeased(
                            key,
                            file,
                            message.id.chatId.value,
                            FileCache.KIND_VIDEOS,
                        )
                } catch (error: FileCache.AdmissionException) {
                    if (error.reason != FileCache.AdmissionFailure.InUse) throw error
                    val concurrent = cache.acquire(key)
                    if (reusableStreamPrefix(concurrent?.file, offset, message.fileSize) != null) {
                        partLease = concurrent
                    } else {
                        concurrent?.close()
                    }
                }
            }
            val published = partLease?.file ?: file
            partIsPrefix = partLease != null
            partFile = published
            if (partIsPrefix && reused == null) file.delete()
            partLength = offset + length
            partHandle = RandomAccessFile(published, "r")
            partOffset = offset
        } catch (e: Exception) {
            partLease?.close()
            partLease = null
            if (reused == null) file.delete()
            partOffset = -1
            throw IOException("Media part unavailable: ${e.message}", e)
        } finally {
            if (PerfLog.isEnabled()) {
                PerfLog.mark("stream:part", PerfLog.nowMs() - started, "offset=$offset")
            }
        }
    }

    private fun releasePart() {
        runCatching { partHandle?.close() }
        partHandle = null
        partLease?.close()
        partLease = null
        if (!partIsPrefix) runCatching { partFile?.delete() }
        partFile = null
        cache?.trimIfNeeded()
        partIsPrefix = false
        partLength = 0L
        partOffset = -1
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        request?.job?.cancel()
        request = null
        releasePart()
        if (uri != null) {
            uri = null
            transferEnded()
        }
    }

    companion object {
        const val PART_SIZE = 512 * 1024L
    }
}

internal fun streamLookaheadOffsets(aligned: Long, endExclusive: Long): List<Long> {
    val part = TelegramVideoDataSource.PART_SIZE
    val count = ((endExclusive - aligned - 1) / part).coerceIn(0, 4).toInt()
    return List(count) { aligned + (it + 1) * part }
}
