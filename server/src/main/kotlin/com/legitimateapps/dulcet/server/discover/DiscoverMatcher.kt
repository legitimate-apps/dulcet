package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.auth.AccountAccess
import com.legitimateapps.dulcet.server.db.Db
import java.text.Normalizer
import java.util.Locale

/** Pure local matching. Edition metadata is supplied by the service, outside any DB transaction. */
class DiscoverMatcher(private val db:Db,private val access:AccountAccess,private val rejectedForUser:((String)->(DiscoverItem,LibraryRef)->Boolean)?=null,private val rejected:(String,DiscoverItem,LibraryRef)->Boolean={_,_,_->false}) {
    private companion object { /** In seconds: how much two pressings of one recording may differ. */ const val SAME_LENGTH=5.0 }
    fun normalizeName(value:String)=SongTitles.normalizeName(value)
    private fun same(a:String?,b:String?)= !a.isNullOrBlank() && !b.isNullOrBlank() && normalizeName(a)==normalizeName(b)
    private fun sameVersion(a:String,b:String)=SongTitles.sameVersion(a,b)
    private fun identifier(value:String?)=mbidOrNull(value)
    /** The same for two names that are [same], and nothing like an id. */
    private fun nameKey(name:String?,artist:String?)=if(name.isNullOrBlank() || artist.isNullOrBlank())null else normalizeName(name)+"\u0000"+normalizeName(artist)
    private data class Track(val id:String,val albumId:String,val title:String,val artist:String,val album:String,val albumArtist:String,val recording:String?,val release:String?,val group:String?,val disc:Int?,val position:Int?)
    private fun visible(userId:String?,type:String,alias:String)=if(userId==null)"1=1" else access.catalogPredicate(userId,type,alias)
    private data class Copy(val id:String,val albumId:String,val title:String,val artist:String,val album:String,val seconds:Double)
    private class Held(val ref:LibraryRef,val name:String,val artist:String,val tracks:Int)
    /** What the server has of albums that carry no MusicBrainz id, by name and artist in a simplified form. It never says less than it has: only a plain album
     * of which most songs are missing is partly held. */
    internal fun openAlbums(userId:String,albums:List<OpenAlbum>):List<Availability> {
        val names=albums.map { SongTitles.album(it.item.title) }.toSet()
        val held=db.read { query("SELECT t.album_id,t.album,t.album_artist,COUNT(*) AS tracks FROM track t WHERE ${access.catalogPredicate(userId,"track","t")} GROUP BY t.album_id") {
            Held(LibraryRef(it.string("album_id"),"album"),it.string("album"),it.string("album_artist"),it.int("tracks"))
        } }.filter { SongTitles.album(it.name) in names }.groupBy { SongTitles.album(it.name) }
        return albums.map { album ->
            val same=held[SongTitles.album(album.item.title)].orEmpty().filter { SongTitles.sameArtist(it.artist,album.item.artist.orEmpty()) }
            val few=album.tracks!=null && SongTitles.plain(album.item.title) && same.all { it.tracks*2<=album.tracks }
            when {
                same.isEmpty() -> Availability()
                few -> Availability("partlyHeld",same.map { it.ref },"name",matchedTrackCount=same.maxOf { it.tracks },totalTrackCount=album.tracks)
                else -> Availability("held",same.map { it.ref },"name")
            }
        }
    }
    /** An album whose songs are known, and for each song the copy to play. With fewer tracks here than it has, and songs of it missing, it is partly held. */
    internal fun openAlbum(userId:String,page:OpenAlbumPage):Pair<Availability,List<LibraryRef?>> {
        val known=openAlbums(userId,listOf(page.album)).single();val own=known.libraryItems.map { it.id }.toSet()
        val copies=copies(userId,own,page.songs.map { it to page.album.item });val songs=copies.map { copy -> copy?.let { LibraryRef(it.id,"track") } };val count=songs.count { it!=null }
        if(own.isEmpty())return (if(count<songs.size || songs.isEmpty())known else Availability("held",albumsOf(copies),"name")) to songs
        if(count==songs.size)return known.copy(status="held") to songs
        val tracks=db.read { own.maxOf { long("SELECT COUNT(*) FROM track t WHERE t.album_id=? AND ${access.catalogPredicate(userId,"track","t")}",it) } }
        return (if(tracks<songs.size)known.copy(status="partlyHeld",matchedTrackCount=count,totalTrackCount=songs.size,completeness="known") else known) to songs
    }
    /** Where all of these songs are although no album here has that name, the albums they are on, or for a song that song; a deluxe edition can hold another album whole. Null when one is missing. Without a [userId], in the whole library. */
    internal fun elsewhere(userId:String?,item:DiscoverItem,songs:List<EditionTrack>):List<LibraryRef>? =
        if(songs.isEmpty())null else copies(userId,emptySet(),songs.map { it to item }).takeIf { null !in it }?.let { copies -> if(item.kind==DiscoverKind.Song)copies.map { LibraryRef(it!!.id,"track") } else albumsOf(copies) }?.filterNot { userId!=null && rejected(userId,item,it) }?.ifEmpty { null }
    private fun albumsOf(copies:List<Copy?>)=copies.filterNotNull().groupBy { it.albumId }.entries.sortedByDescending { it.value.size }.map { LibraryRef(it.key,"album") }
    /** For each song found by its name the copy this person can play. */
    internal fun openSongs(userId:String,hits:List<OpenHit>):List<LibraryRef?> =
        if(hits.isEmpty())emptyList() else copies(userId,emptySet(),hits.map { EditionTrack(1,1,null,it.song.title,it.song.artist,it.song.seconds*1000L,it.song.isrc) to it.on.item }).map { copy -> copy?.let { LibraryRef(it.id,"track") } }
    /** For each song and its album the copy this person can play: on that album itself, or else on another of the artist's, as long as it is there and not live or the like. */
    private fun copies(userId:String?,own:Set<String>,songs:List<Pair<EditionTrack,DiscoverItem>>):List<Copy?> {
        val wanted=songs.map { SongTitles.version(it.first.title) }.toSet()
        val byArtist=HashMap<String,Boolean>();val names=songs.flatMap { listOf(it.first.artist,it.second.artist.orEmpty()) }.distinct().filter(String::isNotBlank)
        val copies=db.read { query("SELECT t.id,t.album_id,t.title,t.artist,t.album,t.duration FROM track t WHERE ${visible(userId,"track","t")} ORDER BY t.id") {
            Copy(it.string("id"),it.string("album_id"),it.string("title"),it.string("artist"),it.string("album"),it.double("duration"))
        } }.filter { copy -> byArtist.getOrPut(copy.artist) { names.any { SongTitles.sameArtist(it,copy.artist) } } }.groupBy { SongTitles.version(it.title) }.filterKeys { it in wanted }
        return songs.map { (song,album) ->
            val same=copies[SongTitles.version(song.title)].orEmpty().filter { SongTitles.sameArtist(it.artist,song.artist) || SongTitles.sameArtist(it.artist,album.artist.orEmpty()) }
            fun asLong(copy:Copy)=song.durationMillis==null || copy.seconds<=0 || kotlin.math.abs(copy.seconds-song.durationMillis/1000.0)<=SAME_LENGTH
            same.firstOrNull { it.albumId in own } ?: same.firstOrNull { SongTitles.sameVersion(it.album,album.title) && asLong(it) }
        }
    }
    /** Whether this person's library has an artist of that name. */
    internal fun heldArtists(userId:String?):(String)->Boolean {
        val names by lazy { db.read { query("SELECT a.name FROM artist a WHERE ${visible(userId,"artist","a")}") { SongTitles.artist(it.string("name")) } }.toSet() }
        return { SongTitles.artist(it) in names }
    }
    /** The artist in this person's library: by MusicBrainz id where both have one, otherwise by name. */
    internal fun artist(userId:String,name:String?,mbid:String?):LibraryRef? {
        val found=db.read { query("SELECT a.id,a.name,a.mbz_artist_id FROM artist a WHERE ${access.catalogPredicate(userId,"artist","a")} ORDER BY a.id") { Triple(it.string("id"),it.string("name"),identifier(it.stringOrNull("mbz_artist_id"))) } }
        val wanted=name?.let(SongTitles::artist)
        return (found.firstOrNull { mbid!=null && it.third==mbid } ?: found.firstOrNull { (mbid==null || it.third==null) && wanted!=null && SongTitles.artist(it.second)==wanted })?.let { LibraryRef(it.first,"artist") }
    }
    /** One request owns one lazy visible-catalog snapshot, never shared across users or requests. */
    fun session(userId:String)=MatchingSession(userId)
    fun match(userId:String,item:DiscoverItem,editions:List<Edition>?=null):Availability = session(userId).match(item,editions)

