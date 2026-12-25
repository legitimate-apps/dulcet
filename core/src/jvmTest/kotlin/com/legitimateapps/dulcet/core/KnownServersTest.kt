package com.legitimateapps.dulcet.core

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
/** After a change of network, an address without encryption says who it is before a sign-in goes there. */
class KnownServersTest {
    private val address = "http://192.0.2.7:4533"
    private var network = 0L
    private val asked = AtomicInteger()
    private val servers = KnownServers { KnownServers.Moment(network, 0) }
    private suspend fun check(answer: ServerAnswer = ServerAnswer.Named("home"), id: String? = "home", at: String = address,
        name: String = "robin") =
        servers.check(at, name, id) { asked.incrementAndGet(); answer }.error

    @Test fun oneAnswerServesEveryoneUntilTheNetworkChanges() = runBlocking {
        val answer = CompletableDeferred<ServerAnswer>()
        val page = List(12) { async { servers.check(address, "robin", "home") { asked.incrementAndGet(); answer.await() } } }
        delay(50)
        answer.complete(ServerAnswer.Named("home"))
        assertTrue(page.awaitAll().all { it.error == null })
        assertNull(check())
        assertEquals(1, asked.get())
        network++
        assertNull(check())
        assertEquals(2, asked.get())
    }

    @Test fun anotherServerAtTheAddressGetsNothingAndIsAskedAgainNextTime() = runBlocking {
        assertEquals(DomainError.Protocol.ServerIdentityChanged, check(ServerAnswer.Named("a neighbour's")))
        assertEquals(DomainError.Transport.Unreachable, check(ServerAnswer.Nameless), "a page of some other machine")
        assertEquals(DomainError.Transport.Timeout, check(ServerAnswer.Failed(DomainError.Transport.Timeout)))
        assertNull(check(), "back home on the same network")
    }

    @Test fun anAnswerFromTheNetworkBeforeCountsForNothing() = runBlocking {
        val first = CompletableDeferred<ServerAnswer>()
        val waiting = async { servers.check(address, "robin", "home") { if (asked.incrementAndGet() == 1) first.await() else ServerAnswer.Named("other") } }
        delay(50)
        network++
        first.complete(ServerAnswer.Named("home"))
        assertEquals(DomainError.Protocol.ServerIdentityChanged, waiting.await().error)
        assertEquals(2, asked.get())
    }

    @Test fun whoeverGivesUpWaitingTakesTheAnswerFromNobodyElse() = runBlocking {
        val answer = CompletableDeferred<ServerAnswer>()
        val gone = launch { servers.check(address, "robin", "home") { asked.incrementAndGet(); answer.await() } }
        delay(50)
        val stays = async { check() }
        delay(50)
        gone.cancel()
        answer.complete(ServerAnswer.Named("home"))
        assertNull(stays.await())
        assertEquals(1, asked.get())
    }

    @Test fun nothingIsAskedOverHttpsOrOfAServerThatNeverToldItsId() = runBlocking {
        assertNull(check(ServerAnswer.Named("other"), at = "https://music.example.com"))
        assertNull(check(ServerAnswer.Named("other"), id = null))
        servers.know(address, "robin", ServerIdentityPolicy.identity("navidrome"))
        assertNull(check(ServerAnswer.Named("other"), id = null))
        assertEquals(0, asked.get())
        servers.know(address, "robin", ServerIdentityPolicy.identity("dulcet", "home"))
        assertEquals(DomainError.Protocol.ServerIdentityChanged, check(ServerAnswer.Named("other"), id = null))
        servers.know(address, "sam", ServerIdentityPolicy.identity("navidrome"))
        assertEquals(DomainError.Protocol.ServerIdentityChanged, check(ServerAnswer.Named("other"), id = null), "another account there changes nothing")
        assertNull(check(ServerAnswer.Named("other"), id = null, name = "sam"))
    }

    @Test fun connectingCountsAsTheAnswer() = runBlocking {
        val before = servers.moment()
        servers.saw("$address/", "home", before)
        assertNull(check())
        assertEquals(0, asked.get())
        network++
        servers.saw(address, "home", before)
        assertNull(check())
        assertEquals(1, asked.get(), "it was asked on the network before")
    }

    @Test fun whereTheNetworkHasANameOnlyAnotherOneIsAReasonToAsk() = runBlocking {
        var number = 7L
        ConnectionNetworkEvents.whichNetwork.store(NetworkName(tellsAll = true) { number })
        try {
            val here = KnownServers()
            suspend fun ask() = here.check(address, "robin", "home") { asked.incrementAndGet(); ServerAnswer.Named("home") }
            ask()
            ConnectionNetworkEvents.topologyChanged()
            ConnectionNetworkEvents.recheckRequested()
            ask()
            assertEquals(1, asked.get())
            number = 8
            ask()
            assertEquals(2, asked.get(), "before any callback has said so")
            number = 0
            ask()
            ask()
            assertEquals(4, asked.get(), "no network has no name")
            ConnectionNetworkEvents.whichNetwork.store(NetworkName(tellsAll = false) { number })
            ask()
            number = 9
            ask()
            ConnectionNetworkEvents.topologyChanged()
            ask()
            assertEquals(7, asked.get(), "where two networks can have one name, a report counts as well")
        } finally { ConnectionNetworkEvents.whichNetwork.store(null) }
    }

