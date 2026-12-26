package com.legitimateapps.dulcet.core

/** Why a device could not be let in, or the list of devices not be read ([DeviceAccessFailureKind]). */
public enum class AndroidDeviceProblem { NotOffered, DifferentServer, Refused, Gone, SignInAgain, Busy, Unreachable, Failed }

public class AndroidDeviceProblemException public constructor(public val problem: AndroidDeviceProblem) : Exception(problem.name)

/** One of the person's devices. [letInBy] is what let it in was called, [letInById] who that was; times are ISO 8601, as the server wrote them. */
public class AndroidOwnDevice public constructor(
    public val id: String, public val name: String, public val kind: String, public val letInBy: String?,
    public val addedAt: String?, public val lastUsedAt: String?, public val isThisOne: Boolean,
    public val letInById: String?,
)

/** The new device's half ([NewDeviceAccess]). */
public class AndroidNewDeviceAccess public constructor(serverUrl: String, instanceId: String, private val allowLocalHttp: Boolean) {
    private val access = NewDeviceAccess(serverUrl, instanceId, allowLocalHttp)

    /** The code the signed-in device needs. */
    public suspend fun ask(name: String, kind: String): String = answered { access.ask(name, kind) }

    /** Waits for the yes and takes the key, which stands in the password's place. */
    public suspend fun finish(username: String): AccountConnectionRequest = answered {
        access.finish(username).let { AccountConnectionRequest(it.serverUrl, it.username, it.secret, allowLocalHttp) }
    }

    public fun close(): Unit = access.close()
}

/** What a signed-in device can do about the others ([DeviceAccess]). [deviceName] is this device's model, never the name somebody gave it. */
public class AndroidDeviceAccess public constructor(account: AccountConnectionRequest, deviceName: String) {
    private val access = DeviceAccess(HttpServerAdminExchange(AuthenticatedEndpointCredentials(
        account.serverUrl, account.username, account.password, account.allowLocalHttp)), account.username, account.password, deviceName)

    /** The id of a server that gives each device its own key; null elsewhere. */
    public suspend fun offeredBy(): String? = answered { access.offeredBy() }

    /** Whether the server still takes this device itself; [AndroidDeviceProblem.SignInAgain] when not. The id it lets others in as. */
    public suspend fun check(): String = answered { access.check() }

    /** The name of the device behind the server's code. */
    public suspend fun asking(code: String): String = answered { access.asking(code).name }

    public suspend fun answer(code: String, letIn: Boolean): Unit = answered { access.answer(code, letIn) }

    public suspend fun devices(): List<AndroidOwnDevice> = answered {
        access.devices().map { AndroidOwnDevice(it.id, it.name, it.kind, it.letInBy, it.addedAt, it.lastUsedAt, it.isThisOne, it.letInById) }
    }

    public suspend fun remove(id: String): Unit = answered { access.remove(id) }

    /** Not before a device that was let in has its key: a yes counts only as long as who gave it is signed in. */
    public suspend fun close(): Unit = access.close()

    /** Instead of [close], when this device signs out: its own key ends too, if the server answers. */
    public suspend fun leave(): Unit = access.leave()
}

private inline fun <T> answered(work: () -> T): T = try { work() } catch (failure: DeviceAccessFailure) {
    throw AndroidDeviceProblemException(when (failure.kind) {
        DeviceAccessFailureKind.NotOffered -> AndroidDeviceProblem.NotOffered
        DeviceAccessFailureKind.DifferentServer -> AndroidDeviceProblem.DifferentServer
        DeviceAccessFailureKind.Refused -> AndroidDeviceProblem.Refused
        DeviceAccessFailureKind.Gone -> AndroidDeviceProblem.Gone
        DeviceAccessFailureKind.SignInAgain -> AndroidDeviceProblem.SignInAgain
        DeviceAccessFailureKind.Busy -> AndroidDeviceProblem.Busy
        DeviceAccessFailureKind.Unreachable -> AndroidDeviceProblem.Unreachable
        DeviceAccessFailureKind.Failed -> AndroidDeviceProblem.Failed
    })
}
