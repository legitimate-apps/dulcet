package com.legitimateapps.dulcet.library

import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.os.Build

/**
 * What a network says about the way requests take over it. The system reports again whenever the signal gets stronger or weaker,
 * every few seconds on a drive, and that is no reason to give up connections or to look for the server anew.
 */
internal fun NetworkCapabilities.way(): List<Boolean> = listOf(
    hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
    hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
    hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
    hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH),
    hasTransport(NetworkCapabilities.TRANSPORT_VPN),
    hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
    hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
    hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
    hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
    // Mobile data stands still in a dead spot and during some calls.
    Build.VERSION.SDK_INT < Build.VERSION_CODES.P || hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
)

/** Addresses without their lifetimes, which a home network renews all the time. */
internal fun LinkProperties.way(): List<Any?> = listOf(
    interfaceName,
    linkAddresses.mapTo(HashSet()) { it.address },
    dnsServers.toSet(),
    routes.mapTo(HashSet()) { it.destination to it.gateway },
    domains,
    httpProxy,
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isPrivateDnsActive to privateDnsServerName else null,
)
