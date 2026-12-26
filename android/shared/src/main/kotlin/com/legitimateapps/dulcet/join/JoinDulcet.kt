package com.legitimateapps.dulcet.join

import com.legitimateapps.dulcet.core.AccountConnectionRequest
import com.legitimateapps.dulcet.core.AndroidDeviceAccess
import com.legitimateapps.dulcet.core.AndroidDeviceProblem
import com.legitimateapps.dulcet.core.AndroidDeviceProblemException
import com.legitimateapps.dulcet.core.AndroidNewDeviceAccess
import kotlinx.coroutines.withTimeoutOrNull

/** Both sides say it first: another app's devices are none of ours. */
internal const val JOIN_APP = "dulcet"

/** A new device's own calls to the server. The key it ends with has never been on another device. */
interface JoinAsking {
    /** The server's code for this request. */
    suspend fun ask(name: String, kind: String): String

    /** Waits for the yes and takes the key; the device has used it once by then. */
    suspend fun finish(username: String): AccountConnectionRequest

    fun close()
}

/** Who is signed in here, and what this device can do about others that want in. */
interface JoinAccount {
    val username: String

    /** The one in use first. */
    val addresses: List<String>

    /** The id of a server that gives each device its own key; null elsewhere. */
    suspend fun offeredBy(): String?

    /** Whether the server still takes this device itself. Throws [AndroidDeviceProblem.SignInAgain] when it was removed, or its password changed. */
    suspend fun check(): String

    /** The name of the device behind the server's code. */
    suspend fun asking(code: String): String

    suspend fun answer(code: String, letIn: Boolean)

    /** Not before a device that was let in is in: a yes counts only as long as who gave it is signed in. */
    suspend fun close()
}

/** How a new device ended up. */
sealed interface JoinArrival {
    /**
     * [request] is what to sign in with here, [joined] the same key at the address that gave it. [staysAt]: what this person has here
     * belongs to that plain address of the same server, and can't come along.
     */
    class SignedIn(val request: AccountConnectionRequest, val staysAt: String? = null, val joined: AccountConnectionRequest = request) : JoinArrival

    /** Address and name came over; the password is asked for, after "Is this your server?". */
    class Password(val request: AccountConnectionRequest) : JoinArrival

    /** This device can't reach the server the other one uses, or gets no request from it. */
    data object NotReached : JoinArrival

    /** Something else answers at the server's address from here. */
    data object OtherServer : JoinArrival

    /** The server is asked too often right now. */
    data object ServerBusy : JoinArrival

    /** Somebody said no on the other device, or the server did. */
    data object Refused : JoinArrival

    /** The server gave a key, but it doesn't work on the way there: a proxy may take the header away. */
    data object KeyFailed : JoinArrival

    /** Approved, but not this device's request: look at the devices on the server. */
    data object SomethingElse : JoinArrival
}

/** The joiner, once proven: takes the address, asks the server for its own key and has the helper approve that. The helper's key never travels. */
internal suspend fun JoinSession.signIn(me: JoinDevice, server: (url: String, instanceId: String) -> JoinAsking): JoinArrival = try {
    val offer = receiveServer(me.name)
    val arrival = if (offer.password) {
        offer.urls.firstOrNull()?.let { JoinArrival.Password(AccountConnectionRequest(it, offer.user, "", isPlain(it))) } ?: JoinArrival.NotReached
    } else {
        request(offer, me, server)
    }
    // The other side may have hung up already; what this device got stays. It says there by itself that no answer came.
    try {
        finish(arrival is JoinArrival.SignedIn || arrival is JoinArrival.Password)
    } catch (_: JoinSession.SessionException) {
        // See above.
    }
    arrival
} finally {
    close()
}

private fun isPlain(url: String) = !url.startsWith("https://", ignoreCase = true)

