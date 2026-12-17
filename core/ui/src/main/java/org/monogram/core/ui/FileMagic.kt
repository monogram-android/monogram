package org.monogram.core.ui

import java.io.File
import java.util.Collections

fun gzipFile(file: File?): Boolean {
    val header = fileHeader(file, 2) ?: return false
    return header.size >= 2 && header[0] == 0x1f.toByte() && header[1] == 0x8b.toByte()
}

fun webmFile(file: File?): Boolean {
    val header = fileHeader(file, 4) ?: return false
    return header.size >= 4 &&
        header[0] == 0x1a.toByte() &&
        header[1] == 0x45.toByte() &&
        header[2] == 0xdf.toByte() &&
        header[3] == 0xa3.toByte()
}

fun videoFile(file: File?): Boolean = webmFile(file) || mp4File(file)

fun mp4File(file: File?): Boolean {
    val header = fileHeader(file, 12) ?: return false
    if (header.size < 8) return false
    val ascii = header.toString(Charsets.ISO_8859_1)
    return ascii.contains("ftyp")
}

private data class HeaderCacheEntry(
    val length: Long,
    val lastModified: Long,
    val header: ByteArray,
)

data class FileRenderMeta(
    val file: File,
    val path: String,
    val length: Long,
    val lastModified: Long,
    val isVideo: Boolean,
    val isGzip: Boolean,
)

private val headerCache = Collections.synchronizedMap(
    object : LinkedHashMap<String, HeaderCacheEntry>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HeaderCacheEntry>?): Boolean =
            size > 256
    },
)

private val renderMetaCache = Collections.synchronizedMap(
    object : LinkedHashMap<String, FileRenderMeta>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FileRenderMeta>?): Boolean =
            size > 512
    },
)

fun peekCachedFileRenderMeta(file: File?): FileRenderMeta? =
    file?.absolutePath?.let(renderMetaCache::get)

fun resolveFileRenderMeta(file: File?): FileRenderMeta? {
    if (file == null || !file.isFile) return null
    val length = file.length()
    if (length <= 0L) return null
    val lastModified = file.lastModified()
    val path = file.absolutePath
    renderMetaCache[path]?.let { cached ->
        if (cached.length == length && cached.lastModified == lastModified) {
            return cached
        }
    }
    val header = cachedFileHeaderWithMeta(file, path, length, lastModified, 12)
    val isGzip = header != null && header.size >= 2 && header[0] == 0x1f.toByte() && header[1] == 0x8b.toByte()
    val isWebm = header != null && header.size >= 4 &&
        header[0] == 0x1a.toByte() &&
        header[1] == 0x45.toByte() &&
        header[2] == 0xdf.toByte() &&
        header[3] == 0xa3.toByte()
    val isMp4 = !isWebm && header != null && header.size >= 8 &&
        header.toString(Charsets.ISO_8859_1).contains("ftyp")
    return FileRenderMeta(
        file = file,
        path = path,
        length = length,
        lastModified = lastModified,
        isVideo = isWebm || isMp4,
        isGzip = isGzip,
    ).also { renderMetaCache[path] = it }
}

private fun cachedFileHeaderWithMeta(
    file: File,
    path: String,
    length: Long,
    lastModified: Long,
    n: Int,
): ByteArray? {
    headerCache[path]?.let { cached ->
        if (cached.length == length && cached.lastModified == lastModified) {
            return cached.header.copyOf(minOf(n, cached.header.size))
        }
    }
    return runCatching {
        file.inputStream().use { stream ->
            val header = ByteArray(12)
            val read = stream.read(header)
            if (read <= 0) null else header.copyOf(read)
        }
    }.getOrNull()?.also { header ->
        headerCache[path] = HeaderCacheEntry(length, lastModified, header)
    }?.let { header ->
        header.copyOf(minOf(n, header.size))
    }
}

fun cachedFileHeader(file: File?, n: Int): ByteArray? {
    if (file == null || n <= 0 || !file.isFile) return null
    return cachedFileHeaderWithMeta(file, file.absolutePath, file.length(), file.lastModified(), n)
}

private fun fileHeader(file: File?, n: Int): ByteArray? = cachedFileHeader(file, n)
