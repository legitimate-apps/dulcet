package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import kotlin.math.pow

/**
 * Songs somebody waved off in a station. No app says so; it shows in what they all report: a song of
 * a station began and played a few seconds, and within a minute the one after it in the same session
 * of that station began on the same device, without the first having been heard long enough to count as
 * played. Whoever runs through several looking for one, picks one by hand, turns to an album, pauses,
 * changes the device or loses the network has said nothing about the song.
 */
class RadioSkips(private val db: Db) {
    class Skipped(val times: Int, val at: Long)
    private class Playing(val id: String, val since: Long) { @Volatile var counted = false }

    /** Which place each song has in the stations given out lately. */
    private val given = object : LinkedHashMap<List<String>, HashMap<String, Int>>(32, 0.75f, true) { override fun removeEldestEntry(eldest: Map.Entry<List<String>, HashMap<String, Int>>) = size > 200 }
    private val playing = object : LinkedHashMap<List<String>, Playing>(32, 0.75f, true) { override fun removeEldestEntry(eldest: Map.Entry<List<String>, Playing>) = size > 500 }

    /** Remembers that [songs] were given out from [offset] on, in one [session] of a station. */
    fun given(userId: String, station: String, session: String, offset: Int, songs: List<String>) = synchronized(given) {
        given.getOrPut(listOf(userId, station, session)) { HashMap() }.let { places -> songs.forEachIndexed { i, id -> places.putIfAbsent(id, offset + i) } }
    }

    private fun follows(userId: String, first: String, next: String) = synchronized(given) {
        given.any { (key, places) -> key[0] == userId && places[first]?.let { at -> places[next] == at + 1 } == true }
    }

    /** [id] began to play on [device], or still does. */
    fun started(session: Db.Session, userId: String, device: String, id: String, now: Long) {
        val before = synchronized(playing) {
            val held = playing[listOf(userId, device)]
            if (held?.id == id) return
            playing[listOf(userId, device)] = Playing(id, now)
            held
        } ?: return
        if (before.counted || now - before.since !in A_FEW_SECONDS until A_MINUTE || !follows(userId, before.id, id)) return
        session.execute("INSERT INTO radio_skip(user_id,song_id,times,at) VALUES(?,?,1,?) ON CONFLICT(user_id,song_id) DO UPDATE SET times=times+1,at=excluded.at", userId, before.id, now)
    }

    /** [ids] were heard long enough to count: whatever was waved off before is forgiven. */
    fun heard(session: Db.Session, userId: String, ids: List<String>) {
        synchronized(playing) { playing.forEach { (key, song) -> if (key[0] == userId && song.id in ids) song.counted = true } }
        ids.forEach { session.execute("DELETE FROM radio_skip WHERE user_id=? AND song_id=?", userId, it) }
    }

    /** What [userId] waved off until [until]. */
    fun of(userId: String, until: Long): Map<String, Skipped> =
        db.read { query("SELECT song_id,times,at FROM radio_skip WHERE user_id=? AND at<=?", userId, until) { it.string("song_id") to Skipped(it.int("times"), it.long("at")) } }.toMap()

    companion object {
        private const val A_FEW_SECONDS = 3_000L
        private const val A_MINUTE = 60_000L
        const val DAY = 86_400_000.0

        /**
         * How much is left of an artist whose new songs were waved off at [skips], against [heard] of them
         * heard: one bad evening costs nobody anything, and after six weeks it is forgotten.
         */
        fun artist(skips: List<Long>, heard: Int, now: Long): Double {
            val lately = skips.filter { now - it < 42 * DAY }
            return if (lately.map { (it / DAY).toLong() }.distinct().size < 2 || lately.size - heard < 2) 1.0 else 0.5.pow(lately.size - heard - 1)
        }

        /** How much is left of the weight of a song of their own that was [skipped]: it rests a week, and two months once it was waved off three times. */
        fun own(skipped: Skipped, now: Long): Double = if ((now - skipped.at) / DAY < (if (skipped.times >= 3) 60 else 7)) 0.05 else 1.0

        /** The same for a song they had never heard: one more chance after a while, and none after the second time. */
        fun new(skipped: Skipped, now: Long): Double = if (skipped.times > 1) 0.0 else ((now - skipped.at) / (90 * DAY)).coerceIn(0.0, 1.0).let { it * it }
    }
}
