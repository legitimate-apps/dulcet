package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import kotlin.time.Clock

public data class ConnectionEnrollmentRequest(
    val anchor: OwnershipAnchor,
    val bootstrap: AccountConnectionRequest,
    /** Only a person's Add/re-add action may clear the chosen route's local removal. */
    val explicitAdd: Boolean = false,
) {
    override fun toString(): String = "ConnectionEnrollmentRequest(<redacted>)"
}

public sealed interface ConnectionEnrollmentResult {
    public data class Enrolled(val snapshot: ConnectionSnapshot) : ConnectionEnrollmentResult
    public data class Failed(val error: DomainError) : ConnectionEnrollmentResult
}

/**
 * Storage and publication are additive. This class has no handle to bindMedia, cache bind,
 * purgeNamespace, secure credentials or any owned-row mutation.
 * Restore snapshots routes and their generation in one SQL statement. Atomic generation-fenced
 * publication also rejects delayed publishers from other handles or dispatchers.
 */
internal class ConnectionEnrollmentStore(
    private val database: DulcetDatabase,
    private val candidateProbe: ConnectionCandidateProbe = TlsConnectionCandidateProbe(),
) {
    fun snapshot(anchor: OwnershipAnchor): ConnectionSnapshot {
        val row = database.connectionsQueries.selectEnrollment(anchor.accountId).executeAsOneOrNull()
        if (row == null) return ConnectionSnapshot(anchor, emptyList(), null, 0, false)
        if (row.ownership_anchor != canonicalConnectionBase(anchor.normalizedBaseUrl, true) ||
            row.username != anchor.username || row.server_identity != anchor.serverIdentity
        ) throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
        val routes = database.connectionsQueries.selectRoutes(anchor.accountId).executeAsList()
        return ConnectionSnapshot(anchor, routes.map {
            ConnectionRoute(it.route_id, it.normalized_base_url, it.label, it.role, it.priority.toInt(), it.enabled == 1L, it.tombstoned == 1L)
        }, row.selected_route_id, row.directory_revision, true, checks = routes.mapNotNull {
            if (it.enabled == 1L && it.tombstoned == 0L) it.last_verified_wall?.let { wall ->
                it.route_id to ConnectionCheck(ConnectionCheckResult.Ready, wall, 0)
            } else null
        }.toMap())
    }

    fun restore(anchor: OwnershipAnchor): ConnectionSnapshot {
        val rows = database.connectionsQueries.selectPublication(anchor.accountId).executeAsList()
        val row = rows.firstOrNull() ?: return ConnectionSnapshot(anchor, emptyList(), null, 0, false)
        if (row.ownership_anchor != canonicalConnectionBase(anchor.normalizedBaseUrl, true) ||
            row.username != anchor.username || row.server_identity != anchor.serverIdentity) {
            ConnectionRouteRegistry.publish(anchor, null, row.generation)
            throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
        }
        val routes = rows.mapNotNull { item -> item.route_id?.let { id ->
            ConnectionRoute(id, requireNotNull(item.normalized_base_url), item.label,
                requireNotNull(item.role), requireNotNull(item.priority).toInt(), item.enabled == 1L, item.tombstoned == 1L)
        } }
        // Enrollment already performed the authenticated identity checks. Preserve their actual
        // wall time for Account even before an ordinary request starts the live coordinator.
        val checks = rows.mapNotNull { item ->
            if (item.enabled == 1L && item.tombstoned == 0L) item.last_verified_wall?.let { wall ->
                requireNotNull(item.route_id) to ConnectionCheck(ConnectionCheckResult.Ready, wall, 0)
            } else null
        }.toMap()
        val result = ConnectionSnapshot(anchor, routes, row.selected_route_id, row.directory_revision, true, checks = checks)
        val route = routes.singleOrNull { it.id == result.selectedRouteId && it.verifiedAtEnrollment && !it.removed }
        val published = ConnectionRouteRegistry.publishConfiguration(anchor, route?.let {
            RouteLease(it.baseUrl, it.id, lineage(anchor.serverIdentity), result.revision, row.generation)
        }, row.generation, rows.filter { it.route_directory_revision == row.directory_revision }.mapNotNull { item ->
            routes.singleOrNull { it.id == item.route_id }?.let {
                RouteCandidate(it, RouteLease(it.baseUrl, it.id, lineage(anchor.serverIdentity), result.revision, row.generation))
            }
        }, probe = candidateProbe)
        // A newer publication won while this statement was being consumed. Refresh the UI result
        // without giving this older publisher another opportunity to replace its authorization.
        return if (published) result else snapshot(anchor)
    }

    /**
     * After the gate accepted [identity]: publishes the routes under it, and readmits the ones set
     * aside while the server answered as another instance, also when it has gone back since.
     */
    fun followAcceptedIdentity(accountId: String, identity: String) {
        val row = database.connectionsQueries.selectEnrollment(accountId).executeAsOneOrNull() ?: return
        val anchor = OwnershipAnchor(accountId, row.ownership_anchor, row.username, identity)
        val published = ConnectionRouteRegistry.publishedGeneration(anchor)
        if (row.server_identity != identity || published == null) return
        if (published == row.generation) {
            if (ConnectionRouteRegistry.leaseFor(anchor.normalizedBaseUrl, anchor.username) != null ||
                ConnectionRouteRegistry.identityRoute(anchor.normalizedBaseUrl, anchor.username) == null) return
            database.connectionsQueries.advanceGeneration(accountId)
        }
        try { restore(anchor) } catch (_: ConnectionEnrollmentFailure) { }
    }

    /** Reject received continuity violations before any later source-availability check. */
    fun validateDirectory(anchor: OwnershipAnchor, directory: ConnectionDirectory) {
        val stored = database.connectionsQueries.selectEnrollment(anchor.accountId).executeAsOneOrNull()
        validateDirectoryContinuity(anchor, directory, stored?.principal_id,
            stored?.directory_revision ?: 0, stored?.directory_json)
    }

    fun commit(anchor: OwnershipAnchor, directory: ConnectionDirectory, bootstrapBase: String,
        verifiedRouteIds: Set<String>, verifiedWall: Long, expectedOwnership: ConnectionOwnershipFence? = null,
        explicitReAddBase: String? = null,
        expectedTransport: ConnectionTransportFence? = null,
        busyRouteIds: Set<String> = emptySet(),
    ): ConnectionSnapshot {
        database.transaction {
            expectedOwnership?.checkCurrent(database, anchor)
            expectedTransport?.checkCurrent(database, anchor)
            val before = snapshot(anchor)
            val stored = database.connectionsQueries.selectEnrollment(anchor.accountId).executeAsOneOrNull()
            validateDirectoryContinuity(anchor, directory, stored?.principal_id,
                stored?.directory_revision ?: 0, stored?.directory_json)
            val normalizedAnchor = canonicalConnectionBase(anchor.normalizedBaseUrl, true)
            val source = directory.routes.singleOrNull { it.baseUrl == bootstrapBase && it.id in verifiedRouteIds }
                ?: throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
            val explicitTarget = explicitReAddBase?.let { base ->
                directory.routes.singleOrNull { it.baseUrl == base && it.id in verifiedRouteIds }
                    ?: throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
            }
            val previous = before.routes.associateBy { it.id }
            if (previous[source.id]?.removed == true && explicitTarget?.id != source.id) {
                throw ConnectionEnrollmentFailure(DomainError.Transport.Unreachable)
            }
            val admitted = verifiedRouteIds.toMutableSet()
            database.connectionsQueries.disableRoutes(anchor.accountId)
            directory.routes.forEach { route ->
                val old = previous[route.id]
                // A changed address needs a new successful probe; tombstones are persistent.
                val removed = old?.removed == true && route.id != explicitTarget?.id
                val verifiedAt = when {
                    route.id in verifiedRouteIds -> verifiedWall
                    route.id in busyRouteIds && old?.verifiedAtEnrollment == true && old.baseUrl == route.baseUrl && !old.removed -> {
                        admitted += route.id
                        before.checks[route.id]?.checkedAtEpochMilliseconds
                    }
                    else -> null
                }
                database.connectionsQueries.putRoute(anchor.accountId, route.id, route.baseUrl, route.label,
                    route.role, route.priority.toLong(), if (route.id in admitted && !removed) 1L else 0L,
                    if (removed) 1L else 0L, directory.revision, verifiedAt)
            }
            val selected = explicitTarget?.id ?: before.selectedRouteId?.takeIf { id ->
                directory.routes.any { it.id == id && id in admitted && previous[id]?.removed != true }
            } ?: source.id.takeIf { !before.enrolled }
            database.connectionsQueries.putEnrollment(anchor.accountId, normalizedAnchor, anchor.username,
                anchor.serverIdentity, directory.principalId, directory.revision,
                stored?.bootstrap_base ?: bootstrapBase, selected, (stored?.generation ?: 0) + 1, directory.json)
        }
        return restore(anchor)
    }

    fun remove(anchor: OwnershipAnchor, routeId: String): ConnectionSnapshot {
        database.transaction {
            val before = snapshot(anchor)
            if (!before.enrolled) return@transaction
            database.connectionsQueries.removeRoute(anchor.accountId, routeId)
            // Phase 1 has no automatic selector, including no bootstrap fallback.
            // Every removal advances transport generation so already prepared work is fenced.
            database.connectionsQueries.selectRoute(before.selectedRouteId.takeUnless { it == routeId }, anchor.accountId)
        }
        return restore(anchor)
    }

    /** Internal test seam; shipping account controls do not expose force-use or automatic switching. */
    fun selectForFixture(anchor: OwnershipAnchor, routeId: String): ConnectionSnapshot {
        val route = snapshot(anchor).routes.singleOrNull { it.id == routeId && it.verifiedAtEnrollment && !it.removed }
            ?: throw ConnectionEnrollmentFailure(DomainError.Transport.Unreachable)
        database.connectionsQueries.selectRoute(route.id, anchor.accountId)
        val snapshot = restore(anchor)
        // This deliberately fixed-route test seam bypasses the automatic selector. Product calls
        // never invoke it; native phase-1 proofs continue to pin their chosen executor address.
        val generation = database.connectionsQueries.selectEnrollment(anchor.accountId).executeAsOne().generation
        ConnectionRouteRegistry.publish(anchor,
            RouteLease(route.baseUrl, route.id, lineage(anchor.serverIdentity), snapshot.revision, generation), generation)
        return snapshot
    }

    companion object {
        private fun validateDirectoryContinuity(anchor: OwnershipAnchor, directory: ConnectionDirectory,
            storedPrincipalId: String?, storedRevision: Long, storedJson: String?,
        ) {
            if (directory.revision < storedRevision || storedPrincipalId != null &&
                (storedPrincipalId != directory.principalId ||
                    directory.revision == storedRevision && directory.json != storedJson)
            ) throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
            val normalizedAnchor = canonicalConnectionBase(anchor.normalizedBaseUrl, true)
            if (directory.username != anchor.username || directory.instanceId != lineage(anchor.serverIdentity) ||
                normalizedAnchor.startsWith("http:") && normalizedAnchor !in directory.legacyOwnershipAnchors
            ) throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
        }

        fun lineage(identity: String): String = try {
            val array = Json.parseToJsonElement(identity) as? JsonArray
            (array?.getOrNull(1) as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        } catch (_: Exception) { "" }
    }
}

/** A refresh source is transport provenance, never the saved ownership anchor. */
public object ConnectionEnrollmentSources {
    public fun verification(snapshot: ConnectionSnapshot): String? {
        val current = ConnectionRouteRegistry.displayed(snapshot)
        val admitted = current.routes.filter { !it.removed && it.baseUrl.startsWith("https://") &&
            (it.verifiedAtEnrollment || it.id == current.selectedRouteId && current.checks[it.id]?.result == ConnectionCheckResult.Ready) }
        return (admitted.firstOrNull { it.id == current.selectedRouteId } ?: admitted.firstOrNull())?.baseUrl
    }
}

/** New UUID accounts only: establish a nonce without binding, replacing or deleting any owned data. */
internal fun initializeFreshConnectionOwnership(database: DulcetDatabase, anchor: OwnershipAnchor): Boolean {
    KnownServers.shared.know(anchor.normalizedBaseUrl, anchor.username, anchor.serverIdentity)
    var initialized = false
    database.transaction {
        if (!MediaBindingIdentity.isValidBinding(anchor.accountId, anchor.normalizedBaseUrl, anchor.username) ||
            ServerIdentityStore(database).read(anchor.accountId) != anchor.serverIdentity || anchor.serverIdentity.isBlank() ||
            database.libraryDepthQueries.selectEntry(anchor.accountId, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY).executeAsOneOrNull() != null ||
            database.seenCacheQueries.selectBinding(anchor.accountId).executeAsOneOrNull() != null ||
            database.connectionsQueries.selectEnrollment(anchor.accountId).executeAsOneOrNull() != null ||
            database.downloadsQueries.selectDownloadsForServer(anchor.accountId).executeAsList().isNotEmpty() ||
            database.serverDataQueries.countRowsForServer(anchor.accountId).executeAsOne().sum != 1L
        ) return@transaction
        database.libraryDepthQueries.putEntry(anchor.accountId, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY,
            encodeMediaBinding(DownloadMediaBinding(anchor.accountId, anchor.normalizedBaseUrl, anchor.username)), 0)
        initialized = true
    }
    return initialized
}

/** A later removal or refresh supersedes an earlier suspended Add/Verify intent. */
internal data class ConnectionTransportFence(val generation: Long?) {
    fun checkCurrent(database: DulcetDatabase, anchor: OwnershipAnchor) {
        if (capture(database, anchor) != this) throw ConnectionEnrollmentFailure(DomainError.Transport.Cancelled)
    }
    companion object {
        fun capture(database: DulcetDatabase, anchor: OwnershipAnchor): ConnectionTransportFence =
            ConnectionTransportFence(database.connectionsQueries.selectEnrollment(anchor.accountId).executeAsOneOrNull()?.generation)
    }
}

/** Captured before any suspension and compared inside the route commit transaction. */
internal data class ConnectionOwnershipFence(
    val cacheScope: Pair<String, String>?,
    val mediaEpoch: String?,
    val acceptedIdentity: String,
) {
    /** The library may open meanwhile: a cache of the same account that wasn't there before is no other owner. */
    fun checkCurrent(database: DulcetDatabase, anchor: OwnershipAnchor) {
        val now = capture(database, anchor)
        if ((if (cacheScope == null) now.copy(cacheScope = null) else now) != this) throw ConnectionEnrollmentFailure(DomainError.Transport.Cancelled)
    }
    companion object {
        fun capture(database: DulcetDatabase, anchor: OwnershipAnchor): ConnectionOwnershipFence {
            val cache = database.seenCacheQueries.selectBinding(anchor.accountId).executeAsOneOrNull()
            val epoch = database.libraryDepthQueries.selectEntry(anchor.accountId, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY).executeAsOneOrNull()
            val identity = ServerIdentityStore(database).read(anchor.accountId)
            if (identity != anchor.serverIdentity || epoch == null ||
                cache != null && (!MediaBindingIdentity.sameEndpoint(cache.normalized_base_url, anchor.normalizedBaseUrl) || cache.username != anchor.username) ||
                epoch != null && !matchesMediaBinding(epoch, DownloadMediaBinding(anchor.accountId, anchor.normalizedBaseUrl, anchor.username))
            ) throw ConnectionEnrollmentFailure(DomainError.Transport.Cancelled)
            return ConnectionOwnershipFence(cache?.let { it.normalized_base_url to it.username }, epoch, identity)
        }
    }
}

/** A candidate check never has a credential argument, inherits no cookies, and follows no redirects. */
internal fun interface ConnectionCandidateProbe {
    suspend fun verify(baseUrl: String, expectedInstance: String): DomainError?
}

internal fun discoveryFailure(status: Int, retryAfter: String?): DomainError? = when {
    status == 200 -> null
    status == 429 || status.isGatewayStatus -> DomainError.Server.Busy(parseRetryAfterSeconds(retryAfter))
    else -> DomainError.Transport.Unreachable
}

internal class TlsConnectionCandidateProbe(
    private val transport: AccountClientTransport = AccountClientTransport.Default(),
) : ConnectionCandidateProbe {
    override suspend fun verify(baseUrl: String, expectedInstance: String): DomainError? {
        val client = createAccountHttpClient(transport) {
            expectSuccess = false; followRedirects = false
            install(HttpTimeout) { requestTimeoutMillis = 15_000; connectTimeoutMillis = 15_000; socketTimeoutMillis = 15_000 }
        }
        return try {
            val base = canonicalConnectionBase(baseUrl)
            client.prepareGet("$base/.well-known/dulcet").execute { response ->
                discoveryFailure(response.status.value, response.headers[HttpHeaders.RetryAfter])?.let { return@execute it }
                val limit = ConnectionDirectoryParser.MAX_BYTES
                if ((response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0) > limit) return@execute DomainError.Protocol.TooLarge
                val bytes = ByteArray(limit + 1); var size = 0
                val channel = response.bodyAsChannel()
                while (size < bytes.size) {
                    val count = channel.readAvailable(bytes, size, bytes.size - size)
                    if (count < 0) break
                    size += count
                }
                if (size > limit) return@execute DomainError.Protocol.TooLarge
                val doc = Json.parseToJsonElement(bytes.copyOf(size).decodeToString(throwOnInvalidSequence = true)) as? JsonObject
                    ?: return@execute DomainError.Protocol.MalformedEnvelope
                val server = doc["server"] as? JsonObject
                val instance = (server?.get("instanceId") as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (doc["standard"] != JsonPrimitive("dulcet") || instance != expectedInstance) {
                    return@execute DomainError.Protocol.ServerIdentityChanged
                }
                // The advertised API base must describe this receiving route, never a global WAN URL.
                val api = (doc["apis"] as? JsonArray)?.mapNotNull { it as? JsonObject }?.singleOrNull { it["version"] == JsonPrimitive("1") }
                val apiBase = (api?.get("baseUrl") as? JsonPrimitive)?.content
                if (apiBase != "$base/dulcet/v1" && apiBase != "$base/dulcet/v1/") {
                    return@execute DomainError.Protocol.MalformedEnvelope
                }
                null
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: IllegalArgumentException) { DomainError.Protocol.MalformedEnvelope }
        catch (failure: Throwable) { mapAccountConnectionFailure(failure) }
        finally { client.close() }
    }
}

internal class ConnectionEnrollmentService(
    private val database: DulcetDatabase,
    private val connect: suspend (AccountConnectionRequest) -> AccountConnectionResult = { AccountConnector().connectBootstrap(it) },
    private val probe: ConnectionCandidateProbe = TlsConnectionCandidateProbe(),
    private val fetch: (suspend (AccountConnectionRequest) -> AuthenticatedEndpointResponse)? = null,
    private val nowEpochMilliseconds: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val store = ConnectionEnrollmentStore(database)
    /** The first word about a saved account in every process: the screens', the player's and the downloads'. */
    fun restore(anchor: OwnershipAnchor): ConnectionSnapshot {
        KnownServers.shared.know(anchor.normalizedBaseUrl, anchor.username, anchor.serverIdentity)
        return store.restore(anchor)
    }
    fun snapshot(anchor: OwnershipAnchor): ConnectionSnapshot = store.snapshot(anchor)
    fun remove(anchor: OwnershipAnchor, routeId: String): ConnectionSnapshot = store.remove(anchor, routeId)

    suspend fun enroll(request: ConnectionEnrollmentRequest): ConnectionEnrollmentResult = try {
        val anchor = request.anchor
        val ownership = ConnectionOwnershipFence.capture(database, anchor)
        val transport = ConnectionTransportFence.capture(database, anchor)
        fun checkCurrent() {
            ownership.checkCurrent(database, anchor)
            transport.checkCurrent(database, anchor)
        }
        val before = store.snapshot(anchor)
        val chosen = if (request.explicitAdd || !before.enrolled) canonicalConnectionBase(request.bootstrap.serverUrl) else null
        // Refresh only through an admitted nonremoved route. An explicit Add can recover
        // through its previously listed chosen HTTPS bootstrap if that source is unavailable.
        val chosenAdmitted = chosen?.takeIf { target -> before.routes.any {
            it.baseUrl == target && it.verifiedAtEnrollment && !it.removed
        } }
        var base = if (!before.enrolled) requireNotNull(chosen) else
            chosenAdmitted ?: ConnectionEnrollmentSources.verification(before) ?: chosen?.takeIf { target ->
                before.routes.any { it.baseUrl == target }
            } ?: throw ConnectionEnrollmentFailure(DomainError.Transport.Unreachable)
        val expectedInstance = ConnectionEnrollmentStore.lineage(anchor.serverIdentity)
        if (expectedInstance.isBlank()) throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
        // Keep the whole source attempt together: public reachability alone does not prove
        // that its authenticated connection and bounded directory can be read.
        suspend fun loadSource(base: String): ConnectionDirectory {
            if (before.enrolled) probe.verify(base, expectedInstance)?.let { throw ConnectionEnrollmentFailure(it) }
            checkCurrent()
            val connected = when (val result = connect(request.bootstrap.copy(serverUrl = base, allowLocalHttp = false))) {
                is AccountConnectionResult.Failed -> throw ConnectionEnrollmentFailure(result.error)
                is AccountConnectionResult.Connected -> result.account
            }
            if (connected.normalizedBaseUrl != base || connected.canonicalUsername != anchor.username ||
                connected.serverIdentity != anchor.serverIdentity || 1 !in connected.capabilities.extensions["dulcetRoutes"].orEmpty()
            ) throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
            suspend fun directoryResponse(): AuthenticatedEndpointResponse {
                checkCurrent()
                fetch?.let { return it(request.bootstrap.copy(serverUrl = base, allowLocalHttp = false)) }
                val client = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(base, request.bootstrap.username,
                    request.bootstrap.password, false), "account.connections", useEnrolledRoute = false)
                return try {
                    client.requestRepeated("getDulcetConnections", emptyList(), formPost = true,
                        options = AuthenticatedEndpointRequestOptions(maxBodyBytes = ConnectionDirectoryParser.MAX_BYTES, rejectRedirects = true))
                } finally { client.close() }
            }
            var response = directoryResponse()
            checkCurrent()
            if (response.statusCode == 429 || response.statusCode in 500..599) {
                // Add and Verify await this operation. Give the same source one more try, never another address.
                val wait = parseRetryAfterSeconds(response.headers.retryAfter) ?: LIBRARY_BUSY_FLOOR
                delay(wait.coerceIn(LIBRARY_BUSY_FLOOR, LIBRARY_BUSY_CAP))
                response = directoryResponse()
                checkCurrent()
                if (response.statusCode in 500..599)
                    throw ConnectionEnrollmentFailure(DomainError.Server.HttpStatus(response.statusCode))
            }
            LibraryEndpointResponse(response.statusCode, response.body.decodeToString(), response.redactedUrl,
                retryAfter = response.headers.retryAfter).okPayload()
            if (response.statusCode !in 200..299) throw ConnectionEnrollmentFailure(DomainError.Server.HttpStatus(response.statusCode))
            val directory = ConnectionDirectoryParser.parse(response.body, expectedInstance, anchor.username)
            store.validateDirectory(anchor, directory)
            if (directory.routes.none { it.baseUrl == base })
                throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
            // Authenticated continuity and the separate secret-free API/base check are both required.
            probe.verify(base, expectedInstance)?.let { throw ConnectionEnrollmentFailure(it) }
            return directory
        }
        val directory = try { loadSource(base) } catch (failure: Throwable) {
            val error = when (failure) {
                is ConnectionEnrollmentFailure -> failure.error
                is AuthenticatedEndpointFailure -> failure.error
                is LibraryRequestFailure -> failure.error
                else -> null
            }
            val unavailable = error == DomainError.Transport.Unreachable || error == DomainError.Transport.Timeout ||
                error is DomainError.Security.TlsUntrusted
            val recovery = chosen?.takeIf { target ->
                unavailable && before.enrolled && request.explicitAdd && target != base &&
                    before.routes.any { it.baseUrl == target }
            } ?: throw failure
            checkCurrent()
            base = recovery
            // Exactly one explicit known bootstrap attempt, with its own TLS/lineage checks.
            // Target authentication and commit stay outside this source-only recovery boundary.
            loadSource(base)
        }
        val source = directory.routes.singleOrNull { it.baseUrl == base }
            ?: throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
        val verified = mutableSetOf(source.id)
        val busy = mutableSetOf<String>()
        val removedRouteIds = before.routes.filter { it.removed }.mapTo(mutableSetOf()) { it.id }
        // Removal forbids every dial, including the credential-free admission probe. Only
        // the person's explicit Add of that chosen address may probe its tombstoned route.
        directory.routes.filter { it.id != source.id &&
            (it.id !in removedRouteIds || (request.explicitAdd && it.baseUrl == chosen))
        }.forEach { route ->
            val error = probe.verify(route.baseUrl, expectedInstance)
            if (error == null) verified += route.id
            else if (error is DomainError.Server.Busy || error.isGatewayFailure) {
                if (request.explicitAdd && route.baseUrl == chosen) throw ConnectionEnrollmentFailure(error)
                busy += route.id
            }
        }
        if (request.explicitAdd) {
            val target = directory.routes.singleOrNull { it.baseUrl == chosen && it.id in verified }
                ?: throw ConnectionEnrollmentFailure(DomainError.Transport.Unreachable)
            // Directory authorization and TLS/lineage admission precede authentication at Add's target.
            if (target.baseUrl != base) {
                checkCurrent()
                val confirmation = connect(request.bootstrap.copy(serverUrl = target.baseUrl, allowLocalHttp = false))
                val account = (confirmation as? AccountConnectionResult.Connected)?.account
                    ?: throw ConnectionEnrollmentFailure((confirmation as AccountConnectionResult.Failed).error)
                if (account.normalizedBaseUrl != target.baseUrl || account.canonicalUsername != anchor.username ||
                    account.serverIdentity != anchor.serverIdentity)
                    throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
            }
        }
        ConnectionEnrollmentResult.Enrolled(store.commit(anchor, directory, base, verified, nowEpochMilliseconds(), ownership,
            explicitReAddBase = chosen.takeIf { request.explicitAdd }, expectedTransport = transport, busyRouteIds = busy))
    } catch (failure: ConnectionEnrollmentFailure) { ConnectionEnrollmentResult.Failed(failure.error) }
    catch (failure: LibraryRequestFailure) { ConnectionEnrollmentResult.Failed(failure.error) }
    catch (failure: AuthenticatedEndpointFailure) { ConnectionEnrollmentResult.Failed(failure.error) }
    catch (_: CancellationException) { ConnectionEnrollmentResult.Failed(DomainError.Transport.Cancelled) }
    catch (failure: Throwable) { ConnectionEnrollmentResult.Failed(mapAccountConnectionFailure(failure)) }
}
