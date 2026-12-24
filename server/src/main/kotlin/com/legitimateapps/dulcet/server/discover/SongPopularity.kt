package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.db.Db

/**
 * How many people worldwide listen to each held song, and to each album: the order [SongOrder] finds for each artist,
 * stored once so a request can rank everything with one indexed read. Listeners rather than listens, so a few
 * people playing one song all day do not outrank a song many people know. An album's figure is the median over its songs
 * (a song with no figure counts as zero), so one hit does not carry a record.
 *
 * Holds nothing about any account: what the household plays is never an input.
 */
class SongPopularity(private val db: Db) {
    init {
        db.write {
            execute("CREATE TABLE IF NOT EXISTS track_rank(track_id TEXT PRIMARY KEY, rank INTEGER NOT NULL) WITHOUT ROWID")
            execute("CREATE INDEX IF NOT EXISTS track_rank_order ON track_rank(rank DESC, track_id)")
        }
    }

    /** Replaces the figures of the songs led by the artist. */
    fun store(artist: String, recordings: List<PopularRecording>, known: List<String> = emptyList()) {
        val songs = db.read { query("SELECT t.id,t.title,t.mbz_recording_id,al.name AS album,${com.legitimateapps.dulcet.server.scan.TrackInfo.FIRST_OUT} AS released FROM track t LEFT JOIN album al ON al.id=t.album_id WHERE t.artist_id=?", artist) { HeldSong(it.string("id"), it.string("title"), it.stringOrNull("mbz_recording_id"), it.stringOrNull("album").orEmpty(), it.stringOrNull("released")) } }
        val figures = SongOrder.of(songs, recordings, known).filter { it.listeners > 0 }.flatMap { song -> song.copies.map { it to song.listeners } }.toMap()
        db.write {
            val before = query("SELECT track_id,listeners FROM track_popularity WHERE track_id IN (SELECT id FROM track WHERE artist_id=?)", artist) { it.string("track_id") to it.long("listeners") }.toMap()
            if (before == figures) return@write
            batch("DELETE FROM track_popularity WHERE track_id=?", (before.keys - figures.keys).map { listOf(it) })
            batch("INSERT OR REPLACE INTO track_popularity(track_id,listeners) VALUES(?,?)", figures.filter { before[it.key] != it.value }.map { listOf(it.key, it.value) })
            albums(this, "t.album_id IN (SELECT album_id FROM track WHERE artist_id=?)", artist)
            changed(this)
        }
    }

    /**
     * Deezer's rank of each of an artist's held songs that is on its list. It compares songs of different artists by what
     * most people know, where the listeners above are ListenBrainz's. Only Home's Top Songs reads it.
     */
    fun rank(artist: String, known: List<KnownSong>) {
        val best = HashMap<String, Int>()
        for (song in known) if (song.rank > 0) best.merge(SongTitles.song(song.title), song.rank, ::maxOf)
        val (songs, before) = db.read {
            query("SELECT id,title FROM track WHERE artist_id=?", artist) { it.string("id") to it.string("title") } to
                query("SELECT track_id,rank FROM track_rank WHERE track_id IN (SELECT id FROM track WHERE artist_id=?)", artist) { it.string("track_id") to it.int("rank") }.toMap()
        }
        val ranks = songs.mapNotNull { (id, title) -> best[SongTitles.song(title)]?.let { id to it } }.toMap()
        if (before == ranks) return
        db.write {
            batch("DELETE FROM track_rank WHERE track_id=?", (before.keys - ranks.keys).map { listOf(it) })
            batch("INSERT OR REPLACE INTO track_rank(track_id,rank) VALUES(?,?)", ranks.filter { before[it.key] != it.value }.map { listOf(it.key, it.value) })
        }
    }

    /** Lets those who keep a copy of the figures see that they moved: only which song has which may change, not their sum. */
    private fun changed(session: Db.Session) = session.execute("INSERT INTO meta(key,value) VALUES('$STAMP',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", java.util.UUID.randomUUID().toString())

    fun hasFigures(artist: String): Boolean = db.read { long("SELECT COUNT(*) FROM track_popularity WHERE track_id IN (SELECT id FROM track WHERE artist_id=?)", artist) } > 0
    fun artists(mbid: String): List<String> = db.read { query("SELECT id FROM artist WHERE lower(mbz_artist_id)=?", mbid) { it.string("id") } }
    fun mbid(artist: String): String? = db.read { string("SELECT mbz_artist_id FROM artist WHERE id=?", artist) }.let(::mbidOrNull)

    /**
     * After a scan: forgets songs and albums that are gone and re-reads every album's median, since its songs may
     * have changed. Which ones are out of step is found by reading; only those are written.
     */
    fun reconcile() {
        val (gone, stale) = db.read {
            val before = query("SELECT album_id,listeners FROM album_popularity") { it.string("album_id") to it.long("listeners") }.toMap()
            val medians = medians(this, "1=1")
            query("SELECT track_id FROM track_popularity WHERE track_id NOT IN (SELECT id FROM track)") { it.string("track_id") } to
                (medians.filter { before[it.key] != it.value }.keys + (before.keys - medians.keys)).toList()
        }
        if (db.read { long("SELECT EXISTS(SELECT 1 FROM track_rank WHERE track_id NOT IN (SELECT id FROM track))") } > 0) db.write { execute("DELETE FROM track_rank WHERE track_id NOT IN (SELECT id FROM track)") }
        if (gone.isEmpty() && stale.isEmpty()) return
        db.write {
            batch("DELETE FROM track_popularity WHERE track_id=? AND track_id NOT IN (SELECT id FROM track)", gone.map { listOf(it) })
            for (albums in stale.chunked(500)) {
                val marks = albums.joinToString { "?" }
                execute("DELETE FROM album_popularity WHERE album_id IN ($marks) AND album_id NOT IN (SELECT id FROM album)", *albums.toTypedArray())
                albums(this, "t.album_id IN ($marks)", *albums.toTypedArray())
            }
            changed(this)
        }
    }

    fun artistMbids(): List<String> = db.read {
        query("SELECT DISTINCT lower(mbz_artist_id) AS mbid FROM artist WHERE mbz_artist_id IS NOT NULL AND mbz_artist_id != ''") { it.string("mbid") }
    }

    private fun medians(session: Db.Session, where: String, vararg args: Any?): Map<String, Long> =
        session.query("SELECT t.album_id,COALESCE(p.listeners,0) AS listeners FROM track t LEFT JOIN track_popularity p ON p.track_id=t.id WHERE $where", *args) { it.string("album_id") to it.long("listeners") }
            .groupBy({ it.first }, { it.second }).mapValues { (_, songs) -> songs.sortedDescending()[songs.size / 2] }

    private fun albums(session: Db.Session, where: String, vararg args: Any?) = with(session) {
        val medians = medians(this, where, *args)
        val before = query("SELECT album_id,listeners FROM album_popularity") { it.string("album_id") to it.long("listeners") }.toMap()
        batch("INSERT OR REPLACE INTO album_popularity(album_id,listeners) VALUES(?,?)", medians.filter { before[it.key] != it.value }.map { listOf(it.key, it.value) })
    }

    companion object { const val STAMP = "popularity_stamp" }
}
