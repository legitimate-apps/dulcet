package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.v1.*
import com.legitimateapps.dulcet.server.wishlist.*
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Cache public metadata first; visibility, rejected matches and availability are always local. */
class DiscoverService(private val ctx:ServerContext) {
    companion object { const val ARTIST_TILE_EDGE=500;private const val OPEN_PATIENCE=4_000L;private const val HEAD_START=1_000L
        /** A page's own cover fills it, a list's is a thumbnail. Both sources have these two sizes. */
        private const val LARGE="-large";private const val PAGE=500
        /** An album page comes with all its songs, so that Play is for the whole album. */
        private const val ALBUM_SONGS=100
        const val TOP_SONGS="topSongs";const val TOP_ALBUMS="topAlbums";private const val TOP_PLAYLISTS="topPlaylists"
        /** Whether a shelf's entries are playlists and not items. */
        fun holdsPlaylists(shelf:String)=shelf==TOP_PLAYLISTS
        /** How many of a chart's pictures a screen shows before anybody scrolls. */
        private const val AT_ONCE=20
        fun plainArtwork(id:String)=id.removeSuffix(LARGE)
    }
    private fun DiscoverItem.forPage()=copy(artworkId=artworkId?.plus(LARGE))
    private val ids=DiscoverIdentity(ctx.db,artistImages=ctx.integrations.configured)
    private val cursors=CursorCodec(ctx)
    private val complete=CompleteAlbums(ctx.db,ctx.access,ctx.deezer) { ids.registerOpen(listOf(it)).single() }
    private val shelves=DiscoverShelves(ctx.db,ctx.access,ctx.listenBrainz)
    private val cacheOnly=MusicBrainzClient(ctx.discoverHttp,ctx.discoverCache,ctx.config.discover.copy(enabled=false))
    init { ctx.db.write {
        execute("CREATE TABLE IF NOT EXISTS discover_snapshot(id TEXT PRIMARY KEY,user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,binding TEXT NOT NULL,generation TEXT NOT NULL,data TEXT NOT NULL,dependencies TEXT NOT NULL,expires INTEGER NOT NULL,UNIQUE(user_id,binding,generation,data))")
        execute("CREATE TABLE IF NOT EXISTS discover_unknown_identity(key TEXT PRIMARY KEY,id TEXT NOT NULL UNIQUE)")
    } }
    private fun enabled() { if(!ctx.config.discover.enabled)throw ApiProblem(404,"not-found") }
    private data class Snapshot(val id:String,val generation:String,val data:JsonArray,val dependencies:Map<String,String>)
    private fun store(user:String,binding:String,cached:Cached<*>,data:JsonArray):Snapshot = ctx.db.write {
        val now=System.currentTimeMillis();execute("DELETE FROM discover_snapshot WHERE expires<?",now)
        val text=data.toString();if(text.toByteArray().size>8*1024*1024)throw UpstreamUnavailable()
        val id=string("SELECT id FROM discover_snapshot WHERE user_id=? AND binding=? AND generation=? AND data=?",user,binding,cached.generation,text) ?: "ds_"+UUID.randomUUID()
        execute("INSERT OR IGNORE INTO discover_snapshot VALUES(?,?,?,?,?,?,?)",id,user,binding,cached.generation,text,json(cached.dependencies).toString(),now+DiscoverCache.HOUR)
        // A bounded per-user cursor working set; eviction is explicitly cursor-expired.
        execute("DELETE FROM discover_snapshot WHERE user_id=? AND id NOT IN (SELECT id FROM discover_snapshot WHERE user_id=? ORDER BY expires DESC,id LIMIT 32)",user,user)
        var bytes=long("SELECT coalesce(sum(length(CAST(data AS BLOB))+length(CAST(dependencies AS BLOB))),0) FROM discover_snapshot")
        if(bytes>16*1024*1024)for((old,size) in query("SELECT id,length(CAST(data AS BLOB))+length(CAST(dependencies AS BLOB)) AS bytes FROM discover_snapshot ORDER BY expires,id") { it.string("id") to it.long("bytes") }) {
            execute("DELETE FROM discover_snapshot WHERE id=?",old);bytes-=size;if(bytes<=16*1024*1024)break
        }
        ctx.discoverCache.prune()
        Snapshot(id,cached.generation,data,cached.dependencies)
    }
    private fun continuation(user:String,binding:String,cursor:String):Pair<Snapshot,Int> {
        val value=cursors.decode(cursor)
        if(value.text("kind")!="discover" || value.text("user")!=user || value.text("binding")!=binding)throw ApiProblem(400,"invalid-request","Cursor does not match this collection")
        val snapshot=ctx.db.read { single("SELECT * FROM discover_snapshot WHERE id=? AND user_id=? AND binding=? AND expires>=?",value.text("snapshot"),user,binding,System.currentTimeMillis()) {
            Snapshot(it.string("id"),it.string("generation"),Json.parseToJsonElement(it.string("data")).jsonArray,Json.parseToJsonElement(it.string("dependencies")).jsonObject.mapValues { it.value.jsonPrimitive.content })
        } } ?: throw ApiProblem(410,"cursor-expired")
        if(!ctx.discoverCache.contains(snapshot.dependencies))throw ApiProblem(410,"cursor-expired")
        val offset=value.text("offset")?.toIntOrNull()?.takeIf { it>=0 } ?: throw ApiProblem(400,"invalid-request")
        return snapshot to offset
    }
    private fun cursor(user:String,binding:String,snapshot:Snapshot,offset:Int)=cursors.encode(j("kind" to "discover","user" to user,"binding" to binding,"snapshot" to snapshot.id,"offset" to offset))
    private suspend fun <T> page(user:String,binding:String,request:PageRequest,load:suspend()->Cached<List<T>>,encode:(T)->JsonElement,decode:(JsonElement)->T,project:suspend(T)->T={it}):DiscoverPage<T> {
        enabled()
        val prior=request.cursor?.let { continuation(user,binding,it) }
        val cached=load()
        if(prior!=null && prior.first.generation!=cached.generation)throw ApiProblem(410,"cursor-expired")
        val snapshot=prior?.first ?: store(user,binding,cached,JsonArray(cached.value.map(encode)))
        val offset=prior?.second ?: 0
        val items=snapshot.data.drop(offset).take(request.limit).map { project(decode(it)) }
        val next=offset+items.size
        return DiscoverPage(items,if(next<snapshot.data.size)cursor(user,binding,snapshot,next) else null,cached.age)
    }
    private fun unknown(key:String)=ctx.db.write {
        execute("INSERT OR IGNORE INTO discover_unknown_identity VALUES(?,?)",key,"di_"+UUID.randomUUID())
        string("SELECT id FROM discover_unknown_identity WHERE key=?",key)!!
    }
    private suspend fun project(user:String,item:DiscoverItem,editions:List<Edition>?=null,matching:DiscoverMatcher.MatchingSession=ctx.discoverMatcher.session(user)):DiscoverItem {
        val metadata=if(item.kind==DiscoverKind.Album && editions==null)try { item.externalIds[item.kind.registryKey]?.let { cacheOnly.editions(it).value } } catch(_:UpstreamUnavailable){null} catch(_:UpstreamNotFound){null} else editions
        return ids.register(item).copy(availability=matching.match(item,metadata))
    }
    /** With [withSongs], a search for albums that a catalogue with songs answers names the songs meant too, where they belong among the albums. */
    suspend fun search(userId:String,kind:DiscoverKind,query:String,page:PageRequest,withSongs:Boolean=false):DiscoverPage<DiscoverItem> {
        enabled();require(query.isNotBlank() && query.codePointCount(0,query.length)<=500)
        val binding="search:${kind.wire}:$query"
        val prior=page.cursor?.let { continuation(userId,binding,it) }
        if(kind==DiscoverKind.Album && prior==null && ctx.wishJobs.delivery().to!=WishJobs.OFF)openAlbums(userId,query,page.limit,withSongs)?.let { return it }
        val head=ctx.musicBrainz.search(kind,query,0,100)
        if(prior!=null && prior.first.generation!=head.generation)throw ApiProblem(410,"cursor-expired")
        var snapshot=prior?.first ?: store(userId,binding,head,JsonArray(head.value.items.map(::itemJson)))
        var offset=prior?.second ?: 0;val result=mutableListOf<DiscoverItem>();val parts=mutableListOf<Cached<*>>(head)
        val dependencies=snapshot.dependencies.toMutableMap()
        while(result.size<page.limit && offset<head.value.total) {
            val start=(offset/100)*100
            val chunk=if(start==0)head else ctx.musicBrainz.search(kind,query,start,100)
            if(chunk.dependencies.any { (key,generation) -> dependencies[key]?.let { it!=generation }==true })throw ApiProblem(410,"cursor-expired")
            dependencies.putAll(chunk.dependencies);parts+=chunk
            val selected=chunk.value.items.drop(offset-start).take(page.limit-result.size)
            if(selected.isEmpty())throw UpstreamUnavailable()
            result+=selected;offset+=selected.size
        }
        ctx.db.write { execute("UPDATE discover_snapshot SET dependencies=? WHERE id=?",json(dependencies).toString(),snapshot.id) }
        val matching=ctx.discoverMatcher.session(userId)
        return DiscoverPage(result.map { project(userId,it,matching=matching) },if(offset<head.value.total)cursor(userId,binding,snapshot,offset) else null,combineCached(parts,Unit).age)
    }
    /** Where what someone asks for goes to a program that can get it, the list comes from a catalogue that answers at once. Null when it doesn't: MusicBrainz does then. */
    private suspend fun openAlbums(userId:String,query:String,limit:Int,withSongs:Boolean):DiscoverPage<DiscoverItem>? {
        val found=try { withTimeoutOrNull(OPEN_PATIENCE) { ctx.deezer.search(query,ctx.discoverMatcher.heldArtists(userId)) } } catch(_:UpstreamUnavailable) { null } catch(_:UpstreamNotFound) { null } ?: return null
        val albums=openItems(userId,found.value.albums)
        val songs=if(withSongs)openSongs(userId,found.value.songs) else emptyList()
        val lead=if(found.value.wellKnown==null)0 else 1
        val items=albums.take(lead)+songs+albums.drop(lead)
        // Of an artist with more albums than fit, the ones the server lacks are what was asked for.
        val fitting=if(items.size<=limit)items else items.sortedBy { it.availability.status=="held" }.take(limit)
        return DiscoverPage(asked(userId,fitting),null,found.age)
    }
    private fun openItems(userId:String,albums:List<OpenAlbum>)=ids.registerOpen(albums).zip(ctx.discoverMatcher.openAlbums(userId,albums)) { item,held -> item.copy(availability=held) }.let(ctx.firstReleases::ofOpen)
    /** Songs found by name, each with the album it was found on. */
    private fun openSongs(userId:String,hits:List<OpenHit>):List<DiscoverItem> {
        val albums=ids.registerOpen(hits.map { it.on });val here=ctx.discoverMatcher.openSongs(userId,hits)
        return hits.indices.map { index -> val song=hits[index].song;val on=hits[index].on.item;val held=here[index]
            DiscoverItem(id=unknown("deezer-song:${song.id}"),kind=DiscoverKind.Song,title=song.title,artist=song.artist,
                externalIds=listOfNotNull(isrcOrNull(song.isrc)?.let { SONG_ISRC to it },on.externalIds[DEEZER_ALBUM]?.let { DEEZER_ALBUM to it },
                    // A collection's artist isn't the song's.
                    on.externalIds[DEEZER_ARTIST]?.takeIf { SongTitles.sameArtist(song.artist,on.artist.orEmpty()) }?.let { DEEZER_ARTIST to it }).toMap(),
                artworkId=albums[index].artworkId,wishable=isrcOrNull(song.isrc)!=null,availability=if(held==null)Availability() else Availability("held",listOf(held),"name")) }
    }
    /** An album this person asked for goes by the ids of that wish, so the app knows it again whichever catalogue it came from then. */
    private fun asked(userId:String,items:List<DiscoverItem>):List<DiscoverItem> {
        val wishes=ctx.wishlist.list(userId,WishFilter(DiscoverKind.Album)).filter { it.state!="fulfilled" }
        if(wishes.isEmpty())return items
        return items.map { item ->
            if(item.kind!=DiscoverKind.Album)return@map item
            val open=item.externalIds[DEEZER_ALBUM]
            val wish=wishes.firstOrNull { open!=null && it.externalIds[DEEZER_ALBUM]==open } ?: wishes.firstOrNull { SongTitles.album(it.snapshot.title)==SongTitles.album(item.title) && SongTitles.sameArtist(it.snapshot.artist.orEmpty(),item.artist.orEmpty()) }
            if(wish==null)item else item.copy(externalIds=item.externalIds.filterKeys { it==DEEZER_ARTIST }+wish.externalIds)
        }
    }
    /** The complete album behind one in the library that has songs missing; empty where nothing is missing, nobody could fetch it, or the catalogue can't be reached. */
    suspend fun completeAlbum(userId:String,albumId:String):DiscoverPage<DiscoverItem> {
        enabled()
        val item=if(ctx.wishJobs.delivery().to==WishJobs.OFF)null else try { complete.find(userId,albumId) } catch(_:UpstreamUnavailable) { null } catch(_:UpstreamNotFound) { null }
        return DiscoverPage(asked(userId,listOfNotNull(item)),null,CacheAge(System.currentTimeMillis(),0,false))
    }
    /** What an item shown earlier stands for in its catalogue; null for an unknown id. */
    fun albumShown(id:String):String?=ids.item(id)?.takeIf { it.first==DiscoverKind.Album }?.second
    private suspend fun openAlbum(userId:String,id:String):DiscoverAlbumPage {
        val page=ctx.deezer.album(id);val target="deezer:$id"
        val (availability,here)=ctx.discoverMatcher.openAlbum(userId,page.value)
        val shown=asked(userId,listOf(ctx.firstReleases.find(ids.registerOpen(listOf(page.value.album)).single().copy(availability=availability)))).single()
        return DiscoverAlbumPage(withArtist(userId,shown).forPage(),emptyList(),null,openSongs(page,here,target,shown))
    }
    private fun openSongs(page:Cached<OpenAlbumPage>,here:List<LibraryRef?>,target:String,shown:DiscoverItem)=
        DiscoverPage(page.value.songs.zip(here) { song,held -> DiscoverItem(id=unknown("$target:${song.disc}:${song.position}"),kind=DiscoverKind.Song,title=song.title,artist=song.artist,
            externalIds=song.isrc?.let { mapOf(SONG_ISRC to it) }.orEmpty(),artworkId=shown.artworkId,wishable=song.isrc!=null,disc=song.disc,position=song.position,
            availability=if(held==null)Availability() else Availability("held",listOf(held),"name")) },null,page.age)
    /** MusicBrainz's own page if it comes soon; otherwise whichever is there first. MusicBrainz's answer goes on its way either way, for the next time. */
    private suspend fun ownOrStandIn(userId:String,group:String)=coroutineScope {
        val own=async { try { Result.success(albumOf(group)) } catch(e:UpstreamUnavailable) { Result.failure(e) } }
        val soon=withTimeoutOrNull(HEAD_START) { own.await() }
        if(soon?.isSuccess==true)return@coroutineScope soon to null
        val open=async { openStandIn(userId,group) }
        val first=select { own.onAwait { it.isSuccess };open.onAwait { it==null } }
        if(first)own.await().let { if(it.isSuccess) { open.cancel();return@coroutineScope it to null } }
        open.await()?.let { own.cancel();return@coroutineScope null to it }
        own.await() to null
    }
    /** The songs of a MusicBrainz album from the open catalogue, for when MusicBrainz isn't there in time. The page keeps the album's own id, so
     * a request, its answer and the tile that led here still mean the same album. Null when requests are off or the album isn't found there by name. */
    private suspend fun openStandIn(userId:String,group:String):DiscoverAlbumPage? {
        if(ctx.wishJobs.delivery().to==WishJobs.OFF)return null
        val named=ids.shownAlbum(group) ?: return null
        val page=try { withTimeoutOrNull(OPEN_PATIENCE) {
            ctx.deezer.editions(named.title,named.artist.orEmpty())
                .filter { named.primaryType==null || it.item.primaryType==named.primaryType }
                // A single and an album of one name: better no songs yet than the other one's.
                .takeIf { found -> found.distinctBy { it.item.primaryType }.size==1 }
                ?.minWithOrNull(compareBy({ !it.item.title.equals(named.title,ignoreCase=true) },{ !SongTitles.plain(it.item.title) },{ it.item.releaseDate?.take(4)!=named.releaseDate?.take(4) },{ it.tracks }))
                ?.let { ctx.deezer.album(it.item.externalIds.getValue(DEEZER_ALBUM)) }
        } } catch(_:UpstreamUnavailable) { null } catch(_:UpstreamNotFound) { null } ?: return null
        val (byName,here)=ctx.discoverMatcher.openAlbum(userId,page.value)
        val own=ids.register(named).copy(availability=if(byName.libraryItems.isEmpty())ctx.discoverMatcher.match(userId,named) else byName)
        return DiscoverAlbumPage(withArtist(userId,own).forPage(),emptyList(),null,openSongs(page,here,"deezer:${page.value.album.item.externalIds.getValue(DEEZER_ALBUM)}",own))
    }
    /** An album's page leads to its artist: in the library, or else where the album comes from. */
    private fun withArtist(userId:String,item:DiscoverItem)=ctx.discoverMatcher.artist(userId,item.artist,item.externalIds[DiscoverKind.Artist.registryKey]).let { item.copy(artistHeld=it!=null,artistItem=it) }
    private suspend fun openArtist(userId:String,id:String):DiscoverArtistPage {
        val page=ctx.deezer.artist(id);val (own,picture)=ids.registerOpenArtist(id,page.value.picture)
        val held=ctx.discoverMatcher.artist(userId,page.value.name,null)
        return DiscoverArtistPage(DiscoverItem(id=own,kind=DiscoverKind.Artist,title=page.value.name,externalIds=mapOf(DEEZER_ARTIST to id),artworkId=picture?.plus(LARGE),wishable=false,
            availability=if(held==null)Availability() else Availability("held",listOf(held),"name")),DiscoverPage(asked(userId,openItems(userId,page.value.albums)),null,page.age))
    }
    suspend fun shelf(userId:String,id:String,page:PageRequest):DiscoverPage<DiscoverItem> {
        if(id==TOP_SONGS || id==TOP_ALBUMS)return chart(userId,id,page)
        val matching=ctx.discoverMatcher.session(userId)
        return page(userId,"shelf:$id",page,{shelves.shelf(userId,id)},::itemJson,{readItem(it.obj())},{ item ->
            // A row ListenBrainz couldn't tie to MusicBrainz still needs an id of its own: two without one leave a hole in the list.
            project(userId,item,matching=matching).let { if(it.id.isEmpty())it.copy(id=unknown("shelf:$id:"+"${it.artist}: ${it.title}".lowercase())) else it }
        }).let { if(id=="similarArtists")withPictures(it,isFirst=page.cursor==null) else it }.also { page -> page.items.let { fetchAhead(it);openAhead(it) } }
    }
    /** Artists without a picture take the one of their own page in the open catalogue, which MusicBrainz names; never one found by name alone.
     * MusicBrainz is asked one artist at a time, so the first reading comes back later rather than with most of them bare. */
    private suspend fun withPictures(page:DiscoverPage<DiscoverItem>,isFirst:Boolean):DiscoverPage<DiscoverItem> {
        if(ctx.wishJobs.delivery().to==WishJobs.OFF)return page
        val found=page.items.map { item -> background.async { if(item.artworkId!=null)null else try { artistPicture(item) } catch(_:UpstreamUnavailable) { null } catch(_:UpstreamNotFound) { null } } }
        withTimeoutOrNull(OPEN_PATIENCE) { found.awaitAll() }
        if(isFirst && found.take(AT_ONCE).any { !it.isCompleted })throw UpstreamUnavailable(10_000)
        return page.copy(items=page.items.zip(found) { item,picture -> if(!picture.isCompleted)item else picture.await()?.let { item.copy(artworkId=it) } ?: item })
    }
    private suspend fun artistPicture(artist:DiscoverItem):String? {
        val pages=artist.externalIds[DiscoverKind.Artist.registryKey]?.let { ctx.musicBrainz.deezerArtists(it) }.orEmpty()
        if(pages.isEmpty())return null
        return ctx.deezer.artists(artist.title).value.firstOrNull { it.id in pages }?.let { row -> row.picture?.let { ids.registerOpenArtist(row.id,it).second } }
    }
    /** A chart in one page, however long. Nothing where nobody could fetch what isn't here. */
    private suspend fun chart(userId:String,id:String,page:PageRequest):DiscoverPage<DiscoverItem> {
        enabled();if(ctx.wishJobs.delivery().to==WishJobs.OFF)return nothing()
        val (items,age)=if(id==TOP_SONGS)ctx.charts.songs().let { openSongs(userId,it.value.take(page.limit)) to it.age } else ctx.charts.albums().let { asked(userId,openItems(userId,it.value.take(page.limit))) to it.age }
        return DiscoverPage(items,null,age).also { fetchAhead(it.items.take(AT_ONCE)) }
    }
    private fun <T> nothing()=DiscoverPage<T>(emptyList(),null,CacheAge(System.currentTimeMillis(),0,false))
    suspend fun playlistShelf(page:PageRequest):DiscoverPage<PlaylistSummary> {
        enabled();if(ctx.wishJobs.delivery().to==WishJobs.OFF)return nothing()
        val playlists=ctx.deezer.playlists();val shown=playlists.value.take(page.limit)
        return DiscoverPage(shown.zip(ids.registerPlaylists(shown),::summary),null,playlists.age).also { fetchAhead(it.items.take(AT_ONCE).mapNotNull(PlaylistSummary::artworkId)) }
    }
    private fun summary(playlist:OpenPlaylist,picture:String?)=PlaylistSummary("deezer:${playlist.id}",playlist.title,playlist.creator,playlist.tracks,picture)
    /** A playlist of the open catalogue in one page; its songs that are here play from here. */
    private suspend fun openPlaylist(userId:String,id:String):DiscoverPlaylistPage {
        val playlist=ctx.deezer.playlist(id);val (head,songs)=playlist.value
        val items=openSongs(userId,songs).mapIndexed { index,item -> PlaylistEntry(index+1,item) }
        return DiscoverPlaylistPage(summary(head,ids.registerPlaylists(listOf(head)).single()),DiscoverPage(items,null,playlist.age))
    }
    suspend fun playlists(userId:String,query:String,page:PageRequest):DiscoverPage<PlaylistSummary> {
        require(query.codePointCount(0,query.length)<=500)
        return page(userId,"playlists:$query",page,{ctx.listenBrainz.searchPlaylists(query,100)},::summaryJson,{readSummary(it.obj())})
    }
    suspend fun albums(userId:String,artistMbid:String,page:PageRequest,matching:DiscoverMatcher.MatchingSession=ctx.discoverMatcher.session(userId)):DiscoverPage<DiscoverItem> {
        deezerId(artistMbid)?.let { return openArtist(userId,it).albums }
        val mbid=canonicalMbid(artistMbid)
        return page(userId,"albums:$mbid",page,{ctx.musicBrainz.discography(mbid)},::itemJson,{readItem(it.obj())},{project(userId,it,matching=matching)})
    }
    suspend fun artist(userId:String,mbid:String):DiscoverArtistPage {
        enabled();deezerId(mbid)?.let { return openArtist(userId,it) };val item=ctx.musicBrainz.artist(canonicalMbid(mbid))
        val matching=ctx.discoverMatcher.session(userId)
        return DiscoverArtistPage(project(userId,item.value,matching=matching),albums(userId,mbid,PageRequest(),matching))
    }
    suspend fun album(userId:String,mbid:String,releaseId:String?=null):DiscoverAlbumPage {
        enabled();deezerId(mbid)?.let { return openAlbum(userId,it) };val group=canonicalMbid(mbid)
        val (item,metadata)=if(releaseId!=null)albumOf(group) else {
            val (own,standIn)=ownOrStandIn(userId,group);if(standIn!=null)return standIn;own!!.getOrThrow()
        }
        val editions=metadata.value.sortedWith(compareBy<Edition> { it.releaseDate ?: "9999" }.thenBy { it.releaseMbid })
        val selected=if(releaseId==null)editions.firstOrNull() else editions.firstOrNull { it.releaseMbid==canonicalMbid(releaseId) } ?: throw ApiProblem(404,"not-found")
        val matching=ctx.discoverMatcher.session(userId)
        val tracks=if(selected==null)DiscoverPage(emptyList(),null,metadata.age) else albumTracks(userId,group,selected.releaseMbid,PageRequest(ALBUM_SONGS),matching)
        return DiscoverAlbumPage(withArtist(userId,project(userId,item.value,editions,matching)).forPage(),editions,selected?.releaseMbid,tracks)
    }
    private suspend fun albumOf(group:String)=coroutineScope { val album=async { ctx.musicBrainz.album(group) };val editions=ctx.musicBrainz.editions(group);album.await() to editions }
    suspend fun albumTracks(userId:String,groupMbid:String,releaseMbid:String,page:PageRequest,matching:DiscoverMatcher.MatchingSession=ctx.discoverMatcher.session(userId)):DiscoverPage<DiscoverItem> {
        val group=canonicalMbid(groupMbid);val release=canonicalMbid(releaseMbid)
        val art=ids.register(DiscoverItem(kind=DiscoverKind.Album,title="Album",externalIds=mapOf(DiscoverKind.Album.registryKey to group))).artworkId
        return page(userId,"tracks:$group:$release",page,{
            ctx.musicBrainz.editions(group).map { editions ->
                val edition=editions.firstOrNull { it.releaseMbid==release } ?: throw ApiProblem(404,"not-found")
                edition.tracks.map { slot -> DiscoverItem(kind=DiscoverKind.Song,title=slot.title,artist=slot.artist,externalIds=mapOf(DiscoverKind.Album.registryKey to group)+if(slot.recordingMbid==null)emptyMap() else mapOf(DiscoverKind.Song.registryKey to slot.recordingMbid),artworkId=art,wishable=slot.recordingMbid!=null,disc=slot.disc,position=slot.position) }
            }
        },::itemJson,{readItem(it.obj())},{item -> project(userId,item,matching=matching).let { if(it.id.isEmpty())it.copy(id=unknown("release:$release:${it.disc}:${it.position}")) else it }})
    }
    suspend fun playlist(userId:String,mbid:String,page:PageRequest):DiscoverPlaylistPage {
        enabled();deezerId(mbid)?.let { return openPlaylist(userId,it) };val matching=ctx.discoverMatcher.session(userId);val id=canonicalMbid(mbid);val playlist=ctx.listenBrainz.playlist(id)
        val entries=page(userId,"playlist:$id",page,{ctx.listenBrainz.playlist(id).map { it.entries }},{j("position" to it.position,"item" to itemJson(it.item))},{PlaylistEntry(it.obj().requiredText("position").toInt(),readItem(it.obj()["item"]!!.obj()))},{entry ->
            val item=project(userId,entry.item,matching=matching);entry.copy(item=if(item.id.isEmpty())item.copy(id=unknown("playlist:$id:${entry.position}")) else item)
        })
        return DiscoverPlaylistPage(playlist.value.summary,entries)
    }
    private val background=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val fetching=ConcurrentHashMap<String,Deferred<DiscoverImage>>()
    private val waiting=ConcurrentHashMap<String,Int>()
    private val fetchedAhead=ConcurrentHashMap.newKeySet<String>()
    private val ahead=Semaphore(3)
    private val albumsAhead=Semaphore(1)
    fun close() { background.cancel() }
    private fun picture(id:String)=fetching.computeIfAbsent(id) { background.async { try { readArtwork(id) } finally { fetching.remove(id) } } }

