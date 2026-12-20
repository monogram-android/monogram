package org.monogram.core.models

import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

@Serializable
data class MessageReaction(
    @SerialName("e")
    val emoticon: String? = null,
    @SerialName("d")
    val documentId: Long? = null,
    @SerialName("c")
    val count: Int,
    @Required
    @SerialName("me")
    val chosen: Boolean = false,
)

data class SavedGif(
    val documentId: Long,
    val cacheKey: String,
    val thumbCacheKey: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val size: Long? = null,
)

data class DiscussionRef(
    val chatId: PeerId,
    val messageId: Int,
)

data class ReactionChoice(
    val emoticon: String = "",
    val documentId: Long = 0L,
)

val DEFAULT_QUICK_REACTIONS = listOf("👍", "❤", "🔥", "🥰", "👏", "😁", "🤔", "🎉")

fun reactionPickerChoices(
    recent: List<ReactionChoice>,
    fallbackEmoticons: List<String> = DEFAULT_QUICK_REACTIONS,
): List<ReactionChoice> {
    val seen = mutableSetOf<String>()
    val out = ArrayList<ReactionChoice>()
    fun add(choice: ReactionChoice) {
        if (choice.emoticon.isBlank() && choice.documentId == 0L) return
        val key = if (choice.documentId != 0L) "d:${choice.documentId}" else "e:${choice.emoticon}"
        if (seen.add(key)) out += choice
    }
    recent.forEach(::add)
    if (out.isEmpty()) {
        fallbackEmoticons.forEach { add(ReactionChoice(emoticon = it)) }
    }
    return out
}

fun encodeReactionsJson(rows: List<MessageReaction>): String =
    Json.encodeToString(rows)

fun toggleChosenReaction(raw: String?, emoticon: String, documentId: Long): String {
    val rows = parseReactionsJson(raw).toMutableList()
    val index = rows.indexOfFirst { row ->
        if (documentId != 0L) row.documentId == documentId else row.emoticon == emoticon
    }
    if (index >= 0) {
        val row = rows[index]
        if (row.chosen) {
            val next = row.count - 1
            if (next <= 0) rows.removeAt(index) else rows[index] = row.copy(count = next, chosen = false)
        } else {
            rows[index] = row.copy(count = row.count + 1, chosen = true)
        }
    } else {
        rows += MessageReaction(
            emoticon = emoticon.takeIf { it.isNotBlank() },
            documentId = documentId.takeIf { it != 0L },
            count = 1,
            chosen = true,
        )
    }
    return encodeReactionsJson(rows)
}

fun parseReactionsJson(raw: String?): List<MessageReaction> {
    if (raw.isNullOrBlank()) return emptyList()
    val rows = try {
        Json.parseToJsonElement(raw) as? JsonArray
    } catch (_: IllegalArgumentException) {
        null
    } ?: return emptyList()
    return rows.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val emoji = (obj["e"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val document = (obj["d"] as? JsonPrimitive)?.longOrNull
        val count = (obj["c"] as? JsonPrimitive)?.intOrNull ?: 0
        val chosen = (obj["me"] as? JsonPrimitive)?.booleanOrNull == true
        if (emoji == null && document == null) return@mapNotNull null
        MessageReaction(
            emoticon = emoji,
            documentId = document,
            count = count,
            chosen = chosen,
        )
    }
}
