package com.legitimateapps.dulcet.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

class DeviceAccessTest {
    @Test fun theProofIsTheServersOwnFormula() {
        // RFC 4231, test case 2; and it has to hold for a key longer than one block (test case 6).
        assertEquals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            hmacSha256("Jefe".encodeToByteArray(), "what do ya want for nothing?".encodeToByteArray()).toLowerHex())
        assertEquals("60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54",
            hmacSha256(ByteArray(131) { 0xaa.toByte() }, "Test Using Larger Than Block-Size Key - Hash Key First".encodeToByteArray()).toLowerHex())
    }

    private val key = "dulcet_dk_0a1b2c3d-0000-4000-8000-000000000000." + "k".repeat(43)
    private inner class Server(var owner: String = "sam", var lose: Int = 0, val id: String = "home") : ServerAdminExchange {
        val asked = mutableListOf<String>()
        /** What was asked with the key in the request. */
        val withKey = mutableListOf<String>()
        /** Runs while the key is on its way. */
        var onClaim: suspend () -> Unit = {}
        override suspend fun send(request: ServerAdminRequest): ServerAdminAnswer {
            asked += "${request.method.value} ${request.path}"
            if (request.bearer != null) withKey += asked.last()
            if (request.path.endsWith("/claim")) onClaim()
            fun answer(status: Int, body: String) = ServerAdminAnswer(status, Json.parseToJsonElement(body) as JsonObject)
            return when (request.path) {
                "/.well-known/dulcet" -> answer(200, """{"server":{"instanceId":"$id"}}""")
                "/dulcet/v1/capabilities" -> answer(200, """{"capabilities":{"dulcet.deviceKeys":{"versions":[1]}}}""")
                "/dulcet/v1/device-requests" -> answer(201, """{"secret":"s","code":"ABCD-EFGH","expiresIn":300}""")
                "/dulcet/v1/device-requests/claim" -> if (lose-- > 0) throw ServerAdminFailure(ServerAdminFailureKind.Unreachable)
                    else answer(200, """{"key":"$key","id":"g1","user":{"id":"u","username":"$owner"}}""")
                "/dulcet/v1/me" -> answer(200, """{"token":{"id":"g1"}}""")
                "/dulcet/v1/me/tokens" -> answer(200, """{"items":[{"id":"g1","kind":"device","name":"Phone"},
                    {"id":"g2","kind":"device","name":"iPhone","letInBy":"g1","letInByName":"Phone"}]}""")
                else -> ServerAdminAnswer(204, null)
            }
        }
        override suspend fun accountIsAdmin() = false
        override fun close() = Unit
    }
    private suspend fun join(server: Server, result: AccountConnectionResult): NewDeviceAccount =
        NewDeviceAccess("https://music.example", "home", false, server) { result }.run { ask("TV", "tv"); finish("sam") }

    @Test fun aKeyThatCannotBeUsedEndsAtOnce() = runTest {
        // A proxy in front that takes the header away, and a key for somebody other than the person shown.
        for (server in listOf(Server(), Server(owner = "robin"))) {
            assertFailsWith<DeviceAccessFailure> { join(server, AccountConnectionResult.Failed(DomainError.Server.Known(10))) }
            assertEquals("DELETE /dulcet/v1/me/tokens/g1", server.asked.last())
        }
    }

    @Test fun theKeyGoesOnlyToTheServerThatGaveIt() = runTest {
        fun device(server: Server) = DeviceAccess(server, "sam", "$key@home", "Phone")
        // Another machine stands at the saved address by now, or this is somebody else's network.
        val other = Server(id = "elsewhere")
        assertEquals(DeviceAccessFailureKind.DifferentServer, assertFailsWith<DeviceAccessFailure> { device(other).devices() }.kind)
        device(other).leave()
        assertEquals(emptyList(), other.withKey)
        val own = Server()
        device(own).leave()
        assertEquals(listOf("GET /dulcet/v1/me", "DELETE /dulcet/v1/me/tokens/g1"), own.withKey)
    }

    @Test fun theListSaysWhichDeviceLetTheOthersIn() = runTest {
        val access = DeviceAccess(Server(), "sam", "$key@home", "Phone")
        val (own, other) = access.devices()
        assertEquals(listOf(access.check(), "Phone"), listOf(other.letInById, other.letInBy))
        assertEquals(listOf(own.id, null), listOf(access.check(), own.letInById))
    }

    @Test fun anAnswerThatGetsLostIsAskedForAgain() = runTest {
        val server = Server(lose = 2)
        assertFailsWith<DeviceAccessFailure> { join(server, AccountConnectionResult.Failed(DomainError.Transport.Timeout)) }
        assertEquals(3, server.asked.count { it.endsWith("/claim") })
    }

    @Test fun aKeyThatArrivesAfterTheDeviceGaveUpEnds() = runTest {
        val server = Server()
        val joining = launch(start = CoroutineStart.LAZY) { join(server, AccountConnectionResult.Failed(DomainError.Transport.Timeout)) }
        server.onClaim = { joining.cancel(); delay(1_000) }
        joining.join()
        assertEquals(listOf("POST /dulcet/v1/device-requests/claim", "GET /.well-known/dulcet", "DELETE /dulcet/v1/me/tokens/g1"), server.asked.takeLast(3))
    }
}
