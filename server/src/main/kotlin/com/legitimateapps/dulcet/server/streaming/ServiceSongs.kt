package com.legitimateapps.dulcet.server.streaming

import com.legitimateapps.dulcet.server.discover.SongTitles
import com.legitimateapps.dulcet.server.DailyTurn
import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.api.Call
import com.legitimateapps.dulcet.server.api.Node
import com.legitimateapps.dulcet.server.api.SubsonicError
import com.legitimateapps.dulcet.server.api.parseRange
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.media.Image
import com.legitimateapps.dulcet.server.media.TranscodeBusyException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.response.respond
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/** A song the server does not have, which a streaming service [userId] connected can play. */
class ServiceSong(
    val id: String, val userId: String, val service: String, val uri: String, val title: String, val artist: String, val album: String,
    val seconds: Double, val isrc: String?, val cover: String?, val year: Int?, val explicit: Boolean, val gain: Double?,
    /** Its id in the catalogue it was found through. */
    val source: String? = null,
)

/**
 * Songs from streaming services. They have a table and ids of their own, so search, counts, sync and
 * everything else that reads the library never meets one. An id names one person's song: nobody else
 * can play it or ask about it.
 *
 * A song's sound passes through while it plays (see [OpenSong]). It cannot be downloaded.
 */
class ServiceSongs(private val ctx: ServerContext, settings: MusicAssistantSettings?) : AutoCloseable {
    private val log = LoggerFactory.getLogger("dulcet-streaming")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build()
    internal val assistant = settings?.let { MusicAssistant(it.endpoint) }
    private val finder = assistant?.let { NewSongs(ctx, this, it, scope) }
    internal val players = settings?.let { Players(assistant!!, it, ctx.streamingSecret, PLAYERS) }

    /** A song in use, from the moment somebody asks for it. */
    private class Playing(val song: ServiceSong, val player: Players.Player, val open: Deferred<OpenSong>) {
        private val asked = System.nanoTime()
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        val used get() = if (open.isCompleted && open.getCompletionExceptionOrNull() == null) open.getCompleted().used else asked
    }
    private val playing = LinkedHashMap<String, Playing>()
    private val opening = Mutex()
    @Volatile private var quietUntil = System.nanoTime()

    /** Signs on at Music Assistant. It fetches the players' descriptions at once, so this server has to be listening. */
    fun start() {
        val players = players ?: return
        scope.launch {
            // Ahead of the first song, and again every minute: either side may have started anew.
            var said = ""
            while (isActive) {
                val now = try { players.signOn(); "${players.ready.size} players signed on" } catch (error: MusicAssistantFailure) { "not signed on: ${error.message}" }
                if (now != said) log.info(now)
                said = now
                delay(60_000)
            }
        }
    }

    /** Forgets songs nobody played or was offered for [KEEP_MILLIS]; until then a saved queue still finds them. */
    internal fun forget(now: Long = System.currentTimeMillis()) = ctx.db.write {
        val before = now - KEEP_MILLIS
        execute("DELETE FROM service_pick WHERE retired<?", before)
        execute("DELETE FROM service_song WHERE MAX(created,COALESCE(played,0))<? AND id NOT IN (SELECT song_id FROM service_pick)", before)
    }

