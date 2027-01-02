package com.legitimateapps.dulcet.server.streaming

import com.legitimateapps.dulcet.server.RadioSkips
import com.legitimateapps.dulcet.server.SeasonalAlbums
import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.discover.OpenSongRow
import com.legitimateapps.dulcet.server.discover.SongTitles
import com.legitimateapps.dulcet.server.discover.UpstreamNotFound
import com.legitimateapps.dulcet.server.discover.UpstreamUnavailable
import com.legitimateapps.dulcet.server.media.replayGain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/** One of a person's artists, with how much they play it these days. */
class TasteArtist(val name: String, val weight: Double)

/**
 * Finds the songs Radio brings in: songs the server does not hold, by the artists somebody plays
 * these days and by artists like them. Which artists are alike and what an artist is known for comes
 * from Deezer's open catalogue; the song itself has to be at a service connected for that person.
 *
 * It works ahead of listening, once a day for somebody who uses Radio, and remembers its picks.
 */
internal class NewSongs(private val ctx: ServerContext, private val songs: ServiceSongs, private val services: StreamingServices, private val scope: CoroutineScope) {
    private val log = LoggerFactory.getLogger("dulcet-streaming")
    private val running = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    class Pick(val id: String, val artist: String, val weight: Double)

    /** The songs found for [station] of [userId]: "" is the person's own taste, else the id of an artist or genre station. Those heard lately seldom come again. */
    fun picks(userId: String, station: String = "", now: Long = System.currentTimeMillis()): List<Pick> {
        val skipped = ctx.radioSkips.of(userId, now)
        // An artist whose new songs keep being waved off comes less for some weeks.
        val against = if (skipped.isEmpty()) emptyMap() else ctx.db.read {
            query("SELECT id,artist,played FROM service_song WHERE user_id=?", userId) { Triple(it.string("id"), it.string("artist"), it.longOrNull("played")) }
        }.groupBy { SongTitles.artist(it.second) }.mapValues { (_, songs) -> RadioSkips.artist(songs.mapNotNull { (id) -> skipped[id]?.at }, songs.count { it.third != null }, now) }
        return ctx.db.read {
        query("SELECT s.id,s.artist,p.weight,s.played,s.uri FROM service_pick p JOIN service_song s ON s.id=p.song_id WHERE p.user_id=? AND p.station=? AND p.retired IS NULL ORDER BY s.id", userId, station) {
            if (songs.quiet(userId, it.string("uri").substringBefore("://"))) return@query null
            val rested = it.longOrNull("played")?.let { at -> ((now - at).toDouble() / REST_MILLIS).coerceIn(0.0, 1.0).let { share -> share * share } } ?: 1.0
            val left = skipped[it.string("id")]?.let { one -> RadioSkips.new(one, now) } ?: 1.0
            val liked = against[SongTitles.artist(it.string("artist"))] ?: 1.0
            Pick(it.string("id"), it.string("artist"), it.double("weight") * rested * left * liked)
        }
        }.filterNotNull().filter { it.weight > 0 }
    }

    private val turn = kotlinx.coroutines.sync.Mutex()
    private val quick = kotlinx.coroutines.sync.Semaphore(2)
    /** When each search last ended, also one that found nothing. */
    private val searched = ConcurrentHashMap<String, Long>()
    /** Until when a search that exhausted its retries is left alone. */
    private val resting = ConcurrentHashMap<String, Long>()
    /** Searches to do over as soon as they end: what they look through has changed meanwhile. */
    private val over = ConcurrentHashMap.newKeySet<String>()
    fun searching(userId: String, station: String) = running.containsKey(userId + station)

