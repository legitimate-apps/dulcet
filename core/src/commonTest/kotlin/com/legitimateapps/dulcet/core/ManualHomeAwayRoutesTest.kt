package com.legitimateapps.dulcet.core

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManualHomeAwayRoutesTest {
    private val homeUrl = "https://home.example.test/music"
    private val awayUrl = "https://away.example.test/music"
    private val localHomeUrl = "http://127.0.0.1:4533"
    private val navidromeIdentity = ServerIdentityPolicy.identity("navidrome")
    private val anchor = OwnershipAnchor("manual-navidrome-1", homeUrl, "listener", navidromeIdentity)

    private fun connected(
        baseUrl: String,
        username: String = "listener",
        serverType: String = "navidrome",
        instanceId: String = "",
        allowLocalHttp: Boolean = false,
    ): AccountConnectionResult = AccountConnectionResult.Connected(
        ConnectedAccount(
            normalizedBaseUrl = baseUrl,
            allowsLocalHttp = allowLocalHttp,
            protocolVersion = "1.16.1",
            openSubsonic = true,
            serverType = serverType,
            serverVersion = "0.63.2",
            capabilities = CapabilitySet(emptyMap(), UserPermissions(true, true, false, false, false), false),
            requests = emptyList(),
            canonicalUsername = username,
            serverIdentity = ServerIdentityPolicy.identity(serverType, instanceId),
        ),
    )

    private fun withDatabase(
        account: OwnershipAnchor = anchor,
        block: suspend (DulcetDatabaseStore) -> Unit,
    ) = runTest {
        val store = DulcetDatabaseStore.open(createTestDriver())
        try {
            ServerIdentityStore(store.database).accept(account.accountId, account.serverIdentity)
            assertTrue(initializeFreshConnectionOwnership(store.database, account))
            block(store)
        } finally {
            ConnectionRouteRegistry.forget(account.accountId)
            store.close()
        }
    }

    @Test
    fun manualHomeAndAwaySwitchAutomaticallyWhenHomeFailsAndReturnOnTopologyChange() = withDatabase { store ->
        var homeReachable = true
        var awayReachable = true
        val service = ConnectionEnrollmentService(
            database = store.database,
            connect = { req ->
                when (req.serverUrl) {
                    homeUrl -> if (homeReachable) connected(homeUrl) else AccountConnectionResult.Failed(DomainError.Transport.Unreachable)
                    awayUrl -> if (awayReachable) connected(awayUrl) else AccountConnectionResult.Failed(DomainError.Transport.Unreachable)
                    else -> AccountConnectionResult.Failed(DomainError.Transport.Unreachable)
                }
            },
            manualProbeFactory = { _, _ ->
                ConnectionCandidateProbe { base, _ ->
                    when (base) {
                        homeUrl -> if (homeReachable) null else DomainError.Transport.Unreachable
                        awayUrl -> if (awayReachable) null else DomainError.Transport.Unreachable
                        else -> DomainError.Transport.Unreachable
                    }
                }
            },
            nowEpochMilliseconds = { 1_700_000_000_000L },
        )

        val saved = service.saveManualAddresses(
            ManualConnectionsSaveRequest(anchor, "secret", allowLocalHttp = false, homeUrl = homeUrl, awayUrl = awayUrl),
        )
        assertTrue(saved is ConnectionEnrollmentResult.Enrolled)
        assertTrue(saved.snapshot.isManual)
        assertEquals("home", saved.snapshot.selectedRouteId)
        assertEquals(2, saved.snapshot.routes.size)

        // Acquire initial lease: Home wins (priority 10 < 20).
        val firstLease = assertNotNull(ConnectionRouteRegistry.acquireSelection(homeUrl, "listener").lease)
        assertEquals("home", firstLease.routeId)
        assertEquals(homeUrl, firstLease.baseUrl)

        // Leave home: Home becomes unreachable; active route fails over to Away automatically.
        homeReachable = false
        ConnectionRouteRegistry.transportFailed(homeUrl, "listener", firstLease)
        val awayLease = assertNotNull(ConnectionRouteRegistry.acquireSelection(homeUrl, "listener").lease)
        assertEquals("away", awayLease.routeId)
        assertEquals(awayUrl, awayLease.baseUrl)
        assertEquals(homeUrl, anchor.normalizedBaseUrl, "Ownership anchor must never change on route switch")

        // Return home: Wi-Fi topology change clears cooldowns and selects Home again.
        homeReachable = true
        ConnectionNetworkEvents.topologyChanged()
        val returnedLease = assertNotNull(ConnectionRouteRegistry.acquireSelection(homeUrl, "listener").lease)
        assertEquals("home", returnedLease.routeId)
        assertEquals(homeUrl, returnedLease.baseUrl)
    }

    @Test
    fun awayCanBeSavedWhileHomeIsUnreachableAndHomeActivatesWhenBackAtHome() = withDatabase { store ->
        var homeReachable = false
        val service = ConnectionEnrollmentService(
            database = store.database,
            connect = { req ->
                when (req.serverUrl) {
                    homeUrl -> if (homeReachable) connected(homeUrl) else AccountConnectionResult.Failed(DomainError.Transport.Timeout)
                    awayUrl -> connected(awayUrl)
                    else -> AccountConnectionResult.Failed(DomainError.Transport.Unreachable)
                }
            },
            manualProbeFactory = { _, _ ->
                ConnectionCandidateProbe { base, _ ->
                    when (base) {
                        homeUrl -> if (homeReachable) null else DomainError.Transport.Timeout
                        awayUrl -> null
                        else -> DomainError.Transport.Unreachable
                    }
                }
            },
            nowEpochMilliseconds = { 1_700_000_000_000L },
        )

        val saved = service.saveManualAddresses(
            ManualConnectionsSaveRequest(anchor, "secret", allowLocalHttp = false, homeUrl = homeUrl, awayUrl = awayUrl),
        )
        assertTrue(saved is ConnectionEnrollmentResult.Enrolled)
        val displayed = ConnectionRouteRegistry.displayed(saved.snapshot)
        assertEquals("away", displayed.selectedRouteId)
        assertEquals(ConnectionCheckResult.Unavailable, displayed.checks["home"]?.result)
        assertEquals("timeout", displayed.checks["home"]?.errorKind)
        assertEquals(ConnectionCheckResult.Ready, displayed.checks["away"]?.result)

        // Arrive home: topology change lets Home win automatically.
        homeReachable = true
        ConnectionNetworkEvents.topologyChanged()
        val selected = assertNotNull(ConnectionRouteRegistry.acquireSelection(homeUrl, "listener").lease)
        assertEquals("home", selected.routeId)
    }

    @Test
    fun manualSaveRefusesPlaintextAwayDifferentServerProxyHtmlAndBadCredentials() = withDatabase { store ->
        fun serviceWith(awayResult: AccountConnectionResult) = ConnectionEnrollmentService(
            database = store.database,
            connect = { req -> if (req.serverUrl == homeUrl) connected(homeUrl) else awayResult },
            nowEpochMilliseconds = { 1_700_000_000_000L },
        )

        // Plaintext HTTP Away is ALWAYS forbidden, even if allowLocalHttp is true.
        val httpAway = serviceWith(connected("http://away.example.test")).saveManualAddresses(
            ManualConnectionsSaveRequest(anchor, "secret", allowLocalHttp = true, homeUrl = homeUrl, awayUrl = "http://away.example.test"),
        )
        assertEquals(DomainError.Security.LocalExceptionViolated, (httpAway as ConnectionEnrollmentResult.Failed).error)

        // Different server type refused.
        val foreign = serviceWith(connected(awayUrl, serverType = "gonic")).saveManualAddresses(
            ManualConnectionsSaveRequest(anchor, "secret", allowLocalHttp = false, homeUrl = homeUrl, awayUrl = awayUrl),
        )
        assertEquals(DomainError.Protocol.ServerIdentityChanged, (foreign as ConnectionEnrollmentResult.Failed).error)

        // Reverse-proxy HTML login page refused.
        val proxyHtml = serviceWith(AccountConnectionResult.Failed(DomainError.Protocol.NotASubsonicServer)).saveManualAddresses(
            ManualConnectionsSaveRequest(anchor, "secret", allowLocalHttp = false, homeUrl = homeUrl, awayUrl = awayUrl),
        )
        assertEquals(DomainError.Protocol.NotASubsonicServer, (proxyHtml as ConnectionEnrollmentResult.Failed).error)

        // Untrusted TLS certificate refused.
        val badTls = serviceWith(AccountConnectionResult.Failed(DomainError.Security.TlsUntrusted(TlsTrustFailure.Hostname))).saveManualAddresses(
            ManualConnectionsSaveRequest(anchor, "secret", allowLocalHttp = false, homeUrl = homeUrl, awayUrl = awayUrl),
        )
        assertTrue((badTls as ConnectionEnrollmentResult.Failed).error is DomainError.Security.TlsUntrusted)

        // Refused credentials rejected.
        val badAuth = serviceWith(AccountConnectionResult.Failed(DomainError.Auth.InvalidCredentials)).saveManualAddresses(
            ManualConnectionsSaveRequest(anchor, "secret", allowLocalHttp = false, homeUrl = homeUrl, awayUrl = awayUrl),
        )
        assertEquals(DomainError.Auth.InvalidCredentials, (badAuth as ConnectionEnrollmentResult.Failed).error)

        // Duplicate Home & Away rejected.
        val duplicate = serviceWith(connected(homeUrl)).saveManualAddresses(
            ManualConnectionsSaveRequest(anchor, "secret", allowLocalHttp = false, homeUrl = homeUrl, awayUrl = homeUrl),
        )
        assertTrue((duplicate as ConnectionEnrollmentResult.Failed).error is DomainError.Input.InvalidServerUrl)

        assertFalse(ConnectionRouteRegistry.isEnrolled(homeUrl, "listener"), "Refused saves must not publish routes")
    }

    @Test
    fun canaryCredentialsNeverAppearInRequestDescriptionsChecksOrSnapshots() = withDatabase { store ->
        val canaryPassword = "CANARY_SECRET_99182"
        val request = ManualConnectionsSaveRequest(
            anchor = anchor,
            password = canaryPassword,
            allowLocalHttp = false,
            homeUrl = homeUrl,
            awayUrl = awayUrl,
        )
        assertFalse(canaryPassword in request.toString())
        assertFalse(homeUrl in request.toString())
        assertFalse(awayUrl in request.toString())

        val service = ConnectionEnrollmentService(
            database = store.database,
            connect = { req ->
                if (req.serverUrl == homeUrl) connected(homeUrl)
                else AccountConnectionResult.Failed(DomainError.Transport.Unreachable)
            },
            nowEpochMilliseconds = { 1_700_000_000_000L },
        )
        val saved = service.saveManualAddresses(request) as ConnectionEnrollmentResult.Enrolled
        val serialized = listOf(
            saved.snapshot.toString(),
            saved.snapshot.anchor.toString(),
            saved.snapshot.routes.joinToString { it.toString() },
            saved.snapshot.checks.toString(),
        ).joinToString("\n")
        assertFalse(canaryPassword in serialized, "Canary password must never appear in any snapshot or diagnostic")
    }

    @Test
    fun localHttpHomeWorksOnlyWhenAccountOptedInAndTestConnectionsRefreshesSelection() {
        val localAnchor = OwnershipAnchor("manual-local-1", localHomeUrl, "listener", navidromeIdentity)
        withDatabase(localAnchor) { store ->
            var homeAnswers = false
            val service = ConnectionEnrollmentService(
                database = store.database,
                connect = { req ->
                    when (req.serverUrl) {
                        localHomeUrl -> if (homeAnswers) connected(localHomeUrl, allowLocalHttp = true)
                        else AccountConnectionResult.Failed(DomainError.Transport.Unreachable)
                        awayUrl -> connected(awayUrl)
                        else -> AccountConnectionResult.Failed(DomainError.Transport.Unreachable)
                    }
                },
                manualProbeFactory = { _, _ ->
                    ConnectionCandidateProbe { base, _ ->
                        when (base) {
                            localHomeUrl -> if (homeAnswers) null else DomainError.Transport.Unreachable
                            awayUrl -> null
                            else -> DomainError.Transport.Unreachable
                        }
                    }
                },
                nowEpochMilliseconds = { 1_700_000_000_000L },
            )

            // Without allowLocalHttp, local HTTP Home is rejected.
            val denied = service.saveManualAddresses(
                ManualConnectionsSaveRequest(localAnchor, "secret", allowLocalHttp = false, homeUrl = localHomeUrl, awayUrl = awayUrl),
            )
            assertEquals(DomainError.Security.LocalExceptionViolated, (denied as ConnectionEnrollmentResult.Failed).error)

            // With allowLocalHttp, local HTTP Home + HTTPS Away saves and starts on Away while Home is unreachable.
            val saved = service.saveManualAddresses(
                ManualConnectionsSaveRequest(localAnchor, "secret", allowLocalHttp = true, homeUrl = localHomeUrl, awayUrl = awayUrl),
            ) as ConnectionEnrollmentResult.Enrolled
            assertEquals("away", ConnectionRouteRegistry.displayed(saved.snapshot).selectedRouteId)

            // Home returns and user taps Test Connections -> switches to Home.
            homeAnswers = true
            val tested = service.testManualConnections(localAnchor, "secret", allowLocalHttp = true) as ConnectionEnrollmentResult.Enrolled
            assertEquals("home", ConnectionRouteRegistry.displayed(tested.snapshot).selectedRouteId)
            assertEquals(ConnectionCheckResult.Ready, ConnectionRouteRegistry.displayed(tested.snapshot).checks["home"]?.result)
            assertEquals(ConnectionCheckResult.Ready, ConnectionRouteRegistry.displayed(tested.snapshot).checks["away"]?.result)
        }
    }

    @Test
    fun openSubsonicProbeParserAcceptsJsonAndXmlEnvelopesAndRejectsHtmlProxyPages() {
        val jsonPing = """{"subsonic-response":{"status":"failed","version":"1.16.1","type":"navidrome","openSubsonic":true,"error":{"code":10,"message":"Required param (u) is missing"}}}"""
        val parsedJson = assertNotNull(ManualConnectionCandidateProbe.parseSubsonicProbeResponse(jsonPing))
        assertEquals("failed", parsedJson.status)
        assertEquals(10, parsedJson.errorCode)
        assertEquals("navidrome", parsedJson.serverType)

        val xmlPing = """<?xml version="1.0" encoding="UTF-8"?><subsonic-response xmlns="http://subsonic.org/restapi" status="failed" version="1.16.1" type="navidrome"><error code="10" message="Required param (u) is missing"/></subsonic-response>"""
        val parsedXml = assertNotNull(ManualConnectionCandidateProbe.parseSubsonicProbeResponse(xmlPing))
        assertEquals("failed", parsedXml.status)
        assertEquals(10, parsedXml.errorCode)
        assertEquals("navidrome", parsedXml.serverType)

        val htmlProxy = """<!DOCTYPE html><html><body><h1>Sign in to Cloudflare Access</h1></body></html>"""
        assertNull(ManualConnectionCandidateProbe.parseSubsonicProbeResponse(htmlProxy))

        val htmlSmugglingTag = """<!DOCTYPE html><html><body><subsonic-response status="ok"/></body></html>"""
        assertNull(ManualConnectionCandidateProbe.parseSubsonicProbeResponse(htmlSmugglingTag))
    }

    @Test
    fun schemelessHomeNeverSilentlyDowngradesToHttpWhenUnreachableWhileAway() = withDatabase { store ->
        val service = ConnectionEnrollmentService(
            database = store.database,
            connect = { req ->
                if (req.serverUrl == awayUrl) connected(awayUrl)
                else AccountConnectionResult.Failed(DomainError.Transport.Unreachable)
            },
            nowEpochMilliseconds = { 1_700_000_000_000L },
        )
        val saved = service.saveManualAddresses(
            ManualConnectionsSaveRequest(
                anchor = anchor,
                password = "secret",
                allowLocalHttp = true,
                homeUrl = "home.example.test/music",
                awayUrl = awayUrl,
            ),
        ) as ConnectionEnrollmentResult.Enrolled
        val homeRoute = assertNotNull(saved.snapshot.routes.singleOrNull { it.id == MANUAL_HOME_ROUTE_ID })
        assertTrue(homeRoute.baseUrl.startsWith("https://"), "Scheme-less Home must never silently downgrade to http://")
    }

    @Test
    fun explicitLocalHttpHostnameWhileAwaySavesWhenDnsEmptyAndRejectsPublicIp() {
        val localAnchor = OwnershipAnchor("manual-local-host", "http://nas.local:4533", "listener", navidromeIdentity)
        withDatabase(localAnchor) { store ->
            var resolvedAddresses: List<String> = emptyList()
            val service = ConnectionEnrollmentService(
                database = store.database,
                connect = { req ->
                    if (req.serverUrl == awayUrl) connected(awayUrl)
                    else AccountConnectionResult.Failed(DomainError.Security.LocalExceptionViolated)
                },
                hostResolver = HostResolver { resolvedAddresses },
                nowEpochMilliseconds = { 1_700_000_000_000L },
            )
            // Away from home: nas.local fails DNS (empty) -> saved as Unavailable while Away succeeds.
            val saved = service.saveManualAddresses(
                ManualConnectionsSaveRequest(localAnchor, "secret", allowLocalHttp = true, homeUrl = "http://nas.local:4533", awayUrl = awayUrl),
            ) as ConnectionEnrollmentResult.Enrolled
            assertEquals("away", ConnectionRouteRegistry.displayed(saved.snapshot).selectedRouteId)
            assertEquals("http://nas.local:4533", saved.snapshot.routes.single { it.id == "home" }.baseUrl)

            // If DNS resolves to a public IP, LocalExceptionViolated stays a hard refusal.
            resolvedAddresses = listOf("203.0.113.10")
            val refused = service.saveManualAddresses(
                ManualConnectionsSaveRequest(localAnchor, "secret", allowLocalHttp = true, homeUrl = "http://nas.local:4533", awayUrl = awayUrl),
            )
            assertEquals(DomainError.Security.LocalExceptionViolated, (refused as ConnectionEnrollmentResult.Failed).error)
        }
    }

    @Test
    fun testManualConnectionsQuarantinesRouteWhenAuthenticatedUserMismatches() = withDatabase { store ->
        var homeUser = "listener"
        val service = ConnectionEnrollmentService(
            database = store.database,
            connect = { req ->
                when (req.serverUrl) {
                    homeUrl -> connected(homeUrl, username = homeUser)
                    awayUrl -> connected(awayUrl, username = "listener")
                    else -> AccountConnectionResult.Failed(DomainError.Transport.Unreachable)
                }
            },
            manualProbeFactory = { _, _ -> ConnectionCandidateProbe { _, _ -> null } },
            nowEpochMilliseconds = { 1_700_000_000_000L },
        )
        service.saveManualAddresses(
            ManualConnectionsSaveRequest(anchor, "secret", allowLocalHttp = false, homeUrl = homeUrl, awayUrl = awayUrl),
        )
        homeUser = "different-user"
        val tested = service.testManualConnections(anchor, "secret", allowLocalHttp = false) as ConnectionEnrollmentResult.Enrolled
        assertEquals(ConnectionCheckResult.DifferentServer, ConnectionRouteRegistry.displayed(tested.snapshot).checks["home"]?.result)
        assertEquals("away", ConnectionRouteRegistry.displayed(tested.snapshot).selectedRouteId)

        // Even after topology change, the quarantined Home route must NOT be re-admitted by the credential-free probe.
        ConnectionNetworkEvents.topologyChanged()
        val lease = assertNotNull(ConnectionRouteRegistry.acquireSelection(homeUrl, "listener").lease)
        assertEquals("away", lease.routeId)
    }
}
