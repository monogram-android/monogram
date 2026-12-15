package org.monogram.core.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json

@Serializable
data class ProfileExtra(
    val phone: String? = null,
    @SerialName("members")
    val membersCount: Int? = null,
    @SerialName("online")
    val onlineCount: Int? = null,
    @SerialName("common")
    val commonChatsCount: Int? = null,
    @SerialName("bot")
    val isBot: Boolean = false,
    @SerialName("verified")
    val isVerified: Boolean = false,
    @SerialName("scam")
    val isScam: Boolean = false,
    @SerialName("premium")
    val isPremium: Boolean = false,
    @SerialName("emoji")
    val emojiStatusDocumentId: Long? = null,
    /** `null` = unknown (not a channel or not fetched). */
    @SerialName("participants")
    val canViewParticipants: Boolean? = null,
    /** `userFull.blocked`: this account blocked the user. */
    @SerialName("blocked")
    val blockedByMe: Boolean = false,
    @Transient
    val chatAccess: ChatAccess? = null,
)

object ProfileExtras {
    fun fromProfile(profile: Profile): ProfileExtra = ProfileExtra(
        phone = profile.phone,
        membersCount = profile.membersCount,
        onlineCount = profile.onlineCount,
        commonChatsCount = profile.commonChatsCount,
        isBot = profile.isBot,
        isVerified = profile.isVerified,
        isScam = profile.isScam,
        isPremium = profile.isPremium,
        emojiStatusDocumentId = profile.emojiStatusDocumentId,
        canViewParticipants = profile.canViewParticipants,
        blockedByMe = profile.blockedByMe,
    )

    fun applyTo(profile: Profile, extra: ProfileExtra): Profile = profile.copy(
        phone = extra.phone ?: profile.phone,
        membersCount = extra.membersCount ?: profile.membersCount,
        onlineCount = extra.onlineCount ?: profile.onlineCount,
        commonChatsCount = extra.commonChatsCount ?: profile.commonChatsCount,
        isBot = extra.isBot,
        isVerified = extra.isVerified,
        isScam = extra.isScam,
        isPremium = extra.isPremium,
        emojiStatusDocumentId = extra.emojiStatusDocumentId ?: profile.emojiStatusDocumentId,
        canViewParticipants = extra.canViewParticipants ?: profile.canViewParticipants,
        blockedByMe = extra.blockedByMe,
    )

    /** Full getProfile row: booleans from incoming, nullable fields keep prior when omitted. */
    fun mergeFull(prior: ProfileExtra, incoming: ProfileExtra): ProfileExtra = ProfileExtra(
        phone = incoming.phone ?: prior.phone,
        membersCount = incoming.membersCount ?: prior.membersCount,
        onlineCount = incoming.onlineCount ?: prior.onlineCount,
        commonChatsCount = incoming.commonChatsCount ?: prior.commonChatsCount,
        isBot = incoming.isBot,
        isVerified = incoming.isVerified,
        isScam = incoming.isScam,
        isPremium = incoming.isPremium,
        emojiStatusDocumentId = incoming.emojiStatusDocumentId ?: prior.emojiStatusDocumentId,
        canViewParticipants = incoming.canViewParticipants ?: prior.canViewParticipants,
        blockedByMe = incoming.blockedByMe,
    )

    fun serialize(extra: ProfileExtra): String? {
        val value = extra.copy(
            phone = extra.phone?.takeIf { it.isNotBlank() },
            membersCount = extra.membersCount?.takeIf { it > 0 },
            onlineCount = extra.onlineCount?.takeIf { it > 0 },
            commonChatsCount = extra.commonChatsCount?.takeIf { it > 0 },
            chatAccess = null,
        )
        return value.takeUnless { it == ProfileExtra() }?.let { Json.encodeToString(it) }
    }

    fun parse(json: String?): ProfileExtra {
        if (json.isNullOrBlank()) return ProfileExtra()
        val root = CompactJson.parse(json) as? Map<*, *> ?: return ProfileExtra()
        return ProfileExtra(
            phone = root.jsonString("phone")?.takeIf { it.isNotBlank() },
            membersCount = root.jsonInt("members")?.takeIf { it > 0 },
            onlineCount = root.jsonInt("online")?.takeIf { it > 0 },
            commonChatsCount = root.jsonInt("common")?.takeIf { it > 0 },
            isBot = root.jsonBool("bot") == true,
            isVerified = root.jsonBool("verified") == true,
            isScam = root.jsonBool("scam") == true,
            isPremium = root.jsonBool("premium") == true,
            emojiStatusDocumentId = root.jsonLong("emoji"),
            canViewParticipants = root.jsonBool("participants"),
            blockedByMe = root.jsonBool("blocked") == true,
            chatAccess = (root["access"] as? Map<*, *>)?.toChatAccess(),
        )
    }

    private fun Map<*, *>.toChatAccess(): ChatAccess? {
        return ChatAccess(
            left = jsonBool("left") ?: return null,
            canView = jsonBool("view") ?: return null,
            canSendPlain = jsonBool("plain") ?: return null,
            canSendPhotos = jsonBool("photos") ?: return null,
            canSendPolls = jsonBool("polls") ?: return null,
            canForward = jsonBool("forward") ?: return null,
            canDeleteOthers = jsonBool("delete_others") ?: return null,
            canManageTopics = jsonBool("manage_topics") ?: return null,
        )
    }
}
