package org.monogram

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.monogram.core.ui.DownloadSettings
import org.monogram.core.ui.DownloadState
import org.monogram.network.bridge.MtprotoClient
import java.lang.reflect.Proxy

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadSettingsConcurrencyTest {
    private data class RecordedCall(
        val lanes: Int,
        val parts: Int,
        val filePartKib: Int,
        val downloadChunkKib: Int,
    )

    private class RecordingClient {
        val calls = mutableListOf<RecordedCall>()
        private var pendingLanes = -1
        private var pendingParts = -1
        private var pendingFilePartKib = -1

        val client: MtprotoClient =
            Proxy.newProxyInstance(
                MtprotoClient::class.java.classLoader,
                arrayOf(MtprotoClient::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "applyDownloadConcurrency" -> {
                        pendingLanes = args!![0] as Int
                        pendingParts = args[1] as Int
                    }

                    "setFilePartKib" -> {
                        pendingFilePartKib = args!![0] as Int
                    }

                    "setDownloadChunkKib" -> {
                        calls += RecordedCall(
                            lanes = pendingLanes,
                            parts = pendingParts,
                            filePartKib = pendingFilePartKib,
                            downloadChunkKib = args!![0] as Int,
                        )
                    }

                    else -> Unit
                }
            } as MtprotoClient
    }

    @After
    fun tearDown() {
        DownloadSettings.resetForTests()
    }

    @Test
    fun startupAppliesPremiumTierBeforeConcurrencyOnBothNonPremiumAndPremiumAccounts() =
        runTest {
            DownloadSettings.resetForTests()
            val nonPremium = RecordingClient()
            installAndApplyDownloadSettings(
                install = { DownloadSettings.resetForTests() },
                readPremium = { false },
                setPremium = DownloadSettings::setPremium,
                readState = { DownloadSettings.state.value },
                applyToClient = { state -> applyDownloadSettingsToClient(nonPremium.client, state) },
            )
            assertEquals(listOf(RecordedCall(lanes = 2, parts = 8, filePartKib = 512, downloadChunkKib = 256)), nonPremium.calls)

            val premium = RecordingClient()
            installAndApplyDownloadSettings(
                install = { DownloadSettings.resetForTests() },
                readPremium = { true },
                setPremium = DownloadSettings::setPremium,
                readState = { DownloadSettings.state.value },
                applyToClient = { state -> applyDownloadSettingsToClient(premium.client, state) },
            )
            assertEquals(listOf(RecordedCall(lanes = 4, parts = 8, filePartKib = 512, downloadChunkKib = 256)), premium.calls)
        }

    @Test
    fun observingDownloadSettingsPropagatesTierAndStateChangesToActiveRuntimes() =
        runTest {
            DownloadSettings.resetForTests()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val observerScope = TestScope(SupervisorJob() + dispatcher)
            val activeFirst = RecordingClient()
            val activeSecond = RecordingClient()
            val states = MutableStateFlow(DownloadState(premium = false))
            try {
                observeDownloadSettingsConcurrency(
                    scope = observerScope,
                    states = states,
                    clients = { listOf(activeFirst.client, activeSecond.client) },
                )
                states.value = DownloadState(premium = true)
                runCurrent()
                val expectedPremium = RecordedCall(lanes = 4, parts = 8, filePartKib = 512, downloadChunkKib = 256)
                assertEquals(listOf(expectedPremium), activeFirst.calls)
                assertEquals(listOf(expectedPremium), activeSecond.calls)

                // Unchanged concurrency fields (autoplay toggle) must not re-apply to native clients.
                states.value = DownloadState(premium = true, autoplayGifs = false)
                runCurrent()
                assertEquals(1, activeFirst.calls.size)

                states.value = DownloadState(premium = false, autoplayGifs = false)
                runCurrent()
                val expectedFree = RecordedCall(lanes = 2, parts = 8, filePartKib = 512, downloadChunkKib = 256)
                assertEquals(listOf(expectedPremium, expectedFree), activeFirst.calls)
                assertEquals(listOf(expectedPremium, expectedFree), activeSecond.calls)
            } finally {
                observerScope.cancel()
            }
        }
}
