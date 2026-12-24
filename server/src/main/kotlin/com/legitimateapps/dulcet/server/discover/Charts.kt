package com.legitimateapps.dulcet.server.discover

import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** A list of songs an editor of Deezer's catalogue keeps. [picture] is its path on the picture server, without the size. */
data class OpenPlaylist(val id: String, val title: String, val creator: String?, val tracks: Int?, val picture: String?)

/**
 * What is played most today: Apple Music's public charts of one country, each entry looked up by title and artist in
 * Deezer's catalogue, which has the cover, the ISRC and the page that opens. An entry not found there for certain is
 * left out, and one listed in two versions comes once. Only the country goes out, never anything about this server or its accounts.
 *
 * A chart is kept for six hours. Then the old one is still shown while the next is made, for up to two days.
 */
class Charts(private val http: PoliteHttp, private val cache: DiscoverCache, private val settings: DiscoverSettings, private val deezer: DeezerClient,
             private val clock: () -> Long = System::currentTimeMillis) {
    init { http.configureOrigin(settings.chartsUrl, 1_000) }
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val songs = Kept { entries("songs", SongTitles::work) { title, artist -> deezer.chartSong(title, artist) } }
    private val albums = Kept { entries("albums", SongTitles::album) { title, artist -> deezer.chartAlbum(title, artist) } }

    suspend fun songs(): Cached<List<OpenHit>> = songs.read()
    suspend fun albums(): Cached<List<OpenAlbum>> = albums.read()
    fun close() { background.cancel() }

    private suspend fun <T : Any> entries(kind: String, name: (String) -> String, find: suspend (String, String) -> T?): Cached<List<T>> {
        val path = "/api/v2/${settings.chartsCountry}/music/most-played/$LENGTH/$kind.json"
        val chart = cache.read(CacheKey(settings.chartsUrl, path, emptyMap()), EVERY, { body ->
            (Json.parseToJsonElement(body.decodeToString()).obj()["feed"]?.obj() ?: throw UpstreamUnavailable()).rows("results").map { it.obj() }
                .map { it.requiredText("name") to it.requiredText("artistName") }
        }) { if (!settings.enabled) throw UpstreamUnavailable(reason = UpstreamFailure.CacheOnly); http.get(settings.chartsUrl, path, emptyMap()) }
        if (clock() - chart.age.fetchedAt > KEEP) throw UpstreamUnavailable(reason = UpstreamFailure.HttpStatus)
        return Cached(chart.value.distinctBy { (title, artist) -> name(title) to SongTitles.artist(artist) }.mapNotNull { (title, artist) -> find(title, artist) }, chart.age, chart.generation)
    }

    /** The first time a hundred names are looked up, longer than anyone waits: the asking goes on, and the next visit finds the chart. */
    private inner class Kept<T>(private val make: suspend () -> Cached<List<T>>) {
        @Volatile private var last: Cached<List<T>>? = null
        private var making: Deferred<Cached<List<T>>>? = null

        suspend fun read(): Cached<List<T>> {
            val kept = last?.takeIf { clock() - it.age.fetchedAt < KEEP }
            if (kept != null && clock() - kept.age.fetchedAt < EVERY) return kept
            val next = synchronized(this) { making?.takeIf { it.isActive } ?: background.async { make().also { last = it } }.also { making = it } }
            return kept ?: withTimeoutOrNull(PATIENCE) { next.await() } ?: throw UpstreamUnavailable(COME_BACK)
        }
    }

    companion object {
        private const val LENGTH = 50
        const val EVERY = 6 * DiscoverCache.HOUR
        private const val KEEP = 2 * DiscoverCache.DAY
        private const val PATIENCE = 3_000L
        private const val COME_BACK = 10_000L
    }
}
