package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [value] is null exactly when [errorKind] is set: `notOffered`, `differentServer`, `refused`, `gone`, `signInAgain`, `busy`,
 * `unreachable`, `failed`, or `closed` for what [AppleNewDeviceClient.close] or [AppleDeviceAccessClient.close] cut short.
 */
public class AppleDeviceAccessOutcome<T : Any> internal constructor(public val value: T?, public val errorKind: String?)

/** What a device that was let in signs in with. [secret] goes where a password goes, and into the keychain like one. */
public class AppleNewDeviceAccountDto internal constructor(public val serverUrl: String, public val username: String, public val secret: String) {
    override fun toString(): String = "AppleNewDeviceAccountDto(<redacted>)"
}

public class AppleAskingDeviceDto internal constructor(public val name: String, public val kind: String)

/** [letInBy] is what let it in was called, [letInById] who that was. Times are ISO 8601, as the server wrote them. */
public class AppleOwnDeviceDto internal constructor(
    public val id: String, public val name: String, public val kind: String, public val letInBy: String?,
    public val addedAt: String?, public val lastUsedAt: String?, public val isThisOne: Boolean,
    public val letInById: String?,
)

/** The new device's half ([NewDeviceAccess]). Every completion arrives on the main thread, exactly once. */
public class AppleNewDeviceClient public constructor(serverUrl: String, instanceId: String, allowLocalHttp: Boolean) {
    private val access = NewDeviceAccess(serverUrl, instanceId, allowLocalHttp)
    private val scope = MainScope()

    /** Answers with the code the signed-in device needs. */
    public fun ask(name: String, kind: String, completion: (AppleDeviceAccessOutcome<String>) -> Unit): Unit =
        scope.answer(completion) { access.ask(name, kind) }

    public fun finish(username: String, completion: (AppleDeviceAccessOutcome<AppleNewDeviceAccountDto>) -> Unit): Unit =
        scope.answer(completion) { access.finish(username).let { AppleNewDeviceAccountDto(it.serverUrl, it.username, it.secret) } }

    /** A sign-in that is cut short gets a moment to end the key it may have been given; nobody else can. */
    public fun close() {
        val waits = scope.coroutineContext[Job]
        scope.cancel()
        MainScope().launch {
            withTimeoutOrNull(5_000L) { waits?.join() }
            access.close()
        }
    }
}

/** What a signed-in device can do about the others ([DeviceAccess]). Every completion arrives on the main thread, exactly once. */
public class AppleDeviceAccessClient public constructor(account: AppleServerAdminAccount) {
    private val access = DeviceAccess(HttpServerAdminExchange(AuthenticatedEndpointCredentials(
        account.normalizedBaseUrl, account.username, account.password, account.allowLocalHttp)), account.username, account.password, account.deviceName)
    private val scope = MainScope()

    /** Answers with the id of the server where it gives each device its own key, and with `notOffered` elsewhere. */
    public fun offeredBy(completion: (AppleDeviceAccessOutcome<String>) -> Unit): Unit =
        scope.answer(completion) { access.offeredBy() ?: throw DeviceAccessFailure(DeviceAccessFailureKind.NotOffered) }

    /** Whether the server still takes this device itself, or `signInAgain`. The id it lets others in as. */
    public fun check(completion: (AppleDeviceAccessOutcome<String>) -> Unit): Unit = scope.answer(completion) { access.check() }

    public fun asking(code: String, completion: (AppleDeviceAccessOutcome<AppleAskingDeviceDto>) -> Unit): Unit =
        scope.answer(completion) { access.asking(code).let { AppleAskingDeviceDto(it.name, it.kind) } }

    /** [completion] gets null when the server took the answer, or why it didn't. */
    public fun answer(code: String, letIn: Boolean, completion: (String?) -> Unit): Unit =
        scope.answer<Unit>({ completion(it.errorKind) }) { access.answer(code, letIn) }

    public fun devices(completion: (AppleDeviceAccessOutcome<List<AppleOwnDeviceDto>>) -> Unit): Unit = scope.answer(completion) {
        access.devices().map { AppleOwnDeviceDto(it.id, it.name, it.kind, it.letInBy, it.addedAt, it.lastUsedAt, it.isThisOne, it.letInById) }
    }

    public fun remove(id: String, completion: (String?) -> Unit): Unit = scope.answer<Unit>({ completion(it.errorKind) }) { access.remove(id) }

    /** Not before a device that was let in has its key: a yes counts only as long as who gave it is signed in. */
    public fun close(): Unit = atLast { access.close() }

    /** Instead of [close], when this device signs out: its own key ends too, if the server answers soon. */
    public fun leave(): Unit = atLast { access.leave() }

    private fun atLast(work: suspend () -> Unit) {
        scope.launch { try { withTimeoutOrNull(5_000L) { work() } } catch (_: Throwable) {} finally { scope.cancel() } }
    }
}

private fun <T : Any> CoroutineScope.answer(completion: (AppleDeviceAccessOutcome<T>) -> Unit, work: suspend () -> T) {
    launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
        completion(try { AppleDeviceAccessOutcome(work(), null) }
            catch (_: CancellationException) { AppleDeviceAccessOutcome<T>(null, "closed") }
            catch (failure: DeviceAccessFailure) { AppleDeviceAccessOutcome<T>(null, failure.kind.name.replaceFirstChar { it.lowercase() }) }
            catch (_: Throwable) { AppleDeviceAccessOutcome<T>(null, "failed") })
    }
}
