package com.legitimateapps.dulcet.core

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.*
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidHttpPlaybackResourceTest {
    @Test fun redirectOriginIsJudgedByTheAccountsNameNotThePinnedAddress() {
        // A local name resolved and pinned to its address: the connection URL carries the IP and
        // the Host header carries the name. Judged by the IP, a redirect back to the account's own
        // name looks cross-origin and one to another name on that IP looks same-origin.
        val pinned = "http://192.168.1.20:4533/rest/stream.view?id=song&u=U&t=T&s=S"
        val logical = playbackLogicalUrl(pinned, "music.local:4533")
        assertEquals("http://music.local:4533/rest/stream.view?id=song&u=U&t=T&s=S", logical)
        assertEquals(pinned, playbackLogicalUrl(pinned, null))
        val home = "http://music.local:4533/rest/stream.view?id=song"
        val elsewhere = "http://192.168.1.20:4533/rest/stream.view?id=song"
        assertEquals(RedirectPolicyDecision.PreserveCredentials, AccountConnectionContract.redirectDecision(logical, home, 0))
        assertIs<RedirectPolicyDecision.Reject>(AccountConnectionContract.redirectDecision(logical, elsewhere, 0))
        // The control: the pinned URL itself gets both answers wrong, which is the defect.
        assertIs<RedirectPolicyDecision.Reject>(AccountConnectionContract.redirectDecision(pinned, home, 0))
        assertEquals(RedirectPolicyDecision.PreserveCredentials, AccountConnectionContract.redirectDecision(pinned, elsewhere, 0))
    }

    @Test fun productionPlaybackDoesNotSendFixtureOriginAndExplicitFixtureInjectionDoes() {
        WireServer { WireReply.audio() }.use { server ->
            consume(server.url)
            consume(server.url, fixtureRequestOrigin = "engine-f17")
            assertEquals(2, server.requests.size)
            assertNull(server.requests[0].fixtureOrigin, "Ordinary production request must carry no fixture correlator")
            assertEquals("engine-f17", server.requests[1].fixtureOrigin, "Explicit fixture injection must reach the actual socket")
            server.requests.forEach { assertSignedInventory(it.query) }
        }
    }

    @Test fun sameOriginRedirectPreservesTheSignedQueryOnTheReceivingSocket() {
        WireServer { request ->
            if (request.path == "/rest/stream.view") WireReply.redirect("/audio?${request.rawQuery}")
            else WireReply.audio()
        }.use { server ->
            consume(server.url)
            assertEquals(listOf("/rest/stream.view", "/audio"), server.requests.map { it.path })
            val initial = server.requests[0]
            assertSignedInventory(initial.query)
            assertEquals(initial.rawQuery, server.requests[1].rawQuery)
            assertEquals("127.0.0.1:${server.port}", initial.host)
        }
    }

    @Test fun crossOriginRedirectStripsAllCredentialCanariesOnTheReceivingSocket() {
        WireServer { WireReply.audio() }.use { target ->
            WireServer { request -> WireReply.redirect(
                "${target.url}/audio?${request.rawQuery}&p=$PASSWORD&U=UPPER_USER_CANARY&%74=ENCODED_TOKEN_CANARY&keep=opaque-canary")
            }.use { source ->
                consume(source.url)
                assertEquals(1, source.requests.size)
                assertSignedInventory(source.requests.single().query)
                assertEquals(1, target.requests.size, "Must actually reach the second origin")
                val received = target.requests.single()
                assertEquals(setOf("v", "c", "f", "id", "keep"), received.query.keys)
                assertEquals(listOf("opaque-canary"), received.query["keep"])
                for (canary in canaries + listOf("UPPER_USER_CANARY", "ENCODED_TOKEN_CANARY"))
                    assertFalse(received.rawQuery.contains(canary), "Credential canary reached the second origin")
            }
        }
    }

    @Test fun aDevicesOwnKeyStaysWithItsServerAndOutOfEveryAddress() {
        val key = "dulcet_dk_0a1b2c3d-0000-4000-8000-000000000000." + "k".repeat(43)
        WireServer { WireReply.audio() }.use { elsewhere ->
            WireServer { request -> when (request.path) {
                "/.well-known/dulcet" -> WireReply.named("home")
                "/rest/stream.view" -> WireReply.redirect("/moved?${request.rawQuery}")
                else -> WireReply.redirect("${elsewhere.url}/audio?${request.rawQuery}") } }.use { home ->
                consume(home.url, password = "$key@home")
                assertEquals(listOf("/.well-known/dulcet" to null, "/rest/stream.view" to "Bearer $key", "/moved" to "Bearer $key"),
                    home.requests.map { it.path to it.authorization })
            }
            assertNull(elsewhere.requests.single().authorization)
            assertEquals(setOf("v", "c", "f", "id"), elsewhere.requests.single().query.keys)
        }
    }

    @ConscryptMode(ConscryptMode.Mode.OFF)
    @Test fun httpsSameOriginRedirectPreservesExactlyOneSignedQuery() = withTls { tls ->
        WireServer(tls) { request ->
            if (request.path == "/rest/stream.view") WireReply.redirect("/audio?${request.rawQuery}")
            else WireReply.audio()
        }.use { server ->
            consume(server.url)
            assertEquals(listOf("/rest/stream.view", "/audio"), server.requests.map { it.path })
            assertSignedInventory(server.requests.first().query)
            assertEquals(server.requests.first().rawQuery, server.requests.last().rawQuery)
            assertSignedInventory(server.requests.last().query)
        }
    }

    @ConscryptMode(ConscryptMode.Mode.OFF)
    @Test fun httpsCrossOriginRedirectStripsCredentialsAndPreservesMetadataExactlyOnce() = withTls { tls ->
        WireServer(tls) { WireReply.audio() }.use { target ->
            WireServer(tls) { request -> WireReply.redirect(
                "${target.url}/audio?${request.rawQuery}&p=$PASSWORD&U=UPPER_USER_CANARY&%74=ENCODED_TOKEN_CANARY&keep=opaque-canary")
            }.use { source ->
                consume(source.url)
                assertEquals(1, source.requests.size)
                assertSignedInventory(source.requests.single().query)
                assertEquals(1, target.requests.size)
                val received = target.requests.single()
                val expected = source.requests.single().query.filterKeys { it !in setOf("u", "t", "s") } +
                    ("keep" to listOf("opaque-canary"))
                assertEquals(expected, received.query)
                for (canary in canaries + listOf("UPPER_USER_CANARY", "ENCODED_TOKEN_CANARY"))
                    assertFalse(received.rawQuery.contains(canary))
            }
        }
    }

    private fun withTls(block: (SSLContext) -> Unit) {
        FixtureTls().use { tls ->
            val prior = HttpsURLConnection.getDefaultSSLSocketFactory()
            HttpsURLConnection.setDefaultSSLSocketFactory(tls.context.socketFactory)
            try { block(tls.context) }
            finally { HttpsURLConnection.setDefaultSSLSocketFactory(prior) }
        }
    }

    // This fixture uses host-JVM sockets. Conscrypt reflects into java.net.InetAddress on JDK 21,
    // failing before HTTP when java.net is not opened. Use Robolectric's host-JVM provider mode,
    // as on Apple Silicon, while retaining certificate trust and hostname verification.
    @ConscryptMode(ConscryptMode.Mode.OFF)
    @Test fun httpsDowngradeIsRejectedAfterTheTlsServerActuallyReturnsItsRedirect() {
        FixtureTls().use { tls ->
            val prior = HttpsURLConnection.getDefaultSSLSocketFactory()
            // Trust exactly the generated fixture certificate; hostname verification stays enabled.
            HttpsURLConnection.setDefaultSSLSocketFactory(tls.context.socketFactory)
            try {
                WireServer { WireReply.audio() }.use { target ->
                    WireServer(tls.context) { WireReply.redirect("${target.url}/audio") }.use { source ->
                        val failure = assertFailsWith<AndroidPlaybackIOException> { consume(source.url) }
                        assertEquals(1, source.requests.size, "TLS failure before the redirect is not this proof")
                        assertSignedInventory(source.requests.single().query)
                        assertEquals(0, target.requests.size)
                        assertSanitized(failure)
                    }
                }
            } finally { HttpsURLConnection.setDefaultSSLSocketFactory(prior) }
        }
    }

    @Test fun realErrorAndTruncatedResponsesFailWithoutSurfacingTheirSignedUrl() {
        for (reply in listOf(
            WireReply(200, "{\"subsonic-response\":{\"status\":\"failed\",\"error\":{\"code\":40,\"message\":\"$PASSWORD\"}}}".toByteArray()),
            WireReply(403, "https://invalid/?u=$USER&t=$TOKEN&s=$SALT".toByteArray()),
            WireReply(200, AUDIO, declaredLength = AUDIO.size + 50),
        )) {
            WireServer { reply }.use { server ->
                val failure = assertFailsWith<AndroidPlaybackIOException> { consume(server.url) }
                assertEquals(1, server.requests.size)
                assertSignedInventory(server.requests.single().query)
                assertSanitized(failure)
            }
        }
    }

    /**
     * Spec §12.5, §28 2026-10-04. OBSERVED against Navidrome 0.63.2 with an empty transcoding cache:
     * asked for an estimate, a 96 kbps cold transcode declared 24,576 bytes for a 24,639-byte body
     * and closed after 23,385. The fixture replays that answer: the capped plan must not ask for an
     * estimate, and the cut-off body must fail rather than end the track early as if it finished.
     */
    /** The way a saved account really comes back: its server's id, Android's number of the network, a song that is read on later. */
    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    @Test fun aSongReadOnOverAnotherNetworkGoesToItsOwnServerOnly() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val networks = org.robolectric.Shadows.shadowOf(context.getSystemService(android.net.ConnectivityManager::class.java))
        fun network(number: Int) {
            val state = org.robolectric.shadows.ShadowNetworkInfo.newInstance(android.net.NetworkInfo.DetailedState.CONNECTED, number, 0, true,
                android.net.NetworkInfo.State.CONNECTED)
            networks.addNetwork(org.robolectric.shadows.ShadowNetwork.newInstance(number), state)
            networks.setActiveNetworkInfo(state)
        }
        var id = "home"
        var onTheWay = {}
        WireServer { request ->
            when {
                request.path == "/.well-known/dulcet" -> WireReply.named(id)
                request.path == "/rest/stream.view" && request.query["id"] != null -> { onTheWay(); WireReply.redirect("/audio?${request.rawQuery}") }
                else -> WireReply.audio()
            }
        }.use { server ->
            val anchor = OwnershipAnchor("another-network", server.url, USER, ServerIdentityPolicy.identity("dulcet", "home"))
            val account = PlaybackEndpointAccount(anchor.accountId, server.url, USER, PASSWORD, true)
            val authorizer = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(server.url, USER, PASSWORD, true), "playback-resource-test")
            val resource = AndroidHttpPlaybackResource(account, playbackPlan(), authorizer)
            fun paths() = server.requests.map { it.path }.also { server.requests.clear() }
            try {
                network(android.net.ConnectivityManager.TYPE_WIFI)
                AndroidConnections(context).restore(anchor)
                resource.open(0, -1).close()
                assertEquals(listOf("/.well-known/dulcet", "/rest/stream.view", "/audio"), paths(), "at home")
                id = "somebody else"
                network(android.net.ConnectivityManager.TYPE_ETHERNET)
                assertEquals(DomainError.Protocol.ServerIdentityChanged, assertFailsWith<AndroidPlaybackIOException> { resource.open(4096, -1) }.error)
                assertEquals(listOf("/.well-known/dulcet"), paths())
                id = "home"
                onTheWay = { id = "somebody else"; network(android.net.ConnectivityManager.TYPE_WIFI) }
                assertFailsWith<AndroidPlaybackIOException> { resource.open(4096, -1) }
                assertEquals(listOf("/.well-known/dulcet", "/rest/stream.view", "/.well-known/dulcet"), paths(), "not after a redirect either")
            } finally {
                authorizer.close()
                KnownServers.shared.know(server.url, USER, "")
                ConnectionRouteRegistry.forget(anchor.accountId)
                ConnectionNetworkEvents.whichNetwork.store(null)
            }
        }
    }

    /** The phone leaves home between the server's answer and the connection: nothing is sent on it, neither by the player nor by a page. */
    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    @Test fun nothingIsSentOnAConnectionMadeOnTheNextNetwork() {
        WireServer { request -> if (request.path == "/.well-known/dulcet") WireReply.named("home") else WireReply.audio() }.use { server ->
            val account = PlaybackEndpointAccount("next-network", server.url, USER, PASSWORD, true)
            val client = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(server.url, USER, PASSWORD, true), "playback-resource-test")
            val player = AndroidHttpPlaybackResource(account, playbackPlan(), client)
            try {
                KnownServers.shared.know(server.url, USER, ServerIdentityPolicy.identity("dulcet", "home"))
                val sends = listOf<() -> Unit>({ player.open(0, -1).close() }, { kotlinx.coroutines.runBlocking { client.request("ping", emptyMap()) } })
                for ((which, send) in sends.withIndex()) for (leaves in listOf(false, true)) {
                    val looks = java.util.concurrent.atomic.AtomicInteger()
                    val here = 10L * which + if (leaves) 1 else 2
                    // The first two looks belong to the question, the third to the connection.
                    ConnectionNetworkEvents.whichNetwork.store(NetworkName(tellsAll = true) { if (leaves && looks.incrementAndGet() > 2) -here else here })
                    val outcome = runCatching(send)
                    val signed = server.requests.map { it.path }.filterNot { it == "/.well-known/dulcet" }
                    server.requests.clear()
                    if (leaves) assertEquals(true to emptyList<String>(), outcome.isFailure to signed, "sender $which")
                    else assertEquals(1, signed.size, "control: at home it is sent, sender $which, $outcome")
                }
            } finally {
                client.close()
                KnownServers.shared.know(server.url, USER, "")
                ConnectionNetworkEvents.whichNetwork.store(null)
            }
        }
    }

    /** A better line came: the hanging ask is cut and asked again. Cut too often it is a lost line, which the player waits out, never "stopped". */
    @Test fun anAskWeCutOurselvesIsAskedAgainAndCountsAsALostLine() {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { silent ->
            val url = "http://127.0.0.1:${silent.localPort}"
            val account = PlaybackEndpointAccount("silent-server", url, USER, PASSWORD, true)
            val authorizer = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(url, USER, PASSWORD, true), "playback-resource-test")
            val plan = playbackPlan()
            val factory = AndroidPlaybackDataSourceFactory(plan, AndroidHttpPlaybackResource(account, plan, authorizer))
            val source = factory.createDataSource()
            val asked = java.util.concurrent.atomic.AtomicInteger()
            val held = CopyOnWriteArrayList<Socket>()
            kotlin.concurrent.thread(isDaemon = true) {
                try {
                    while (true) {
                        val client = silent.accept(); held += client
                        if (client.getInputStream().read() >= 0) { asked.incrementAndGet(); factory.wakeRetries(topologyChanged = true) }
                    }
                } catch (_: java.io.IOException) { }
            }
            try {
                val failure = assertFailsWith<AndroidPlaybackIOException> {
                    source.open(DataSpec.Builder().setUri(Uri.parse("dulcet://resource")).build())
                }
                assertEquals<Any>(DomainError.Transport.Unreachable to true, failure.error to failure.cutByUs)
                assertTrue(asked.get() >= 3, "asked ${asked.get()} times")
            } finally { held.forEach { it.close() }; source.close(); authorizer.close() }
        }
    }

    @Test fun aCappedStreamAsksForNoEstimateAndACutOffBodyFailsRatherThanEnding() {
        val body = MP3.copyOf(23_385)
        WireServer { WireReply(200, body, declaredLength = 24_576, contentType = "audio/mpeg") }.use { server ->
            val account = PlaybackEndpointAccount("provider:opaque", server.url, USER, PASSWORD, true)
            val authorizer = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(server.url, USER, PASSWORD, true),
                "playback-resource-test", SaltSource { SALT })
            val wire = PlaybackWireClient(account)
            try {
                val plan = assertIs<PlaybackResolutionResult.Resolved>(kotlinx.coroutines.runBlocking {
                    wire.resolve(playbackPlan(container = AudioContainer.Flac).resolutionRequest
                        .copy(legacyPreference = LegacyPlaybackPreference(AudioContainer.Mp3, 96)))
                }).plan
                val source = AndroidPlaybackDataSourceFactory(plan, AndroidHttpPlaybackResource(account, plan, authorizer))
                    .createDataSource()
                var delivered = 0
                val failure = assertFailsWith<AndroidPlaybackIOException>("a cut-off body ended as if it finished") {
                    try {
                        source.open(DataSpec.Builder().setUri(Uri.parse("dulcet://resource")).build())
                        val buffer = ByteArray(4096)
                        while (true) {
                            val n = source.read(buffer, 0, buffer.size)
                            if (n == C.RESULT_END_OF_INPUT) break
                            delivered += n
                        }
                    } finally { source.close() }
                }
                val query = server.requests.single().query
                assertEquals(listOf("96"), query["maxBitRate"], "setup: the request is not the capped transcode")
                assertNull(query["estimateContentLength"], "the stream asked for an estimated length")
                assertTrue(delivered <= body.size)
                assertSanitized(failure)
            } finally { wire.close(); authorizer.close() }
        }
    }

    private fun consume(baseUrl: String, fixtureRequestOrigin: String? = null, password: String = PASSWORD) {
        val account = PlaybackEndpointAccount("provider:opaque", baseUrl, USER, password, true)
        val authorizer = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(baseUrl, USER, password, true),
            "playback-resource-test", SaltSource { SALT })
        val plan = playbackPlan()
        val resource = AndroidHttpPlaybackResource(account, plan, authorizer, fixtureRequestOrigin = fixtureRequestOrigin)
        val source = AndroidPlaybackDataSourceFactory(plan, resource).createDataSource()
        try {
            source.open(DataSpec.Builder().setUri(Uri.parse("dulcet://resource")).build())
            val actual = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val n = source.read(buffer, 0, buffer.size)
                if (n == C.RESULT_END_OF_INPUT) break
                actual.write(buffer, 0, n)
            }
            assertContentEquals(AUDIO, actual.toByteArray())
        } finally { source.close(); authorizer.close() }
    }

    private fun assertSignedInventory(query: Map<String, List<String>>) {
        // Every emitted key must be explicitly classified. A new credential or unknown metadata
        // parameter fails here even if nobody updates the enum or the redirect stripping list.
        val metadata = setOf("v", "c", "f", "id")
        assertEquals(setOf("u", "t", "s"), query.keys - metadata)
        assertTrue((query.keys - metadata).all { it in ANDROID_PLAYBACK_CREDENTIAL_QUERY_NAMES })
        assertEquals(setOf("u", "t", "s", "p", "apikey"), ANDROID_PLAYBACK_CREDENTIAL_QUERY_NAMES)
        assertEquals(listOf(USER), query["u"])
        assertEquals(listOf(TOKEN), query["t"])
        assertEquals(listOf(SALT), query["s"])
    }

    private fun assertSanitized(error: Throwable) {
        assertNull(error.cause)
        val text = error.stackTraceToString()
        for (canary in canaries) assertFalse(text.contains(canary))
        assertFalse(text.contains("http://")); assertFalse(text.contains("https://"))
        assertFalse(text.contains("/rest/"))
    }

    companion object {
        private const val USER = "USER_CANARY"
        private const val PASSWORD = "PASSWORD_CANARY"
        private const val SALT = "cafe0123456789abcafe0123456789ab"
        private val TOKEN = AccountConnectionContract.saltedToken(PASSWORD, SALT)
        private val canaries = listOf(USER, PASSWORD, SALT, TOKEN)
        private val AUDIO = "RIFF\u0000\u0000\u0000\u0000WAVE".toByteArray() + ByteArray(9000)
        // A 24,639-byte body opening with an MPEG-1 Layer III frame header.
        private val MP3 = ByteArray(24_639) { (it % 251).toByte() }.also {
            byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x50, 0xC4.toByte()).copyInto(it)
        }
    }

    private data class WireRequest(val target: String, val host: String?, val fixtureOrigin: String?, val authorization: String?) {
        private val uri get() = URI(target)
        val path get() = uri.path
        val rawQuery get() = uri.rawQuery.orEmpty()
        val query: Map<String, List<String>> get() = rawQuery.split('&').filter { it.isNotEmpty() }.map {
            val parts = it.split('=', limit = 2)
            URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
        }.groupBy({ it.first }, { it.second })
    }
    private data class WireReply(val code: Int, val bytes: ByteArray, val location: String? = null, val declaredLength: Int = bytes.size,
        val contentType: String = "audio/wav") {
        companion object {
            fun redirect(location: String) = WireReply(302, byteArrayOf(), location)
            fun audio() = WireReply(200, AUDIO)
            fun named(id: String) = WireReply(200, """{"standard":"dulcet","server":{"instanceId":"$id"}}""".toByteArray(), contentType = "application/json")
        }
    }
    private class WireServer(tls: SSLContext? = null, private val respond: (WireRequest) -> WireReply) : AutoCloseable {
        private val socket = (tls?.serverSocketFactory?.createServerSocket() ?: ServerSocket()).apply {
            bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        }
        val port = socket.localPort
        val url = "${if (tls == null) "http" else "https"}://127.0.0.1:$port"
        val requests = CopyOnWriteArrayList<WireRequest>()
        private val failures = CopyOnWriteArrayList<Throwable>()
        private val executor = Executors.newSingleThreadExecutor()
        init { executor.submit {
            while (!socket.isClosed) {
                try { socket.accept().use(::serve) }
                catch (e: Exception) { if (!socket.isClosed) failures += e }
            }
        } }
        private fun serve(client: Socket) {
            client.soTimeout = 10_000
            val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
            // A connection that was closed again with nothing sent on it.
            val line = reader.readLine() ?: return
            val headers = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
            val request = WireRequest(line.split(' ')[1], headers.firstOrNull { it.startsWith("Host:", true) }?.substringAfter(':')?.trim(),
                headers.firstOrNull { it.startsWith("X-Dulcet-Playback-Origin:", true) }?.substringAfter(':')?.trim(),
                headers.firstOrNull { it.startsWith("Authorization:", true) }?.substringAfter(':')?.trim())
            requests += request
            val reply = respond(request)
            val header = "HTTP/1.1 ${reply.code} Fixture\r\nContent-Type: ${reply.contentType}\r\nContent-Length: ${reply.declaredLength}\r\nConnection: close\r\n" +
                (reply.location?.let { "Location: $it\r\n" } ?: "") + "\r\n"
            client.getOutputStream().apply { write(header.toByteArray(Charsets.US_ASCII)); write(reply.bytes); flush() }
        }
        override fun close() {
            socket.close(); executor.shutdown()
            check(executor.awaitTermination(15, TimeUnit.SECONDS)) { "Fixture server did not stop" }
            assertTrue(failures.isEmpty(), "Fixture server failed")
        }
    }
    private class FixtureTls : AutoCloseable {
        private val directory = Files.createTempDirectory("dulcet-playback-tls")
        val context: SSLContext
        init {
            val file = directory.resolve("fixture.p12")
            val process = ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", "-genkeypair",
                "-alias", "fixture", "-keyalg", "RSA", "-storetype", "PKCS12", "-keystore", file.toString(),
                "-storepass", "fixture-password", "-keypass", "fixture-password", "-dname", "CN=localhost",
                "-ext", "SAN=ip:127.0.0.1,dns:localhost", "-validity", "1", "-noprompt")
                .redirectErrorStream(true).redirectOutput(directory.resolve("keytool.log").toFile()).start()
            check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "Fixture certificate generation failed" }
            val store = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(file).use { load(it, "fixture-password".toCharArray()) } }
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "fixture-password".toCharArray()) }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
        }
        override fun close() { directory.toFile().deleteRecursively() }
    }
}