    /**
     * Looks anew, as after a service was connected, given up or put first. Picks from a connection that
     * is gone stay with another one of the same service, whose songs have the same ids; without one they are over.
     */
    fun again(userId: String) {
        val now = System.currentTimeMillis()
        val sources = services.of(userId)
        val there = sources.mapTo(HashSet()) { it.instance }
        ctx.db.write {
            val gone = query("SELECT DISTINCT s.id,s.uri FROM service_pick p JOIN service_song s ON s.id=p.song_id WHERE p.user_id=? AND p.retired IS NULL", userId) { it.string("id") to it.string("uri") }
                .filter { (_, uri) -> uri.substringBefore("://") !in there }
                .filterNot { (id, uri) ->
                    val service = string("SELECT service FROM service_song WHERE id=?", id)
                    val other = sources.firstOrNull { it.working && it.service == service } ?: return@filterNot false
                    execute("UPDATE OR IGNORE service_song SET uri=? WHERE id=?", other.instance + "://" + uri.substringAfter("://"), id) > 0
                }
            batch("UPDATE service_pick SET retired=? WHERE user_id=? AND song_id=?", gone.map { (id, _) -> listOf(now, userId, id) })
            execute("UPDATE service_pick SET seen=MIN(seen,?) WHERE user_id=?", now - STATION_AGAIN_MILLIS, userId)
        }
        searched.keys.removeIf { it.startsWith(userId) }
        resting.keys.removeIf { it.startsWith(userId) }
        // Whoever connects a service opens Radio next.
        if (sources.none { it.working }) {
            // Nothing it found could be played. Out of the list first, so that a service connected right after starts a search of its own.
            running.keys.filter { it.startsWith(userId) }.forEach { running.remove(it)?.cancel() }
            return
        }
        val on = play(userId)
        scope.launch(Dispatchers.IO) {
            // The app asks at once for the station that is on: its first songs are looked for before those of Your Station.
            if (!on.isNullOrEmpty()) delay(STATION_FIRST_MILLIS)
            if (running.containsKey(userId)) over.add(userId)
            refresh(userId)
        }
    }

