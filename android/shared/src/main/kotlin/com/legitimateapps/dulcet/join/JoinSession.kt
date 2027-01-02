package com.legitimateapps.dulcet.join

import com.legitimateapps.dulcet.join.JoinExchange.Role
import com.legitimateapps.dulcet.join.JoinExchange.Secret
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** How far a connection got. A full place gives up the least far first, and never a proven one. */
enum class JoinStage { ARRIVED, GREETED, ASKED, PROVEN }

/** Whole frames between two devices, in order. The network and the tests each bring their own. */
interface JoinChannel {
    suspend fun send(frame: ByteArray)

    /** Throws an IOException when the other side is gone. */
    suspend fun receive(): ByteArray

    /** A connection has a time limit of its own; ASKED and PROVEN start it anew. */
    fun reached(stage: JoinStage)

    fun close()
}

enum class JoinKind(val wire: String) {
    PHONE("phone"),
    TABLET("tablet"),
    TV("tv"),
    COMPUTER("computer");

    companion object {
        fun of(wire: String?): JoinKind = entries.firstOrNull { it.wire == wire } ?: COMPUTER
    }
}

/**
 * What a device says about itself before anything is proven. The name is one somebody gave it in the app, or its model:
 * never the system's device name, which often holds a person's.
 */
data class JoinDevice(val kind: JoinKind, val name: String) {
    override fun toString() = "JoinDevice($kind, REDACTED)"
}

/** What the signed-in device hands over once the line is proven. */
@Serializable
data class JoinServer(
    val urls: List<String>,
    /** The server's own id; empty with [password]. */
    val id: String,
    val user: String,
    /** The new device has to ask for the password: this server gives out no keys. */
    val password: Boolean,
) {
    /** Both sides use only this: where there is an https address, a plain one would let somebody on the Wi-Fi get in the middle. */
    internal fun safest(): JoinServer =
        copy(urls = urls.filter { it.startsWith("https://", ignoreCase = true) }.ifEmpty { urls }.take(4))

    override fun toString() = "JoinServer(REDACTED)"
}

/** The six digits, or the 16 bytes a QR holds. */
class JoinSecret private constructor(internal val by: Secret, internal val bytes: ByteArray) {
    val digits: String? get() = if (by == Secret.CODE) bytes.decodeToString() else null

    override fun equals(other: Any?) = other is JoinSecret && by == other.by && java.security.MessageDigest.isEqual(bytes, other.bytes)

    override fun hashCode() = bytes.contentHashCode()

    override fun toString() = "JoinSecret(REDACTED)"

    companion object {
        /** As somebody typed it: "482 913", also with other scripts' digits. Null until it is six digits, so that a slip costs no try. */
        fun typed(text: String): JoinSecret? {
            val digits = text.filterNot { it.isWhitespace() || it == '-' }.map { Character.digit(it, 10) }
            return if (digits.size == 6 &&
                digits.all { it in 0..9 }
            ) {
                JoinSecret(Secret.CODE, digits.joinToString("").encodeToByteArray())
            } else {
                null
            }
        }

        fun qr(bytes: ByteArray): JoinSecret? = if (bytes.size == 16) JoinSecret(Secret.QR, bytes) else null

        internal fun fresh(by: Secret): JoinSecret =
            requireNotNull(if (by == Secret.CODE) typed(JoinExchange.newCode()) else qr(JoinExchange.newBytes()))
    }
}

/**
 * The code or QR on a screen with its limits. It belongs to the screen, not to a connection: every connection shares one,
 * and each try is counted and checked under one lock. [now] in milliseconds must be a clock nobody can set and that goes on while
 * the device sleeps: Android passes SystemClock.elapsedRealtime.
 */
class JoinScreen internal constructor(private val by: Secret, private val now: () -> Long, private val fresh: () -> JoinSecret) {
    constructor(by: Secret, now: () -> Long) : this(by, now, { JoinSecret.fresh(by) })

    private var secret: JoinSecret? = null
    private var until = 0L
    private var wrong = 0
    private var wrongInAll = 0
    private var typing = 0

    private fun good() = now() < until + (if (by == Secret.CODE && typing > 0) LIFETIME else 0) &&
        (by == Secret.QR || (wrong < TRIES_PER_CODE && wrongInAll < TRIES_IN_ALL))

