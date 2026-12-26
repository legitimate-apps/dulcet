package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.media.RequestFiles
import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.catalogSortKey
import com.legitimateapps.dulcet.server.fold
import io.ktor.server.response.respond
import com.legitimateapps.dulcet.server.db.Db
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*
import java.util.UUID

class ApiCatalog(private val ctx: ServerContext) {
    private val codec=CursorCodec(ctx)
    fun itemState(id:String,p:Principal)=ctx.apiUserData.itemState(id,p)
    private fun state(id:String,p:Principal)=JsonObject(itemState(id,p).filterKeys { it !in setOf("itemId","itemType","revision","applied") })
    fun kind(id:String):String? = ctx.db.read {
        listOf("track","album","artist","playlist").firstOrNull { long("SELECT COUNT(*) FROM $it WHERE id=?",id)>0 }
    }
    fun liveReplacements(type:String,ids:List<String>):List<String> = ctx.db.read {
        fun resolve(id:String,seen:Set<String>):List<String> {
            if(id in seen) return emptyList()
            val gone=single("SELECT reason,replaced_by FROM api_identity WHERE type=? AND id=?",type,id) { it.stringOrNull("reason") to it.stringOrNull("replaced_by") }
            if(gone==null || gone.first==null) return listOf(id)
            val next=gone.second?.let { Json.parseToJsonElement(it).jsonArray.map { value -> value.jsonPrimitive.content } } ?: return emptyList()
            return next.flatMap { resolve(it,seen+id) }
        }
        ids.flatMap { resolve(it,emptySet()) }.distinct()
    }
    private fun art(id:String,p:Principal):JsonObject? = ctx.apiMedia.artworkRef(id,p)
    private fun credits(id:String,album:Boolean):List<JsonObject> = ctx.db.read {
        if(album) query("SELECT artist_id,name FROM album_artist WHERE album_id=? ORDER BY position",id) { j("artist" to j("id" to it.string("artist_id"),"name" to it.string("name")),"role" to "albumArtist") }
        else query("SELECT artist_id,name,role FROM track_artist WHERE track_id=? ORDER BY position,role",id) { j("artist" to j("id" to it.string("artist_id"),"name" to it.string("name")),"role" to if(it.string("role")=="albumartist") "albumArtist" else it.string("role")) }
    }
    private fun genreId(name:String):String = ctx.db.read { string("SELECT id FROM api_group_identity WHERE type='genre' AND key=?",name) } ?: ctx.db.write {
        execute("INSERT OR IGNORE INTO api_group_identity(type,key,id) VALUES('genre',?,?)",name,"gen_${UUID.randomUUID()}")
        string("SELECT id FROM api_group_identity WHERE type='genre' AND key=?",name)!!
    }
    private fun genres(id:String,album:Boolean,p:Principal,trackPred:String?=null):List<JsonObject> = ctx.db.read {
        query(if(album) "SELECT DISTINCT g.genre FROM track_genre g JOIN track t ON t.id=g.track_id WHERE t.album_id=? AND ${trackPred ?: ctx.access.catalogPredicate(p.user.id,"track","t")} ORDER BY g.genre" else "SELECT genre FROM track_genre WHERE track_id=? ORDER BY genre",id) { it.string("genre") }
    }.map { j("id" to genreId(it),"name" to it) }
    private fun optional(vararg pairs:Pair<String,Any?>)=j(*pairs.filter { it.second!=null && it.second!="" }.toTypedArray())
    /** The date of the edition at hand, and the year the album first came out where that was another. */
    private fun albumDates(edition:String?,year:Int?):List<Pair<String,String?>> {
        val first=year?.toString()
        return listOf("releaseDate" to (edition ?: first),"originalReleaseDate" to first?.takeIf { edition!=null && !edition.startsWith(it) })
    }
    private fun Db.Session.dates(album:String,year:Int?,p:Principal):List<Pair<String,String?>> =
        albumDates(string("SELECT MAX(t.release_date) FROM track t WHERE t.album_id=? AND ${ctx.access.catalogPredicate(p.user.id,"track","t")}",album),year)
    private class AlbumStats(val tracks:Long,val discs:Long,val duration:Double,val edition:String?)
    fun resource(type:String,id:String,p:Principal):JsonObject? = resource(type,id,p,verified=false,trackPred=null)
    private fun resource(type:String,id:String,p:Principal,verified:Boolean,trackPred:String?):JsonObject? = ctx.db.read {
        if(!verified && !ctx.access.canReadCatalog(p.user.id,type,id)) return@read null
        when(type) {
            "artist" -> single("SELECT * FROM artist WHERE id=?",id) { row ->
                val pred=trackPred ?: ctx.access.catalogPredicate(p.user.id,"track","t")
                j("id" to id,"type" to type,"name" to row.string("name"),"sortName" to row.string("sort_name"),"albumCount" to long("SELECT COUNT(DISTINCT t.album_id) FROM track t JOIN album_artist aa ON aa.album_id=t.album_id WHERE aa.artist_id=? AND $pred",id),"trackCount" to long("SELECT COUNT(DISTINCT t.id) FROM track t JOIN track_artist ta ON ta.track_id=t.id WHERE ta.artist_id=? AND $pred",id),"revision" to ctx.journal.revision(type,id)) + optional("userState" to if("user:read" in p.scopes) state(id,p) else null,"artwork" to art(id,p),"externalIds" to row.stringOrNull("mbz_artist_id")?.let { j("musicbrainzArtistId" to it) })
            }.let { it?.let(::JsonObject) }
            "album" -> single("SELECT * FROM album WHERE id=?",id) { row ->
                val pred=trackPred ?: ctx.access.catalogPredicate(p.user.id,"track","t")
                val stats=single("SELECT COUNT(*) AS tracks,COUNT(DISTINCT COALESCE(disc_no,1)) AS discs,COALESCE(SUM(duration),0) AS duration,MAX(release_date) AS edition FROM track t WHERE album_id=? AND $pred",id) { AlbumStats(it.long("tracks"),it.long("discs"),it.double("duration"),it.stringOrNull("edition")) }!!
                j("id" to id,"type" to type,"title" to row.string("name"),"sortTitle" to row.string("sort_name"),"artistDisplay" to row.string("album_artist"),"credits" to credits(id,true),"isCompilation" to row.bool("compilation"),"trackCount" to stats.tracks,"discCount" to stats.discs,"durationMs" to (stats.duration*1000).toLong(),"addedAt" to iso(row.long("created")),"genres" to genres(id,true,p,pred),"revision" to ctx.journal.revision(type,id)) + optional("userState" to if("user:read" in p.scopes) state(id,p) else null,*albumDates(stats.edition,row.intOrNull("year")).toTypedArray(),"artwork" to art(id,p),"externalIds" to row.stringOrNull("mbz_album_id")?.let { j("musicbrainzReleaseId" to it) })
            }.let { it?.let(::JsonObject) }
            "track" -> single("SELECT ${com.legitimateapps.dulcet.server.media.EFFECTIVE_GAINS}, t.* FROM track t WHERE id=?",id) { row ->
                val atmos = string("SELECT track_id FROM atmos_track WHERE track_id=? LIMIT 1", id) != null
                val audio=optional("atmos" to true.takeIf { atmos }, "codec" to row.stringOrNull("codec"),"container" to container(row.string("suffix")),"bitrate" to row.long("bitrate")*1000,"sampleRate" to row.intOrNull("sample_rate"),"bitDepth" to row.intOrNull("bit_depth"),"channels" to row.intOrNull("channels"),"sizeBytes" to row.long("size"),"lossless" to com.legitimateapps.dulcet.server.isLossless(row.stringOrNull("codec")))
                j("id" to id,"type" to type,"title" to row.string("title"),"album" to j("id" to row.string("album_id"),"title" to row.string("album")),"artistDisplay" to row.string("artist"),"credits" to credits(id,false),"durationMs" to (row.double("duration")*1000).toLong(),"discNumber" to (row.intOrNull("disc_no") ?: 1),"genres" to genres(id,false,p),"audio" to audio,"addedAt" to iso(row.long("created")),"revision" to ctx.journal.revision(type,id)) + optional("userState" to if("user:read" in p.scopes) state(id,p) else null,"sortTitle" to row.stringOrNull("sort_title"),"trackNumber" to row.intOrNull("track_no"),"releaseDate" to (row.stringOrNull("release_date") ?: row.intOrNull("year")?.toString()),"bpm" to row.intOrNull("bpm"),"artwork" to art(id,p),"externalIds" to optional("musicbrainzTrackId" to row.stringOrNull("mbz_track_id"),"musicbrainzRecordingId" to row.stringOrNull("mbz_recording_id")),"loudness" to optional("trackGainDb" to row.doubleOrNull("effective_track_gain"),"trackPeak" to row.doubleOrNull("effective_track_peak"),"albumGainDb" to row.doubleOrNull("effective_album_gain"),"albumPeak" to row.doubleOrNull("effective_album_peak")))
            }.let { it?.let(::JsonObject) }
            "genre" -> string("SELECT key FROM api_group_identity WHERE type='genre' AND id=?",id)?.let { name -> if(long("SELECT COUNT(*) FROM track_genre g JOIN track t ON t.id=g.track_id WHERE g.genre=? AND ${ctx.access.catalogPredicate(p.user.id,"track","t")}",name)==0L) null else j("id" to id,"type" to type,"name" to name,"trackCount" to long("SELECT COUNT(*) FROM track_genre g JOIN track t ON t.id=g.track_id WHERE g.genre=? AND ${ctx.access.catalogPredicate(p.user.id,"track","t")}",name),"albumCount" to long("SELECT COUNT(DISTINCT t.album_id) FROM track t JOIN track_genre g ON t.id=g.track_id WHERE g.genre=? AND ${ctx.access.catalogPredicate(p.user.id,"track","t")}",name),"revision" to ctx.journal.revision(type,id)) }
            "source" -> single("SELECT name FROM music_folder WHERE CAST(id AS TEXT)=?",id) { j("id" to id,"type" to type,"name" to it.string("name"),"trackCount" to long("SELECT COUNT(*) FROM track WHERE CAST(folder_id AS TEXT)=?",id),"revision" to ctx.journal.revision(type,id)) }
            else -> null
        }
    }
    /**
     * What [p] may see. With the parameters of a page it leaves out most of what cannot be on it, so that one
     * album's songs do not take a walk through the whole catalog; [page] still decides on each.
     */
    fun ids(type:String,p:Principal,params:Map<String,String> = emptyMap()):List<String> = ctx.db.read {
        val role=params["role"]?.takeIf { it!="albumArtist" }
        val narrow=when {
            params["ids"]!=null -> "id IN (SELECT value FROM json_each(?))" to json(params["ids"]!!.split(',').distinct()).toString()
            type=="track" && params["albumId"]!=null -> "album_id=?" to params["albumId"]
            type=="track" && params["artistId"]!=null -> "id IN (SELECT track_id FROM track_artist WHERE artist_id=?)" to params["artistId"]
            type=="album" && params["artistId"]!=null && role==null -> "id IN (SELECT album_id FROM album_artist WHERE artist_id=?)" to params["artistId"]
            else -> null
        }
        when(type) {
            "playlist" -> query("SELECT id FROM playlist item WHERE ${ctx.access.playlists.readable(p.user.id,"item")} ORDER BY id") { it.string("id") }
            "artist","album","track" -> query("SELECT id FROM $type item WHERE ${ctx.access.catalogPredicate(p.user.id,type,"item")}${narrow?.let { " AND item.${it.first}" }.orEmpty()} ORDER BY id",*listOfNotNull(narrow?.second).toTypedArray()) { it.string("id") }
            "genre" -> query("SELECT DISTINCT genre FROM track_genre ORDER BY genre") { it.string("genre") }.map(::genreId).filter { ctx.access.canReadCatalog(p.user.id,"genre",it) }
            "source" -> ctx.access.sourceIds(p.user.id).filter { ctx.access.canReadCatalog(p.user.id,"source",it) }
            else -> emptyList()
        }
    }
    // Only page members need full credits, genres and artwork. Candidate projections contain
    // the fields needed to filter/sort; a large walk must not extract every cover on every page.
    private fun candidate(type:String,id:String,p:Principal,includeState:Boolean):JsonObject? = ctx.db.read {
        when(type) {
            "artist" -> single("SELECT name,sort_name FROM artist WHERE id=?",id) { j("name" to it.string("name"),"sortName" to it.string("sort_name")) }
            "album" -> single("SELECT name,sort_name,album_artist,year,created FROM album WHERE id=?",id) { j("title" to it.string("name"),"sortTitle" to it.string("sort_name"),"artistDisplay" to it.string("album_artist"),*dates(id,it.intOrNull("year"),p).toTypedArray(),"addedAt" to iso(it.long("created"))) }
            "track" -> single("SELECT title,sort_title,artist,album_id,album,disc_no,track_no,release_date,year,created FROM track WHERE id=?",id) { j("title" to it.string("title"),"sortTitle" to it.stringOrNull("sort_title"),"artistDisplay" to it.string("artist"),"album" to j("id" to it.string("album_id"),"title" to it.string("album")),"discNumber" to (it.intOrNull("disc_no") ?: 1),"trackNumber" to it.intOrNull("track_no"),"releaseDate" to (it.stringOrNull("release_date") ?: it.intOrNull("year")?.toString()),"originalReleaseDate" to it.intOrNull("year")?.toString(),"addedAt" to iso(it.long("created"))) }
            "playlist" -> single("SELECT name FROM playlist item WHERE id=? AND ${ctx.access.playlists.readable(p.user.id,"item")}",id) { j("name" to it.string("name")) }
            else -> resource(type,id,p)
        }?.let { value -> if(includeState) JsonObject(value+j("userState" to state(id,p))) else value }
    }
    private fun rendered(type:String,id:String,p:Principal):JsonObject? = if(type=="playlist") ctx.apiUserData.resource(type,id,p) else resource(type,id,p)
    private data class Entry(val id:String,val key:List<JsonPrimitive>)
    private fun compare(a:List<JsonPrimitive>,b:List<JsonPrimitive>):Int {
        for(i in a.indices) {
            val av=a[i];val bv=b.getOrNull(i) ?: return 1
            val n=if(av.isString) av.content.compareTo(bv.content) else (av.doubleOrNull ?: 0.0).compareTo(bv.doubleOrNull ?: 0.0)
            if(n!=0) return n
        };return 0
    }
    /** Indexed keyset page for unfiltered alphabetical catalog reads: avoids scanning the whole table per page. */
    private fun indexedPage(type:String,sort:String,p:Principal,limit:Int,queryHash:String,seed:String,after:List<JsonPrimitive>?):JsonObject? {
        val afterKey = after?.takeIf { it.size == 2 && it[0].isString && it[1].isString }
        if (after != null && afterKey == null) return null
        val (table, alias, keyCol, extraWhere) = when {
            type == "track" && sort == "title" -> listOf("track", "t", "title_order", "1=1")
            type == "album" && sort == "title" -> listOf("album", "al", "name_order", "1=1")
            type == "artist" && sort == "name" -> listOf(
                "artist", "ar", "name_order",
                "EXISTS(SELECT 1 FROM track_artist ta JOIN track t ON t.id=ta.track_id WHERE ta.artist_id=ar.id AND ta.role='albumartist' AND ${ctx.access.catalogPredicate(p.user.id, "track", "t")})",
            )
            else -> return null
        }
        val accessWhere = ctx.access.catalogPredicate(p.user.id, type, alias)
        val cursorWhere = if (afterKey != null) " AND ($alias.$keyCol, $alias.id) > (?, ?)" else ""
        val cursorArgs = if (afterKey != null) listOf<Any?>(afterKey[0].content, afterKey[1].content) else emptyList()
        val (rows, total) = ctx.db.read {
            val fetched = query(
                "SELECT $alias.id, $alias.$keyCol AS sort_key FROM $table $alias WHERE ($extraWhere) AND $accessWhere$cursorWhere ORDER BY $alias.$keyCol, $alias.id LIMIT ?",
                *cursorArgs.toTypedArray(), limit + 1,
            ) { it.string("id") to it.string("sort_key") }
            val count = long("SELECT COUNT(*) FROM $table $alias WHERE ($extraWhere) AND $accessWhere")
            fetched to count.toInt()
        }
        val selected = rows.take(limit)
        val next = if (rows.size > limit) codec.encode(j("query" to queryHash, "seed" to seed, "order" to CATALOG_ORDER_VERSION, "key" to listOf(JsonPrimitive(selected.last().second), JsonPrimitive(selected.last().first)))) else null
        return j("items" to selected.mapNotNull { rendered(type, it.first, p) }, "nextCursor" to next, "total" to total)
    }
    private fun matchesText(primary:JsonElement?,artist:JsonElement?,q:String):Boolean = fold("$primary $artist").contains(q)
    private fun releaseYear(original:String?,release:String?):Int? = (original ?: release)?.take(4)?.toIntOrNull()
    private fun sortKey(
        type:String,sort:String,id:String,seed:String,title:String="",sortTitle:String="",artist:String="",order:String="",artistOrder:String="",
        albumTitle:String="",albumId:String="",disc:Int=1,track:Int=0,releaseDate:String?=null,metric:Long=0L,keyOf:(String)->String=::catalogSortKey,
    ):List<JsonPrimitive> = when(sort) {
        "random" -> listOf(JsonPrimitive(hash(seed+id)))
        "name" -> listOf(JsonPrimitive(order.ifEmpty { keyOf(sortTitle.ifEmpty { title }) }))
        "artist" -> listOf(JsonPrimitive(artistOrder.ifEmpty { keyOf(artist) }),JsonPrimitive(if(type=="track" && sortTitle.isNotEmpty()) keyOf(sortTitle) else order.ifEmpty { keyOf(sortTitle.ifEmpty { title }) }))
        "album" -> listOf(JsonPrimitive(keyOf(albumTitle)),JsonPrimitive(albumId),JsonPrimitive(disc),JsonPrimitive(track))
        "-addedAt","-playCount","-lastPlayedAt","-libraryAddedAt","-favoritedAt" -> listOf(JsonPrimitive(-metric))
        "-releaseDate" -> listOf(JsonPrimitive(-(releaseDate?.replace("-","")?.padEnd(8,'0')?.toLongOrNull() ?: 0L)))
        "releaseDate" -> listOf(JsonPrimitive(releaseDate ?: ""))
        // A song by its own title, as the unfiltered page and /rest do; an album by its sort title.
        else -> listOf(JsonPrimitive(order.ifEmpty { keyOf(if(type=="track") title else sortTitle.ifEmpty { title }) }))
    }+JsonPrimitive(id)
    private fun slice(entries:List<Entry>,after:List<JsonPrimitive>?,limit:Int,queryHash:String,seed:String):Pair<List<Entry>,String?> {
        val remaining=if(after==null) entries else entries.filter { compare(it.key,after)>0 }
        val selected=remaining.take(limit)
        return selected to if(remaining.size>limit) codec.encode(j("query" to queryHash,"seed" to seed,"order" to CATALOG_ORDER_VERSION,"key" to selected.last().key)) else null
    }
    private fun filteredPage(type:String,sort:String,p:Principal,params:Map<String,String>,limit:Int,queryHash:String,seed:String,yearRange:IntRange?,wanted:Set<String>?,after:List<JsonPrimitive>?):JsonObject {
        fun empty()=j("items" to emptyList<JsonObject>(),"nextCursor" to null,"total" to 0)
        if(type=="artist" && yearRange!=null) return empty()
        val q=params["q"]?.let(::fold)?.takeIf { it.isNotEmpty() }
        val legacy=if(type=="track") "song" else type
        val alias=when(type) { "track" -> "t"; "album" -> "al"; else -> "ar" }
        return ctx.db.read {
            val where=ArrayList<String>(); val args=ArrayList<Any?>()
            fun add(sql:String,vararg values:Any?) { where+=sql; args.addAll(values) }
            ctx.access.catalogPredicate(p.user.id,type,alias).takeIf { it!="1=1" }?.let { add("($it)") }
            wanted?.let { add("$alias.id IN (SELECT value FROM json_each(?))",json(it.toList()).toString()) }
            var trackPred:String?=null
            fun trackAccess()=trackPred ?: ctx.access.catalogPredicate(p.user.id,"track","t").also { trackPred=it }
            when(params["scope"]) {
                "library" -> when(type) {
                    "track" -> add("t.id IN (SELECT item_id FROM library_item WHERE user_id=? AND item_type='song')",p.user.id)
                    "album" -> add("al.id IN (SELECT item_id FROM library_item WHERE user_id=? AND item_type='album' UNION SELECT t.album_id FROM library_item li JOIN track t ON t.id=li.item_id WHERE li.user_id=? AND li.item_type='song' AND ${trackAccess()})",p.user.id,p.user.id)
                    "artist" -> add("ar.id IN (SELECT item_id FROM library_item WHERE user_id=? AND item_type='artist' UNION SELECT aa.artist_id FROM library_item li JOIN album_artist aa ON aa.album_id=li.item_id JOIN track t ON t.album_id=aa.album_id WHERE li.user_id=? AND li.item_type='album' AND ${trackAccess()} UNION SELECT ta.artist_id FROM library_item li JOIN track_artist ta ON ta.track_id=li.item_id JOIN track t ON t.id=ta.track_id WHERE li.user_id=? AND li.item_type='song' AND ${trackAccess()})",p.user.id,p.user.id,p.user.id)
                }
                "favorites" -> add("$alias.id IN (SELECT item_id FROM annotation WHERE user_id=? AND item_type=? AND starred IS NOT NULL)",p.user.id,legacy)
            }
            fun genreName(id:String)=string("SELECT key FROM api_group_identity WHERE type='genre' AND id=?",id)
            when(type) {
                "track" -> {
                    params["albumId"]?.let { add("t.album_id=?",it) }
                    params["artistId"]?.let { add("t.id IN (SELECT track_id FROM track_artist WHERE artist_id=?)",it) }
                    params["sourceId"]?.let { add("CAST(t.folder_id AS TEXT)=?",it) }
                    params["genreId"]?.let { add("t.id IN (SELECT track_id FROM track_genre WHERE genre=?)",genreName(it) ?: return@read empty()) }
                }
                "album" -> {
                    if(params["artistId"]!=null && params["role"]!=null && params["role"]!="albumArtist") {
                        add("al.id IN (SELECT t.album_id FROM track t JOIN track_artist ta ON t.id=ta.track_id WHERE ta.artist_id=? AND ta.role=? AND ${trackAccess()})",params["artistId"]!!,params["role"]!!)
                    } else params["artistId"]?.let { add("al.id IN (SELECT album_id FROM album_artist WHERE artist_id=?)",it) }
                    params["sourceId"]?.let { add("EXISTS(SELECT 1 FROM track t WHERE t.album_id=al.id AND CAST(t.folder_id AS TEXT)=? AND ${trackAccess()})",it) }
                    params["genreId"]?.let { add("al.id IN (SELECT t.album_id FROM track t JOIN track_genre g ON t.id=g.track_id WHERE g.genre=? AND ${trackAccess()})",genreName(it) ?: return@read empty()) }
                }
                "artist" -> {
                    val dbRole=(params["role"] ?: "albumArtist").let { if(it=="albumArtist") "albumartist" else it }
                    val source=params["sourceId"]
                    add("EXISTS(SELECT 1 FROM track_artist ta JOIN track t ON t.id=ta.track_id WHERE ta.artist_id=ar.id AND ta.role=?${if(source!=null) " AND CAST(t.folder_id AS TEXT)=?" else ""} AND ${trackAccess()})",*listOfNotNull(dbRole,source).toTypedArray())
                }
            }
            if(yearRange!=null) when(type) {
                "track" -> add("(t.year BETWEEN ? AND ? OR t.year>=10000 OR t.year<=-1000 OR (t.year IS NULL AND t.release_date IS NOT NULL AND CAST(substr(t.release_date,1,4) AS INTEGER) BETWEEN ? AND ?))",yearRange.first,yearRange.last,yearRange.first,yearRange.last)
                "album" -> add("(al.year BETWEEN ? AND ? OR al.year IS NULL OR al.year<1000 OR al.year>=10000)",yearRange.first,yearRange.last)
            }
            if(q!=null && '"' !in q && '\\' !in q && (type!="artist" || q !in "null")) add("($alias.search='' OR instr($alias.search,?)>0)",q)
            val (joinSql,joinArgs)=when(sort) {
                "-playCount","-lastPlayedAt","-favoritedAt" -> "LEFT JOIN annotation a ON a.user_id=? AND a.item_type=? AND a.item_id=$alias.id" to listOf<Any?>(p.user.id,legacy)
                "-libraryAddedAt" -> "LEFT JOIN library_item li ON li.user_id=? AND li.item_type=? AND li.item_id=$alias.id" to listOf<Any?>(p.user.id,legacy)
                else -> "" to emptyList()
            }
            val fullEdition=type=="album" && sort in setOf("releaseDate","-releaseDate")
            val editionCol=if(type!="album" || (yearRange==null && !fullEdition)) "" else "(SELECT MAX(t.release_date) FROM track t WHERE t.album_id=al.id AND ${trackAccess()})".let { sub -> if(fullEdition) ",$sub AS edition" else ",CASE WHEN al.year IS NULL OR al.year<1000 OR al.year>=10000 THEN $sub ELSE NULL END AS edition" }
            val metricCol=when(sort) {
                "-addedAt" -> when(type) { "track" -> ",t.created AS m"; "album" -> ",al.created AS m"; else -> ",COALESCE((SELECT MIN(t.created) FROM track_artist ta JOIN track t ON t.id=ta.track_id WHERE ta.artist_id=ar.id AND ${trackAccess()}),0) AS m" }
                "-playCount" -> ",COALESCE(a.play_count,0) AS m"; "-lastPlayedAt" -> ",COALESCE(a.played,0) AS m"; "-favoritedAt" -> ",COALESCE(a.starred,0) AS m"; "-libraryAddedAt" -> ",COALESCE(li.added,0) AS m"; else -> ""
            }
            val baseCols=when(type) {
                "track" -> "t.id,t.title,t.sort_title,t.title_order AS ord,t.artist,'' AS artist_ord,t.album,t.album_id,t.disc_no,t.track_no,t.year,t.release_date"
                "album" -> "al.id,al.name AS title,al.sort_name AS sort_title,al.name_order AS ord,al.album_artist AS artist,al.artist_order AS artist_ord,al.year"
                else -> "ar.id,ar.name AS title,ar.sort_name AS sort_title,ar.name_order AS ord,'' AS artist,'' AS artist_ord"
            }
            val keyCache=HashMap<String,String>(); val needText=sort in setOf("title","name","artist")
            val entries=query("SELECT $baseCols$editionCol$metricCol FROM $type $alias $joinSql WHERE ${where.ifEmpty { listOf("1=1") }.joinToString(" AND ")}",*(joinArgs+args).toTypedArray()) { row ->
                if(q!=null && !matchesText(JsonPrimitive(row.string("title")),if(type=="artist") null else JsonPrimitive(row.string("artist")),q)) return@query null
                val releaseDate=if(type=="album" && (yearRange!=null || fullEdition)) {
                    val first=row.intOrNull("year")?.toString(); val edition=row.stringOrNull("edition")
                    if(yearRange!=null && releaseYear(first?.takeIf { edition!=null && !edition.startsWith(it) },edition ?: first).let { it==null || it !in yearRange }) return@query null
                    edition ?: first
                } else {
                    if(type=="track" && yearRange!=null && releaseYear(row.intOrNull("year")?.toString(),row.stringOrNull("release_date")).let { it==null || it !in yearRange }) return@query null
                    null
                }
                val id=row.string("id")
                Entry(id,sortKey(
                    type,sort,id,seed,title=if(needText) row.string("title") else "",sortTitle=if(needText) row.stringOrNull("sort_title").orEmpty() else "",
                    artist=if(sort=="artist") row.string("artist") else "",order=if(needText) row.string("ord") else "",artistOrder=if(sort=="artist") row.string("artist_ord") else "",
                    albumTitle=if(sort=="album") row.string("album") else "",albumId=if(sort=="album") row.string("album_id") else "",
                    disc=if(sort=="album") row.intOrNull("disc_no") ?: 1 else 1,track=if(sort=="album") row.intOrNull("track_no") ?: 0 else 0,
                    releaseDate=releaseDate,metric=if(metricCol.isNotEmpty()) row.long("m") else 0L,keyOf={ keyCache.getOrPut(it) { catalogSortKey(it) } },
                ))
            }.filterNotNull().sortedWith { a,b -> compare(a.key,b.key) }
            val (selected,next)=slice(entries,after,limit,queryHash,seed)
            val pred=if(selected.isEmpty() || type=="track") null else trackAccess()
            j("items" to selected.mapNotNull { resource(type,it.id,p,verified=true,trackPred=pred) },"nextCursor" to next,"total" to entries.size)
        }
    }
    fun page(type:String,p:Principal,requestParams:Map<String,String>,max:Int=500):JsonObject = page(type,p,requestParams,max,true)
    /** The same page by a walk through the whole catalog. Only a test asks for it, to compare. */
    internal fun walkedPage(type:String,p:Principal,requestParams:Map<String,String>,limit:Int):JsonObject = page(type,p,requestParams+("limit" to "$limit"),limit,false)
    private fun page(type:String,p:Principal,requestParams:Map<String,String>,max:Int,indexed:Boolean):JsonObject {
        val params=requestParams.filterKeys { it in setOf("cursor","limit","scope","sort","ids","albumId","artistId","sourceId","genreId","role","year","q") }
        val limit=params["limit"]?.let { it.toIntOrNull() ?: throw ApiProblem(400,"invalid-request","Invalid limit") } ?: if("q" in params) 20 else 100
        if(limit !in 1..max) throw ApiProblem(400,"invalid-request","Invalid limit")
        if(params["scope"] != null && params["scope"] !in setOf("all","library","favorites")) throw ApiProblem(400,"invalid-request","Invalid scope")
        if(params["scope"] in setOf("library","favorites")) requireScopes(p,"user:read")
        val sort=params["sort"] ?: if(type=="artist" || type in setOf("genre","source","playlist")) "name" else "title"
        val accepted=when(type) { "artist" -> setOf("name","-addedAt","-playCount","-lastPlayedAt","-libraryAddedAt"); "album" -> setOf("title","artist","-addedAt","-releaseDate","releaseDate","-playCount","-lastPlayedAt","-libraryAddedAt","-favoritedAt","random"); "track" -> setOf("title","artist","album","-addedAt","-playCount","-lastPlayedAt","-libraryAddedAt","-favoritedAt","random"); else -> setOf("name") }
        if(sort !in accepted) throw ApiProblem(400,"invalid-request","Unknown sort")
        if(type=="playlist" || sort in setOf("-playCount","-lastPlayedAt","-libraryAddedAt","-favoritedAt")) requireScopes(p,"user:read")
        val query=hash(j("type" to type,"user" to p.user.id,"params" to params.filterKeys { it !in setOf("cursor","limit") }.toSortedMap()).toString())
        val cursor=params["cursor"]?.let(codec::decode)
        if(cursor!=null && cursor["order"]?.jsonPrimitive?.intOrNull!=CATALOG_ORDER_VERSION) throw ApiProblem(410,"cursor-expired")
        if(cursor!=null && cursor["query"]?.jsonPrimitive?.content!=query) throw ApiProblem(400,"invalid-request","Cursor query mismatch")
        val seed=cursor?.get("seed")?.jsonPrimitive?.content ?: RequestFiles.current?.seed ?: UUID.randomUUID().toString()
        val yearRange=params["year"]?.let { raw ->
            val parts=raw.split("..")
            if(parts.size !in 1..2) throw ApiProblem(400,"invalid-request","Invalid year")
            val low=parts.first().toIntOrNull() ?: throw ApiProblem(400,"invalid-request","Invalid year")
            val high=parts.last().toIntOrNull() ?: throw ApiProblem(400,"invalid-request","Invalid year")
            if(low>high) throw ApiProblem(400,"invalid-request","Invalid year")
            low..high
        }
        val wanted=params["ids"]?.split(',')?.toSet()?.also { if(it.size>500) throw ApiProblem(400,"invalid-request","Too many ids") }
        val unfiltered = (params["scope"] == null || params["scope"] == "all") &&
            wanted == null && yearRange == null && params["q"] == null &&
            params["albumId"] == null && params["artistId"] == null && params["sourceId"] == null &&
            params["genreId"] == null && params["role"] == null
        val after=(cursor?.get("key") as? JsonArray)?.map { it.jsonPrimitive }
        if (indexed && unfiltered) {
            indexedPage(type, sort, p, limit, query, seed, after)?.let { return it }
        }
        if (indexed && type in setOf("track", "album", "artist")) return filteredPage(type, sort, p, params, limit, query, seed, yearRange, wanted, after)
        val entries=ids(type,p,params).mapNotNull { id ->
            if(wanted!=null && id !in wanted) return@mapNotNull null
            val value=candidate(type,id,p,sort in setOf("-playCount","-lastPlayedAt","-libraryAddedAt","-favoritedAt")) ?: return@mapNotNull null
            if(params["scope"]=="library" && !inLibrary(type,id,p)) return@mapNotNull null
            if(params["scope"]=="favorites" && itemState(id,p)["favoritedAt"]==JsonNull) return@mapNotNull null
            val matches=ctx.db.read {
                val trackPred=ctx.access.catalogPredicate(p.user.id,"track","t")
                when(type) {
                    "track" -> long("""SELECT COUNT(*) FROM track t WHERE id=? AND (? IS NULL OR album_id=?) AND (? IS NULL OR t.id IN (SELECT track_id FROM track_artist WHERE artist_id=?)) AND (? IS NULL OR CAST(folder_id AS TEXT)=?) AND (? IS NULL OR t.id IN (SELECT track_id FROM track_genre WHERE genre=(SELECT key FROM api_group_identity WHERE type='genre' AND id=?)))""",id,params["albumId"],params["albumId"],params["artistId"],params["artistId"],params["sourceId"],params["sourceId"],params["genreId"],params["genreId"])>0
                    "album" -> (if(params["artistId"]!=null && params["role"]!=null && params["role"]!="albumArtist") {
                        long("SELECT COUNT(*) FROM track t JOIN track_artist ta ON t.id=ta.track_id WHERE t.album_id=? AND ta.artist_id=? AND ta.role=? AND $trackPred",id,params["artistId"],params["role"])>0
                    } else params["artistId"]==null || long("SELECT COUNT(*) FROM album_artist WHERE album_id=? AND artist_id=?",id,params["artistId"])>0) &&
                        long("""SELECT COUNT(*) FROM album a WHERE id=? AND (? IS NULL OR a.id IN (SELECT t.album_id FROM track t WHERE CAST(t.folder_id AS TEXT)=? AND $trackPred)) AND (? IS NULL OR a.id IN (SELECT t.album_id FROM track t JOIN track_genre g ON t.id=g.track_id WHERE g.genre=(SELECT key FROM api_group_identity WHERE type='genre' AND id=?) AND $trackPred))""",id,params["sourceId"],params["sourceId"],params["genreId"],params["genreId"])>0
                    "artist" -> {
                        val role=params["role"] ?: "albumArtist"
                        val dbRole=if(role=="albumArtist") "albumartist" else role
                        long("SELECT COUNT(*) FROM track_artist ta JOIN track t ON t.id=ta.track_id WHERE ta.artist_id=? AND ta.role=? AND (? IS NULL OR CAST(t.folder_id AS TEXT)=?) AND $trackPred",id,dbRole,params["sourceId"],params["sourceId"])>0
                    }
                    else -> true
                }
            }
            if(!matches) return@mapNotNull null
            if(yearRange!=null) {
                val y=releaseYear(value["originalReleaseDate"]?.jsonPrimitive?.contentOrNull,value["releaseDate"]?.jsonPrimitive?.contentOrNull) ?: return@mapNotNull null
                if(y !in yearRange) return@mapNotNull null
            }
            val q=params["q"]?.let(::fold)
            if(q!=null && !matchesText(value["title"] ?: value["name"],value["artistDisplay"],q)) return@mapNotNull null
            val state=value["userState"] as? JsonObject ?: j()
            fun time(field:String)=state[field]?.jsonPrimitive?.contentOrNull?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrDefault(0) } ?: 0
            fun rawText(field:String)=value[field]?.jsonPrimitive?.contentOrNull.orEmpty()
            val metric=when(sort) {
                "-addedAt" -> value["addedAt"]?.jsonPrimitive?.contentOrNull?.let { java.time.Instant.parse(it).toEpochMilli() } ?: ctx.db.read { long("SELECT MIN(created) FROM track_artist ta JOIN track t ON t.id=ta.track_id WHERE ta.artist_id=? AND ${ctx.access.catalogPredicate(p.user.id,"track","t")}",id) }
                "-playCount" -> state["playCount"]?.jsonPrimitive?.longOrNull ?: 0L; "-lastPlayedAt" -> time("lastPlayedAt"); "-libraryAddedAt" -> time("libraryAddedAt"); "-favoritedAt" -> time("favoritedAt"); else -> 0L
            }
            val album=value["album"] as? JsonObject
            Entry(id,sortKey(type,sort,id,seed,title=rawText("title").ifEmpty { rawText("name") },sortTitle=rawText("sortTitle").ifEmpty { rawText("sortName") },artist=rawText("artistDisplay"),albumTitle=album?.get("title")?.jsonPrimitive?.content ?: "",albumId=album?.get("id")?.jsonPrimitive?.content ?: "",disc=value["discNumber"]?.jsonPrimitive?.intOrNull ?: 1,track=value["trackNumber"]?.jsonPrimitive?.intOrNull ?: 0,releaseDate=value["releaseDate"]?.jsonPrimitive?.contentOrNull,metric=metric))
        }.sortedWith { a,b -> compare(a.key,b.key) }
        val (selected,next)=slice(entries,after,limit,query,seed)
        return j("items" to selected.mapNotNull { rendered(type,it.id,p) },"nextCursor" to next,"total" to entries.size)
    }
    private fun inLibrary(type:String,id:String,p:Principal):Boolean=ctx.db.read {
        val dbType=if(type=="track") "song" else type
        val trackPred=ctx.access.catalogPredicate(p.user.id,"track","t")
        long("SELECT COUNT(*) FROM library_item WHERE user_id=? AND item_type=? AND item_id=?",p.user.id,dbType,id)>0 || when(type) {
            "album" -> long("SELECT COUNT(*) FROM library_item li JOIN track t ON t.id=li.item_id WHERE li.user_id=? AND li.item_type='song' AND t.album_id=? AND $trackPred",p.user.id,id)>0
            "playlist" -> long("SELECT COUNT(*) FROM playlist p WHERE p.id=? AND ${ctx.access.playlists.collected(p.user.id,"p")}",id)>0
            "artist" -> long("SELECT COUNT(*) FROM library_item li JOIN album_artist aa ON aa.album_id=li.item_id JOIN track t ON t.album_id=aa.album_id WHERE li.user_id=? AND li.item_type='album' AND aa.artist_id=? AND $trackPred",p.user.id,id)>0 || long("SELECT COUNT(*) FROM library_item li JOIN track_artist ta ON ta.track_id=li.item_id JOIN track t ON t.id=ta.track_id WHERE li.user_id=? AND li.item_type='song' AND ta.artist_id=? AND $trackPred",p.user.id,id)>0
            else -> false
        }
    }
    fun install(plain:Route) {
        val route=plain.whole(ctx)
        for((type,path) in listOf("artist" to "artists","album" to "albums","track" to "tracks","genre" to "genres","source" to "sources")) {
            route.get("/$path") {
                val p=call.principal(ctx,"catalog:read")
                val value=ctx.db.read { call.stamp(ctx,p);page(type,p,call.request.queryParameters.entries().associate { it.key to it.value.first() }) }
                call.send(value)
            }
            if(type in setOf("artist","album","track")) route.get("/$path/{id}") {
                val p=call.principal(ctx,"catalog:read"); val id=call.parameters["id"]!!
                val value=ctx.db.read {
                    call.stamp(ctx,p)
                    val value=resource(type,id,p) ?: return@read null
                    if(type!="album") value else {
                        val params=mapOf("albumId" to id,"sort" to "album","limit" to "500")
                        val tracks=page("track",p,params)
                        val discs=tracks["items"]!!.jsonArray.groupBy { it.jsonObject["discNumber"]!!.jsonPrimitive.int }.map { (n,items) -> j("number" to n,"tracks" to items) }
                        JsonObject(value+j("discs" to discs,"tracksNextCursor" to tracks["nextCursor"]))
                    }
                }
                if(value==null) {
                    val gone=ctx.db.read { single("SELECT reason,replaced_by FROM api_identity WHERE type=? AND id=? AND reason IS NOT NULL",type,id) { it.string("reason") to it.stringOrNull("replaced_by") } }
                    if(gone!=null) {
                        val visible=ctx.db.read { query("SELECT source_id FROM api_catalog_visibility WHERE type=? AND id=?",type,id) { it.string("source_id") }.any { ctx.access.canReadSource(p.user.id,it) } }
                        if(!visible) throw ApiProblem(404,"not-found")
                        val replacements=JsonArray(liveReplacements(type,gone.second?.let { Json.parseToJsonElement(it).jsonArray.map { value -> value.jsonPrimitive.content } } ?: emptyList()).filter { ctx.access.canReadCatalog(p.user.id,type,it) }.map(::JsonPrimitive))
                        if(gone.first=="merged" && replacements.size==1) { call.header("Location",call.apiLocation("/dulcet/v1/$path/${replacements[0].jsonPrimitive.content}")); call.send(JsonNull,308) }
                        else throw ApiProblem(410,"gone",extra=j("replacedBy" to replacements))
                    } else throw ApiProblem(404,"not-found")
                } else call.send(value)
            }
        }
        route.get("/artists/{id}/albums") {
            val p=call.principal(ctx,"catalog:read")
            if(resource("artist",call.parameters["id"]!!,p)==null) throw ApiProblem(404,"not-found")
            val result=ctx.db.read { call.stamp(ctx,p);page("album",p,mapOf("sort" to "-releaseDate")+call.request.queryParameters.entries().associate { it.key to it.value.first() }+mapOf("artistId" to call.parameters["id"]!!)) };call.send(result)
        }
        route.get("/search") {
            val p=call.principal(ctx,"catalog:read")
            val params=call.request.queryParameters.entries().associate { it.key to it.value.first() }
            val q=params["q"] ?: throw ApiProblem(400,"invalid-request","Missing q")
            if(q.isBlank()||q.length>500) throw ApiProblem(400,"invalid-request","Invalid q")
            val types=params["types"]?.split(',') ?: if("user:read" in p.scopes) listOf("artist","album","track","playlist") else listOf("artist","album","track")
            if("playlist" in types) requireScopes(p,"user:read")
            val result=ctx.db.read {
                call.stamp(ctx,p)
                j(*types.mapNotNull { type ->
                    if(type=="playlist") "playlists" to page(type,p,params,100)
                    else if(type in setOf("artist","album","track")) (type+"s") to page(type,p,params,100)
                    else null
                }.toTypedArray())
            };call.send(result)
        }
        // May ask a lyrics service, so it holds no transaction meanwhile: the cursor is taken before, the permission asked again after.
        plain.get("/tracks/{id}/lyrics") {
            val p=call.principal(ctx,"catalog:read");val id=call.parameters["id"]!!;call.stamp(ctx,p)
            if(resource("track",id,p)==null) throw ApiProblem(404,"not-found")
            val texts=ctx.lyrics.forTrack(id).orEmpty()
            ctx.db.read { if(!ctx.access.canReadCatalog(ctx.apiAuth.live(p,"catalog:read").user.id,"track",id)) throw ApiProblem(404,"not-found") }
            call.send(j("trackId" to id,"documents" to texts.map { text -> j("kind" to "main","synced" to text.synced,"language" to text.language,"offsetMs" to text.offsetMillis,"source" to text.source,"lines" to text.lines.map { line -> optional("text" to line.text,"startMs" to line.startMillis) }) }))
        }
    }
}
fun container(suffix:String):String=when(suffix.lowercase()) { "m4a","m4b","mp4","alac" -> "mp4"; "oga","opus","ogg" -> "ogg";else -> suffix.lowercase() }
private const val CATALOG_ORDER_VERSION = 2