    /** Looks for songs again when the last time is a day ago. Returns at once. */
    fun refresh(userId: String, station: String = "", now: Long = System.currentTimeMillis(), artists: () -> List<TasteArtist> = { taste(userId) }) {
        val last = searched[userId + station] ?: ctx.db.read { long("SELECT COALESCE(MAX(seen),0) FROM service_pick WHERE user_id=? AND station=?", userId, station) }
        val key = userId + station
        if (now - last < (if (station.isEmpty()) AGAIN_MILLIS else STATION_AGAIN_MILLIS) || now < (resting[key] ?: 0L) ) return
        val job = scope.launch(Dispatchers.IO, kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                var pause = SETTLE_MILLIS
                while (true) {
                    over.remove(key)
                    try { search(userId, station, artists) } catch (error: CancellationException) { throw error } catch (error: Exception) {
                        searched[key] = 0L // A few early picks may already have a fresh seen time.
                        log.warn("looking for new songs stopped: {}", reason(error))
                        // Music Assistant loads a service anew just after it was connected and answers nobody then.
                        if (pause >= REST_AFTER_FAILURE_MILLIS) {
                            resting[key] = System.currentTimeMillis() + REST_AFTER_FAILURE_MILLIS
                            break
                        }
                        delay(pause)
                        pause *= 2
                        continue
                    }
                    pause = SETTLE_MILLIS
                    searched[key] = System.currentTimeMillis()
                    if (key !in over) break
                }
            } finally { running.remove(key, coroutineContext[kotlinx.coroutines.Job]) }
        }
        if (running.putIfAbsent(key, job) == null) job.start() else job.cancel()
    }

    private suspend fun search(userId: String, station: String, artists: () -> List<TasteArtist>) {
        if (picks(userId, station).isEmpty()) {
            // The whole search takes minutes, and somebody may be waiting: a few songs by their first artists come ahead of it.
            // Beside the whole one of another station, or whoever listens to this one waits for that.
            quick.withPermit { find(userId, station, artists().take(FIRST_SEEDS), first = true) }
            // What the device says of their taste arrives a moment after the connection.
            delay(SETTLE_MILLIS)
        }
        // One after another: they share the services' patience, and the songs that play go first.
        turn.withLock { find(userId, station, artists()) }
    }

    /** A song of the open catalogue that somebody's station would play if they had a service: enough to show, nothing to play. */
    class Find(val row: OpenSongRow) { val id = FIND + row.id }

    /** By person and station. A few hundred rows of text at most, and found again in seconds. */
    private class Held(val songs: List<Find>, val at: Long) { @Volatile var looked = at }
    private val finds = ConcurrentHashMap<Pair<String, String>, Held>()
    private val finding = HashMap<Pair<String, String>, Deferred<List<Find>>>()
    private val previews = kotlinx.coroutines.sync.Semaphore(3)

    /** The cover of a [Find] of [userId]. */
    fun cover(userId: String, find: String) = finds.entries.asSequence().filter { it.key.first == userId }.flatMap { it.value.songs }.firstOrNull { it.id == find }?.row?.cover

    /** Up to three songs, each by another artist, that [station] would play next to those of the library. Asks no service. */
    suspend fun finds(userId: String, station: String, artists: () -> List<TasteArtist>, now: Long = System.currentTimeMillis()): List<Find> {
        val key = userId to station
        fun held() = finds[key]?.takeIf { now - it.at < AGAIN_MILLIS }?.also { it.looked = now }?.songs
        val work = synchronized(finding) {
            held()?.let { return it }
            finding[key] ?: run {
                if (finding.size >= 12) return emptyList()
                val search = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    withTimeoutOrNull(8_000L) {
                        previews.withPermit { preview(userId, station, artists) }
                    }.orEmpty().also { found ->
                        if (found.isNotEmpty()) synchronized(finding) {
                            if (finds.size >= 300) finds.entries.minByOrNull { it.value.looked }?.let { finds.remove(it.key) }
                            finds[key] = Held(found, now)
                        }
                    }
                }
                finding[key] = search
                search.invokeOnCompletion { synchronized(finding) { finding.remove(key, search) } }
                search.start()
                search
            }
        }
        return work.await()
    }

    private suspend fun preview(userId: String, station: String, artists: () -> List<TasteArtist>): List<Find> {
        val taste = (if (station.isEmpty()) taste(userId).ifEmpty { ctx.radio.ownedArtists(userId).sortedWith(compareByDescending<TasteArtist> { it.weight }.thenBy { it.name }) } else artists()).take(FIRST_SEEDS)
        if (taste.isEmpty()) return emptyList()
        return candidates(userId, taste, first = true).first.filter { it.row.cover != null }.sortedByDescending { it.weight }
            .distinctBy { SongTitles.artist(it.row.artist) }.take(SHOWN).map { Find(it.row) }
    }

    /** What somebody was shown before they connected a service is what plays first now that they have. Ahead of the searches, which take minutes. Answers with the station looked at last. */
    private fun play(userId: String): String? {
        val shownHere = finds.keys.filter { it.first == userId }.mapNotNull { key -> finds.remove(key)?.let { key to it } }.sortedByDescending { it.second.looked }
        // The stations looked at last, one after the other: the first is the one somebody most likely has on, and waits for the service.
        scope.launch(Dispatchers.IO) {
            var tries = TRIES
            for ((key, held) in shownHere.take(STATIONS)) {
                do {
                    val found = held.songs.mapNotNull { find ->
                        try { resolve(userId, quietly { ctx.deezer.song(find.row.id) } ?: find.row) } catch (error: CancellationException) { throw error } catch (_: Exception) { null }?.let(songs::keep)?.also { id ->
                            // Seen never: the station's own search is still to come, and decides whether it stays.
                            store(userId, key.second, listOf(id to SHOWN_WEIGHT), 0)
                        }
                    }
                    if (found.isNotEmpty()) break
                    // Music Assistant loads a service anew just after it was connected and answers nobody then.
                    if (tries > 1) delay(SETTLE_MILLIS / 3)
                } while (--tries > 0)
            }
        }
        return shownHere.firstOrNull()?.first?.second
    }

    private class Candidate(val row: OpenSongRow, val home: String, var weight: Double)

    /** The person's artists these days: what they play here, and what is noted in `service_taste` of what they play elsewhere. */
    private fun taste(userId: String): List<TasteArtist> {
        val outside = ctx.db.read { query("SELECT artist,weight FROM service_taste WHERE user_id=?", userId) { TasteArtist(it.string("artist"), it.double("weight")) } }
        val weights = LinkedHashMap<String, TasteArtist>()
        for (list in listOf(outside, ctx.radio.taste(userId))) {
            val strongest = list.maxOfOrNull { it.weight } ?: continue
            for (artist in list) weights.merge(SongTitles.artist(artist.name), TasteArtist(artist.name, artist.weight / strongest)) { a, b -> TasteArtist(a.name, a.weight + b.weight) }
        }
        return weights.values.sortedWith(compareByDescending<TasteArtist> { it.weight }.thenBy { it.name }).take(SEEDS)
    }

    /** A partial catalogue can still yield good picks. Its silence cannot establish that there are none. */
    private class Search { var failure: Exception? = null }

    private suspend fun find(userId: String, station: String, here: List<TasteArtist>, first: Boolean = false) {
        val started = System.nanoTime()
        val search = Search()
        val own = station.isEmpty()
        // Somebody who plays most of their music elsewhere has it in the service's own list of what was played lately.
        // That list is the connection's, so it speaks for a person only when nobody else uses it.
        // What Radio played there itself is in that list too, and Radio is not to learn from its own picks.
        val brought = ctx.db.read { query("SELECT DISTINCT artist FROM service_song WHERE user_id=? AND played IS NOT NULL", userId) { it.string("artist") } }.flatMapTo(HashSet()) { SongTitles.artists(it) + SongTitles.artist(it) }
        val elsewhere = (if (own) playedAtServices(search, userId, services.of(userId).filter { it.working && (it.own || it.nobodys && songs.onlyOne) }.mapTo(HashSet()) { it.instance }) else emptyList()).filter { name -> here.none { SongTitles.artist(it.name) == SongTitles.artist(name) } && SongTitles.artist(name) !in brought }
        val taste = (here + elsewhere.map { TasteArtist(it, (here.firstOrNull()?.weight ?: 1.0) * ELSEWHERE) })
            // Nobody has to have played something before Radio finds them something new.
            .ifEmpty { if (own) ctx.radio.ownedArtists(userId).sortedWith(compareByDescending<TasteArtist> { it.weight }.thenBy { it.name }).take(SEEDS) else emptyList() }
            .let { if (first) it.take(FIRST_SEEDS) else it }
        if (taste.isEmpty()) { search.failure?.let { throw it }; return }
        val (candidates, artists) = candidates(userId, taste, first, search)
        val now = System.currentTimeMillis()
        val kept = ArrayList<Pair<String, Double>>()
        // Found before, and still where the person wants it from: at the service they put first, or found since they last changed them.
        val preferred = services.of(userId).firstOrNull { it.working && !songs.quiet(userId, it.instance) }?.instance
        val known = ctx.db.read { query("SELECT source,id,uri FROM service_song WHERE user_id=? AND source IS NOT NULL AND cover IS NOT NULL AND (created>? OR uri LIKE ?)", userId, services.changedAt(userId), "$preferred://%") {
            if (songs.quiet(userId, it.string("uri").substringBefore("://"))) null else it.string("source") to it.string("id")
        } }.filterNotNull().toMap()
        // The first ones are asked for a few at a time: somebody waits, and not every service has them.
        for (some in candidates.sortedByDescending { it.weight }.take(if (own) CANDIDATES else STATION_CANDIDATES).chunked(if (first) FIRST_AT_ONCE else 1)) {
            songs.letPlay()
            val there = coroutineScope {
                some.map { candidate -> async { known[candidate.row.id] ?: quietly(search) { resolve(userId, quietly { ctx.deezer.song(candidate.row.id) } ?: candidate.row) }?.let(songs::keep) } }.awaitAll()
            }
            for ((candidate, id) in some.zip(there)) {
                kept.add((id ?: continue) to candidate.weight)
                if (kept.size % (if (first) 2 else if (own) 10 else 4) == 0) store(userId, station, kept, now)
            }
            if (first && kept.size >= FIRST_ENOUGH) break
        }
        if (kept.isEmpty()) search.failure?.let { throw it }
        store(userId, station, kept, now)
        if (kept.size >= if (own) ENOUGH else STATION_ENOUGH) {
            ctx.db.write { execute("UPDATE service_pick SET retired=? WHERE user_id=? AND station=? AND seen<? AND retired IS NULL", now, userId, station, now) }
        }
        log.info("found {} new songs by {} artists in {} s", kept.size, artists, (System.nanoTime() - started) / 1_000_000_000)
    }

    /** The songs beside [taste] that the open catalogue knows and the library doesn't have, and among how many artists they were looked for. */
    private suspend fun candidates(userId: String, taste: List<TasteArtist>, first: Boolean, search: Search? = null): Pair<List<Candidate>, Int> {
        val strongest = taste.maxOf { it.weight }
        // How near each artist is to every one of theirs.
        val near = HashMap<String, MutableList<Double>>()
        // Whose artist each one is: that of theirs it is nearest to.
        val home = HashMap<String, Pair<String, Double>>()
        val fans = HashMap<String, Long>()
        val theirs = HashSet<String>()
        for (seed in taste) {
            val weight = sqrt(seed.weight / strongest)
            // "A, B" is one act or two: the whole name first, then the first of them.
            val artist = listOf(seed.name, seed.name.split(", ", " & ").first()).distinct().firstNotNullOfOrNull { name ->
                quietly(search) { ctx.deezer.artists(name).value.filter { SongTitles.artist(it.name) == SongTitles.artist(name) }.maxByOrNull { it.fans } }
            } ?: continue
            near.getOrPut(artist.id) { ArrayList() }.add(weight * OWN)
            home[artist.id] = artist.id to 1.0
            theirs.add(artist.id)
            quietly(search) { ctx.deezer.related(artist.id).value }.orEmpty().forEachIndexed { place, other ->
                val close = weight / (1 + 0.15 * place)
                fans[other.id] = other.fans
                near.getOrPut(other.id) { ArrayList() }.add(close)
                if (close > (home[other.id]?.second ?: 0.0)) home[other.id] = artist.id to close
            }
        }
        // The nearest decides and the others add a little: a few artists of one scene must not fill the station with it.
        val fits = near.mapValues { (_, all) -> all.max() + BESIDE * (all.sum() - all.max()) }
            .mapValues { (id, fit) -> if (id in theirs) fit else fit * unknown(fans[id] ?: 0L) }
        val held = held(userId)
        val candidates = ArrayList<Candidate>()
        for ((id, fit) in fits.entries.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key }).take(if (first) FIRST_ARTISTS else ARTISTS)) {
            quietly(search) { ctx.deezer.top(id).value }.orEmpty().asSequence()
                .filter { fresh(it, held) }.distinctBy { SongTitles.work(it.title) }.take(if (first) FIRST_PER_ARTIST else PER_ARTIST)
                .forEachIndexed { place, row -> candidates.add(Candidate(row, home.getValue(id).first, fit * surprise(row.rank) / (1 + 0.25 * place))) }
        }
        // One of their artists has no more than its share, or the one with the most songs around it fills the station.
        val shares = candidates.groupBy { it.home }.mapValues { (_, all) -> all.sumOf { it.weight } }
        val share = shares.values.average()
        for (candidate in candidates) candidate.weight *= sqrt(share / shares.getValue(candidate.home).coerceAtLeast(share / 4))
        return candidates to fits.size
    }

    /** Less for a song the more everybody has heard it, down to nothing: what plays in every shop is no find. */
    private fun surprise(rank: Int) = ((FAMOUS - rank) / FAMOUS_FROM).coerceIn(0.0, 1.0)

    /** Less for an artist the more people follow it: whoever likes this music knows a big act already. */
    private fun unknown(fans: Long) = 1 - 0.85 * ((log10(fans.coerceAtLeast(1).toDouble()) - log10(SMALL)) / (log10(BIG) - log10(SMALL))).coerceIn(0.0, 1.0)

    private suspend fun playedAtServices(search: Search, userId: String, instances: Set<String>): List<String> = if (instances.isEmpty()) emptyList() else quietly(search) { services.ask(userId, "music/recommendations") }.objects()
        .filter { it.text("item_id") == "recently_played" && it.text("provider") in instances }
        .flatMap { row -> quietly(search) { services.ask(userId, "music/recommendations/items") { put("provider", row.text("provider")); put("item_id", "recently_played") } }.objects() }
        .mapNotNull { it["artists"].objects().firstOrNull()?.text("name") }.distinctBy(SongTitles::artist).filter { SongTitles.artist(it) != "various artists" }

    private fun store(userId: String, station: String, kept: List<Pair<String, Double>>, now: Long) = ctx.db.write {
        batch(
            "INSERT INTO service_pick(user_id,station,song_id,weight,seen) VALUES(?,?,?,?,?) ON CONFLICT(user_id,station,song_id) DO UPDATE SET weight=excluded.weight,seen=excluded.seen,retired=NULL",
            kept.map { listOf(userId, station, it.first, it.second, now) },
        )
    }

    /** What the library already has, by artist and title without their notes, however either is spelled. */
    private fun held(userId: String): Set<Pair<String, String>> {
        val songs = ctx.db.read { query("SELECT t.title,t.artist FROM track t WHERE ${ctx.access.catalogPredicate(userId, "track", "t")}") { it.string("title") to it.string("artist") } }
        return songs.flatMapTo(HashSet()) { (title, artist) -> SongTitles.work(title).let { work -> SongTitles.artists(artist).map { it to work } } }
    }

    private fun fresh(row: OpenSongRow, held: Set<Pair<String, String>>) =
        row.seconds in 90..600 && row.rank < FAMOUS && !OTHER_TAKE.containsMatchIn(row.title) && !SeasonalAlbums.isChristmasSong(row.title) && !CHRISTMAS.containsMatchIn(row.title) && SongTitles.artists(row.artist).none { (it to SongTitles.work(row.title)) in held }

    /** The same recording at one of the services of [userId], asked in the order they are in. */
    /** [isMeant]: somebody chose this very song, so film music and Christmas are no reason to leave it out. */
    internal suspend fun resolve(userId: String, row: OpenSongRow, isMeant: Boolean = false): ServiceSong? {
        val sources = services.of(userId).filter { it.working && (isMeant || !songs.quiet(userId, it.instance)) }
        if (sources.isEmpty()) throw MusicAssistantFailure(0, "no service ready")
        return sources.firstAnswer { resolve(userId, row, it, isMeant) }
    }

    /** What the first service that has it says. Fails when none has it and one of them gave no answer: that one may. */
    private suspend fun <T : Any> List<StreamingServices.Source>.firstAnswer(ask: suspend (StreamingServices.Source) -> T?): T? {
        var silent: Exception? = null
        for (source in this) try { ask(source)?.let { return it } } catch (error: CancellationException) { throw error } catch (_: UpstreamNotFound) {} catch (error: Exception) { silent = error }
        silent?.let { throw it }
        return null
    }

    /** The track's id at that connection. Its own address names only the service, and would play from any account there. */
    private fun at(track: JsonObject, source: StreamingServices.Source) =
        track["provider_mappings"].objects().firstOrNull { it.text("provider_instance") == source.instance && it.text("available") != "false" }?.text("item_id")

    private suspend fun resolve(userId: String, row: OpenSongRow, source: StreamingServices.Source, isMeant: Boolean): ServiceSong? {
        val answer = services.ask(userId, "music/search") {
            put("search_query", "${row.artist} ${row.title}"); putJsonArray("media_types") { add("track") }; put("limit", 8); putJsonArray("providers") { add(source.instance) }
        }
        val found = ((answer as? JsonObject)?.get("tracks") as? JsonArray ?: throw MusicAssistantFailure(502, "music/search: no list of tracks")).objects().filter { at(it, source) != null }
        val track = same(found, row) ?: return null
        val album = track["album"] as? JsonObject
        if (!isMeant && CHRISTMAS.containsMatchIn(album?.text("name").orEmpty())) return null
        // Film and game music by one composer is no song to find; a film's album of songs by many artists is.
        // Apple Music often names nobody for such an album, and then it could be either: left out.
        if (!isMeant && SCORE.containsMatchIn(album?.text("name").orEmpty())) {
            val by = album?.get("artists").objects().mapNotNull { it.text("name") }
            if (by.isEmpty() || by.any { SongTitles.sameArtist(it, row.artist) }) return null
        }
        return song(userId, row, track, source)
    }

    /** With what Music Assistant split off it: a live take is no studio one. */
    private fun title(track: JsonObject) = name(track).let { name -> track.text("version")?.trim()?.takeIf { it.isNotEmpty() && !name.contains(it, true) }?.let { "$name ($it)" } ?: name }
    private fun name(track: JsonObject) = track.text("name").orEmpty().replace(UNSEEN, "").trim()
    private fun isrc(track: JsonObject) = (track["external_ids"] as? kotlinx.serialization.json.JsonArray).orEmpty()
        .mapNotNull { it as? kotlinx.serialization.json.JsonArray }.firstOrNull { (it.firstOrNull() as? JsonPrimitive)?.content == "isrc" }?.let { (it[1] as JsonPrimitive).content }
    private fun seconds(track: JsonObject) = (track["duration"] as? JsonPrimitive)?.doubleOrNull ?: 0.0

    private fun same(found: List<JsonObject>, row: OpenSongRow, position: AskedSong? = null): JsonObject? {
        if (row.isrc != null) found.firstOrNull { isrc(it).equals(row.isrc, true) }?.let { return it }
        fun fits(track: JsonObject, key: String, wanted: Int?) =
            wanted == null || (track[key] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }?.let { it == wanted } != false
        val titled = found.filter { track ->
            SongTitles.work(name(track)) == SongTitles.work(row.title) && SongTitles.sameVersion(title(track), row.title) &&
                (position != null || abs(seconds(track) - row.seconds) <= 4) &&
                fits(track, "disc_number", position?.disc) && fits(track, "track_number", position?.track)
        }
        val theirs = titled.filter { track -> track["artists"].objects().any { SongTitles.sameArtist(name(it), row.artist) } }
        if (theirs.isNotEmpty()) return theirs.minByOrNull { if (row.seconds == 0) 0.0 else abs(seconds(it) - row.seconds) }
        if (position?.disc == null || position.track == null || row.seconds <= 0) return null
        return titled.singleOrNull {
            (it["disc_number"] as? JsonPrimitive)?.intOrNull == position.disc &&
                (it["track_number"] as? JsonPrimitive)?.intOrNull == position.track &&
                seconds(it) > 0 && abs(seconds(it) - row.seconds) <= 4
        }
    }

    /** The songs of one album, each at the first service whose edition has it, for each of [rows] its own or null; nothing where no service has the album. */
    internal suspend fun album(userId: String, title: String, artist: String, tracks: Int?, rows: List<AskedSong>): List<ServiceSong?>? {
        val all = arrayOfNulls<ServiceSong>(rows.size)
        val used = HashSet<String>()
        try {
            services.of(userId).filter { it.working }.also { check(it.isNotEmpty()) }.firstAnswer { source ->
                album(userId, title, artist, tracks, rows, source)?.forEachIndexed { n, song -> if (all[n] == null && song != null && used.add(song.recording)) all[n] = song }
                all.takeIf { found -> found.all { it != null } }
            }
        } catch (error: CancellationException) { throw error } catch (error: Exception) {
            // What is there already plays; the others are asked for one by one.
            if (all.all { it == null }) throw error
        }
        return all.asList().takeIf { found -> found.any { it != null } }
    }

    private suspend fun album(userId: String, title: String, artist: String, tracks: Int?, rows: List<AskedSong>, source: StreamingServices.Source): List<ServiceSong?>? {
        val albums = ((services.ask(userId, "music/search") {
            put("search_query", "$artist $title"); putJsonArray("media_types") { add("album") }; put("limit", 8); putJsonArray("providers") { add(source.instance) }
        } as JsonObject).getValue("albums") as JsonArray).objects().filter { album ->
            at(album, source) != null && SongTitles.album(name(album)) == SongTitles.album(title) && album["artists"].objects().any { SongTitles.sameArtist(it.text("name").orEmpty(), artist) }
        }
        // Editions of one name: the one that holds most of what is asked for.
        return albums.take(EDITIONS).firstNotNullOfOrNull { album ->
            val on = (services.ask(userId, "music/albums/album_tracks") { put("item_id", at(album, source)); put("provider_instance_id_or_domain", source.instance) } as JsonArray).objects().filter { at(it, source) != null }
            val remaining = on.toMutableList()
            val matched = rows.map { asked ->
                val row = asked.row()
                same(remaining, row, asked)?.let { track ->
                    remaining.removeAll { at(it, source) == at(track, source) }
                    song(userId, row, track, source, album)
                }
            }
            matched.takeIf { found -> found.any { it != null } && (found.all { it != null } || tracks == null || on.size >= tracks || album === albums.last()) }
        }
    }

    private suspend fun song(userId: String, row: OpenSongRow, track: JsonObject, source: StreamingServices.Source, on: JsonObject? = null): ServiceSong {
        val album = track["album"] as? JsonObject ?: on
        val images = ((track["metadata"] as? JsonObject)?.get("images").objects() + listOfNotNull(track["image"] as? JsonObject, album?.get("image") as? JsonObject) + (on?.get("metadata") as? JsonObject)?.get("images").objects() + listOfNotNull(on?.get("image") as? JsonObject)).mapNotNull { it.text("path") }
        return ServiceSong(
            "", userId, source.service, "${source.instance}://track/${at(track, source)}", title(track), track["artists"].objects().map(::name).filter(String::isNotEmpty).joinToString(", "),
            album?.let(::name).orEmpty(), seconds(track),
            // SoundCloud names no recording, and a request needs one.
            isrc(track) ?: row.isrc, images.firstOrNull { it.startsWith("https://") } ?: row.cover, (album?.get("year") as? JsonPrimitive)?.intOrNull,
            row.explicit, row.preview?.let { quietly { loudness(it) } }?.let(::replayGain), row.id.ifEmpty { null },
        )
    }

    /** How loud a song is, from the half minute of it that anyone may hear. */
    private suspend fun loudness(preview: String): Double? = withContext(Dispatchers.IO) {
        val sound = ctx.deezer.preview(preview) ?: return@withContext null
        val process = ProcessBuilder(ctx.config.ffmpeg, "-hide_banner", "-nostats", "-f", "mp3", "-i", "pipe:0", "-af", "ebur128", "-f", "null", "-").redirectErrorStream(true).start()
        runCatching { process.outputStream.use { it.write(sound) } }
        val said = process.inputStream.bufferedReader().readText()
        process.waitFor()
        INTEGRATED.findAll(said).lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull()
    }

    internal suspend fun <T> quietly(ask: suspend () -> T?): T? = quietly(null, ask)

    private suspend fun <T> quietly(search: Search?, ask: suspend () -> T?): T? = try { ask() } catch (_: UpstreamNotFound) { null } catch (error: UpstreamUnavailable) {
        if (search?.failure is UpstreamUnavailable) throw error
        search?.failure = error
        delay((error.retryAfterMillis ?: 1_000).coerceAtMost(60_000)); null
    } catch (error: MusicAssistantFailure) { if (error.status == 0) throw error; search?.failure = error; null }

    companion object {
        private const val SEEDS = 24
        private const val ARTISTS = 90
        private const val FIRST_SEEDS = 5
        private const val FIRST_ARTISTS = 16
        /** Not every service has the first one. */
        private const val FIRST_PER_ARTIST = 3
        private const val FIRST_ENOUGH = 6
        private const val FIRST_AT_ONCE = 3
        private const val STATION_FIRST_MILLIS = 3_000L
        private const val SETTLE_MILLIS = 10_000L
        const val FIND = "find-"
        private const val SHOWN = 3
        private const val SHOWN_WEIGHT = 2.0
        private const val TRIES = 9
        private const val STATIONS = 3
        private const val EDITIONS = 3
        private const val REST_AFTER_FAILURE_MILLIS = 600_000L
        private const val PER_ARTIST = 4
        private const val CANDIDATES = 260
        private const val ENOUGH = 60
        private const val STATION_CANDIDATES = 60
        private const val STATION_ENOUGH = 15
        private const val STATION_AGAIN_MILLIS = 7 * 86_400_000L
        /** An artist of their own next to one that is like it: the songs of it they do not have. */
        private const val OWN = 0.8
        private const val BESIDE = 0.2
        private const val FAMOUS = 750_000
        private const val SMALL = 50_000.0
        private const val BIG = 2_000_000.0
        private const val FAMOUS_FROM = 350_000.0
        private val CHRISTMAS = Regex("\\b(christmas|xmas|santa|holidays?|noel|yule\\w*|sleigh|mistletoe|jingle|holy night|rudolph|frosty|reindeer|wrapped in red|my favou?rite things)\\b", RegexOption.IGNORE_CASE)
        private const val ELSEWHERE = 0.2
        private const val AGAIN_MILLIS = 20 * 3_600_000L
        private const val REST_MILLIS = 45.0 * 86_400_000
        /** Marks for the direction of writing, which some put around a name at a service. */
        private val UNSEEN = Regex("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]")
        private val SCORE = Regex("\\b(soundtrack|score|motion picture)\\b", RegexOption.IGNORE_CASE)
        private val INTEGRATED = Regex("I:\\s+(-?[0-9.]+) LUFS")
        private val OTHER_TAKE = Regex("\\b(live|remix\\w*|mix|demos?|acoustic|instrumental|karaoke|a ?cappella|unplugged|sessions?|sped up|slowed|nightcore|intro|outro|interlude|skit|commentary|version|edit|reprise|tribute)\\b", RegexOption.IGNORE_CASE)

        fun install(session: Db.Session) = with(session) {
            execute("CREATE TABLE IF NOT EXISTS service_taste(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE, artist TEXT NOT NULL, weight REAL NOT NULL, PRIMARY KEY(user_id,artist))")
            execute("CREATE TABLE IF NOT EXISTS service_loved(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE, song_id TEXT NOT NULL, weight REAL NOT NULL, PRIMARY KEY(user_id,song_id))")
            execute("CREATE TABLE IF NOT EXISTS radio_skip(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE, song_id TEXT NOT NULL, times INTEGER NOT NULL, at INTEGER NOT NULL, PRIMARY KEY(user_id,song_id))")
            // Picks from before there were stations are found again; no release has had them.
            if (string("SELECT 1 FROM sqlite_master WHERE name='service_pick'") != null && string("SELECT 1 FROM pragma_table_info('service_pick') WHERE name='station'") == null) execute("DROP TABLE service_pick")
            execute("""CREATE TABLE IF NOT EXISTS service_pick(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE, station TEXT NOT NULL DEFAULT '',
                song_id TEXT NOT NULL REFERENCES service_song(id) ON DELETE CASCADE, weight REAL NOT NULL, seen INTEGER NOT NULL, retired INTEGER, PRIMARY KEY(user_id,station,song_id))""")
        }
    }
}
