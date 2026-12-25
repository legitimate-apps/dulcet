package com.legitimateapps.dulcet.server.streaming

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.discover.OpenSongRow
import com.legitimateapps.dulcet.server.discover.SongTitles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

/** Finds songs somebody chose, which the library lacks, at the services that person connected. */
internal class SongLook(private val ctx: ServerContext, private val songs: ServiceSongs, private val services: StreamingServices, private val finder: NewSongs, private val scope: CoroutineScope) {
    class Answer(val found: List<Pair<String, ServiceSong>>, val waiting: List<String>, val missing: List<String>)

    private data class Key(val userId: String, val artist: String, val title: String, val seconds: Int?, val isrc: String?)
    private class Look(val began: Long) { val id = CompletableDeferred<String?>() }

    private val looks = ConcurrentHashMap<Key, Look>()
    /** The searches go to one service, on one account. */
    private val turns = ConcurrentHashMap<String, Semaphore>()

    fun forget(userId: String) { looks.keys.removeIf { it.userId == userId } }

    /** Answers once the first of [asked] is settled, or after some seconds without; the others go on being looked for. */
    suspend fun look(userId: String, asked: List<AskedSong>, now: Long = System.currentTimeMillis()): Answer {
        if (services.of(userId).none { it.working }) return Answer(emptyList(), emptyList(), asked.map { it.key })
        if (looks.size > MOST) looks.entries.removeIf { it.value.id.isCompleted }
        val begun = ArrayList<Pair<Look, AskedSong>>()
        val all = asked.map { song ->
            song to looks.compute(Key(userId, song.artist, song.title, song.seconds, song.isrc)) { _, held ->
                if (held != null && !(held.id.isCompleted && held.id.getCompleted() == null && now - held.began > MISSING_MILLIS)) held
                else Look(now).also { begun += it to song }
            }!!
        }
        if (begun.isNotEmpty()) scope.launch(Dispatchers.IO) {
            for ((look, song) in begun) turns.computeIfAbsent(userId) { Semaphore(1) }.withPermit {
                try { look.id.complete(find(userId, song)?.let(songs::keep)) } catch (error: CancellationException) { look.id.complete(null); throw error } catch (_: Exception) {
                    // Music Assistant away isn't the song missing: the next one who asks looks again.
                    looks.values.remove(look); look.id.complete(null)
                }
            }
        }
        withTimeoutOrNull(WAIT_MILLIS) { all.first().second.id.await() }
        val ids = all.filter { it.second.id.isCompleted }.associate { (song, look) -> song.key to look.id.getCompleted() }
        val there = songs.byId(userId, ids.values.filterNotNull())
        return Answer(
            all.mapNotNull { (song) -> ids[song.key]?.let(there::get)?.let { song.key to it } },
            all.map { it.first.key }.filter { it !in ids },
            all.map { it.first.key }.filter { it in ids && there[ids[it]] == null },
        )
    }

    /** The open catalogue knows the recording, its cover and what a request needs; the service has the sound. */
    private suspend fun find(userId: String, asked: AskedSong): ServiceSong? {
        val known = finder.quietly { ctx.deezer.chartSong(asked.title, asked.artist) }?.song?.takeIf { song ->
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
        const val SAME_SECONDS = 4
        const val MOST = 5_000
    }
}
