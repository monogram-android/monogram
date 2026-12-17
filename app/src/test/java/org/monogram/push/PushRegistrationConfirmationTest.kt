package org.monogram.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PushRegistrationConfirmationTest {
    private fun key() = PushRegistrationKey(11L, 2, "private-token", listOf(42), false, false, listOf(22L), listOf("Auto"))

    private fun PushRegistrationConfirmation.begin(key: PushRegistrationKey = key()) =
        checkNotNull(begin(key, currentGeneration()))

    @Test
    fun onlySuccessfulCurrentRegistrationCanSuppressDuplicateRpc() {
        val validity = mutableListOf<Long>()
        val state = PushRegistrationConfirmation { validity += it }
        val attempt = state.begin()
        assertFalse(state.isConfirmed(attempt, 100))
        assertTrue(state.finish(attempt, false, 100))
        assertFalse(state.isConfirmed(attempt, 100))
        assertTrue(validity.isEmpty())
        assertTrue(state.finish(attempt, true, 200))
        assertTrue(state.isConfirmed(state.begin(), 201))
        assertEquals(listOf(PushRegistrationConfirmation.REFRESH_INTERVAL_MS), validity)
    }

    @Test
    fun confirmationExpiresForPeriodicRefreshAndCannotSurviveClockRollback() {
        val state = PushRegistrationConfirmation {}
        val attempt = state.begin()
        state.finish(attempt, true, 100)
        assertTrue(state.isConfirmed(attempt, 100 + PushRegistrationConfirmation.RENEW_AFTER_MS - 1))
        assertFalse(state.isConfirmed(attempt, 100 + PushRegistrationConfirmation.RENEW_AFTER_MS))
        assertFalse(state.isConfirmed(attempt, 99))
    }

    @Test
    fun periodicCheckFollowingDelayedSuccessRenewsBeforeValidityExpires() {
        val state = PushRegistrationConfirmation {}
        val attempt = state.begin()
        val checkInterval = PushRegistrationConfirmation.RENEW_CHECK_INTERVAL_MS
        val success = checkInterval + 1L
        state.finish(attempt, true, success)
        val lastEarlyCheck = 23L * checkInterval
        assertTrue(state.isConfirmed(attempt, lastEarlyCheck))
        val nextCheck = lastEarlyCheck + checkInterval
        assertFalse(state.isConfirmed(attempt, nextCheck))
        assertTrue(nextCheck < success + PushRegistrationConfirmation.REFRESH_INTERVAL_MS)
    }

    @Test
    fun everyRegistrationParameterInvalidatesConfirmation() {
        val original = key()
        val changed = listOf(
            original.copy(accountUserId = 22),
            original.copy(tokenType = 10),
            original.copy(token = "replacement"),
            original.copy(secret = listOf(43)),
            original.copy(noMuted = true),
            original.copy(appSandbox = true),
            original.copy(otherUserIds = listOf(33)),
            original.copy(providerConfiguration = listOf("UnifiedPush", "distributor")),
        )
        for (replacement in changed) {
            val state = PushRegistrationConfirmation {}
            val old = state.begin(original)
            state.finish(old, true, 100)
            val next = state.begin(replacement)
            assertFalse(state.isConfirmed(next, 101))
            assertFalse(state.isCurrent(old))
            assertFalse(state.finish(old, true, 102))
        }
    }

    @Test
    fun lifecycleInvalidationRejectsLateSuccessAndWakesExistingPump() {
        var wakes = 0
        val state = PushRegistrationConfirmation { wakes++ }
        val old = state.begin()
        state.invalidate()
        var published = false
        assertFalse(state.finish(old, true, 100) { published = true })
        assertFalse(published)
        assertEquals(1, wakes)
        val next = state.begin()
        assertFalse(state.isConfirmed(next, 101))
        assertTrue(state.finish(next, true, 102))
        assertEquals(2, wakes)
    }

    @Test
    fun queuedTokenAcquisitionCannotCrossLifecycleGeneration() {
        val state = PushRegistrationConfirmation {}
        val beforeTokenAcquisition = state.currentGeneration()
        state.invalidate()
        assertNull(state.begin(key(), beforeTokenAcquisition))
    }

    @Test
    fun stoppedCoordinatorCannotBeReenabledByAnyCallback() {
        val state = PushRegistrationConfirmation {}
        val attempt = state.begin()
        state.invalidate(stop = true)
        state.invalidate()
        assertFalse(state.finish(attempt, true, 100))
        assertNull(state.begin(key(), state.currentGeneration()))
    }

    @Test
    fun invalidIdentityCannotConfirmAndSensitiveKeyIsNotPrintable() {
        val state = PushRegistrationConfirmation {}
        assertNull(state.begin(key().copy(accountUserId = 0), state.currentGeneration()))
        assertNull(state.begin(key().copy(token = ""), state.currentGeneration()))
        assertFalse(key().toString().contains("private-token"))
        assertFalse(key().toString().contains("42"))
    }

    @Test
    fun newTokenSupersedesInFlightRegistrationBeforeItCanPublishSuccess() {
        val state = PushRegistrationConfirmation {}
        val old = state.begin()
        val replacement = state.begin(key().copy(token = "new"))
        assertFalse(state.finish(old, true, 100) { error("obsolete publication") })
        assertTrue(state.finish(replacement, true, 101))
        assertTrue(state.isConfirmed(replacement, 102))
    }

    @Test
    fun invalidatedAttemptCannotRewritePersistedIdentity() {
        val state = PushRegistrationConfirmation {}
        val attempt = state.begin()
        var persistedToken = ""
        assertTrue(state.ifCurrent(attempt) { persistedToken = "registered" })
        state.invalidate()
        persistedToken = "cleared"
        assertFalse(state.ifCurrent(attempt) { persistedToken = "obsolete" })
        assertEquals("cleared", persistedToken)
    }

    @Test
    fun failedRenewalRevokesConfirmationAndWakesPump() {
        val validity = mutableListOf<Long>()
        val state = PushRegistrationConfirmation { validity += it }
        val attempt = state.begin()
        state.finish(attempt, true, 100)
        state.finish(attempt, false, 100 + PushRegistrationConfirmation.REFRESH_INTERVAL_MS)
        assertFalse(state.isConfirmed(attempt, 100 + PushRegistrationConfirmation.REFRESH_INTERVAL_MS))
        assertEquals(listOf(PushRegistrationConfirmation.REFRESH_INTERVAL_MS, 0L), validity)
        val restarted = PushRegistrationConfirmation {}
        assertFalse(restarted.isConfirmed(restarted.begin(), 101))
    }

    @Test
    fun foregroundRegistrationChecksRetainSameKeyUntilRefreshIsDue() {
        var wakes = 0
        val state = PushRegistrationConfirmation { wakes++ }
        val attempt = state.begin()
        state.finish(attempt, true, 100)
        repeat(3) {
            val generation = state.prepare(key())
            assertEquals(attempt.generation, generation)
            val resumed = checkNotNull(state.begin(key(), generation))
            assertTrue(state.isConfirmed(resumed, 101 + it.toLong()))
        }
        assertEquals(1, wakes)
        val expired = checkNotNull(state.begin(key(), state.prepare(key())))
        assertFalse(state.isConfirmed(expired, 100 + PushRegistrationConfirmation.REFRESH_INTERVAL_MS))
    }

    @Test
    fun preparationInvalidatesChangedConfigurationBeforeTokenAcquisition() {
        val state = PushRegistrationConfirmation {}
        val attempt = state.begin()
        state.finish(attempt, true, 100)
        val nextKey = key().copy(noMuted = true)
        val generation = state.prepare(nextKey)
        assertFalse(state.isCurrent(attempt))
        assertFalse(state.finish(attempt, true, 101))
        val next = checkNotNull(state.begin(nextKey, generation))
        assertFalse(state.isConfirmed(next, 102))
        state.prepare(null)
        assertFalse(state.isCurrent(next))
    }

    @Test
    fun failedProviderRevokesSameKeyButObsoleteFailureCannotClearReplacement() {
        val state = PushRegistrationConfirmation {}
        val attempt = state.begin()
        state.finish(attempt, true, 100)
        val generation = state.prepare(key())
        assertTrue(state.providerFailed(generation))
        assertFalse(state.isCurrent(attempt))
        val replacement = state.begin()
        state.finish(replacement, true, 101)
        assertFalse(state.providerFailed(generation) { error("obsolete provider failure") })
        assertTrue(state.isConfirmed(replacement, 102))
        state.invalidate()
        assertFalse(state.finish(replacement, true, 103))
    }
}