private suspend fun JoinSession.request(offer: JoinServer, me: JoinDevice, server: (String, String) -> JoinAsking): JoinArrival {
    var why: JoinArrival = JoinArrival.NotReached
    val (asking, code) = reach(offer, me, server) { why = it } ?: return why
    try {
        val approved = try {
            approve(code)
        } catch (e: JoinSession.SessionException) {
            // It may have been approved before the line broke.
            if (e.failure == JoinSession.Failure.GONE) null else throw e
        }
        if (approved == false) return JoinArrival.Refused
        // The yes has been given by now. A helper that only says so doesn't keep us waiting.
        val request = withTimeoutOrNull(20_000) { asking.finish(offer.user) }
        return when {
            request != null -> JoinArrival.SignedIn(request)
            approved == null -> throw JoinSession.SessionException(JoinSession.Failure.GONE)
            else -> JoinArrival.SomethingElse
        }
    } catch (e: AndroidDeviceProblemException) {
        return when (e.problem) {
            AndroidDeviceProblem.Refused, AndroidDeviceProblem.Gone -> JoinArrival.Refused
            AndroidDeviceProblem.Unreachable -> JoinArrival.NotReached
            AndroidDeviceProblem.Busy -> JoinArrival.ServerBusy
            else -> JoinArrival.KeyFailed
        }
    } finally {
        asking.close()
    }
}

/** The first address that answers as the server the helper means, and that server's code for this device's request. [not] hears why one didn't. */
private suspend fun reach(offer: JoinServer, me: JoinDevice, server: (String, String) -> JoinAsking, not: (JoinArrival) -> Unit): Pair<JoinAsking, String>? {
    for (url in offer.urls.filter { it.startsWith("http", ignoreCase = true) }) {
        val asking = server(url, offer.id)
        try {
            return asking to asking.ask(me.name, me.kind.wire)
        } catch (e: AndroidDeviceProblemException) {
            asking.close()
            when (e.problem) {
                AndroidDeviceProblem.DifferentServer -> not(JoinArrival.OtherServer)
                AndroidDeviceProblem.Busy -> not(JoinArrival.ServerBusy)
                else -> Unit
            }
        }
    }
    return null
}

/**
 * The helper, once proven: asks its person about the new device by name, and only after their yes hands over the address and approves
 * its request. Null: they said no. [instanceId] is null where the server gives out no keys. [notIn] hears that the server doesn't take
 * the helper itself any more.
 */
internal suspend fun JoinSession.letIn(account: JoinAccount, instanceId: String?, notIn: () -> Unit = {}, ask: suspend (String) -> Boolean): JoinSession.Outcome? {
    val name = joinerName()
    if (!ask(name)) {
        try {
            refuse()
        } catch (_: JoinSession.SessionException) {
            // It left before it heard.
        }
        return null
    }
    return handOver(JoinServer(account.addresses, instanceId.orEmpty(), account.username, password = instanceId == null)) { code ->
        try {
            // What the person said yes to is what will stand in their list of devices.
            val same = JoinSession.clean(account.asking(code)) == name
            account.answer(code, letIn = same)
            same
        } catch (e: AndroidDeviceProblemException) {
            if (e.problem == AndroidDeviceProblem.SignInAgain) notIn()
            // Without a clear no from the server it may have been a yes.
            if (e.problem == AndroidDeviceProblem.Unreachable || e.problem == AndroidDeviceProblem.Busy) null else false
        }
    }
}

/** [JoinAsking] over the core. */
class DulcetJoinAsking(serverUrl: String, instanceId: String) : JoinAsking {
    private val access = AndroidNewDeviceAccess(serverUrl, instanceId, allowLocalHttp = isPlain(serverUrl))

    override suspend fun ask(name: String, kind: String) = access.ask(name, kind)

    override suspend fun finish(username: String) = access.finish(username)

    override fun close() = access.close()
}

/** [JoinAccount] over the core, for the account that is signed in here. */
class DulcetJoinAccount(account: AccountConnectionRequest, override val addresses: List<String>, me: JoinDevice) : JoinAccount {
    override val username = account.username
    private val access = AndroidDeviceAccess(account, me.name)

    override suspend fun offeredBy() = access.offeredBy()

    override suspend fun check() = access.check()

    override suspend fun asking(code: String) = access.asking(code)

    override suspend fun answer(code: String, letIn: Boolean) = access.answer(code, letIn)

    suspend fun devices() = access.devices()

    suspend fun remove(id: String) = access.remove(id)

    override suspend fun close() = access.close()
}
