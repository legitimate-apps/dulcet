package com.legitimateapps.dulcet.server.streaming

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.discover.OpenSongRow
import com.legitimateapps.dulcet.server.discover.SongTitles
import com.legitimateapps.dulcet.server.discover.UpstreamNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/** A song as an app shows it. [key] is the app's own, to know it again. */
class AskedSong(val key: String, val artist: String, val title: String, val seconds: Int?, val isrc: String?) {
    companion object {
        fun of(said: JsonObject): AskedSong {
            fun text(name: String) = (said[name] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
            return AskedSong(
                text("key")!!.also { require(it.length <= 300) }, text("artist")!!.also { require(it.length <= 300) }, text("title")!!.also { require(it.length <= 500) },
                (said["seconds"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it in 1.0..86_400.0 }?.roundToInt(), text("isrc")?.takeIf { it.length <= 20 },
            )
        }
    }
}

/** The album an app shows, whose songs are asked for together. */
class AskedAlbum(val title: String, val artist: String, val tracks: Int?) {
    companion object {
        fun of(said: JsonObject): AskedAlbum {
            fun text(name: String) = (said[name] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }!!.also { require(it.length <= 500) }
            return AskedAlbum(text("title"), text("artist"), (said["tracks"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it in 1.0..1_000.0 }?.toInt())
        }
    }
}

/** Finds songs somebody chose, which the library lacks, at the services that person connected. */
internal class SongLook(private val ctx: ServerContext, private val songs: ServiceSongs, private val services: StreamingServices, private val finder: NewSongs, private val scope: CoroutineScope) {
    /** [albumFound]: whether a service has the album that was asked for; null while unanswered or when none was asked for. */
    class Answer(val found: List<Pair<String, ServiceSong>>, val waiting: List<String>, val missing: List<String>, val albumFound: Boolean? = null)

    private data class Key(val userId: String, val artist: String, val title: String, val seconds: Int?, val isrc: String?)
    /** [failed]: a service gave no answer, which says nothing about the song. */
    private class Look(val began: Long) { val id = CompletableDeferred<String?>(); @Volatile var failed = false }

    private val looks = ConcurrentHashMap<Key, Look>()
    /** The searches go to one service, on one account. */
    private val turns = ConcurrentHashMap<String, Semaphore>()

    fun forget(userId: String) { looks.keys.removeIf { it.userId == userId }; albums.keys.removeIf { it.first == userId } }

    private class Album(val began: Long, val work: Deferred<Boolean?>)
    private val albums = ConcurrentHashMap<Pair<String, String>, Album>()

    /** Two calls to a service instead of one for each song. Without the album there nothing is said of the songs. */
    suspend fun look(userId: String, album: AskedAlbum, asked: List<AskedSong>, now: Long = System.currentTimeMillis()): Answer {
        if (services.of(userId).none { it.working }) return Answer(emptyList(), asked.map { it.key }, emptyList())
        // Its album was here already, and the ones it lacked are looked for one by one.
        if (asked.all { song -> looks[key(userId, song)]?.let { !it.id.isCompleted || it.id.getCompleted() != null } == true }) return look(userId, asked, now).let { Answer(it.found, it.waiting, it.missing, albumFound = true) }
        if (albums.size > MOST) albums.entries.removeIf { it.value.work.isCompleted }
        val key = userId to listOf(album.artist, album.title, album.tracks?.toString().orEmpty(), *asked.map { "${it.title} ${it.seconds} ${it.isrc}" }.toTypedArray()).joinToString("\n")
        val held = albums.compute(key) { _, held ->
            held?.takeIf { now - it.began < ALBUM_MILLIS } ?: Album(now, scope.async(Dispatchers.IO) {
                turns.computeIfAbsent(userId) { Semaphore(1) }.withPermit {
                    try {
                        val found = finder.album(userId, album.title, album.artist, album.tracks, asked.map { OpenSongRow("", it.title, it.artist, it.seconds ?: 0, it.isrc, false, null, 0) })
                        found?.forEachIndexed { n, song -> if (song != null) looks[key(userId, asked[n])] = Look(now).also { it.id.complete(songs.keep(song)) } }
                        found != null
                    } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
                }
            })
        }!!
        // Null, too, when Music Assistant is away: the next one who asks looks again.
        val isThere = withTimeoutOrNull(WAIT_MILLIS) { held.work.await().also { if (it == null) albums.remove(key, held) } }
        if (isThere == null) return Answer(emptyList(), asked.map { it.key }, emptyList())
        if (!isThere) return Answer(emptyList(), emptyList(), emptyList(), albumFound = false)
        // One this edition lacks can be elsewhere: that is looked for while the others play.
        val lacking = asked.filter { looks[key(userId, it)]?.id?.let { id -> id.isCompleted && id.getCompleted() != null } != true }
        val rest = if (lacking.isEmpty()) null else look(userId, lacking, now, waits = false)
        val ids = asked.associate { it.key to looks[key(userId, it)]?.id?.takeIf { id -> id.isCompleted }?.getCompleted() }
        val there = songs.byId(userId, ids.values.filterNotNull())
        val found = asked.mapNotNull { song -> ids[song.key]?.let(there::get)?.let { song.key to it } }
        val missing = rest?.missing.orEmpty()
        return Answer(found, asked.map { it.key }.filter { key -> key !in missing && found.none { it.first == key } }, missing, albumFound = true)
    }

    private fun key(userId: String, song: AskedSong) = Key(userId, song.artist, song.title, song.seconds, song.isrc)

    /** Answers once the first of [asked] is settled, or after some seconds without; the others go on being looked for. */
    suspend fun look(userId: String, asked: List<AskedSong>, now: Long = System.currentTimeMillis(), waits: Boolean = true): Answer {
        if (services.of(userId).none { it.working }) return Answer(emptyList(), emptyList(), asked.map { it.key })
        if (looks.size > MOST) looks.entries.removeIf { it.value.id.isCompleted }
        val begun = ArrayList<Pair<Look, AskedSong>>()
        val all = asked.map { song ->
            song to looks.compute(key(userId, song)) { _, held ->
                if (held != null && !(held.id.isCompleted && held.id.getCompleted() == null && now - held.began > MISSING_MILLIS)) held
                else Look(now).also { begun += it to song }
            }!!
        }
        if (begun.isNotEmpty()) scope.launch(Dispatchers.IO) {
            for ((look, song) in begun) turns.computeIfAbsent(userId) { Semaphore(1) }.withPermit {
                try { look.id.complete(find(userId, song)?.let(songs::keep)) } catch (error: CancellationException) { looks.values.remove(look); look.failed = true; look.id.complete(null); throw error } catch (_: Exception) {
                    // Music Assistant away isn't the song missing: the next one who asks looks again.
                    looks.values.remove(look); look.failed = true; look.id.complete(null)
                }
            }
        }
        if (waits) withTimeoutOrNull(WAIT_MILLIS) { all.first().second.id.await() }
        val ids = all.filter { it.second.id.isCompleted && !it.second.failed }.associate { (song, look) -> song.key to look.id.getCompleted() }
        val there = songs.byId(userId, ids.values.filterNotNull())
        return Answer(
            all.mapNotNull { (song) -> ids[song.key]?.let(there::get)?.let { song.key to it } },
            all.map { it.first.key }.filter { it !in ids },
            all.map { it.first.key }.filter { it in ids && there[ids[it]] == null },
        )
    }

    /** The open catalogue knows the recording, its cover and what a request needs; the service has the sound. */
    private suspend fun find(userId: String, asked: AskedSong): ServiceSong? {
        // Without a length or a recording's number only the open catalogue can say which one is meant: its silence isn't a no.
        val isPlain = asked.seconds == null && asked.isrc == null
        val known = (if (isPlain) try { ctx.deezer.chartSong(asked.title, asked.artist) } catch (_: UpstreamNotFound) { null } else finder.quietly { ctx.deezer.chartSong(asked.title, asked.artist) })?.song?.takeIf { song ->
            SongTitles.sameVersion(song.title, asked.title) && (asked.seconds == null || abs(song.seconds - asked.seconds) <= SAME_SECONDS)
        }
        val row = when {
            known != null -> OpenSongRow(known.id, asked.title, asked.artist, asked.seconds ?: known.seconds, asked.isrc ?: known.isrc, known.explicit, known.preview, known.rank, known.cover)
            // Without a length or a recording's number, a title alone could be any version.
            asked.seconds != null || asked.isrc != null -> OpenSongRow("", asked.title, asked.artist, asked.seconds ?: 0, asked.isrc, false, null, 0)
            else -> return null
        }
        return finder.resolve(userId, row, isMeant = true)
    }

    private companion object {
        const val WAIT_MILLIS = 8_000L
        const val MISSING_MILLIS = 3_600_000L
        const val ALBUM_MILLIS = 24 * 3_600_000L
        const val SAME_SECONDS = 4
        const val MOST = 5_000
    }
}
