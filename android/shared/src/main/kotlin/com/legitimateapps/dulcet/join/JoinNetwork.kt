package com.legitimateapps.dulcet.join

import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** The Wi-Fi or cable at home, as the system knows it. Mobile networks use private addresses too, so an address alone doesn't tell. */
interface JoinHome {
    /** Makes a new connection to [to] go out over it. Android: `Network.bindSocket`. Throws an IOException when there is none. */
    fun bind(socket: Socket, to: InetAddress)

    /** Whether this device has [own] on it, for a connection that came in there. */
    fun holds(own: InetAddress): Boolean

    /** Whether [other] is a different device on the same network, with no router between. */
    fun isBeside(other: InetAddress): Boolean
}

/**
 * Frames of 4 bytes length and at most 16 KB, over TCP on the home network. It reads all the time, so that it knows at once
 * when the other side leaves, and it never lives longer than its time limit.
 */
class JoinConnection internal constructor(private val socket: Socket) : JoinChannel {
    private val frames = Channel<ByteArray>(MOST_WAITING)
    private var timer: ScheduledFuture<*>? = null
    private var over = false
    private var goodbyes = listOf<() -> Unit>()

    internal var stage = JoinStage.ARRIVED
        @Synchronized get
        private set
    internal var whenProven: () -> Unit = {}

    init {
        socket.tcpNoDelay = true
        socket.keepAlive = true
        reached(JoinStage.ARRIVED)
        thread(isDaemon = true, name = "join") { read() }
    }

    override suspend fun send(frame: ByteArray) = withContext(Dispatchers.IO) {
        if (frame.size > LONGEST) throw IOException("Frame too long")
        socket.getOutputStream().run {
            write(ByteBuffer.allocate(4 + frame.size).putInt(frame.size).put(frame).array())
            flush()
        }
    }

    private fun read() {
        try {
            val input = DataInputStream(socket.getInputStream().buffered())
            while (true) {
                val length = input.readInt()
                if (length !in 1..LONGEST) break
                // Full: the other side doesn't wait for its turn.
                if (frames.trySend(ByteArray(length).also(input::readFully)).isFailure) break
            }
        } catch (_: IOException) {
            // The other side left, or we did.
        }
        end()
    }

    /** The next frame, also one that came before the other side left. */
    override suspend fun receive(): ByteArray = try {
        frames.receive()
    } catch (_: ClosedReceiveChannelException) {
        throw IOException("Gone")
    }

    override fun reached(stage: JoinStage) {
        val first = synchronized(this) {
            if (over) return
            val first = stage == JoinStage.PROVEN && this.stage != JoinStage.PROVEN
            this.stage = maxOf(this.stage, stage)
            if (stage != JoinStage.GREETED) {
                timer?.cancel(false)
                timer = clock.schedule(::close, LIMIT_SECONDS, TimeUnit.SECONDS)
            }
            first
        }
        if (first) whenProven()
    }

    /** Where the other side is. */
    internal val place: InetAddress = socket.inetAddress

    /** Runs once, at once if it is closed already. */
    fun whenClosed(work: () -> Unit) {
        val now = synchronized(this) { over.also { if (!it) goodbyes = goodbyes + work } }
        if (now) work()
    }

    override fun close() {
        while (frames.tryReceive().isSuccess) Unit
        end()
    }

    private fun end() {
        val all = synchronized(this) {
            if (over) return
            over = true
            timer?.cancel(false)
            goodbyes
        }
        frames.close()
        try {
            socket.close()
        } catch (_: IOException) {
            // Already gone.
        }
        all.forEach { it() }
    }

