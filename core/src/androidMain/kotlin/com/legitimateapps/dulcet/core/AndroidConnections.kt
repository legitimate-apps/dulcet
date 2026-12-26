package com.legitimateapps.dulcet.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking

/** Additive route storage under the saved account; no account/media rebind is exposed here. */
@OptIn(ExperimentalAtomicApi::class)
public class AndroidConnections(context: Context) {
    private val context = context.applicationContext

    init {
        val connectivity = this.context.getSystemService(ConnectivityManager::class.java)
        if (connectivity != null) ConnectionNetworkEvents.whichNetwork.store(NetworkName(tellsAll = true) { connectivity.nameOfNetwork() })
    }

    /** Called only while saving a newly allocated UUID account, before consumers start. */
    public fun initializeFreshOwnership(anchor: OwnershipAnchor): Boolean = runBlocking(AndroidDownloadController.databaseDispatcher) {
        val store = DulcetDriverFactory(context).openDulcetDatabase()
        try { initializeFreshConnectionOwnership(store.database, anchor) } finally { store.close() }
    }

    /** Call synchronously while restoring saved credentials, before starting consumers. */
    public fun restore(anchor: OwnershipAnchor): ConnectionSnapshot = withStore { ConnectionRouteRegistry.displayed(it.restore(anchor)) }

    /** UI-only subscription; it never starts network work or retains a credential. */
    public fun observeSelection(scope: CoroutineScope, changed: () -> Unit): AutoCloseable {
        val job = scope.launch { ConnectionRouteRegistry.changes.collect { changed() } }
        return AutoCloseable { job.cancel() }
    }

    public suspend fun enroll(request: ConnectionEnrollmentRequest): ConnectionEnrollmentResult = withContext(Dispatchers.IO) {
        val store = DulcetDriverFactory(context).openDulcetDatabase()
        try { ConnectionEnrollmentService(store.database, nowEpochMilliseconds = System::currentTimeMillis).enroll(request) }
        finally { store.close() }
    }

    public fun remove(anchor: OwnershipAnchor, routeId: String): ConnectionSnapshot = withStore { it.remove(anchor, routeId) }

    private fun <T> withStore(block: (ConnectionEnrollmentService) -> T): T {
        val store = DulcetDriverFactory(context).openDulcetDatabase()
        return try { block(ConnectionEnrollmentService(store.database)) } finally { store.close() }
    }
}

/**
 * Every connection has its own number, also when the phone comes back to a Wi-Fi it knows. 0: there is none. What a tunnel doesn't carry
 * itself goes over the networks below it, and those change while the tunnel stays: their numbers belong to the name.
 */
private fun ConnectivityManager.nameOfNetwork(): Long {
    val active = activeNetwork ?: return 0L
    // Some Android 11 devices throw here now and then.
    fun isTunnel(network: Network) = runCatching { getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }.getOrNull() == true
    if (!isTunnel(active)) return active.networkHandle
    @Suppress("DEPRECATION") // The callback that replaces it comes later than the first request.
    return allNetworks.filterNot(::isTunnel).map { it.networkHandle }.sorted().fold(active.networkHandle) { name, below -> 31 * name + below }
}
