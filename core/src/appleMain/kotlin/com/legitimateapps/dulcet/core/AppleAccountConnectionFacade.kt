package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

/** Synchronous cancellation handle exported to Apple platform shells. */
public interface AppleAccountConnectOperation {
    /** Best-effort, idempotent cancellation of the in-flight account negotiation. */
    public fun cancel()
}

/** Flat completion payload: an [account] or an [error], and neither when an identity check found the same library. */
public class AppleAccountConnectOutcome internal constructor(
    public val account: ConnectedAccount?,
    public val error: DomainError?,
    public val errorKind: AppleAccountErrorKind?,
    public val errorPresentation: AppleAccountErrorPresentation?,
    /** As in [AccountConnectionResult.Failed]. */
    public val plainHttpAddress: String? = null,
) {
    /** Same transient classification and capped Retry-After as the reader reconnect. */
    public val automaticRetryFloorMilliseconds: Long = error?.automaticRetryFloorMillis() ?: -1
}

/** Localizable presentation inputs derived exhaustively from the closed domain-error hierarchy. */
public class AppleAccountErrorPresentation internal constructor(
    public val kind: String,
    public val targetHost: String?,
    public val invalidServerURLIsInternationalized: Boolean,
)

/** Flat, closed discriminator for exhaustive Apple presentation mapping. */
public enum class AppleAccountErrorKind {
    InputInvalidServerUrl,
    TransportUnreachable,
    TransportTimeout,
    TransportCancelled,
    SecurityTlsUntrusted,
    SecurityLocalExceptionViolated,
    SecurityRedirectRejected,
    ProtocolMalformedEnvelope,
    ProtocolServerIdentityChanged,
    ProtocolIncompatible,
    ProtocolNotASubsonicServer,
    ProtocolTooLarge,
    ServerKnown,
    ServerUnknown,
    AuthInvalidCredentials,
    AuthTokenAuthUnsupported,
    AuthForbidden,
    AuthDeviceRemoved,
    AuthUnsupportedAuthenticationChallenge,
    AuthCrossOriginRedirectRejected,
    CapabilityUnsupported,
}

/**
 * Objective-C-interoperable account-connect facade.
 *
 * It returns the operation handle synchronously, delivers exactly one completion on the Apple main
 * dispatcher, and never lets a Kotlin exception cross the framework boundary.
 */
public class AppleAccountConnectionClient internal constructor(
    private val connector: AccountConnector,
) {
    /** Objective-C/Swift-visible production constructor. */
    public constructor() : this(AccountConnector())

    private val scope: CoroutineScope = MainScope()

    /** [savedIdentity]: with what is saved, not typed; an address without encryption first says that it's still that server. Otherwise empty.
     * [typed]: a person just entered this address and may be asked about a home without encryption. */
    public fun startConnect(
        request: AccountConnectionRequest,
        savedIdentity: String,
        typed: Boolean,
        completion: (AppleAccountConnectOutcome) -> Unit,
    ): AppleAccountConnectOperation {
        val operation = AppleAccountConnectOperationImpl(scope, { connector.connect(request, savedIdentity, typed).toAppleOutcome() }, completion)
        operation.start()
        return operation
    }

    /**
     * Before asking to replace a saved account whose server answers with another identity: whether
     * that server still holds the library this device knows (`ServerIdentityGate`). No error means it
     * does and the new identity is accepted; `ProtocolServerIdentityChanged` means another library;
     * any other error means the server did not say, and nothing changed.
     */
    public fun startLibraryCheck(
        databaseName: String,
        providerInstanceId: String,
        savedIdentity: String,
        connectedIdentity: String,
        request: AccountConnectionRequest,
        completion: (AppleAccountConnectOutcome) -> Unit,
    ): AppleAccountConnectOperation {
        val operation = AppleAccountConnectOperationImpl(scope, {
            if (!SavedServerPolicy.mayHoldTheSameLibrary(savedIdentity, connectedIdentity)) {
                return@AppleAccountConnectOperationImpl AccountConnectionResult.Failed(DomainError.Protocol.ServerIdentityChanged).toAppleOutcome()
            }
            val opened = DulcetDriverFactory(databaseName = databaseName).openDulcetDatabase()
            try {
                val identities = ServerIdentityStore(opened.database)
                // An account saved before identities were stored here is judged by its saved one.
                opened.database.transaction {
                    if (savedIdentity.isNotEmpty() && identities.read(providerInstanceId).isEmpty())
                        identities.accept(providerInstanceId, savedIdentity)
                }
                ServerIdentityGate(opened.database, providerInstanceId, request, connectedIdentity).validate()
                    ?.let { AccountConnectionResult.Failed(it).toAppleOutcome() }
                    ?: AppleAccountConnectOutcome(null, null, null, null)
            } finally { opened.close() }
        }, completion)
        operation.start()
        return operation
    }

    /** The person kept the local data of an account whose server holds another library: look afresh next time. */
    public fun libraryQuestionAnswered(providerInstanceId: String) { OtherLibraries.forget(providerInstanceId) }
}