    /** What the screen shows now, a new one when the old is used up. Null: too many wrong tries, quiet until [openedByPerson]. */
    @Synchronized
    fun show(): JoinSecret? {
        secret?.takeIf { good() }?.let { return it }
        secret = null
        if (by == Secret.CODE && wrongInAll >= TRIES_IN_ALL) return null
        until = now() + LIFETIME
        wrong = 0
        return fresh().also { secret = it }
    }

    /** How long what is on the screen is still good for; 0 when nothing is. */
    @Synchronized
    internal fun left(): Long = if (secret != null && good()) maxOf(0, until - now()) else 0

    /** What stood on the screen is worth nothing from now on. Wrong tries still count. */
    @Synchronized
    internal fun discard() {
        secret = null
    }

    /** Only from a press on this device, or its page coming up: the count of wrong tries starts again. */
    @Synchronized
    fun openedByPerson() {
        wrongInAll = 0
    }

    /**
     * Somebody was asked to type this code, and has done so or gone. It doesn't change under their fingers: it stays good for five
     * more minutes at most.
     */
    @Synchronized
    internal fun typing(begins: Boolean) {
        typing += if (begins) 1 else -1
    }

    /**
     * One try. Counted before it is checked; nothing is checked for a secret that isn't on the screen any more. A right one uses the
     * secret up before anybody hears of it.
     */
    @Synchronized
    internal fun <T : Any> attempt(tried: JoinSecret, check: () -> T?): T? {
        if (tried != secret || !good()) return null
        wrong++
        wrongInAll++
        return check()?.also {
            secret = null
            wrong = 0
            wrongInAll = 0
        }
    }

    companion object {
        const val LIFETIME = 300_000L
        const val TRIES_PER_CODE = 3
        const val TRIES_IN_ALL = 10
    }
}

/**
 * One side of a connection between a new device (joiner) and a signed-in one (helper). The app drives it from one coroutine.
 * Whatever goes wrong ends the connection; there is nothing to repair.
 */
class JoinSession(val role: Role, private val me: JoinDevice, private val app: String, private val channel: JoinChannel) {
    enum class Failure { NOT_UNDERSTOOD, TOO_MANY_TRIES, REFUSED, GONE }

    class SessionException(val failure: Failure) : Exception(failure.name)

    enum class Answer { PROVEN, WRONG, WRONG_NEW_CODE }

    enum class Outcome { SIGNED_IN, ASKED_FOR_PASSWORD, NOT_REACHED, SOMETHING_ELSE_MAY_BE_IN, NO_ANSWER }

    /** Who shows the secret, and whether it is a code or a QR. */
    data class Way(val shows: Role, val by: Secret) {
        companion object {
            /** How two devices go about a code: whoever has a keyboard types, the new device first. Null: two televisions, neither types. */
            fun code(helper: JoinKind, joiner: JoinKind): Way? = when (joiner) {
                JoinKind.PHONE, JoinKind.TABLET -> Way(Role.HELPER, Secret.CODE)
                JoinKind.COMPUTER -> Way(if (helper == JoinKind.TV) Role.HELPER else Role.JOINER, Secret.CODE)
                JoinKind.TV -> if (helper == JoinKind.TV) null else Way(Role.JOINER, Secret.CODE)
            }
        }
    }

    @Serializable
    internal data class Message(
        val t: String,
        val v: Int? = null,
        val app: String? = null,
        val kind: String? = null,
        val name: String? = null,
        val nonce: String? = null,
        val shows: String? = null,
        val by: String? = null,
        val share: String? = null,
        val tag: String? = null,
        val fresh: Boolean? = null,
        val server: JoinServer? = null,
        val code: String? = null,
        val ok: Boolean? = null
    )

    private class Hello(val bytes: ByteArray, val nonce: ByteArray)

    private var mine: Hello? = null
    private var theirs: Hello? = null
    private var peer: JoinDevice? = null
    private var way: Way? = null
    private var line: JoinLine? = null
    private var offered: ByteArray? = null
    private var wrongTyped = 0

