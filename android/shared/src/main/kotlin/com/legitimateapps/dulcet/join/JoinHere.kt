package com.legitimateapps.dulcet.join

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import com.legitimateapps.dulcet.AccountCredentialStore
import com.legitimateapps.dulcet.AndroidAccountCredentialStore
import com.legitimateapps.dulcet.CredentialStoreException
import com.legitimateapps.dulcet.core.AccountConnectionRequest
import com.legitimateapps.dulcet.core.AccountConnectionResult
import com.legitimateapps.dulcet.core.AccountConnector
import com.legitimateapps.dulcet.core.AndroidConnections
import com.legitimateapps.dulcet.core.DomainError
import com.legitimateapps.dulcet.core.JoinedAddress
import com.legitimateapps.dulcet.core.OwnershipAnchor
import com.legitimateapps.dulcet.core.SavedServerPolicy
import com.legitimateapps.dulcet.readingSaved
import com.legitimateapps.dulcet.shared.R
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope

/** The instance the server says it is, out of its identity, `["dulcet","…"]`. */
suspend fun serverInstance(context: Context, provider: String): String? = withContext(Dispatchers.IO) {
    runCatching {
        val store = AndroidAccountCredentialStore(context)
        val account = store.load()?.takeIf { it.id == provider } ?: return@runCatching null
        val parts = org.json.JSONArray(store.acceptedServerIdentity(account))
        if (parts.length() == 2) (parts.get(1) as? String)?.takeIf { it.isNotEmpty() } else null
    }.getOrNull()
}

fun servicesLink(scheme: String, server: String, person: String?, name: String?): String? {
    val base = "$scheme://services/#s=$server"
    val bound = if (person.isNullOrEmpty()) base else "$base&person=${Uri.encode(person)}"
    val named = if (bound == base || name.isNullOrEmpty()) bound else "$bound&personName=${Uri.encode(name)}"
    return (if (named.length <= 600) named else bound).takeIf { (JoinLink.read(it) as? JoinLink.Services)?.server == server }
}

