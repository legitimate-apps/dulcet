package com.legitimateapps.dulcet.server.streaming

import com.legitimateapps.dulcet.server.discover.SongTitles
import com.legitimateapps.dulcet.server.DailyTurn
import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.USER_AGENT
import com.legitimateapps.dulcet.server.api.Call
import com.legitimateapps.dulcet.server.api.Node
import com.legitimateapps.dulcet.server.api.SubsonicError
import com.legitimateapps.dulcet.server.api.parseRange
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.discover.CoverArtClient
import com.legitimateapps.dulcet.server.discover.PinnedImageHttp
import com.legitimateapps.dulcet.server.media.Artwork
import com.legitimateapps.dulcet.server.media.Image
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.UUID

/** What a log may say of [error]: of our own failures the text, of all others only what kind they are. */
internal fun reason(error: Throwable): String = error.message.takeIf { error is MusicAssistantFailure || error is SongFailure } ?: error.javaClass.simpleName

/** A song the server does not have, which a connected streaming service can play for [userId]. */
class ServiceSong(
    val id: String, val userId: String, val service: String, val uri: String, val title: String, val artist: String, val album: String,
    val seconds: Double, val isrc: String?, val cover: String?, val year: Int?, val explicit: Boolean, val gain: Double?,
    /** Its id in the catalogue it was found through. */
    val source: String? = null,
) {
    /** The connection it comes from, by its name at Music Assistant. */
    val instance get() = uri.substringBefore("://")
    internal val recording get() = isrc?.takeIf { it.isNotBlank() }?.uppercase() ?: "$service:${uri.substringAfter("://")}"
}

/**
 * Songs from streaming services. They have a table and ids of their own, so search, counts, sync and
 * everything else that reads the library never meets one. An id names one person's song: nobody else
 * can play it or ask about it.
 *
 * A song's sound passes through while it plays (see [OpenSong]). It cannot be downloaded.
 */
class ServiceSongs(private val ctx: ServerContext, private val settings: MusicAssistantSettings?) : AutoCloseable {
    private val log = LoggerFactory.getLogger("dulcet-streaming")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build()
    internal val assistant = settings?.let { MusicAssistant(it.url, it.apiKey) }
    /** Which services each person has connected; null where Music Assistant is not set up. */
    val services = settings?.let { StreamingServices(ctx, it, assistant!!, scope) }
    private val finder = services?.let { NewSongs(ctx, this, it, scope) }
    private val lookup = services?.let { SongLook(ctx, this, it, finder!!, scope) }
    internal val players = settings?.let { Players(assistant!!, it, ctx.streamingSecret, PLAYERS, scope, ctx.config.port) }

    /** A song in use, from the moment somebody asks for it. */
    private class Playing(val song: ServiceSong, val player: Players.Player) {
        lateinit var open: Deferred<OpenSong>
        private var readers = 0
        private var left = System.nanoTime()
        @Synchronized fun enter() { readers++ }
        @Synchronized fun leave() { if (--readers == 0) left = System.nanoTime() }
        @Synchronized fun idle(now: Long) = if (readers == 0) now - left else -1L
        private var sound: OpenSong? = null
        private var stopped = false
        val broken @Synchronized get() = stopped || open.isCancelled || sound?.failed == true
        @Synchronized fun plays(it: OpenSong) = sound === it
        @Synchronized fun opened(it: OpenSong): OpenSong { sound = it; if (stopped) it.close(); return it }
        /** Ends the sound, at once also while it is still being opened. */
        @Synchronized fun stop() { stopped = true; open.cancel(); sound?.close() }
    }
    private class Reader(val playing: Playing, val sound: OpenSong) : AutoCloseable {
        override fun close() = playing.leave()
    }
    private val playing = LinkedHashMap<String, Playing>()
    private val opening = Mutex()
    /** Players that Music Assistant is being told to clear; the next song would be cleared with them. */
    private val leaving = java.util.concurrent.ConcurrentHashMap.newKeySet<Players.Player>()

    /** Whether [userId] gets songs from a service. */
    private fun connected(userId: String) = services?.of(userId)?.any { it.working } == true
    /** Whether [userId]'s stations also get songs the library doesn't have. */
    fun brings(userId: String) = finder != null && connected(userId)