    /** Helper: the server was asked to let something in and hasn't said no. Whatever goes wrong now, somebody has to hear of it. */
    @Volatile
    internal var mayBeIn = false
        private set

    /** From the moment the right code or QR was checked. */
    @Volatile
    internal var proven = false
        private set

    fun close() = channel.close()

    // Before the code

    /** Joiner: speaks first, and hears who is there and how it goes on. The helper may let a person choose first. */
    suspend fun greet(): Pair<JoinDevice, Way> {
        sayHello()
        val peer = hearHello(PERSON)
        return peer to understood(way)
    }

    /** Helper: who is there, before deciding how to go on with [answer]. */
    suspend fun meet(): JoinDevice = hearHello()

    /** Helper: how it goes on. */
    suspend fun answer(way: Way) {
        this.way = way
        sayHello()
    }

    private suspend fun sayHello() {
        val nonce = JoinExchange.newBytes()
        val said = if (role == Role.HELPER) understood(way) else null
        val hello = Message(
            t = "hello",
            v = 1,
            app = app,
            kind = me.kind.wire,
            name = me.name,
            nonce = nonce.hex(),
            shows = said?.shows?.wire,
            by = said?.by?.wire
        )
        val bytes = encode(hello)
        mine = Hello(bytes, nonce)
        put(bytes)
    }

    private suspend fun hearHello(patience: Long = MACHINE): JoinDevice {
        val bytes = take(patience)
        val m = decode(bytes)
        val nonce = m.nonce?.bytes()
        if (m.t != "hello" || m.v != 1 || m.app != app || nonce?.size != JoinExchange.NONCE_LENGTH) fail(Failure.NOT_UNDERSTOOD)
        val heard = JoinDevice(JoinKind.of(m.kind), clean(m.name))
        var how = way
        if (role == Role.JOINER) {
            val shows = understood(Role.entries.firstOrNull { it.wire == m.shows })
            val by = understood(Secret.entries.firstOrNull { it.wire == m.by })
            if (by == Secret.QR && shows != Role.JOINER) fail(Failure.NOT_UNDERSTOOD)
            how = Way(shows, by)
        }
        // Between two tries nobody turns into somebody else.
        if (peer != null && (peer != heard || how != way)) fail(Failure.NOT_UNDERSTOOD)
        theirs = Hello(bytes, nonce)
        peer = heard
        way = how
        channel.reached(JoinStage.GREETED)
        return heard
    }

    private suspend fun again() {
        if (role == Role.JOINER) {
            sayHello()
            hearHello()
        } else {
            hearHello()
            sayHello()
        }
    }

    // The code or the QR

    /**
     * The side that types or scans, before every try: asks the other screen to show its code. False: it can't right now (a film is
     * on, or too many tries); ask again after a moment.
     */
    suspend fun askForCode(): Boolean {
        if (way?.shows == role) fail(Failure.NOT_UNDERSTOOD)
        send(Message("want"))
        val m = receive()
        if (m.t == "quiet") return false
        if (m.t != "code") fail(Failure.NOT_UNDERSTOOD)
        offered = understood(m.share?.bytes())
        channel.reached(JoinStage.ASKED)
        return true
    }

    /** The side that typed or scanned. Ends after three wrong tries: a false screen doesn't count for us. */
    suspend fun enter(secret: JoinSecret): Answer {
        if (way?.shows == role || way?.by != secret.by) fail(Failure.NOT_UNDERSTOOD)
        val share = understood(offered)
        offered = null
        val side = side(secret)
        val result = orNull { side.finish(share) } ?: fail(Failure.REFUSED)
        send(Message("try", share = side.share.hex(), tag = result.tag.hex()))
        val m = receive()
        if (m.t == "wrong") {
            wrongTyped++
            if (wrongTyped >= JoinScreen.TRIES_PER_CODE || secret.by != Secret.CODE) fail(Failure.TOO_MANY_TRIES)
            again()
            return if (m.fresh == true) Answer.WRONG_NEW_CODE else Answer.WRONG
        }
        if (m.t != "ok") fail(Failure.NOT_UNDERSTOOD)
        val tag = understood(m.tag?.bytes())
        line = understood(orNull { result.confirm(tag) })
        proven = true
        channel.reached(JoinStage.PROVEN)
        return Answer.PROVEN
    }

