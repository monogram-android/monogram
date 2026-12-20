package org.monogram.feature.dialog

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.models.CompactJson
import org.monogram.core.models.NotifyDefaults
import org.monogram.core.models.ReactionChoice
import org.monogram.core.models.SavedGif
import org.monogram.core.models.StickerPack
import org.monogram.network.bridge.MtprotoClient
import java.util.WeakHashMap

internal data class StickerCatalogSnapshot(
    val hash: Long,
    val sets: List<StickerPack>,
)

internal object StickerCatalogMemory : StickerCatalogCache()

internal open class StickerCatalogCache {
    @Volatile
    private var stickers: StickerCatalogSnapshot? = null

    @Volatile
    private var emojis: StickerCatalogSnapshot? = null

    @Volatile
    private var stickersLive = false

    @Volatile
    private var emojisLive = false

    @Synchronized
    fun get(emoji: Boolean): StickerCatalogSnapshot? = if (emoji) emojis else stickers

    @Synchronized
    fun isLive(emoji: Boolean): Boolean = if (emoji) emojisLive else stickersLive

    @Synchronized
    fun markLive(emoji: Boolean) {
        if (emoji) emojisLive = true else stickersLive = true
    }

    @Synchronized
    fun put(
        emoji: Boolean,
        snapshot: StickerCatalogSnapshot,
    ) {
        if (emoji) emojis = snapshot else stickers = snapshot
    }

    @Synchronized
    fun clear() {
        stickers = null
        emojis = null
        stickersLive = false
        emojisLive = false
    }
}

internal const val STICKER_PACK_CAP = 24

internal object StickerPackMemory : StickerPackCache()

internal open class StickerPackCache {
    private val packs = object : LinkedHashMap<Long, StickerPack>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, StickerPack>?) =
            size > STICKER_PACK_CAP
    }
    private val nativeReady = HashSet<Long>()
    private var evicted: Long? = null

    @Synchronized
    fun get(id: Long): StickerPack? = packs[id]

    @Synchronized
    fun put(pack: StickerPack): Long? {
        evicted = null
        val eldest = packs.entries.firstOrNull()?.key
        packs[pack.id] = pack
        val dropped = if (eldest != null && eldest != pack.id && eldest !in packs) eldest else null
        if (dropped != null) nativeReady.remove(dropped)
        evicted = dropped
        return dropped
    }

    /** True after this process has indexed the pack documents in the native client. */
    @Synchronized
    fun isNativeReady(id: Long): Boolean = id in nativeReady

    @Synchronized
    fun markNativeReady(id: Long) {
        nativeReady.add(id)
    }

    @Synchronized
    fun snapshot(): Map<Long, StickerPack> = packs.toMap()

    @Synchronized
    fun clear() {
        packs.clear()
        nativeReady.clear()
    }
}

internal object SavedGifMemory : SavedGifCache()

internal open class SavedGifCache {
    @Volatile
    private var gifs: List<SavedGif>? = null

    @Volatile
    private var live = false

    @Synchronized
    fun get(): List<SavedGif>? = gifs

    @Synchronized
    fun isLive(): Boolean = live

    @Synchronized
    fun markLive() {
        live = true
    }

    @Synchronized
    fun put(value: List<SavedGif>) {
        gifs = value
    }

    @Synchronized
    fun clear() {
        gifs = null
        live = false
    }
}

internal class DialogMemory(
    val catalogs: StickerCatalogCache = StickerCatalogCache(),
    val packs: StickerPackCache = StickerPackCache(),
    val gifs: SavedGifCache = SavedGifCache(),
    val pins: PinnedBarCache = PinnedBarCache(),
    val tags: SenderTagCache = SenderTagCache(),
    val topics: TopicListCache = TopicListCache(),
    val cacheAccountGlobals: Boolean = true,
) {
    @Volatile
    var notifyDefaults: NotifyDefaults? = null

    @Volatile
    var recentReactions: List<ReactionChoice>? = null

    companion object {
        val legacy = DialogMemory(
            StickerCatalogMemory,
            StickerPackMemory,
            SavedGifMemory,
            PinnedBarMemory,
            SenderTagMemory,
            TopicListMemory,
            cacheAccountGlobals = false,
        )
        private val accounts = WeakHashMap<MtprotoClient, DialogMemory>()

        @Synchronized
        fun forClient(client: MtprotoClient): DialogMemory =
            accounts.getOrPut(client) { DialogMemory() }

        @Synchronized
        fun remove(client: MtprotoClient) {
            accounts.remove(client)
        }
    }
}

fun clearDialogMemory(client: MtprotoClient) {
    DialogMemory.remove(client)
}

internal object PickerDisk {
    private const val KEY_STICKERS = "picker.stickers"
    private const val KEY_EMOJIS = "picker.emojis"
    private const val KEY_GIFS = "picker.gifs"
    private const val KEY_PACK_PREFIX = "picker.pack."

    suspend fun readCatalog(
        store: SessionMetadataStore,
        emoji: Boolean,
    ): StickerCatalogSnapshot? {
        val raw = store.readMeta(if (emoji) KEY_EMOJIS else KEY_STICKERS) ?: return null
        return runCatching { decodeCatalog(raw) }.getOrNull()
    }

    suspend fun writeCatalog(
        store: SessionMetadataStore,
        emoji: Boolean,
        snapshot: StickerCatalogSnapshot,
    ) {
        store.writeMeta(if (emoji) KEY_EMOJIS else KEY_STICKERS, encodeCatalog(snapshot))
    }

