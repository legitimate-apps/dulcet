package com.legitimateapps.dulcet.core

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException

/** The connection stands, but no longer on the network the server was asked on. Nothing was sent. */
internal class NetworkChangedFailure : IOException("The network changed")

internal fun Throwable.isNetworkChanged(): Boolean {
    var current: Throwable? = this
    repeat(MAX_CAUSE_DEPTH) {
        val candidate = current ?: return false
        if (candidate is NetworkChangedFailure) return true
        current = candidate.cause
    }
    return false
}

internal actual fun provesNeverConnected(failure: Throwable): Boolean {
    var current: Throwable? = failure
    repeat(MAX_CAUSE_DEPTH) {
        when (val candidate = current ?: return false) {
            // Thrown only while connecting: refused, no route, or a name that did not resolve.
            is ConnectException, is NoRouteToHostException, is UnknownHostException, is UnresolvedAddressException,
            is NetworkChangedFailure -> return true
            else -> current = candidate.cause
        }
    }
    return false
}

private const val MAX_CAUSE_DEPTH = 16