    /** Looks for songs somebody has in front of them at the services they connected. */
    internal suspend fun look(userId: String, asked: List<AskedSong>, album: AskedAlbum? = null): SongLook.Answer =
        lookup?.let { if (album != null) it.look(userId, album, asked) else it.look(userId, asked) } ?: SongLook.Answer(emptyList(), emptyList(), asked.map { it.key })
    /** Whether a single account uses what belongs to nobody at Music Assistant, so that what was played there was played by them. */
    internal val onlyOne = settings?.users?.size == 1

    private data class Connection(val user: String, val instance: String)
    private val ServiceSong.connection get() = Connection(userId, instance)
    private val quietUntil = java.util.concurrent.ConcurrentHashMap<Connection, Long>()
    private val failures = java.util.concurrent.ConcurrentHashMap<Connection, Pair<String, Long>>()
    private val retries = java.util.concurrent.ConcurrentHashMap<Pair<Connection, String>, Long>()

    /** False once its sign-in is needed again; its songs still say so when somebody taps them. */
    internal fun works(userId: String, instance: String) = services!!.of(userId).any { it.instance == instance && it.working }

    internal fun quiet(userId: String, instance: String) = !works(userId, instance) ||
        quietUntil[Connection(userId, instance)]?.let { it > System.nanoTime() } == true

    private fun quiet(userId: String) = services!!.of(userId).all { quiet(userId, it.instance) }

    private fun retry(song: ServiceSong): Boolean {
        val now = System.nanoTime()
        val key = song.connection to song.id
        var first = false
        retries.compute(key) { _, previous ->
            if (previous != null && previous > now) previous else (now + QUIET_NANOS).also { first = true }
        }
        return first
    }

    /** Signs on at Music Assistant. It fetches the players' descriptions at once, so this server has to be listening. */
    fun start() {
        val players = players ?: return
        services!!.changed = { userId ->
            val there = services.of(userId).filter { it.working }.map { it.instance }
            fun gone(key: Connection) = key.user == userId && key.instance !in there
            quietUntil.keys.removeIf(::gone)
            failures.keys.removeIf(::gone)
            retries.keys.removeIf { gone(it.first) }
            finder!!.again(userId); lookup!!.forget(userId)
        }
        scope.launch {
            var said = ""
            while (isActive) {
                val trouble = try { services.look(); "" } catch (error: CancellationException) { throw error } catch (error: Exception) { reason(error) }
                if (trouble != said && trouble != "") log.warn("the services were not read: {}", trouble)
                said = trouble
                delay(if (trouble == "") LOOK_MILLIS else AGAIN_MILLIS)
            }
        }
        scope.launch {
            // Ahead of the first song, and again every minute: either side may have started anew.
            var said = ""
            while (isActive) {
                var signedOn = false
                val now = try { services.begin(); players.signOn(); signedOn = true; "${players.ready.size} players signed on" } catch (error: CancellationException) { throw error } catch (error: Exception) { "not signed on: ${reason(error)}" }
                if (now != said) log.info(now)
                said = now
                delay(if (signedOn) LOOK_MILLIS else AGAIN_MILLIS)
            }
        }
    }

    /** Forgets songs nobody played or was offered for [KEEP_MILLIS]; until then a saved queue still finds them. */
    internal fun forget(now: Long = System.currentTimeMillis()) = ctx.db.write {
        val before = now - KEEP_MILLIS
        execute("DELETE FROM service_pick WHERE retired<? OR seen<?", before, before)
        execute("DELETE FROM service_order WHERE at<?", before)
        execute("DELETE FROM service_song WHERE MAX(created,COALESCE(played,0))<? AND id NOT IN (SELECT song_id FROM service_pick)", before)
    }

