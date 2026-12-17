package org.monogram.network.bridge.notify

import kotlinx.coroutines.CancellationException
import org.monogram.core.common.Outcome
import org.monogram.core.models.NotifyException
import org.monogram.core.models.NotifySettings
import org.monogram.core.models.PeerId
import org.monogram.core.models.PushTokenType
import org.monogram.network.bridge.MtprotoUpdate
import org.monogram.network.bridge.session.SessionCore

internal class NotifyApi(
    private val core: SessionCore,
) : NotifyOps {
    private data class CachedDefault(
        val handle: Long,
        val generation: Long,
        val expiresAtMs: Long,
        val value: NotifySettings,
    )

    private data class CachedExceptions(
        val handle: Long,
        val generation: Long,
        val expiresAtMs: Long,
        val value: List<NotifyException>,
    )

    private val defaults = java.util.concurrent.ConcurrentHashMap<String, CachedDefault>()
    private val exceptionsCache = java.util.concurrent.ConcurrentHashMap<Boolean, CachedExceptions>()

    override suspend fun registerDevice(
        tokenType: PushTokenType,
        token: String,
        secret: ByteArray,
        noMuted: Boolean,
        appSandbox: Boolean,
        otherUids: List<Long>,
    ): Outcome<Unit> {
        // FCM can deliver a token while the login flow is still active. Telegram
        // rejects account.registerDevice on a pre-login auth key; do not turn that
        // expected state into a session-degraded signal.
        if (core.isLocallyAuthorized() != Outcome.Ok(true)) {
            return Outcome.Err("AUTH_KEY_UNREGISTERED")
        }
        when (val connected = core.ensureConnected()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        return core.rpcSoft("account.registerDevice failed") { activeHandle ->
            core.native.registerDevice(
                activeHandle,
                tokenType.code,
                token,
                secret,
                noMuted,
                appSandbox,
                otherUids,
            )
        }
    }

    override suspend fun unregisterDevice(
        tokenType: PushTokenType,
        token: String,
        otherUids: List<Long>,
    ): Outcome<Unit> {
        when (val connected = core.ensureConnected()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        return core.rpcSoft("account.unregisterDevice failed") { activeHandle ->
            core.native.unregisterDevice(activeHandle, tokenType.code, token, otherUids)
        }
    }

    override suspend fun getNotifySettings(
        peerKind: String,
        chatId: PeerId,
    ): Outcome<NotifySettings> {
        when (val connected = core.ensureConnected()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        val generation = core.notifySettingsGeneration.get()
        return core.coalesce("getNotifySettings:$peerKind:${chatId.value}:$generation") {
            val cacheable = chatId.value == 0L && peerKind in setOf("users", "chats", "broadcasts")
            val handle = core.activeHandleOrZero()
            if (cacheable) {
                val cached = defaults[peerKind]
                if (cached != null && cached.handle == handle && cached.generation == generation &&
                    core.notifySettingsGeneration.get() == generation && core.clock.elapsedMs() < cached.expiresAtMs
                ) {
                    return@coalesce Outcome.Ok(cached.value)
                }
            }
            core.rpcBackground("account.getNotifySettings failed") { activeHandle ->
                core.native.getNotifySettings(activeHandle, peerKind, chatId.value).toModel().also { settings ->
                    if (cacheable && core.isCurrentHandle(activeHandle) && core.notifySettingsGeneration.get() == generation) {
                        defaults[peerKind] = CachedDefault(activeHandle, generation, core.clock.elapsedMs() + 60_000L, settings)
                    }
                }
            }
        }
    }

    override suspend fun updateNotifySettings(
        peerKind: String,
        settings: NotifySettings,
        chatId: PeerId,
    ): Outcome<Unit> {
        when (val connected = core.ensureConnected()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        return core
            .rpc("account.updateNotifySettings failed") { activeHandle ->
                core.native.updateNotifySettings(
                    activeHandle,
                    peerKind,
                    chatId.value,
                    settings.showPreviews.takeUnless { settings.previewInherited },
                    settings.silent,
                    settings.muteUntil,
                    settings.storiesMuted,
                    settings.sound,
                )
            }.also { result ->
                // Chats inherit the per-type defaults, and a peer dialog owns its own mute: both are
                // re-evaluated from this one update instead of waiting for the next dialog page.
                if (result is Outcome.Ok) {
                    core.notifySettingsGeneration.incrementAndGet()
                    core.notifyExceptionsGeneration.incrementAndGet()
                    core.localUpdates.emit(
                        MtprotoUpdate.NotifySettingsChanged(
                            peerKind = peerKind,
                            chatId = chatId,
                            muteUntil = settings.muteUntil,
                        ),
                    )
                }
            }
    }

    override suspend fun resetNotifySettings(): Outcome<Unit> {
        when (val connected = core.ensureConnected()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        return core.rpc("account.resetNotifySettings failed") { activeHandle ->
            core.native.resetNotifySettings(activeHandle)
            core.notifySettingsGeneration.incrementAndGet()
            core.notifyExceptionsGeneration.incrementAndGet()
            Unit
        }
    }

    override suspend fun setContactJoinedSilent(silent: Boolean): Outcome<Unit> {
        when (val connected = core.ensureConnected()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        return core.rpc("account.setContactSignUpNotification failed") { activeHandle ->
            core.native.setContactJoinedSilent(activeHandle, silent)
        }
    }

    override suspend fun getNotifyExceptions(compareSound: Boolean): Outcome<List<NotifyException>> {
        when (val connected = core.ensureConnected()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        val generation = core.notifyExceptionsGeneration.get()
        return core.coalesce("getNotifyExceptions:$compareSound:$generation") {
            val handle = core.activeHandleOrZero()
            val cached = exceptionsCache[compareSound]
            if (cached != null &&
                cached.handle == handle &&
                cached.generation == generation &&
                core.notifyExceptionsGeneration.get() == generation &&
                core.clock.elapsedMs() < cached.expiresAtMs
            ) {
                return@coalesce Outcome.Ok(cached.value)
            }
            core.rpcBackground("account.getNotifyExceptions failed") { activeHandle ->
                core.native.getNotifyExceptions(activeHandle, compareSound).map { it.toModel() }.also { list ->
                    if (core.isCurrentHandle(activeHandle) && core.notifyExceptionsGeneration.get() == generation) {
                        exceptionsCache[compareSound] =
                            CachedExceptions(
                                activeHandle,
                                generation,
                                core.clock.elapsedMs() + 60_000L,
                                list,
                            )
                    }
                }
            }
        }
    }

    override fun decryptPushPayload(
        secret: ByteArray,
        payload: String,
    ): Outcome<String> =
        try {
            Outcome.Ok(core.native.decryptPushPayload(secret, payload))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            core.fail(e, "decrypt push failed", degradeHome = false)
        }
}
