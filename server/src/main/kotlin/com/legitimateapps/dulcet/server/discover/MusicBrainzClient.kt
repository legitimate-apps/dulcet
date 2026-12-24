package com.legitimateapps.dulcet.server.discover

import kotlinx.serialization.json.*

internal fun JsonObject.text(key:String):String?=(get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.requiredText(key:String):String=text(key)?.takeIf { it.isNotBlank() } ?: throw UpstreamUnavailable()
internal fun JsonObject.rows(key:String):JsonArray=get(key) as? JsonArray ?: throw UpstreamUnavailable()
internal fun JsonElement.obj():JsonObject=this as? JsonObject ?: throw UpstreamUnavailable()
internal fun mbidOrNull(value:String?):String?=value?.let { runCatching { canonicalMbid(it) }.getOrNull() }
internal fun JsonObject.artistCredit():String = (get("artist-credit") as? JsonArray)?.joinToString("") { element ->
    val credit=element.obj(); (credit.text("name") ?: (credit["artist"] as? JsonObject)?.text("name").orEmpty())+credit.text("joinphrase").orEmpty()
}.orEmpty()
internal fun JsonObject.relationLinks():List<ExternalLink> = (get("relations") as? JsonArray).orEmpty().mapNotNull { element ->
    val relation=element as? JsonObject ?: return@mapNotNull null
    val url=(relation["url"] as? JsonObject)?.text("resource") ?: return@mapNotNull null
    val uri=runCatching { java.net.URI(url) }.getOrNull() ?: return@mapNotNull null
    if(uri.scheme !in listOf("https","http") || uri.host==null || uri.userInfo!=null) null else ExternalLink(relation.text("type") ?: "website",url)
}

class MusicBrainzClient(private val http:PoliteHttp,private val cache:DiscoverCache,private val settings:DiscoverSettings) {
    init { http.configureOrigin(settings.musicBrainzUrl,settings.musicBrainzMinGapMillis,public=true) }
    private suspend fun <T> load(path:String,query:Map<String,String> = emptyMap(),ttl:Long=DiscoverCache.DAY,decode:(JsonObject)->T):Cached<T> {
        val params=query+mapOf("fmt" to "json")
        return cache.read(CacheKey(settings.musicBrainzUrl,path,params),ttl,{ decode(Json.parseToJsonElement(it.decodeToString()).obj()) }) { if(!settings.enabled)throw UpstreamUnavailable(reason=UpstreamFailure.CacheOnly); patiently { http.get(settings.musicBrainzUrl,path,params) } }
    }
    /** MusicBrainz turns many requests away for a second when everyone asks at once. It says for how long, so that is how long this waits. */
    private suspend fun patiently(ask:suspend()->UpstreamResponse):UpstreamResponse {
        repeat(4) {
            try { return ask() } catch(e:UpstreamUnavailable) {
                val wait=e.retryAfterMillis?.takeIf { it<=2_000 && e.reason in setOf(UpstreamFailure.HttpStatus,UpstreamFailure.Backoff) } ?: throw e
                http.pause(wait.coerceAtLeast(1))
            }
        }
        return ask()
    }
    suspend fun search(kind:DiscoverKind,query:String,offset:Int,limit:Int):Cached<UpstreamPage<DiscoverItem>> {
        require(offset>=0 && limit in 1..100 && query.isNotBlank() && query.length<=1000)
        val entity=when(kind) { DiscoverKind.Artist->"artist"; DiscoverKind.Album->"release-group"; DiscoverKind.Song->"recording" }
        return load("/ws/2/$entity",mapOf("query" to query,"offset" to "$offset","limit" to "$limit"),DiscoverCache.HOUR) { root ->
            val rows=root.rows(when(kind) { DiscoverKind.Artist->"artists"; DiscoverKind.Album->"release-groups"; DiscoverKind.Song->"recordings" })
            val total=root.text("$entity-count")?.toIntOrNull() ?: root.text("count")?.toIntOrNull() ?: throw UpstreamUnavailable()
            require(total>=0)
            UpstreamPage(rows.map { item(it.obj(),kind) },total,offset)
        }
    }
    suspend fun artist(mbid:String)=load("/ws/2/artist/${canonicalMbid(mbid)}",mapOf("inc" to "url-rels")) { item(it,DiscoverKind.Artist) }
    /** The artist's own pages in Deezer's catalogue, as MusicBrainz names them. A name alone can be somebody else's too. */
    suspend fun deezerArtists(mbid:String):List<String> = load("/ws/2/artist/${canonicalMbid(mbid)}",mapOf("inc" to "url-rels"),30*DiscoverCache.DAY) { root ->
        root.relationLinks().mapNotNull { DEEZER_PAGE.matchEntire(it.url)?.groupValues?.get(1) }
    }.value
    suspend fun album(groupMbid:String)=load("/ws/2/release-group/${canonicalMbid(groupMbid)}",mapOf("inc" to "artist-credits+url-rels")) { item(it,DiscoverKind.Album) }
    /** The album a recording is best known from: a studio album before an EP, a single and collections, the earliest of its kind. */
    suspend fun albumOfSong(recordingMbid:String):Cached<DiscoverItem?> = load("/ws/2/recording/${canonicalMbid(recordingMbid)}",mapOf("inc" to "releases+release-groups+artist-credits")) { root ->
        albumsOf(root).minWithOrNull(ORIGINAL)?.album
    }
    data class SongOn(val album:DiscoverItem,val isCollection:Boolean)
    data class Recording(val id:String,val title:String,val artist:String,val albums:List<SongOn>)
    /** The recordings that carry this ISRC, with the albums each is on. */
    suspend fun recordingsWithIsrc(isrc:String):List<Recording> = load("/ws/2/recording",mapOf("query" to "isrc:${requireNotNull(isrcOrNull(isrc))}","limit" to "25")) { root ->
        root.rows("recordings").map { it.obj() }.map { Recording(canonicalMbid(it.requiredText("id")),it.requiredText("title"),it.artistCredit(),albumsOf(it)) }
    }.value
    /** Official releases count before others. A release that comes without its own artists goes by the recording's. */
    private fun albumsOf(recording:JsonObject):List<SongOn> {
        val releases=(recording["releases"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        return releases.filter { it.text("status")=="Official" }.ifEmpty { releases }.mapNotNull { release ->
            val group=release["release-group"] as? JsonObject ?: return@mapNotNull null
            val credit=group["artist-credit"] ?: release["artist-credit"] ?: recording["artist-credit"] ?: JsonArray(emptyList())
            val date=group.text("first-release-date")?.ifBlank { null } ?: release.text("date")?.ifBlank { null }
            SongOn(item(JsonObject(group+mapOf("artist-credit" to credit)+listOfNotNull(date?.let { "first-release-date" to JsonPrimitive(it) })),DiscoverKind.Album).copy(primaryType=group.text("primary-type")),!(group["secondary-types"] as? JsonArray).isNullOrEmpty())
        }
    }
    /** The albums whose editions carry this barcode, however many leading zeros it was written with. */
    suspend fun albumsWithBarcode(barcode:String):List<DiscoverItem> {
        val digits=barcode.trimStart('0');require(digits.isNotEmpty() && digits.all(Char::isDigit))
        val forms=(listOf(digits)+listOf(12,13,14).map { digits.padStart(it,'0') }).distinct()
        return load("/ws/2/release",mapOf("query" to forms.joinToString(" OR ") { "barcode:$it" },"limit" to "25")) { root -> root.rows("releases").mapNotNull { albumOfRelease(it.obj()) } }.value.distinctBy { it.externalIds[DiscoverKind.Album.registryKey] }
    }
    /** The albums whose editions MusicBrainz links to this page. */
    suspend fun albumsLinkedFrom(page:String):List<DiscoverItem> {
        val releases=try { load("/ws/2/url",mapOf("resource" to page,"inc" to "release-rels")) { root ->
            (root["relations"] as? JsonArray).orEmpty().mapNotNull { mbidOrNull(((it as? JsonObject)?.get("release") as? JsonObject)?.text("id")) }
        }.value } catch(_:UpstreamNotFound) { return emptyList() }
        return releases.distinct().take(3).mapNotNull { release -> load("/ws/2/release/$release",mapOf("inc" to "artist-credits+release-groups")) { listOfNotNull(albumOfRelease(it)) }.value.firstOrNull() }.distinctBy { it.externalIds[DiscoverKind.Album.registryKey] }
    }
    /** Albums of exactly this name by this artist, of this type where it is known; live recordings, compilations and the like only when nothing else is called that. */
    suspend fun albumsNamed(title:String,artist:String,type:String?):List<DiscoverItem> {
        fun quoted(text:String)="\""+text.replace("\\","\\\\").replace("\"","\\\"")+"\""
        val found=load("/ws/2/release-group",mapOf("query" to "releasegroup:${quoted(SongTitles.albumWords(title))} AND artist:${quoted(artist)}","limit" to "100")) { root ->
            root.rows("release-groups").map { it.obj() }.map { item(it,DiscoverKind.Album).copy(primaryType=it.text("primary-type")) to (it["secondary-types"] as? JsonArray).isNullOrEmpty() }
        }.value.filter { (album,_) -> SongTitles.album(album.title)==SongTitles.album(title) && SongTitles.sameArtist(album.artist.orEmpty(),artist) && (type==null || album.primaryType==type) }
        return found.filter { it.second }.ifEmpty { found }.map { it.first }
    }
    private fun albumOfRelease(release:JsonObject):DiscoverItem? {
        val group=release["release-group"] as? JsonObject ?: return null
        return item(if(group["artist-credit"]!=null)group else JsonObject(group+("artist-credit" to (release["artist-credit"] ?: JsonArray(emptyList())))),DiscoverKind.Album)
    }
    suspend fun discography(artistMbid:String):Cached<List<DiscoverItem>> {
        val parts=mutableListOf<Cached<UpstreamPage<DiscoverItem>>>()
        var offset=0
        do {
            val page=load("/ws/2/release-group",mapOf("artist" to canonicalMbid(artistMbid),"inc" to "artist-credits","limit" to "100","offset" to "$offset")) { root ->
                UpstreamPage(root.rows("release-groups").map { item(it.obj(),DiscoverKind.Album) },root.text("release-group-count")?.toIntOrNull() ?: throw UpstreamUnavailable(),offset)
            }
            if(page.value.total<0 || (page.value.items.isEmpty() && offset<page.value.total)) throw UpstreamUnavailable()
            parts+=page; offset+=page.value.items.size
            if(parts.size>1000) throw UpstreamUnavailable()
        } while(offset<parts.last().value.total)
        val rows=parts.flatMap { it.value.items }.distinctBy { it.externalIds[DiscoverKind.Album.registryKey] }
            .sortedWith(compareByDescending<DiscoverItem> { it.releaseDate ?: "" }.thenBy { it.externalIds[DiscoverKind.Album.registryKey] })
        return combineCached(parts,rows)
    }
    suspend fun editions(groupMbid:String):Cached<List<Edition>> {
        val group=canonicalMbid(groupMbid); val parts=mutableListOf<Cached<UpstreamPage<Edition>>>(); var offset=0
        do {
            val page=load("/ws/2/release",mapOf("release-group" to group,"inc" to "recordings+artist-credits+release-groups","limit" to "100","offset" to "$offset")) { root ->
                UpstreamPage(root.rows("releases").map { edition(it.obj(),group) },root.text("release-count")?.toIntOrNull() ?: throw UpstreamUnavailable(),offset)
            }
            if(page.value.total<0 || (page.value.items.isEmpty() && offset<page.value.total)) throw UpstreamUnavailable()
            parts+=page; offset+=page.value.items.size
            if(parts.size>1000) throw UpstreamUnavailable()
        } while(offset<parts.last().value.total)
        return combineCached(parts,parts.flatMap { it.value.items }.distinctBy { it.releaseMbid })
    }
    suspend fun release(releaseMbid:String)=load("/ws/2/release/${canonicalMbid(releaseMbid)}",mapOf("inc" to "recordings+artist-credits+release-groups+url-rels")) { edition(it,null) }
    val enabled get() = settings.enabled
    /** When the album that [releaseMbid] is an edition of first came out; null when MusicBrainz has no date. */
    suspend fun firstReleaseDate(releaseMbid:String):Cached<String?> = load("/ws/2/release/${canonicalMbid(releaseMbid)}",mapOf("inc" to "release-groups"),30*DiscoverCache.DAY) { root ->
        (root["release-group"] as? JsonObject ?: throw UpstreamUnavailable()).text("first-release-date")?.ifBlank { null }
    }
    /** The same for up to [BATCH] releases in one request, with whether the album is a compilation; one MusicBrainz does not know is left out. */
    suspend fun firstReleases(releaseMbids:List<String>):Map<String,FirstRelease> {
        require(releaseMbids.size in 1..BATCH)
        val wanted=releaseMbids.map(::canonicalMbid).toSortedSet()
        return load("/ws/2/release-group",mapOf("query" to wanted.joinToString(" OR ","reid:(",")"),"limit" to "100")) { root ->
            root.rows("release-groups").flatMap { element ->
                val group=element.obj()
                val compilation=(group["secondary-types"] as? JsonArray).orEmpty().any { (it as? JsonPrimitive)?.contentOrNull=="Compilation" }
                val first=FirstRelease(group.text("first-release-date")?.ifBlank { null },compilation)
                (group["releases"] as? JsonArray).orEmpty().mapNotNull { mbidOrNull((it as? JsonObject)?.text("id")) }.filter { it in wanted }.map { it to first }
            }.toMap()
        }.value
    }
    data class FirstRelease(val date:String?,val compilation:Boolean)
    companion object {
        const val BATCH=50
        private val DEEZER_PAGE=Regex("https?://(?:www\\.)?deezer\\.com/(?:[a-z]{2}/)?artist/(\\d{1,20})/?")
        /** The album a recording is best known from comes first: a studio album before an EP, a single and collections, the earliest of its kind. */
        internal val ORIGINAL=compareBy<SongOn>({ it.isCollection },{ when(it.album.primaryType) { "Album"->0;"EP"->1;"Single"->2;else->3 } },{ it.album.releaseDate ?: "9999" })
    }
    private fun item(root:JsonObject,kind:DiscoverKind):DiscoverItem {
        val id=canonicalMbid(root.requiredText("id")); val date=root.text("first-release-date")
        val ids=mutableMapOf(kind.registryKey to id)
        (root["artist-credit"] as? JsonArray)?.firstOrNull()?.let { credit -> mbidOrNull((credit.obj()["artist"] as? JsonObject)?.text("id"))?.let { ids[DiscoverKind.Artist.registryKey]=it } }
        return DiscoverItem(kind=kind,title=root.requiredText(if(kind==DiscoverKind.Artist) "name" else "title"),artist=if(kind==DiscoverKind.Artist) null else root.artistCredit(),year=date?.take(4)?.toIntOrNull(),releaseDate=date,externalIds=ids,links=root.relationLinks())
    }
    private fun edition(root:JsonObject,expectedGroup:String?):Edition {
        val group=canonicalMbid((root["release-group"] as? JsonObject)?.requiredText("id") ?: throw UpstreamUnavailable())
        if(expectedGroup!=null && group!=expectedGroup) throw UpstreamUnavailable()
        val media=root.rows("media")
        val tracks=media.flatMap { element ->
            val medium=element.obj(); val disc=medium.text("position")?.toIntOrNull() ?: throw UpstreamUnavailable()
            val slots=medium.rows("tracks"); val count=medium.text("track-count")?.toIntOrNull() ?: throw UpstreamUnavailable()
            if(count!=slots.size || disc<1) throw UpstreamUnavailable()
            slots.map { element ->
                val track=element.obj(); val recording=track["recording"] as? JsonObject ?: throw UpstreamUnavailable()
                val position=track.text("position")?.toIntOrNull()?.takeIf { it>0 } ?: throw UpstreamUnavailable()
                EditionTrack(disc,position,mbidOrNull(recording.text("id")),track.text("title") ?: recording.requiredText("title"),track.artistCredit().ifBlank { recording.artistCredit().ifBlank { root.artistCredit() } },track.text("length")?.toLongOrNull() ?: recording.text("length")?.toLongOrNull())
            }
        }
        return Edition(canonicalMbid(root.requiredText("id")),group,tracks,root.relationLinks(),root.text("date"))
    }
}
