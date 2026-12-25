package com.legitimateapps.dulcet.core

/**
 * What a device that was let in holds instead of a password: a key of its own, and the server that key belongs to. It is kept and
 * passed on where a password is, so only the places that sign a request need to know the difference. There it goes into the
 * `Authorization` header, never into an address, and never to a server that calls itself anything but [instanceId].
 */
internal class DeviceKey private constructor(val key: String, val instanceId: String) {
    val authorization: String = "Bearer $key"

    override fun toString(): String = "DeviceKey(<redacted>)"

    companion object {
        private const val PREFIX = "dulcet_dk_"
        private val STORED = Regex("($PREFIX[a-f0-9-]{36}\\.[A-Za-z0-9_-]{43})@(.{1,512})")

        /** What to keep for [key] from the server [instanceId]; null when either isn't what a server gives out. */
        fun stored(key: String, instanceId: String): String? = "$key@$instanceId".takeIf { of(it)?.instanceId == instanceId }

        fun of(password: String): DeviceKey? =
            if (!isKey(password)) null else STORED.matchEntire(password)?.let { DeviceKey(it.groupValues[1], it.groupValues[2]) }

        /** Also for one that is damaged: it isn't anybody's password, and must not be sent as one. */
        fun isKey(password: String): Boolean = password.startsWith(PREFIX)
    }
}

/**
 * Whether [reason], from the server at [url], means that somebody took this device off the list. An app deletes what it holds for that
 * alone, so it counts only over https: on plain http anybody on the network can answer in the server's place. There a device that was
 * removed is told to sign in again, and keeps its music.
 */
internal fun DeviceKey?.wasRemoved(url: String, reason: String?): Boolean =
    this != null && reason == "device-removed" && url.startsWith("https://", ignoreCase = true)
