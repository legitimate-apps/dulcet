package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.db.Schema
import java.util.UUID

/** One place in a playlist: it keeps its [id], its time and [addedBy], the user who put it there, for as long as it is in the list. */
internal data class PlaylistEntry(val id: String, val track: String, val added: Long, val addedBy: String?) {
    companion object {
        fun new(track: String, addedBy: String?, at: Long = System.currentTimeMillis()) = PlaylistEntry(UUID.randomUUID().toString(), track, at, addedBy)
    }
}

/**
 * The entries of a list that is now [tracks], given only as track ids: [old] ones where they are still there, else [new].
 * Two equal songs are told apart by where they stand. What the lists share at their start and at their end stays
 * itself, so taking one of the two out leaves the other. Between those, and where equal songs stand side by side, the
 * first is the first.
 */
internal fun matchEntries(old: List<PlaylistEntry>, tracks: List<String>, new: (String) -> PlaylistEntry): List<PlaylistEntry> {
    val most = minOf(old.size, tracks.size)
    var start = 0
    while (start < most && old[start].track == tracks[start]) start++
    var end = 0
    while (end < most - start && old[old.size - 1 - end].track == tracks[tracks.size - 1 - end]) end++
    while (end > 0 && end < old.size - start && old[old.size - 1 - end].track == old[old.size - end].track) end--
    val left = old.subList(start, old.size - end).groupByTo(HashMap()) { it.track }.mapValues { ArrayDeque(it.value) }
    return old.take(start) + tracks.subList(start, tracks.size - end).map { left[it]?.removeFirstOrNull() ?: new(it) } + old.takeLast(end)
}

/** The playlist's entries in order, as they are now. Of a list that something else wrote, nobody is known for its new songs. */
internal fun Db.Session.currentEntries(playlistId: String): List<PlaylistEntry> = storedAndCurrent(playlistId).current

/** The same, and what something else wrote is brought in line, so that new entries keep the id they are given out with. */
internal fun Db.Session.playlistEntries(playlistId: String): List<PlaylistEntry> {
    val list = storedAndCurrent(playlistId)
    // Written only when the list was changed elsewhere: reading it does not wait for a writer otherwise.
    if (!list.inLine) {
        execute("DELETE FROM api_playlist_entry WHERE playlist_id=?", playlistId)
        execute("DELETE FROM api_playlist_adder WHERE playlist_id=?", playlistId)
        storeEntries(playlistId, list.places.zip(list.current))
    }
    return list.current
}

/** [places] are the positions of the rows of [current]; [inLine] says that the entries stored beside them are the same. */
private class StoredList(val places: List<Long>, val current: List<PlaylistEntry>, val inLine: Boolean)

private fun Db.Session.storedAndCurrent(playlistId: String): StoredList {
    val stored = query("""SELECT e.position,e.entry_id,e.track_id,e.added,a.user_id FROM api_playlist_entry e
        LEFT JOIN api_playlist_adder a ON a.playlist_id=e.playlist_id AND a.entry_id=e.entry_id WHERE e.playlist_id=? ORDER BY e.position""", playlistId) {
        it.long("position") to PlaylistEntry(it.string("entry_id"), it.string("track_id"), it.long("added"), it.stringOrNull("user_id"))
    }
    val rows = query("SELECT position,track_id FROM playlist_track WHERE playlist_id=? ORDER BY position", playlistId) { it.long("position") to it.string("track_id") }
    val entries = stored.map { it.second }; val tracks = rows.map { it.second }
    val current = if (entries.map { it.track } == tracks) entries else matchEntries(entries, tracks) { PlaylistEntry.new(it, null) }
    return StoredList(rows.map { it.first }, current, inLine = rows.map { it.first } == stored.map { it.first } && current == entries)
}

/**
 * The list is now [entries]. Only what differs is written, in both tables alike: an entry stays in its row when it is in
 * both lists and those that stay keep their order. Positions say what comes before what and nothing else. Whoever goes
 * leaves a gap, and whoever comes takes a place in one. However many come and go, the journal gets one line for each
 * account that reads the playlist.
 */
