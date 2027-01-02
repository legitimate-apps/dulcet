package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*

/** One account's durable state and server deadline, owned and retired by LibraryReaderSession. */
internal class DiscoverAccount(
    database:DulcetDatabase,
    private val reader:LibraryReader,
    private val fulfilled:()->Unit,
) {
    val store=DiscoverStore(database,reader.cache.serverId)
    private var lifetime=reader.captureRequestAuthorization()
    private var retired=false
    private val clients=mutableSetOf<SessionDiscoverClient>()
    private val lock=Mutex()
    private var extensionRevision=-1L
    private val backoff=DiscoverBackoff(reader.cache::now,reader.config.monotonic) { wait ->
        if(active() && store.pendingCount()!=0L) reader.retryWishesAfter(wait)
    }
    private var extensions:Map<String,Set<Int>>?=try {
        store.read("capabilities")?.let {bytes -> Json.parseToJsonElement(bytes.decodeToString()).jsonObject.mapValues {(_,v)->v.jsonArray.map {it.jsonPrimitive.int}.toSet()} }
    } catch (_:Exception) {null}
    private var access=DiscoverCapabilityResolver.resolve(extensions,true)
    init {
        try {
            store.requeueCancelled()
            // A refusal outlives a relaunch, or the older saved answer would allow wishes again.
            store.read(REFUSED)?.decodeToString()?.takeIf {it.isNotEmpty()}?.let {
                access=DiscoverCapabilityResolver.resolve(null,false,access).copy(error=DiscoverFailure(it,null,false))
            }
        } catch(_:Exception) {/* An unreadable store is published as such by every client. */}
    }
    private fun active()=!retired && lifetime()
    private fun gates():DiscoverFeatureAccess = if(active()) access else access.copy(
        error=DiscoverFailure("identity-changed",null,false),canSearch=false,canReadWishlist=false,canAddWish=false,canRemoveWish=false,canRejectMatch=false)
    private val restWishlist=RestWishlistTransport(reader,reader.cache::now)
    private val restDiscover=RestDiscoverTransport(reader,reader.cache::now)
    private val wishlistTransport=object:WishlistTransport {
        override suspend fun snapshot(filter:WishFilter):DiscoverResult<WishListSnapshot> = gated({it.canReadWishlist}) {restWishlist.snapshot(filter)}
        override suspend fun wish(id:String):DiscoverResult<DiscoverWish> = gated({it.canReadWishlist}) {restWishlist.wish(id)}
        override suspend fun apply(mutation:WishMutation):DiscoverResult<WishReceipt> {
            // The outbox is already flushing. Features that are no longer known say nothing about this wish.
            detectCapabilities(flushWaiting=false)
            if(active() && access.detection!="known") return DiscoverResult.Failed(DiscoverFailure("offline",null,true))
            return gated({when(mutation){
                is WishMutation.Add -> it.canAddWish
                is WishMutation.Remove -> it.canRemoveWish
                is WishMutation.Reject -> it.canRejectMatch
            }}) {restWishlist.apply(mutation)}
        }
    }
    /**
     * New reads every shelf at once, and each waits on the server's outside sources for many seconds.
     * They share this lane, which leaves two of the reader's request slots to the listener's own pages.
     */
    private val shelfLane=Semaphore((reader.config.serverConcurrency-2).coerceAtLeast(1))
    private val discoverTransport=object:DiscoverTransport {
        override suspend fun search(kind:DiscoverKind,query:String,cursor:String?,limit:Int)=gated({it.canSearch}) {restDiscover.search(kind,query,cursor,limit)}
        override suspend fun artist(mbid:String)=gated({it.canSearch}) {restDiscover.artist(mbid)}
        override suspend fun artistAlbums(mbid:String,cursor:String?,limit:Int)=gated({it.canSearch}) {restDiscover.artistAlbums(mbid,cursor,limit)}
        override suspend fun album(mbid:String,releaseId:String?)=gated({it.canSearch}) {restDiscover.album(mbid,releaseId)}
        override suspend fun albumTracks(mbid:String,releaseId:String,cursor:String?,limit:Int)=gated({it.canSearch}) {restDiscover.albumTracks(mbid,releaseId,cursor,limit)}
        override suspend fun completeAlbum(id:String)=gated({it.canSearch && it.requestsAvailable}) {restDiscover.completeAlbum(id)}
        override suspend fun shelf(id:String,cursor:String?,limit:Int)=gated({it.canSearch}) {shelfLane.withPermit {restDiscover.shelf(id,cursor,limit)}}
        override suspend fun playlists(query:String,cursor:String?,limit:Int)=gated({it.canSearch}) {restDiscover.playlists(query,cursor,limit)}
        override suspend fun playlist(mbid:String,cursor:String?,limit:Int)=gated({it.canSearch}) {restDiscover.playlist(mbid,cursor,limit)}
        override suspend fun artwork(artworkId:String)=gated({it.canSearch}) {restDiscover.artwork(artworkId)}
    }
    val outbox=WishOutbox(store,wishlistTransport,::gates,::active,{reader.canSend},backoff=backoff,changed=::changed,captureAuthorization=reader::captureRequestAuthorization,
        ping={reader.pingAfterRefusal()?.let(::wishWriteFailure)})
    private fun changed(){clients.toList().forEach {it.publish()}}
    private suspend fun detectCapabilities(force:Boolean=false,flushWaiting:Boolean=true) = lock.withLock {
        if(!active()) {changed();return@withLock}
        if(!reader.canSend) return@withLock
        if(!force && extensionRevision==reader.extensionRevision && access.detection=="known") return@withLock
        try {
            val result=reader.readOpenSubsonicExtensions()
            if(!active()) return@withLock
            val learned=access.detection!="known"
            extensions=result;extensionRevision=reader.extensionRevision
            access=DiscoverCapabilityResolver.resolve(result,true)
            val json=buildJsonObject {result.forEach {(key,versions)->put(key,JsonArray(versions.sorted().map(::JsonPrimitive)))}}
            store.putRead("capabilities",json.toString().encodeToByteArray(),false,store.nextIssue())
            rememberRefusal("")
            if(learned && flushWaiting && store.pendingCount()!=0L) reader.scope.launch {flush()}
        } catch(cancelled:CancellationException){throw cancelled}
          catch(failure:LibraryRequestFailure){
              val error=if(reader.identityIsRejected) DiscoverFailure("identity-changed",null,false) else discoverFailure(failure.error)
              val refused=error.code=="unauthorized" || error.code=="forbidden"
              access=DiscoverCapabilityResolver.resolve(null,!refused && !reader.identityIsRejected,access).copy(error=error)
              if(refused) rememberRefusal(error.code)
          }
          catch(_:Exception){access=DiscoverCapabilityResolver.resolve(null,!reader.identityIsRejected,access).copy(error=DiscoverFailure("invalid-response",null,true))}
        changed()
    }
    private fun rememberRefusal(code:String) {
        try {
            if((store.read(REFUSED)?.decodeToString() ?: "")!=code) store.putRead(REFUSED,code.encodeToByteArray(),false,store.nextIssue())
        } catch(_:Exception) {/* The refusal still holds for this session. */}
    }
    private suspend fun <T> gated(allowed:(DiscoverFeatureAccess)->Boolean,work:suspend ()->DiscoverResult<T>):DiscoverResult<T> {
        val authorized=reader.captureRequestAuthorization()
        detectCapabilities()
        if(!active() || !authorized()) return failed("identity-changed")
        val gates=gates()
        if(!allowed(gates)) return DiscoverResult.Failed(gates.error ?: DiscoverFailure("unsupported",null,false))
        backoff.error()?.let {return DiscoverResult.Failed(it)}
        val answer=work()
        if(!active() || !authorized()) return failed("identity-changed")
        if(answer is DiscoverResult.Failed) backoff.note(answer.error)
        return answer
    }
    /** The wait before a cancelled request is sent again, doubled while that keeps happening. */
    private var cancelledWait=LIBRARY_BUSY_FLOOR
    suspend fun flush(){
        if(store.pendingCount()==0L || !active() || !reader.canSend) return
        withContext(OutboxRequests) {detectCapabilities(flushWaiting=false);outbox.flush()}
        // A change of route cancels what was on its way. Nobody else sends it again, so ask once more soon.
        if(active() && store.pendingCount()!=0L && "cancelled" in setOf(access.error?.code,outbox.lastError?.code)) {
            reader.retryWishesAfter(cancelledWait)
            cancelledWait=(cancelledWait*2).coerceAtMost(LIBRARY_BUSY_CAP)
        } else cancelledWait=LIBRARY_BUSY_FLOOR
        // A read may have imposed this deadline before the first wish was queued.
        if(active() && store.pendingCount()!=0L) backoff.remaining()?.let(reader::retryWishesAfter)
    }
    /** The durable namespace stays bound; only validated reader authority is renewed. */
    fun reauthorize(){
        if(retired || active()) return
        clients.toList().forEach {it.retireRequests()}
        lifetime=reader.captureRequestAuthorization()
        clients.toList().forEach {it.renewRequests()}
        backoff.remaining()?.let {if(store.pendingCount()!=0L)reader.retryWishesAfter(it)}
    }
    fun revalidate(){
        if(retired) return
        changed()
        clients.toList().forEach {it.revalidate()}
    }
    fun open(prepareHome: Boolean): DiscoverClient {
        reader.checkConfined()
        return SessionDiscoverClient(prepareHome).also {if(!retired)clients+=it else it.close()}
    }
    fun close(){retired=true;reader.cancelWishRetry();clients.toList().forEach {it.close()};outbox.close()}
    private fun <T> failed(code:String):DiscoverResult<T> = DiscoverResult.Failed(DiscoverFailure(code,null,false))
    private companion object {
        /** Holds the code of the refusal that came last, empty once the features were read again. */
        const val REFUSED="capabilities-refused"
    }

    private enum class HomeLoad { Open, Refresh, Reconnect }

    private inner class SessionDiscoverClient(private val prepareHome: Boolean) : DiscoverClient {
        private var closed=false
        private val scope=CoroutineScope(reader.scope.coroutineContext+SupervisorJob(reader.scope.coroutineContext[Job]))
        private var generation=0L
        private var query=""
        private var groups=emptyList<DiscoverGroup>()
        private val listeners=mutableSetOf<(DiscoverPublication)->Unit>()
        private val operations=mutableSetOf<CommandOperation<*>>()
        private var visibleHome=false
        private var homeTicket=0L
        private var homeLoad=HomeLoad.Open
        private var homePathRevision=reader.networkPathRevision
        private var homeLoadJob:Job?=null
        private var shelves=emptyList<DiscoverShelfState>()
        private val homeOperations=mutableListOf<DiscoverOperation>()
        private fun newHomeWishes()=WishlistReader(store,wishlistTransport,outbox,::gates,{!closed&&active()},changed=::publish)
        private var homeWishes=newHomeWishes()
        private var homeWishlistJob:Job?=null
        private fun home():DiscoverHome? {
            val available = active() && access.discoverAvailable
            if (!visibleHome && !(prepareHome && available)) return null
            // The Apple shell can render from its account publication before openHome runs.
            // Prepare only local data here, on the reader owner that already holds the cache.
            if (available && shelves.isEmpty()) {
                shelves = try {
                    cachedShelves(loading = !visibleHome || reader.online)
                } catch (_: Exception) {
                    homeStorageFailure()
                }
            }
            val onCurrentPath = homePathRevision == reader.networkPathRevision
            val hasContent = shelves.any { state ->
                state.page?.let { it.items.isNotEmpty() || it.playlists.isNotEmpty() } == true
            }
            // Keep refresh failures for revalidation, but leave usable Home content quiet unless
            // the listener asked to refresh it. The session still reports actual connection loss.
            val showsFailures = onCurrentPath && (homeLoad == HomeLoad.Refresh || !hasContent)
            val visibleShelves = if(showsFailures) shelves else shelves.map {it.withoutRefreshError()}
            return DiscoverHome(visibleShelves,recentDiscoverWishes(homeWishes.rows),homeWishes.loading,
                homeWishes.settled,homeWishes.error.takeIf {showsFailures})
        }
        private fun cachedShelves(loading: Boolean = false) = discoverShelfIds.map { id ->
            val current = shelves.firstOrNull { it.id == id }
            val page = current?.page ?: pages.cachedShelf(id)
            DiscoverShelfState(id, page, loading && page == null && current?.error == null, current?.error)
        }

        private fun homeStorageFailure(): List<DiscoverShelfState> {
            val failure = DiscoverFailure("storage", null, true)
            return discoverShelfIds.map { id ->
                val page = shelves.firstOrNull { it.id == id }?.page
                DiscoverShelfState(id, page?.copy(age = page.age.copy(fromDeviceCache = true)), false, failure)
            }
        }

        private fun DiscoverShelfState.withoutRefreshError() = copy(page=page?.copy(refreshError=null),error=null)
        private var visibleWishlist=false
        private var filter=WishFilter()
        private var refreshing:Job?=null
        private fun newWishlist()=WishlistReader(store,wishlistTransport,outbox,::gates,{!closed&&active()},
            onFulfilled={fulfilled()},changed=::publish)
        // What is asked for comes as albums, and the server's list has the albums of songs and artists too.
        private fun newSearch()=DiscoverSearch(scope,discoverTransport,store,backoff,{reader.online},{!closed&&active()},
            {if(access.requestsAvailable) listOf(DiscoverKind.Album) else DiscoverKind.entries}) {text,value ->query=text;groups=value;publish()}
        private fun newPages()=DiscoverPages(scope,discoverTransport,store,{reader.online},{!closed&&active()},backoff,{reader.networkConstrained})
        private var wishlist=newWishlist()
        private var search=newSearch()
        private var pages=newPages()
        private var renewed=false
        fun retireRequests(){
            refreshing?.cancel();operations.toList().forEach {it.cancel()}
            cancelHomeLoads()
            search.close();pages.close();wishlist.close();homeWishes.close()
        }
        fun renewRequests(){
            wishlist=newWishlist();search=newSearch();pages=newPages();homeWishes=newHomeWishes();renewed=true
        }
        override fun observe(listener:(DiscoverPublication)->Unit):DiscoverRegistration {
            reader.checkConfined()
            if(!closed){listeners+=listener;deliver(listener)}
            return object:DiscoverRegistration {override fun close(){listeners-=listener}}
        }
        private fun deliver(listener:(DiscoverPublication)->Unit){
            val publication=try {
                DiscoverPublication(reader.cache.serverId,++generation,gates(),
                    if(reader.online && active())"online" else "offline",query,groups,
                    wishlist.rows,wishlist.loading,wishlist.error,wishlist.settled,store.pendingCount(),home())
            } catch(_:Exception){
                val failure=DiscoverFailure("storage",null,true)
                DiscoverPublication(reader.cache.serverId,++generation,
                    gates().copy(error=failure,canSearch=false,canReadWishlist=false,canAddWish=false,canRemoveWish=false,canRejectMatch=false),
                    "offline",query,groups,emptyList(),false,failure,false,null)
            }
            try {listener(publication)} catch(_:Exception){/* Isolate observers from each other and the outbox. */}
        }

        fun publish(){if(!closed)listeners.toList().forEach(::deliver)}
        override fun setQuery(query:String){reader.checkConfined();if(!closed)search.setQuery(query)}
        override fun loadMore(kind:String){reader.checkConfined();if(!closed)search.loadMore(kind)}
        override fun artist(mbid:String,completion:(DiscoverResult<DiscoverArtist>)->Unit)=page(completion){pages.artist(mbid,it)}
        override fun artistAlbums(mbid:String,cursor:String?,completion:(DiscoverResult<DiscoverPage>)->Unit)=page(completion){pages.artistAlbums(mbid,cursor,it)}
        override fun album(mbid:String,releaseId:String?,completion:(DiscoverResult<DiscoverAlbum>)->Unit)=page(completion){pages.album(mbid,releaseId,it)}
        override fun albumTracks(mbid:String,releaseId:String,cursor:String?,completion:(DiscoverResult<DiscoverPage>)->Unit)=page(completion){pages.albumTracks(mbid,releaseId,cursor,it)}
        override fun completeAlbum(id:String,completion:(DiscoverResult<DiscoverPage>)->Unit)=page(completion){pages.completeAlbum(id,it)}
        override fun shelf(id:String,cursor:String?,completion:(DiscoverResult<DiscoverShelfPage>)->Unit)=page(completion){pages.shelf(id,cursor,it)}
        override fun playlists(query:String,cursor:String?,completion:(DiscoverResult<DiscoverPlaylistList>)->Unit)=page(completion){pages.playlists(query,cursor,it)}
        override fun playlist(mbid:String,cursor:String?,completion:(DiscoverResult<DiscoverPlaylist>)->Unit)=page(completion){pages.playlist(mbid,cursor,it)}
        override fun detect() {
            reader.checkConfined();if(closed || !active()) return
            scope.launch { detectCapabilities() }
        }
        override fun openHome() = loadHome(HomeLoad.Open)
        override fun closeHome() {
            reader.checkConfined()
            visibleHome=false
            cancelHomeLoads()
            if(shelves.any {it.loading}) {
                shelves=shelves.map {it.copy(loading=false)}
                publish()
            }
        }
        override fun refreshHome() = loadHome(HomeLoad.Refresh)

        private fun cancelHomeLoads(){
            homeTicket++
            homeLoadJob?.cancel();homeLoadJob=null
            homeOperations.forEach {it.cancel()};homeOperations.clear()
            homeWishlistJob?.cancel();homeWishlistJob=null
        }

        private fun loadHome(load: HomeLoad){
            reader.checkConfined();if(closed || !active())return
            visibleHome=true
            cancelHomeLoads()
            homeLoad=load
            homeWishes.clearError()
            if(load != HomeLoad.Open) shelves=shelves.map {it.withoutRefreshError()}
            val ticket=homeTicket
            val pathRevision=reader.networkPathRevision
            homePathRevision=pathRevision
            fun current() = !closed && active() && homeTicket==ticket && reader.networkPathRevision==pathRevision
            homeLoadJob=scope.launch {
              try {
                // Publish the cached answer while capability negotiation or a live read runs.
                // A prepared Home keeps its loading slots until the live requests are scheduled.
                if(gates().discoverAvailable) publish()
                detectCapabilities()
                if(!current()) return@launch
                val access=gates()
                if(!access.canSearch) {
                    // A failed probe leaves the last-known feature available for display only.
                    shelves=if(access.detection=="known") emptyList() else shelves.map {it.copy(loading=false)}
                    publish()
                    return@launch
                }
                val cached = cachedShelves()
                val now = reader.cache.now()
                val refresh = cached.filter { state ->
                    load == HomeLoad.Refresh || (reader.online && (state.error != null || pages.needsHomeRefresh(state.page, now)))
                }.map { it.id }.toSet()
                shelves = cached.map { state ->
                    if (state.id in refresh) state.withoutRefreshError().copy(loading = true) else state
                }
                publish()
                if(access.canReadWishlist && current()) {
                    homeWishlistJob=scope.launch {homeWishes.refresh(WishFilter(), ::current)}
                }
                for(id in refresh) {
                    if(!current()) break
                    homeOperations+=pages.shelf(id,null,{result ->
                        if(current()) {
                            shelves=shelves.map {state -> if(state.id!=id) state else when(result) {
                                is DiscoverResult.Value -> {pages.prefetchArtwork(pages.homeArtwork(result.value));DiscoverShelfState(id,result.value,false,result.value.refreshError)}
                                is DiscoverResult.Failed -> state.copy(page=state.page?.let {it.copy(age=it.age.copy(fromDeviceCache=true))},loading=false,error=result.error)
                            }}
                            publish()
                        }
                    },pages.homeLimit(id),valid=::current)
                }
              } catch(cancelled:CancellationException){throw cancelled}
                catch(_:Exception){
                    if(current()) {
                        shelves=homeStorageFailure()
                        publish()
                    }
                }
            }
        }
        override fun artwork(artworkId:String,completion:(DiscoverResult<ByteArray>)->Unit)=page(completion){pages.artwork(artworkId,it)}
        private fun <T> page(completion:(DiscoverResult<T>)->Unit,start:((DiscoverResult<T>)->Unit)->DiscoverOperation):DiscoverOperation {
            reader.checkConfined()
            if(closed){completion(failed("cancelled"));return object:DiscoverOperation{override fun cancel(){}}}
            if(!active()){completion(failed("identity-changed"));return object:DiscoverOperation{override fun cancel(){}}}
            return start(completion)
        }
        override fun refreshWishlist(filter:WishFilter){
            reader.checkConfined();if(closed)return
            this.filter=filter;visibleWishlist=true
            refreshing?.cancel();refreshing=scope.launch {detectCapabilities();if(!closed)wishlist.refresh(filter)}
        }
        override fun closeWishlist() {
            reader.checkConfined()
            visibleWishlist=false
            refreshing?.cancel();refreshing=null
        }
        override fun add(item:DiscoverItem,source:WishSource,completion:(DiscoverResult<WishEnqueued>)->Unit)=command(completion,{it.canAddWish}){outbox.enqueueAdd(item,source)}
        override fun remove(rowKey:String,completion:(DiscoverResult<WishEnqueued>)->Unit)=command(completion,{it.canRemoveWish}){outbox.enqueueRemove(rowKey)}
        override fun reject(item:DiscoverItem,libraryItem:DiscoverLibraryRef,wishId:String?,completion:(DiscoverResult<WishEnqueued>)->Unit)=command(completion,{it.canRejectMatch}){outbox.enqueueReject(item,libraryItem,wishId)}
        private fun <T> command(completion:(DiscoverResult<T>)->Unit,allowed:(DiscoverFeatureAccess)->Boolean,work:suspend ()->DiscoverResult<T>):DiscoverOperation {
            reader.checkConfined()
            val operation=CommandOperation(completion);operations+=operation
            if(closed){operation.cancel();return operation}
            val authorized=reader.captureRequestAuthorization()
            operation.job=scope.launch {
                try {
                    // Saved at once when the last known answer allows it; the server may not answer for a while.
                    if(!allowed(gates())) detectCapabilities()
                    operation.finish(if(active() && authorized())work() else failed("identity-changed"))
                    if(active() && authorized()) scope.launch {flush()}
                } catch(cancelled:CancellationException){operation.cancel()}
                  catch(_:Exception){operation.finish(DiscoverResult.Failed(DiscoverFailure("storage",null,true)))}
            }
            return operation
        }
        fun revalidate(){
            if(closed)return
            if(reader.online && active()){
                // A definitive absence is not a visible feature to revalidate. As with My
                // Library, ordinary reconnects on an unsupported server must add no probe.
                // Explicit requests still redetect; unresolved answers still retry here.
                val unresolved=access.detection!="known"
                if(query.isNotEmpty() && (unresolved || access.discoverAvailable)) {
                    if(renewed)search.setQuery(query) else search.revalidate()
                }
                val wasRenewed = renewed
                renewed=false
                if(visibleWishlist && (unresolved || access.wishlistAvailable))refreshWishlist(filter)
                if(visibleHome && (unresolved || access.discoverAvailable))loadHome(if (wasRenewed) HomeLoad.Refresh else HomeLoad.Reconnect)
                else if(unresolved && listeners.isNotEmpty()) detect()
            }else {
                if(!active()) {
                    retireRequests()
                    shelves=emptyList()
                    groups=groups.map {it.copy(loading=false,error=DiscoverFailure("identity-changed",null,false))}
                } else if(visibleHome) {
                    cancelHomeLoads()
                    shelves=shelves.map {it.copy(loading=false)}
                }
                publish()
            }
        }
        override fun close(){
            if(closed)return
            closed=true;listeners.clear();operations.toList().forEach {it.cancel()}
            search.close();pages.close();wishlist.close();homeWishes.close();scope.cancel();clients-=this
        }
        private inner class CommandOperation<T>(private val completion:(DiscoverResult<T>)->Unit):DiscoverOperation {
            var job:Job?=null
            private var done=false
            fun finish(result:DiscoverResult<T>){if(done)return;done=true;operations-=this;completion(result)}
            override fun cancel(){job?.cancel();finish(failed("cancelled"))}
        }
    }
}
