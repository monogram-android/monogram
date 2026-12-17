package org.monogram.core.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executors

class RememberEnsuredFileTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun resolveAndEnsureRunOnIoDispatcher() =
        runBlocking {
            val callerThread = Thread.currentThread()
            val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "test-io") }
            val dispatcher = executor.asCoroutineDispatcher()
            try {
                val target = tmp.newFile("emoji.webp")
                var resolveThread: Thread? = null
                var ensureThread: Thread? = null
                val result = resolveOrEnsureFile(
                    demand = true,
                    resolve = { resolveThread = Thread.currentThread(); null },
                    ensure = { ensureThread = Thread.currentThread(); target },
                    ioDispatcher = dispatcher,
                )
                assertEquals(target, result)
                assertNotEquals(callerThread, resolveThread)
                assertNotEquals(callerThread, ensureThread)
            } finally {
                dispatcher.close()
            }
        }

    @Test
    fun cachedFileIsReturnedWithoutEnsuringEvenWhenDemandIsOff() =
        runBlocking {
            val target = tmp.newFile("cached.webp")
            val result = resolveOrEnsureFile(
                demand = false,
                resolve = { target },
                ensure = { error("unexpected ensure") },
            )
            assertEquals(target, result)
            assertNull(resolveOrEnsureFile(false, { null }, { error("unexpected ensure") }))
        }

    @Test
    fun cachedFileIsReturnedWithoutEnsuringWhenDemandIsOn() =
        runBlocking {
            val target = tmp.newFile("cached-demand.webp")
            assertEquals(
                target,
                resolveOrEnsureFile(true, { target }, { error("unexpected ensure") }),
            )
        }

    @Test
    fun retryResolvesFileDownloadedElsewhereBeforeEnsuringAgain() =
        runBlocking {
            val target = tmp.newFile("prefetched.webp")
            var resolutions = 0
            var attempts = 0
            val result = resolveOrEnsureFile(
                demand = true,
                resolve = { if (++resolutions == 2) target else null },
                ensure = { attempts++; null },
            )
            assertEquals(target, result)
            assertEquals(2, resolutions)
            assertEquals(1, attempts)
        }

    @Test
    fun retriesNullResultsAndStopsAfterSuccessOrThreeAttempts() =
        runBlocking {
            val target = tmp.newFile("retry.webp")
            var attempts = 0
            val result = resolveOrEnsureFile(
                demand = true,
                resolve = { null },
                ensure = { if (++attempts == 2) target else null },
            )
            assertEquals(target, result)
            assertEquals(2, attempts)

            attempts = 0
            assertNull(resolveOrEnsureFile(true, { null }, { attempts++; null }))
            assertEquals(3, attempts)
        }

    @Test
    fun cancellingDuringRetryStopsFurtherAttempts() =
        runBlocking {
            val firstAttempt = CompletableDeferred<Unit>()
            var attempts = 0
            val job = launch {
                resolveOrEnsureFile(
                    demand = true,
                    resolve = { null },
                    ensure = { attempts++; firstAttempt.complete(Unit); null },
                )
            }
            firstAttempt.await()
            job.cancelAndJoin()
            assertEquals(1, attempts)
        }
}