    /** Restored from a backup, a server has another id. It gets no saved password, and after a typed one everything kept here stays. */
    @Test fun aRestoredServerIsAskedForItsSongsOnceSomebodyHasSignedInThere() = runBlocking {
        val before = ServerIdentityPolicy.identity("dulcet", "before")
        val restored = ServerIdentityPolicy.identity("dulcet", "restored")
        val signed = CopyOnWriteArrayList<String>()
        var title = "Song"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val query = exchange.requestURI.rawQuery.orEmpty()
                if ("t=" in query) signed += exchange.requestURI.path
                val song = query.split('&').firstOrNull { it.startsWith("id=") }?.substringAfter('=')
                val body = (if (exchange.requestURI.path == "/.well-known/dulcet") """{"standard":"dulcet","server":{"instanceId":"restored"}}"""
                    else """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"dulcet","serverVersion":"1","openSubsonic":true""" +
                        (if (song == null) "" else ""","song":{"id":"$song","title":"$title $song","album":"$title Album","artist":"Artist","duration":200}""") + "}}")
                    .toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        val store = DulcetDatabaseStore.open(createTestDriver())
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            SeenCacheStore(store, SeenCacheWallClock { 1 }).bind(CacheBinding("restored-over-http", base, "robin"))
            ServerIdentityStore(store.database).accept("restored-over-http", before)
            for (raw in listOf("001", "002", "003", "004")) {
                store.driver.execute(null, """INSERT INTO cache_track(server_id, raw_id, album_raw_id, title, normalized_title,
                    album_title, normalized_album_title, artist_name, duration_milliseconds, fetched_epoch, issue_seq, last_access_wall)
                    VALUES ('restored-over-http', '$raw', 'album', 'Song $raw', 'song $raw', 'Song Album', 'song album', 'Artist', 200000, 'scan', 1, 1)""", 0)
                store.database.downloadsQueries.insertDownload("restored-over-http", raw, "original", "download-$raw", "$raw.flac", 10)
            }
            suspend fun gate(signedInTo: String?) = ServerIdentityGate(store.database, "restored-over-http",
                AccountConnectionRequest(base, "robin", "a password", true), signedInTo).validate()
            fun kept() = ServerIdentityStore(store.database).read("restored-over-http")
            assertEquals(DomainError.Protocol.ServerIdentityChanged, gate(null))
            assertEquals(emptyList(), signed.toList())
            title = "Another"
            assertEquals(DomainError.Protocol.ServerIdentityChanged, gate(restored), "another library")
            assertEquals(before, kept())
            OtherLibraries.forget("restored-over-http")
            title = "Song"
            assertNull(gate(restored))
            assertEquals(restored, kept())
            assertNull(gate(null), "from now on this is the server")
        } finally { OtherLibraries.forget("restored-over-http"); store.close(); server.stop(0) }
    }

    /** The whole way: a password and a device's key, a server of the same id and then another one at the same address. */
    @Test fun aSignInNeverReachesAnotherServerAtTheSavedAddress() = runBlocking {
        var id = "home"
        val signed = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val who = exchange.requestURI.path == "/.well-known/dulcet"
                val query = exchange.requestURI.rawQuery.orEmpty()
                if ("t=" in query || exchange.requestHeaders.getFirst("Authorization") != null) signed += exchange.requestURI.path
                val body = (if (who) """{"standard":"dulcet","server":{"instanceId":"$id"}}"""
                    else """{"subsonic-response":{"status":"ok","version":"1.16.1"}}""").toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val key = DeviceKey.stored("dulcet_dk_0b6e7c1a-1111-4222-8333-444455556666." + "a".repeat(43), "home")!!
            KnownServers.shared.know(base, "robin", ServerIdentityPolicy.identity("dulcet", "home"))
            for (password in listOf("a password", key)) {
                id = "home"
                val client = AuthenticatedEndpointClient(AuthenticatedEndpointCredentials(base, "robin", password, true), "test")
                ConnectionNetworkEvents.topologyChanged()
                client.request("ping", emptyMap())
                assertEquals(1, signed.size, "control: at home the sign-in goes out")
                signed.clear()
                id = "somebody else"
                ConnectionNetworkEvents.topologyChanged()
                assertEquals(DomainError.Protocol.ServerIdentityChanged,
                    assertFailsWith<AuthenticatedEndpointFailure> { client.request("ping", emptyMap()) }.error)
                assertFailsWith<AuthenticatedEndpointFailure> { client.prepareGetRequest("stream", mapOf("id" to "1")) }
                assertFailsWith<ServerAdminFailure> {
                    HttpServerAdminExchange(AuthenticatedEndpointCredentials(base, "robin", password, true))
                        .send(ServerAdminRequest(io.ktor.http.HttpMethod.Get, "/dulcet/v1/devices", bearer = "a session's token"))
                }
                val connected = AccountConnector().connect(AccountConnectionRequest(base, "robin", password, true),
                    ServerIdentityPolicy.identity("dulcet", "home"))
                assertEquals(DomainError.Protocol.ServerIdentityChanged, (connected as AccountConnectionResult.Failed).error)
                assertEquals(emptyList(), signed.toList())
            }
        } finally { server.stop(0) }
    }
}
