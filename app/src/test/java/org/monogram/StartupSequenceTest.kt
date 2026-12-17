package org.monogram

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.core.models.PeerId
import org.monogram.core.models.Profile
import java.io.File

class StartupSequenceTest {
    @Test
    fun firstPaintWaitsForClientInitialization() =
        runBlocking {
            val releaseClient = CompletableDeferred<Unit>()
            var cleanupStarted = false
            val startup =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runFirstPaintStartup(
                        this,
                        StartupSteps(
                            openDatabase = {},
                            createClient = { releaseClient.await() },
                            installImageCache = {},
                            cleanup = { cleanupStarted = true },
                            prewarm = {},
                            mediaMigration = {},
                            installDownloadSettings = {},
                            createMedia = {},
                            createPush = {},
                        ),
                    )
                }

            assertFalse(startup.isCompleted)
            assertFalse(cleanupStarted)
            releaseClient.complete(Unit)
            startup.await()
            assertTrue(cleanupStarted)
        }

    @Test
    fun databaseAndClientAreReadyBeforeCleanup() =
        runBlocking {
            val order = mutableListOf<String>()
            runFirstPaintStartup(
                this,
                StartupSteps(
                    openDatabase = { order += "database" },
                    createClient = { order += "client" },
                    installImageCache = {},
                    cleanup = { order += "cleanup" },
                    prewarm = {},
                    mediaMigration = {},
                    installDownloadSettings = {},
                    createMedia = {},
                    createPush = {},
                ),
            )
            assertEquals(listOf("database", "client", "cleanup"), order)
        }

    @Test
    fun cacheMaintenanceIsPostReadyAndDoesNotBlockPrewarmOrServices() =
        runBlocking {
            val releaseMaintenance = CompletableDeferred<Unit>()
            var prewarmStarted = false
            var maintenanceStarted = false
            var servicesStarted = false
            val steps =
                StartupSteps(
                    openDatabase = {},
                    createClient = {},
                    installImageCache = {},
                    cleanup = {},
                    prewarm = { prewarmStarted = true },
                    mediaMigration = {},
                    maintainCache = {
                        maintenanceStarted = true
                        releaseMaintenance.await()
                    },
                    installDownloadSettings = {},
                    createMedia = {},
                    createPush = {},
                    startPush = { servicesStarted = true },
                )
            try {
                runFirstPaintStartup(this, steps)
                yield()
                assertTrue(prewarmStarted)
                assertFalse(maintenanceStarted)
                startAfterFirstPaint(steps, this)
                yield()
                assertTrue(maintenanceStarted)
                assertTrue(servicesStarted)
                assertFalse(releaseMaintenance.isCompleted)
            } finally {
                releaseMaintenance.complete(Unit)
            }
        }

    @Test
    fun firstPaintCancellationDoesNotStartPrewarm() =
        runBlocking {
            val cancellation = CancellationException("cancelled")
            var prewarmStarted = false
            val thrown =
                try {
                    runFirstPaintStartup(
                        this,
                        StartupSteps(
                            openDatabase = {},
                            createClient = {},
                            installImageCache = {},
                            cleanup = { throw cancellation },
                            prewarm = { prewarmStarted = true },
                            mediaMigration = {},
                            installDownloadSettings = {},
                            createMedia = {},
                            createPush = {},
                        ),
                    )
                    null
                } catch (caught: CancellationException) {
                    caught
                }
            assertEquals(cancellation.message, thrown?.message)
            assertFalse(prewarmStarted)
        }

    @Test
    fun unavailableSecondaryAccountDoesNotBlockOtherAccounts() =
        runBlocking {
            val accounts = listOf(2L, 3L, 1L).map(::account)
            val attempted = mutableListOf<Long>()
            var unavailable = 0

            val ready =
                prepareStartupAccounts(accounts, activeUserId = 1, onUnavailable = { unavailable++ }) {
                    attempted += it.userId
                    if (it.userId == 2L) throw IllegalStateException("storage unavailable")
                }

            assertEquals(listOf(1L, 2L, 3L), attempted)
            assertEquals(setOf(1L, 3L), ready)
            assertEquals(1, unavailable)
        }

    @Test(timeout = 5_000L)
    fun targetedPushDoesNotWaitForUnrelatedAccountPreparation() =
        runBlocking {
            val readiness = StartupPushReadiness()
            val releaseActive = CompletableDeferred<Unit>()
            val releaseUnrelated = CompletableDeferred<Unit>()
            val attempted = mutableListOf<Long>()
            val preparation =
                async(start = CoroutineStart.UNDISPATCHED) {
                    prepareStartupAccounts(
                        accounts = listOf(1L, 2L, 3L).map(::account),
                        activeUserId = 1L,
                        onUnavailable = {},
                        preferredUserId = { readiness.preferredOwner },
                    ) { account ->
                        attempted += account.userId
                        when (account.userId) {
                            1L -> releaseActive.await()
                            2L -> releaseUnrelated.await()
                        }
                        readiness.markOwnerReady(account.userId)
                    }.also { readiness.complete() }
                }
            val targeted = async(start = CoroutineStart.UNDISPATCHED) { readiness.await(3L) }
            val wake = async(start = CoroutineStart.UNDISPATCHED) { readiness.await() }
            try {
                assertEquals(listOf(1L), attempted)
                releaseActive.complete(Unit)
                targeted.await()
                assertEquals(listOf(1L, 3L, 2L), attempted)
                assertFalse(wake.isCompleted)
                releaseUnrelated.complete(Unit)
                assertEquals(setOf(1L, 3L, 2L), preparation.await())
                wake.await()
            } finally {
                releaseActive.complete(Unit)
                releaseUnrelated.complete(Unit)
            }
        }

    @Test(timeout = 5_000L)
    fun unavailableTargetFallsBackToFullPushReadiness() =
        runBlocking {
            val readiness = StartupPushReadiness()
            val target = async(start = CoroutineStart.UNDISPATCHED) { readiness.await(3L) }
            readiness.markOwnerReady(2L)
            assertFalse(target.isCompleted)
            readiness.complete()
            target.await()
        }

    @Test
    fun activeAccountFailureAndCancellationPropagate() =
        runBlocking {
            val failure = IllegalStateException("active account unavailable")
            val cancellation = CancellationException("cancelled")
            for (error in listOf(failure, cancellation)) {
                val thrown =
                    try {
                        prepareStartupAccounts(listOf(account(1)), 1, {}) { throw error }
                        null
                    } catch (caught: Exception) {
                        caught
                    }
                assertTrue(thrown === error)
            }
        }

    @Test
    fun accountMenuItemsIsolateErrorsAndPropagateCancellationWithoutMedia() =
        runBlocking {
            val accounts = listOf(1L, 2L, 3L).map(::account)
            var errors = 0
            val items =
                buildAccountMenuItems(
                    accounts = accounts,
                    activeUserId = 1L,
                    fallbackTitle = { "Account $it" },
                    onError = { errors++ },
                ) { account ->
                    when (account.userId) {
                        1L -> {
                            AccountMenuMetadata(
                                authorized = true,
                                profile = Profile(PeerId(1L), "user", "Alice", avatarCacheKey = "av-1"),
                                mediaRepository = null,
                            )
                        }

                        2L -> {
                            throw IllegalStateException("metadata unavailable")
                        }

                        else -> {
                            AccountMenuMetadata(
                                authorized = false,
                                profile = null,
                                mediaRepository = null,
                            )
                        }
                    }
                }
            assertEquals(1, errors)
            assertEquals(3, items.size)
            assertEquals("Alice", items[0].title)
            assertTrue(items[0].active)
            assertFalse(items[0].needsSignIn)
            assertEquals("av-1", items[0].avatarCacheKey)
            assertNull(items[0].mediaRepository)

            assertEquals("Account 2", items[1].title)
            assertTrue(items[1].unavailable)
            assertFalse(items[1].active)

            assertEquals("Account 3", items[2].title)
            assertTrue(items[2].needsSignIn)
            assertFalse(items[2].unavailable)

            val cancellation = CancellationException("cancelled")
            val thrown =
                try {
                    buildAccountMenuItems(listOf(account(1L)), 1L, { "Account $it" }, {}) {
                        throw cancellation
                    }
                    null
                } catch (caught: CancellationException) {
                    caught
                }
            assertTrue(thrown === cancellation)
        }

    private fun account(id: Long) = AccountRecord(id, 1, File("session-$id"), "account-$id.db", File("media-$id"))
}
