package org.monogram.feature.auth

import com.arkivanov.mvikotlin.core.store.Reducer
import com.arkivanov.mvikotlin.core.store.Store
import com.arkivanov.mvikotlin.core.store.StoreFactory
import com.arkivanov.mvikotlin.extensions.coroutines.CoroutineExecutor
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.monogram.core.common.AppLog
import org.monogram.core.common.Outcome
import org.monogram.core.common.telegram.TelegramError
import org.monogram.core.models.AuthSession
import org.monogram.core.models.LoadingUi
import org.monogram.core.models.AuthState
import org.monogram.core.models.PasskeyCredential
import org.monogram.core.models.PasskeyLoginOptions
import org.monogram.core.models.QrLogin
import org.monogram.network.bridge.session.SessionOps

interface AuthStore : Store<AuthStore.Intent, AuthStore.State, AuthStore.Label> {
    sealed interface Intent {
        data class PhoneChanged(val value: String) : Intent
        data class CodeChanged(val value: String) : Intent
        data class PasswordChanged(val value: String) : Intent
        data class SetTestDc(val enabled: Boolean) : Intent
        data object SendCode : Intent
        data object ResendCode : Intent
        data object SignIn : Intent
        data class SubmitPassword(val password: String) : Intent
        data object BackToPhone : Intent
        data object StartPasskeyLogin : Intent
        class PasskeyResult(val credential: PasskeyCredential?, val failed: Boolean = false, val missing: Boolean = false, val clientDataMismatch: Boolean = false) : Intent
        data object StartQrLogin : Intent
        data object PauseQrLogin : Intent
        data object ResumeQrLogin : Intent
    }

    sealed interface Phase {
        data object PhoneEntry : Phase
        data class QrEntry(val code: QrLogin.Code? = null) : Phase
        data class CodeEntry(
            val phone: String,
            val phoneCodeHash: String,
            val codeType: String = "",
            val codeLength: Int = 5,
        ) : Phase
        data object PasswordEntry : Phase
        data class Authorized(val session: AuthSession) : Phase
    }

    sealed interface Error {
        data object PasskeyMissing : Error
        data object PasskeyClientDataMismatch : Error
        data object PasskeyFailed : Error
        data object PhoneRequired : Error
        data object CodeRequired : Error
        data object PasswordRequired : Error
        data class Rpc(val error: TelegramError) : Error
    }

    data class State(
        val passkeyOptions: PasskeyLoginOptions? = null,
        val phone: String = "",
        val code: String = "",
        val password: String = "",
        val phase: Phase = Phase.PhoneEntry,
        val loading: Boolean = false,
        val error: Error? = null,
        val useTestDc: Boolean = false,
        val loadGeneration: Int = 0,
    ) {
        val loadingUi: LoadingUi
            get() = LoadingUi.flag(visible = loading, generation = loadGeneration)
    }

    sealed interface Label {
        data class Authorized(val session: AuthSession) : Label
    }
}

