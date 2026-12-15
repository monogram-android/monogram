package org.monogram.sponsor

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.database.dao.SponsorDao
import org.monogram.core.database.entity.SponsorEntity
import org.monogram.network.bridge.MtprotoClient
import java.lang.reflect.Proxy

@OptIn(ExperimentalCoroutinesApi::class)
class SponsorSyncManagerTest {
    private class FakeSponsorDao : SponsorDao {
        private val rows = linkedMapOf<Long, SponsorEntity>()

        override suspend fun getAllIds(): List<Long> = rows.keys.toList()

        override suspend fun getLatestUpdatedAt(): Long? = rows.values.maxOfOrNull { it.updatedAt }

        override suspend fun insertAll(rows: List<SponsorEntity>) {
            rows.forEach { this.rows[it.userId] = it }
        }

        override suspend fun clear() = rows.clear()
    }

    private fun fakeClient(onHistoryFetch: () -> Unit): MtprotoClient =
        Proxy.newProxyInstance(
            MtprotoClient::class.java.classLoader,
            arrayOf(MtprotoClient::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "updates" -> emptyFlow<Any>()
                "isLocallyAuthorized" -> Outcome.Ok(false)
                "usesTestDc" -> Outcome.Ok(false)
                "resolveUsername" -> Outcome.Err("unused")
                "getHistoryPage" -> {
                    onHistoryFetch()
                    Outcome.Ok(emptyList<Any>())
                }

                else -> error("unexpected ${method.name}")
            }
        } as MtprotoClient

    @Test
    fun unauthorizedStateUsesExponentialBackoffAndWakesOnAuthChange() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val scope = TestScope(SupervisorJob() + dispatcher)
            var authChecks = 0
            var historyFetches = 0
            val store =
                object : SessionMetadataStore() {
                    @Volatile
                    var authorized = false

                    override suspend fun readMeta(key: String): String? {
                        if (key == KEY_AUTHORIZED) {
                            authChecks++
                            return if (authorized) "1" else "0"
                        }
                        return null
                    }

                    override suspend fun isAuthorized(): Boolean = authorized
                }
            val manager =
                SponsorSyncManager(
                    scope = scope,
                    client = fakeClient { historyFetches++ },
                    sponsorDao = FakeSponsorDao(),
                    sessionStore = store,
                    ioDispatcher = dispatcher,
                )

            try {
                manager.start()
                runCurrent()
                // Initial check + 1m + 2m + 4m + 8m + 16m -> 6 checks in 30m (vs 31 at fixed 60s).
                advanceTimeBy(30L * 60_000L)
                runCurrent()
                assertTrue("Expected backed-off auth checks, saw $authChecks", authChecks <= 6)
                assertEquals(0, historyFetches)

                // Auth state change wakes the loop immediately instead of waiting out the remaining backoff.
                store.authorized = true
                manager.onAuthStateChanged()
                runCurrent()
                advanceTimeBy(15_000L)
                runCurrent()
                assertTrue("Expected sponsor sync after auth wake", historyFetches >= 1)
            } finally {
                scope.cancel()
            }
        }
}
