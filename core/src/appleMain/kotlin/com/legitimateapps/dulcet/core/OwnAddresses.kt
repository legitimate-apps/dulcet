package com.legitimateapps.dulcet.core

import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.IFF_UP

/**
 * One number for the addresses this device has on its networks right now, read without waiting for anybody. On another Wi-Fi at least one
 * is another: the router gives the first, and the device makes the fe80 one anew for each Wi-Fi. A temporary address doesn't count.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun ownAddresses(): Long = memScoped {
    val list = alloc<CPointerVar<ifaddrs>>()
    if (getifaddrs(list.ptr) != 0) return 0
    var sum = 0L
    var entry = list.value
    while (entry != null) {
        val it = entry.pointed
        val name = it.ifa_name?.toKString().orEmpty()
        val address = it.ifa_addr
        if (address != null && (it.ifa_flags.toInt() and IFF_UP) != 0 && CARRIERS.any(name::startsWith)) {
            val family = address.pointed.sa_family.toInt()
            val bytes = address.reinterpret<UByteVar>()
            val size = address.pointed.sa_len.toInt()
            // sockaddr_in6 has the address from its 9th byte on.
            val ownLink = family == AF_INET6 && size > 9 && bytes[8].toInt() == 0xFE && (bytes[9].toInt() and 0xC0) == 0x80
            if (family == AF_INET || ownLink) {
                var one = name.hashCode().toLong()
                for (at in 0 until size) one = one * 31 + bytes[at].toLong()
                // In whatever order the system lists them.
                sum += one
            }
        }
        entry = it.ifa_next
    }
    freeifaddrs(list.value)
    sum
}

/** Wi-Fi and cable, mobile data, VPN. */
private val CARRIERS = listOf("en", "pdp_ip", "utun", "ipsec", "ppp")
