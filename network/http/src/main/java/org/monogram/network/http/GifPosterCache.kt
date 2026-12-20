package org.monogram.network.http

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

class GifPosterCache internal constructor(directory: File) {
    private val disk = FileCache(directory, maxBytes = 30L * 1024 * 1024, maintainOnInit = false)
    private val ram = LinkedHashMap<String, Bitmap>(32, 0.75f, true)
    private var bytesInRam = 0
    private val epoch = MutableStateFlow(0L)
    val generation = epoch.asStateFlow()

    fun cached(key: String): Bitmap? = synchronized(ram) { ram[key] }

    private fun remember(key: String, bitmap: Bitmap) {
        synchronized(ram) {
            bytesInRam -= ram.put(key, bitmap)?.allocationByteCount ?: 0
            bytesInRam += bitmap.allocationByteCount
            while (bytesInRam > 16 * 1024 * 1024) {
                val oldest = ram.entries.iterator()
                bytesInRam -= oldest.next().value.allocationByteCount
                oldest.remove()
            }
        }
    }

    suspend fun read(key: String, generation: Long): Bitmap? = cached(key) ?: withContext(Dispatchers.IO) {
        val bitmap = disk.acquire(key)?.use { BitmapFactory.decodeFile(it.file.absolutePath) }
        synchronized(this@GifPosterCache) {
            if (epoch.value != generation) null
            else bitmap?.also { remember(key, it) }
        }
    }

    @Suppress("DEPRECATION")
    suspend fun write(key: String, generation: Long, bitmap: Bitmap) = withContext(Dispatchers.IO) {
        val bytes = ByteArrayOutputStream()
        val compressed = bitmap.compress(Bitmap.CompressFormat.WEBP, 80, bytes)
        synchronized(this@GifPosterCache) {
            if (epoch.value != generation) return@synchronized
            remember(key, bitmap)
            if (compressed) runCatching { disk.put(key, bytes.toByteArray()) }
        }
    }

    @Synchronized
    internal fun clear(): Long {
        epoch.value += 1
        synchronized(ram) {
            ram.clear()
            bytesInRam = 0
        }
        return disk.clear()
    }
}
