package com.legitimateapps.dulcet.join

import java.net.InetAddress
import java.util.Locale

/**
 * A new device on the home network, as it announces itself: what it is and where. All of that is in the name it is announced under.
 * Asking the system where a name is can't be taken back before Android 14, so a few names that never answer would end all finding;
 * this way nothing has to be asked.
 */
data class JoinFound(val kind: JoinKind, val address: InetAddress, val port: Int) {
    override fun toString() = "JoinFound($kind, REDACTED)"

    companion object {
        private const val VERSION = 1
        private const val MOST_LETTERS = 63
        private const val FIXED = 7
        internal const val LOWEST_PORT = 32_768

        /** The system adds a number to a name that is already there, also when a router only repeats it. */
        private val NAME = Regex("([0-9a-f]+)(?: \\(\\d{1,3}\\)|-\\d{1,3})?")

        /** In hex: version and kind, port, four random bytes, address. */
        fun name(kind: JoinKind, port: Int, random: ByteArray, address: InetAddress): String {
            val start = byteArrayOf(((VERSION shl 4) or kind.ordinal).toByte(), (port shr 8).toByte(), port.toByte())
            return (start + random.copyOf(4) + address.address).joinToString("") { "%02x".format(Locale.ROOT, it) }
        }

        /** Null for whatever isn't such a name or doesn't lead to a device at home. */
        fun parse(name: String): JoinFound? {
            if (name.length > MOST_LETTERS) return null
            val digits = NAME.matchEntire(name)?.groupValues?.get(1) ?: return null
            if (digits.length != 2 * (FIXED + 4) && digits.length != 2 * (FIXED + 16)) return null
            val b = digits.chunked(2) { it.toString().toInt(16) }
            val kind = JoinKind.entries.getOrNull(b[0] and 15) ?: return null
            val port = (b[1] shl 8) or b[2]
            val address = InetAddress.getByAddress(ByteArray(b.size - FIXED) { b[FIXED + it].toByte() })
            // A system hands out ports from there on; below are the ones other things at home listen on.
            if (b[0] shr 4 != VERSION || port < LOWEST_PORT || address.isLinkLocalAddress || !JoinConnection.atHome(address)) return null
            return JoinFound(kind, address, port)
        }
    }
}
