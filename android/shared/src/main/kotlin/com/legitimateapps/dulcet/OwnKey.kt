package com.legitimateapps.dulcet

import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import android.content.Context
import com.legitimateapps.dulcet.core.AccountConnectionRequest
import com.legitimateapps.dulcet.core.AndroidDeviceAccess
import com.legitimateapps.dulcet.join.thisDevice
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What stands in the password's place is this device's own key, which a server of ours gave it. */
public val StoredAccount.holdsDeviceKey: Boolean get() = isDeviceKey(password)

public fun isDeviceKey(password: String): Boolean = password.startsWith("dulcet_dk_")

/** For what goes on when the page that began it is gone. */
internal val afterwards = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/**
 * What is saved, read off the main thread. Whoever gives up meanwhile still gets it, or a new key would be left with nobody to end it:
 * for that the outer context has to be the one that can't be cancelled.
 */
internal suspend fun <T> readingSaved(read: () -> T): T = withContext(NonCancellable) { withContext(Dispatchers.IO) { read() } }

/** A key that isn't kept, or no longer: it would stand in the list of devices, and work, with nobody holding it. */
public fun endKeyLater(context: Context, request: AccountConnectionRequest) {
    val app = context.applicationContext
    afterwards.launch {
        val held = readingSaved { heldKeys(AndroidAccountCredentialStore(app)) } ?: return@launch
        if (request.password !in held) {
            endOwnKey(app, StoredAccount("", "", request.serverUrl, request.username, request.password, request.allowLocalHttp))
        }
    }
}

/** This device signed out: its key ends too, if the server answers soon. Accounts with a password have nothing to end. */
public suspend fun endOwnKey(context: Context, account: StoredAccount) {
    if (!account.holdsDeviceKey) return
    val access = AndroidDeviceAccess(AccountConnectionRequest(account.serverUrl, account.username, account.password, account.allowLocalHttp),
        thisDevice(context).name)
    withTimeoutOrNull(5_000) { access.leave() }
}
