package com.legitimateapps.dulcet.join

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How new devices announce themselves at home. */
internal const val JOIN_SERVICE = "_dulcet._tcp"

/** Older Androids don't say reliably which networks they are on, nor what an announcement holds. The password stays. */
val joinWorks: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

/** The Wi-Fi and Ethernet this device is on, never a VPN or a mobile network. Knows them between [start] and [stop]. */
class AndroidJoinHome(context: Context) : JoinHome {
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val networks = linkedMapOf<Network, LinkProperties>()
    private val watcher = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            synchronized(networks) { networks[network] = linkProperties }
        }

        override fun onLost(network: Network) {
            synchronized(networks) { networks.remove(network) }
        }
    }

    fun start() {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        connectivity.registerNetworkCallback(request, watcher)
    }

    /** Android tells the networks a moment after [start]. */
    suspend fun ready() {
        withTimeoutOrNull(3.seconds) { while (synchronized(networks) { networks.isEmpty() }) delay(50) }
    }

    fun stop() {
        connectivity.unregisterNetworkCallback(watcher)
        synchronized(networks) { networks.clear() }
    }

    override fun bind(socket: Socket, to: InetAddress) {
        val network = synchronized(networks) {
            // With Wi-Fi and cable both in, the one the other device is on.
            networks.entries.firstOrNull { it.value.leadsTo(to) }?.key ?: networks.keys.firstOrNull()
        } ?: throw IOException("Not at home")
        network.bindSocket(socket)
    }

    private fun LinkProperties.leadsTo(to: InetAddress): Boolean {
        val scope = (to as? Inet6Address)?.scopedInterface
        return if (scope != null) scope.name == interfaceName else routes.any { !it.isDefaultRoute && it.matches(to) }
    }

    override fun holds(own: InetAddress): Boolean = synchronized(networks) {
        // An address with its interface equals the one without only as bytes.
        networks.values.any { link -> link.linkAddresses.any { it.address.address.contentEquals(own.address) } }
    }

    override fun isBeside(other: InetAddress): Boolean = !holds(other) &&
        synchronized(networks) {
            networks.values.any { link ->
                link.routes.any { !it.isDefaultRoute && it.matches(other) && it.gateway?.isAnyLocalAddress != false }
            }
        }

    /** This device's own private addresses, the ones people have at home first: what a QR says. */
    fun addresses(): List<String> = synchronized(networks) {
        networks.values.flatMap { link -> link.linkAddresses.map { it.address } }
    }.filter { JoinConnection.atHome(it) && !it.isLinkLocalAddress }
        .sortedBy { it !is Inet4Address }
        .mapNotNull { it.hostAddress?.substringBefore('%') }
}

/**
 * Says at home that a new device waits on [port], until it is cancelled: a random name that says nothing but its [kind] and where it is
 * (see [JoinFound]), and a new one when it gets another address.
 */
suspend fun announceNewDevice(context: Context, home: AndroidJoinHome, kind: JoinKind, port: Int) {
    val app = context.applicationContext
    val nsd = (app.getSystemService(Context.NSD_SERVICE) as? NsdManager)?.takeIf { joinWorks } ?: awaitCancellation()
    // The QR works without it; the phone's list doesn't.
    withMulticast(app) {
        againAndAgain {
            var address = home.addresses().firstOrNull()
            while (address == null) {
                delay(LOOK_AT_ADDRESS)
                address = home.addresses().firstOrNull()
            }
            val random = ByteArray(4).also(SecureRandom()::nextBytes)
            val service = NsdServiceInfo().apply {
                serviceName = JoinFound.name(kind, port, random, InetAddress.getByName(address))
                serviceType = JOIN_SERVICE
                setPort(port)
                setAttribute("v", "1")
                setAttribute("k", kind.wire)
            }
            coroutineScope {
                val announcing = launch { nsd.announce(service) }
                while (announcing.isActive && home.addresses().firstOrNull() == address) delay(LOOK_AT_ADDRESS)
                announcing.cancel()
            }
        }
    }
}

private const val LOOK_AT_ADDRESS = 1_000L

/** Until it is cancelled or the system refuses. */
private suspend fun NsdManager.announce(service: NsdServiceInfo) {
    val failed = CompletableDeferred<Unit>()
    val listener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) = Unit

        override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

        override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) {
            failed.complete(Unit)
        }

        override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
    }
    if (!quietly { registerService(service, NsdManager.PROTOCOL_DNS_SD, listener) }) return
    try {
        failed.await()
    } finally {
        quietly { unregisterService(listener) }
    }
}