private class AppleAccountConnectOperationImpl(
    private val scope: CoroutineScope,
    private val negotiate: suspend () -> AppleAccountConnectOutcome,
    private val completion: (AppleAccountConnectOutcome) -> Unit,
) : AppleAccountConnectOperation {
    private var delivered = false
    private val job: Job = scope.launch(start = CoroutineStart.LAZY) {
        val result = try {
            negotiate()
        } catch (_: CancellationException) {
            AccountConnectionResult.Failed(DomainError.Transport.Cancelled).toAppleOutcome()
        } catch (failure: Throwable) {
            AccountConnectionResult.Failed(mapAccountConnectionFailure(failure)).toAppleOutcome()
        }
        deliver(result)
    }.also { operationJob ->
        operationJob.invokeOnCompletion { failure ->
            if (failure is CancellationException) {
                scope.launch {
                    deliver(
                        AccountConnectionResult.Failed(DomainError.Transport.Cancelled)
                            .toAppleOutcome(),
                    )
                }
            }
        }
    }

    fun start() {
        // Schedule rather than entering the lazy coroutine inline: the caller receives this handle
        // before even an input-validation completion can be delivered.
        scope.launch { job.start() }
    }

    override fun cancel() {
        job.cancel()
    }

    private fun deliver(outcome: AppleAccountConnectOutcome) {
        if (delivered) return
        delivered = true
        completion(outcome)
    }
}

private fun AccountConnectionResult.toAppleOutcome(): AppleAccountConnectOutcome = when (this) {
    is AccountConnectionResult.Connected -> AppleAccountConnectOutcome(
        account = account,
        error = null,
        errorKind = null,
        errorPresentation = null,
    )
    is AccountConnectionResult.Failed -> AppleAccountConnectOutcome(
        account = null,
        error = error,
        errorKind = error.toAppleErrorKind(),
        errorPresentation = error.toAppleErrorPresentation(),
        plainHttpAddress = plainHttpAddress,
    )
}

internal fun DomainError.toAppleErrorPresentation(): AppleAccountErrorPresentation = when (this) {
    is DomainError.Input.InvalidServerUrl -> AppleAccountErrorPresentation(
        kind = "invalidServerURL",
        targetHost = null,
        invalidServerURLIsInternationalized =
            reason == InvalidServerUrlReason.UnsupportedInternationalizedHost,
    )
    DomainError.Transport.Unreachable -> applePresentation("transportUnreachable")
    DomainError.Transport.Timeout -> applePresentation("transportTimeout")
    DomainError.Transport.Cancelled -> applePresentation("transportCancelled")
    is DomainError.Security.TlsUntrusted -> applePresentation("tlsUntrusted")
    DomainError.Security.LocalExceptionViolated -> applePresentation("localNetworkPolicyRejected")
    is DomainError.Security.RedirectRejected,
    DomainError.Security.ResourceOutsideRoute -> applePresentation("redirectRejected")
    DomainError.Protocol.ServerIdentityChanged -> applePresentation("serverIdentityChanged")
    DomainError.Protocol.MalformedEnvelope,
    is DomainError.Protocol.UnexpectedContentType,
    DomainError.Protocol.UnexpectedBinary,
    -> applePresentation("malformedEnvelope")
    // The server did nothing wrong: the answer is well formed and larger than Dulcet reads (§18.4).
    DomainError.Protocol.TooLarge -> applePresentation("responseTooLarge")
    is DomainError.Protocol.Incompatible -> applePresentation("incompatibleProtocol")
    DomainError.Protocol.NotASubsonicServer -> applePresentation("notASubsonicServer")
    is DomainError.Server.Busy -> applePresentation("knownServerError")
    is DomainError.Server.Known -> applePresentation("knownServerError")
    is DomainError.Server.Unknown -> applePresentation("unknownServerError")
    is DomainError.Server.HttpStatus -> applePresentation("unknownServerError")
    DomainError.Auth.InvalidCredentials -> applePresentation("invalidCredentials")
    DomainError.Auth.DeviceRemoved -> applePresentation("deviceRemoved")
    DomainError.Auth.TokenAuthUnsupported -> applePresentation("tokenAuthenticationUnsupported")
    DomainError.Auth.Forbidden -> applePresentation("forbidden")
    DomainError.Auth.UnsupportedAuthenticationChallenge ->
        applePresentation("unsupportedAuthenticationChallenge")
    is DomainError.Auth.CrossOriginRedirectRejected -> AppleAccountErrorPresentation(
        kind = "crossOriginRedirectRejected",
        targetHost = targetHost.value,
        invalidServerURLIsInternationalized = false,
    )
    DomainError.Playback.NoPlayableSource -> applePresentation("knownServerError")
    is DomainError.CapabilityUnsupported -> applePresentation("capabilityUnsupported")
}

