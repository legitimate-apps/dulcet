package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.streaming.OpenSong
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.*

/** A song held in memory while it plays: every byte in its place whatever is asked, over few requests. */
class OpenSongTest {
    private val song = ByteArray(1_500_000) { (it * 31 + it / 7919).toByte() }
    private val asked = CopyOnWriteArrayList<Int>()
    @Volatile private var refuse = 0
    @Volatile private var stall = false

    private fun playing(shortBy: Int = 0, block: suspend (OpenSong) -> Unit) {
        val threads = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/") { x ->
                val start = x.requestHeaders.getFirst("Range").removePrefix("bytes=").substringBefore('-').toInt()
                asked += start
                if (refuse > 0) { refuse--; x.sendResponseHeaders(404, -1); x.close(); return@createContext }
                x.sendResponseHeaders(206, 0)
                if (stall) { stall = false; x.responseBody.write(song, start, 70_000); x.responseBody.flush(); runCatching { Thread.sleep(60_000) }; return@createContext }
                // A head start, then slower than it is read.
                runCatching { x.responseBody.use { out -> for (at in start until song.size - shortBy step 20_000) { out.write(song, at, minOf(20_000, song.size - shortBy - at)); out.flush(); if (at - start > 300_000) Thread.sleep(2) } } }
            }
            start()
        }
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val address = URI("http://127.0.0.1:${server.address.port}/song")
            val open = OpenSong(song.size.toLong(), HttpClient.newHttpClient(), scope) { address }
            runBlocking { block(open) }
            open.close()
        } finally { scope.cancel(); server.stop(0); threads.shutdownNow() }
    }

    private suspend fun OpenSong.range(from: Int, until: Int): ByteArray {
        var bytes = ByteArray(0)
        while (from + bytes.size < until) bytes += read((from + bytes.size).toLong(), minOf(32_768, until - from - bytes.size))
        return bytes
    }

    @Test fun `parts, jumps and going back give the song's own bytes`() = playing { open ->
        for ((from, until) in listOf(0 to 200_000, 1_000_001 to 1_200_000, 200_000 to 420_000, 5 to 70_000, 1_300_000 to 1_499_000))
            assertContentEquals(song.copyOfRange(from, until), open.range(from, until), "$from to $until")
        assertTrue(asked.size <= 5, "one request where the listener is: $asked")
        assertContentEquals(song.copyOfRange(0, 1_499_000), open.range(0, 1_499_000))
    }

    @Test fun `two readers at once both get theirs`() = playing { open ->
        val parts = runBlocking { listOf(0 to 600_000, 700_000 to 1_400_000).map { (from, until) -> async { song.copyOfRange(from, until).contentEquals(open.range(from, until)) } }.awaitAll() }
        assertEquals(listOf(true, true), parts)
    }

    @Test fun `a look at the end does not move the song, and a short song ends in silence`() = playing(shortBy = 3_000) { open ->
        open.range(0, 100_000)
        assertEquals(128, open.read(song.size - 128L, 128).size)
        assertEquals(listOf(0), asked.toList())
        assertContentEquals(ByteArray(2_000), open.range(song.size - 2_900, song.size - 900))
    }

    @Test fun `an address that stopped working is asked for again`() {
        refuse = 2
        playing { open -> assertContentEquals(song.copyOfRange(0, 300_000), open.range(0, 300_000)) }
    }

    @Test fun `a song that stops arriving is asked for again`() {
        stall = true
        playing { open -> assertContentEquals(song.copyOfRange(0, 300_000), open.range(0, 300_000)) }
        assertEquals(2, asked.size)
    }

    @Test fun `one that cannot be had is over, and one let go asks for nothing more`() {
        refuse = 100
        playing { open ->
            assertFailsWith<java.io.IOException> { open.read(0, 1_000) }
            assertTrue(open.failed)
        }
        refuse = 0; asked.clear()
        playing { open ->
            open.read(0, 1_000)
            open.close()
            assertFailsWith<java.io.IOException> { open.read(400_000, 1_000) }
            kotlinx.coroutines.delay(1_000)
            assertEquals(1, asked.size)
        }
    }
}