    /**
     * The side whose screen shows the code or the QR. [wanted] runs when the other side asks: it brings the code up and returns it, or
     * null to stay quiet. Returns when the other side has proven it. A QR can't be guessed, so one wrong answer ends it.
     */
    suspend fun show(screen: JoinScreen, wanted: suspend () -> JoinSecret?) {
        val way = understood(way?.takeIf { it.shows == role })
        var rounds = 0
        while (rounds < JoinScreen.TRIES_IN_ALL) {
            if (receive(PERSON).t != "want") fail(Failure.NOT_UNDERSTOOD)
            val secret = wanted()
            if (secret == null) {
                send(Message("quiet"))
                delay(1_000) // Nobody keeps us busy by asking.
                continue
            }
            if (secret.by != way.by) fail(Failure.NOT_UNDERSTOOD)
            rounds++
            if (check(screen, secret)) return
            if (secret.by == Secret.QR) {
                send(Message("wrong"))
                fail(Failure.REFUSED)
            }
            send(Message("wrong", fresh = wanted() != secret))
            again()
        }
        fail(Failure.TOO_MANY_TRIES)
    }

    private suspend fun check(screen: JoinScreen, secret: JoinSecret): Boolean {
        val side = side(secret)
        channel.reached(JoinStage.ASKED)
        send(Message("code", share = side.share.hex()))
        screen.typing(true)
        val (own, proven) = try {
            val m = receive(PERSON)
            if (m.t != "try") fail(Failure.NOT_UNDERSTOOD)
            val share = understood(m.share?.bytes())
            val tag = understood(m.tag?.bytes())
            screen.attempt(secret) { orNull { side.finish(share).let { it.tag to it.confirm(tag) } } }
        } finally {
            screen.typing(false)
        } ?: return false
        this.proven = true
        channel.reached(JoinStage.PROVEN)
        send(Message("ok", tag = own.hex()))
        line = proven
        return true
    }

    private fun side(secret: JoinSecret): JoinExchange.Side {
        val joiner = understood(if (role == Role.JOINER) mine else theirs)
        val helper = understood(if (role == Role.JOINER) theirs else mine)
        val way = understood(way)
        return orNull {
            JoinExchange.Side(role, secret.bytes, way.by, app, way.shows, joiner.nonce, helper.nonce, joiner.bytes, helper.bytes)
        } ?: fail(Failure.REFUSED)
    }

    private inline fun <T> orNull(work: () -> T): T? = try {
        work()
    } catch (_: JoinExchange.JoinException) {
        null
    }

    // Over the proven line

    /** Joiner: the name to ask about on the other screen, then what it hands over. Throws REFUSED on "Not now". */
    suspend fun receiveServer(name: String): JoinServer {
        sealed(Message("device", name = name))
        val m = opened(PERSON)
        if (m.t == "no") fail(Failure.REFUSED)
        if (m.t != "server") fail(Failure.NOT_UNDERSTOOD)
        return understood(m.server).safest()
    }

    /** Joiner: has the helper approve this device's own request. Null: the helper couldn't tell what became of it. */
    suspend fun approve(code: String): Boolean? {
        sealed(Message("request", code = code))
        val m = opened(SERVER)
        if (m.t != "approved") fail(Failure.NOT_UNDERSTOOD)
        return m.ok
    }

    /** Joiner: in, or its own request was never approved although the helper approved one. */
    suspend fun finish(signedIn: Boolean) = sealed(Message("done", ok = signedIn))

    /** Helper: the new device's name for "Let ... in?". */
    suspend fun joinerName(): String = opened().let { if (it.t == "device") clean(it.name) else fail(Failure.NOT_UNDERSTOOD) }

    suspend fun refuse() = sealed(Message("no"))

