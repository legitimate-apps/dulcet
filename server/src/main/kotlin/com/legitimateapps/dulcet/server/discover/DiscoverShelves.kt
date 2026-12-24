package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.auth.AccountAccess

/** Public answers are shared. All local preferences and visibility are applied after cache reads. */
class DiscoverShelves(private val db:Db,private val access:AccountAccess,private val client:ListenBrainzClient) {
    companion object {
        const val TRENDING_LABEL="Trending on ListenBrainz"
        private const val VARIOUS_ARTISTS_MBID="89ad4ac3-39f7-470e-963a-56509c546377"
        const val CREDIT="Data from MusicBrainz and ListenBrainz"
    }
    suspend fun playlistShelf()=client.searchPlaylists("",100)
    suspend fun shelf(userId:String,shelfId:String):Cached<List<DiscoverItem>> = when(shelfId) {
        "trendingArtists"->client.trending(DiscoverKind.Artist).map(::once)
        "trendingAlbums"->client.trending(DiscoverKind.Album).map(::once)
        "trendingSongs"->client.trending(DiscoverKind.Song).map(::once)
        "newReleases"->client.freshReleases().map { rows ->
            val preferred=myArtists(userId); val held=heldArtists(userId)
            fun DiscoverItem.by(artists:Set<String>)=externalIds[DiscoverKind.Artist.registryKey] in artists || artistMbids.any { it in artists }
            // Listed by the day of the edition, so a radio show, next month's album and the same record three times are among them.
            val today=java.time.LocalDate.now().toString();val seen=HashSet<Pair<String,String>>()
            rows.filter { it.primaryType!="Broadcast" && (it.releaseDate ?: today)<=today }
                .sortedByDescending { it.releaseDate ?: "" }.filter { seen.add(SongTitles.album(it.title) to SongTitles.artist(it.artist.orEmpty())) }
                .map { it.copy(artistHeld=it.by(held)) }
                .sortedWith(compareByDescending<DiscoverItem> { it.by(preferred) }.thenByDescending { it.artistHeld }.thenByDescending { it.releaseDate ?: "" }.thenBy { it.externalIds[DiscoverKind.Album.registryKey] })
        }
        "similarArtists"->similar(userId)
        else->throw IllegalArgumentException("Unknown discover shelf")
    }
    /** Each item once. ListenBrainz's weekly stats can list one release group twice, once per release it counted
     * (BTS's ARIRANG appeared side by side, 2026-11-26); the first, most-listened row stays. Items without an id
     * are the same when their artist and title are. */
    internal fun once(items:List<DiscoverItem>):List<DiscoverItem> {
        val seen=HashSet<String>()
        return items.filter { item -> seen.add(item.externalIds[item.kind.registryKey] ?: "${item.artist}: ${item.title}".lowercase()) }
    }
    private fun myArtists(userId:String):Set<String> = db.read {
        query("""SELECT DISTINCT a.mbz_artist_id FROM artist a JOIN track_artist ta ON ta.artist_id=a.id JOIN track t ON t.id=ta.track_id
            WHERE a.mbz_artist_id IS NOT NULL AND ${access.catalogPredicate(userId,"track","t")}
            AND EXISTS(SELECT 1 FROM library_item l WHERE l.user_id=? AND
            ((l.item_type='artist' AND l.item_id=a.id) OR (l.item_type='album' AND l.item_id=t.album_id) OR (l.item_type='song' AND l.item_id=t.id)))""",userId) { it.string("mbz_artist_id") }.toSet()
    }
    /** The artists this person can see on the server. Various Artists is a label on compilations, not an artist they have. */
    private fun heldArtists(userId:String):Set<String> = db.read {
        query("SELECT DISTINCT lower(a.mbz_artist_id) AS mbid FROM artist a WHERE a.mbz_artist_id IS NOT NULL AND ${access.catalogPredicate(userId,"artist","a")}") { it.string("mbid") }.toSet()
    }-VARIOUS_ARTISTS_MBID
    private suspend fun similar(userId:String):Cached<List<DiscoverItem>> {
        val visible=access.catalogPredicate(userId,"track","t")
        val held=heldArtists(userId)
        // From what this person played or starred to its artists: the other way round it is a minute's work on a large library.
        val seeds=db.read {
            query("""WITH mine AS MATERIALIZED (SELECT item_type,item_id,play_count,starred IS NOT NULL AS starred FROM annotation WHERE user_id=? AND (play_count>0 OR starred IS NOT NULL)),
                heard AS (
                  SELECT item_id AS artist_id,item_type,item_id,play_count,starred FROM mine WHERE item_type='artist'
                  UNION SELECT ta.artist_id,m.item_type,m.item_id,m.play_count,m.starred FROM mine m CROSS JOIN track t ON t.id=m.item_id
                    CROSS JOIN track_artist ta ON ta.track_id=t.id WHERE m.item_type='song' AND $visible
                  UNION SELECT ta.artist_id,m.item_type,m.item_id,m.play_count,m.starred FROM mine m CROSS JOIN track t ON t.album_id=m.item_id
                    CROSS JOIN track_artist ta ON ta.track_id=t.id WHERE m.item_type='album' AND $visible)
                SELECT a.mbz_artist_id FROM heard h CROSS JOIN artist a ON a.id=h.artist_id
                WHERE a.mbz_artist_id IS NOT NULL AND ${access.catalogPredicate(userId,"artist","a")}
                GROUP BY a.id ORDER BY sum(h.play_count) DESC,max(h.starred) DESC,a.id LIMIT 20""",userId) { it.string("mbz_artist_id") }
        }.mapNotNull(::mbidOrNull).filter { it!=VARIOUS_ARTISTS_MBID }.distinct().take(5)
        if(seeds.isEmpty()) return Cached(emptyList(),CacheAge(System.currentTimeMillis(),0,false),"no-seeds")
        val parts=seeds.map { client.similarArtists(it) }
        val seen=HashSet<String>(); val result=mutableListOf<DiscoverItem>()
        for(index in 0 until parts.maxOf { it.value.size }) for(part in parts) part.value.getOrNull(index)?.let { item ->
            val id=item.externalIds[DiscoverKind.Artist.registryKey]!!
            if(id !in held && seen.add(id)) result+=item
        }
        return combineCached(parts,result)
    }
}