    companion object {
        internal const val LONGEST = 16_384
        private const val MOST_WAITING = 4
        private const val LIMIT_SECONDS = 300L
        private val clock = ScheduledThreadPoolExecutor(1) { work -> Thread(work, "join-limit").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }

        /** Opens a connection to a device that was found or scanned. Nothing outside the home network is ever reached. */
        suspend fun open(address: InetAddress, port: Int, home: JoinHome): JoinConnection = open(address, port, home, false)

        internal suspend fun open(address: InetAddress, port: Int, home: JoinHome, allowLoopback: Boolean): JoinConnection {
            if (!atHome(address, allowLoopback)) throw IOException("Not on the home network")
            val socket = Socket()
            var connection: JoinConnection? = null
            try {
                socket.reach(address, port, home)
                return JoinConnection(socket).also { connection = it }
            } catch (_: IOException) {
                // The system's own words hold the address.
                throw IOException("Not reached")
            } finally {
                if (connection == null) socket.close()
            }
        }

        /** A connect that waits for nobody ends with whoever wanted it: only closing the socket wakes it. */
        private suspend fun Socket.reach(address: InetAddress, port: Int, home: JoinHome) = suspendCancellableCoroutine { waiting ->
            waiting.invokeOnCancellation { close() }
            Dispatchers.IO.dispatch(waiting.context) {
                waiting.resumeWith(
                    runCatching {
                        home.bind(this, address)
                        connect(InetSocketAddress(address, port), 5_000)
                    }
                )
            }
        }

        /** Private and link-local addresses only. 100.64/10 is left out: mobile networks use it too. */
        fun atHome(address: InetAddress): Boolean = atHome(address, false)

        internal fun atHome(address: InetAddress, allowLoopback: Boolean): Boolean {
            val b = address.address
            val own = if (address is Inet4Address) address.isSiteLocalAddress else (b[0].toInt() and 0xfe) == 0xfc
            return own || address.isLinkLocalAddress || (allowLoopback && address.isLoopbackAddress)
        }
    }
}

/** Where a new device waits for signed-in ones while its first page is open. The app announces [port] under a random name. */
class JoinDoor internal constructor(private val home: JoinHome, private val allowLoopback: Boolean) {
    constructor(home: JoinHome) : this(home, false)

    private val server = ServerSocket(0)
    private val arrivals = Channel<JoinConnection>(MOST)
    private val open = mutableListOf<Pair<InetAddress, JoinConnection>>()
    private var closed = false
    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true, name = "join-door") {
            var failures = 0
            while (!server.isClosed) {
                try {
                    accept(server.accept())
                    failures = 0
                } catch (_: IOException) {
                    // One connection went wrong, or the door itself; then whoever waits at it opens another.
                    if (++failures >= MOST_FAILURES) {
                        close()
                    } else if (!server.isClosed) {
                        Thread.sleep(200)
                    }
                }
            }
        }
    }

    /** The next one from the home network. Throws an IOException when the door is closed. */
    suspend fun next(): JoinConnection = try {
        arrivals.receive()
    } catch (_: ClosedReceiveChannelException) {
        throw IOException("Closed")
    }

    private fun accept(socket: Socket) {
        val from = socket.inetAddress
        val connection = try {
            if (JoinConnection.atHome(from, allowLoopback) && home.holds(socket.localAddress)) JoinConnection(socket) else null
        } catch (_: IOException) {
            null
        }
        if (connection == null) return socket.close()
        // One is in: nobody else has business here now.
        connection.whenProven = { keep { it === connection } }
        if (!place(from, connection)) return connection.close()
        // Closing it here as well would throw away what the other side said last, its "no" for one.
        connection.whenClosed { synchronized(open) { open.removeAll { it.second === connection } } }
        if (arrivals.trySend(connection).isFailure) connection.close()
    }

    /**
     * When full, whoever got least far and has been here longest goes, so that somebody holding every place can't lock the real
     * device out. While one is in, nobody else gets a place.
     */
    private fun place(from: InetAddress, connection: JoinConnection): Boolean {
        val gone = mutableListOf<JoinConnection>()
        val room = synchronized(open) {
            fun free(among: List<Pair<InetAddress, JoinConnection>>): Boolean =
                among.filter { it.second.stage != JoinStage.PROVEN }.minByOrNull { it.second.stage }
                    ?.also {
                        open.remove(it)
                        gone += it.second
                    } != null
            var room = !closed && open.none { it.second.stage == JoinStage.PROVEN }
            while (room && open.count { it.first == from } >= MOST_PER_ADDRESS) room = free(open.filter { it.first == from })
            while (room && open.size >= MOST) room = free(open)
            if (room) open += from to connection
            room
        }
        gone.forEach { it.close() }
        return room
    }

    private fun keep(wanted: (JoinConnection) -> Boolean) {
        val gone = synchronized(open) { open.filterNot { wanted(it.second) }.also { open.removeAll(it) } }
        gone.forEach { it.second.close() }
    }

    fun close() {
        synchronized(open) { closed = true }
        server.close()
        arrivals.close()
        keep { false }
    }

    private companion object {
        const val MOST = 8
        const val MOST_FAILURES = 10
        const val MOST_PER_ADDRESS = 2
    }
}

