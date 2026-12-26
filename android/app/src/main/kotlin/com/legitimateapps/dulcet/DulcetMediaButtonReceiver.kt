package com.legitimateapps.dulcet

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaButtonReceiver
import com.legitimateapps.dulcet.library.SavedAccountConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.legitimateapps.dulcet.core.AndroidPlaybackStorage

/** Keep hardware events in order even when the first one has to read the account pointer. */
@OptIn(UnstableApi::class)
class DulcetMediaButtonReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(AndroidPlaybackStorage.dispatcher).launch {
            try {
                val id = AndroidAccountCredentialStore(context).activeAccountId() ?: return@launch
                if (id !in SavedAccountConnection.waitingForReconnect.value)
                    MediaButtonReceiver().onReceive(context, intent)
            } finally { pending.finish() }
        }
    }
}
