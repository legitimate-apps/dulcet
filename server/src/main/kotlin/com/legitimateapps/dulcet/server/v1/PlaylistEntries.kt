package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.db.Db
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

/** The playlist's entries in order. A list that something else wrote is brought in line; who added its new songs is not known. */
internal fun Db.Session.playlistEntries(playlistId: String): List<PlaylistEntry> {
    val stored = query("SELECT entry_id,track_id,added,added_by FROM api_playlist_entry WHERE playlist_id=? ORDER BY position", playlistId) {
        PlaylistEntry(it.string("entry_id"), it.string("track_id"), it.long("added"), it.stringOrNull("added_by"))
    }
    val tracks = query("SELECT track_id FROM playlist_track WHERE playlist_id=? ORDER BY position", playlistId) { it.string("track_id") }
    // Written only when the list was changed elsewhere: reading it does not wait for a writer otherwise.
    if (stored.map { it.track } == tracks) return stored
    return matchEntries(stored, tracks) { PlaylistEntry.new(it, null) }.also { storeEntries(playlistId, it) }
}

/** Rewrites the list with positions from 0, in both tables at once. The `api_journal` triggers fire. */
internal fun Db.Session.savePlaylistEntries(playlistId: String, entries: List<PlaylistEntry>) {
    execute("DELETE FROM playlist_track WHERE playlist_id=?", playlistId)
    entries.forEachIndexed { at, entry -> execute("INSERT INTO playlist_track VALUES (?,?,?)", playlistId, at, entry.track) }
    storeEntries(playlistId, entries)
    execute("UPDATE playlist SET changed=? WHERE id=?", System.currentTimeMillis(), playlistId)
}

private fun Db.Session.storeEntries(playlistId: String, entries: List<PlaylistEntry>) {
    execute("DELETE FROM api_playlist_entry WHERE playlist_id=?", playlistId)
    entries.forEachIndexed { at, e ->
        execute("INSERT INTO api_playlist_entry(playlist_id,position,track_id,entry_id,added,added_by) VALUES (?,?,?,?,?,?)", playlistId, at, e.track, e.id, e.added, e.addedBy)
    }
}
