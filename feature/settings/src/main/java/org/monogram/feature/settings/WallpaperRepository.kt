package org.monogram.feature.settings

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import org.monogram.core.common.Outcome
import org.monogram.core.models.Wallpaper
import org.monogram.core.models.WallpaperCatalog
import org.monogram.network.bridge.MtprotoClient

internal interface WallpaperSource {
    suspend fun cachedCatalog(): WallpaperCatalog?
    suspend fun refresh(hash: Long): Outcome<WallpaperCatalog>
    suspend fun preview(wallpaper: Wallpaper): Outcome<File>
}

internal class WallpaperRepository(private val directory: File, private val client: MtprotoClient) : WallpaperSource {
    override suspend fun cachedCatalog(): WallpaperCatalog? = withContext(Dispatchers.IO) {
        val file = File(directory, "catalog.json")
        if (!file.isFile || file.length() > 2 * 1024 * 1024) return@withContext null
        runCatching {
            val stored = wallpaperCatalogJson.decodeFromString<StoredWallpaperCatalog>(file.readText())
            WallpaperCatalog(stored.hash, false, stored.wallpapers.map { it.toWallpaper() })
        }.getOrNull()
    }

    override suspend fun refresh(hash: Long): Outcome<WallpaperCatalog> {
        val result = client.getWallpapers(hash)
        if (result is Outcome.Ok && !result.value.notModified) withContext(Dispatchers.IO) {
            // A disk-cache failure must not discard a successfully fetched catalog.
            runCatching {
                directory.mkdirs()
                val json = wallpaperCatalogJson.encodeToString(
                    StoredWallpaperCatalog(result.value.hash, result.value.wallpapers.map(::StoredWallpaper))
                )
                val temp = File(directory, "catalog.tmp")
                try {
                    temp.writeText(json)
                    temp.renameTo(File(directory, "catalog.json"))
                } finally { temp.delete() }
            }
        }
        return result
    }

    override suspend fun preview(wallpaper: Wallpaper): Outcome<File> = withContext(Dispatchers.IO) {
        directory.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(encodePreviewKey(wallpaper).toString().toByteArray()).joinToString("") { "%02x".format(it) }
        val image = File(directory, "$digest.jpg")
        if (image.isFile && image.length() > 0) return@withContext Outcome.Ok(image)
        val document = if (wallpaper.documentId != null) File(directory, "$digest.document") else null
        try {
            if (document != null && !document.isFile) {
                when (val result = client.downloadWallpaper(wallpaper, document.absolutePath)) {
                    is Outcome.Err -> return@withContext result
                    is Outcome.Ok -> Unit
                }
            }
            renderWallpaper(wallpaper, document, image)
            Outcome.Ok(image)
        } finally {
            document?.delete()
        }
    }
}

// Preview filenames depend on Android JSONObject field order and escaping.
private fun encodePreviewKey(w: Wallpaper) = JSONObject()
    .put("id", w.id).put("hash", w.accessHash).put("slug", w.slug)
    .put("pattern", w.pattern).put("dark", w.dark).put("mime", w.mimeType)
    .put("document", w.documentId ?: JSONObject.NULL).put("colors", JSONArray(w.colors))
    .put("intensity", w.intensity ?: JSONObject.NULL).put("rotation", w.rotation)
    .put("blur", w.blur).put("motion", w.motion)

private val wallpaperCatalogJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

@Serializable
private data class StoredWallpaperCatalog(
    val hash: Long,
    val wallpapers: List<StoredWallpaper>,
)

@Serializable
private data class StoredWallpaper(
    val id: Long,
    @SerialName("hash") val accessHash: Long,
    val slug: String,
    val pattern: Boolean,
    val dark: Boolean,
    @SerialName("mime") val mimeType: String,
    @SerialName("document") val documentId: Long? = null,
    val colors: List<Int>,
    val intensity: Int? = null,
    val rotation: Int,
    val blur: Boolean,
    val motion: Boolean,
) {
    constructor(w: Wallpaper) : this(
        w.id, w.accessHash, w.slug, w.pattern, w.dark, w.mimeType,
        w.documentId, w.colors, w.intensity, w.rotation, w.blur, w.motion,
    )

    fun toWallpaper() = Wallpaper(
        id, accessHash, slug, pattern, dark, mimeType,
        documentId, colors, intensity, rotation, blur, motion,
    )
}
