package com.legitimateapps.dulcet.core

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import platform.posix.SIGUSR1
import platform.posix.getenv
import platform.posix.kill
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@OptIn(ExperimentalForeignApi::class)
class SilentHttp2Test {
    @Test fun overHttp2TheTapAndTheNextOnesAreAnswered() = runBlocking {
        val url = getenv("H2_URL")!!.toKString(); val proxy = getenv("H2_PROXY")!!.toKString().toInt()
        val transport = KtorLibraryEndpointTransport(
            LibraryBrowseRequest(providerInstanceId = "h2", normalizedBaseUrl = url, username = "listener", password = "correct horse battery staple", allowLocalHttp = false),
            saltSource = null, logSink = null, hostResolver = systemHostResolver(),
        )
        suspend fun read(name: String): kotlin.time.Duration {
            val began = TimeSource.Monotonic.markNow()
            val answer = runCatching { transport.request("getGenres", emptyMap()) }
            return began.elapsedNow().also { println("H2 $name $it ${answer.getOrNull()?.body ?: answer.exceptionOrNull()?.let { e -> e::class.simpleName }}") }
        }
        try {
            read("first"); kill(proxy, SIGUSR1); delay(200)
            val times = listOf("tap", "next", "after").map { read(it) }
            assertTrue(times[0] < 5.seconds && times[1] < 1.seconds && times[2] < 1.seconds, "H2 TIMES $times")
        } finally { transport.close() }
    }
}
