package com.legitimateapps.dulcet.core

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Proves lyricLine and lyricOnly flow from a real loopback HTTP server through AndroidLibraryReader to the row. */
class AndroidSearchLyricsTest {
    private val servers = mutableListOf<HttpServer>()
    private val readers = mutableListOf<AndroidLibraryReader>()
    private val drivers = mutableListOf<app.cash.sqldelight.db.SqlDriver>()

    @AfterTest
    fun tearDown() {
        readers.forEach { reader ->
            runBlocking { reader.close(); withTimeout(30_000) { reader.awaitTermination() } }
        }
        drivers.forEach { it.close() }
        servers.forEach { it.stop(0) }
    }

    private fun startServer(withLyricsExtension: Boolean): Pair<String, CopyOnWriteArrayList<String>> {
        val requests = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/rest/") { exchange ->
            val endpoint = exchange.requestURI.path.substringAfter("/rest/").removeSuffix(".view")
            requests += endpoint
            val field = when (endpoint) {
                "getScanStatus" -> """"scanStatus":{"scanning":false,"count":2,"lastScan":"2026-01-01T00:00:00Z"}"""
                "getOpenSubsonicExtensions" -> if (withLyricsExtension) {
                    """"openSubsonicExtensions":[{"name":"dulcetLyricsSearch","versions":[1]}]"""
                } else {
                    """"openSubsonicExtensions":[]"""
                }
                "search3" -> """"searchResult3":{"song":[{"id":"title-match","title":"Clockmaker","artist":"The South Wall"}]}"""
                "searchDulcetLyrics" -> """"dulcetLyricsSearch":{"song":[
                    {"id":"lyric-only","title":"Sundial","artist":"The South Wall","albumId":"faces","duration":81,"line":"Three shadows count the minutes"},
                    {"id":"title-match","title":"Clockmaker","artist":"The South Wall","line":"Three shadows count the hours"}]}"""
                else -> """"status":"ok""""
            }
            val body = """{"subsonic-response":{"status":"ok","version":"1.16.1",$field}}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        servers += server
        return "http://127.0.0.1:${server.address.port}" to requests
    }

    private fun openReader(url: String): AndroidLibraryReader {
        val driver = createTestDriver().also { drivers += it }
        val database = DulcetDatabaseStore.open(driver)
        val store = SeenCacheStore(database, ManualWallClock(now = 4_000_000))
        return AndroidLibraryReader(
            account = null,
            compose = { scope, foreground ->
                val transport = KtorLibraryEndpointTransport(
                    LibraryBrowseRequest("srv-lyrics", url, "u", "p", allowLocalHttp = true),
                    saltSource = null, logSink = null, hostResolver = systemHostResolver(),
                )
                AndroidLibraryReaderComposition(
                    session = LibraryReaderSession(
                        database.database,
                        store.bind(CacheBinding("srv-lyrics", url, "u")),
                        transport, scope, LibraryReaderConfig(lookAheadMaxPerViewport = 0),
                        formPost = false, foreground = foreground,
                    ),
                    release = { transport.close(); database.close() },
                )
            },
            readerDispatcher = newLibraryReaderDispatcher(),
            mainDispatcher = Dispatchers.Unconfined,
            initiallyForeground = false,
        ).also { readers += it }
    }

    @Test
    fun lyricLineCarriesThroughFromServerWithoutPushingTitleMatchesDown() {
        val (url, _) = startServer(withLyricsExtension = true)
        val reader = openReader(url)
        val pubs = Collections.synchronizedList(mutableListOf<AndroidLibrarySearchPublication>())
        val search = reader.openSearch { pubs += it }
        search.updateQuery("Three shadows count")
        poll("lyric search publication") { pubs.any { pub -> pub.rows.any { it.lyricLine != null } } }

        val last = pubs.last()
        assertEquals(listOf("title-match", "lyric-only"), last.rows.map { it.item.id.rawId })
        assertEquals("Three shadows count the hours", last.rows[0].lyricLine)
        assertFalse(last.rows[0].lyricOnly)
        assertEquals("Three shadows count the minutes", last.rows[1].lyricLine)
        assertTrue(last.rows[1].lyricOnly)
        assertTrue(last.holdsAllWords)
    }

    @Test
    fun serverWithoutLyricsExtensionReturnsOrdinaryRowsWithoutCallingLyricsEndpoint() {
        val (url, requests) = startServer(withLyricsExtension = false)
        val reader = openReader(url)
        val pubs = Collections.synchronizedList(mutableListOf<AndroidLibrarySearchPublication>())
        val search = reader.openSearch { pubs += it }
        search.updateQuery("Three shadows count")
        poll("server search publication") { pubs.any { it.scope == AndroidLibrarySearchScope.ServerAndDevice } }

        val last = pubs.last()
        assertEquals(listOf("title-match"), last.rows.map { it.item.id.rawId })
        assertNull(last.rows.single().lyricLine)
        assertFalse(last.rows.single().lyricOnly)
        assertTrue("searchDulcetLyrics" !in requests)
    }

    private fun poll(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for $what" }
            Thread.sleep(20)
        }
    }
}