private fun applePresentation(kind: String): AppleAccountErrorPresentation =
    AppleAccountErrorPresentation(
        kind = kind,
        targetHost = null,
        invalidServerURLIsInternationalized = false,
    )

internal fun DomainError.toAppleErrorKind(): AppleAccountErrorKind = when (this) {
    DomainError.Protocol.ServerIdentityChanged -> AppleAccountErrorKind.ProtocolServerIdentityChanged
    is DomainError.Input.InvalidServerUrl -> AppleAccountErrorKind.InputInvalidServerUrl
    DomainError.Transport.Unreachable -> AppleAccountErrorKind.TransportUnreachable
    DomainError.Transport.Timeout -> AppleAccountErrorKind.TransportTimeout
    DomainError.Transport.Cancelled -> AppleAccountErrorKind.TransportCancelled
    is DomainError.Security.TlsUntrusted -> AppleAccountErrorKind.SecurityTlsUntrusted
    DomainError.Security.LocalExceptionViolated -> AppleAccountErrorKind.SecurityLocalExceptionViolated
    is DomainError.Security.RedirectRejected,
    DomainError.Security.ResourceOutsideRoute -> AppleAccountErrorKind.SecurityRedirectRejected
    DomainError.Protocol.MalformedEnvelope,
    is DomainError.Protocol.UnexpectedContentType,
    DomainError.Protocol.UnexpectedBinary,
    -> AppleAccountErrorKind.ProtocolMalformedEnvelope
    DomainError.Protocol.TooLarge -> AppleAccountErrorKind.ProtocolTooLarge
    is DomainError.Protocol.Incompatible -> AppleAccountErrorKind.ProtocolIncompatible
    DomainError.Protocol.NotASubsonicServer -> AppleAccountErrorKind.ProtocolNotASubsonicServer
    is DomainError.Server.Busy -> AppleAccountErrorKind.ServerKnown
    is DomainError.Server.Known -> AppleAccountErrorKind.ServerKnown
    is DomainError.Server.Unknown -> AppleAccountErrorKind.ServerUnknown
    is DomainError.Server.HttpStatus -> AppleAccountErrorKind.ServerUnknown
    DomainError.Auth.InvalidCredentials -> AppleAccountErrorKind.AuthInvalidCredentials
    DomainError.Auth.TokenAuthUnsupported -> AppleAccountErrorKind.AuthTokenAuthUnsupported
    DomainError.Auth.Forbidden -> AppleAccountErrorKind.AuthForbidden
    DomainError.Auth.DeviceRemoved -> AppleAccountErrorKind.AuthDeviceRemoved
    DomainError.Auth.UnsupportedAuthenticationChallenge ->
        AppleAccountErrorKind.AuthUnsupportedAuthenticationChallenge
    is DomainError.Auth.CrossOriginRedirectRejected ->
        AppleAccountErrorKind.AuthCrossOriginRedirectRejected
    DomainError.Playback.NoPlayableSource -> AppleAccountErrorKind.ServerKnown
    is DomainError.CapabilityUnsupported -> AppleAccountErrorKind.CapabilityUnsupported
}
