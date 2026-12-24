package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.auth.AccountAccess
import com.legitimateapps.dulcet.server.db.Db
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/**
 * The whole of an album the server has only songs of, found when someone opens its page. Gaps in the songs' own numbers
 * say that something is missing; only then do the album's name and artist go to the open catalogue, one album at a time.
 * The answer is kept until the album's songs change here. A failure to reach the catalogue is not kept.
 */
class CompleteAlbums(private val db: Db, private val access: AccountAccess, private val deezer: DeezerClient,
    private val clock: () -> Long = System::currentTimeMillis, private val register: (OpenAlbum) -> DiscoverItem) {
    internal data class Song(val title: String, val disc: Int, val number: Int?)
    internal class Here(val title: String, val artist: String, val songs: List<Song>) {
        val key: String get() = MessageDigest.getInstance("SHA-256")
            .digest((listOf(title, artist) + songs.map { "${it.disc}.${it.number}.${it.title}" }.sorted()).joinToString("\u0000").toByteArray())
            .joinToString("") { "%02x".format(it) }
    }
    private class Kept(val item: DiscoverItem?, val checked: Long)
    private val one = Mutex()

    init {
        db.write { execute("CREATE TABLE IF NOT EXISTS discover_complete_album(album_id TEXT NOT NULL,songs TEXT NOT NULL,item TEXT,checked INTEGER NOT NULL,PRIMARY KEY(album_id,songs)) WITHOUT ROWID") }
    }

    /** The complete album in the open catalogue; null when nothing is missing or it isn't certain which album it is. */
    suspend fun find(userId: String, albumId: String): DiscoverItem? {
        val here = here(userId, albumId) ?: return null
        if (!hasGaps(here.songs)) return null
        val item = (kept(albumId, here.key) ?: one.withLock { kept(albumId, here.key) ?: ask(albumId, here) }).item ?: return null
        return item.copy(availability = Availability("partlyHeld", listOf(LibraryRef(albumId, "album")), "name"))
    }

    private fun here(userId: String, albumId: String): Here? = db.read {
        val rows = query("SELECT t.album,t.album_artist,t.title,t.disc_no,t.track_no FROM track t WHERE t.album_id=? AND ${access.catalogPredicate(userId, "track", "t")}", albumId) {
            Triple(it.string("album"), it.string("album_artist"), Song(it.string("title"), it.intOrNull("disc_no") ?: 1, it.intOrNull("track_no")))
        }
        rows.firstOrNull()?.let { Here(it.first, it.second, rows.map { row -> row.third }) }
    }

    private fun kept(albumId: String, key: String): Kept? = db.read {
        single("SELECT item,checked FROM discover_complete_album WHERE album_id=? AND songs=?", albumId, key) { row ->
            Kept(row.stringOrNull("item")?.let { readItem(Json.parseToJsonElement(it).obj()) }, row.long("checked"))
        }
    }?.takeIf { it.item != null || clock() - it.checked < ASK_AGAIN }

    private suspend fun ask(albumId: String, here: Here): Kept {
        val listed = deezer.editions(here.title, here.artist)
        // An edition with more songs than are here can't be complete here, so one that holds them all is enough.
        val (small, large) = listed.partition { (it.tracks ?: 0) <= here.songs.size }
        var whole: OpenAlbumPage? = null
        if (small.none { fills(here.songs, page(it).songs) }) {
            for (edition in large.sortedWith(compareBy({ !SongTitles.plain(it.item.title) }, { it.tracks }))) {
                whole = page(edition).takeIf { holds(here.songs, it.songs) } ?: continue
                break
            }
        }
        val answer = Kept(whole?.album?.let(register), clock())
        db.write {
            execute("DELETE FROM discover_complete_album WHERE album_id=? AND checked<?", albumId, clock() - ASK_AGAIN)
            execute("INSERT OR REPLACE INTO discover_complete_album VALUES(?,?,?,?)", albumId, here.key, answer.item?.let { itemJson(it).toString() }, answer.checked)
        }
        return answer
    }
    private suspend fun page(edition: OpenAlbum) = deezer.album(edition.item.externalIds.getValue(DEEZER_ALBUM)).value

    companion object {
        private const val ASK_AGAIN = 30 * DiscoverCache.DAY

        /** Whether the songs' own numbers skip some, or a whole disc. Songs without a number say nothing. */
        internal fun hasGaps(songs: List<Song>): Boolean {
            if (songs.isEmpty() || songs.any { it.number == null || it.number < 1 }) return false
            val discs = songs.groupBy { it.disc }
            if (discs.keys.max() > discs.size) return true
            // Some albums count on from one disc to the next.
            if (songs.map { it.number }.sortedBy { it } == (1..songs.size).toList()) return false
            return discs.values.any { disc -> disc.maxOf { it.number!! } > disc.distinctBy { it.number }.size }
        }
        private fun names(songs: List<EditionTrack>) = songs.map { SongTitles.version(it.title) }.toSet()
        /** Every song that is here is on this edition. */
        internal fun holds(here: List<Song>, edition: List<EditionTrack>) = names(edition).let { on -> here.all { SongTitles.version(it.title) in on } }
        /** Every song of this edition is here. */
        internal fun fills(here: List<Song>, edition: List<EditionTrack>) = edition.isNotEmpty() && here.map { SongTitles.version(it.title) }.toSet().containsAll(names(edition))
    }
}