    init {
        if (settings != null) scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { forget() }.onFailure { log.warn("old songs were not forgotten: {}", it.message) }
                delay(86_400_000)
            }
        }
        if (settings != null) scope.launch {
            while (isActive) {
                delay(15_000)
                runCatching { opening.withLock { playing.values.filter { System.nanoTime() - it.used > IDLE_NANOS }.forEach { close(it) } } }
            }
        }
    }

    // ---- the table -----------------------------------------------------------------------------

    fun isId(id: String) = id.startsWith(PREFIX)

    fun find(userId: String, id: String): ServiceSong? = byId(userId, listOf(id))[id]

    fun byId(userId: String, ids: List<String>): Map<String, ServiceSong> = ids.filter(::isId).distinct().chunked(500).flatMap { chunk ->
        ctx.db.read { query("SELECT * FROM service_song WHERE user_id=? AND id IN (${chunk.joinToString(",") { "?" }})", userId, *chunk.toTypedArray(), map = ::song) }
    }.associateBy { it.id }

    private fun song(row: Db.Row) = ServiceSong(
        row.string("id"), row.string("user_id"), row.string("service"), row.string("uri"), row.string("title"), row.string("artist"), row.string("album"),
        row.double("seconds"), row.stringOrNull("isrc"), row.stringOrNull("cover"), row.intOrNull("year"), row.bool("explicit"), row.doubleOrNull("gain"), row.stringOrNull("source"),
    )

    /** Keeps [song] and answers with its id; the same recording keeps the id it has. */
    internal fun keep(song: ServiceSong): String = ctx.db.write {
        string("SELECT id FROM service_song WHERE user_id=? AND service=? AND uri=?", song.userId, song.service, song.uri) ?: newId().also { id ->
            execute(
                "INSERT INTO service_song(id,user_id,service,uri,title,artist,album,seconds,isrc,cover,year,explicit,gain,source,created) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                id, song.userId, song.service, song.uri, song.title, song.artist, song.album, song.seconds, song.isrc, song.cover, song.year, if (song.explicit) 1 else 0, song.gain, song.source, System.currentTimeMillis(),
            )
        }
    }

    /** The song as the apps read any other, with [serviceName] to tell it apart. */
    fun node(song: ServiceSong, elementName: String = "song"): Node = Node(elementName).apply {
        this["id"] = song.id
        this["isDir"] = false
        this["title"] = song.title
        this["album"] = song.album
        this["artist"] = song.artist
        this["year"] = song.year
        this["coverArt"] = song.id
        this["size"] = (song.seconds * BYTES_PER_SECOND).toLong()
        this["contentType"] = "audio/mpeg"
        this["suffix"] = "mp3"
        this["duration"] = song.seconds.toInt()
        this["bitRate"] = BITRATE
        this["type"] = "music"
        this["isVideo"] = false
        this["mediaType"] = "song"
        this["samplingRate"] = 44100
        this["channelCount"] = 2
        this["displayArtist"] = song.artist
        this["explicitStatus"] = if (song.explicit) "explicit" else ""
        song.isrc?.let { strings("isrc", listOf(it)) }
        song.gain?.let { gain -> child("replayGain") { this["trackGain"] = Math.round(gain * 100) / 100.0 } }
        this["dulcetService"] = song.service
    }

    /**
     * Places [offset] until [offset]+[size] of a station that mixes [mine], the library's part of it, with
     * new songs: about every other one. [mine] answers with that many of its first songs. [since] is
     * when the station began; what was found or heard later does not move it.
     */
    fun mix(userId: String, seed: Long, since: Long, offset: Int, size: Int, mine: (Int) -> List<String>): List<String> {
        finder?.refresh(userId)
        // While a service refuses, a station goes on with the library's own songs.
        val found = if (System.nanoTime() < quietUntil) emptyList() else finder?.picks(userId, since).orEmpty()
        if (found.isEmpty()) return mine(offset + size).drop(offset)
        val new = DailyTurn.spread(DailyTurn(seed).order(found, { it.id }, { it.weight }).asSequence(), found.size, 2, { it.artist }).iterator()
        val order = DailyTurn(seed + 1)
        // It opens with a song of the person's own, so nobody waits for a service when they press play.
        val turns = ArrayList<NewSongs.Pick?>(offset + size)
        while (turns.size < offset + size) {
            repeat(order.order(listOf(1, 2), { "${turns.size} $it" }) { if (it == 1) 3.0 else 1.0 }.first()) { turns.add(null) }
            if (new.hasNext()) turns.add(new.next())
        }
        val own = mine(turns.count { it == null }).iterator()
        return turns.mapNotNull { it?.id ?: if (own.hasNext()) own.next() else null }.drop(offset).take(size)
    }

    /** Whether [userId] has enough new songs for a station of nothing else, and one of them for its picture. */
    fun discovery(userId: String, least: Int): String? {
        finder?.refresh(userId)
        return finder?.picks(userId, System.currentTimeMillis()).orEmpty().takeIf { it.size >= least }?.maxBy { it.weight }?.id
    }

    /** Places [offset] until [offset]+[size] of a station of new songs only; [mine] stands in while there are none to play. */
    fun only(userId: String, seed: Long, since: Long, offset: Int, size: Int, mine: (Int) -> List<String>): List<String> {
        finder?.refresh(userId)
        val found = if (System.nanoTime() < quietUntil) emptyList() else finder?.picks(userId, since).orEmpty()
        if (found.isEmpty()) return mine(offset + size).drop(offset)
        return DailyTurn.spread(DailyTurn(seed).order(found, { it.id }, { it.weight }).asSequence(), found.size, 4, { it.artist }).map { it.id }.drop(offset).take(size)
    }

    /** What the stations that are playing were given so far; their songs are looked for while they play. */
    private val given = object : LinkedHashMap<String, ArrayList<String>>(32, 0.75f, true) { override fun removeEldestEntry(eldest: Map.Entry<String, ArrayList<String>>) = size > 200 }

    /**
     * Places [offset] until [offset]+[size] of an artist's or a genre's [station]: about every other song
     * new, as soon as some near [artists] are found. The first page of a station nobody has searched for
     * yet is short, so the app soon asks for the next one.
     */
    fun near(userId: String, station: String, session: String, seed: Long, offset: Int, size: Int, artists: () -> List<TasteArtist>, mine: (Int) -> List<String>): List<String> {
        val finder = finder ?: return mine(offset + size).drop(offset)
        finder.refresh(userId, station, artists = artists)
        val found = if (System.nanoTime() < quietUntil) emptyList() else finder.picks(userId, System.currentTimeMillis(), station)
        val most = if (found.isEmpty() && offset == 0) minOf(size, FIRST) else size
        return synchronized(given) {
            val songs = given.getOrPut("$userId $station $session") { ArrayList() }
            val taken = songs.filterTo(HashSet(), ::isId)
            val new = DailyTurn.spread(DailyTurn(seed).order(found.filter { it.id !in taken }, { it.id }, { it.weight }).asSequence(), found.size, 2, { it.artist }).iterator()
            val order = DailyTurn(seed + 1)
            while (songs.size < offset + most) {
                val before = songs.count { !isId(it) }
                val run = order.order(listOf(1, 2), { "${songs.size} $it" }) { if (it == 1) 3.0 else 1.0 }.first()
                val own = mine(before + run).drop(before)
                songs.addAll(own)
                if (new.hasNext()) songs.add(new.next().id) else if (own.isEmpty()) break
            }
            songs.drop(offset).take(most)
        }
    }

    /** Song elements for [ids] in their order, library songs and service songs side by side. */
    fun nodes(userId: String, ids: List<String>, elementName: String): List<Node> {
        val services = byId(userId, ids)
        if (services.isEmpty()) return ctx.catalog.songsById(userId, ids, elementName)
        val held = ctx.catalog.songsById(userId, ids.filterNot(::isId), elementName).associateBy { it["id"] as String }
        return ids.mapNotNull { id -> services[id]?.let { node(it, elementName) } ?: held[id] }
    }

    /** How much [userId] plays each artist outside this server, by [SongTitles.artist]; empty when nobody told. */
    fun outside(userId: String): Map<String, Double> = ctx.db.read {
        HashMap<String, Double>().also { all -> query("SELECT artist,weight FROM service_taste WHERE user_id=?", userId) { all.merge(SongTitles.artist(it.string("artist")), it.double("weight"), Double::plus) } }
    }

    /** Remembers that [ids] were heard, so they rest for a while before they come again. */
    fun heard(session: Db.Session, userId: String, ids: List<String>, at: Long) = ids.filter(::isId).forEach { id ->
        session.execute("UPDATE service_song SET played=MAX(COALESCE(played,0),?) WHERE id=? AND user_id=?", at, id, userId)
    }

    // ---- sound ---------------------------------------------------------------------------------

    /** The song, opened by the first who asks; whoever asks while it opens waits for the same one. */
    private suspend fun open(song: ServiceSong, ahead: Boolean = false): OpenSong? {
        val it = opening.withLock {
            // Asked for last, so last to be let go.
            val held = playing.remove(song.id)?.takeUnless { it.open.isCancelled }
            (held ?: run {
                val players = players ?: throw SubsonicError.notFound("Song")
                val inUse = playing.values.map { it.player }.toSet()
                val free = players.ready.filter { it !in inUse }
                // Opening ahead takes nobody's place and leaves room for whoever presses play.
                if (ahead && free.size < SPARE) return null
                val player = free.firstOrNull() ?: playing.values.minByOrNull { it.used }.let { longest ->
                    if (longest == null) throw MusicAssistantFailure(0, "no player is signed on")
                    if (System.nanoTime() - longest.used < BUSY_NANOS) throw TranscodeBusyException()
                    close(longest)
                    longest.player
                }
                Playing(song, player, scope.async { start(players, player, song) })
            }).also { playing[song.id] = it }
        }
        return try { it.open.await() } catch (error: Exception) {
            opening.withLock { if (it.open.isCancelled && playing[song.id] === it) playing.remove(song.id) }
            throw error
        }
    }

    /** Lets songs go first: the search for new ones uses the same connection to the service, and a song that starts beside it takes seconds longer. */
    internal suspend fun letPlay() {
        while (opening.withLock { playing.values.any { !it.open.isCompleted } }) delay(500)
        if (opening.withLock { playing.isNotEmpty() }) delay(2_000)
    }

    /** The songs each person's station was last given, in order. */
    private val stations = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    fun remember(userId: String, ids: List<String>, more: Boolean) {
        if (players == null) return
        stations.merge(userId, ids) { before, _ -> if (more) (before + ids).takeLast(200) else ids }
    }

    /** Opens the new songs that come soon after [id] in the person's station, so Next does not wait for a service. */
    fun ahead(userId: String, id: String) {
        val coming = stations[userId]?.let { ids -> ids.drop(ids.indexOf(id).also { if (it < 0) return } + 1).take(NEAR).filter(::isId).take(AHEAD) }.orEmpty()
        if (coming.isEmpty() || System.nanoTime() < quietUntil) return
        scope.launch {
            val songs = byId(userId, coming)
            for (next in coming) try { songs[next]?.let { open(it, ahead = true) } } catch (error: CancellationException) { throw error } catch (error: Exception) {
                log.info("a song could not be opened ahead: {}", error.message)
                break
            }
        }
    }

    private suspend fun start(players: Players, player: Players.Player, song: ServiceSong): OpenSong {
        val asked = System.nanoTime()
        val size = size(song, players.play(player, song.uri).address)
        log.info("{} ready after {} ms", song.service, (System.nanoTime() - asked) / 1_000_000)
        return OpenSong(size, http, scope) { broken ->
            // An address stops working when Music Assistant restarts or has let go of the song.
            player.address?.takeIf { broken == null } ?: players.play(player, song.uri).address
        }
    }

    /**
     * How long the file is. The first answer stands: Music Assistant works the length out anew each
     * time a song is opened, and an app that comes back to one must find the file it left.
     */
    private suspend fun size(song: ServiceSong, address: URI): Long {
        ctx.db.read { single("SELECT size FROM service_song WHERE id=?", song.id) { it.longOrNull("size") } }?.let { return it }
        val response = http.sendAsync(HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(20)).header("Range", "bytes=0-1").build(), HttpResponse.BodyHandlers.discarding()).await()
        val size = response.headers().firstValue("Content-Range").orElse("").substringAfterLast('/').toLongOrNull()
            ?.takeIf { response.statusCode() == 206 && it in 1..MAX_BYTES } ?: throw java.io.IOException("the song has no length")
        ctx.db.write { execute("UPDATE service_song SET size=? WHERE id=?", size, song.id) }
        return size
    }

    private suspend fun close(it: Playing) {
        playing.remove(it.song.id)
        runCatching { it.open.await().close() }
        players?.release(it.player)
    }

    suspend fun serve(call: Call, id: String) {
        val song = find(call.user.id, id) ?: throw SubsonicError.notFound("Song")
        val open = try { open(song)!! } catch (error: MusicAssistantFailure) {
            log.warn("a song did not start: {}", error.message)
            // Its one stream is taken by another song that is still arriving.
            if (error.status == 409) throw TranscodeBusyException()
            quietUntil = System.nanoTime() + QUIET_NANOS
            throw SubsonicError.notFound("Song")
        }
        ahead(call.user.id, id)
        val range = call.ktor.request.headers[HttpHeaders.Range]?.let { parseRange(it, open.size) }
        val headers = call.ktor.response.headers
        headers.append(HttpHeaders.AcceptRanges, "bytes")
        headers.append(HttpHeaders.CacheControl, "private, no-store")
        if (range != null && range.first < 0) {
            headers.append(HttpHeaders.ContentRange, "bytes */${open.size}")
            call.ktor.respond(HttpStatusCode.RequestedRangeNotSatisfiable, "")
            return
        }
        val start = range?.first ?: 0
        val end = range?.last ?: (open.size - 1)
        if (range != null) headers.append(HttpHeaders.ContentRange, "bytes $start-$end/${open.size}")
        // Before the headers go out, so a song that never comes is an error and not half an answer.
        val first = open.read(start, minOf(PART.toLong(), end - start + 1).toInt())
        call.ktor.respond(object : OutgoingContent.WriteChannelContent() {
            override val contentType = ContentType.parse("audio/mpeg")
            override val contentLength = end - start + 1
            override val status = if (range == null) HttpStatusCode.OK else HttpStatusCode.PartialContent
            override suspend fun writeTo(channel: ByteWriteChannel) {
                var bytes = first
                var position = start
                while (true) {
                    channel.writeFully(bytes, 0, bytes.size)
                    channel.flush()
                    position += bytes.size
                    if (position > end) break
                    bytes = open.read(position, minOf(PART.toLong(), end - position + 1).toInt())
                }
            }
        })
    }

    // ---- covers --------------------------------------------------------------------------------

    private val covers = object : LinkedHashMap<String, Image>(32, 0.75f, true) { override fun removeEldestEntry(eldest: Map.Entry<String, Image>) = size > 40 }

    suspend fun cover(userId: String, id: String, size: Int?): Image? {
        val url = find(userId, id)?.cover ?: return null
        val original = synchronized(covers) { covers[url] } ?: run {
            val response = http.sendAsync(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofByteArray()).await()
            if (response.statusCode() != 200 || response.body().size > 10_000_000) return null
            Image(response.body(), com.legitimateapps.dulcet.server.media.Artwork.sniff(response.body())).also { synchronized(covers) { covers[url] = it } }
        }
        return if (size == null || size <= 0) original else ctx.artwork.sized("service:$url", original, size)
    }

    override fun close() { scope.cancel() }

    companion object {
        const val PREFIX = "svc-"
        const val BITRATE = 320
        private const val PLAYERS = 8
        private const val PART = 32 * 1024
        private const val BYTES_PER_SECOND = 40_000
        private const val MAX_BYTES = 200_000_000L
        /** A song nobody reads any more is gone after this long; a paused one is fetched again from where it stopped. */
        private const val IDLE_NANOS = 600_000_000_000L
        private const val AHEAD = 2
        private const val FIRST = 5
        private const val KEEP_MILLIS = 90L * 86_400_000
        private const val NEAR = 5
        private const val SPARE = 3
        private const val QUIET_NANOS = 600_000_000_000L
        private const val BUSY_NANOS = 20_000_000_000L
        private fun newId() = PREFIX + UUID.randomUUID().toString().replace("-", "")

        fun install(session: Db.Session) = with(session) {
            execute("""CREATE TABLE IF NOT EXISTS service_song(
                id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE, service TEXT NOT NULL, uri TEXT NOT NULL,
                title TEXT NOT NULL, artist TEXT NOT NULL, album TEXT NOT NULL, seconds REAL NOT NULL, isrc TEXT, cover TEXT, year INTEGER,
                explicit INTEGER NOT NULL DEFAULT 0, gain REAL, source TEXT, size INTEGER, created INTEGER NOT NULL, played INTEGER, UNIQUE(user_id, service, uri))""")
            NewSongs.install(this)
        }
    }
}
