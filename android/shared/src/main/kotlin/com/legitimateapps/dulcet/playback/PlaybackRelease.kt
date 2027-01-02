package com.legitimateapps.dulcet.playback

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds

/**
 * Reaches [PlaybackService] through its local binding, releases its controller for an account
 * that is signing out (spec §14.7), and unbinds. True once the service answered; false when it
 * could not be reached, so the caller must not remove the account yet.
 *
 * The service is this app's own and runs in-process, so it answers at once; the bound only keeps
 * a sign-out from waiting forever on a service that failed to start. When the service is not
 * running, the bind creates it, and it then builds no controller: one built only to be closed would
 * restore the signing-out account's queue and send its plays. Call on the main thread.
 */
public suspend fun releasePlaybackForSignOut(context: Context): Boolean {
    // Counted before the bind, so a service this bind creates builds no controller (see onBind).
    PlaybackService.releaseBindings.incrementAndGet()
    return try {
        withTimeoutOrNull(RELEASE_TIMEOUT) {
            val service = bindAndRelease(context) ?: return@withTimeoutOrNull false
            service.awaitReleased()
            if (!com.legitimateapps.dulcet.core.AndroidPlaybackStorage.drain()) return@withTimeoutOrNull false
            PlaybackWidgetState.drain()
            true
        } ?: false
    } finally {
        PlaybackService.releaseBindings.decrementAndGet()
    }
}

private suspend fun bindAndRelease(context: Context): PlaybackService? =
    suspendCancellableCoroutine { continuation ->
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val service = (binder as? PlaybackService.LocalBinder)?.service
                service?.releasePlayback()
                runCatching { context.unbindService(this) }
                if (continuation.isActive) continuation.resume(service)
            }
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        val bound = context.bindService(Intent(context, PlaybackService::class.java)
            .setAction(PlaybackService.LOCAL_BIND), connection, Context.BIND_AUTO_CREATE)
        if (!bound) {
            runCatching { context.unbindService(connection) }
            continuation.resume(null)
        } else {
            continuation.invokeOnCancellation { runCatching { context.unbindService(connection) } }
        }
    }

private val RELEASE_TIMEOUT = 10.seconds