internal class AuthStoreFactory(
    private val storeFactory: StoreFactory,
    private val client: SessionOps,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    fun create(): AuthStore =
        object :
            AuthStore,
            Store<AuthStore.Intent, AuthStore.State, AuthStore.Label> by storeFactory.create(
                name = "AuthStore",
                initialState = AuthStore.State(),
                executorFactory = { ExecutorImpl() },
                reducer = ReducerImpl,
            ) {}

    private sealed interface Msg {
        class PasskeyOptions(val value: PasskeyLoginOptions?) : Msg
        data class Phone(val value: String) : Msg
        data class Code(val value: String) : Msg
        data class Password(val value: String) : Msg
        data class Loading(val value: Boolean) : Msg
        data class Error(val value: AuthStore.Error?) : Msg
        data class Phase(val value: AuthStore.Phase) : Msg
        data class UseTestDc(val value: Boolean) : Msg
        data object RestartAuth : Msg
        data object RestartQr : Msg
        data object BackToPhone : Msg
    }

    private fun isAuthRestart(error: TelegramError): Boolean =
        error.type.contains("AUTH_RESTART")

    private fun isPasswordInvalid(error: TelegramError): Boolean =
        error.type.contains("PASSWORD_HASH_INVALID") ||
            error.type == "PASSWORD_EMPTY" ||
            error.type == "PASSWORD_REQUIRED"

    private fun isStaleAuth(error: TelegramError): Boolean =
        isAuthRestart(error) ||
            error.type.contains("SRP_ID_INVALID") ||
            error.type == "SESSION_PASSWORD_NEEDED" ||
            error.type == "AUTH_KEY_UNREGISTERED" ||
            // Native sign-out signal or a revoked key: the stored key is unusable.
            error.type == "SESSION_INVALIDATED" ||
            error.type == "AUTH_KEY_DUPLICATED" ||
            error.type == "SESSION_REVOKED" ||
            error.type == "SESSION_EXPIRED"

    private inner class ExecutorImpl :
        CoroutineExecutor<AuthStore.Intent, Nothing, AuthStore.State, Msg, AuthStore.Label>() {
        private var qrJob: Job? = null
        private var passwordJob: Job? = null
        private var qrPasswordPending = false

        override fun executeIntent(intent: AuthStore.Intent) {
            when (intent) {
                is AuthStore.Intent.PhoneChanged -> dispatch(Msg.Phone(intent.value))
                is AuthStore.Intent.CodeChanged -> dispatch(Msg.Code(intent.value))
                is AuthStore.Intent.PasswordChanged -> dispatch(Msg.Password(intent.value))
                is AuthStore.Intent.SetTestDc -> {
                    dispatch(Msg.UseTestDc(intent.enabled))
                    scope.launch { client.setTestDc(intent.enabled) }
                }
                AuthStore.Intent.StartPasskeyLogin -> if (!state().loading) startPasskeyLogin()
                is AuthStore.Intent.PasskeyResult -> {
                    if (intent.missing) dispatch(Msg.Error(AuthStore.Error.PasskeyMissing))
                    else if (intent.clientDataMismatch) dispatch(Msg.Error(AuthStore.Error.PasskeyClientDataMismatch))
                    else if (intent.failed) dispatch(Msg.Error(AuthStore.Error.PasskeyFailed))
                    finishPasskeyLogin(intent.credential)
                }
                AuthStore.Intent.SendCode -> sendCode()
                AuthStore.Intent.ResendCode -> resendCode()
                AuthStore.Intent.SignIn -> signIn()
                is AuthStore.Intent.SubmitPassword -> submitPassword(intent.password)
                AuthStore.Intent.BackToPhone -> backToPhone()
                AuthStore.Intent.StartQrLogin -> if (!state().loading) startQrLogin()
                AuthStore.Intent.ResumeQrLogin -> {
                    if (qrJob?.isActive != true && state().phase is AuthStore.Phase.QrEntry) {
                        startQrLogin()
                    }
                }
                AuthStore.Intent.PauseQrLogin -> {
                    qrJob?.cancel()
                    if (state().phase is AuthStore.Phase.QrEntry) {
                        dispatch(Msg.Phase(AuthStore.Phase.QrEntry()))
                        dispatch(Msg.Loading(false))
                    }
                }
            }
        }

        private fun startPasskeyLogin() {
            dispatch(Msg.Error(null))
            dispatch(Msg.Loading(true))
            scope.launch {
                when (val configured = client.setTestDc(state().useTestDc)) {
                    is Outcome.Err -> {
                        dispatch(Msg.Error(AuthStore.Error.Rpc(configured.telegramError)))
                        dispatch(Msg.Loading(false))
                        return@launch
                    }
                    is Outcome.Ok -> Unit
                }
                when (val result = client.initPasskeyLogin()) {
                    is Outcome.Ok -> dispatch(Msg.PasskeyOptions(result.value))
                    is Outcome.Err -> {
                        dispatch(Msg.Error(AuthStore.Error.Rpc(result.telegramError)))
                        dispatch(Msg.Loading(false))
                    }
                }
            }
        }

        private fun finishPasskeyLogin(credential: PasskeyCredential?) {
            val options = state().passkeyOptions ?: return
            dispatch(Msg.PasskeyOptions(null))
            if (credential == null) {
                dispatch(Msg.Loading(false))
                return
            }
            scope.launch {
                when (val result = client.finishPasskeyLogin(options, credential)) {
                    is Outcome.Ok -> when (val auth = result.value) {
                        is AuthState.Authorized -> {
                            dispatch(Msg.Phase(AuthStore.Phase.Authorized(auth.session)))
                            publish(AuthStore.Label.Authorized(auth.session))
                        }
                        AuthState.AwaitingPassword -> dispatch(Msg.Phase(AuthStore.Phase.PasswordEntry))
                        else -> Unit
                    }
                    is Outcome.Err -> dispatch(Msg.Error(AuthStore.Error.Rpc(result.telegramError)))
                }
                dispatch(Msg.Loading(false))
            }
        }

        private fun backToPhone() {
            qrJob?.cancel()
            passwordJob?.cancel()
            qrPasswordPending = false
            dispatch(Msg.BackToPhone)
        }

        private fun startQrLogin() {
            qrJob?.cancel()
            passwordJob?.cancel()
            qrPasswordPending = false
            dispatch(Msg.RestartQr)
            dispatch(Msg.Loading(true))
            qrJob = scope.launch {
                when (val result = client.setTestDc(state().useTestDc)) {
                    is Outcome.Err -> {
                        dispatch(Msg.Error(AuthStore.Error.Rpc(result.telegramError)))
                        dispatch(Msg.Loading(false))
                        return@launch
                    }
                    is Outcome.Ok -> Unit
                }
                while (isActive) {
                    dispatch(Msg.Loading(true))
                    val code = when (val result = client.exportLoginToken()) {
                        is Outcome.Err -> {
                            if (result.telegramError.type == "SESSION_PASSWORD_NEEDED") {
                                enterQrPassword()
                            } else {
                                dispatch(Msg.Phase(AuthStore.Phase.QrEntry()))
                                dispatch(Msg.Error(AuthStore.Error.Rpc(result.telegramError)))
                                dispatch(Msg.Loading(false))
                            }
                            return@launch
                        }
                        is Outcome.Ok -> when (val login = result.value) {
                            is QrLogin.Code -> login
                            QrLogin.AwaitingPassword -> {
                                enterQrPassword()
                                return@launch
                            }
                            is QrLogin.Authorized -> {
                                dispatch(Msg.Phase(AuthStore.Phase.Authorized(login.session)))
                                dispatch(Msg.Loading(false))
                                publish(AuthStore.Label.Authorized(login.session))
                                return@launch
                            }
                        }
                    }
                    dispatch(Msg.Phase(AuthStore.Phase.QrEntry(code)))
                    dispatch(Msg.Loading(false))
                    while (isActive && code.expires > nowSeconds() + 1) {
                        delay(1000)
                        if (code.expires <= nowSeconds() + 1) break
                        when (val update = client.pollLoginToken()) {
                            is Outcome.Ok -> if (update.value) break
                            is Outcome.Err -> {
                                if (update.telegramError.type == "SESSION_PASSWORD_NEEDED") {
                                    enterQrPassword()
                                    return@launch
                                }
                                if (update.telegramError.requiresReauth) {
                                    backToPhone()
                                    return@launch
                                }
                                dispatch(Msg.Phase(AuthStore.Phase.QrEntry()))
                                dispatch(Msg.Error(AuthStore.Error.Rpc(update.telegramError)))
                                return@launch
                            }
                        }
                    }
                    delay(100)
                }
            }
        }

        // The pending authorization is completed by checkPassword alone.
        // Re-exporting a login token here would supersede it with a fresh
        // QR token and drop the password step back to phone entry.
        private fun enterQrPassword() {
            qrPasswordPending = true
            dispatch(Msg.Phase(AuthStore.Phase.PasswordEntry))
            dispatch(Msg.Loading(false))
        }

        private fun sendCode() {
            val phone = normalizePhone(state().phone)
            if (phone.isEmpty()) {
                dispatch(Msg.Error(AuthStore.Error.PhoneRequired))
                return
            }
            dispatch(Msg.Phone(phone))
            dispatch(Msg.Loading(true))
            dispatch(Msg.Error(null))
            AppLog.api("auth", "sendCode start")
            scope.launch {
                client.setTestDc(state().useTestDc)
                when (val result = client.sendAuthCode(phone)) {
                    is Outcome.Ok -> {
                        dispatch(Msg.Error(null))
                        dispatch(
                            Msg.Phase(
                                AuthStore.Phase.CodeEntry(
                                    phone = result.value.phone,
                                    phoneCodeHash = result.value.phoneCodeHash,
                                    codeType = result.value.codeType,
                                    codeLength = result.value.codeLength,
                                ),
                            ),
                        )
                    }
                    is Outcome.Err -> {
                        val rpc = result.telegramError
                        if (isStaleAuth(rpc) && state().phase is AuthStore.Phase.PhoneEntry) {
                            dispatch(Msg.RestartAuth)
                            dispatch(Msg.Error(AuthStore.Error.Rpc(rpc)))
                        } else if (isAuthRestart(rpc)) {
                            dispatch(Msg.RestartAuth)
                            dispatch(Msg.Error(AuthStore.Error.Rpc(rpc)))
                        } else {
                            dispatch(Msg.Error(AuthStore.Error.Rpc(rpc)))
                        }
                    }
                }
                dispatch(Msg.Loading(false))
            }
        }

        private fun resendCode() {
            val phase = state().phase as? AuthStore.Phase.CodeEntry ?: return
            dispatch(Msg.Loading(true))
            dispatch(Msg.Error(null))
            AppLog.api("auth", "resendCode start")
            scope.launch {
                when (
                    val result = client.resendAuthCode(
                        phone = phase.phone,
                        phoneCodeHash = phase.phoneCodeHash,
                    )
                ) {
                    is Outcome.Ok -> {
                        dispatch(Msg.Error(null))
                        dispatch(
                            Msg.Phase(
                                AuthStore.Phase.CodeEntry(
                                    phone = result.value.phone,
                                    phoneCodeHash = result.value.phoneCodeHash,
                                    codeType = result.value.codeType,
                                    codeLength = result.value.codeLength,
                                ),
                            ),
                        )
                    }
                    is Outcome.Err -> dispatch(Msg.Error(AuthStore.Error.Rpc(result.telegramError)))
                }
                dispatch(Msg.Loading(false))
            }
        }

        private fun signIn() {
            val phase = state().phase as? AuthStore.Phase.CodeEntry ?: return
            val code = state().code.trim()
            if (code.isEmpty()) {
                dispatch(Msg.Error(AuthStore.Error.CodeRequired))
                return
            }
            dispatch(Msg.Loading(true))
            dispatch(Msg.Error(null))
            scope.launch {
                when (
                    val result = client.signIn(
                        phone = phase.phone,
                        phoneCodeHash = phase.phoneCodeHash,
                        code = code,
                    )
                ) {
                    is Outcome.Ok -> when (val auth = result.value) {
                        is AuthState.Authorized -> {
                            dispatch(Msg.Phase(AuthStore.Phase.Authorized(auth.session)))
                            publish(AuthStore.Label.Authorized(auth.session))
                        }
                        AuthState.AwaitingPassword -> {
                            dispatch(Msg.Phase(AuthStore.Phase.PasswordEntry))
                        }
                        else -> dispatch(
                            Msg.Error(
                                AuthStore.Error.Rpc(
                                    TelegramError.parse("Unexpected auth state"),
                                ),
                            ),
                        )
                    }
                    is Outcome.Err -> {
                        val rpc = result.telegramError
                        if (isAuthRestart(rpc)) {
                            dispatch(Msg.RestartAuth)
                            val phone = state().phone.trim()
                            if (phone.isNotEmpty()) {
                                dispatch(Msg.Loading(false))
                                sendCode()
                                return@launch
                            }
                        } else {
                            dispatch(Msg.Error(AuthStore.Error.Rpc(rpc)))
                        }
                    }
                }
                dispatch(Msg.Loading(false))
            }
        }

        private fun submitPassword(rawPassword: String) {
            if (state().phase !is AuthStore.Phase.PasswordEntry || state().loading) return
            // Do not trim: cloud passwords may contain leading/trailing spaces.
            val password = rawPassword.ifEmpty { state().password }
            if (password.isEmpty()) {
                dispatch(Msg.Error(AuthStore.Error.PasswordRequired))
                return
            }
            dispatch(Msg.Password(password))
            dispatch(Msg.Loading(true))
            dispatch(Msg.Error(null))
            qrJob?.cancel()
            passwordJob = scope.launch {
                when (val result = client.checkPassword(password)) {
                    is Outcome.Ok -> {
                        qrPasswordPending = false
                        dispatch(Msg.Phase(AuthStore.Phase.Authorized(result.value.session)))
                        publish(AuthStore.Label.Authorized(result.value.session))
                    }
                    is Outcome.Err -> {
                        val rpc = result.telegramError
                        when {
                            isPasswordInvalid(rpc) ->
                                dispatch(Msg.Error(AuthStore.Error.Rpc(rpc)))
                            qrPasswordPending && (rpc.requiresReauth || isStaleAuth(rpc)) -> {
                                backToPhone()
                                return@launch
                            }
                            isStaleAuth(rpc) -> {
                                dispatch(Msg.RestartAuth)
                                val phone = state().phone.trim()
                                if (phone.isNotEmpty()) {
                                    dispatch(Msg.Loading(false))
                                    sendCode()
                                    return@launch
                                }
                            }
                            else ->
                                dispatch(Msg.Error(AuthStore.Error.Rpc(rpc)))
                        }
                    }
                }
                dispatch(Msg.Loading(false))
            }
        }
    }

    private object ReducerImpl : Reducer<AuthStore.State, Msg> {
        override fun AuthStore.State.reduce(msg: Msg): AuthStore.State = when (msg) {
            is Msg.PasskeyOptions -> copy(passkeyOptions = msg.value)
            is Msg.Phone -> copy(phone = msg.value, error = null)
            is Msg.Code -> copy(code = msg.value, error = null)
            is Msg.Password -> copy(password = msg.value, error = null)
            is Msg.Loading -> if (msg.value) {
                copy(loading = true, loadGeneration = loadGeneration + 1)
            } else {
                copy(loading = false)
            }
            is Msg.Error -> copy(error = msg.value)
            is Msg.Phase -> copy(phase = msg.value, error = null)
            is Msg.UseTestDc -> copy(useTestDc = msg.value, error = null)
            Msg.RestartQr -> copy(
                phase = AuthStore.Phase.QrEntry(),
                code = "",
                password = "",
                loading = false,
                error = null,
            )
            Msg.RestartAuth -> copy(
                phase = AuthStore.Phase.PhoneEntry,
                code = "",
                password = "",
                loading = false,
                error = AuthStore.Error.Rpc(TelegramError.parse("AUTH_RESTART")),
            )
            Msg.BackToPhone -> copy(
                passkeyOptions = null,
                phase = AuthStore.Phase.PhoneEntry,
                code = "",
                password = "",
                loading = false,
                error = null,
            )
        }
    }
}

internal fun normalizePhone(raw: String): String {
    val compact = raw.trim().replace(" ", "")
    if (compact.isEmpty() || compact == "+") return ""
    return if (compact.startsWith("+")) compact else "+$compact"
}
