package com.legitimateapps.dulcet

import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaButtonReceiver
import com.legitimateapps.dulcet.library.SavedAccountConnection
import com.legitimateapps.dulcet.playback.PlaybackService

/** Keep hardware events in order even when the first one has to read the account pointer. */
@OptIn(UnstableApi::class)
class DulcetMediaButtonReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        @Suppress("DEPRECATION")
        val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return
        val id = AndroidAccountCredentialStore(context).activeAccountId() ?: return
        if (id in SavedAccountConnection.waitingForReconnect.value) return
        PlaybackService.markButton(intent, id)
        MediaButtonReceiver().onReceive(context, intent)
    }
}