    /**
     * Helper: hands over, approves one request, and says how it ended. [approve] gets the server's code for the joiner's own request; null
     * when the server's answer got lost, because then it may have been a yes.
     */
    suspend fun handOver(server: JoinServer, approve: suspend (String) -> Boolean?): Outcome {
        sealed(Message("server", server = server.safest()))
        if (server.password) {
            // Nothing was approved here, so a device that just leaves is no reason for a warning.
            val end = orGone { opened(SERVER) }
            return if (end?.t == "done" && end.ok == true) Outcome.ASKED_FOR_PASSWORD else Outcome.NOT_REACHED
        }
        val m = opened(SERVER)
        if (m.t == "done") return Outcome.NOT_REACHED
        val code = m.code
        if (m.t != "request" || code == null || !code.matches(SERVER_CODE)) fail(Failure.NOT_UNDERSTOOD)
        mayBeIn = true
        val approved = approve(code)
        if (approved == false) {
            mayBeIn = false
            orGone { sealed(Message("approved", ok = false)) }
            fail(Failure.REFUSED)
        }
        // From here on something may be in, so a broken line is an outcome of its own and no plain error.
        val end = orGone {
            sealed(Message("approved", ok = approved))
            opened(SERVER)
        } ?: return Outcome.NO_ANSWER
        return when {
            end.t == "done" && end.ok == true -> Outcome.SIGNED_IN
            approved == null -> Outcome.NO_ANSWER
            else -> Outcome.SOMETHING_ELSE_MAY_BE_IN
        }
    }

    private inline fun <T> orGone(work: () -> T): T? = try {
        work()
    } catch (_: SessionException) {
        null
    }

    // Frames

    private fun fail(failure: Failure): Nothing {
        channel.close()
        throw SessionException(failure)
    }

    private fun <T : Any> understood(value: T?): T = value ?: fail(Failure.NOT_UNDERSTOOD)

    private suspend fun put(bytes: ByteArray) = try {
        channel.send(bytes)
    } catch (_: IOException) {
        fail(Failure.GONE)
    }

    private suspend fun take(patience: Long): ByteArray = try {
        withTimeoutOrNull(patience) { channel.receive() }
    } catch (_: IOException) {
        null
    } ?: fail(Failure.GONE)

    private suspend fun send(message: Message) = put(encode(message))

    private suspend fun receive(patience: Long = MACHINE): Message = decode(take(patience))

    private suspend fun sealed(message: Message) = put(understood(line).seal(encode(message)))

    private suspend fun opened(patience: Long = MACHINE): Message {
        val line = understood(line)
        val frame = take(patience)
        return decode(understood(orNull { line.open(frame) }))
    }

    private fun encode(message: Message): ByteArray = json.encodeToString(Message.serializer(), message).encodeToByteArray()

    private fun decode(bytes: ByteArray): Message = try {
        json.decodeFromString(Message.serializer(), bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: IllegalArgumentException) {
        fail(Failure.NOT_UNDERSTOOD)
    } catch (_: java.nio.charset.CharacterCodingException) {
        fail(Failure.NOT_UNDERSTOOD)
    }

    companion object {
        // How long the other side may take: with an answer, with asking its server, with a person who has to press something.
        private const val MACHINE = 10_000L
        private const val SERVER = 60_000L
        private const val PERSON = 300_000L

        private val SERVER_CODE = Regex("[A-Z0-9-]{4,16}")

        private val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

        private val invisible = setOf(
            Character.CONTROL,
            Character.FORMAT,
            Character.SURROGATE,
            Character.LINE_SEPARATOR,
            Character.PARAGRAPH_SEPARATOR
        ).map { it.toInt() }
        private val marks = setOf(Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt())

        /** Names come from strangers: one line, nothing invisible, no towers of accents, at most 40 code points. */
        internal fun clean(name: String?): String {
            val text = name.orEmpty()
            val out = StringBuilder()
            var length = 0
            var stacked = 0
            var at = 0
            while (at < text.length && length < 40) {
                val c = text.codePointAt(at)
                at += Character.charCount(c)
                val kind = Character.getType(c)
                if (kind in invisible) continue
                stacked = if (kind in marks) stacked + 1 else 0
                if (stacked > 3 || (length == 0 && Character.isWhitespace(c))) continue
                out.appendCodePoint(c)
                length++
            }
            return out.toString().trim()
        }

        internal fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

        internal fun String.bytes(): ByteArray? = if (length % 2 != 0 || length > 256 || !all { it in '0'..'9' || it in 'a'..'f' }) {
            null
        } else {
            chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
    }
}
