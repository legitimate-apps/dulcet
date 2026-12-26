package com.legitimateapps.dulcet

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaButtonReceiver
import com.legitimateapps.dulcet.library.SavedAccountConnection

/**
 * Starts [com.legitimateapps.dulcet.playback.PlaybackService] for hardware play buttons only when
 * a signed-in account can act on them, avoiding an unsatisfied foreground-service start while
 * signed out or held for manual reconnect.
 */
@OptIn(UnstableApi::class)
class DulcetMediaButtonReceiver : MediaButtonReceiver() {
    override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean {
        val account = try { AndroidAccountCredentialStore(context).load() }
        catch (_: CredentialStoreException) { null } ?: return false
        return account.id !in SavedAccountConnection.waitingForReconnect.value
    }
}
