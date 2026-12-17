package org.monogram.core.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

data class ChecklistItem(
    val id: Int,
    val text: String,
    val done: Boolean = false,
    val completedBy: Long? = null,
    val completedAt: Long? = null,
    val entities: List<TextEntity> = emptyList(),
)

data class Checklist(
    val title: String,
    val othersCanAppend: Boolean = false,
    val othersCanComplete: Boolean = false,
    val items: List<ChecklistItem> = emptyList(),
    val entities: List<TextEntity> = emptyList(),
)

@Serializable
private data class ChecklistPayload(
    @SerialName("t") val title: String,
    @SerialName("e") val entities: String? = null,
    @SerialName("a") val othersCanAppend: Boolean = false,
    @SerialName("c") val othersCanComplete: Boolean = false,
    @SerialName("i") val items: List<ChecklistItemPayload>,
)

@Serializable
private data class ChecklistItemPayload(
    val id: Int,
    @SerialName("t") val text: String,
    @SerialName("e") val entities: String? = null,
    @SerialName("d") val done: Int = 0,
    @SerialName("by") val completedBy: Long? = null,
    @SerialName("at") val completedAt: Long? = null,
)

object Checklists {
    fun parse(raw: String?): Checklist? {
        if (raw.isNullOrBlank()) return null
        val root = CompactJson.parse(raw) as? Map<*, *> ?: return null
        val title = root["t"] as? String ?: return null
        val items = (root["i"] as? List<*>)?.mapNotNull { item ->
            val obj = item as? Map<*, *> ?: return@mapNotNull null
            val id = (obj["id"] as? Number)?.toInt() ?: return@mapNotNull null
            val text = obj["t"] as? String ?: return@mapNotNull null
            ChecklistItem(
                id = id,
                text = text,
                done = (obj["d"] as? Number)?.toInt() == 1 || obj["d"] == true,
                completedBy = (obj["by"] as? Number)?.toLong()?.takeIf { it != 0L },
                completedAt = (obj["at"] as? Number)?.toLong()?.takeIf { it != 0L },
                entities = TextEntities.parse(obj["e"] as? String),
            )
        }.orEmpty()
        return Checklist(
            title = title,
            othersCanAppend = root["a"] == true,
            othersCanComplete = root["c"] == true,
            items = items,
            entities = TextEntities.parse(root["e"] as? String),
        )
    }

    fun serialize(checklist: Checklist?): String? {
        if (checklist == null) return null
        return Json.encodeToString(
            ChecklistPayload(
                title = checklist.title,
                entities = TextEntities.serialize(checklist.entities),
                othersCanAppend = checklist.othersCanAppend,
                othersCanComplete = checklist.othersCanComplete,
                items = checklist.items.map { item ->
                    ChecklistItemPayload(
                        id = item.id,
                        text = item.text,
                        entities = TextEntities.serialize(item.entities),
                        done = if (item.done) 1 else 0,
                        completedBy = item.completedBy,
                        completedAt = item.completedAt,
                    )
                },
            ),
        )
    }
}