/** What others hear of this device: its model. Never the system's device name, which often holds a person's. */
fun thisDevice(context: Context): JoinDevice {
    val television = (context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    val kind = when {
        television -> JoinKind.TV
        context.resources.configuration.smallestScreenWidthDp >= 600 -> JoinKind.TABLET
        else -> JoinKind.PHONE
    }
    return JoinDevice(kind, modelName(Build.MANUFACTURER, Build.MODEL))
}

/** "Pixel 9", but "Samsung SM-S921B": a bare number tells nobody which device it is. */
internal fun modelName(maker: String, model: String): String =
    if (maker.isBlank() || maker.equals("Google", ignoreCase = true) || model.startsWith(maker, ignoreCase = true)) model
    else "${maker.replaceFirstChar { it.uppercase() }} $model"

/** "phone", for a sentence about this device. */
fun JoinKind.here(context: Context): String = context.getString(when (this) {
    JoinKind.PHONE -> R.string.join_this_phone
    JoinKind.TABLET -> R.string.join_this_tablet
    JoinKind.TV -> R.string.join_this_tv
    JoinKind.COMPUTER -> R.string.join_this_computer
})

/** A device's own name, or what it is. */
fun JoinDevice.title(context: Context): String = name.ifBlank { kind.title(context) }

fun JoinKind.title(context: Context): String = context.getString(when (this) {
    JoinKind.PHONE -> R.string.join_kind_phone
    JoinKind.TABLET -> R.string.join_kind_tablet
    JoinKind.TV -> R.string.join_kind_tv
    JoinKind.COMPUTER -> R.string.join_kind_computer
})

/** Why this device isn't in, or null when it is. [arrival] is null when the connection broke off. [there]: the other device, where one was picked. */
fun joinEndedWords(context: Context, arrival: JoinArrival?, me: JoinDevice, there: String?): String? {
    val here = me.kind.here(context)
    val other = there ?: context.getString(R.string.join_your_other_device)
    return when (arrival) {
        null -> context.getString(R.string.join_broke_off, other)
        JoinArrival.Refused -> context.getString(R.string.join_refused, here, other)
        JoinArrival.NotReached -> context.getString(R.string.join_server_not_reached, here)
        JoinArrival.OtherServer -> context.getString(R.string.join_other_server, here)
        JoinArrival.ServerBusy -> context.getString(R.string.join_server_busy)
        JoinArrival.KeyFailed -> context.getString(R.string.join_key_failed, here)
        JoinArrival.SomethingElse -> context.getString(R.string.join_not_approved, here)
        is JoinArrival.SignedIn, is JoinArrival.Password -> null
    }
}

/** How letting somebody in ended, or why it didn't get that far. Null for every other step. */
fun JoinHelping.Step.words(context: Context): String? = when (this) {
    is JoinHelping.Step.Ended -> {
        val who = name.ifBlank { kind.title(context) }
        when (outcome) {
            JoinSession.Outcome.SIGNED_IN -> context.getString(R.string.join_add_is_in, who, username)
            JoinSession.Outcome.ASKED_FOR_PASSWORD -> context.getString(R.string.join_add_asks_password, who, username)
            JoinSession.Outcome.NOT_REACHED -> context.getString(R.string.join_add_could_not_reach, who)
            JoinSession.Outcome.NO_ANSWER -> context.getString(R.string.join_add_no_answer, who)
            JoinSession.Outcome.SOMETHING_ELSE_MAY_BE_IN -> context.getString(R.string.join_add_something_else, who)
        }
    }
    is JoinHelping.Step.Failed -> when (why) {
        JoinHelping.Why.NO_CODE -> context.getString(R.string.join_add_no_code, device?.title(context) ?: context.getString(R.string.join_your_other_device))
        JoinHelping.Why.TOO_MANY_TRIES -> context.getString(R.string.join_too_many_tries)
        JoinHelping.Why.NOT_VALID -> context.getString(R.string.join_add_not_valid)
        JoinHelping.Why.NOT_REACHED -> context.getString(R.string.join_add_not_reached)
        JoinHelping.Why.UNREADABLE -> context.getString(R.string.join_add_unreadable)
        JoinHelping.Why.SERVER_SILENT -> context.getString(R.string.join_add_server_silent, thisDevice(context).kind.here(context))
        JoinHelping.Why.SIGN_IN_AGAIN -> context.getString(R.string.join_add_sign_in_again, thisDevice(context).kind.here(context))
        JoinHelping.Why.SERVER_SAID_NO -> context.getString(R.string.join_add_server_no)
        JoinHelping.Why.BROKE_OFF -> context.getString(R.string.join_add_broke_off)
    }
    else -> null
}

/** Whether it ended well: then the page says it plainly, not as an error. */
val JoinHelping.Step.isGood: Boolean
    get() = this is JoinHelping.Step.Ended && (outcome == JoinSession.Outcome.SIGNED_IN || outcome == JoinSession.Outcome.ASKED_FOR_PASSWORD)

/** Nothing helps here before this device itself is signed in again. */
val JoinHelping.Step.needsSignIn: Boolean get() = this is JoinHelping.Step.Failed && why == JoinHelping.Why.SIGN_IN_AGAIN

/** This device as a new one, for as long as [wait] runs. A phone types a code, a television shows one. */
class NewDeviceHere(context: Context) {
    private val app = context.applicationContext
    private val home = AndroidJoinHome(app)
    val me = thisDevice(app)
    private val signIn: suspend (JoinSession) -> JoinArrival = { it.signIn(me, ::DulcetJoinAsking).besideSaved(AndroidAccountCredentialStore(app), ::getsIn) }
    val phone = JoinNewPhone(me, JOIN_APP, home, SystemClock::elapsedRealtime, signIn)
    val television = JoinNewDevice(me, JOIN_APP, home, SystemClock::elapsedRealtime, home::addresses, signIn)

    suspend fun wait() {
        if (!joinWorks) return
        home.start()
        try {
            if (me.kind == JoinKind.TV) {
                television.openedByPerson()
                television.run { port -> announceNewDevice(app, home, me.kind, port) }
            } else {
                phone.run { port -> announceNewDevice(app, home, me.kind, port) }
            }
        } finally {
            home.stop()
        }
    }
}

/** Whether an account signs in as it is. The connector sends a device's own key only to the server that gave it. */
private suspend fun getsIn(request: AccountConnectionRequest): Boolean =
    withTimeoutOrNull(GETS_IN) { AccountConnector().connect(request) }.getsIn

/** A busy server isn't gone: beside it there would be a second account, away from the music. */
internal val AccountConnectionResult?.getsIn: Boolean
    get() = this is AccountConnectionResult.Connected || (this as? AccountConnectionResult.Failed)?.error is DomainError.Server.Busy

private val GETS_IN = 10.seconds

/**
 * Whoever signs in again gets back into what they have here, also when the other device knows their server by another address. Unless the
 * saved address is no good any more, which [getsIn] tells: then they come in by the one that just worked, beside what is here.
 */
internal suspend fun JoinArrival.besideSaved(store: AccountCredentialStore, getsIn: suspend (AccountConnectionRequest) -> Boolean): JoinArrival {
    val new = (this as? JoinArrival.SignedIn)?.request ?: return this
    val (back, staysAt) = readingSaved {
        val here = try {
            // The one that is open first.
            (listOfNotNull(store.load()) + store.savedAccounts()).distinctBy { it.id }.map {
                it to SavedServerPolicy.joinedAddress(it.serverUrl, it.username, store.acceptedServerIdentity(it), new.serverUrl, new.username, new.password)
            }
        } catch (_: CredentialStoreException) {
            emptyList()
        }
        fun first(where: JoinedAddress) = here.firstOrNull { it.second == where }?.first
        val saved = first(JoinedAddress.Saved)
        when {
            first(JoinedAddress.Same) != null -> null to null
            // A saved address without http or https in front means https, and may fall back to plain http only where the new one is plain too.
            saved != null -> new.copy(serverUrl = saved.serverUrl, allowLocalHttp = saved.allowLocalHttp && new.allowLocalHttp) to saved.serverUrl
            else -> null to first(JoinedAddress.SavedIsPlain)?.serverUrl
        }
    }
    // Whoever gives up meanwhile still gets it, or the new key would be left with nobody to end it.
    val isBack = back != null && withContext(NonCancellable) { getsIn(back) }
    return if (back != null && isBack) JoinArrival.SignedIn(back, joined = new) else JoinArrival.SignedIn(new, staysAt)
}

/** This device lets others in, between [start] and [stop]. [tell] hears how it ended when nobody sees the page any more. */
class HelpingHere(context: Context, scope: CoroutineScope, tell: (String) -> Unit) {
    private val app = context.applicationContext
    private val home = AndroidJoinHome(app)
    private var open = false
    val me = thisDevice(app)
    val helping = JoinHelping(me, home, scope, SystemClock::elapsedRealtime, open = { signedInHere(app, me) }, tell = { how -> how.words(app)?.let(tell) })

    fun start() {
        if (open || !joinWorks) return
        open = true
        home.start()
        helping.start(newDevices(app))
    }

    fun stop() {
        if (!open) return
        open = false
        helping.stop()
        home.stop()
    }

    /** What a QR says. It may be read before Android has told which Wi-Fi this is. */
    suspend fun scan(text: String) {
        home.ready()
        helping.scan(text)
    }

    /** From a link: the phone's own camera read it. */
    suspend fun read(text: String) {
        home.ready()
        helping.read(text)
    }
}

/** Null when nobody is signed in, or the saved account can't be read. */
internal suspend fun signedInHere(context: Context, me: JoinDevice): DulcetJoinAccount? = withContext(Dispatchers.IO) { try {
    val credentials = AndroidAccountCredentialStore(context)
    credentials.load()?.let { account ->
        // The address in use first, then those the person added: a new device takes the first one it reaches.
        val anchor = OwnershipAnchor(account.id, account.serverUrl, account.username, credentials.acceptedServerIdentity(account))
        val routes = runCatching { AndroidConnections(context).restore(anchor) }.getOrNull()?.let { all ->
            all.routes.filterNot { it.removed }.sortedByDescending { it.id == all.selectedRouteId }.map { it.baseUrl }
        }.orEmpty()
        DulcetJoinAccount(AccountConnectionRequest(account.serverUrl, account.username, account.password, account.allowLocalHttp),
            (routes + account.serverUrl).distinct(), me)
    }
} catch (_: CredentialStoreException) {
    null
} }
