package org.monogram.feature.auth

import com.arkivanov.mvikotlin.main.store.DefaultStoreFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.models.*
import org.monogram.network.bridge.session.SessionOps

@OptIn(ExperimentalCoroutinesApi::class)
class AuthStoreQrLoginTest {
    @Before fun setup() { Dispatchers.setMain(StandardTestDispatcher()) }
    @After fun cleanup() { Dispatchers.resetMain() }

    @Test fun scannedQrWithPasswordGoesStraightToPasswordEntryAndStays() = runTest {
        val client = Client(
            exports = ArrayDeque(
                listOf(Outcome.Ok(code()), Outcome.Ok(QrLogin.AwaitingPassword)),
            ),
            polls = ArrayDeque(listOf(Outcome.Ok(true))),
        )
        val store = AuthStoreFactory(DefaultStoreFactory(), client).create()
        try {
            store.accept(AuthStore.Intent.StartQrLogin)
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(AuthStore.Phase.PasswordEntry, store.state.phase)
            assertFalse(store.state.loading)
            assertNull(store.state.error)

            // No background token refresh may supersede the pending
            // authorization while the user is on the password step.
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(AuthStore.Phase.PasswordEntry, store.state.phase)
            assertEquals(2, client.exportCalls)
            assertEquals(1, client.pollCalls)

            store.accept(AuthStore.Intent.SubmitPassword("cloud-password"))
            advanceUntilIdle()
            val phase = store.state.phase
            assertTrue(phase is AuthStore.Phase.Authorized)
            assertEquals(42L, (phase as AuthStore.Phase.Authorized).session.userId.value)
        } finally { store.dispose() }
    }

    @Test fun scannedQrWithoutPasswordAuthorizesDirectly() = runTest {
        val session = AuthSession(PeerId(42), 2)
        val client = Client(
            exports = ArrayDeque(
                listOf(Outcome.Ok(code()), Outcome.Ok(QrLogin.Authorized(session))),
            ),
            polls = ArrayDeque(listOf(Outcome.Ok(true))),
        )
        val store = AuthStoreFactory(DefaultStoreFactory(), client).create()
        try {
            store.accept(AuthStore.Intent.StartQrLogin)
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(AuthStore.Phase.Authorized(session), store.state.phase)
            assertFalse(store.state.loading)
            assertNull(store.state.error)
            assertEquals(2, client.exportCalls)
        } finally { store.dispose() }
    }

    @Test fun exportPasswordNeededErrorGoesToPasswordEntry() = runTest {
        val client = Client(
            exports = ArrayDeque(
                listOf(
                    Outcome.Ok(code()),
                    Outcome.Err("RPC 401: SESSION_PASSWORD_NEEDED"),
                ),
            ),
            polls = ArrayDeque(listOf(Outcome.Ok(true))),
        )
        val store = AuthStoreFactory(DefaultStoreFactory(), client).create()
        try {
            store.accept(AuthStore.Intent.StartQrLogin)
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(AuthStore.Phase.PasswordEntry, store.state.phase)
            assertFalse(store.state.loading)
            assertNull(store.state.error)
        } finally { store.dispose() }
    }

    @Test fun pollPasswordNeededErrorGoesToPasswordEntry() = runTest {
        val client = Client(
            exports = ArrayDeque(listOf(Outcome.Ok(code()))),
            polls = ArrayDeque(listOf(Outcome.Err("RPC 401: SESSION_PASSWORD_NEEDED"))),
        )
        val store = AuthStoreFactory(DefaultStoreFactory(), client).create()
        try {
            store.accept(AuthStore.Intent.StartQrLogin)
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(AuthStore.Phase.PasswordEntry, store.state.phase)
            assertFalse(store.state.loading)
            assertNull(store.state.error)
            assertEquals(1, client.exportCalls)
        } finally { store.dispose() }
    }

    private fun code() = QrLogin.Code(
        link = "tg://login?token=fixture",
        expires = (System.currentTimeMillis() / 1000 + 3600).toInt(),
    )

    private class Client(
        private val exports: ArrayDeque<Outcome<QrLogin>>,
        private val polls: ArrayDeque<Outcome<Boolean>>,
    ) : SessionOps {
        var exportCalls = 0
        var pollCalls = 0

        override suspend fun exportLoginToken(): Outcome<QrLogin> {
            exportCalls++
            return exports.removeFirst()
        }

        override suspend fun pollLoginToken(): Outcome<Boolean> {
            pollCalls++
            return polls.removeFirst()
        }

        override suspend fun connect() = Outcome.Ok(Unit)
        override suspend fun sendAuthCode(phone: String): Outcome<AuthState.AwaitingCode> =
            Outcome.Err("unused")
        override suspend fun signIn(
            phone: String,
            phoneCodeHash: String,
            code: String,
        ): Outcome<AuthState> = Outcome.Err("unused")
        override suspend fun checkPassword(
            password: String,
        ): Outcome<AuthState.Authorized> =
            Outcome.Ok(AuthState.Authorized(AuthSession(PeerId(42), 2)))
        override fun libraryVersion() = "fixture"
        override suspend fun logout() = Outcome.Ok(Unit)
        override fun close() {}
    }
}
