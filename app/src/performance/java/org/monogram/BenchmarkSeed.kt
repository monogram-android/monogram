package org.monogram

import android.content.Intent
import androidx.room.withTransaction
import org.monogram.core.database.DatabaseProvider
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.database.entity.ChatEntity
import org.monogram.core.database.entity.FolderEntity
import org.monogram.core.database.entity.MessageEntity
import org.monogram.core.database.entity.MetaEntity
import org.monogram.core.database.entity.PeerEntity

internal object BenchmarkSeed {
    private const val EXTRA_SEED_LOGGED_IN = "org.monogram.benchmark.SEED_LOGGED_IN"
    private const val KEY_BENCHMARK_SEEDED = "benchmark.seeded_logged_in"
    private const val SELF_USER_ID = 1_000_001L
    private const val PRIMARY_CHAT_ID = 2_000_001L

    suspend fun isActive(sessionStore: SessionMetadataStore?): Boolean =
        sessionStore?.readMeta(KEY_BENCHMARK_SEEDED) == "1"

    suspend fun prepareForLaunch(
        app: MonogramApp,
        intent: Intent?,
    ) {
        if (intent?.getBooleanExtra(EXTRA_SEED_LOGGED_IN, false) != true) return
        val db = DatabaseProvider.get(app)
        var seededNow = false
        db.withTransaction {
            val meta = db.metaDao()
            if (meta.get(KEY_BENCHMARK_SEEDED)?.value == "1") return@withTransaction
            seededNow = true
            meta.upsert(MetaEntity(SessionMetadataStore.KEY_AUTHORIZED, "1"))
            meta.upsert(MetaEntity(SessionMetadataStore.KEY_USER_ID, SELF_USER_ID.toString()))
            meta.upsert(MetaEntity(SessionMetadataStore.KEY_DC_ID, "2"))
            meta.upsert(MetaEntity(SessionMetadataStore.KEY_PREMIUM, "0"))
            meta.upsert(MetaEntity(KEY_BENCHMARK_SEEDED, "1"))

            val nowSec = 1_760_000_000L
            val peers = ArrayList<PeerEntity>(16)
            val chats = ArrayList<ChatEntity>(15)
            peers +=
                PeerEntity(
                    id = SELF_USER_ID,
                    kind = "user",
                    title = "Benchmark User",
                    username = "benchuser",
                    isSelf = true,
                )

            val entries =
                mutableListOf(
                    Triple(PRIMARY_CHAT_ID, "Benchmark Team", "Baseline profile check ready for review"),
                    Triple(2_000_002L, "Elena Rostova", "Uploaded the latest release notes"),
                    Triple(-2_000_003L, "Android Core", "Compose frame timing looks steady"),
                    Triple(-1_002_000_004L, "Monogram Release", "Build 0.5.0 changelog published"),
                    Triple(2_000_005L, "Marcus Vance", "Can you verify the cold startup trace?"),
                    Triple(-2_000_006L, "Design Review", "Updated toolbar spacing on foldables"),
                    Triple(2_000_007L, "Sofia Chen", "Sounds good, see you at standup"),
                    Triple(-1_002_000_008L, "Rust Netcode", "Transport lease metrics look clean"),
                    Triple(2_000_009L, "Daniel Kim", "Sent the test fixture archive"),
                    Triple(-2_000_010L, "QA Triage", "Zero regressions in local unit suite"),
                    Triple(2_000_011L, "Hannah Abbott", "Thanks for checking the scroll jank"),
                    Triple(2_000_012L, "Noah Patel", "Pinned the benchmark checklist"),
                    Triple(-1_002_000_013L, "Kotlin Weekly", "Compiler plugin performance tips"),
                    Triple(2_000_014L, "Clara Oswald", "Drafted the rollout summary"),
                    Triple(2_000_015L, "Liam O'Connor", "Everything is synced locally"),
                )
            for (extra in 16..38) {
                val id = when {
                    extra % 3 == 0 -> -(1_002_000_000L + extra)
                    extra % 2 == 0 -> -(2_000_000L + extra)
                    else -> 2_000_000L + extra
                }
                val name = when {
                    extra % 3 == 0 -> "Benchmark Channel $extra"
                    extra % 2 == 0 -> "Benchmark Group $extra"
                    else -> "Benchmark Contact $extra"
                }
                entries += Triple(id, name, "Thread item #$extra preview text with status check")
            }

            entries.forEachIndexed { index, (chatId, title, preview) ->
                val isChannel = chatId <= -1_000_000_000_000L
                val isGroup = !isChannel && chatId < 0L
                val kind =
                    when {
                        isChannel -> "channel"
                        isGroup -> "chat"
                        else -> "user"
                    }
                val lastDate = nowSec - index * 180L
                val lastMsgId = when (chatId) {
                    PRIMARY_CHAT_ID -> 1025
                    2_000_002L -> 625
                    -2_000_003L -> 725
                    else -> 500 - index
                }
                peers +=
                    PeerEntity(
                        id = chatId,
                        kind = kind,
                        title = title,
                        username = if (index % 3 == 0) "bench_$index" else null,
                        isSelf = false,
                    )
                chats +=
                    ChatEntity(
                        id = chatId,
                        title = title,
                        isChannel = isChannel,
                        isGroup = isGroup,
                        unreadCount = if (index == 0) 2 else if (index % 4 == 0) 1 else 0,
                        lastMessagePreview = preview,
                        lastMessageOutgoing = index % 2 == 1,
                        lastMessageSenderName = if (isGroup) "Member" else null,
                        lastMessageDate = lastDate,
                        photoCacheKey = null,
                        muted = index % 5 == 0,
                        isContact = !isChannel && !isGroup,
                        isVerified = isChannel,
                        pinned = index == 0,
                        pinnedOrder = if (index == 0) 0 else Int.MAX_VALUE,
                        readInboxMaxId = lastMsgId - (if (index == 0) 2 else 0),
                        readOutboxMaxId = lastMsgId,
                        lastMessageId = lastMsgId,
                        canView = true,
                        accessKnown = true,
                        canSendPlain = !isChannel,
                        canSendPhotos = !isChannel,
                    )
            }

            val messages =
                buildList {
                    (-34..25).forEach { step ->
                        val msgId = 1000 + step
                        val outgoing = (step and 1) == 0
                        val text =
                            when (step) {
                                25 -> "Baseline profile check ready for review"
                                22 -> "Check `OfflineWarmup` startup snapshot timing before merging.\nLet's verify both warm and cold scroll frames across folders."
                                18 -> "Reference doc: https://monogram.example/perf"
                                else -> "Benchmark message #$step exercising dialog layout and text rendering."
                            }
                        add(
                            MessageEntity(
                                chatId = PRIMARY_CHAT_ID,
                                id = msgId,
                                senderId = if (outgoing) SELF_USER_ID else PRIMARY_CHAT_ID,
                                text = text,
                                date = nowSec - (25 - step) * 60L,
                                outgoing = outgoing,
                                mediaCacheKey = null,
                                mediaKind = null,
                                replyToMsgId = if (step == 24) 1022 else null,
                                senderName = if (outgoing) "Benchmark User" else "Benchmark Team",
                            ),
                        )
                    }
                    (1..25).forEach { step ->
                        val outgoing = step % 2 == 1
                        add(
                            MessageEntity(
                                chatId = 2_000_002L,
                                id = 600 + step,
                                senderId = if (outgoing) SELF_USER_ID else 2_000_002L,
                                text = if (step == 25) "Uploaded the latest release notes" else "Elena DM message #$step verifying multi-chat navigation.",
                                date = nowSec - (25 - step) * 90L,
                                outgoing = outgoing,
                                mediaCacheKey = null,
                                mediaKind = null,
                                replyToMsgId = null,
                                senderName = if (outgoing) "Benchmark User" else "Elena Rostova",
                            ),
                        )
                        add(
                            MessageEntity(
                                chatId = -2_000_003L,
                                id = 700 + step,
                                senderId = if (outgoing) SELF_USER_ID else 2_000_002L,
                                text = if (step == 25) "Compose frame timing looks steady" else "Android Core message #$step testing group message rendering.",
                                date = nowSec - (25 - step) * 90L,
                                outgoing = outgoing,
                                mediaCacheKey = null,
                                mediaKind = null,
                                replyToMsgId = null,
                                senderName = if (outgoing) "Benchmark User" else "Elena Rostova",
                            ),
                        )
                    }
                }

            val folders =
                listOf(
                    FolderEntity(
                        id = 2,
                        title = "Work",
                        chatIdsCsv = "$PRIMARY_CHAT_ID,-2000003,2000002",
                        includeContacts = true,
                        includeNonContacts = false,
                        includeGroups = true,
                        includeChannels = false,
                        includeBots = false,
                        position = 0,
                    ),
                    FolderEntity(
                        id = 3,
                        title = "News",
                        chatIdsCsv = "-1002000004,-1002000008,-1002000013",
                        includeContacts = false,
                        includeNonContacts = false,
                        includeGroups = false,
                        includeChannels = true,
                        includeBots = false,
                        position = 1,
                    ),
                    FolderEntity(
                        id = 4,
                        title = "Groups",
                        chatIdsCsv = "-2000003,-2000006,-2000010",
                        includeContacts = false,
                        includeNonContacts = false,
                        includeGroups = true,
                        includeChannels = false,
                        includeBots = false,
                        position = 2,
                    ),
                )

            db.peerDao().upsertAll(peers)
            db.chatDao().upsertAll(chats)
            db.messageDao().upsertAll(messages)
            db.folderDao().upsertAll(folders)
        }
        if (seededNow) {
            app.warmup.prepareStartupSnapshot(app.sessionStore)
            app.warmup.prepareRecentHistory()
        }
    }
}
