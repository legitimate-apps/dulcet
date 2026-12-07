package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

/** Route metadata is copied at the Objective-C boundary; ownership stays in saved accounts. */
public class AppleConnectionRouteDto internal constructor(
    public val id: String,
    public val baseUrl: String,
    public val label: String?,
    public val verifiedAtEnrollment: Boolean,
    public val removed: Boolean,
    public val selected: Boolean,
    public val checkResult: String?,
    public val checkedAtEpochMilliseconds: Long?,
    public val checkErrorKind: String? = null,
)

public class AppleConnectionsOutcomeDto internal constructor(
    public val routes: List<AppleConnectionRouteDto>,
    public val enrolled: Boolean,
    public val errorKind: String?,
    public val isManual: Boolean = false,
)

/** Main-thread facade. SQLite state and the registry restore before any network consumer starts. */
public class AppleConnectionsClient(private val databaseName: String) {
    private val scope: CoroutineScope = MainScope()

    public fun restore(accountId: String, anchorUrl: String, username: String, serverIdentity: String): AppleConnectionsOutcomeDto =
        restore(accountId, anchorUrl, username, serverIdentity, allowLocalHttp = false)

    public fun restore(
        accountId: String,
        anchorUrl: String,
        username: String,
        serverIdentity: String,
        allowLocalHttp: Boolean,
    ): AppleConnectionsOutcomeDto =
        withStore { service -> service.restore(OwnershipAnchor(accountId, anchorUrl, username, serverIdentity), allowLocalHttp).toDto() }

    /**
     * Establishes only a fresh saved account's media nonce before its first reader opens.
     * Existing owned rows without a nonce remain closed; this never adopts or replaces them.
     */
    public fun initializeFreshOwnership(
        accountId: String, anchorUrl: String, username: String, serverIdentity: String,
    ): Boolean = try {
        val store = DulcetDriverFactory(databaseName).openDulcetDatabase()
        try {
            initializeFreshConnectionOwnership(store.database,
                OwnershipAnchor(accountId, anchorUrl, username, serverIdentity))
        } finally { store.close() }
    } catch (_: Throwable) { false }

    public fun startObserveSelection(completion: () -> Unit): ApplePlaybackWireOperation {
        val job = scope.launch { ConnectionRouteRegistry.changes.collect { completion() } }
        return object : ApplePlaybackWireOperation { override fun cancel() { job.cancel() } }
    }

    public fun remove(accountId: String, anchorUrl: String, username: String, serverIdentity: String, routeId: String): AppleConnectionsOutcomeDto =
        remove(accountId, anchorUrl, username, serverIdentity, routeId, allowLocalHttp = false)

    public fun remove(
        accountId: String,
        anchorUrl: String,
        username: String,
        serverIdentity: String,
        routeId: String,
        allowLocalHttp: Boolean,
    ): AppleConnectionsOutcomeDto =
        withStore { service -> service.remove(OwnershipAnchor(accountId, anchorUrl, username, serverIdentity), routeId, allowLocalHttp).toDto() }

    public fun startEnroll(
        accountId: String, anchorUrl: String, username: String, serverIdentity: String,
        bootstrapUrl: String, password: String,
        completion: (AppleConnectionsOutcomeDto) -> Unit,
    ): ApplePlaybackWireOperation {
        return startEnrollment(accountId, anchorUrl, username, serverIdentity, bootstrapUrl, password, false, completion)
    }

    public fun startAdd(
        accountId: String, anchorUrl: String, username: String, serverIdentity: String,
        bootstrapUrl: String, password: String, completion: (AppleConnectionsOutcomeDto) -> Unit,
    ): ApplePlaybackWireOperation = startEnrollment(accountId, anchorUrl, username, serverIdentity,
        bootstrapUrl, password, true, completion)

    public fun startSaveHomeAway(
        accountId: String,
        anchorUrl: String,
        username: String,
        serverIdentity: String,
        password: String,
        allowLocalHttp: Boolean,
        homeUrl: String?,
        awayUrl: String?,
        completion: (AppleConnectionsOutcomeDto) -> Unit,
    ): ApplePlaybackWireOperation {
        val job = scope.launch {
            val store = try { DulcetDriverFactory(databaseName).openDulcetDatabase() }
            catch (_: Throwable) { completion(AppleConnectionsOutcomeDto(emptyList(), false, "persistence")); return@launch }
            val result = try {
                when (val saved = service(store).saveManualAddresses(
                    ManualConnectionsSaveRequest(
                        anchor = OwnershipAnchor(accountId, anchorUrl, username, serverIdentity),
                        password = password,
                        allowLocalHttp = allowLocalHttp,
                        homeUrl = homeUrl,
                        awayUrl = awayUrl,
                    ),
                )) {
                    is ConnectionEnrollmentResult.Enrolled -> saved.snapshot.toDto()
                    is ConnectionEnrollmentResult.Failed -> AppleConnectionsOutcomeDto(
                        emptyList(),
                        false,
                        saved.error.connectionFailureKind(),
                    )
                }
            } catch (_: Throwable) { AppleConnectionsOutcomeDto(emptyList(), false, "persistence") }
            finally { store.close() }
            completion(result)
        }
        return object : ApplePlaybackWireOperation { override fun cancel() { job.cancel() } }
    }

