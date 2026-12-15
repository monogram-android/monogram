package org.monogram.update

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.core.common.Outcome
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdateManagerTest {
    @Test
    fun unauthorizedPollingBacksOffInsteadOfSpinningAtFiveSeconds() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val managerScope = TestScope(SupervisorJob() + dispatcher)
            var authChecks = 0
            val manager =
                AppUpdateManager(
                    scope = managerScope,
                    isAuthorized = {
                        authChecks += 1
                        false
                    },
                    betaUpdates = { false },
                    isSupporter = { false },
                    resolveUsername = { Outcome.Err("unused") },
                    getHistoryPage = { _, _, _ -> Outcome.Err("unused") },
                    telegramDownload = { Outcome.Err("unused") },
                    cancelDownloadKey = {},
                    progress = MutableStateFlow(emptyMap()),
                    currentVersionCode = { 1 },
                    currentCommit = { "0000000" },
                    buildType = "release",
                    supportedAbis = { listOf("arm64-v8a") },
                    installer = AppUpdateInstaller { AppUpdateInstallLaunch.Failed },
                    updateDir = File(System.getProperty("java.io.tmpdir"), "app-update-test"),
                    ioDispatcher = dispatcher,
                )
            try {
                manager.start()
                runCurrent()
                advanceTimeBy(180_000)
                runCurrent()
                // Initial check + 10s + 20s + 40s + 60s + 60s = 5 checks across 3 minutes (vs 36 at 5s).
                assertTrue("Expected backed-off polling, saw $authChecks checks", authChecks <= 6)
            } finally {
                managerScope.cancel()
            }
        }
}
