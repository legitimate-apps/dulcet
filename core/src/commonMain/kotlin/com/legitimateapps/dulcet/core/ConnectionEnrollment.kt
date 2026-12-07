package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import kotlin.time.Clock

internal const val MANUAL_ROUTES_PRINCIPAL = "manual-home-away"
internal const val MANUAL_HOME_ROUTE_ID = "home"
internal const val MANUAL_AWAY_ROUTE_ID = "away"
internal const val MANUAL_DIRECTORY_JSON = "{\"version\":1,\"mode\":\"manual\"}"

public data class ManualConnectionsSaveRequest(
    val anchor: OwnershipAnchor,
    val password: String,
    val allowLocalHttp: Boolean,
    val homeUrl: String?,
    val awayUrl: String?,
) {
    override fun toString(): String = "ManualConnectionsSaveRequest(<redacted>)"
}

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
    private val manualProbeFactory: (OwnershipAnchor, Boolean) -> ConnectionCandidateProbe = { anchor, allowHttp ->
        ManualConnectionCandidateProbe(expectedServerIdentity = anchor.serverIdentity, allowLocalHttp = allowHttp)
    },
) {
    fun snapshot(anchor: OwnershipAnchor): ConnectionSnapshot {
        val row = database.connectionsQueries.selectEnrollment(anchor.accountId).executeAsOneOrNull()
        if (row == null) return ConnectionSnapshot(anchor, emptyList(), null, 0, false)
        if (row.ownership_anchor != canonicalConnectionBase(anchor.normalizedBaseUrl, true) ||
            row.username != anchor.username || row.server_identity != anchor.serverIdentity
        ) throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
        val isManual = isManualEnrollment(row.directory_revision, row.principal_id)
        val routes = database.connectionsQueries.selectRoutes(anchor.accountId).executeAsList()
        return ConnectionSnapshot(anchor, routes.map {
            ConnectionRoute(it.route_id, it.normalized_base_url, it.label, it.role, it.priority.toInt(), it.enabled == 1L, it.tombstoned == 1L)
        }, row.selected_route_id, row.directory_revision, true, checks = routes.mapNotNull {
            if (it.enabled == 1L && it.tombstoned == 0L) it.last_verified_wall?.let { wall ->
                it.route_id to ConnectionCheck(ConnectionCheckResult.Ready, wall, 0)
            } else null
        }.toMap(), isManual = isManual)
    }

    fun restore(
        anchor: OwnershipAnchor,
        allowLocalHttp: Boolean = false,
        initialChecks: Map<String, ConnectionCheck> = emptyMap(),
        quarantinedRouteIds: Set<String> = emptySet(),
    ): ConnectionSnapshot {
        val rows = database.connectionsQueries.selectPublication(anchor.accountId).executeAsList()
        val row = rows.firstOrNull() ?: return ConnectionSnapshot(anchor, emptyList(), null, 0, false)
        if (row.ownership_anchor != canonicalConnectionBase(anchor.normalizedBaseUrl, true) ||
            row.username != anchor.username || row.server_identity != anchor.serverIdentity) {
            ConnectionRouteRegistry.publish(anchor, null, row.generation)
            throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
        }
        val isManual = isManualEnrollment(row.directory_revision, row.principal_id)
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
        }.toMap() + initialChecks
        val result = ConnectionSnapshot(anchor, routes, row.selected_route_id, row.directory_revision, true,
            checks = checks, isManual = isManual)
        val route = routes.singleOrNull { it.id == result.selectedRouteId && it.verifiedAtEnrollment && !it.removed }
        val activeProbe = if (isManual) manualProbeFactory(anchor, allowLocalHttp) else candidateProbe
        val published = ConnectionRouteRegistry.publishConfiguration(anchor, route?.let {
            RouteLease(it.baseUrl, it.id, lineage(anchor.serverIdentity), result.revision, row.generation)
        }, row.generation, rows.filter { it.route_directory_revision == row.directory_revision }.mapNotNull { item ->
            routes.singleOrNull { it.id == item.route_id }?.let {
                RouteCandidate(it, RouteLease(it.baseUrl, it.id, lineage(anchor.serverIdentity), result.revision, row.generation))
            }
        }, probe = activeProbe, allowLocalHttpRoutes = isManual && allowLocalHttp, initialChecks = initialChecks,
            quarantinedRouteIds = quarantinedRouteIds)
        // A newer publication won while this statement was being consumed. Refresh the UI result
        // without giving this older publisher another opportunity to replace its authorization.
        return if (published) result else snapshot(anchor)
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
            database.connectionsQueries.disableRoutes(anchor.accountId)
            directory.routes.forEach { route ->
                val old = previous[route.id]
                // A changed address needs a new successful probe; tombstones are persistent.
                val verified = route.id in verifiedRouteIds
                val removed = old?.removed == true && route.id != explicitTarget?.id
                database.connectionsQueries.putRoute(anchor.accountId, route.id, route.baseUrl, route.label,
                    route.role, route.priority.toLong(), if (verified && !removed) 1L else 0L,
                    if (removed) 1L else 0L, directory.revision, if (verified) verifiedWall else null)
            }
            val selected = explicitTarget?.id ?: before.selectedRouteId?.takeIf { id ->
                directory.routes.any { it.id == id && id in verifiedRouteIds && previous[id]?.removed != true }
            } ?: source.id.takeIf { !before.enrolled }
            database.connectionsQueries.putEnrollment(anchor.accountId, normalizedAnchor, anchor.username,
                anchor.serverIdentity, directory.principalId, directory.revision,
                stored?.bootstrap_base ?: bootstrapBase, selected, (stored?.generation ?: 0) + 1, directory.json)
        }
        return restore(anchor)
    }

    fun commitManual(
        anchor: OwnershipAnchor,
        routes: List<ConnectionRoute>,
        verifiedRouteIds: Set<String>,
        initialChecks: Map<String, ConnectionCheck>,
        selectedRouteId: String?,
        verifiedWall: Long,
        allowLocalHttp: Boolean,
        expectedOwnership: ConnectionOwnershipFence? = null,
        expectedTransport: ConnectionTransportFence? = null,
        quarantinedRouteIds: Set<String> = emptySet(),
    ): ConnectionSnapshot {
        require(routes.isNotEmpty())
        database.transaction {
            expectedOwnership?.checkCurrent(database, anchor)
            expectedTransport?.checkCurrent(database, anchor)
            val stored = database.connectionsQueries.selectEnrollment(anchor.accountId).executeAsOneOrNull()
            if (stored != null && !isManualEnrollment(stored.directory_revision, stored.principal_id)) {
                throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
            }
            val previousWall = database.connectionsQueries.selectRoutes(anchor.accountId).executeAsList()
                .associate { it.route_id to (it.normalized_base_url to it.last_verified_wall) }
            val normalizedAnchor = canonicalConnectionBase(anchor.normalizedBaseUrl, true)
            database.connectionsQueries.deleteRoutes(anchor.accountId)
            routes.forEach { route ->
                val verified = route.id in verifiedRouteIds
                val priorWall = previousWall[route.id]?.takeIf { it.first == route.baseUrl }?.second
                database.connectionsQueries.putRoute(
                    anchor.accountId,
                    route.id,
                    route.baseUrl,
                    route.label,
                    route.role,
                    route.priority.toLong(),
                    if (verified) 1L else 0L,
                    0L,
                    0L,
                    if (verified) verifiedWall else priorWall,
                )
            }
            val bootstrap = routes.firstOrNull { it.id == MANUAL_HOME_ROUTE_ID }?.baseUrl ?: routes.first().baseUrl
            database.connectionsQueries.putEnrollment(
                anchor.accountId,
                normalizedAnchor,
                anchor.username,
                anchor.serverIdentity,
                MANUAL_ROUTES_PRINCIPAL,
                0L,
                bootstrap,
                selectedRouteId,
                (stored?.generation ?: 0) + 1,
                MANUAL_DIRECTORY_JSON,
            )
        }
        return restore(anchor, allowLocalHttp = allowLocalHttp, initialChecks = initialChecks,
            quarantinedRouteIds = quarantinedRouteIds)
    }

    fun remove(anchor: OwnershipAnchor, routeId: String, allowLocalHttp: Boolean = false): ConnectionSnapshot {
        var clearedManual = false
        database.transaction {
            val before = snapshot(anchor)
            if (!before.enrolled) return@transaction
            database.connectionsQueries.removeRoute(anchor.accountId, routeId)
            if (before.isManual) {
                val remaining = before.routes.filter { it.id != routeId && !it.removed }
                if (remaining.isEmpty()) {
                    database.connectionsQueries.deleteRoutes(anchor.accountId)
                    database.connectionsQueries.deleteEnrollment(anchor.accountId)
                    clearedManual = true
                } else {
                    val nextSelected = if (before.selectedRouteId == routeId) {
                        remaining.firstOrNull { it.verifiedAtEnrollment }?.id
                    } else {
                        before.selectedRouteId
                    }
                    database.connectionsQueries.selectRoute(nextSelected, anchor.accountId)
                }
            } else {
                // Phase 1 has no automatic selector, including no bootstrap fallback.
                // Every removal advances transport generation so already prepared work is fenced.
                database.connectionsQueries.selectRoute(before.selectedRouteId.takeUnless { it == routeId }, anchor.accountId)
            }
        }
        if (clearedManual) {
            ConnectionRouteRegistry.forget(anchor.accountId)
            return ConnectionSnapshot(anchor, emptyList(), null, 0, false)
        }
        return restore(anchor, allowLocalHttp = allowLocalHttp)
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

        internal fun isManualEnrollment(revision: Long, principalId: String): Boolean =
            revision == 0L && principalId == MANUAL_ROUTES_PRINCIPAL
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
    fun checkCurrent(database: DulcetDatabase, anchor: OwnershipAnchor) {
        if (capture(database, anchor) != this) throw ConnectionEnrollmentFailure(DomainError.Transport.Cancelled)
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
                if (response.status.value != 200) return@execute DomainError.Transport.Unreachable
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

/**
 * Credential-free runtime probe for user-configured Home & Away addresses.
 * - For Dulcet Server (non-empty [expectedInstance]), verifies `/.well-known/dulcet` lineage.
 * - For OpenSubsonic / Subsonic servers, issues a credential-free, no-redirect `/rest/ping.view`
 *   and requires a valid Subsonic envelope (rejecting proxy HTML pages, redirects, and wrong server types).
 */
internal class ManualConnectionCandidateProbe(
    private val expectedServerIdentity: String = "",
    private val allowLocalHttp: Boolean = false,
    private val transport: AccountClientTransport = AccountClientTransport.Default(),
    private val hostResolver: HostResolver = systemHostResolver(),
) : ConnectionCandidateProbe {
    private val localHttpPolicy = LocalHttpConnectionPolicy(hostResolver)

    override suspend fun verify(baseUrl: String, expectedInstance: String): DomainError? {
        val base = try {
            canonicalConnectionBase(baseUrl, allowHttp = allowLocalHttp)
        } catch (failure: ConnectionEnrollmentFailure) {
            return failure.error
        }
        if (base.startsWith("http://") && !allowLocalHttp) {
            return DomainError.Security.LocalExceptionViolated
        }
        val client = createAccountHttpClient(transport) {
            expectSuccess = false; followRedirects = false
            install(HttpTimeout) { requestTimeoutMillis = 15_000; connectTimeoutMillis = 15_000; socketTimeoutMillis = 15_000 }
        }
        return try {
            if (expectedInstance.isNotBlank()) {
                probeDulcetDiscovery(client, base, expectedInstance)
            } else {
                probeOpenSubsonicPing(client, base)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: LocalHttpPolicyFailure) {
            failure.error
        } catch (_: IllegalArgumentException) {
            DomainError.Protocol.MalformedEnvelope
        } catch (failure: Throwable) {
            mapAccountConnectionFailure(failure)
        } finally {
            client.close()
        }
    }

    private suspend fun probeDulcetDiscovery(
        client: io.ktor.client.HttpClient,
        base: String,
        expectedInstance: String,
    ): DomainError? {
        val target = localHttpPolicy.targetFor("$base/.well-known/dulcet", allowLocalHttp)
        return client.prepareGet(target.url) {
            target.hostHeader?.let { header(HttpHeaders.Host, it) }
        }.execute { response ->
            if (response.status.value != 200) return@execute DomainError.Transport.Unreachable
            val body = readBoundedBody(response) ?: return@execute DomainError.Protocol.TooLarge
            val doc = try {
                Json.parseToJsonElement(body) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return@execute DomainError.Protocol.NotASubsonicServer
            val server = doc["server"] as? JsonObject
            val instance = (server?.get("instanceId") as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (doc["standard"] != JsonPrimitive("dulcet") || instance != expectedInstance) {
                return@execute DomainError.Protocol.ServerIdentityChanged
            }
            null
        }
    }

    private suspend fun probeOpenSubsonicPing(
        client: io.ktor.client.HttpClient,
        base: String,
    ): DomainError? {
        // LocalHttpConnectionPolicy.targetFor strips query strings when pinning to a resolved IP,
        // so pass the path-only endpoint URL and attach query parameters on the Ktor request.
        val target = localHttpPolicy.targetFor("$base/rest/ping.view", allowLocalHttp)
        return client.prepareGet(target.url) {
            target.hostHeader?.let { header(HttpHeaders.Host, it) }
            parameter("f", "json")
            parameter("v", AccountConnectionContract.protocolVersion)
            parameter("c", "Dulcet")
        }.execute { response ->
            if (response.status.value in 300..399) {
                return@execute DomainError.Security.RedirectRejected(RedirectRejectionReason.CrossOrigin)
            }
            if (response.status.value != 200) return@execute DomainError.Transport.Unreachable
            val body = readBoundedBody(response) ?: return@execute DomainError.Protocol.TooLarge
            val parsed = parseSubsonicProbeResponse(body)
                ?: return@execute DomainError.Protocol.NotASubsonicServer
            val expectedType = ServerIdentityPolicy.serverType(expectedServerIdentity)
            if (expectedType.isNotEmpty() && !parsed.serverType.isNullOrBlank() &&
                !parsed.serverType.equals(expectedType, ignoreCase = true)
            ) {
                return@execute DomainError.Protocol.ServerIdentityChanged
            }
            if (parsed.status == "ok" || (parsed.status == "failed" && parsed.errorCode in setOf(10, 40, 41))) {
                null
            } else {
                DomainError.Transport.Unreachable
            }
        }
    }

    private suspend fun readBoundedBody(response: io.ktor.client.statement.HttpResponse): String? {
        val limit = ConnectionDirectoryParser.MAX_BYTES
        if ((response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0) > limit) return null
        val bytes = ByteArray(limit + 1)
        var size = 0
        val channel = response.bodyAsChannel()
        while (size < bytes.size) {
            val count = channel.readAvailable(bytes, size, bytes.size - size)
            if (count < 0) break
            size += count
        }
        if (size > limit) return null
        return bytes.copyOf(size).decodeToString(throwOnInvalidSequence = true)
    }

    internal data class ParsedSubsonicProbe(val status: String, val errorCode: Int?, val serverType: String?)

    internal companion object {
        private val PROBE_JSON = Json { ignoreUnknownKeys = true }
        private val XML_ROOT = Regex("^(?:<\\?xml\\b[^>]*\\?>\\s*)?<subsonic-response\\b([^>]*)>", RegexOption.IGNORE_CASE)
        private val XML_STATUS = Regex("\\bstatus\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
        private val XML_TYPE = Regex("\\btype\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
        private val XML_ERROR_CODE = Regex("<error\\b[^>]*\\bcode\\s*=\\s*[\"'](\\d+)[\"']", RegexOption.IGNORE_CASE)

        fun parseSubsonicProbeResponse(body: String): ParsedSubsonicProbe? {
            val trimmed = body.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            if (trimmed.startsWith("{")) {
                val root = try { PROBE_JSON.parseToJsonElement(trimmed) as? JsonObject } catch (_: Exception) { null }
                    ?: return null
                val payload = root["subsonic-response"] as? JsonObject ?: return null
                val status = (payload["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                val serverType = (payload["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val errorObj = payload["error"] as? JsonObject
                val errorCode = (errorObj?.get("code") as? JsonPrimitive)?.intOrNull
                return ParsedSubsonicProbe(status, errorCode, serverType)
            }
            if (trimmed.startsWith("<")) {
                val rootMatch = XML_ROOT.find(trimmed) ?: return null
                val attrs = rootMatch.groupValues[1]
                val status = XML_STATUS.find(attrs)?.groupValues?.get(1) ?: return null
                val serverType = XML_TYPE.find(attrs)?.groupValues?.get(1)
                val errorCode = XML_ERROR_CODE.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
                return ParsedSubsonicProbe(status, errorCode, serverType)
            }
            return null
        }
    }
}

internal class ConnectionEnrollmentService(
    private val database: DulcetDatabase,
    private val connect: suspend (AccountConnectionRequest) -> AccountConnectionResult = { AccountConnector().connectBootstrap(it) },
    private val probe: ConnectionCandidateProbe = TlsConnectionCandidateProbe(),
    private val fetch: (suspend (AccountConnectionRequest) -> AuthenticatedEndpointResponse)? = null,
    private val nowEpochMilliseconds: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val manualProbeFactory: (OwnershipAnchor, Boolean) -> ConnectionCandidateProbe = { anchor, allowHttp ->
        ManualConnectionCandidateProbe(expectedServerIdentity = anchor.serverIdentity, allowLocalHttp = allowHttp)
    },
    private val hostResolver: HostResolver = systemHostResolver(),
) {
    private val store = ConnectionEnrollmentStore(database, probe, manualProbeFactory)
    fun restore(anchor: OwnershipAnchor, allowLocalHttp: Boolean = false): ConnectionSnapshot =
        store.restore(anchor, allowLocalHttp = allowLocalHttp)
    fun snapshot(anchor: OwnershipAnchor): ConnectionSnapshot = store.snapshot(anchor)
    fun remove(anchor: OwnershipAnchor, routeId: String, allowLocalHttp: Boolean = false): ConnectionSnapshot =
        store.remove(anchor, routeId, allowLocalHttp = allowLocalHttp)

    suspend fun saveManualAddresses(request: ManualConnectionsSaveRequest): ConnectionEnrollmentResult = try {
        val anchor = request.anchor
        initializeFreshConnectionOwnership(database, anchor)
        val ownership = ConnectionOwnershipFence.capture(database, anchor)
        val transport = ConnectionTransportFence.capture(database, anchor)
        fun checkCurrent() {
            ownership.checkCurrent(database, anchor)
            transport.checkCurrent(database, anchor)
        }
        val before = store.snapshot(anchor)
        if (before.enrolled && !before.isManual) {
            throw ConnectionEnrollmentFailure(DomainError.Protocol.ServerIdentityChanged)
        }

        val rawHome = request.homeUrl?.trim()?.takeIf { it.isNotEmpty() }
        val rawAway = request.awayUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (rawHome == null && rawAway == null) {
            throw ConnectionEnrollmentFailure(DomainError.Input.InvalidServerUrl(InvalidServerUrlReason.Empty))
        }

        val homeCandidates = rawHome?.let {
            when (val norm = normalizeServerUrl(it, allowLocalHttp = request.allowLocalHttp)) {
                is NormalizedServerUrl.Invalid -> throw ConnectionEnrollmentFailure(norm.error)
                is NormalizedServerUrl.Valid -> norm.candidates
            }
        }
        // Away address MUST always be HTTPS — never plaintext over a public network.
        val awayCandidates = rawAway?.let {
            when (val norm = normalizeServerUrl(it, allowLocalHttp = false)) {
                is NormalizedServerUrl.Invalid -> throw ConnectionEnrollmentFailure(norm.error)
                is NormalizedServerUrl.Valid -> norm.candidates
            }
        }

        // Validate canonical form and reject duplicates BEFORE sending credentials over the wire.
        // Never downgrade a scheme-less Home input to HTTP when unreachable: keep first() (HTTPS,
        // or the explicit http:// if the user supplied one).
        val canonicalHomeFallback = homeCandidates?.let {
            canonicalConnectionBase(it.first(), allowHttp = request.allowLocalHttp)
        }
        val canonicalAwayFallback = awayCandidates?.let {
            canonicalConnectionBase(it.first(), allowHttp = false)
        }
        if (canonicalHomeFallback != null && canonicalAwayFallback != null &&
            canonicalHomeFallback == canonicalAwayFallback
        ) {
            throw ConnectionEnrollmentFailure(DomainError.Input.InvalidServerUrl(InvalidServerUrlReason.MalformedHost))
        }

        data class ProbeOutcome(
            val routeId: String,
            val label: String,
            val role: String,
            val priority: Int,
            val baseUrl: String,
            val error: DomainError?,
        )

        suspend fun testCandidate(
            routeId: String,
            label: String,
            role: String,
            priority: Int,
            rawInput: String,
            canonicalFallback: String,
            allowHttp: Boolean,
        ): ProbeOutcome {
            checkCurrent()
            val result = connect(AccountConnectionRequest(rawInput, anchor.username, request.password, allowHttp))
            checkCurrent()
            return when (result) {
                is AccountConnectionResult.Connected -> {
                    val connected = result.account
                    val confirmedUser = connected.canonicalUsername ?: anchor.username
                    if (confirmedUser != anchor.username ||
                        ServerIdentityPolicy.isReplacement(anchor.serverIdentity, connected.serverIdentity)
                    ) {
                        ProbeOutcome(routeId, label, role, priority, canonicalFallback, DomainError.Protocol.ServerIdentityChanged)
                    } else {
                        val canonical = canonicalConnectionBase(connected.normalizedBaseUrl, allowHttp = allowHttp)
                        ProbeOutcome(routeId, label, role, priority, canonical, null)
                    }
                }
                is AccountConnectionResult.Failed -> {
                    // When saving Home + Away while away on WAN/cellular, an explicit local HTTP Home
                    // hostname (e.g. http://nas.local:4533) cannot resolve via LAN DNS, which
                    // LocalHttpConnectionPolicy maps to LocalExceptionViolated. If DNS returned no
                    // addresses (never a public IP) and the host is a local-only name or the saved
                    // anchor, treat it as Unreachable so the pair can still be saved via Away.
                    val effectiveError = if (result.error == DomainError.Security.LocalExceptionViolated &&
                        routeId == MANUAL_HOME_ROUTE_ID &&
                        allowHttp &&
                        canonicalFallback.startsWith("http://") &&
                        isUnresolvableLocalHomeWhileAway(canonicalFallback, anchor.normalizedBaseUrl)
                    ) {
                        DomainError.Transport.Unreachable
                    } else {
                        result.error
                    }
                    ProbeOutcome(routeId, label, role, priority, canonicalFallback, effectiveError)
                }
            }
        }

        val outcomes = mutableListOf<ProbeOutcome>()
        if (rawHome != null && canonicalHomeFallback != null) {
            outcomes += testCandidate(MANUAL_HOME_ROUTE_ID, "Home", "private", 10, rawHome, canonicalHomeFallback, request.allowLocalHttp)
        }
        if (rawAway != null && canonicalAwayFallback != null) {
            outcomes += testCandidate(MANUAL_AWAY_ROUTE_ID, "Away", "public", 20, rawAway, canonicalAwayFallback, false)
        }

        // Re-check duplicates in case scheme-less Home resolved to the same canonical base as Away.
        if (outcomes.size == 2 && outcomes[0].baseUrl == outcomes[1].baseUrl) {
            throw ConnectionEnrollmentFailure(DomainError.Input.InvalidServerUrl(InvalidServerUrlReason.MalformedHost))
        }

        // Refuse immediately if any address returned a hard security, auth, protocol, or identity error.
        val hardFailure = outcomes.firstOrNull { it.error != null && !it.error.isSoftTransportError() }
        if (hardFailure != null) {
            throw ConnectionEnrollmentFailure(requireNotNull(hardFailure.error))
        }

        // Require at least one address to authenticate right now so an offline/broken config is never saved blindly.
        val verifiedOutcomes = outcomes.filter { it.error == null }
        if (verifiedOutcomes.isEmpty()) {
            throw ConnectionEnrollmentFailure(outcomes.firstNotNullOf { it.error })
        }

        val now = nowEpochMilliseconds()
        val routes = outcomes.map { outcome ->
            ConnectionRoute(
                id = outcome.routeId,
                baseUrl = outcome.baseUrl,
                label = outcome.label,
                role = outcome.role,
                priority = outcome.priority,
                verifiedAtEnrollment = outcome.error == null,
                removed = false,
            )
        }
        val verifiedIds = verifiedOutcomes.mapTo(mutableSetOf()) { it.routeId }
        val initialChecks = outcomes.associate { outcome ->
            outcome.routeId to ConnectionCheck(
                result = if (outcome.error == null) ConnectionCheckResult.Ready else ConnectionCheckResult.Unavailable,
                checkedAtEpochMilliseconds = now,
                attemptGeneration = 0,
                errorKind = outcome.error?.connectionFailureKind(),
            )
        }
        val selectedId = verifiedOutcomes.minByOrNull { it.priority }?.routeId
        val snapshot = store.commitManual(
            anchor = anchor,
            routes = routes,
            verifiedRouteIds = verifiedIds,
            initialChecks = initialChecks,
            selectedRouteId = selectedId,
            verifiedWall = now,
            allowLocalHttp = request.allowLocalHttp,
            expectedOwnership = ownership,
            expectedTransport = transport,
        )
        ConnectionEnrollmentResult.Enrolled(snapshot)
    } catch (failure: ConnectionEnrollmentFailure) { ConnectionEnrollmentResult.Failed(failure.error) }
    catch (failure: LibraryRequestFailure) { ConnectionEnrollmentResult.Failed(failure.error) }
    catch (failure: AuthenticatedEndpointFailure) { ConnectionEnrollmentResult.Failed(failure.error) }
    catch (_: CancellationException) { ConnectionEnrollmentResult.Failed(DomainError.Transport.Cancelled) }
    catch (failure: Throwable) { ConnectionEnrollmentResult.Failed(mapAccountConnectionFailure(failure)) }

    suspend fun testManualConnections(
        anchor: OwnershipAnchor,
        password: String,
        allowLocalHttp: Boolean,
    ): ConnectionEnrollmentResult = try {
        val ownership = ConnectionOwnershipFence.capture(database, anchor)
        val transport = ConnectionTransportFence.capture(database, anchor)
        fun checkCurrent() {
            ownership.checkCurrent(database, anchor)
            transport.checkCurrent(database, anchor)
        }
        val before = store.snapshot(anchor)
        if (!before.enrolled || !before.isManual) {
            throw ConnectionEnrollmentFailure(DomainError.Transport.Unreachable)
        }
        val activeRoutes = before.routes.filter { !it.removed }
        if (activeRoutes.isEmpty()) {
            throw ConnectionEnrollmentFailure(DomainError.Transport.Unreachable)
        }
        val now = nowEpochMilliseconds()
        val verifiedIds = mutableSetOf<String>()
        val checks = mutableMapOf<String, ConnectionCheck>()
        for (route in activeRoutes) {
            checkCurrent()
            val routeAllowsHttp = allowLocalHttp && route.id == MANUAL_HOME_ROUTE_ID && route.baseUrl.startsWith("http://")
            val result = connect(AccountConnectionRequest(route.baseUrl, anchor.username, password, routeAllowsHttp))
            checkCurrent()
            val error: DomainError? = when (result) {
                is AccountConnectionResult.Connected -> {
                    val connected = result.account
                    val confirmedUser = connected.canonicalUsername ?: anchor.username
                    if (confirmedUser != anchor.username ||
                        ServerIdentityPolicy.isReplacement(anchor.serverIdentity, connected.serverIdentity)
                    ) {
                        DomainError.Protocol.ServerIdentityChanged
                    } else {
                        null
                    }
                }
                is AccountConnectionResult.Failed -> result.error
            }
            if (error == null) {
                verifiedIds += route.id
                checks[route.id] = ConnectionCheck(ConnectionCheckResult.Ready, now, 0, null)
            } else {
                val checkResult = if (error == DomainError.Protocol.ServerIdentityChanged) {
                    ConnectionCheckResult.DifferentServer
                } else {
                    ConnectionCheckResult.Unavailable
                }
                checks[route.id] = ConnectionCheck(checkResult, now, 0, error.connectionFailureKind())
            }
        }
        val selectedId = activeRoutes.filter { it.id in verifiedIds }.minByOrNull { it.priority }?.id
        val quarantinedIds = checks.filterValues { it.result == ConnectionCheckResult.DifferentServer }.keys
        val snapshot = store.commitManual(
            anchor = anchor,
            routes = activeRoutes,
            verifiedRouteIds = verifiedIds,
            initialChecks = checks,
            selectedRouteId = selectedId,
            verifiedWall = now,
            allowLocalHttp = allowLocalHttp,
            expectedOwnership = ownership,
            expectedTransport = transport,
            quarantinedRouteIds = quarantinedIds,
        )
        ConnectionEnrollmentResult.Enrolled(snapshot)
    } catch (failure: ConnectionEnrollmentFailure) { ConnectionEnrollmentResult.Failed(failure.error) }
    catch (failure: LibraryRequestFailure) { ConnectionEnrollmentResult.Failed(failure.error) }
    catch (failure: AuthenticatedEndpointFailure) { ConnectionEnrollmentResult.Failed(failure.error) }
    catch (_: CancellationException) { ConnectionEnrollmentResult.Failed(DomainError.Transport.Cancelled) }
    catch (failure: Throwable) { ConnectionEnrollmentResult.Failed(mapAccountConnectionFailure(failure)) }

    private suspend fun isUnresolvableLocalHomeWhileAway(canonicalHome: String, anchorUrl: String): Boolean {
        val parsed = try { Url(canonicalHome) } catch (_: Exception) { return false }
        val host = parsed.host.lowercase()
        val isLocalName = host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa") ||
            '.' !in host || host.isPermittedLocalHttpAddress() ||
            canonicalHome == (try { canonicalConnectionBase(anchorUrl, allowHttp = true) } catch (_: Exception) { "" })
        if (!isLocalName) return false
        if (host.isPermittedLocalHttpAddress()) return true
        val resolved = try { hostResolver.resolve(host) } catch (_: Exception) { emptyList() }
        // Only treat as Unreachable when DNS genuinely failed to resolve; a resolved public IP stays rejected.
        return resolved.isEmpty()
    }

    private fun DomainError.isSoftTransportError(): Boolean =
        this == DomainError.Transport.Unreachable || this == DomainError.Transport.Timeout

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
            checkCurrent()
            val response = fetch?.invoke(request.bootstrap.copy(serverUrl = base, allowLocalHttp = false)) ?: run {
                val client = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(base, request.bootstrap.username,
                    request.bootstrap.password, false), "account.connections", useEnrolledRoute = false)
                try {
                    client.requestRepeated("getDulcetConnections", emptyList(), formPost = true,
                        options = AuthenticatedEndpointRequestOptions(maxBodyBytes = ConnectionDirectoryParser.MAX_BYTES, rejectRedirects = true))
                } finally { client.close() }
            }
            checkCurrent()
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
        val removedRouteIds = before.routes.filter { it.removed }.mapTo(mutableSetOf()) { it.id }
        // Removal forbids every dial, including the credential-free admission probe. Only
        // the person's explicit Add of that chosen address may probe its tombstoned route.
        directory.routes.filter { it.id != source.id &&
            (it.id !in removedRouteIds || (request.explicitAdd && it.baseUrl == chosen))
        }.forEach { route ->
            if (probe.verify(route.baseUrl, expectedInstance) == null) verified += route.id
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
            explicitReAddBase = chosen.takeIf { request.explicitAdd }, expectedTransport = transport))
    } catch (failure: ConnectionEnrollmentFailure) { ConnectionEnrollmentResult.Failed(failure.error) }
    catch (failure: LibraryRequestFailure) { ConnectionEnrollmentResult.Failed(failure.error) }
    catch (failure: AuthenticatedEndpointFailure) { ConnectionEnrollmentResult.Failed(failure.error) }
    catch (_: CancellationException) { ConnectionEnrollmentResult.Failed(DomainError.Transport.Cancelled) }
    catch (failure: Throwable) { ConnectionEnrollmentResult.Failed(mapAccountConnectionFailure(failure)) }
}
