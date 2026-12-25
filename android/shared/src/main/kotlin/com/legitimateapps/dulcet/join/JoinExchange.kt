package com.legitimateapps.dulcet.join

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.math.ec.rfc7748.X25519
import org.bouncycastle.math.ec.rfc7748.X25519Field as Field

/**
 * How a new device proves a short code, or a QR's long secret, to a device that is already signed in.
 *
 * CPace (draft-irtf-cfrg-cpace-21, CPACE-X25519-SHA512, initiator/responder) with explicit key confirmation. Somebody on
 * the same network gets one guess per try and nothing to try later from a recording. The Swift twin is
 * `JoinExchange.swift` in DulcetKit; the tests of both read the same cases, `join-exchange.json`.
 */
object JoinExchange {
    enum class Failure { BAD_PEER_KEY, WRONG_CODE, BROKEN_LINE }

    class JoinException(val failure: Failure) : Exception(failure.name)

    /** The associated data and the order of the shares follow the role, whoever speaks first. */
    enum class Role(val wire: String) { JOINER("joiner"), HELPER("helper") }

    enum class Secret(val wire: String) { CODE("code"), QR("qr") }

    const val NONCE_LENGTH = 16
    private const val SHA512_BLOCK = 128
    private val dsi = "CPace255".encodeToByteArray()
    private val random = SecureRandom()

    /** LEB128 length, then the bytes. */
    internal fun lv(vararg parts: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        for (part in parts) {
            var n = part.size
            do {
                write((n and 0x7f) or (if (n > 0x7f) 0x80 else 0))
                n = n ushr 7
            } while (n > 0)
            write(part, 0, part.size)
        }
    }.toByteArray()

    internal fun generatorString(prs: ByteArray, ci: ByteArray, sid: ByteArray): ByteArray {
        val padding = maxOf(0, SHA512_BLOCK - lv(prs).size - lv(dsi).size - 1)
        return lv(dsi, prs, ByteArray(padding), ci, sid)
    }

    internal fun generator(prs: ByteArray, ci: ByteArray, sid: ByteArray): ByteArray =
        Curve25519Map.point(sha512(generatorString(prs, ci, sid)).copyOf(32))

    /** X25519 with any u-coordinate. Refuses the neutral element, as CPace requires. */
    internal fun multiply(scalar: ByteArray, point: ByteArray): ByteArray {
        if (scalar.size != 32 || point.size != 32) throw JoinException(Failure.BAD_PEER_KEY)
        val out = ByteArray(32)
        X25519.scalarMult(scalar, 0, point, 0, out, 0)
        if (out.all { it.toInt() == 0 }) throw JoinException(Failure.BAD_PEER_KEY)
        return out
    }

    internal fun isk(sid: ByteArray, k: ByteArray, ya: ByteArray, ada: ByteArray, yb: ByteArray, adb: ByteArray): ByteArray =
        sha512(lv(dsi + "_ISK".encodeToByteArray(), sid, k) + lv(ya, ada) + lv(yb, adb))

    /**
     * One try by one side. A second try is a new exchange: new hellos, new nonces, a new [Side]. The scalar is never
     * used twice.
     */
    class Side internal constructor(
        val role: Role,
        secret: ByteArray,
        kind: Secret,
        app: String,
        shownBy: Role,
        joinerNonce: ByteArray,
        helperNonce: ByteArray,
        private val joinerHello: ByteArray,
        private val helperHello: ByteArray,
        private val scalar: ByteArray
    ) {
        /**
         * [joinerHello] and [helperHello] are the exact bytes of both first messages, [joinerNonce] and [helperNonce] the
         * 16 random bytes in them.
         */
        constructor(
            role: Role,
            secret: ByteArray,
            kind: Secret,
            app: String,
            shownBy: Role,
            joinerNonce: ByteArray,
            helperNonce: ByteArray,
            joinerHello: ByteArray,
            helperHello: ByteArray
        ) : this(role, secret, kind, app, shownBy, joinerNonce, helperNonce, joinerHello, helperHello, newBytes(32))

        private val sid: ByteArray

        /** What goes to the other side. */
        val share: ByteArray

        init {
            if (joinerNonce.size != NONCE_LENGTH ||
                helperNonce.size != NONCE_LENGTH ||
                joinerNonce.contentEquals(helperNonce) ||
                joinerHello.contentEquals(helperHello)
            ) {
                throw JoinException(Failure.BAD_PEER_KEY)
            }
            sid = joinerNonce + helperNonce
            val ci = lv(
                "EasyJoin 1".encodeToByteArray(),
                app.encodeToByteArray(),
                kind.wire.encodeToByteArray(),
                "${shownBy.wire} shows".encodeToByteArray()
            )
            share = multiply(scalar, generator(secret, ci, sid))
        }

        /** Both sides reach the same result only with the same secret, hellos and nonces. */
        fun finish(peerShare: ByteArray): Agreement {
            if (peerShare.size != 32 || peerShare.contentEquals(share)) throw JoinException(Failure.BAD_PEER_KEY)
            val k = multiply(scalar, peerShare)
            val ya = if (role == Role.JOINER) share else peerShare
            val yb = if (role == Role.JOINER) peerShare else share
            return Agreement(role, sid, isk(sid, k, ya, joinerHello, yb, helperHello), lv(ya, joinerHello), lv(yb, helperHello))
        }
    }

