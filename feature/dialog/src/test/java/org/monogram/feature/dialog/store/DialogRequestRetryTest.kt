package org.monogram.feature.dialog.store

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.common.telegram.TelegramError
import org.monogram.feature.dialog.ui.DialogRequestFailure
import org.monogram.feature.dialog.ui.diagnosticLine

@OptIn(ExperimentalCoroutinesApi::class)
class DialogRequestRetryTest {
    @Test
    fun transientReadsBackOffAndStopAfterTwoRetries() = runTest {
        val times = mutableListOf<Long>()
        val retrying = mutableListOf<Boolean>()
        val failure = Outcome.Err("RPC 500: INTERNAL")
        val result = retryDialogRead(retrying::add) {
            times.add(currentTime)
            failure
        }
        assertEquals(failure, result)
        assertEquals(listOf(0L, 2_000L, 7_000L), times)
        assertEquals(listOf(true, false), retrying)
    }

    @Test
    fun cancellationStopsPendingRetryAndClearsStatus() = runTest {
        var calls = 0
        val retrying = mutableListOf<Boolean>()
        val job = launch {
            retryDialogRead(retrying::add) {
                calls++
                Outcome.Err("RPC timeout")
            }
        }
        runCurrent()
        job.cancel()
        job.join()
        assertEquals(1, calls)
        assertEquals(listOf(true, false), retrying)
    }

    @Test
    fun floodAndAuthorizationFailuresAreNotReplayed() = runTest {
        val errors = listOf("FLOOD_WAIT_17", "RPC 401: AUTH_KEY_UNREGISTERED", "RPC 500: AUTH_RESTART")
        for (raw in errors) {
            val failure = Outcome.Err(raw)
            var calls = 0
            val result = retryDialogRead({ error("Permanent failure entered backoff") }) {
                calls++
                failure
            }
            assertEquals(failure, result)
            assertEquals(1, calls)
        }
    }

    @Test
    fun diagnosticsIncludeCatalogCodeAndExcludeUnrecognizedPayload() {
        val known = DialogRequestFailure("translate-chat", TelegramError.parse("RPC 500: TRANSLATION_TIMEOUT"))
        val unknown = DialogRequestFailure("history", TelegramError.parse("RPC 400: PRIVATE_DRAFT_TEXT"))
        assertEquals("translate-chat kind=Internal code=500 rpc=TRANSLATION_TIMEOUT", known.diagnosticLine())
        assertFalse(unknown.diagnosticLine().contains("PRIVATE_DRAFT_TEXT"))
    }

    @Test
    fun diagnosticsDistinguishServerReplyFromConnectionSetup() {
        val error = TelegramError.parse("RPC 500: INTERNAL").copy(
            diagnostic = TelegramError.Diagnostic(TelegramError.Stage.Rpc, "messages.getHistory", 0),
        )
        assertEquals(
            "history kind=Internal code=500 stage=rpc request=messages.getHistory utc=1970-01-01T00:00:00Z rpc=INTERNAL",
            DialogRequestFailure("history", error).diagnosticLine(),
        )
        val connection = TelegramError.parse("connection closed").copy(
            diagnostic = TelegramError.Diagnostic(TelegramError.Stage.Connection, "connect", 0),
        )
        assertEquals(
            true,
            DialogRequestFailure("history", connection).diagnosticLine()
                .contains("stage=connection request=connect utc=1970-01-01T00:00:00Z"),
        )
    }
}