    public fun startTestConnections(
        accountId: String,
        anchorUrl: String,
        username: String,
        serverIdentity: String,
        password: String,
        allowLocalHttp: Boolean,
        completion: (AppleConnectionsOutcomeDto) -> Unit,
    ): ApplePlaybackWireOperation {
        val job = scope.launch {
            val store = try { DulcetDriverFactory(databaseName).openDulcetDatabase() }
            catch (_: Throwable) { completion(AppleConnectionsOutcomeDto(emptyList(), false, "persistence")); return@launch }
            val result = try {
                when (val tested = service(store).testManualConnections(
                    anchor = OwnershipAnchor(accountId, anchorUrl, username, serverIdentity),
                    password = password,
                    allowLocalHttp = allowLocalHttp,
                )) {
                    is ConnectionEnrollmentResult.Enrolled -> tested.snapshot.toDto()
                    is ConnectionEnrollmentResult.Failed -> AppleConnectionsOutcomeDto(
                        emptyList(),
                        false,
                        tested.error.connectionFailureKind(),
                    )
                }
            } catch (_: Throwable) { AppleConnectionsOutcomeDto(emptyList(), false, "persistence") }
            finally { store.close() }
            completion(result)
        }
        return object : ApplePlaybackWireOperation { override fun cancel() { job.cancel() } }
    }

    /** Proactively re-probes configured routes (e.g. after a network change) and returns the selected route ID. */
    public fun startRecheckSelection(
        anchorUrl: String,
        username: String,
        completion: (String?) -> Unit,
    ): ApplePlaybackWireOperation {
        val job = scope.launch {
            val selected = try {
                ConnectionRouteRegistry.recheckAndAcquire(anchorUrl, username).lease?.routeId
            } catch (_: Throwable) {
                null
            }
            completion(selected)
        }
        return object : ApplePlaybackWireOperation { override fun cancel() { job.cancel() } }
    }

    private fun startEnrollment(
        accountId: String, anchorUrl: String, username: String, serverIdentity: String,
        bootstrapUrl: String, password: String, explicitAdd: Boolean, completion: (AppleConnectionsOutcomeDto) -> Unit,
    ): ApplePlaybackWireOperation {
        val job = scope.launch {
            val store = try { DulcetDriverFactory(databaseName).openDulcetDatabase() }
            catch (_: Throwable) { completion(AppleConnectionsOutcomeDto(emptyList(), false, "persistence")); return@launch }
            val result = try {
                when (val enrolled = service(store).enroll(ConnectionEnrollmentRequest(
                    OwnershipAnchor(accountId, anchorUrl, username, serverIdentity),
                    AccountConnectionRequest(bootstrapUrl, username, password, false), explicitAdd,
                ))) {
                    is ConnectionEnrollmentResult.Enrolled -> enrolled.snapshot.toDto()
                    is ConnectionEnrollmentResult.Failed -> AppleConnectionsOutcomeDto(emptyList(), false, enrolled.error.applePlaybackErrorKind())
                }
            } catch (_: Throwable) { AppleConnectionsOutcomeDto(emptyList(), false, "persistence") }
            finally { store.close() }
            completion(result)
        }
        return object : ApplePlaybackWireOperation { override fun cancel() { job.cancel() } }
    }

    private fun service(store: DulcetDatabaseStore) = ConnectionEnrollmentService(store.database,
        nowEpochMilliseconds = { (NSDate().timeIntervalSince1970 * 1000).toLong() })

    private fun withStore(block: (ConnectionEnrollmentService) -> AppleConnectionsOutcomeDto): AppleConnectionsOutcomeDto = try {
        val store = DulcetDriverFactory(databaseName).openDulcetDatabase()
        try { block(service(store)) } finally { store.close() }
    } catch (failure: ConnectionEnrollmentFailure) {
        AppleConnectionsOutcomeDto(emptyList(), false, failure.error.applePlaybackErrorKind())
    } catch (_: Throwable) { AppleConnectionsOutcomeDto(emptyList(), false, "persistence") }
}

private fun ConnectionSnapshot.toDto(): AppleConnectionsOutcomeDto {
    val current = ConnectionRouteRegistry.displayed(this)
    return AppleConnectionsOutcomeDto(current.routes.map {
        AppleConnectionRouteDto(
            it.id,
            it.baseUrl,
            it.label,
            it.verifiedAtEnrollment,
            it.removed,
            it.id == current.selectedRouteId,
            current.checks[it.id]?.result?.name,
            current.checks[it.id]?.checkedAtEpochMilliseconds,
            current.checks[it.id]?.errorKind,
        )
    }, enrolled, null, isManual = isManual)
}