    init {
        if (settings != null) scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { forget() }.onFailure { log.warn("old songs were not forgotten: {}", reason(it)) }
                delay(86_400_000)
            }
        }
        if (settings != null) scope.launch {
            while (isActive) {
                delay(5_000)
                expire()
                val now = System.nanoTime()
                quietUntil.values.removeIf { it <= now }
                failures.values.removeIf { it.second <= now }
                retries.values.removeIf { it <= now }
            }
        }
    }

    internal suspend fun expire(now: Long = System.nanoTime()) = opening.withLock {
        playing.values.filter { it.idle(now) >= IDLE_NANOS }.forEach(::close)
    }

    // ---- the table -----------------------------------------------------------------------------

    fun isId(id: String) = id.startsWith(PREFIX)

    fun find(userId: String, id: String): ServiceSong? = byId(userId, listOf(id))[id]

    /** Those of [ids] that are [userId]'s songs; none once the account no longer gets any. */
    fun byId(userId: String, ids: List<String>): Map<String, ServiceSong> = ids.filter(::isId).distinct().takeIf { it.isNotEmpty() && !services?.of(userId).isNullOrEmpty() }.orEmpty().chunked(500).flatMap { chunk ->
        ctx.db.read { query("SELECT * FROM service_song WHERE user_id=? AND id IN (${chunk.joinToString(",") { "?" }})", userId, *chunk.toTypedArray(), map = ::song) }
    }.filter { song -> services!!.of(userId).any { it.instance == song.instance } }.associateBy { it.id }

    private fun song(row: Db.Row) = ServiceSong(
        row.string("id"), row.string("user_id"), row.string("service"), row.string("uri"), row.string("title"), row.string("artist"), row.string("album"),
        row.double("seconds"), row.stringOrNull("isrc"), row.stringOrNull("cover"), row.intOrNull("year"), row.bool("explicit"), row.doubleOrNull("gain"), row.stringOrNull("source"),
    )

    /** Keeps [song] and answers with its id; the same recording keeps the id it has, and gets a cover if it had none. */
    internal fun keep(song: ServiceSong): String = ctx.db.write {
        string("SELECT id FROM service_song WHERE user_id=? AND service=? AND uri=?", song.userId, song.service, song.uri)?.also { id ->
            if (song.cover != null) execute("UPDATE service_song SET cover=?,title=?,artist=?,album=? WHERE id=? AND cover IS NULL", song.cover, song.title, song.artist, song.album, id)
        } ?: newId().also { id ->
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
        this["dulcetMayPreload"] = song.service !in WAIT_FOR_PLAY
    }

    /** One of [userId]'s new songs for Discovery's picture, or null while there are too few to begin with and more are looked for. It has the library's between them where they are few. */
    fun discovery(userId: String): String? {
        if (finder == null || !connected(userId)) return null
        finder.refresh(userId)
        val searching = finder.searching(userId, "")
        return finder.picks(userId).takeIf { it.size >= DISCOVERY_FIRST || !searching }?.maxByOrNull { it.weight }?.id
    }

    /** What each station was given so far. An order once given out stays as it is, whatever is found, heard or forgotten later. */
    private val orders = object : LinkedHashMap<List<String>, ArrayList<String>>(32, 0.75f, true) { override fun removeEldestEntry(eldest: Map.Entry<List<String>, ArrayList<String>>) = size > 200 }

    private fun order(key: List<String>): ArrayList<String> = synchronized(orders) { orders[key] }
        ?: ctx.db.read { string("SELECT songs FROM service_order WHERE user_id=? AND station=? AND session=?", *key.toTypedArray()) }.orEmpty().split(' ').filterTo(ArrayList(), String::isNotEmpty)
            .let { read -> synchronized(orders) { orders.getOrPut(key) { read } } }

    /**
     * Places [offset] until [offset]+[size] of a [station] that also has new songs: about every other
     * one, or all of them in Discovery. [mine] answers with that many of the library's first songs for
     * it, [artists] with those an artist's or a genre's station is about. It opens with a song of the
     * library's, so nobody waits for a service when they press play. As long as a station's first new
     * songs are still being looked for its pages are short, a single song where the first page is out and
     * none is found yet, so the app soon asks for the next and the new ones come right after what it has. While there
     * are too few new songs to have, Discovery too goes on with the library's between them.
     */
    fun station(userId: String, station: String, session: String, seed: Long, offset: Int, size: Int, artists: () -> List<TasteArtist>, mine: (Int) -> List<String>): List<String> {
        if (finder == null || !connected(userId)) return mine(offset + size).drop(offset)
        val all = station == "discovery"
        val pool = pool(station)
        if (pool.isEmpty()) finder.refresh(userId) else finder.refresh(userId, pool, artists = artists)
        val key = listOf(userId, station, session)
        val songs = order(key)
        return synchronized(songs) {
            // Keep the places already played, but refill the rest if a connection went away.
            if (songs.size > offset) {
                val next = songs.subList(offset, songs.size)
                val there = byId(userId, next)
                next.removeAll { id -> isId(id) && there[id]?.let { works(userId, it.instance) } != true }
            }
            if (songs.size < offset + size) {
                val quiet = quiet(userId)
                val found = if (quiet) emptyList() else finder.picks(userId, pool)
                val end = offset + if (!quiet && found.size < size && finder.searching(userId, pool)) minOf(size, if (offset == 0 || found.isNotEmpty()) FIRST else 1) else size
                val by = found.associate { it.id to it.artist }
                val given = songs.filterTo(HashSet(), ::isId)
                val lately = songs.takeLast(8).mapNotNullTo(HashSet(), by::get)
                // Whoever has just connected a service while a station plays hears first what they were shown.
                if (songs.isEmpty() && System.currentTimeMillis() - (services?.changedAt(userId) ?: 0) < JUST_NOW_MILLIS) found.maxByOrNull { it.weight }?.let { songs.add(it.id); given.add(it.id) }
                val fresh = found.filter { it.id !in given }
                val new = DailyTurn.spread(DailyTurn(seed).order(fresh, { it.id }, { it.weight }).asSequence(), found.size, if (all) 4 else 2, { it.artist })
                    .partition { it.artist !in lately }.let { (first, later) -> first + later }.iterator()
                val held = songs.size - given.size
                val played = songs.toHashSet()
                // Discovery never ends: when too few new ones are left to fill the page, they share it with the library's.
                val own = if (all && fresh.size >= end - songs.size) emptyList<String>().iterator() else mine(held + end - songs.size).let { all ->
                    // What was played meanwhile can have moved the order a little; no song comes twice for it.
                    all.filter { it !in played }.takeIf { it.size >= end - songs.size } ?: all.drop(held)
                }.iterator()
                val order = DailyTurn(seed + 1)
                while (songs.size < end) {
                    val before = songs.size
                    if (own.hasNext()) repeat(order.order(listOf(1, 2), { "${songs.size} $it" }) { if (it == 1) 3.0 else 1.0 }.first()) { if (own.hasNext()) songs.add(own.next()) }
                    if (new.hasNext()) songs.add(new.next().id)
                    if (songs.size == before) break
                }
                val text = songs.take(ORDER).joinToString(" ")
                ctx.db.later(key) { execute("INSERT INTO service_order(user_id,station,session,songs,at) VALUES(?,?,?,?,?) ON CONFLICT(user_id,station,session) DO UPDATE SET songs=excluded.songs,at=excluded.at", *key.toTypedArray(), text, System.currentTimeMillis())
                    execute("DELETE FROM service_order WHERE user_id=? AND rowid NOT IN (SELECT rowid FROM service_order WHERE user_id=? ORDER BY at DESC LIMIT 50)", userId, userId) }
            }
            songs.drop(offset).take(size)
        }
    }

    /** Where the new songs of a [station] are kept: the person's own two share theirs. */
    private fun pool(station: String) = if (station == "you" || station == "discovery") "" else station

    /**
     * Gives the search for a [station]'s first new songs a moment to find one. For the pages after the
     * first, which the app asks for at once while it has songs left to play: without the moment they
     * would be the library's alone, and the first new song of a new station an hour away.
     */
    suspend fun awaitFirst(userId: String, station: String) {
        val finder = finder ?: return
        if (!connected(userId) || quiet(userId)) return
        withTimeoutOrNull(FIRST_MILLIS) { while (finder.searching(userId, pool(station)) && finder.picks(userId, pool(station)).isEmpty()) delay(FIRST_LOOK_MILLIS) }
    }

    class Shown(val id: String, val title: String, val artist: String)

    /**
     * Up to three songs that [station] has beside the library's: with a service connected the ones it can
     * play by now, else what it would find. A search that has just begun gets a moment.
     */
    suspend fun shown(userId: String, station: String, artists: () -> List<TasteArtist>): List<Shown> {
        val finder = finder ?: return emptyList()
        if (!connected(userId)) return withTimeoutOrNull(FIRST_MILLIS) { finder.finds(userId, pool(station), artists) }.orEmpty().map { Shown(it.id, it.row.title, it.row.artist) }
        // Whoever asks has this station on, most likely since before the service was connected: its own search starts now, not with its next page.
        val pool = pool(station)
        if (pool.isEmpty()) finder.refresh(userId) else finder.refresh(userId, pool, artists = artists)
        withTimeoutOrNull(FIRST_MILLIS) { while (finder.picks(userId, pool).isEmpty()) delay(FIRST_LOOK_MILLIS) }
        val picks = finder.picks(userId, pool).sortedByDescending { it.weight }.take(3).map { it.id }
        val songs = byId(userId, picks)
        return picks.mapNotNull(songs::get).map { Shown(it.id, it.title, it.artist) }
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

    /** How much [userId] plays songs of this library outside this server, by their ids here. */
    fun lovedOutside(userId: String): Map<String, Double> = ctx.db.read { query("SELECT song_id,weight FROM service_loved WHERE user_id=?", userId) { it.string("song_id") to it.double("weight") } }.toMap()

    /** Remembers that [ids] were heard, so they rest for a while before they come again. */
    fun heard(session: Db.Session, userId: String, ids: List<String>, at: Long) = ids.filter(::isId).forEach { id ->
        session.execute("UPDATE service_song SET played=MAX(COALESCE(played,0),?) WHERE id=? AND user_id=?", at, id, userId)
    }

    // ---- sound ---------------------------------------------------------------------------------

    /** The song, opened by the first who asks; whoever asks while it opens waits for the same one. */
    private suspend fun open(song: ServiceSong, ahead: Boolean): Reader? {
        if (ahead && (song.service in WAIT_FOR_PLAY || quiet(song.userId, song.instance))) return null
        val it = opening.withLock {
            // A song keeps its id when a new connection takes the old one's place.
            val held = playing[song.id]?.let { held ->
                if (!held.broken && held.song.uri == song.uri && held.song.userId == song.userId) held
                else if (ahead) return null else null.also { close(held) }
            }
            (held ?: run {
                val players = players ?: throw SubsonicError.notFound("Song")
                if (players.ready.isEmpty()) throw MusicAssistantFailure(0, "no player is signed on")
                val inUse = playing.values.map { it.player }.toSet() + leaving
                val free = players.ready.filter { it !in inUse }
                // Opening ahead takes nobody's place and leaves room for whoever presses play.
                if (ahead && free.size < SPARE) return null
                val player = free.firstOrNull() ?: run {
                    // One whose song is still opening is never taken: that song's address could arrive for the next.
                    val now = System.nanoTime()
                    val longest = playing.values.filter { it.open.isCompleted }.maxByOrNull { it.idle(now) }
                    if (longest == null || longest.idle(now) < BUSY_NANOS) throw busy(song)
                    playing.remove(longest.song.id)
                    longest.stop()
                    longest.player
                }
                Playing(song, player).also { new -> new.open = scope.async { new.opened(start(players, player, song)) } }
            }).also { playing[song.id] = it; it.enter() }
        }
        return try { Reader(it, it.open.await()) } catch (error: Throwable) {
            it.leave()
            if (error is CancellationException && !currentCoroutineContext().isActive) throw error
            opening.withLock { if (playing[song.id] === it) close(it) }
            if (error is CancellationException) throw busy(song)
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
        val station = stations[userId] ?: return
        val place = station.indexOf(id).also { if (it < 0) return }
        val coming = station.drop(place + 1).take(NEAR).filter(::isId).take(AHEAD)
        if (coming.isEmpty() || quiet(userId)) return
        scope.launch {
            val songs = byId(userId, coming)
            for (next in coming) try { songs[next]?.let { open(it, ahead = true)?.close() } } catch (error: CancellationException) { throw error } catch (error: Exception) {
                log.debug("a song could not be opened ahead: {}", reason(error))
            }
        }
    }

    private class MissingSong : SongFailure("the service has no such song")
    private class SignedOut : SongFailure("its account is switched off or needs a new sign-in")

    /** An administrator can give a connection to somebody else without changing its instance. */
    private suspend fun checkAccount(song: ServiceSong) {
        val source = services!!.of(song.userId).firstOrNull { it.instance == song.instance } ?: throw OtherAccount()
        val config = assistant!!.call("config/providers/get") { put("instance_id", song.instance) } as? JsonObject ?: throw SongFailure("no connection")
        val status = config.text("status")
        if (config.text("enabled") != "true" || status == "auth_required") throw SignedOut()
        if (status != null && status != "loaded" || (config["last_error"] ?: JsonNull) != JsonNull) throw SongFailure("the service is not ready")
        val owner = (config["access"] as? JsonObject)?.text("owner")
        if (source.own) {
            if (owner == null || owner != (services.ask(song.userId, "auth/me") as? JsonObject)?.text("user_id")) throw OtherAccount()
        } else if (!source.nobodys || owner != null) throw OtherAccount()
    }

    private suspend fun start(players: Players, player: Players.Player, song: ServiceSong): OpenSong {
        val asked = System.nanoTime()
        suspend fun prove() {
            // An instance URI is a preference. Even a later range can be served by a substitute.
            if (players.source(player) != song.instance) {
                players.release(player)
                throw OtherAccount()
            }
        }
        // As the person it is for, so it comes from their account.
        suspend fun play() = players.play(player, song.uri) { command, timeout, arguments ->
            checkAccount(song)
            try { services!!.ask(song.userId, command, timeout, arguments) } catch (error: MusicAssistantFailure) {
                // A player that went away also gets a 404. Players knows how to find it again.
                if (error.status == 404 && !error.details.startsWith("Queue ") && !error.details.startsWith("Player ")) throw MissingSong()
                throw error
            }
        }.address.also { prove() }
        val first = play()
        val size = size(song, first, ::prove)
        var address: URI? = first
        log.debug("{} ready after {} ms", song.service, (System.nanoTime() - asked) / 1_000_000)
        return OpenSong(size, http, scope, ::prove) { broken ->
            // An address stops working when Music Assistant restarts or has let go of the song.
            if (broken != null) address = null
            address ?: play().also { address = it }
        }
    }

    /**
     * How long the file is. The first answer stands: Music Assistant works the length out anew each
     * time a song is opened, and an app that comes back to one must find the file it left.
     */
    private suspend fun size(song: ServiceSong, address: URI, prove: suspend () -> Unit): Long {
        ctx.db.read { single("SELECT size FROM service_song WHERE id=?", song.id) { it.longOrNull("size") } }?.let { return it }
        val response = http.sendAsync(HttpRequest.newBuilder(address).timeout(Duration.ofSeconds(20)).header("Range", "bytes=0-1").build(), HttpResponse.BodyHandlers.discarding()).await()
        prove()
        val size = response.headers().firstValue("Content-Range").orElse("").substringAfterLast('/').toLongOrNull()
            ?.takeIf { response.statusCode() == 206 && it in 1..MAX_BYTES } ?: throw SongFailure("the song has no length, status ${response.statusCode()}")
        ctx.db.later("size ${song.id}") { execute("UPDATE service_song SET size=? WHERE id=?", size, song.id) }
        return size
    }

    /** Lets go of a song. Music Assistant hears of it afterwards, so nobody waits for its answer. */
    private fun close(it: Playing) {
        playing.remove(it.song.id)
        it.stop()
        leaving.add(it.player)
        scope.launch { try { players?.release(it.player) } finally { leaving.remove(it.player) } }
    }

    private fun busy(song: ServiceSong, retry: Boolean = true) =
        SubsonicError(92, "${ServiceKind.name(song.service)} is busy. Try again shortly.", "service-busy", if (retry) 1L else null)

    private val MusicAssistantFailure.needsSignIn get() = translationKey == "auth_failed" || translationKey == "playback_auth_required"

    private fun temporary(error: Exception) = when (error) {
        is MissingSong, is SignedOut, is OtherAccount -> false
        is java.io.IOException -> true
        is MusicAssistantFailure -> !error.needsSignIn && error.status !in setOf(400, 401, 403, 409)
        else -> false
    }

    private suspend fun failed(song: ServiceSong, error: Exception): Exception {
        if (error !is java.io.IOException && error !is MusicAssistantFailure) return error
        log.warn("a song did not start: {}", reason(error))
        val user = song.userId
        val id = song.id
        val name = ServiceKind.name(song.service)
        fun unavailable(retryAfter: Long? = null) = SubsonicError(91, "$name couldn't play this song. Try again shortly.", "service-unavailable", retryAfter)
        fun account() = SubsonicError(95, "Check your $name account in Streaming Services.", "service-account")
        if (error is MusicAssistantFailure && error.status == 409) {
            if (error.translationKey == "provider_stream_held") {
                return SubsonicError(93, "$name is already playing on another device. Stop it there and try again.", "service-playing-elsewhere")
            }
            if (!retry(song)) return busy(song, retry = false)
            opening.withLock { playing.values.filter { it.song.userId == user && it.song.instance == song.instance && it.song.id != id && it.idle(System.nanoTime()) >= 0 }.forEach(::close) }
            return busy(song)
        }
        if (error is OtherAccount) return account()
        if (temporary(error)) return unavailable(if (retry(song)) 1L else null)
        // A service whose sign-in ended can answer as though each song were missing.
        val now = System.nanoTime()
        val remaining = failures.compute(song.connection) { _, last ->
            if (last != null && last.first != id && last.second > now) null else id to (now + QUIET_NANOS)
        }
        if (remaining == null) {
            if (error !is MissingSong) quietUntil[song.connection] = now + QUIET_NANOS
            scope.launch { try { services?.check(user, song.instance) } catch (error: CancellationException) { throw error } catch (error: Exception) { log.debug("a service was not checked: {}", reason(error)) } }
        }
        return when {
            error is MissingSong -> SubsonicError.notFound("Song")
            error is SignedOut || error is MusicAssistantFailure && error.needsSignIn ->
                SubsonicError(94, "Reconnect $name in Streaming Services.", "service-sign-in")
            error is MusicAssistantFailure && error.status in setOf(401, 403) -> account()
            else -> unavailable()
        }
    }

    suspend fun serve(call: Call, id: String, prefetch: Boolean) {
        val user = call.user.id
        val song = find(user, id) ?: throw SubsonicError.notFound("Song")
        suspend fun begin(retry: Boolean): Reader = try { open(song, prefetch) ?: throw SubsonicError(0, "Wait for playback") } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (prefetch) throw SubsonicError(0, "Wait for playback")
            if (!retry || !temporary(error)) throw failed(song, error)
            delay(500)
            begin(false)
        }
        begin(true).use { send(call, song, it.sound, prefetch) }
    }

    private suspend fun send(call: Call, song: ServiceSong, open: OpenSong, prefetch: Boolean) {
        val user = song.userId
        val id = song.id
        if (!prefetch) ahead(user, id)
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
        val first = try { open.read(start, minOf(PART.toLong(), end - start + 1).toInt()) } catch (error: Exception) {
            if (error !is java.io.IOException && error !is MusicAssistantFailure) throw error
            if (prefetch) throw SubsonicError(0, "Wait for playback")
            opening.withLock { playing[id]?.takeIf { it.plays(open) }?.let(::close) }
            throw failed(song, error)
        }
        failures.remove(song.connection)
        quietUntil.remove(song.connection)
        retries.remove(song.connection to id)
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

    /** Pictures in memory, the latest used, up to [COVERS] bytes. */
    private val covers = object {
        private val held = LinkedHashMap<String, Image>(32, 0.75f, true)
        private var bytes = 0
        @Synchronized operator fun get(key: String) = held[key]
        @Synchronized fun put(key: String, image: Image): Image {
            bytes += image.bytes.size - (held.put(key, image)?.bytes?.size ?: 0)
            val eldest = held.values.iterator()
            while (bytes > COVERS && eldest.hasNext()) { bytes -= eldest.next().bytes.size; eldest.remove() }
            return image
        }
    }

    /** Cover addresses that just failed, kept briefly so repeat requests do not hammer them. */
    private val failedCovers = object {
        private val until = LinkedHashMap<String, Long>(32, 0.75f, true)
        @Synchronized fun active(url: String, now: Long = System.nanoTime()): Boolean {
            val expires = until[url] ?: return false
            if (expires > now) return true
            until.remove(url)
            return false
        }
        @Synchronized fun mark(url: String, now: Long = System.nanoTime()) {
            until[url] = now + COVER_RETRY_NANOS
            if (until.size > MAX_FAILED_COVERS) {
                until.values.removeIf { it <= now }
                val eldest = until.entries.iterator()
                while (until.size > MAX_FAILED_COVERS && eldest.hasNext()) { eldest.next(); eldest.remove() }
            }
        }
    }

    /** Whether [id] is a song that was only shown to [userId], never to be played. */
    fun isShown(userId: String, id: String) = id.startsWith(NewSongs.FIND) && finder?.cover(userId, id) != null

    suspend fun cover(userId: String, id: String, size: Int?): Image? {
        val (exists, url) = if (id.startsWith(NewSongs.FIND)) {
            val found = finder?.cover(userId, id)
            (found != null) to found
        } else {
            val found = find(userId, id)
            (found != null) to found?.cover
        }
        if (!exists) return null
        val original = url?.let { fetchCover(it) } ?: return ctx.artwork.placeholder(size).cachedFor(Artwork.STAND_IN_CACHE_SECONDS)
        if (size == null || size <= 0) return original
        return covers["$size $url"] ?: covers.put("$size $url", withContext(Dispatchers.Default) { ctx.artwork.shrunk(original, size) })
    }

    internal suspend fun fetchCover(url: String): Image? {
        covers[url]?.let { return it }
        if (failedCovers.active(url)) return null
        fun fail(): Image? { failedCovers.mark(url); return null }
        val uri = runCatching { URI(url) }.getOrNull() ?: return fail()
        if (!uri.scheme.equals("https", true) || uri.host == null || uri.rawUserInfo != null || uri.rawFragment != null ||
            (uri.port != -1 && uri.port != 443) || url.length > 8192) return fail()
        val addresses = withContext(Dispatchers.IO) {
            try { CompletableFuture.supplyAsync { InetAddress.getAllByName(uri.host) }.get(5, TimeUnit.SECONDS) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        } ?: return fail()
        if (addresses.isEmpty() || addresses.any { !CoverArtClient.publicAddress(it) }) return fail()
        val response = try {
            PinnedImageHttp.get(uri, addresses.first(), MAX_COVER, USER_AGENT, 15_000L)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { return fail() }
        if (response.status != 200) return fail()
        val contentType = runCatching { CoverArtClient.imageType(response.body) }.getOrNull() ?: return fail()
        return covers.put(url, Image(response.body, contentType))
    }

    override fun close() { scope.cancel() }

    companion object {
        const val PREFIX = "svc-"
        const val BITRATE = 320
        private const val PLAYERS = 8
        private const val PART = 32 * 1024
        private const val BYTES_PER_SECOND = 40_000
        private const val MAX_COVER = 10_000_000
        private const val COVERS = 40_000_000
        private const val COVER_RETRY_NANOS = 60_000_000_000L
        private const val MAX_FAILED_COVERS = 1024
        /** How many songs of a station's order are stored; one that plays longer than a day is ordered anew after a restart. */
        private const val ORDER = 400
        private const val MAX_BYTES = 200_000_000L
        // Both apps retry up to a minute apart, with 15 s to connect. After a longer pause or outage
        // the same id and saved length let a new player serve the next range at the old position.
        private const val IDLE_NANOS = 75_000_000_000L
        // An extra stream can interrupt playback on TIDAL and Spotify or count as a listen on Deezer and Qobuz.
        private val WAIT_FOR_PLAY = setOf("tidal", "spotify", "deezer", "qobuz")
        private const val AHEAD = 2
        private const val FIRST = 5
        /** With this many new songs Discovery opens while more are looked for. */
        private const val DISCOVERY_FIRST = 3
        private const val FIRST_MILLIS = 8_000L
        private const val JUST_NOW_MILLIS = 600_000L
        private const val FIRST_LOOK_MILLIS = 250L
        private const val KEEP_MILLIS = 90L * 86_400_000
        private const val LOOK_MILLIS = 60_000L
        /** After a power cut Music Assistant takes longer to start than this server. */
        private const val AGAIN_MILLIS = 10_000L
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
            execute("""CREATE TABLE IF NOT EXISTS service_order(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE, station TEXT NOT NULL, session TEXT NOT NULL,
                songs TEXT NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(user_id,station,session))""")
            NewSongs.install(this)
            StreamingServices.install(this)
        }
    }
}