    /** The outcome of one try. Nothing may be trusted before [confirm] has accepted the other side's tag. */
    class Agreement internal constructor(
        private val role: Role,
        private val sid: ByteArray,
        private val isk: ByteArray,
        joinerSaid: ByteArray,
        helperSaid: ByteArray
    ) {
        private val key = sha512("CPaceMac".encodeToByteArray() + sid + isk)
        private val expected = hmac("HmacSHA512", key, if (role == Role.JOINER) helperSaid else joinerSaid)

        /** Proves this side's secret to the other one. */
        val tag: ByteArray = hmac("HmacSHA512", key, if (role == Role.JOINER) joinerSaid else helperSaid)

        fun confirm(peerTag: ByteArray): JoinLine {
            if (!MessageDigest.isEqual(expected, peerTag)) throw JoinException(Failure.WRONG_CODE)
            val up = derive("joiner to helper")
            val down = derive("helper to joiner")
            return if (role == Role.JOINER) JoinLine(up, down) else JoinLine(down, up)
        }

        /** HKDF-SHA256 with one block of output. */
        private fun derive(way: String): ByteArray =
            hmac("HmacSHA256", hmac("HmacSHA256", sid, isk), "EasyJoin 1 $way".encodeToByteArray() + byteArrayOf(1))
    }

    /** Six digits from the system's secure source, "004913" included. */
    fun newCode(): String = random.nextInt(1_000_000).toString().padStart(6, '0')

    fun newBytes(count: Int = NONCE_LENGTH): ByteArray = ByteArray(count).also(random::nextBytes)

    private fun sha512(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(bytes)

    private fun hmac(name: String, key: ByteArray, bytes: ByteArray): ByteArray = Mac.getInstance(name).run {
        init(SecretKeySpec(key, name))
        doFinal(bytes)
    }
}

/** The encrypted line after the exchange: AES-256-GCM, a key per direction, frames numbered from 0 without gaps. */
class JoinLine internal constructor(private val sending: ByteArray, private val receiving: ByteArray) {
    private var sent = 0L
    private var received = 0L

    @Synchronized
    fun seal(message: ByteArray): ByteArray = cipher(Cipher.ENCRYPT_MODE, sending, sent).doFinal(message).also { sent++ }

    /** A repeated, missing, reordered or changed frame ends the line. */
    @Synchronized
    fun open(frame: ByteArray): ByteArray = try {
        if (frame.size < 16) throw JoinExchange.JoinException(JoinExchange.Failure.BROKEN_LINE)
        cipher(Cipher.DECRYPT_MODE, receiving, received).doFinal(frame).also { received++ }
    } catch (_: GeneralSecurityException) {
        throw JoinExchange.JoinException(JoinExchange.Failure.BROKEN_LINE)
    }

    private fun cipher(mode: Int, key: ByteArray, number: Long): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(number).array()))
    }
}

/**
 * Elligator 2 for Curve25519 (RFC 9380, section 6.7.1): 32 bytes to the u-coordinate of a curve point. The code goes in here, so
 * it always takes the same steps (BigInteger wouldn't): Bouncy Castle's field without its "Var" functions.
 */
internal object Curve25519Map {
    fun point(bytes: ByteArray): ByteArray {
        require(bytes.size == 32)
        val a = small(486_662)
        // decodeUCoordinate: little-endian, 255 bits.
        val r = Field.create().also { Field.decode(bytes.copyOf().also { b -> b[31] = (b[31].toInt() and 0x7f).toByte() }, it) }
        // x1 = -A / (1 + 2r^2); 1 + 2r^2 is never 0, since -1/2 is not a square.
        val square = multiply(r, r)
        val x = multiply(negate(a), Field.create().also { Field.inv(add(add(square, square), small(1)), it) })
        val g = multiply(x, add(multiply(x, add(x, a)), small(1)))
        // Euler's power is 1 or 0 for a square, p - 1 otherwise.
        val nonSquare = Field.isZero(add(euler(g), small(1)).also(Field::normalize))
        Field.cmov(nonSquare, negate(add(x, a)), 0, x, 0)
        Field.normalize(x)
        return ByteArray(32).also { Field.encode(x, it) }
    }

    private fun small(value: Int) = Field.create().also { it[0] = value }

    private fun add(x: IntArray, y: IntArray) = Field.create().also {
        Field.add(x, y, it)
        Field.carry(it)
    }

    private fun negate(x: IntArray) = Field.create().also {
        Field.negate(x, it)
        Field.carry(it)
    }

    private fun multiply(x: IntArray, y: IntArray) = Field.create().also { Field.mul(x, y, it) }

    /** x to the (p - 1) / 2 = 2^254 - 10, whose bits are all 1 except 0 and 3. */
    private fun euler(x: IntArray): IntArray {
        var out = small(1)
        for (bit in 253 downTo 0) {
            out = multiply(out, out)
            if (bit != 0 && bit != 3) out = multiply(out, x)
        }
        return out
    }
}
