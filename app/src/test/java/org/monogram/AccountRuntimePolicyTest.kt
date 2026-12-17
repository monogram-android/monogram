package org.monogram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountRuntimePolicyTest {
    @Test
    fun onlyActiveAccountIsForegroundedWhenAppIsForeground() {
        assertTrue(isAccountForeground(appForeground = true, activeUserId = 10L, userId = 10L))
        assertFalse(isAccountForeground(appForeground = true, activeUserId = 10L, userId = 20L))
        assertFalse(isAccountForeground(appForeground = false, activeUserId = 10L, userId = 10L))
        assertFalse(isAccountForeground(appForeground = false, activeUserId = 10L, userId = 20L))
        assertTrue(isAccountForeground(appForeground = true, activeUserId = null, userId = 10L))
        assertFalse(isAccountForeground(appForeground = false, activeUserId = null, userId = 10L))
    }

    @Test
    fun reconnectWakeTargetsOnlyActiveAccountAndSkipsFailedTeardowns() {
        val runtimes = listOf(10L, 20L, 30L)
        assertEquals(listOf(20L), targetReconnectWakeUserIds(runtimes, emptySet(), activeUserId = 20L))
        assertEquals(emptyList<Long>(), targetReconnectWakeUserIds(runtimes, setOf(20L), activeUserId = 20L))
        assertEquals(emptyList<Long>(), targetReconnectWakeUserIds(runtimes, emptySet(), activeUserId = 99L))
        assertEquals(listOf(10L, 30L), targetReconnectWakeUserIds(runtimes, setOf(20L), activeUserId = null))
    }

    @Test
    fun startupConnectTargetsOnlyActiveReadyAccount() {
        val ready = setOf(10L, 20L, 30L)
        assertEquals(listOf(20L), startupConnectUserIds(ready, activeUserId = 20L))
        assertEquals(emptyList<Long>(), startupConnectUserIds(ready, activeUserId = 99L))
        assertEquals(listOf(10L, 20L, 30L), startupConnectUserIds(ready, activeUserId = null))
    }
}
