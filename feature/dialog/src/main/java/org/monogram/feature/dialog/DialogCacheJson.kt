package org.monogram.feature.dialog

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.monogram.core.models.CompactJson
import org.monogram.core.models.ForumTopic
import org.monogram.core.models.PeerId

internal fun encodeSenderTags(tags: Map<PeerId, String>): String =
    Json.encodeToString(tags.mapKeys { (id, _) -> id.value })

internal fun parseSenderTags(raw: String?): Map<PeerId, String> {
    val obj = CompactJson.parse(raw.orEmpty()) as? Map<*, *> ?: return emptyMap()
    val out = LinkedHashMap<PeerId, String>()
    obj.forEach { (key, value) ->
        val id = key.toString().toLongOrNull() ?: return@forEach
        val tag = value as? String ?: return@forEach
        if (tag.isNotEmpty()) out[PeerId(id)] = tag
    }
    return out
}

internal fun encodeForumTopics(topics: List<ForumTopic>): String =
    Json.encodeToString(topics.map(::CachedForumTopic))

@Serializable
private data class CachedForumTopic(
    val id: Int,
    val title: String,
    val iconColor: Int,
    val iconEmojiId: Long? = null,
    @SerialName("top") val topMessageId: Int,
    @SerialName("topDate") val topMessageDate: Int = 0,
    val date: Int,
    @SerialName("unread") val unreadCount: Int,
    @SerialName("mentions") val unreadMentionsCount: Int,
    @SerialName("reactions") val unreadReactionsCount: Int,
    @SerialName("readInbox") val readInboxMaxId: Int,
    val pinned: Boolean = false,
    val closed: Boolean = false,
    val hidden: Boolean = false,
    val short: Boolean = false,
    val deleted: Boolean = false,
    @SerialName("preview") val lastMessagePreview: String? = null,
) {
    constructor(topic: ForumTopic) : this(
        id = topic.id,
        title = topic.title,
        iconColor = topic.iconColor,
        iconEmojiId = topic.iconEmojiId,
        topMessageId = topic.topMessageId,
        topMessageDate = topic.topMessageDate,
        date = topic.date,
        unreadCount = topic.unreadCount,
        unreadMentionsCount = topic.unreadMentionsCount,
        unreadReactionsCount = topic.unreadReactionsCount,
        readInboxMaxId = topic.readInboxMaxId,
        pinned = topic.pinned,
        closed = topic.closed,
        hidden = topic.hidden,
        short = topic.short,
        deleted = topic.deleted,
        lastMessagePreview = topic.lastMessagePreview?.takeIf { it.isNotEmpty() },
    )
}

internal fun parseForumTopics(raw: String?): List<ForumTopic> {
    val rows = CompactJson.parse(raw.orEmpty()) as? List<*> ?: return emptyList()
    return rows.mapNotNull { row ->
        val obj = row as? Map<*, *> ?: return@mapNotNull null
        val id = obj.jsonInt("id") ?: return@mapNotNull null
        ForumTopic(
            id = id,
            title = obj["title"] as? String ?: "",
            iconColor = obj.jsonInt("iconColor") ?: 0,
            iconEmojiId = obj.jsonLong("iconEmojiId"),
            topMessageId = obj.jsonInt("top") ?: 0,
            topMessageDate = obj.jsonInt("topDate") ?: 0,
            date = obj.jsonInt("date") ?: 0,
            unreadCount = obj.jsonInt("unread") ?: 0,
            unreadMentionsCount = obj.jsonInt("mentions") ?: 0,
            unreadReactionsCount = obj.jsonInt("reactions") ?: 0,
            readInboxMaxId = obj.jsonInt("readInbox") ?: 0,
            pinned = obj["pinned"] == true,
            closed = obj["closed"] == true,
            hidden = obj["hidden"] == true,
            short = obj["short"] == true,
            deleted = obj["deleted"] == true,
            lastMessagePreview = obj["preview"] as? String,
        )
    }
}

private fun Map<*, *>.jsonInt(key: String): Int? =
    when (val value = this[key]) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull()
        else -> null
    }

private fun Map<*, *>.jsonLong(key: String): Long? =
    when (val value = this[key]) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull()
        else -> null
    }