    inner class MatchingSession internal constructor(private val userId:String) {
        private val rejection by lazy { rejectedForUser?.invoke(userId) ?: { item:DiscoverItem,ref:LibraryRef -> rejected(userId,item,ref) } }
        private val artists by lazy { db.read {
            rejection
            query("SELECT a.id,a.name,a.mbz_artist_id FROM artist a WHERE ${access.catalogPredicate(userId,"artist","a")}") { Triple(it.string("id"),it.string("name"),it.stringOrNull("mbz_artist_id")) }
        } }
        private fun songs(of:String?=null)=db.read {
            rejection
            query("SELECT t.id,t.album_id,t.title,t.artist,t.album,t.album_artist,t.mbz_recording_id,t.mbz_album_id,t.mbz_release_group_id,t.disc_no,t.track_no FROM track t WHERE ${access.catalogPredicate(userId,"track","t")}${if(of==null)"" else " AND t.album_id=?"}",*listOfNotNull(of).toTypedArray()) { t ->
                Track(t.string("id"),t.string("album_id"),t.string("title"),t.string("artist"),t.string("album"),t.string("album_artist"),t.stringOrNull("mbz_recording_id"),t.stringOrNull("mbz_album_id"),t.stringOrNull("mbz_release_group_id"),t.intOrNull("disc_no"),t.intOrNull("track_no"))
            }
        }
        private val tracks by lazy { songs() }
        /** The songs here by recording, and those without one by name and artist. */
        private val recordings by lazy { tracks.withIndex().groupBy { (_,t) -> if(t.recording.isNullOrBlank())nameKey(t.title,t.artist) else identifier(t.recording) } }
        private inner class Local(val id:String,val place:Int) {
            val groups=LinkedHashSet<String>();val releases=LinkedHashSet<String>();val names=LinkedHashSet<Pair<String,String>>()
            /** What it can be found by: its release group, else its release, else its name and artist. None where its songs disagree. */
            val key:String? get()=when {
                groups.isNotEmpty()->groups.map(::identifier).distinct().singleOrNull()
                releases.isNotEmpty()->identifier(releases.first())
                else->names.map { (album,artist) -> nameKey(album,artist) }.distinct().singleOrNull()
            }
            fun matches(target:String,editions:List<Edition>):String? = when {
                groups.isNotEmpty()->"mbid".takeIf { key==target }
                releases.isNotEmpty()->"mbid".takeIf { releases.all { release -> editions.any { it.releaseMbid==identifier(release) } } }
                else->"name"
            }
        }
        /** The albums here by key. A shelf asks for 40, and going through the whole library for each took most of its time. */
        private val albums by lazy {
            val here=LinkedHashMap<String,Local>()
            db.read {
                rejection
                query("SELECT DISTINCT t.album_id,t.mbz_release_group_id,t.mbz_album_id,t.album,t.album_artist FROM track t WHERE ${access.catalogPredicate(userId,"track","t")}") { row ->
                    here.getOrPut(row.string("album_id")) { Local(row.string("album_id"),here.size) }.run {
                        row.stringOrNull("mbz_release_group_id")?.takeIf(String::isNotBlank)?.let(groups::add)
                        row.stringOrNull("mbz_album_id")?.takeIf(String::isNotBlank)?.let(releases::add)
                        names+=row.string("album") to row.string("album_artist")
                    }
                }
            }
            here.values.groupBy { it.key }
        }
        /** A song asked for by its ISRC: any recording of it on the album that was fetched for it. */
        private fun song(item:DiscoverItem):Availability? {
            val album=identifier(item.externalIds[DiscoverKind.Album.registryKey]) ?: return null
            val here=tracks.filter { identifier(it.group)==album && SongTitles.version(it.title)==SongTitles.version(item.title) && SongTitles.sameArtist(it.artist,item.artist.orEmpty()) }
                .map { LibraryRef(it.id,"track") }.filterNot { rejection(item,it) }
            return if(here.isEmpty())null else Availability("held",here,"mbid")
        }
        fun match(item:DiscoverItem,editions:List<Edition>?=null):Availability {
        if(item.kind==DiscoverKind.Song && item.externalIds[SONG_ISRC]!=null)song(item)?.let { return it }
        val target=item.externalIds[item.kind.registryKey]?.let(::identifier) ?: return Availability()
        if(item.kind==DiscoverKind.Artist) {
            val matches=artists.mapNotNull { (id,name,mbid) ->
                val by=if(!mbid.isNullOrBlank()) if(identifier(mbid)==target) "mbid" else null else if(same(name,item.title)) "name" else null
                if(by==null || rejection(item,LibraryRef(id,"artist"))) null else LibraryRef(id,"artist") to by
            }
            if(matches.isEmpty())return Availability()
            return Availability("held",matches.map { it.first },if(matches.any { it.second=="mbid" })"mbid" else "name")
        }
        if(item.kind==DiscoverKind.Song) {
            val matches=setOfNotNull(target,nameKey(item.title,item.artist)).flatMap { recordings[it].orEmpty() }.sortedBy { it.index }.mapNotNull { (_,t) ->
                val by=if(!t.recording.isNullOrBlank()) if(identifier(t.recording)==target && sameVersion(t.title,item.title)) "mbid" else null else if(same(t.title,item.title) && same(t.artist,item.artist)) "name" else null
                if(by==null || rejection(item,LibraryRef(t.id,"track")))null else LibraryRef(t.id,"track") to by
            }
            if(matches.isEmpty())return Availability()
            // Name-only ambiguities cannot choose a recording automatically.
            if(matches.size>1 && matches.none { it.second=="mbid" })return Availability("partlyHeld",matches.map { it.first },"name")
            return Availability("held",matches.map { it.first },if(matches.any { it.second=="mbid" })"mbid" else "name")
        }
        val editionRows=editions.orEmpty().filter { it.releaseGroupMbid==target && it.tracks.isNotEmpty() }
        class Candidate(val albumId:String,val by:String) { val tracks by lazy { songs(albumId) } }
        val keys=listOf(target)+editionRows.map { it.releaseMbid }+listOfNotNull(nameKey(item.title,item.artist))
        val candidates=keys.distinct().flatMap { albums[it].orEmpty() }.sortedBy { it.place }.mapNotNull { local ->
            local.matches(target,editionRows)?.takeUnless { rejection(item,LibraryRef(local.id,"album")) }?.let { Candidate(local.id,it) }
        }
        if(candidates.isEmpty())return Availability()
        if(editionRows.isEmpty())return Availability("partlyHeld",candidates.map { LibraryRef(it.albumId,"album") },if(candidates.any { it.by=="mbid" })"mbid" else "name")
        data class Proof(val candidate:Candidate,val edition:Edition,val matched:Int) { val complete get()=matched==edition.tracks.size }
        val proofs=candidates.flatMap { candidate -> editionRows.map { edition -> Proof(candidate,edition,assign(candidate.tracks,edition.tracks)) } }
        val best=proofs.sortedWith(compareByDescending<Proof> { it.complete }.thenByDescending { it.matched.toDouble()/it.edition.tracks.size }.thenBy { it.edition.releaseMbid }.thenBy { it.candidate.albumId }).first()
        val ambiguous=best.candidate.by=="name" && proofs.filter { it.complete && it.candidate.by=="name" }.map { it.candidate.albumId }.distinct().size>1
        val complete=best.complete && !ambiguous
        val refs=if(complete) proofs.filter { it.complete }.map { LibraryRef(it.candidate.albumId,"album") }.distinct() else listOf(LibraryRef(best.candidate.albumId,"album"))
        return Availability(if(complete)"held" else "partlyHeld",refs,best.candidate.by,best.matched,best.edition.tracks.size,best.edition.releaseMbid,if(ambiguous)"unknown" else "known")
    }
    }
    private fun assign(local:List<Track>,slots:List<EditionTrack>):Int {
        val available=local.toMutableList();val filled=HashSet<Int>()
        fun take(index:Int,mbid:Boolean) {
            val slot=slots[index]
            var choices=available.filter { t ->
                if(mbid) !slot.recordingMbid.isNullOrBlank() && identifier(t.recording)==slot.recordingMbid && sameVersion(t.title,slot.title)
                else t.recording.isNullOrBlank() && same(t.title,slot.title) && same(t.artist,slot.artist)
            }
            val duplicate=slots.count { other -> if(mbid)other.recordingMbid==slot.recordingMbid else same(other.title,slot.title) && same(other.artist,slot.artist) }>1
            if(duplicate || choices.size>1) choices=choices.filter { (it.disc ?: 1)==slot.disc && it.position==slot.position }
            if(choices.size==1) { available.remove(choices.single());filled+=index }
        }
        slots.indices.forEach { take(it,true) }
        slots.indices.filter { it !in filled }.forEach { take(it,false) }
        return filled.size
    }
}