internal fun Db.Session.savePlaylistEntries(playlistId: String, entries: List<PlaylistEntry>) {
    val old = storedAndCurrent(playlistId)
    val was = if (old.inLine) old.current.zip(old.places).toMap() else emptyMap()
    val stays = rising(entries.map { was[it] })
    val places = placesAround(stays)
    val kept = if (places == null) emptySet() else stays.filterNotNullTo(HashSet())
    val gone = old.places.filter { it !in kept }.map { listOf(playlistId, it) }
    execute("INSERT OR REPLACE INTO meta(key,value) VALUES('${Schema.SAVING_PLAYLIST}','1')")
    batch("DELETE FROM playlist_track WHERE playlist_id=? AND position=?", gone)
    if (old.inLine) {
        batch("DELETE FROM api_playlist_entry WHERE playlist_id=? AND position=?", gone)
        batch("DELETE FROM api_playlist_adder WHERE playlist_id=? AND entry_id=?", was.filterValues { it !in kept }.keys.map { listOf(playlistId, it.id) })
    } else {
        execute("DELETE FROM api_playlist_entry WHERE playlist_id=?", playlistId)
        execute("DELETE FROM api_playlist_adder WHERE playlist_id=?", playlistId)
    }
    val new = (places ?: List(entries.size) { it * STEP }).zip(entries).filter { (place, _) -> place !in kept }
    batch("INSERT INTO playlist_track(playlist_id,position,track_id) VALUES (?,?,?)", new.map { (place, entry) -> listOf(playlistId, place, entry.track) })
    storeEntries(playlistId, new)
    execute("DELETE FROM meta WHERE key='${Schema.SAVING_PLAYLIST}'")
    execute("UPDATE playlist SET changed=? WHERE id=?", System.currentTimeMillis(), playlistId)
}

private fun Db.Session.storeEntries(playlistId: String, entries: List<Pair<Long, PlaylistEntry>>) {
    batch("INSERT INTO api_playlist_entry(playlist_id,position,track_id,entry_id,added) VALUES (?,?,?,?,?)", entries.map { (place, e) -> listOf(playlistId, place, e.track, e.id, e.added) })
    batch("INSERT INTO api_playlist_adder(playlist_id,entry_id,user_id) VALUES (?,?,?)", entries.mapNotNull { (_, e) -> e.addedBy?.let { listOf(playlistId, e.id, it) } })
}

/** As many of [places] as rise from left to right; the others are null, as those without a place are. */
private fun rising(places: List<Long?>): List<Long?> {
    val before = IntArray(places.size) { -1 }
    val ends = ArrayList<Int>() // where the lowest-ending run of each length ends
    for ((i, place) in places.withIndex()) {
        if (place == null) continue
        val length = ends.binarySearch { places[it]!!.compareTo(place) }.let { if (it < 0) -it - 1 else it }
        if (length > 0) before[i] = ends[length - 1]
        if (length == ends.size) ends.add(i) else ends[length] = i
    }
    val stays = arrayOfNulls<Long>(places.size)
    var at = ends.lastOrNull() ?: -1
    while (at >= 0) { stays[at] = places[at]; at = before[at] }
    return stays.asList()
}

/** A place for each one without, between its neighbours that have one. Null when a gap is too small for those that belong in it. */
private fun placesAround(stays: List<Long?>): List<Long>? {
    val places = ArrayList<Long>(stays.size)
    var at = 0
    while (at < stays.size) {
        stays[at]?.let { places += it; at++; continue }
        var end = at
        while (end < stays.size && stays[end] == null) end++
        val low = places.lastOrNull() ?: -1L; val new = end - at
        val high = if (end < stays.size) stays[end]!! else low + STEP * (new + 1)
        if (high - low <= new) return null
        for (k in 1..new) places += low + (high - low) * k / (new + 1)
        at = end
    }
    return places
}

private const val STEP = 1024L