    /**
     * A picture comes from somebody else's server and can take a minute, while a device has as few as four connections for
     * everything it asks here. So at most two of a person's requests wait for one, and a second at most. The others hear
     * "not now" at once, the fetching goes on, and the next request finds the picture.
     */
    suspend fun artwork(userId:String,id:String):DiscoverImage {
        val patience=if(waiting.merge(userId,1,Int::plus)!!<=2)1_000L else 100L
        try { return withTimeoutOrNull(patience) { picture(id).await() } ?: throw UpstreamUnavailable(2_000) }
        finally { waiting.computeIfPresent(userId) { _,n -> if(n>1)n-1 else null } }
    }
    /** What a shelf shows is fetched when the shelf is read, a little before its covers are asked for. */
    private fun fetchAhead(items:List<DiscoverItem>)=fetchAhead(items.mapNotNull { it.artworkId })
    @JvmName("fetchPicturesAhead") private fun fetchAhead(pictures:List<String>) {
        val wanted=pictures.filter(fetchedAhead::add)
        for(id in wanted) background.launch { ahead.withPermit { try { picture(id).await() } catch(e:Exception) { fetchedAhead.remove(id);currentCoroutineContext().ensureActive() } } }
    }
    /** The albums a shelf offers that are not here, so that a tap finds their songs also on a day when MusicBrainz takes 10 s for an answer. */
    private fun openAhead(items:List<DiscoverItem>) {
        val wanted=items.filter { it.kind==DiscoverKind.Album && it.availability.status!="held" }.mapNotNull { it.externalIds[DiscoverKind.Album.registryKey] }.filter(fetchedAhead::add)
        for(group in wanted) background.launch { albumsAhead.withPermit { try { albumOf(group) } catch(e:Exception) { fetchedAhead.remove(group);currentCoroutineContext().ensureActive() } } }
    }
    private suspend fun readArtwork(id:String):DiscoverImage {
        // Artwork remains usable from existing references while discovery is disabled.
        val edge=if(id.endsWith(LARGE))PAGE else CoverArtClient.TILE
        val source=ids.artwork(plainArtwork(id)) ?: throw ApiProblem(404,"not-found")
        // An artist resolves through the integrations layer; none found is not-found, so the client keeps its monogram.
        source.artistMbid?.let { mbid ->
            val image=ctx.integrations.artistImage(com.legitimateapps.dulcet.server.integrations.ArtistRef(mbid,""),com.legitimateapps.dulcet.server.integrations.Reach.Catalogue) ?: throw ApiProblem(404,"not-found")
            val tile=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ctx.artwork.sized(image.key,com.legitimateapps.dulcet.server.media.Image(image.bytes,image.contentType),ARTIST_TILE_EDGE) }
            return DiscoverImage(tile.bytes,tile.contentType,CacheAge(System.currentTimeMillis(),0,false),false)
        }
        source.cover?.let { return ctx.discoverArtwork.openCover(it,source.isArtistCover,edge) }
        // The named release's own front image first; an album then falls back to its release group's.
        val release=source.releaseMbid?.let { ctx.discoverArtwork.releaseThumbnail(it,edge) }
        if(release!=null && !release.placeholder) return release
        return source.groupMbid?.let { ctx.discoverArtwork.thumbnail(it,edge) } ?: release ?: throw ApiProblem(404,"not-found")
    }
}