/** What a new device's QR holds: where to reach it at home and a secret for one use. Never a server. */
data class JoinTicket(val kind: JoinKind, val port: Int, val addresses: List<String>, val secret: JoinSecret) {
    val text: String
        get() {
            var b = byteArrayOf(kind.ordinal.toByte(), (port shr 8).toByte(), port.toByte()) + secret.bytes
            // A link-local address says nothing without the interface it belongs to.
            addresses.mapNotNull(::literal).filterNot { it.isLinkLocalAddress }.take(3).forEach {
                b =
                    b + it.address.size.toByte() + it.address
            }
            return START + encode(b)
        }

    override fun toString() = "JoinTicket(REDACTED)"

    companion object {
        /**
         * A web address, so that the phone's own camera reads it and opens Dulcet. What stands behind "#" never leaves the phone, and
         * without Dulcet a page says what to do.
         */
        private const val START = "https://getdulcet.com/join/#q1."

        /** The first version with these squares showed them like this. */
        private const val OLDER_START = "dulcet-join:q1."

        /** Dulcet's, though maybe from a newer version than this one. */
        fun isOurs(text: String): Boolean = text.startsWith("dulcet-join:") || text.startsWith("https://getdulcet.com/join/")

        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

        fun parse(text: String): JoinTicket? {
            val start = listOf(START, OLDER_START).find(text::startsWith) ?: return null
            if (text.length >= 200) return null
            val b = decode(text.removePrefix(start)) ?: return null
            if (b.size < 19) return null
            val kind = JoinKind.entries.getOrNull(b[0].toInt()) ?: return null
            val port = ((b[1].toInt() and 0xff) shl 8) or (b[2].toInt() and 0xff)
            val addresses = mutableListOf<String>()
            var at = 19
            while (at < b.size) {
                val length = b[at].toInt()
                if ((length != 4 && length != 16) || at + length >= b.size) return null
                addresses += InetAddress.getByAddress(b.copyOfRange(at + 1, at + 1 + length)).hostAddress ?: return null
                at += length + 1
            }
            if (port == 0 || addresses.isEmpty()) return null
            return JoinSecret.qr(b.copyOfRange(3, 19))?.let { JoinTicket(kind, port, addresses, it) }
        }

        /** An address written out, never a name that would be looked up. */
        internal fun literal(address: String): InetAddress? = if (address.isNotEmpty() &&
            address.all { it in "0123456789abcdefABCDEF.:" } &&
            (':' in address || address.count { it == '.' } == 3)
        ) {
            runCatching { InetAddress.getByName(address) }.getOrNull()
        } else {
            null
        }

        /** URL-safe Base64 without padding: java.util.Base64 is missing before Android 8. */
        private fun encode(bytes: ByteArray): String = buildString {
            for (i in bytes.indices step 3) {
                val n = (0..2).fold(0) { sum, k -> (sum shl 8) or ((bytes.getOrNull(i + k)?.toInt() ?: 0) and 0xff) }
                repeat(minOf(3, bytes.size - i) + 1) { k -> append(ALPHABET[(n shr (18 - 6 * k)) and 63]) }
            }
        }

        private fun decode(text: String): ByteArray? {
            val values = text.map { ALPHABET.indexOf(it).also { v -> if (v < 0) return null } }
            if (values.size % 4 == 1) return null
            val out = java.io.ByteArrayOutputStream()
            for (group in values.chunked(4)) {
                val n = (0..3).fold(0) { sum, k -> (sum shl 6) or (group.getOrNull(k) ?: 0) }
                repeat(group.size - 1) { k -> out.write((n shr (16 - 8 * k)) and 0xff) }
            }
            return out.toByteArray()
        }
    }
}