/** The new devices announced at home right now, for as long as somebody collects. When the system stops looking, it is asked again. */
fun newDevices(context: Context): Flow<Set<JoinFound>> {
    val app = context.applicationContext
    val nsd = (app.getSystemService(Context.NSD_SERVICE) as? NsdManager)?.takeIf { joinWorks } ?: return flowOf(emptySet())
    return channelFlow {
        withMulticast(app) {
            var known = emptySet<JoinFound>()
            againAndAgain { known = Announced(nsd, known) { send(it) }.listen() }
        }
    }.conflate()
}

/** Some Wi-Fi chips drop what isn't sent to this device alone, unless somebody asks for it. */
private suspend fun withMulticast(context: Context, work: suspend () -> Unit) {
    val lock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.createMulticastLock("dulcet:join")
    quietly { lock?.acquire() }
    try {
        work()
    } finally {
        quietly { lock?.release() }
    }
}

/**
 * One search, from its start until the system ends it or a new one is due. Somebody can announce any number of names, so it keeps only so
 * many. [before]: who the last search knew; they stay until this one has had its first answers.
 */
private class Announced(
    private val nsd: NsdManager,
    @Volatile private var before: Set<JoinFound>,
    private val tell: suspend (Set<JoinFound>) -> Unit
) {
    private val names = linkedMapOf<String, JoinFound>()
    private val news = Channel<Unit>(Channel.CONFLATED)
    private val ended = CompletableDeferred<Unit>()

    /** Somebody had to make room: the system names everybody again only in a new search. */
    private val full = CompletableDeferred<Unit>()

    private val listener = object : NsdManager.DiscoveryListener {
        override fun onServiceFound(service: NsdServiceInfo) {
            val name = service.serviceName.orEmpty()
            val one = JoinFound.parse(name) ?: return
            synchronized(names) {
                if (name !in names && names.size >= MOST_NAMES) {
                    names.remove(names.keys.random())
                    full.complete(Unit)
                }
                names[name] = one
            }
            news.trySend(Unit)
        }

        override fun onServiceLost(service: NsdServiceInfo) {
            synchronized(names) { names.remove(service.serviceName) }
            news.trySend(Unit)
        }

        override fun onDiscoveryStarted(type: String) = Unit

        override fun onDiscoveryStopped(type: String) {
            ended.complete(Unit)
        }

        override fun onStartDiscoveryFailed(type: String, error: Int) {
            ended.complete(Unit)
        }

        override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
    }

    private fun known() = before + synchronized(names) { names.values.toSet() }

    /** Returns who it knew at its end. */
    suspend fun listen(): Set<JoinFound> = coroutineScope {
        if (!quietly { nsd.discoverServices(JOIN_SERVICE, NsdManager.PROTOCOL_DNS_SD, listener) }) {
            tell(emptySet())
            return@coroutineScope emptySet()
        }
        val telling = launch {
            for (change in news) tell(known())
        }
        val again = launch {
            delay(FIRST_ANSWERS)
            before = emptySet()
            news.trySend(Unit)
            if (ASKS_ON) full.await()
            delay(SEARCH_AGAIN)
            ended.complete(Unit)
        }
        try {
            ended.await()
        } finally {
            telling.cancel()
            again.cancel()
            quietly { nsd.stopServiceDiscovery(listener) }
        }
        known()
    }

    private companion object {
        const val MOST_NAMES = 256
        const val FIRST_ANSWERS = 3_000L
        const val SEARCH_AGAIN = 17_000L

        /**
         * Android 14 asks the network every 20 seconds. Before, the system asks less and less, in the end once an hour, and one announcement
         * lost on the Wi-Fi would hide a device that long; so there a new search begins as often.
         */
        val ASKS_ON = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    }
}

/** Does [work] again whenever it ends, with growing pauses. */
private suspend fun againAndAgain(work: suspend () -> Unit): Nothing {
    var pause = 2_000L
    while (true) {
        val begun = SystemClock.elapsedRealtime()
        work()
        pause = if (SystemClock.elapsedRealtime() - begun > 15_000) 2_000 else minOf(pause * 2, 60_000)
        delay(pause)
    }
}

/** The system throws when it takes a call amiss, for example one that ends something it has already ended. */
private inline fun quietly(work: () -> Unit): Boolean = try {
    work()
    true
} catch (_: IllegalArgumentException) {
    false
} catch (_: IllegalStateException) {
    false
} catch (_: SecurityException) {
    false
}
