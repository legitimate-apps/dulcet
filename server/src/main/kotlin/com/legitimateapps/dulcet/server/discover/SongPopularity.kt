package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.api.TopSongs
import com.legitimateapps.dulcet.server.db.Db

/**
 * How many people worldwide listen to each held song, and to each album: the stored
 * [ArtistPopularity] answers, matched to this library once so a request can rank everything with
 * one indexed read. Listeners rather than listens, so a few people playing one song all day do not
 * outrank a song many people know. An album's figure is the median over its songs (a song with no
 * figure counts as zero), so one hit does not carry a record.
 *
 * Holds nothing about any account: what the household plays is never an input.
 */
class SongPopularity(private val db: Db) {
    private val heldByArtist = "SELECT t.id FROM track t WHERE t.artist_id IN (SELECT id FROM artist WHERE lower(mbz_artist_id)=?)"

    /** Replaces the figures of the songs led by [artistMbid] with what [recordings] says. */
    fun store(artistMbid: String, recordings: List<PopularRecording>) {
        val songs = db.read {
            query("SELECT t.id,t.title,t.mbz_recording_id FROM track t WHERE t.id IN ($heldByArtist)", artistMbid) { TopSongs.SongRef(it.string("id"), it.string("title"), it.stringOrNull("mbz_recording_id")) }
        }
        val figures = TopSongs.matches(songs, recordings).mapValues { it.value.listeners }.filterValues { it > 0 }
        db.write {
            val before = query("SELECT track_id,listeners FROM track_popularity WHERE track_id IN ($heldByArtist)", artistMbid) { it.string("track_id") to it.long("listeners") }.toMap()
            if (before == figures) return@write
            batch("DELETE FROM track_popularity WHERE track_id=?", (before.keys - figures.keys).map { listOf(it) })
            batch("INSERT OR REPLACE INTO track_popularity(track_id,listeners) VALUES(?,?)", figures.filter { before[it.key] != it.value }.map { listOf(it.key, it.value) })
            albums(this, "t.album_id IN (SELECT album_id FROM track WHERE id IN ($heldByArtist))", artistMbid)
        }
    }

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
        if (gone.isEmpty() && stale.isEmpty()) return
        db.write {
            batch("DELETE FROM track_popularity WHERE track_id=? AND track_id NOT IN (SELECT id FROM track)", gone.map { listOf(it) })
            for (albums in stale.chunked(500)) {
                val marks = albums.joinToString { "?" }
                execute("DELETE FROM album_popularity WHERE album_id IN ($marks) AND album_id NOT IN (SELECT id FROM album)", *albums.toTypedArray())
                albums(this, "t.album_id IN ($marks)", *albums.toTypedArray())
            }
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
}
