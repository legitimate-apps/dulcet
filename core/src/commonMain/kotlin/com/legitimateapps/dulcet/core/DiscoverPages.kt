package com.legitimateapps.dulcet.core

import io.ktor.http.Url
import kotlinx.coroutines.*
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlin.time.Clock

private const val HOME_SNAPSHOT_MAX_AGE_MILLIS = 30 * 60 * 1000L

internal object DiscoverRoutePolicy {
    fun libraryTarget(item: DiscoverItem): DiscoverLibraryRef? {
        if (item.availability.status != "held") return null
        if (item.kind !in setOf("artist","album","song")) return null
        if (item.kind == "album" && item.availability.completeness != "known") return null
        return item.availability.libraryItems.singleOrNull()?.takeIf {it.type==item.kind}
    }
    fun safeLink(value: String): Boolean = try {
        val url=Url(value)
        url.protocol.name in setOf("http","https") && url.host.isNotBlank() && url.user.isNullOrEmpty() && url.password.isNullOrEmpty()
    } catch (_: Exception) {false}
}

/** Page completions are one-shot. A new edition revokes old edition operations before delivery. */
internal class DiscoverPages(
    private val scope: CoroutineScope,
    private val transport: DiscoverTransport,
    private val store: DiscoverStore,
    private val online: () -> Boolean,
    private val active: () -> Boolean = {true},
    private val backoff: DiscoverBackoff = DiscoverBackoff({Clock.System.now().toEpochMilliseconds()}),
    private val constrained: () -> Boolean = {false},
) {
    private var closed=false
    private val operations=mutableSetOf<PageOperation<*>>()
    private val editions=mutableMapOf<String,String?>()
    // Requested identity is separate from the default edition resolved by a response. Two
    // presentations may read the same album while a navigation stack is replaced.
    private val requestedEditions=mutableMapOf<String,String?>()
    private val epochs=mutableMapOf<String,Long>()
    private val albumOperations=mutableMapOf<String,MutableSet<DiscoverOperation>>()

    fun artist(mbid: String, completion: (DiscoverResult<DiscoverArtist>)->Unit): DiscoverOperation = json(
        "artist:$mbid",DiscoverArtist.serializer(),{it.copy(albums=it.albums.asDeviceCached())},completion) {transport.artist(mbid)}
    fun artistAlbums(mbid: String,cursor: String?,completion: (DiscoverResult<DiscoverPage>)->Unit): DiscoverOperation = json(
        "artist-albums:$mbid:$cursor",DiscoverPage.serializer(),{it.asDeviceCached()},completion) {transport.artistAlbums(mbid,cursor)}
    fun album(mbid: String,releaseId: String?,completion: (DiscoverResult<DiscoverAlbum>)->Unit): DiscoverOperation {
        val changed=mbid !in requestedEditions || requestedEditions[mbid]!=releaseId
        val epoch=if(changed) (epochs[mbid] ?: 0)+1 else epochs.getValue(mbid)
        if(changed) {
            epochs[mbid]=epoch;requestedEditions[mbid]=releaseId;editions[mbid]=releaseId
            albumOperations.remove(mbid)?.toList()?.forEach {it.cancel()}
        }
        val op=json("album:$mbid:$releaseId",DiscoverAlbum.serializer(),{it.copy(tracks=it.tracks.asDeviceCached())}, { result ->
            if(result is DiscoverResult.Value && epochs[mbid]==epoch) editions[mbid]=result.value.selectedReleaseId
            completion(result)
        },{epochs[mbid]==epoch}) {transport.album(mbid,releaseId)}
        if(op is PageOperation<*> && !op.done) albumOperations.getOrPut(mbid){mutableSetOf()}.add(op)
        return op
    }
    fun albumTracks(mbid: String,releaseId: String,cursor: String?,completion: (DiscoverResult<DiscoverPage>)->Unit): DiscoverOperation {
        if (mbid !in epochs) {epochs[mbid]=1;editions[mbid]=releaseId;requestedEditions[mbid]=releaseId}
        val epoch=epochs[mbid]
        val op=json("album-tracks:$mbid:$releaseId:$cursor",DiscoverPage.serializer(),{it.asDeviceCached()},completion,
            {epochs[mbid]==epoch && editions[mbid]==releaseId}) {transport.albumTracks(mbid,releaseId,cursor)}
        if(op is PageOperation<*> && !op.done) albumOperations.getOrPut(mbid){mutableSetOf()}.add(op)
        return op
    }
    fun completeAlbum(id: String,completion: (DiscoverResult<DiscoverPage>)->Unit): DiscoverOperation = json(
        "complete-album:$id",DiscoverPage.serializer(),{it.asDeviceCached()},completion) {transport.completeAlbum(id)}
    fun cachedShelf(id: String): DiscoverShelfPage? = store.read(shelfKey(id, null, homeLimit(id)))?.let {
        runCatching { Json.decodeFromString(DiscoverShelfPage.serializer(), it.decodeToString()).let { page -> page.copy(age=page.age.copy(fromDeviceCache=true)) } }.getOrNull()
    }
    fun needsHomeRefresh(page: DiscoverShelfPage?, nowMillis: Long): Boolean =
        page == null || page.age.stale || page.refreshError != null ||
            nowMillis - page.age.receivedAtMillis >= HOME_SNAPSHOT_MAX_AGE_MILLIS ||
            (!constrained() && homeArtwork(page).any { !store.hasRead("artwork:$it") }) ||
            page.items.any { it.artworkId == null && it.kind == "artist" && it.target != null }

    private fun shelfKey(id: String, cursor: String?, limit: Int) = "shelf:${id.length}:$id:${cursor?.let { "${it.length}:$it" } ?: "null"}:$limit"
    private fun listKey(type: String, id: String, cursor: String?) = shelfKey("$type:$id", cursor, 20)
    /**
     * How many of a shelf Home reads. New releases are sorted with the artists the server holds first, and New shows only
     * those, so it reads past the first dozen: a live server held the artists of 16 (2026-12-19).
     */
    fun homeLimit(id: String) = when(id) { "newReleases" -> 40; in discoverCharts -> 50; else -> HOME_ITEMS }
    /** The covers Home saves ahead of scrolling: the first dozen, and every one New can show. */
    fun homeArtwork(page: DiscoverShelfPage) = page.items.filterIndexed {index,item -> index < HOME_ITEMS || item.artistHeld}.mapNotNull {it.artworkId} +
        page.playlists.take(HOME_ITEMS).mapNotNull {it.artworkId}
    private companion object {const val HOME_ITEMS = 12}
    fun shelf(id: String, cursor: String?, completion: (DiscoverResult<DiscoverShelfPage>)->Unit, limit: Int = if(id in discoverCharts) homeLimit(id) else 20,
        valid: ()->Boolean = {true}): DiscoverOperation = json(
        shelfKey(id,cursor,limit), DiscoverShelfPage.serializer(), {it.copy(age=it.age.copy(fromDeviceCache=true))}, completion,
        valid=valid, cachedFailure={value,error -> value.copy(age=value.age.copy(fromDeviceCache=true),refreshError=error)}) {transport.shelf(id,cursor,limit)}
    fun playlists(query: String, cursor: String?, completion: (DiscoverResult<DiscoverPlaylistList>)->Unit): DiscoverOperation = json(
        listKey("playlists",query,cursor), DiscoverPlaylistList.serializer(), {it.copy(age=it.age.copy(fromDeviceCache=true))}, completion,
        cachedFailure={value,error -> value.copy(age=value.age.copy(fromDeviceCache=true),refreshError=error)}) {transport.playlists(query,cursor)}
    fun playlist(mbid: String, cursor: String?, completion: (DiscoverResult<DiscoverPlaylist>)->Unit): DiscoverOperation = json(
        listKey("playlist",mbid,cursor), DiscoverPlaylist.serializer(), {it.copy(age=it.age.copy(fromDeviceCache=true))}, completion,
        cachedFailure={value,error -> value.copy(age=value.age.copy(fromDeviceCache=true),refreshError=error)}) {transport.playlist(mbid,cursor)}
    /**
     * A cover that fails for a passing reason (the server's artist-photo source was busy or briefly down, which the server
     * reports as a retryable failure) is asked for again after a short wait, so a tile that is still on screen gets its
     * picture instead of keeping its stand-in until someone scrolls away and back. A cover the server says it does not
     * have, and every failure that retrying cannot change, is final at once.
     */
    fun artwork(artworkId: String,completion: (DiscoverResult<ByteArray>)->Unit): DiscoverOperation =
        artwork(artworkId,ARTWORK_RETRY_DELAYS_MILLIS,completion)
    private fun artwork(artworkId: String,delays: List<Long>,completion: (DiscoverResult<ByteArray>)->Unit): DiscoverOperation = request(
        "artwork:$artworkId",true,{bytes -> if(!validDiscoverArtwork(bytes)) invalidDiscover();bytes},
        {bytes -> if(!validDiscoverArtwork(bytes)) invalidDiscover();bytes},{it},completion,{true},cacheFirst=true) {
        var result=transport.artwork(artworkId)
        for(wait in delays) {
            val failure=(result as? DiscoverResult.Failed)?.error ?: break
            if(!failure.retryable || failure.code !in ARTWORK_RETRYABLE_CODES || !online()) break
            delay(wait)
            if(closed || !active()) break
            result=transport.artwork(artworkId)
        }
        result
    }
    /**
     * Saves the covers a shelf names while the device is online, one at a time and behind whatever a visible tile asks for,
     * so the same shelf read later from the device (offline, or after a restart) has its pictures, not only the ones that
     * happened to scroll into view.
     */
    fun prefetchArtwork(artworkIds: List<String>) {
        if(closed || !active() || constrained()) return
        val wanted=artworkIds.distinct().filter {store.read("artwork:$it")==null}
        if(wanted.isEmpty()) return
        prefetches.removeAll {it.isCompleted}
        prefetches+=scope.launch {
            // The first asking lets the server fetch what it does not have yet, the second takes it.
            for(wait in listOf(0L,PREFETCH_AGAIN_MILLIS)) {
                val missing=if(wait==0L) wanted else wanted.filter {store.read("artwork:$it")==null}
                if(missing.isEmpty()) return@launch
                delay(wait)
                for(id in missing) {
                    if(closed || !active() || !online() || constrained()) return@launch
                    val done=CompletableDeferred<Unit>()
                    artwork(id,emptyList()) {done.complete(Unit)}
                    done.await()
                }
            }
        }
    }
    private val prefetches=mutableListOf<Job>()
    fun close() {closed=true;operations.toList().forEach {it.cancel()};albumOperations.clear();prefetches.forEach {it.cancel()};prefetches.clear()}

    private fun <T> json(key: String,serializer: KSerializer<T>,cached: (T)->T,completion: (DiscoverResult<T>)->Unit,
        valid: ()->Boolean = {true},cachedFailure: (T,DiscoverFailure)->T = {value,_ -> cached(value)},fetch: suspend ()->DiscoverResult<T>): DiscoverOperation = request(key,false,
            {Json.decodeFromString(serializer,it.decodeToString())},{Json.encodeToString(serializer,it).encodeToByteArray()},cached,completion,valid,cachedFailure,false,fetch)

    private fun <T> request(key: String,artwork: Boolean,decode: (ByteArray)->T,encode: (T)->ByteArray,cached: (T)->T,
        completion: (DiscoverResult<T>)->Unit,valid: ()->Boolean,cachedFailure: (T,DiscoverFailure)->T = {value,_ -> cached(value)},
        // A saved cover is the answer: server artwork ids name immutable images, so a second visit
        // paints from the device with no network wait, offline or not.
        cacheFirst: Boolean = false,fetch: suspend ()->DiscoverResult<T>): DiscoverOperation {
        val op=PageOperation(completion)
        operations.add(op)
        if(closed || !active() || !valid()) {op.cancel();return op}
        op.job=scope.launch {
            try {
                val saved=store.read(key)?.let {runCatching {cached(decode(it))}.getOrNull()}
                if(cacheFirst && saved!=null) {
                    if(!active() || !valid() || closed) op.cancel() else op.finish(DiscoverResult.Value(saved))
                    return@launch
                }
                val error=if(!online()) DiscoverFailure("offline",null,true) else backoff.error()
                val result=if(error!=null) DiscoverResult.Failed(error) else {
                    if(!active() || !valid() || op.done || closed) {op.cancel();return@launch}
                    val issue=store.nextIssue()
                    val fetched=fetch()
                    if(fetched is DiscoverResult.Failed) backoff.note(fetched.error)
                    if(!active() || !valid() || op.done || closed) {op.cancel();return@launch}
                    if(fetched is DiscoverResult.Value) store.putRead(key,encode(fetched.value),artwork,issue)
                    fetched
                }
                if(!active() || !valid() || closed) op.cancel()
                else op.finish(if(result is DiscoverResult.Failed && saved!=null) DiscoverResult.Value(cachedFailure(saved,result.error)) else result)
            } catch (cancelled: CancellationException) {op.cancel()}
              catch (failure: DiscoverWireFailure) {op.finish(DiscoverResult.Failed(failure.failure))}
              catch (_: Exception) {op.finish(DiscoverResult.Failed(DiscoverFailure("storage",null,true)))}
        }
        return op
    }
    private inner class PageOperation<T>(private val completion: (DiscoverResult<T>)->Unit): DiscoverOperation {
        var job: Job?=null
        var done=false
        fun finish(result: DiscoverResult<T>) {
            if(done) return
            done=true;operations.remove(this);albumOperations.values.forEach {it.remove(this)}
            completion(if(result is DiscoverResult.Value && (!active() || closed)) DiscoverResult.Failed(DiscoverFailure("cancelled",null,false)) else result)
        }
        override fun cancel() {job?.cancel();finish(DiscoverResult.Failed(DiscoverFailure("cancelled",null,false)))}
    }
}
private val ARTWORK_RETRY_DELAYS_MILLIS=listOf(2_000L,8_000L,20_000L,40_000L)
private const val PREFETCH_AGAIN_MILLIS=30_000L
private val ARTWORK_RETRYABLE_CODES=setOf("invalid-response","upstream-unavailable")
internal fun validDiscoverArtwork(bytes: ByteArray): Boolean = bytes.size<=DISCOVER_ART_LIMIT && (
    bytes.matchesBytes(0,0xff,0xd8,0xff) || bytes.matchesBytes(0,137,80,78,71,13,10,26,10) ||
    bytes.matchesAscii(0,"GIF87a") || bytes.matchesAscii(0,"GIF89a") || (bytes.matchesAscii(0,"RIFF") && bytes.matchesAscii(8,"WEBP")))