    suspend fun readPack(
        store: SessionMetadataStore,
        id: Long,
    ): StickerPack? {
        val raw = store.readMeta(KEY_PACK_PREFIX + id) ?: return null
        return runCatching {
            (CompactJson.parse(raw) as? Map<*, *>)?.toPack()
        }.getOrNull()
    }

    suspend fun writePack(
        store: SessionMetadataStore,
        pack: StickerPack,
    ) {
        store.writeMeta(KEY_PACK_PREFIX + pack.id, encodePack(pack))
    }

    suspend fun deletePack(
        store: SessionMetadataStore,
        id: Long,
    ) {
        store.deleteMeta(KEY_PACK_PREFIX + id)
    }

    suspend fun readGifs(store: SessionMetadataStore): List<SavedGif>? {
        val raw = store.readMeta(KEY_GIFS) ?: return null
        return runCatching { decodeGifs(raw) }.getOrNull()
    }

    suspend fun writeGifs(
        store: SessionMetadataStore,
        gifs: List<SavedGif>,
    ) {
        store.writeMeta(KEY_GIFS, encodeGifs(gifs))
    }

    internal fun encodeCatalog(snapshot: StickerCatalogSnapshot): String = Json.encodeToString(
        StoredStickerCatalog(snapshot.hash, snapshot.sets.map { it.toStoredPack() }),
    )

    internal fun decodeCatalog(raw: String): StickerCatalogSnapshot {
        val json = CompactJson.parse(raw) as? Map<*, *> ?: error("catalog")
        val sets = json["sets"] as? List<*> ?: emptyList<Any?>()
        return StickerCatalogSnapshot(
            hash = json.long("hash"),
            sets = sets.mapNotNull { (it as? Map<*, *>)?.toPack() },
        )
    }

    internal fun encodeGifs(gifs: List<SavedGif>): String = Json.encodeToString(
        StoredGifs(gifs.map { StoredGif(it.documentId, it.cacheKey, it.thumbCacheKey, it.width, it.height, it.size) }),
    )

    internal fun decodeGifs(raw: String): List<SavedGif> {
        val json = CompactJson.parse(raw) as? Map<*, *> ?: return emptyList()
        val rows = json["gifs"] as? List<*> ?: return emptyList()
        return rows.mapNotNull { row ->
            val map = row as? Map<*, *> ?: return@mapNotNull null
            SavedGif(
                documentId = map.long("documentId"),
                cacheKey = map.string("cacheKey"),
                thumbCacheKey = map.string("thumbCacheKey").takeIf { it.isNotBlank() },
                width = map.long("width").takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt(),
                height = map.long("height").takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt(),
                size = map.long("size").takeIf { it > 0 },
            )
        }
    }

    private fun encodePack(pack: StickerPack): String = Json.encodeToString(pack.toStoredPack())

    private fun StickerPack.toStoredPack(): StoredStickerPack = StoredStickerPack(
        id = id,
        title = title,
        shortName = shortName,
        count = count,
        isEmoji = isEmoji,
        accessHash = accessHash,
        previewDocumentIds = previewDocumentIds,
    )

    @Serializable
    private data class StoredStickerCatalog(
        val hash: Long,
        val sets: List<StoredStickerPack>,
    )

    @Serializable
    private data class StoredStickerPack(
        val id: Long,
        val title: String,
        val shortName: String,
        val count: Int,
        val isEmoji: Boolean,
        val accessHash: Long,
        val previewDocumentIds: List<Long>,
    )

    @Serializable
    private data class StoredGifs(val gifs: List<StoredGif>)

    @Serializable
    private data class StoredGif(
        val documentId: Long,
        val cacheKey: String,
        val thumbCacheKey: String? = null,
        val width: Int? = null,
        val height: Int? = null,
        val size: Long? = null,
    )

    private fun Map<*, *>.toPack(): StickerPack {
        val ids = this["previewDocumentIds"] as? List<*> ?: emptyList<Any?>()
        return StickerPack(
            id = long("id"),
            title = string("title"),
            shortName = string("shortName"),
            count = long("count").toInt(),
            isEmoji = this["isEmoji"] as? Boolean ?: false,
            previewDocumentIds = ids.mapNotNull { (it as? Number)?.toLong() },
            accessHash = long("accessHash"),
        )
    }

    private fun Map<*, *>.long(key: String): Long = (this[key] as? Number)?.toLong() ?: 0L

    private fun Map<*, *>.string(key: String): String = this[key] as? String ?: ""
}

/** Fill process memory from disk so the first picker frame can reuse a snapshot. */
internal fun warmPickerMemory(
    sessionStore: SessionMetadataStore?,
    memory: DialogMemory = DialogMemory.legacy,
) {
    if (sessionStore == null) return
    if (memory.catalogs.get(false) != null && memory.catalogs.get(true) != null && memory.gifs.get() != null) {
        return
    }
    runBlocking {
        if (memory.catalogs.get(false) == null) {
            PickerDisk.readCatalog(sessionStore, false)?.let { memory.catalogs.put(false, it) }
        }
        if (memory.catalogs.get(true) == null) {
            PickerDisk.readCatalog(sessionStore, true)?.let { memory.catalogs.put(true, it) }
        }
        if (memory.gifs.get() == null) {
            PickerDisk.readGifs(sessionStore)?.let { memory.gifs.put(it) }
        }
    }
}
