package org.monogram.network.bridge.session

import org.monogram.core.common.Outcome
import org.monogram.core.models.AuthState
import org.monogram.core.models.DeviceSession
import org.monogram.core.models.Passkey
import org.monogram.core.models.PasskeyCredential
import org.monogram.core.models.PasskeyLoginOptions
import org.monogram.core.models.QrLogin
import org.monogram.network.bridge.MtprotoTransportMode
import org.monogram.network.bridge.ProxyConfig

enum class ProxyConnectionStatus { Disabled, Disconnected, Connecting, Connected, Failed }

interface SessionOps {
    suspend fun passkeysEnabled(): Outcome<Boolean> = Outcome.Ok(false)

    suspend fun initPasskeyLogin(): Outcome<PasskeyLoginOptions> = Outcome.Err("unsupported")

    suspend fun finishPasskeyLogin(
        options: PasskeyLoginOptions,
        credential: PasskeyCredential,
    ): Outcome<AuthState> = Outcome.Err("unsupported")

    suspend fun initPasskeyRegistration(): Outcome<String> = Outcome.Err("unsupported")

    suspend fun registerPasskey(credential: PasskeyCredential): Outcome<Passkey> = Outcome.Err("unsupported")

    suspend fun getPasskeys(): Outcome<List<Passkey>> = Outcome.Err("unsupported")

    suspend fun deletePasskey(id: String): Outcome<Boolean> = Outcome.Err("unsupported")

    suspend fun exportLoginToken(): Outcome<QrLogin> = Outcome.Err("unsupported")

    suspend fun pollLoginToken(): Outcome<Boolean> = Outcome.Err("unsupported")

    suspend fun getDeviceSessions(): Outcome<List<DeviceSession>> = Outcome.Err("unsupported")

    suspend fun acceptLoginToken(link: String): Outcome<DeviceSession> = Outcome.Err("unsupported")

    suspend fun revokeDeviceSession(hash: Long): Outcome<Unit> = Outcome.Err("unsupported")

    fun proxyConnectionStatus(): ProxyConnectionStatus = ProxyConnectionStatus.Disabled

    fun setTransportMode(mode: MtprotoTransportMode): Outcome<Unit> = Outcome.Ok(Unit)

    fun configureProxy(config: ProxyConfig): Outcome<Unit> = Outcome.Ok(Unit)

    fun clearProxy(): Outcome<Unit> = Outcome.Ok(Unit)

    suspend fun pingProxy(config: ProxyConfig): Outcome<Long> = Outcome.Err("proxy ping unavailable")

    suspend fun isLocallyAuthorized(): Outcome<Boolean> = Outcome.Ok(false)

    suspend fun isAuthorized(): Outcome<Boolean> = Outcome.Ok(false)

    suspend fun connect(): Outcome<Unit>

    suspend fun setTestDc(enabled: Boolean): Outcome<Unit> = Outcome.Ok(Unit)

    suspend fun usesTestDc(): Outcome<Boolean> = Outcome.Ok(false)

    suspend fun sendAuthCode(phone: String): Outcome<AuthState.AwaitingCode>

    suspend fun resendAuthCode(
        phone: String,
        phoneCodeHash: String,
    ): Outcome<AuthState.AwaitingCode> = sendAuthCode(phone)

    suspend fun signIn(
        phone: String,
        phoneCodeHash: String,
        code: String,
    ): Outcome<AuthState>

    suspend fun checkPassword(password: String): Outcome<AuthState.Authorized>

    fun libraryVersion(): String

    /** Telegram TL layer compiled into the native library. */
    fun apiLayer(): Int = 0

    /** Applies the "Faster downloads" setting. No handle needed; takes effect next download. */
    fun applyDownloadConcurrency(
        lanes: Int,
        parts: Int,
    ) {}

    /** Effective `[lanes, parts]` after native clamping. */
    fun downloadConcurrency(): List<Int> = listOf(0, 0)

    fun setFilePartKib(kib: Int) {}

    fun setDownloadChunkKib(kib: Int) {}

    fun downloadChunkKib(): Int = 0

    fun setDownloadProgressListener(listener: ((String, Long, Long) -> Unit)?) {}

    /** Hint that a dialog is open. Media downloads yield; chats/updates keep running. */
    fun setDialogForeground(active: Boolean) {}

    fun setVisibleDialog(chatId: org.monogram.core.models.PeerId?) { setDialogForeground(chatId != null) }

    fun clearVisibleDialog(chatId: org.monogram.core.models.PeerId) { setVisibleDialog(null) }

    /** Revokes the server authorization when possible, then tears down local state. */
    suspend fun logout(): Outcome<Unit>

    fun setUpdatesForeground(foreground: Boolean) {}

    fun setUpdatesPushRegistration(validForMs: Long) {}

    fun wakeUpdates() {}

    fun requestUpdatesCatchUp() = wakeUpdates()

    /** Drops the live TCP/session handle; next RPC restores from the session file. */
    fun hibernate() {}

    fun close()
}
