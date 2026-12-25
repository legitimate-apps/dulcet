package com.legitimateapps.dulcet.core

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.newFixedThreadPoolContext
import kotlinx.coroutines.runBlocking
import platform.posix.AF_INET
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.shutdown
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import kotlin.concurrent.AtomicInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A phone that goes from Wi-Fi to a mast: the connections it has open bring nothing any more and are never
 * closed, while the server takes new ones. Through the Darwin HTTP stack against a real loopback socket.
 */
@OptIn(ExperimentalForeignApi::class, DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class SilentConnectionAppleTest {
    @Test
    fun aReadOnAConnectionThatWentSilentIsAnsweredOnANewOne() = runBlocking {
        val server = KeepAliveServer()
        val threads = newFixedThreadPoolContext(8, "silent-connection-fixture")
        val serving = CoroutineScope(threads)
        serving.launch { server.serve(serving) }
        val transport = KtorLibraryEndpointTransport(
            LibraryBrowseRequest(
                providerInstanceId = "provider-instance-silent-fixture",
                normalizedBaseUrl = "http://127.0.0.1:${server.port}",
                username = "listener",
                password = "correct horse battery staple",
                allowLocalHttp = true,
            ),
            saltSource = null, logSink = null, hostResolver = systemHostResolver(),
        )
        try {
            assertEquals(200, transport.request("getGenres", emptyMap()).statusCode)
            server.silenceOpenConnections()
            val began = TimeSource.Monotonic.markNow()
            val answer = runCatching { transport.request("getDulcetStation", mapOf("id" to "genre:rock")) }
            val first = began.elapsedNow()
            val next = TimeSource.Monotonic.markNow()
            val after = runCatching { transport.request("getGenres", emptyMap()) }
            val second = next.elapsedNow()
            println("SILENT station after $first: ${answer.getOrNull()?.statusCode ?: answer.exceptionOrNull()}; the next read after $second: ${after.getOrNull()?.statusCode ?: after.exceptionOrNull()}")
            // The control: the station was asked on the connection that had gone silent.
            assertTrue(server.swallowed.value > 0, "nothing was asked on the silent connection")
            assertEquals(200, answer.getOrThrow().statusCode)
            assertTrue(first < 5.seconds, "the answer took $first")
            assertEquals(200, after.getOrThrow().statusCode)
            assertTrue(second < 1.seconds, "the next read took $second")
        } finally {
            transport.close()
            server.close()
            serving.cancel()
            threads.close()
        }
    }

    private class KeepAliveServer {
        private val listener = socket(AF_INET, SOCK_STREAM, 0).also { check(it >= 0) { "socket failed" } }
        private val opened = AtomicInt(0)
        private val silentUpTo = AtomicInt(0)
        val swallowed = AtomicInt(0)
        val port: Int = memScoped {
            val address = alloc<sockaddr_in>()
            address.sin_len = sizeOf<sockaddr_in>().convert()
            address.sin_family = AF_INET.convert()
            address.sin_port = 0u
            address.sin_addr.s_addr = 0x0100007Fu
            check(bind(listener, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0) { "bind failed" }
            check(listen(listener, 16) == 0) { "listen failed" }
            val length = alloc<socklen_tVar>().apply { value = sizeOf<sockaddr_in>().convert() }
            check(getsockname(listener, address.ptr.reinterpret(), length.ptr) == 0) { "getsockname failed" }
            val network = address.sin_port.toInt()
            ((network and 0xff) shl 8) or ((network shr 8) and 0xff)
        }

        fun silenceOpenConnections() { silentUpTo.value = opened.value }

        fun serve(scope: CoroutineScope) {
            while (true) {
                val connection = accept(listener, null, null)
                if (connection < 0) return
                val nth = opened.incrementAndGet()
                scope.launch { answer(connection, nth) }
            }
        }

        private fun answer(connection: Int, nth: Int) {
            memScoped {
                val on = alloc<IntVar>().apply { value = 1 }
                setsockopt(connection, SOL_SOCKET, SO_NOSIGPIPE, on.ptr, sizeOf<IntVar>().convert())
            }
            val buffer = ByteArray(8192)
            var head = ""
            while (true) {
                val count = buffer.usePinned { recv(connection, it.addressOf(0), buffer.size.convert(), 0) }.toInt()
                if (count <= 0) break
                head += buffer.decodeToString(0, count)
                if ("\r\n\r\n" !in head) continue
                head = ""
                if (nth <= silentUpTo.value) { swallowed.incrementAndGet(); continue }
                val body = """{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""
                val bytes = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body".encodeToByteArray()
                bytes.usePinned { send(connection, it.addressOf(0), bytes.size.convert(), 0) }
            }
            close(connection)
        }

        fun close() {
            shutdown(listener, SHUT_RDWR)
            close(listener)
        }
    }
}
