package org.monogram.network.bridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

/** Connection state for one account's client. Idle and Connected need no UI label. */
enum class ConnectionStatus { Idle, Connected, WaitingForNetwork, Connecting, Updating, ConnectingToProxy }

internal fun Flow<ConnectionStatus>.withNetworkAvailability(available: Flow<Boolean>): Flow<ConnectionStatus> =
    combine(available) { status, online ->
        if (!online && status != ConnectionStatus.Idle) ConnectionStatus.WaitingForNetwork else status
    }.distinctUntilChanged()

fun defaultNetworkAvailable(context: Context): Flow<Boolean> =
    defaultNetworkStates(context).map { it.available }.distinctUntilChanged()

fun defaultNetworkReconnects(context: Context): Flow<Unit> =
    defaultNetworkStates(context).filter { it.reconnected }.map { Unit }

internal class DefaultNetworkState(initialNetwork: Long?) {
    private var current = initialNetwork

    val initial = Change(available = initialNetwork != null)

    fun available(network: Long): Change? {
        if (current == network) return null
        current = network
        return Change(available = true, reconnected = true)
    }

    fun lost(network: Long): Change? {
        if (current != network) return null
        current = null
        return Change(available = false)
    }

    data class Change(val available: Boolean, val reconnected: Boolean = false)
}

private fun defaultNetworkStates(context: Context): Flow<DefaultNetworkState.Change> =
    callbackFlow {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        if (manager == null) {
            send(DefaultNetworkState.Change(available = true))
            close()
            return@callbackFlow
        }
        val lock = Any()
        var state: DefaultNetworkState? = null
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    synchronized(lock) {
                        state?.available(network.networkHandle)?.let { trySend(it) }
                    }
                }

                override fun onLost(network: Network) {
                    synchronized(lock) {
                        state?.lost(network.networkHandle)?.let { trySend(it) }
                    }
                }
            }
        var registered = false
        try {
            synchronized(lock) {
                manager.registerDefaultNetworkCallback(callback)
                registered = true
                val initial = DefaultNetworkState(manager.activeNetwork?.networkHandle)
                state = initial
                trySend(initial.initial)
            }
            awaitClose()
        } catch (_: SecurityException) {
            send(DefaultNetworkState.Change(available = true))
        } finally {
            if (registered) manager.unregisterNetworkCallback(callback)
        }
    }.conflate()
