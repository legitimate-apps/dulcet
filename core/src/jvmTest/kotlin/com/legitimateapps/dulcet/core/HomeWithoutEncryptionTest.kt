package com.legitimateapps.dulcet.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.*

/** The first device at a new home server: no scheme, no port and no switch to know about, and no password in the open unasked. */
class HomeWithoutEncryptionTest {
    /** Speaks only HTTP on [port], and keeps what it was sent. */
    private class PlainServer(private val answer: (String) -> String) : AutoCloseable {
        val heard = CopyOnWriteArrayList<String>()
        private val listener = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val address = "127.0.0.1:${listener.localPort}"
        private val worker = thread(isDaemon = true) {
            try {
                while (true) listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val first = socket.getInputStream().read()
                    if (first == 22 || first < 0) return@use // A TLS hello.
                    val reader = socket.getInputStream().bufferedReader()
                    val line = first.toChar() + (reader.readLine() ?: return@use)
                    var length = 0
                    while (true) {
                        val header = reader.readLine() ?: break
                        if (header.isEmpty()) break
                        if (header.startsWith("Content-Length:", true)) length = header.substringAfter(':').trim().toInt()
                    }
                    heard += line + " " + String(CharArray(length) { reader.read().toChar() })
                    socket.getOutputStream().apply { write(answer(line).toByteArray()); flush() }
                }
            } catch (_: SocketException) {}
        }
        override fun close() { listener.close(); worker.join(5_000) }
    }

    private fun json(body: String) =
        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
    private fun music() = PlainServer { line ->
        json("{\"subsonic-response\":{\"version\":\"1.16.1\"," + when {
            "u=" !in line && "getOpenSubsonicExtensions" !in line -> "\"status\":\"failed\",\"error\":{\"code\":10,\"message\":\"Required parameter is missing: u\"}"
            "getUser" in line -> "\"status\":\"ok\",\"user\":{\"downloadRole\":true}"
            "getOpenSubsonicExtensions" in line -> "\"status\":\"ok\",\"openSubsonicExtensions\":[]"
            else -> "\"status\":\"ok\",\"type\":\"fixture\",\"openSubsonic\":false"
        } + "}}")
    }
    private fun signIn(address: String, typed: Boolean = true, plain: Boolean = false) =
        runBlocking { AccountConnector().connect(AccountConnectionRequest(address, "sam", "a password", plain), typed = typed) }

    @Test fun aHomeServerWithoutHttpsIsFoundAndHearsNothingBeforeTheYes(): Unit = music().use { server ->
        for (typed in listOf(server.address, "http://${server.address}", " HTTP://${server.address}/ ")) {
            server.heard.clear()
            val found = assertIs<AccountConnectionResult.Failed>(signIn(typed))
            assertEquals("http://${server.address}", found.plainHttpAddress, typed)
            assertTrue(server.heard.isNotEmpty() && server.heard.none { "sam" in it || "u=" in it || "t=" in it || "p=" in it }, "$typed: ${server.heard}")
        }
        assertIs<AccountConnectionResult.Connected>(signIn("http://${server.address}", plain = true))
        Unit
    }

    @Test fun aSavedAccountIsNeverAskedAbout(): Unit = music().use { server ->
        assertNull(assertIs<AccountConnectionResult.Failed>(signIn(server.address, typed = false)).plainHttpAddress)
        assertTrue(server.heard.isEmpty(), "${server.heard}")
    }

    @Test fun aWebPageIsNoMusicServer(): Unit = PlainServer { json("<html>A router</html>") }.use { server ->
        val failed = assertIs<AccountConnectionResult.Failed>(signIn(server.address))
        assertEquals(null to DomainError.Transport.Unreachable, failed.plainHttpAddress to failed.error)
    }

    @Test fun whereToAskInTheOpen() {
        for (home in listOf("10.1.2.3", "172.20.1.1", "nas", "nas.local", "Music.lan", "box.home.arpa"))
            assertEquals(listOf("http://$home", "http://$home:4533"), plainHomeAddresses(home).map { it.lowercase().replace(home.lowercase(), home) }, home)
        assertEquals(listOf("http://nas:4040/music"), plainHomeAddresses("nas:4040/music"))
        assertEquals(listOf("http://nas/music", "http://nas:4533/music"), plainHomeAddresses("nas/music"))
        assertEquals(listOf("http://[fd00::1]", "http://[fd00::1]:4533"), plainHomeAddresses("[fd00::1]"))
        assertEquals(listOf("http://[fd00::1]:80"), plainHomeAddresses("http://[fd00::1]:80"))
        for (elsewhere in listOf("https://10.1.2.3", "music.example.com", "http://music.example.com", "8.8.8.8", "localhost.example", "", "ftp://nas", "u:p@nas"))
            assertEquals(emptyList(), plainHomeAddresses(elsewhere), elsewhere)
    }

    private val request = AccountConnectionRequest("nas", "sam", "a password", false)
    private fun run(answers: Map<String, PlainAnswer>, request: AccountConnectionRequest = this.request,
        connect: suspend (AccountConnectionRequest) -> AccountConnectionResult) =
        runBlocking { offeringPlainHttp(request, { answers[it] ?: PlainAnswer.None }, connect) }
    private val music = mapOf("http://nas:4533" to PlainAnswer.Music("http://nas:4533"))

    @Test fun whateverSpeaksHttpsHasTheLastWord() {
        for (error in listOf(DomainError.Security.TlsUntrusted(TlsTrustFailure.CertificateChain), DomainError.Auth.InvalidCredentials,
            DomainError.Protocol.NotASubsonicServer, DomainError.Transport.Cancelled)) {
            assertEquals(AccountConnectionResult.Failed(error), run(music) { AccountConnectionResult.Failed(error) })
            assertEquals(AccountConnectionResult.Failed(error), run(music) { delay(2_500); AccountConnectionResult.Failed(error) }, "slow")
        }
        assertEquals("http://nas:4533", (run(music) { AccountConnectionResult.Failed(DomainError.Transport.Timeout) } as AccountConnectionResult.Failed).plainHttpAddress)
        val key = request.copy(password = "dulcet_dk_0a1b2c3d-0000-4000-8000-000000000000." + "k".repeat(43) + "@home")
        assertNull((run(music, key) { AccountConnectionResult.Failed(DomainError.Transport.Unreachable) } as AccountConnectionResult.Failed).plainHttpAddress)
    }

    @Test fun nobodyWaitsHalfAMinuteForAMachineThatDropsHttps() {
        val started = System.nanoTime()
        val result = run(music) { delay(30_000); error("not waited for") }
        assertEquals("http://nas:4533", assertIs<AccountConnectionResult.Failed>(result).plainHttpAddress)
        assertTrue((System.nanoTime() - started) / 1_000_000 in 1_500..15_000)
    }

    @Test fun aRedirectToHttpsOnTheSameMachineIsFollowedAndToAnotherOneNot() {
        assertEquals(PlainAnswer.GoesToHttps("https://nas:5001"), httpsOnTheSameMachine("http://nas", "https://nas:5001/rest/ping.view?v=1&f=json"))
        assertEquals(PlainAnswer.None, httpsOnTheSameMachine("http://nas", "https://music.example.com/rest/ping.view"))
        assertEquals(PlainAnswer.None, httpsOnTheSameMachine("http://nas", "http://nas:81/rest/ping.view"))
        assertEquals(PlainAnswer.None, httpsOnTheSameMachine("http://nas", "/login"))
        val went = mutableListOf<String>()
        run(mapOf("http://nas" to PlainAnswer.GoesToHttps("https://nas:5001"))) { went += it.serverUrl; AccountConnectionResult.Failed(DomainError.Transport.Unreachable) }
        assertEquals(listOf("nas", "https://nas:5001"), went)
    }
}
