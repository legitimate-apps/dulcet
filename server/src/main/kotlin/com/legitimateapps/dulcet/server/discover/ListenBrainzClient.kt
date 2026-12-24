package com.legitimateapps.dulcet.server.discover

import kotlinx.serialization.json.*

class ListenBrainzClient(private val http:PoliteHttp,private val cache:DiscoverCache,private val settings:DiscoverSettings) {
    companion object {
        /** The longest popularity answer seen is 12 MB, for Johann Sebastian Bach (14,573 recordings); only a fraction of it is stored. */
        private const val POPULARITY_BYTES=32*1024*1024
        const val COVER_ART_RELEASE="coverArtArchiveReleaseId"; const val SIMILAR_ALGORITHM="session_based_days_7500_session_300_contribution_5_threshold_10_limit_100_filter_True_skip_30"
    }
    init { listOf(settings.listenBrainzUrl,settings.listenBrainzLabsUrl).forEach { http.configureOrigin(it,1_000,public=true) } }
    /** ListenBrainz's gateway sometimes answers an API call with a "Verifying your browser" page and status 200. That is
     * a refusal, not an answer that failed to parse: what is stored stays, and the next lookup asks again. */
    private suspend fun fetch(base:String,path:String,query:Map<String,String>,maxBytes:Int=8*1024*1024,authorization:String?=null):UpstreamResponse {
        val response=http.get(base,path,query,maxBytes,authorization=authorization)
        if(response.headers["content-type"]?.firstOrNull()?.startsWith("text/html",ignoreCase=true)==true && response.status==200) throw UpstreamUnavailable(reason=UpstreamFailure.BrowserCheck)
        return response
    }
    private suspend fun <T> load(path:String,query:Map<String,String>,ttl:Long,base:String=settings.listenBrainzUrl,decode:(JsonElement)->T)=
        cache.read(CacheKey(base,path,query),ttl,{ decode(Json.parseToJsonElement(it.decodeToString())) }) { if(!settings.enabled)throw UpstreamUnavailable(reason=UpstreamFailure.CacheOnly); fetch(base,path,query) }
    suspend fun trending(kind:DiscoverKind):Cached<List<DiscoverItem>> {
        val entity=when(kind) { DiscoverKind.Artist->"artists"; DiscoverKind.Album->"release-groups"; DiscoverKind.Song->"recordings" }
        return load("/1/stats/sitewide/$entity",mapOf("range" to "week"),6*DiscoverCache.HOUR) { element ->
            val payload=element.obj()["payload"]?.obj() ?: throw UpstreamUnavailable()
            payload.rows(entity.replace('-','_')).map { source ->
                val row=source.obj()
                val id=mbidOrNull(row.text(when(kind) { DiscoverKind.Artist->"artist_mbid"; DiscoverKind.Album->"release_group_mbid"; DiscoverKind.Song->"recording_mbid" }))
                val title=row.requiredText(when(kind) { DiscoverKind.Artist->"artist_name"; DiscoverKind.Album->"release_group_name"; DiscoverKind.Song->"track_name" })
                val ids=mutableMapOf<String,String>(); if(id!=null) ids[kind.registryKey]=id
                (row["artist_mbids"] as? JsonArray)?.firstOrNull()?.jsonPrimitive?.contentOrNull?.let(::mbidOrNull)?.let { ids[DiscoverKind.Artist.registryKey]=it }
                // ListenBrainz names the release whose Cover Art Archive front image it knows. Albums and songs
                // both show that cover; artists have no Cover Art Archive image.
                if(kind!=DiscoverKind.Artist) mbidOrNull(row.text("caa_release_mbid"))?.let { ids[COVER_ART_RELEASE]=it }
                DiscoverItem(kind=kind,title=title,artist=if(kind==DiscoverKind.Artist) null else row.text("artist_name"),externalIds=ids,wishable=id!=null,listenCount=row.text("listen_count")?.toLongOrNull() ?: throw UpstreamUnavailable())
            }
        }
    }
    suspend fun freshReleases(days:Int=7):Cached<List<DiscoverItem>> {
        require(days==7)
        return load("/1/explore/fresh-releases/",mapOf("days" to "$days"),6*DiscoverCache.HOUR) { element ->
            (element.obj()["payload"]?.obj() ?: throw UpstreamUnavailable()).rows("releases").mapNotNull { source ->
                val row=source.obj(); val group=mbidOrNull(row.text("release_group_mbid")) ?: return@mapNotNull null
                val ids=mutableMapOf(DiscoverKind.Album.registryKey to group)
                mbidOrNull(row.text("release_mbid"))?.let { ids["musicbrainzReleaseId"]=it }
                mbidOrNull(row.text("caa_release_mbid"))?.let { ids[COVER_ART_RELEASE]=it }
                row.text("caa_id")?.let { ids["coverArtArchiveId"]=it }
                (row["artist_mbids"] as? JsonArray)?.firstOrNull()?.jsonPrimitive?.contentOrNull?.let(::mbidOrNull)?.let { ids[DiscoverKind.Artist.registryKey]=it }
                val date=row.text("release_date")
                DiscoverItem(kind=DiscoverKind.Album,title=row.requiredText("release_name"),artist=row.text("artist_credit_name"),releaseDate=date,year=date?.take(4)?.toIntOrNull(),externalIds=ids,artistMbids=(row["artist_mbids"] as? JsonArray).orEmpty().mapNotNull { mbidOrNull((it as? JsonPrimitive)?.contentOrNull) },primaryType=row.text("release_group_primary_type"))
            }.distinctBy { it.externalIds[DiscoverKind.Album.registryKey] }
        }
    }
    /**
     * An artist's recordings by all-time listen count, most listened first. ListenBrainz refuses this
     * endpoint without a user token, so it is used only when the operator configured one; the token
     * rides in the header and is not part of the cache key. Popularity moves slowly: a week's cache.
     */
    val popularityConfigured:Boolean get()=settings.enabled && settings.listenBrainzAuthorization!=null
    private fun popularityKey(artistMbid:String)=CacheKey(settings.listenBrainzUrl,"/1/popularity/top-recordings-for-artist/${canonicalMbid(artistMbid)}",emptyMap())
    private fun decodePopularity(bytes:ByteArray):List<PopularRecording> {
        val rows=Json.parseToJsonElement(bytes.decodeToString()) as? JsonArray ?: throw UpstreamUnavailable()
        return rows.mapNotNull { source ->
            val row=source as? JsonObject ?: return@mapNotNull null
            val title=row.text("recording_name") ?: return@mapNotNull null
            PopularRecording(mbidOrNull(row.text("recording_mbid")),title,row.text("total_listen_count")?.toLongOrNull() ?: 0,row.text("total_user_count")?.toLongOrNull() ?: 0)
        }
    }
    /** Only the fields [decodePopularity] reads. The full answer averages about 290 KB an artist, so a library of a
     * thousand artists overran the shared cache budget and each refresh evicted another artist's answer. */
    private fun compactPopularity(response:UpstreamResponse):UpstreamResponse {
        if(response.status!=200) return response
        // An answer that does not parse is passed on as it came, for the cache to report.
        val rows=runCatching { Json.parseToJsonElement(response.body.decodeToString()) as? JsonArray }.getOrNull() ?: return response
        val kept=listOf("recording_mbid","recording_name","total_listen_count","total_user_count")
        return response.copy(body=JsonArray(rows.map { row -> (row as? JsonObject)?.let { JsonObject(it.filterKeys { name -> name in kept }) } ?: row }).toString().toByteArray())
    }
    suspend fun topRecordingsForArtist(artistMbid:String):Cached<List<PopularRecording>>? {
        val authorization=settings.listenBrainzAuthorization ?: return null
        val key=popularityKey(artistMbid)
        return cache.read(key,7*DiscoverCache.DAY,::decodePopularity) { if(!settings.enabled)throw UpstreamUnavailable(reason=UpstreamFailure.CacheOnly); compactPopularity(fetch(key.baseUrl,key.path,emptyMap(),POPULARITY_BYTES,authorization)) }
    }
    /** The stored answer only, marked stale past its week; no lock, no network call. */
    fun cachedTopRecordingsForArtist(artistMbid:String):Cached<List<PopularRecording>>? =
        if(!popularityConfigured) null else cache.peek(popularityKey(artistMbid),7*DiscoverCache.DAY,::decodePopularity)
    private fun similarKey(seedMbid:String)=CacheKey(settings.listenBrainzLabsUrl,"/similar-artists/json",mapOf("artist_mbids" to canonicalMbid(seedMbid),"algorithm" to SIMILAR_ALGORITHM))
    private fun decodeSimilar(element:JsonElement):List<DiscoverItem> {
        val rows=element as? JsonArray ?: throw UpstreamUnavailable()
        return rows.mapNotNull { source ->
            val row=source.obj(); val id=mbidOrNull(row.text("artist_mbid")) ?: return@mapNotNull null
            DiscoverItem(kind=DiscoverKind.Artist,title=row.requiredText("name"),externalIds=mapOf(DiscoverKind.Artist.registryKey to id))
        }
    }
    val enabled:Boolean get()=settings.enabled
    suspend fun similarArtists(seedMbid:String):Cached<List<DiscoverItem>> = similarKey(seedMbid).let { load(it.path,it.query,7*DiscoverCache.DAY,it.baseUrl,::decodeSimilar) }
    /** The stored answer only, marked stale past its week; no lock, no network call. */
    fun cachedSimilarArtists(seedMbid:String):Cached<List<DiscoverItem>>? =
        if(!settings.enabled) null else cache.peek(similarKey(seedMbid),7*DiscoverCache.DAY) { decodeSimilar(Json.parseToJsonElement(it.decodeToString())) }
    suspend fun searchPlaylists(query:String,count:Int):Cached<List<PlaylistSummary>> {
        require(query.length<=1000 && count in 1..100)
        return load("/1/playlist/search",mapOf("query" to query,"count" to "$count"),DiscoverCache.HOUR) { element ->
            element.obj().rows("playlists").map { source -> summary(source.obj()["playlist"]?.obj() ?: throw UpstreamUnavailable(),null) }
        }
    }
    suspend fun playlist(mbid:String):Cached<DiscoverPlaylist> {
        val id=canonicalMbid(mbid)
        return load("/1/playlist/$id",emptyMap(),DiscoverCache.DAY) { element ->
            val root=element.obj()["playlist"]?.obj() ?: throw UpstreamUnavailable()
            val entries=root.rows("track").mapIndexed { index,source ->
                val row=source.obj()
                val identifiers=when(val value=row["identifier"]) { is JsonArray->value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }; is JsonPrimitive->listOf(value.content); else->emptyList() }
                val recording=identifiers.firstNotNullOfOrNull { identifier ->
                    val uri=runCatching { java.net.URI(identifier) }.getOrNull()
                    if(uri?.host in listOf("musicbrainz.org","www.musicbrainz.org") && uri?.path?.startsWith("/recording/")==true) mbidOrNull(uri.path.removePrefix("/recording/").trimEnd('/')) else null
                }
                PlaylistEntry(index+1,DiscoverItem(kind=DiscoverKind.Song,title=row.requiredText("title"),artist=row.text("creator"),externalIds=if(recording==null) emptyMap() else mapOf(DiscoverKind.Song.registryKey to recording),wishable=recording!=null))
            }
            DiscoverPlaylist(summary(root,id).copy(trackCount=entries.size),entries)
        }
    }
    private fun summary(root:JsonObject,fallback:String?):PlaylistSummary {
        val raw=root.text("identifier")
        val id=raw?.let { runCatching { canonicalMbid(java.net.URI(it).path.trimEnd('/').substringAfterLast('/')) }.getOrNull() } ?: fallback ?: throw UpstreamUnavailable()
        return PlaylistSummary(id,root.requiredText("title"),root.text("creator"),(root["track"] as? JsonArray)?.size ?: (root["extension"] as? JsonObject)?.values?.firstNotNullOfOrNull { (it as? JsonObject)?.text("track_count")?.toIntOrNull() })
    }
}
