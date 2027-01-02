package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Windows (spec §16.12): a contiguous run of pages presented as one list, all read under one epoch.
 *
 * The consistency rules, in the order this file enforces them:
 *
 * 1. **A page is one server read**, written in one transaction with its entities.
 * 2. **Every page is bracketed**: the reading current when its request was sent (*before*) and a
 *    `getScanStatus` issued after its response arrived (*after*). It joins a guarded window only
 *    when both are idle and both carry the window's stamp ([checkPage]) — never on *after* alone.
 * 3. **A window is torn** by a failed check, by a stored epoch that differs from the current one at
 *    its first live read in this session, or by a changed folder set — and a torn window is never
 *    extended. The check runs BEFORE the write that would advance the window. A torn window is
 *    **rebased**: only the pages intersecting the viewport are re-read, under the current epoch,
 *    every other page is dropped, and the first visible item stays first. The rebased window is
 *    open on both sides: [LibraryPublication.leadingOffset] says where it starts, and
 *    [LibraryWindowHandle.loadBefore] reads towards the top under the same check.
 * 4. **While the server scans**, pages append unguarded and the window is `unverified(scanning)`;
 *    the first reading with no scan running rebases it.
 * 5. **A reading that fails concludes nothing**: the page is not used and nothing is relabelled.
 *    Only a server that answers with no stamp is `unverified(noEpoch)`.
 */
internal abstract class ReaderHandle(
    protected val reader: LibraryReader,
    final override val query: LibraryQuery,
    private val listener: (LibraryPublication) -> Unit,
    internal val forCar: Boolean = false,
) : LibraryWindowHandle {
    protected val cache: BoundSeenCache get() = reader.cache
    private var sequence = 0
    private var retired = false
    private var covered = false
    protected val closed: Boolean get() = retired || covered
    private val jobs = mutableListOf<Job>()

    /**
     * One live operation at a time. A list window shares its lock with every other handle on the
     * same list key ([LibraryReader.listLock]), so two screens on one list have one writer.
     */
    protected open val lock: Mutex by lazy { Mutex() }

    /** In-flight live reads; while positive, cached content is `cached(revalidating)`. */
    protected var inFlight = 0

    /**
     * Set when an open decided to revalidate, BEFORE its first publication: the cached content it
     * paints is already `revalidating`, so no later frame has to correct it (§16.14).
     */
    protected var revalidationPending = false

    /** The last live read's failure, shown beside the cached content until a read succeeds. */
    protected var failure: DomainError? = null

    /** Set when the reader itself threw while serving this screen; cleared by the next success. */
    private var internalFailure = false
    // The first cache access can fail while the phone is locked. Give it one more try without polling a broken store.
    private var retryFirstListRead = this is ListWindow

    protected fun readSucceeded(listKey: String? = null) {
        retryFirstListRead = false
        internalFailure = false
        deferredForCar = false
        retry.answered(listKey)
    }

    /**
     * A read refused offline waits for reconnect. A route change can also leave a read owed
     * while still online, with no reconnect coming, so the foreground retry picks it up.
     * This covers the screen's own pages. An owed "load more" beyond them is [owesMore].
     */
    protected var readOwed = false

    /** The last publication built, for [emit]'s duplicate check while a reconnect completes. */
    private var lastBuilt: LibraryPublication? = null

    /**
     * Set at a transition for a screen with no read coming ([prepareForReconnect]). Until the
     * reconnect has run every step it goes on saying what it said while offline — never
     * `revalidating` with nothing coming for it, and never `live` before the sequence is complete —
     * so it publishes nothing unless its content changes (a tap still shows at once); at the end it
     * says `live` once. The label follows the read: once the screen starts a read of its own (the
     * person scrolls, or pages), it says `revalidating` from then on, and the flag is cleared.
     */
    private var quietUntilReconnectEnds = false
    internal var deferredForCar = false

    /** The last publication's items, which [setViewport] indexes into. */
    protected var published: List<LibraryItem> = emptyList()
    protected var publishedOrder: LibraryItemsOrder = LibraryItemsOrder.Server

    /** Whether opening now would issue a live read; false when the screen is fresh (§16.11 rule 3). */
    protected abstract fun needsRevalidation(): Boolean

    /**
     * The first publication is built from the cache and delivered synchronously, before any request
     * is issued and before any loading state is published (CONF-76).
     */
    fun start() {
        failure = retry.busy
        revalidationPending = reader.online && failure == null && try {
            needsRevalidation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            true
        }
        emitSnapshot()
        if (revalidationPending) {
            launchRead {
                try {
                    revalidateAutomatically(RevalidateCause.Open)
                } finally {
                    revalidationPending = false
                }
            }
        } else if (query !is LibraryQuery.ListenNow || published.isNotEmpty()) {
            reader.checkServerOnCachedOpen()
        }
    }

    /** Revalidates under this window's lock; the reader's reconnect and epoch refresh call this. */
    suspend fun revalidate(cause: RevalidateCause) {
        whileVisible { lock.withLock { if (!closed) revalidateAutomatically(cause) } }
    }

    /** Even a forced reread after a write is automatic. Only refresh() goes straight through. */
    protected suspend fun revalidateAutomatically(cause: RevalidateCause) {
        val busy = retry.busy
        if (busy == null) {
            performRevalidate(cause)
            return
        }
        if (cause == RevalidateCause.Refresh) readOwed = true
        if (!revalidationPending && retry.due != null && (failure ?: owedFailure()) === busy) return
        if (owedFailure() !== busy) failure = busy
        revalidationPending = false
        emitSnapshot()
    }

    /**
     * Whether what this handle shows waits on a quiet server, which the session's reading now
     * shows: a window whose stamp kept moving, or a read made while the server scanned once the scan
     * has ended. Such a handle is re-read even though no stamp changed.
     */
    open fun awaitsQuietEpoch(): Boolean = false

    /** Called with the window's lock held. */
    protected abstract suspend fun performRevalidate(requested: RevalidateCause)

    /**
     * The cause a revalidation runs under: a refresh if a read is [readOwed] — made whatever the
     * screen's age — and the flag cleared, for a read that is refused again sets it again.
     */
    protected fun takeOwed(cause: RevalidateCause): RevalidateCause {
        if (!readOwed) return cause
        readOwed = false
        return RevalidateCause.Refresh
    }

    /**
     * Records why a read failed — unless it was refused unsent because the reader went offline
     * ([ReaderSendRefused]) or cancelled by a route change ([DomainError.Transport.Cancelled]):
     * neither proves the server is unreachable, so the read is owed and no error banner is shown.
     */
    protected fun readFailed(thrown: Throwable) {
        if (thrown is ReaderSendRefused || thrown.asReaderError() == DomainError.Transport.Cancelled) {
            readOwed = true
        } else {
            failure = thrown.asReaderError()
        }
    }

    /**
     * Whether a read beyond the screen's own pages is owed — a "load more" not made: asked for or
     * refused unsent while offline, failed, or discarded by a rebase — made by the next revalidation
     * after the screen's own read. While one is owed the screen is not `live` ([cachedFreshness]).
     */
    protected open fun owesMore(): Boolean = false

    /**
     * Why an owed read beyond the screen's own pages failed, when one did: the failure of the
     * first such read still owed. Null when none failed, or none is owed.
     */
    protected open fun owedFailure(): DomainError? = null

    /** The last read failed in a way that passes, so however fresh the content is, it is read again. */
    protected val hasUnansweredRead: Boolean get() = failure?.automaticRetryFloorMillis() != null

    /** The floor under the wait before this screen is read again by itself; null when nothing failed, or only a person can help. */
    private val retryFloorMillis: Long?
        get() {
            val error = failure ?: owedFailure()
            if (error != null) return error.automaticRetryFloorMillis()
            return if (readOwed || (internalFailure && retryFirstListRead)) 0L else null
        }

    /** During [readFailedAgain] the screen goes on saying what failed until there is an answer, so its line doesn't come and go. */
    private var readsFailedAgain = false
    internal val retry = reader.ReadRetry(query.serverList)

    /** Reads this screen again if its last read failed in a way that passes; the reader's timer calls this. */
    suspend fun readFailedAgain() = whileVisible {
        lock.withLock {
            if (!closed && (reader.foreground || forCar) && retry.takeDue() && retryFloorMillis != null) {
                readsFailedAgain = true
                try {
                    if (internalFailure && retryFirstListRead) {
                        retryFirstListRead = false
                        readOwed = true
                    }
                    revalidateAutomatically(RevalidateCause.Open)
                } finally {
                    readsFailedAgain = false
                }
            }
        }
    }

    /** A read is in flight or coming, and the screen should say so. Nothing comes from a server that is away. */
    private fun saysReading(error: DomainError?): Boolean =
        (inFlight > 0 || revalidationPending) && reader.serverAway == null && !(readsFailedAgain && error != null)

    /** Builds the publication from the cache as it stands now. */
    protected abstract fun snapshot(): LibraryPublication

    open fun keepLists(keys: MutableSet<String>) = Unit

    abstract fun mentionsAny(rawIds: Set<String>): Boolean

    fun republish() {
        if (!closed) emitSnapshot()
    }

    private var downloadsShownAt: Long? = null
    private var downloadsToShow = false

    /** [republish] for what changed on this device: the first at once, and a long list's next ones together. */
    fun showDownloads() {
        if (closed || downloadsToShow) return
        val interval = reader.config.longListDownloadsMillis
        val wait = if (published.size <= reader.config.longListRows) 0 else downloadsShownAt?.let { it + interval - cache.now() } ?: 0
        if (wait !in 1..interval) return showDownloadsNow()
        downloadsToShow = true
        val job = reader.scope.launch {
            delay(wait)
            downloadsToShow = false
            reader.downloads.readingOnce(::showDownloadsNow)
        }
        jobs += job
        job.invokeOnCompletion { jobs -= job }
    }

    private fun showDownloadsNow() {
        republish()
        downloadsShownAt = cache.now()
    }

    /** The person chose another sort or filter. A screen that must read for it starts here. */
    open fun orderChanged() = Unit

    /**
     * Whether a reconnect's revalidation of this screen issues a read. Defaults to
     * [needsRevalidation].
     */
    protected open fun readsOnReconnect(): Boolean = needsRevalidation()

    /** A screen whose stored state can't be read counts as read: the revalidation will run, and will say what failed. */
    private fun willReadOnReconnect(): Boolean = try {
        readOwed || readsOnReconnect()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        true
    }

    /**
     * The reader has just come back online and is about to revalidate every screen in turn
     * ([LibraryReader.reconnect]). A screen whose read is coming is republished now, so it says
     * `cached(revalidating)` or `loading` at once rather than `offline` until its turn. A fresh one
     * publishes nothing until the reconnect has run every step, and then says `live` once: never a
     * spinner with nothing coming, and never `live` before the sequence is complete. The flag is set
     * here only when [readsOnReconnect] says a read is coming, the revalidation decides the same way
     * before it publishes anything, and it clears the flag whether or not it reads.
     */
    fun prepareForReconnect() {
        if (closed || retry.busy != null) return
        val coming = try {
            owesMore() || willReadOnReconnect()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            true // the revalidation will run, and will say what failed
        }
        if (coming) revalidationPending = true
        quietUntilReconnectEnds = !coming
        if (coming) emitSnapshot()
    }

    /**
     * Publishes the cache as it stands. If building that publication itself throws, the screen is
     * told so with a publication that needs nothing from the cache — never silence, never a crash.
     */
    protected fun emitSnapshot() {
        if (closed) return
        val publication = try {
            snapshot()
        } catch (failure: CancellationException) {
            throw failure
        } catch (thrown: Throwable) {
            internalFailure = true
            LibraryPublication(
                query, 0, LibraryFreshness.Unavailable(LibraryUnavailableReason.InternalFailure), null, null, null,
                emptyList(), LibraryItemsState.Unavailable, LibraryItemsOrder.Server,
            )
        }
        emit(publication)
        if (inFlight == 0 && !revalidationPending) retry.update(retryFloorMillis, failure ?: owedFailure())
    }

    /**
     * Delivers to the listener. A listener that throws is the listener's failure, not this
     * screen's or the reader's: it is dropped here, so it can never abort the step that published —
     * a reconnect, a revalidation, a page (the facade guards its own listeners the same way).
     */
    private fun emit(built: LibraryPublication) {
        if (closed) return
        // Folders are the person's own, and only their library is sorted into them.
        val publication = if (query is LibraryQuery.PlaylistList && query !is LibraryQuery.ServerPlaylists) built.copy(playlistFolders = reader.playlistOverlay.folders()) else built
        // While a reconnect completes, a frame identical to the last one says nothing new, so it is
        // not delivered: the sequence's end publishes each screen once more.
        if (reader.completingReconnect && publication == lastBuilt) return
        lastBuilt = publication
        sequence += 1
        published = publication.items
        publishedOrder = publication.order
        try {
            listener(publication.copy(sequence = sequence))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
        }
    }

    // Covering a page can cancel its part of a reconnect without cancelling the other pages.
    private suspend fun whileVisible(block: suspend () -> Unit) {
        if (closed) return
        if (!forCar) return guarded(block)
        coroutineScope {
            val job = launch { guarded(block) }
            jobs += job
            job.invokeOnCompletion { jobs -= job }
        }
    }

    /** Converts anything a live operation throws into a publication that says the screen failed. */
    private suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (thrown: Throwable) {
            inFlight = 0
            revalidationPending = false
            internalFailure = true
            emitSnapshot()
        }
    }

    /** Ends every read of this screen but the one that is asking. */
    protected suspend fun endOtherReads() = endReads(except = currentCoroutineContext()[Job])

    protected fun endReads(except: Job? = null) {
        jobs.toList().forEach { if (it !== except) it.cancel() }
        downloadsToShow = false
    }

    protected fun launchRead(block: suspend () -> Unit): Job? {
        if (closed) return null
        val job = reader.scope.launch { guarded { lock.withLock { block() } } }
        jobs += job
        job.invokeOnCompletion { jobs -= job }
        return job
    }

    /** Runs one live read, publishing `revalidating` while it is in flight. */
    protected suspend fun <T> live(block: suspend () -> T): T {
        // From here the in-flight count carries "revalidating"; the open's pending flag must not
        // outlive the read, or the final publication would still say revalidating.
        revalidationPending = false
        quietUntilReconnectEnds = false
        inFlight += 1
        try {
            return block()
        } finally {
            inFlight -= 1
        }
    }

    /**
     * Re-reads this screen now, whatever its age. While the reader is offline it does nothing:
     * there is nothing it may send (§16.14). A "Try again" for a screen saying `offline`, or the
     * reconnect failure that keeps the reader offline ([LibraryReader.standstill]), must call
     * reconnect instead, which runs the whole sequence and then re-reads every screen.
     */
    override fun refresh() {
        reader.checkConfined()
        // Asked for while the reader is still coming back: its reconnect owes the read, however new the list is.
        if (reader.online) launchRead { performRevalidate(RevalidateCause.Refresh) } else readOwed = true
    }

    override fun setCovered(value: Boolean) {
        reader.checkConfined()
        if (!forCar || retired || covered == value) return
        covered = value
        if (covered) leaveScreen() else {
            uncovered()
            reader.show(this)
        }
    }

    /** About to be shown again. What was chosen meanwhile never reached this screen. */
    protected open fun uncovered() = Unit

    override fun close() {
        reader.checkConfined()
        if (retired) return
        retired = true
        if (!covered) leaveScreen()
    }

    private fun leaveScreen() {
        endReads()
        reader.lookAhead.windowClosed(this)
        reader.wholeAlbums.pageClosed(this)
        reader.closed(this)
    }

    // ---- Shared presentation ------------------------------------------------------------------------

    /** Freshness of content that exists in the cache (§16.14). */
    protected fun cachedFreshness(asOfWall: Long?, liveUnderCurrentEpoch: Boolean): LibraryFreshness {
        val error = failure ?: owedFailure() ?: reader.serverAway
        return when {
            !reader.online -> LibraryFreshness.Cached(asOfWall, offlineReason())
            // The label follows the read: a read in flight says so, quiet or not.
            saysReading(error) -> LibraryFreshness.Cached(asOfWall, LibraryCachedReason.Revalidating)
            reader.completingReconnect && quietUntilReconnectEnds -> LibraryFreshness.Cached(asOfWall, offlineReason())
            // Nothing is `live` until a reconnect has run every step (§16.14).
            reader.completingReconnect -> LibraryFreshness.Cached(asOfWall, LibraryCachedReason.Revalidating)
            internalFailure -> LibraryFreshness.Cached(asOfWall, LibraryCachedReason.InternalFailure)
            error != null -> LibraryFreshness.Cached(asOfWall, LibraryCachedReason.Failed(error))
            // A screen does not say `live` while a read it owes is still to be made (§16.14,
            // round-6 decision 3), whatever route left it owed (round-9 review, S9-1).
            liveUnderCurrentEpoch && owesMore() -> LibraryFreshness.Cached(asOfWall, LibraryCachedReason.Owed)
            liveUnderCurrentEpoch && !deferredForCar -> LibraryFreshness.Live
            else -> LibraryFreshness.Cached(asOfWall, LibraryCachedReason.Stale)
        }
    }

    /**
     * Why a detail's child list cannot be shown while its header can: offline, the reader's own
     * failure, or the read's failure. Null while the list can still arrive, which is `loading`.
     */
    protected fun childListUnavailableReason(): LibraryUnavailableReason? {
        val error = failure ?: reader.serverAway
        return when {
            !reader.online -> LibraryUnavailableReason.NotCachedOffline
            saysReading(error) || reader.completingReconnect -> null
            internalFailure -> LibraryUnavailableReason.InternalFailure
            error != null -> LibraryUnavailableReason.Failed(error)
            else -> null
        }
    }

    /** Freshness when nothing is cached. A read in flight or coming says so, as [cachedFreshness] does. */
    protected fun emptyFreshness(): LibraryFreshness {
        val error = failure ?: owedFailure() ?: reader.serverAway
        return when {
            !reader.online -> LibraryFreshness.Unavailable(
                when (val standstill = reader.standstill) {
                    null -> LibraryUnavailableReason.NotCachedOffline
                    is ReaderStandstill.Failed -> LibraryUnavailableReason.Failed(standstill.error)
                    ReaderStandstill.InternalFailure -> LibraryUnavailableReason.InternalFailure
                },
            )
            saysReading(error) || reader.completingReconnect -> LibraryFreshness.Loading
            internalFailure -> LibraryFreshness.Unavailable(LibraryUnavailableReason.InternalFailure)
            error != null -> LibraryFreshness.Unavailable(LibraryUnavailableReason.Failed(error))
            this is ListWindow && !readOwed -> LibraryFreshness.Unavailable(LibraryUnavailableReason.InternalFailure)
            else -> LibraryFreshness.Loading
        }
    }

    /**
     * Why cached content is shown while the reader is offline: `offline`, or — when the platform
     * reports the server reachable and the last reconnect failed in a way no timer retries — that
     * failure ([LibraryReader.standstill]).
     */
    protected fun offlineReason(): LibraryCachedReason = when (val standstill = reader.standstill) {
        null -> LibraryCachedReason.Offline
        is ReaderStandstill.Failed -> LibraryCachedReason.Failed(standstill.error)
        ReaderStandstill.InternalFailure -> LibraryCachedReason.InternalFailure
    }

    /** Items for rows read in one batch; per-user state is overlaid, never written back. */
    protected fun itemsOf(rows: List<CachedListRow>, dedupe: Boolean): Pair<List<LibraryItem>, List<Int>> {
        val pending = reader.overlay.pending(cache.serverId, rows.mapTo(mutableSetOf()) { CacheListMember(it.kind, it.rawId) })
        val downloaded = reader.downloads.localTracks(cache.serverId, rows.mapNotNullTo(mutableSetOf()) { row -> row.track?.let { row.rawId } })
        val covers = reader.playlistCovers(rows.mapNotNull { it.playlist?.record?.rawId })
        val seen = mutableSetOf<Pair<CacheItemKind, String>>()
        val items = mutableListOf<LibraryItem>()
        val positions = mutableListOf<Int>()
        rows.forEach { row ->
            // Deduplicated by opaque id within a window in any case (§16.12). A playlist keeps its
            // duplicate entries (§18.6), so its caller passes dedupe = false.
            if (dedupe && !seen.add(row.kind to row.rawId)) return@forEach
            val overlay = pending[CacheListMember(row.kind, row.rawId)]
            val item: LibraryItem = row.album?.toItem(overlay)
                ?: row.artist?.toItem(overlay)
                ?: row.track?.toItem(overlay, reader.trackPlayability(row.rawId, downloaded),
                    if (query == LibraryQuery.Downloaded) row.track.record?.let(cache::downloadedArtist)?.artistRawId else null)
                ?: row.playlist?.let { reader.playlistOverlay.item(it, overlay, covers[row.rawId].orEmpty()) }
                ?: LibraryItem.Genre(row.rawId)
            items += item
            positions += row.position
        }
        return items to positions
    }

    /** Refreshes last access for a shown list, at most once per [LibraryReaderConfig.touchIntervalMillis]. */
    protected fun touchShown(listKey: String) {
        val now = cache.now()
        val last = reader.lastTouches[listKey]
        if (last != null && now - last < reader.config.touchIntervalMillis) return
        reader.lastTouches[listKey] = now
        cache.touchList(listKey)
    }
}

/** How one list query is requested and cached. */
internal data class ListRequestSpec(
    val endpoint: String,
    val parameters: Map<String, String>,
    val listKey: String,
    /** Offset-paged under the window rules, or one single response. */
    val paged: Boolean,
    /** The paging parameter's name: `size` for `getAlbumList2`, `count` for `getSongsByGenre`. */
    val sizeParameter: String?,
    /** For a single-page list: the size asked for (none for one-response endpoints). */
    val singlePageSize: Int?,
    val offsetParameter: String = "offset",
    /** The order of a category list read from the server. */
    val listSort: ListSort? = null,
    val parse: (String) -> ParsedList,
) {
    companion object {
        fun of(query: LibraryQuery): ListRequestSpec = when (query) {
            is LibraryQuery.ListenNow -> listenNowSpec(query.shelf, query.seedRawId)
            is LibraryQuery.AlbumList -> albumList(query, homeRowSize = null)
            LibraryQuery.AllAlbums -> albumsSorted(ListSort.Title, false)
            is LibraryQuery.Artists -> whole("getArtists", listOfNotNull(query.musicFolderId?.let { "musicFolderId" to it }).toMap()) {
                val artists = parseReaderArtists(it)
                ParsedList(artists.map { a -> CacheListMember(CacheItemKind.Artist, a.rawId) }, CacheEntities(artists = artists))
            }
            is LibraryQuery.PlaylistList -> whole("getPlaylists", emptyMap()) {
                val playlists = parseReaderPlaylists(it)
                ParsedList(playlists.map { p -> CacheListMember(CacheItemKind.Playlist, p.rawId) }, CacheEntities(playlists = playlists, playlistFolders = parseReaderPlaylistFolders(it)))
            }
            LibraryQuery.Starred -> whole("getStarred2", emptyMap()) {
                val entities = parseReaderStarred(it)
                ParsedList(
                    entities.artists.map { a -> CacheListMember(CacheItemKind.Artist, a.rawId) } +
                        entities.albums.map { a -> CacheListMember(CacheItemKind.Album, a.rawId) } +
                        entities.tracks.map { t -> CacheListMember(CacheItemKind.Track, t.rawId) },
                    entities,
                )
            }
            LibraryQuery.ShuffleSongs -> whole("getRandomSongs", mapOf("size" to "500")) {
                val tracks = parseReaderRandomSongs(it)
                ParsedList(tracks.map { t -> CacheListMember(CacheItemKind.Track, t.rawId) }, CacheEntities(tracks = tracks))
            }
            is LibraryQuery.SimilarArtists -> whole("getArtistInfo2", mapOf("id" to query.rawId)) {
                // A mention, not the artist's own record: it leaves what is known of them alone.
                val artists = parseReaderSimilarArtists(it).filter { a -> a.rawId != query.rawId }.map { a -> a.copy(nameOnly = true) }
                val members = object : AbstractList<CacheListMember>() {
                    override val size get() = artists.size
                    override fun get(index: Int) = CacheListMember(CacheItemKind.Artist, artists[index].rawId)
                }
                ParsedList(members, CacheEntities(artists = artists))
            }
            LibraryQuery.Genres -> whole("getGenres", emptyMap()) {
                ParsedList(parseReaderGenres(it).map { g -> CacheListMember(CacheItemKind.Genre, g) }, CacheEntities())
            }
            is LibraryQuery.SongsByGenre -> {
                val parameters = listOfNotNull("genre" to query.genre, query.musicFolderId?.let { "musicFolderId" to it }).toMap()
                ListRequestSpec("getSongsByGenre", parameters, canonicalListKey("getSongsByGenre", parameters), true, "count", null) {
                    val tracks = parseReaderSongsByGenre(it)
                    ParsedList(tracks.map { t -> CacheListMember(CacheItemKind.Track, t.rawId) }, CacheEntities(tracks = tracks))
                }
            }
            is LibraryQuery.Songs -> songsNamed("")
            is LibraryQuery.SongsFound -> songsNamed(query.text)
            is LibraryQuery.AlbumsFound -> {
                val parameters = mapOf("query" to query.text, "artistCount" to "0", "songCount" to "0")
                ListRequestSpec("search3", parameters, canonicalListKey("search3", parameters), true, "albumCount", null, offsetParameter = "albumOffset", parse = {
                    val albums = parseReaderFoundAlbums(it)
                    ParsedList(albums.map { a -> CacheListMember(CacheItemKind.Album, a.rawId) }, CacheEntities(albums = albums))
                })
            }
            LibraryQuery.Downloaded, LibraryQuery.DownloadedAlbums, LibraryQuery.DownloadedAlbumsRecent, LibraryQuery.DownloadedArtists, LibraryQuery.DownloadedPlaylists,
            LibraryQuery.Pinned, LibraryQuery.RecentlySearched, is LibraryQuery.ArtistTopSongs,
            is LibraryQuery.Album, is LibraryQuery.Artist, is LibraryQuery.Playlist ->
                error("a detail query is not a list")
        }

        /** Every song whose words hold [text]; with none, every song. */
        private fun songsNamed(text: String, sort: ListSort? = null): ListRequestSpec {
            val parameters = mapOf("query" to text, "artistCount" to "0", "albumCount" to "0") +
                listOfNotNull(sort?.let { "dulcetSort" to it.wireName })
            return ListRequestSpec("search3", parameters, canonicalListKey("search3", parameters), true, "songCount", null, offsetParameter = "songOffset", listSort = sort, parse = {
                val tracks = parseReaderAllSongs(it)
                ParsedList(tracks.map { t -> CacheListMember(CacheItemKind.Track, t.rawId) }, CacheEntities(tracks = tracks))
            })
        }

        /** Every song in an order of the server's making: a list of its own, kept beside the others. */
        fun songsSorted(sort: ListSort): ListRequestSpec = songsNamed("", sort)

        fun homeRow(row: LibraryHomeRow, homeRowSize: Int): ListRequestSpec = when (row) {
            is LibraryHomeRow.Albums -> albumList(LibraryQuery.AlbumList(row.type), homeRowSize)
            LibraryHomeRow.Favourites -> of(LibraryQuery.Starred)
        }

        fun albumsSorted(sort: ListSort, extension: Boolean): ListRequestSpec {
            val order = sort.takeIf { it in (if (extension) ListSort.albums else ListSort.standardAlbums) } ?: ListSort.Title
            val query = if (extension) LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName) else when (order) {
                ListSort.Artist -> LibraryQuery.AlbumList(AlbumListType.AlphabeticalByArtist)
                ListSort.RecentlyAdded -> LibraryQuery.AlbumList(AlbumListType.Newest)
                ListSort.ReleaseDate -> LibraryQuery.AlbumList(AlbumListType.ByYear, 9999, 1)
                ListSort.ReleaseDateAscending -> LibraryQuery.AlbumList(AlbumListType.ByYear, 1, 9999)
                ListSort.LastPlayed -> LibraryQuery.AlbumList(AlbumListType.Recent)
                ListSort.MostPlayed -> LibraryQuery.AlbumList(AlbumListType.Frequent)
                else -> LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName)
            }
            val spec = albumList(query, null, order.takeIf { extension })
            // A single activity shelf and a paged catalog cannot share the same window.
            return spec.copy(listSort = order, paged = true, singlePageSize = null,
                listKey = if (spec.paged) spec.listKey else "${spec.listKey}#albums")
        }

        private fun albumList(query: LibraryQuery.AlbumList, homeRowSize: Int?, sort: ListSort? = null): ListRequestSpec {
            val parameters = listOfNotNull(
                "type" to query.type.wireName,
                sort?.let { "dulcetSort" to it.wireName },
                query.fromYear?.let { "fromYear" to it.toString() },
                query.toYear?.let { "toYear" to it.toString() },
                query.genre?.let { "genre" to it },
                query.musicFolderId?.let { "musicFolderId" to it },
            ).toMap()
            val key = canonicalListKey("getAlbumList2", parameters)
            val paged = query.type.paged && homeRowSize == null
            return ListRequestSpec(
                endpoint = "getAlbumList2",
                parameters = parameters,
                // A home row is one page of 20 and must not share a key with the windowed grid of
                // the same request, or writing the row would replace the grid's cached pages.
                listKey = if (homeRowSize != null) "$key#home" else key,
                paged = paged,
                sizeParameter = "size",
                singlePageSize = if (paged) null else (homeRowSize ?: SINGLE_PAGE_SIZE),
            ) {
                val albums = parseReaderAlbumList(it)
                ParsedList(albums.map { a -> CacheListMember(CacheItemKind.Album, a.rawId) }, CacheEntities(albums = albums))
            }
        }

        private fun whole(endpoint: String, parameters: Map<String, String>, parse: (String) -> ParsedList) =
            ListRequestSpec(endpoint, parameters, canonicalListKey(endpoint, parameters), false, null, null, parse = parse)

        /** Activity-ordered lists and `random` are one page of this size (§16.9). */
        const val SINGLE_PAGE_SIZE = 100
    }
}

/** What a queue goes on with: the [items] that can play, the rows [passed] to find them, and the place after those. */
internal class LibraryListRun(val items: List<LibraryItem>, val passed: List<String>, val nextOffset: Int, val ends: Boolean)

/** Rows read again before the place a queue ended at, and the most one request asks for ([ListWindow.readOn]). */
private const val QUEUE_OVERLAP = 50
private const val MAX_READ = 500
private const val QUEUE_READS = 5

internal data class ParsedList(val members: List<CacheListMember>, val entities: CacheEntities)

/** A page read, bracketed by its two readings. */
internal data class PageRead(
    val offset: Int,
    val requested: Int,
    val parsed: ParsedList,
    val totalCount: Int?,
    val before: ScanStatusReading?,
    val after: ScanStatusReading?,
    val afterError: DomainError?,
    val issueSeq: Long,
)

/** A short answer can be a server limit. Fill a connected range by advancing only past rows received. */
internal suspend fun LibraryReader.listPage(spec: ListRequestSpec, offset: Int, size: Int, fill: Boolean): PageRead {
    val members = mutableListOf<CacheListMember>()
    val entities = mutableListOf<CacheEntities>()
    var total: Int? = null
    var before: ScanStatusReading? = null
    while (true) {
        val at = offset + members.size
        val remaining = size - members.size
        val parameters = spec.parameters + (spec.sizeParameter!! to remaining.toString()) + (spec.offsetParameter to at.toString())
        val sent = sendChecked(spec.endpoint, parameters)
        if (members.isEmpty()) before = sent.before
        val page = spec.parse(sent.response.body)
        total = sent.response.totalCount ?: total
        if (page.members.size > remaining || (page.members.isEmpty() && total != null && at < total)) {
            throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
        }
        members += page.members
        entities += page.entities
        if (!fill || page.members.isEmpty() || members.size == size || (total != null && offset + members.size >= total)) {
            val parsed = if (entities.size == 1) page else ParsedList(members, entities.merge())
            return PageRead(offset, size, parsed, total, before, null, null, sent.issueSeq)
        }
    }
}

internal data class SongPage(val list: String, val offset: Int, val size: Int, val fill: Boolean,
                             val epoch: String, val path: Long)

/** Every song, as far as it has been read under one stamp: what the pages so far held (§16.9). */
internal class SongsPartRead(val epochKey: String?, val startedAt: Long, val step: Int, val total: Int?) {
    val members = mutableListOf<CacheListMember>()
    val ids = mutableSetOf<String>()
    /** Each page's reading from before it: the one made after the last page is held against them all. */
    val befores = mutableListOf<ScanStatusReading?>()
    var rows = 0
    var issueSeq = 0L
}

private enum class PageMode { Append, Replace, Prepend }

/**
 * What one extend did. [NotNeeded] is a proof that nothing is owed: the window is complete at that
 * end, or the viewport is more than a page away from it. [Discarded]: the page was read, but its
 * stamp had moved, and the rebase that followed left the window settled under one stamp — so one
 * more read of the page is worth making at once. [NotMade] is everything else — offline, a failed
 * read, a page discarded by a rebase whose stamp kept moving, a window that must first be read
 * live. An extend that ends [Discarded] or [NotMade] is owed.
 */
private enum class ExtendResult { Made, NotNeeded, Discarded, NotMade }

/** One list screen: a paged window, or a single response. */
internal class ListWindow(
    reader: LibraryReader,
    query: LibraryQuery,
    private val listed: ListRequestSpec,
    forCar: Boolean = false,
    listener: (LibraryPublication) -> Unit,
) : ReaderHandle(reader, query, listener, forCar) {
    private val pageSize = reader.config.pageSize

    /** The list shown, including the order chosen where the server makes it. */
    private var spec: ListRequestSpec = chosenSpec()

    override val lock: Mutex get() = reader.listLock(spec.listKey)

    override fun keepLists(keys: MutableSet<String>) {
        keys += spec.listKey
        if (showsFavourites) keys += favourites.listKey
    }

    /**
     * The viewport, in server positions. A new handle opens at the TOP of its list, whatever depth
     * a previous session's window was left at: a window that starts deeper is rebased around the
     * top on its first live read, so the start of a list is never unreachable (review finding B2).
     */
    private var viewport: IntRange = 0..0
    private var viewportFirstRawId: String? = null

    /**
     * Bumped by every viewport the shell sets. A rebase's re-anchor moves [viewport] only if this is
     * unchanged since the rebase began: a viewport the person set meanwhile wins.
     */
    private var viewportSerial = 0

    /** Positions of the last publication's items, parallel to [published]. */
    private var publishedPositions: List<Int> = emptyList()

    /**
     * Set while this device's own rows stand in for a list read from the server: where that list has each of them. A
     * row's number here is no place there, and a list read on at one came back somewhere else.
     */
    private var storedPlaces: Lazy<Map<String, Int>>? = null

    /** Bumped by every rebase; a page read from an older generation is discarded on arrival. */
    private var generation = 0

    /**
     * Extends ("load more", "load before") that were not made because the reader was offline —
     * asked for while offline, or refused unsent at the queue. They are OWED, like a refused page
     * read ([readOwed]), but beyond the screen's own pages, so a revalidation of the viewport does
     * not make them: the reconnect re-issues each after this screen's revalidation (§16.14).
     */
    private val owedExtends = mutableSetOf<PageMode>()

    override fun owesMore(): Boolean = owedExtends.isNotEmpty()

    /**
     * Each extend's own failure, kept apart from the window's [failure]: an operation that succeeds
     * clears only its own (round-9 review, S9-1). A page landing for one end never erases a failure
     * the other end is still owed for.
     */
    private val extendFailures = mutableMapOf<PageMode, DomainError>()

    override fun owedFailure(): DomainError? = owedExtends.firstNotNullOfOrNull { extendFailures[it] }

    private var pendingAnchor: LibraryAnchor? = null
    private var activeJumpJob: Job? = null
    /** A letter asked of the server and not reached yet, and the row that was at the top when it was. */
    private var owedLetter: Pair<String, String?>? = null
    private var cachedLeadingPlacement: Triple<String?, Boolean, CatalogLetterPlacement>? = null

    /** The letters single rows of this list were under, by place, for as long as the catalog stands still. */
    private val probedRanks = mutableMapOf<Int, Int>()
    private var probedRanksOf: Triple<String?, LetterJumpMode, Boolean>? = null

    // ---- Songs, held whole (§16.9) ------------------------------------------------------------------

    /** The sort and filter of Songs or Albums a queue was started with ([readOn]). The page's may have changed since. */
    private var queuedChoice: Pair<String, String>? = null

    private val songsChoice: Pair<String, String>?
        get() = (query as? LibraryQuery.Songs)?.let { queuedChoice ?: reader.categoryChoice("songs", it.sort, it.filter) }

    private val albumsChoice: Pair<String, String>
        get() = queuedChoice ?: reader.categoryChoice("albums", "title", "all")

    private fun arrangeSongs(songs: List<LibraryItem>, keepsOrder: Boolean): List<LibraryItem> {
        val (sort, filter) = songsChoice ?: return songs
        val shown = localOrder?.shown ?: ListSort.songs.choice(sort).shown
        val local = !keepsOrder && !(reader.listsSongsByTitle && shown == "title")
        return reader.arrangeCategory(songs, "songs", if (local) shown else null, filter)
    }

    /** There are more songs than are sorted here, as far as this device knows. */
    private fun tooManySongs(sorted: ListRequestSpec? = null): Boolean =
        reader.sessionEpoch?.let { it.key in reader.songsTooManyUnder } == true ||
            listOfNotNull(sorted, listed).any { (cache.listState(it.listKey)?.total ?: 0) > reader.config.wholeSongsLimit }

    /** The list the chosen order is read from. A filter is of songs held here, so it takes no order from the server. */
    private fun chosenSpec(): ListRequestSpec {
        if (query == LibraryQuery.AllAlbums) {
            return ListRequestSpec.albumsSorted(ListSort.named(albumsChoice.first) ?: ListSort.Title, reader.serverSortsAlbums)
        }
        val (sort, filter) = songsChoice ?: return listed
        val order = ListSort.named(sort) ?: return listed
        if (order == ListSort.Title || order !in ListSort.songs || order.songVersion > reader.songSortVersion ||
            filter.lowercase() !in setOf("", "all")) return listed
        return ListRequestSpec.songsSorted(order).takeIf { order.songVersion == 2 || tooManySongs(it) } ?: listed
    }

    /** What stays on screen while the first page of another order is on its way: rows under a heading they are not in the order of would be wrong. */
    private var shownMeanwhile: LibraryPublication? = null
    private var lastList: LibraryPublication? = null

    /** The list has not been read since this screen opened or changed to it. */
    private var readAnew = true

    /**
     * Changes to the chosen order's list. Nothing of the one left lands in it: its generation is over,
     * and the caller ends its reads. Returns false when the list is already the one chosen.
     */
    private fun followChoice(): Boolean {
        val chosen = chosenSpec()
        if (chosen.listKey == spec.listKey) return false
        generation += 1
        spec = chosen
        viewport = 0..0
        viewportFirstRawId = null
        viewportSerial += 1
        pendingAnchor = null
        owedLetter = null
        cachedLeadingPlacement = null
        probedRanks.clear()
        holdsPlaceInNewList = false
        owedExtends.clear()
        extendFailures.clear()
        failure = null
        readAnew = true
        shownMeanwhile = (shownMeanwhile ?: lastList)?.takeIf { it.items.isNotEmpty() }?.copy(anchor = null)
        return true
    }

    /** Inside a read that found the list must be another one: that one is read instead. */
    private suspend fun followChoiceAndRead(): Boolean {
        if (closed || !followChoice()) return false
        endOtherReads()
        // Said only of a read that comes: the read this is inside of publishes last when none does.
        revalidationPending = reader.online && needsRevalidation()
        if (revalidationPending) launchRead {
            try {
                revalidateAutomatically(RevalidateCause.Open)
            } finally {
                revalidationPending = false
            }
        }
        return true
    }

    private suspend fun learnServerSorts() {
        if (needsSorts() || (query is LibraryQuery.Songs && tooManySongs())) reader.learnServerSorts()
    }

    /** Every song is in this window, and few enough to sort here. */
    private fun holdsAllSongs(state: CachedListState?): Boolean = query is LibraryQuery.Songs && state != null &&
        state.firstLoadedOffset == 0 && state.endLoadedOffset <= reader.config.wholeSongsLimit &&
        (state.coverage == CacheCoverage.Complete || state.total?.let { state.endLoadedOffset >= it } == true)

    /**
     * Whether this list is to be read whole. OpenSubsonic has no list of all songs by title, and an
     * empty `search3` answers in an order of the server's own (Navidrome: the order it added them), so
     * a page of it can be neither called sorted nor searched by letter. Dulcet Server does list by
     * title; there the whole list is needed only for another sort, or for a filter to be complete.
     */
    private fun wantsAllSongs(epoch: CatalogEpoch): Boolean {
        val (sort, filter) = songsChoice ?: return false
        if (spec.listSort != null || epoch.key in reader.songsTooManyUnder) return false
        if (!reader.listsSongsByTitle) return true
        // Not known before the first read, which then finds out: paged first, that read would answer in
        // title order whatever order was chosen, and nothing would read the rest.
        val total = cache.listState(spec.listKey)?.total
        return (total == null || total <= reader.config.wholeSongsLimit) &&
            (sort.lowercase() != "title" || filter.lowercase() !in setOf("", "all"))
    }

    private fun needsAllSongs(epoch: CatalogEpoch): Boolean =
        wantsAllSongs(epoch) && !holdsAllSongs(cache.listState(spec.listKey))

    private fun songsOrder(state: CachedListState?): LibrarySongsOrder? {
        val requested = songsChoice?.first ?: return null
        val sort = ListSort.songs.choice(requested).shown ?: "title"
        return when {
            // Never read here: what is shown is this device's own view, sorted as chosen (§16.14).
            state == null -> LibrarySongsOrder(sort, choosable = true, whole = false)
            spec.listSort != null -> LibrarySongsOrder(spec.listSort!!.wireName, choosable = true, whole = holdsAllSongs(state), byServer = true)
            holdsAllSongs(state) -> LibrarySongsOrder(sort, choosable = true, whole = true)
            reader.listsSongsByTitle -> {
                val few = state.total?.let { it <= reader.config.wholeSongsLimit } == true
                LibrarySongsOrder("title", choosable = few || (reader.songSortVersion > 0), whole = false, byServer = !few && (reader.songSortVersion > 0))
            }
            else -> LibrarySongsOrder(LibrarySongsOrder.SERVER, choosable = false, whole = false)
        }
    }

    override fun uncovered() {
        if (query is LibraryQuery.Songs || query == LibraryQuery.AllAlbums) followChoice()
    }

    override fun orderChanged() {
        if (closed || (query !is LibraryQuery.Songs && query != LibraryQuery.AllAlbums)) return
        if (followChoice()) {
            endReads()
            revalidationPending = reader.online && needsRevalidation()
            emitSnapshot()
            if (revalidationPending) launchRead {
                try {
                    revalidateAutomatically(RevalidateCause.Open)
                } finally {
                    revalidationPending = false
                }
            }
            return
        }
        val epoch = reader.sessionEpoch ?: return
        if (!reader.online) return
        if (needsMoreForSongs(epoch) || needsSorts()) launchRead { revalidateAutomatically(RevalidateCause.Open) }
    }

    /** What the chosen sort or filter needs read that is not here yet. */
    private fun needsSorts(): Boolean = !reader.sortsLearned && (query == LibraryQuery.AllAlbums ||
        (query is LibraryQuery.Songs && ListSort.named(songsChoice?.first.orEmpty())?.songVersion == 2))

    private fun needsMoreForSongs(epoch: CatalogEpoch): Boolean =
        needsAllSongs(epoch) || needsSongAlbums(epoch) || needsFavouriteSongs(epoch)

    // Of too many songs to hold, the rows read so far would show only some of the favorites or downloads.
    // Both are lists of their own: the server's favorites, and what this device keeps.

    private val favourites: ListRequestSpec by lazy { ListRequestSpec.of(LibraryQuery.Starred) }

    val showsFavourites: Boolean
        get() = query == LibraryQuery.Starred || songsChoice?.second?.lowercase() in FAVOURITE_FILTERS

    private fun favouriteItems(): List<LibraryItem> {
        val rows = cache.favouriteRows(favourites.listKey, reader.overlay.addedFavourites())
        return itemsOf(rows, dedupe = true).first.filter {
            when (it) {
                is LibraryItem.Track -> it.starred == true
                is LibraryItem.Album -> it.starred == true
                is LibraryItem.Artist -> it.starred == true
                else -> false
            }
        }
    }

    private fun needsFavouriteSongs(epoch: CatalogEpoch, tooMany: Boolean = false): Boolean {
        if (songsChoice?.second?.lowercase() !in FAVOURITE_FILTERS) return false
        if (!tooMany && (wantsAllSongs(epoch) || holdsAllSongs(cache.listState(spec.listKey)))) return false
        val state = cache.listState(favourites.listKey) ?: return true
        val readAt = reader.liveListReads[favourites.listKey] ?: return true
        return state.windowEpoch != epoch.key || cache.now() - readAt >= reader.config.revalidateWithinMillis
    }

    /** All the favorite or downloaded songs, when the list itself is only partly here. */
    private fun filteredSongs(state: CachedListState?): List<LibraryItem>? {
        val filter = songsChoice?.second?.lowercase() ?: return null
        if (holdsAllSongs(state)) return null
        val rows = when (filter) {
            "downloaded" -> reader.downloads.downloadedTrackRawIds(cache.serverId).sorted().mapNotNull(cache::track)
                .mapIndexed { index, track -> CachedListRow(index, CacheItemKind.Track, track = track) }
            in FAVOURITE_FILTERS -> return favouriteItems().filterIsInstance<LibraryItem.Track>()
            else -> return null
        }
        return itemsOf(rows, dedupe = true).first
    }

    /**
     * Reads every song under one stamp: the pages between a reading that opened the first and one made
     * after the last. Returns false when there are too many ([LibraryReaderConfig.wholeSongsLimit]),
     * and the list is then paged in the server's order. Each page's rows are kept as they arrive, so a
     * read that fails part way still leaves them to the device's own view; the list itself is written
     * once, whole, so no part of it is ever shown as all of it. The next try goes on from the page that
     * failed ([SongsPartRead]): on a slow line with 10,000 songs, one that starts over may never end.
     */
    private suspend fun readAllSongs(epoch: CatalogEpoch, attempt: Int = 0): Boolean {
        generation += 1
        val gen = generation
        val limit = reader.config.wholeSongsLimit
        val asked = reader.config.wholeSongsPageSize
        val kept = reader.songsPartRead?.takeIf {
            attempt == 0 && epoch.key != null && it.epochKey == epoch.key && cache.now() - it.startedAt < reader.config.epochIntervalMillis
        }
        reader.songsPartRead = null
        val read = kept ?: run {
            val startedAt = cache.now()
            val (first, beyond) = coroutineScope {
                val first = async { readPage(0, asked, bracketed = false) }
                val beyond = async { readPage(limit, 1, bracketed = false) }
                first.await() to beyond.await()
            }
            reader.forgetSongPages()
            if (first == null || beyond == null || gen != generation || closed) return true
            if (beyond.parsed.members.isNotEmpty() || (first.totalCount ?: 0) > limit) {
                reader.songsTooManyUnder += epoch.key
                return false
            }
            // A server may answer fewer rows than were asked for, and then that is its page. Only an
            // empty page, or the total, ends the list (§16.12).
            SongsPartRead(epoch.key, startedAt, step = first.parsed.members.size, total = first.totalCount).also { it.keep(first, epoch) }
        }
        reader.songsPartRead = read
        val total = read.total
        var ended = read.step == 0 || (total != null && read.rows >= total)
        // A short first page is followed by one alone.
        var together = if (read.step < asked && read.rows == read.step) 1 else reader.config.wholeSongsInFlight
        while (!ended) {
            val start = read.rows
            val pages = coroutineScope {
                (0 until together).map { async { readPage(start + it * read.step, read.step, bracketed = false) } }.awaitAll()
            }
            if (gen != generation || closed) return true
            reader.forgetSongPages()
            for (page in pages) {
                if (page == null) return true
                // A row past a short page means the list moved between the two: read it again.
                if (page.offset != read.rows && page.parsed.members.isNotEmpty()) {
                    reader.songsPartRead = null
                    return if (attempt < reader.config.maxTearRetries) readAllSongs(reader.sessionEpoch ?: epoch, attempt + 1) else false
                }
                read.keep(page, epoch)
                if (page.parsed.members.isEmpty()) ended = true
            }
            if (read.rows > limit) {
                reader.songsPartRead = null
                reader.songsTooManyUnder += epoch.key
                return false
            }
            if (total != null && read.rows >= total) ended = true
            together = reader.config.wholeSongsInFlight
        }
        val after = readAfter(owe = { readOwed = true }) ?: return true
        if (gen != generation || closed) return true
        reader.songsPartRead = null
        val members = read.members
        val issueSeq = read.issueSeq
        val checks = read.befores.map { checkPage(epoch.stamp, it, after.reading) }
        if (PageCheck.Unread in checks) {
            failure = after.error
            return true
        }
        val moved = PageCheck.Fired in checks || PageCheck.ScanEnded in checks
        val latest = reader.sessionEpoch ?: epoch
        if (moved && attempt < reader.config.maxTearRetries) return readAllSongs(latest, attempt + 1)
        val windowEpoch = if (moved) latest else epoch
        val now = cache.now()
        val held = holdsAllSongs(cache.listState(spec.listKey))
        cache.writeWholeList(
            CacheWriteStamp(issueSeq, now, windowEpoch.key),
            CacheEntitySource.ListPage,
            CachedListState(
                spec.listKey, windowEpoch.key, windowEpoch.folderIds, 0, members.size, members.size,
                when {
                    PageCheck.Scanning in checks -> CacheCoverage.UnverifiedScanning
                    moved -> CacheCoverage.UnverifiedChanging
                    PageCheck.NoEpoch in checks -> CacheCoverage.UnverifiedNoEpoch
                    else -> CacheCoverage.Complete
                },
                now, now, issueSeq,
            ),
            members,
            CacheEntities(),
        )
        cache.evictIfNeeded()
        // A window of the server's own order has no place in the sorted list worth keeping.
        if (!held) viewportFirstRawId = null
        holdsPlaceInNewList = held
        viewport = 0..0
        viewportSerial += 1
        markLive()
        return true
    }

    private fun SongsPartRead.keep(page: PageRead, epoch: CatalogEpoch) {
        page.parsed.members.forEach { if (ids.add(it.rawId)) members += it }
        befores += page.before
        rows += page.parsed.members.size
        issueSeq = maxOf(issueSeq, page.issueSeq)
        cache.writeEntities(CacheWriteStamp(page.issueSeq, cache.now(), epoch.key), CacheEntitySource.ListPage, page.parsed.entities)
    }

    /** Set by a re-read of a list held whole: the next publication says where the first visible song went. */
    private var holdsPlaceInNewList = false

    /** A song carries no date; its album does. The albums are read when that order is chosen (§16.9). */
    private fun needsSongAlbums(epoch: CatalogEpoch): Boolean = spec.listSort == null && songsChoice?.first?.isReleaseDateSort() == true &&
        epoch.key !in reader.songAlbumsReadUnder && holdsAllSongs(cache.listState(spec.listKey))

    private suspend fun readSongAlbums(epoch: CatalogEpoch) {
        val known = cache.localAlbums().mapTo(mutableSetOf()) { it.record.rawId }
        if (cache.listRows(spec.listKey).all { it.track?.record?.albumRawId?.let(known::contains) != false }) {
            reader.songAlbumsReadUnder += epoch.key
            return
        }
        var offset = 0
        while (offset <= reader.config.wholeSongsLimit) {
            val parameters = mapOf("type" to AlbumListType.AlphabeticalByName.wireName, "size" to "500", "offset" to offset.toString())
            val sent = try {
                reader.sendChecked("getAlbumList2", parameters)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (thrown: Throwable) {
                readFailed(thrown)
                return
            }
            if (closed) return
            val albums = try {
                parseReaderAlbumList(sent.response.body)
            } catch (thrown: LibraryRequestFailure) {
                failure = thrown.error
                return
            }
            if (albums.isEmpty()) break
            cache.writeEntities(CacheWriteStamp(sent.issueSeq, cache.now(), epoch.key), CacheEntitySource.ListPage, CacheEntities(albums = albums))
            offset += albums.size
            if (sent.response.totalCount?.let { offset >= it } == true) break
        }
        reader.songAlbumsReadUnder += epoch.key
    }

    /**
     * Whether this list was read live in this session — by this handle or an earlier one for the
     * same list (§16.12 tear rule 2 applies at the FIRST live read of the session).
     */
    private val liveThisSession: Boolean get() = spec.listKey in reader.liveListReads

    override fun needsRevalidation(): Boolean {
        if (query == LibraryQuery.ShuffleSongs || hasUnansweredRead || needsSorts() || reader.owesListReread(query)) return true
        val epoch = reader.sessionEpoch ?: return true
        val state = cache.listState(spec.listKey) ?: return true
        return mustRebase(state, epoch) || !readRecently(state, epoch) || needsMoreForSongs(epoch)
    }

    /**
     * Plays change with every song heard. Such an order is read again each time it is opened, and as a
     * whole: a new first page has no place before the old second one.
     */
    private fun ordersByPlays(): Boolean = spec.listSort?.byPlays == true

    override fun mentionsAny(rawIds: Set<String>): Boolean =
        published.any { it.rawId in rawIds } || playlistsListed.any { it in rawIds }

    /** Every playlist the server's list has, shown here or not: one kept or put in the Server Library comes into view by that. */
    private var playlistsListed: Set<String> = emptySet()

    /** What a list of playlists shows of [read], with pending changes: all of it, or one library's (§29.9), sorted and filtered. */
    private fun playlistsShown(read: List<LibraryItem>): List<LibraryItem> {
        playlistsListed = read.mapTo(mutableSetOf()) { it.rawId }
        val all = reader.playlistOverlay.overlayList(read)
        val shown = when (query) {
            is LibraryQuery.MyPlaylists -> all.filter { it is LibraryItem.Playlist && it.inMyLibrary }
            is LibraryQuery.ServerPlaylists -> all.filter { it is LibraryItem.Playlist && it.inServerLibrary }
            else -> all
        }
        return arrangeLocal(shown, if (query is LibraryQuery.ServerPlaylists) "server.playlists" else "playlists")
    }

    private var localOrder: ListOrder? = null

    private fun arrangeLocal(items: List<LibraryItem>, category: String): List<LibraryItem> {
        val (sort, filter) = reader.categoryChoice(category, "title", "all")
        val order = localOrders(category, items).choice(sort)
        localOrder = order
        return reader.arrangeCategory(items, category, order.shown, if ((query as? LibraryQuery.PlaylistList)?.isPage == false) "all" else filter)
    }

    override fun awaitsQuietEpoch(): Boolean = when (cache.listState(spec.listKey)?.coverage) {
        CacheCoverage.UnverifiedChanging -> true
        CacheCoverage.UnverifiedScanning -> reader.sessionEpoch?.scanning == false
        else -> false
    }

    // ---- Revalidation -------------------------------------------------------------------------------

    /**
     * Whether the stored window cannot be revalidated in place: its epoch is not the current one
     * (tear rules 2 and 3), it holds unguarded pages and the server is no longer scanning, its stamp
     * kept moving last time, or the viewport lies outside it.
     */
    private fun mustRebase(state: CachedListState, epoch: CatalogEpoch): Boolean =
        state.windowEpoch != epoch.key ||
            (state.coverage == CacheCoverage.UnverifiedScanning && !epoch.scanning) ||
            state.coverage == CacheCoverage.UnverifiedChanging ||
            (spec.paged && (viewport.first < state.firstLoadedOffset ||
                (viewport.first >= state.endLoadedOffset && state.endLoadedOffset > state.firstLoadedOffset)))

    /**
     * Whether this revalidation will read, decided BEFORE anything says `revalidating`: when the
     * list is torn, not read recently under the current epoch, or refreshed (for unpaged lists too).
     * The same rule as [readsOnReconnect], and the one [performRevalidate] applies once it has the
     * epoch.
     */
    private fun readComing(cause: RevalidateCause): Boolean =
        cause == RevalidateCause.Refresh || needsRevalidation()

    private suspend fun listEpoch(): CatalogEpoch? = when (val reading = reader.ensureEpochReporting()) {
        is ReaderConnectionOutcome.Read -> reading.epoch
        is ReaderConnectionOutcome.Failed -> {
            if (reader.online) failure = reading.error else readOwed = true
            null
        }
        ReaderConnectionOutcome.InternalFailure -> error("Epoch read failed")
    }

    override suspend fun performRevalidate(requested: RevalidateCause) {
        if (closed || !reader.online) return
        val cause = takeOwed(requested)
        // Owed extends are made after the revalidation, whether or not it reads anything: the ones
        // owed now, so one owed meanwhile is made by the next revalidation. Each stays owed until it
        // is made or proven unneeded, so one not yet made when this revalidation throws is still
        // owed (round-7 review), and the screen is never `live` while it is (round-9 review).
        revalidateThenExtend(cause, owedExtends.toList())
    }

    /** [performRevalidate]'s body; [extends] holds the extends owed when it began. */
    private suspend fun revalidateThenExtend(cause: RevalidateCause, extends: List<PageMode>) {
        if (!readComing(cause)) {
            // Fresh: nothing is read, so nothing says `revalidating` — and nothing is republished,
            // unless a `revalidating` this handle already published must be taken back.
            if (extends.isNotEmpty()) {
                makeOwedExtends(extends)
                return
            }
            if (revalidationPending) {
                revalidationPending = false
                emitSnapshot()
            }
            return
        }
        if (cause != RevalidateCause.Open && cache.listState(spec.listKey) != null) {
            inFlight += 1
            emitSnapshot()
            inFlight -= 1
        }
        live {
            val epoch = listEpoch() ?: return@live
            if (spec.listSort != null || needsSorts()) {
                learnServerSorts()
                if (closed || followChoiceAndRead()) return@live
            }
            if (!spec.paged) {
                readWhole(epoch)
                return@live
            }
            val state = cache.listState(spec.listKey)
            val torn = state == null || mustRebase(state, epoch) || (ordersByPlays() && !readRecently(state, epoch))
            // The 60-second rule spares a fresh window a re-read; it never spares a torn one.
            val fresh = !hasUnansweredRead && !torn && state != null &&
                cause != RevalidateCause.Refresh && readRecently(state, epoch)
            val measuring = wantsAllSongs(epoch)
            if (measuring) {
                val held = holdsAllSongs(state)
                if ((fresh && held) || readAllSongs(epoch)) {
                    if (failure == null && needsSongAlbums(epoch)) readSongAlbums(epoch)
                    return@live
                }
                // Too many to hold: a place in the sorted list says nothing about the server's own.
                if (held) viewport = 0..0
                learnServerSorts()
                if (closed || followChoiceAndRead()) return@live
            }
            if (needsFavouriteSongs(epoch, tooMany = measuring)) {
                reader.listLock(favourites.listKey).withLock { readWhole(epoch, favourites) }
                if (failure != null) return@live
            }
            if (measuring) {
                rebase(reader.sessionEpoch ?: epoch, attempt = 0)
                return@live
            }
            if (fresh) return@live
            if (torn || state == null) {
                rebase(epoch, attempt = 0) // settled or not, what it read is this screen's read
            } else {
                revalidateViewport(epoch)
            }
            // The list just read may say how many songs there are, and the server which orders it makes.
            learnServerSorts()
            followChoiceAndRead()
            Unit
        }
        if (extends.isNotEmpty()) makeOwedExtends(extends) else emitSnapshot()
    }

    /**
     * Makes the extends that were owed ([makeExtend]). One that is not made — offline, refused,
     * failed, discarded, or on a window this session has not yet read live — stays owed, for the
     * next revalidation; one proven unneeded ([ExtendResult.NotNeeded]) is dropped. None is read on
     * a window whose stamp kept moving through this revalidation's rebase
     * (`unverified(changing)`): the page would only be discarded by another rebase, doubling what a
     * revalidation costs while the server's stamp keeps moving (round-9 review). It stays owed, and
     * the revalidation that finds the stamp still ([awaitsQuietEpoch]) makes it.
     */
    private suspend fun makeOwedExtends(extends: List<PageMode>) {
        for (mode in extends) {
            if (closed) return
            if (!reader.online) break
            if (cache.listState(spec.listKey)?.coverage == CacheCoverage.UnverifiedChanging) break
            // The revalidation just made is this screen's read: a window it left unread live is not
            // read again here, back to back — the extend stays owed to the next one (round-8 review).
            makeExtend(mode, readFirstIfUnread = false, retryDiscarded = true)
        }
        // An extend that found nothing to read (the window complete, or the viewport moved away)
        // leaves nothing coming: a `revalidating` published at the transition is taken back.
        revalidationPending = false
        emitSnapshot()
    }

    /**
     * The 60-second rule (§16.11 rule 3): read live under the CURRENT epoch within the interval. A
     * server with no epoch has no current epoch, so nothing is ever read recently under it — two
     * no-epoch readings are never "unchanged". Songs held whole is the exception: it is twenty
     * requests, not one, so it is read again as often as the stamp is, and by its age alone where
     * the server has no stamp. Plays and favorites from elsewhere still arrive that way. On mobile data
     * an unchanged stamp is enough, whatever the age.
     */
    private fun readRecently(state: CachedListState, epoch: CatalogEpoch): Boolean {
        val readAt = reader.liveListReads[spec.listKey] ?: return false
        if (readAnew && ordersByPlays()) return false
        val whole = holdsAllSongs(state)
        if (epoch.key == null && !whole) return false
        if (whole && reader.networkConstrained && epoch.key != null && state.windowEpoch == epoch.key) return true
        val within = if (whole) reader.config.epochIntervalMillis else reader.config.revalidateWithinMillis
        return state.windowEpoch == epoch.key && cache.now() - readAt < within
    }

    private suspend fun readWhole(epoch: CatalogEpoch, spec: ListRequestSpec = this.spec) {
        val parameters = spec.parameters + listOfNotNull(spec.singlePageSize?.let { "size" to it.toString() })
        val sent = try {
            reader.sendWholeList(if (spec === this.spec) query else LibraryQuery.Starred, spec.endpoint, parameters)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (thrown: Throwable) {
            readFailed(thrown)
            return
        }
        val now = cache.now()
        val stamp = CacheWriteStamp(sent.issueSeq, now, epoch.key)
        val state = CachedListState(spec.listKey, epoch.key, epoch.folderIds, 0, 0, sent.response.totalCount, CacheCoverage.Complete, now, now, sent.issueSeq)
        try {
            if (spec.endpoint == "getArtists") {
                cache.writeArtistList(stamp, state, sent.response.body)
            } else {
                val parsed = spec.parse(sent.response.body)
                cache.writeWholeList(stamp, CacheEntitySource.ListPage, state.copy(endLoadedOffset = parsed.members.size), parsed.members, parsed.entities)
            }
        } catch (thrown: LibraryRequestFailure) {
            failure = thrown.error
            return
        }
        markLive(spec)
        if (query == LibraryQuery.Starred) reader.favouritesRead()
        cache.evictIfNeeded()
    }

    private suspend fun revalidateViewport(epoch: CatalogEpoch) {
        for (offset in viewportPageOffsets()) {
            val gen = generation
            val read = readPage(offset, fill = true) ?: return
            if (gen != generation || closed) return
            when (checkPage(epoch.stamp, read.before, read.after)) {
                PageCheck.Unread -> {
                    failure = read.afterError
                    return
                }
                PageCheck.Fired, PageCheck.ScanEnded -> {
                    rebase(reader.sessionEpoch ?: epoch, attempt = 1)
                    return
                }
                PageCheck.Guarded -> writePage(read, CacheCoverage.Open, epoch, PageMode.Replace)
                PageCheck.Scanning -> writePage(read, CacheCoverage.UnverifiedScanning, epoch, PageMode.Replace)
                PageCheck.NoEpoch -> writePage(read, CacheCoverage.UnverifiedNoEpoch, epoch, PageMode.Replace)
            }
        }
        markLive()
    }

    /**
     * Rebase (§16.12): re-read only the pages intersecting the viewport under [epoch], and drop
     * every other page, in one transaction per rebase. The first visible item stays first.
     *
     * A page whose stamp moved, or whose scan ended while it was read, is re-read under the newer
     * reading, up to [LibraryReaderConfig.maxTearRetries] times. If the stamp is still moving after
     * that with no scan reported, the window is written as `unverified(changing)` — an honest label,
     * not "scanning" — and the next revalidation rebases it again.
     *
     * Returns whether it settled: the window was written under a stamp that held still across its
     * reads. False when nothing was written, or the stamp kept moving.
     */
    private suspend fun rebase(epoch: CatalogEpoch, attempt: Int, anchorBefore: AnchorSource? = firstVisibleAnchorSource()): Boolean {
        generation += 1
        val gen = generation
        val serial = viewportSerial
        val offsets = viewportPageOffsets()
        val reads = coroutineScope { offsets.map { offset -> async { readPage(offset, fill = offsets.size > 1 || viewport.first > offset) } }.awaitAll() }
        if (gen != generation || closed) return false
        val pages = reads.filterNotNull().sortedBy { it.offset }
        if (pages.size != reads.size) return false
        val checks = pages.map { checkPage(epoch.stamp, it.before, it.after) }
        if (PageCheck.Unread in checks) {
            failure = pages[checks.indexOf(PageCheck.Unread)].afterError
            return false
        }
        val moved = PageCheck.Fired in checks || PageCheck.ScanEnded in checks
        val latest = reader.sessionEpoch ?: epoch
        if (moved && attempt < reader.config.maxTearRetries) {
            return rebase(latest, attempt + 1, anchorBefore)
        }
        val coverage = when {
            PageCheck.Scanning in checks -> CacheCoverage.UnverifiedScanning
            moved -> CacheCoverage.UnverifiedChanging
            PageCheck.NoEpoch in checks -> CacheCoverage.UnverifiedNoEpoch
            else -> CacheCoverage.Open
        }
        val windowEpoch = if (moved) latest else epoch
        val first = pages.first().offset
        val members = mutableListOf<CacheListMember>()
        val ids = mutableSetOf<Pair<CacheItemKind, String>>()
        var end = first
        val entities = mutableListOf<CacheEntities>()
        var lastRows = 0
        for (page in pages) {
            if (page.offset > end) break // a gap: keep the contiguous run only
            page.parsed.members.forEach { if (ids.add(it.kind to it.rawId)) members += it }
            end = page.offset + page.parsed.members.size
            lastRows = page.parsed.members.size
            entities += page.parsed.entities
        }
        val total = pages.lastOrNull { it.totalCount != null }?.totalCount
        if (first > 0 && (members.isEmpty() || (total != null && first >= total))) {
            // The anchor lies at or past the list's end — it shrank. Re-anchor on the last page that
            // exists, so no stored row at or beyond the total the server just reported is kept,
            // shown or labelled live. With no total to go by (or one that contradicts the empty
            // page), on the top. Each re-anchor reads a page strictly before this one, so it ends.
            // Offline, it stops here: nothing is sent (§16.14), and the window stays as stored.
            if (!reader.online) return false
            val next = if (moved) latest else epoch
            if (viewportSerial != serial) {
                // The person set a viewport while this rebase read: theirs wins, and the window is
                // rebased around it instead. Bounded by the viewports the shell sends meanwhile.
                return rebase(next, attempt, firstVisibleAnchorSource())
            }
            val lastExisting = if (total != null && total in 1..first) total - 1 else 0
            viewport = lastExisting..lastExisting
            return rebase(next, attempt, anchorBefore)
        }
        val complete = coverage == CacheCoverage.Open && first == 0 &&
            (lastRows == 0 || (total != null && end >= total))
        val now = cache.now()
        val seq = pages.maxOf { it.issueSeq }
        cache.writeWindowPage(
            stamp = CacheWriteStamp(seq, now, windowEpoch.key),
            source = CacheEntitySource.ListPage,
            state = CachedListState(
                spec.listKey, windowEpoch.key, windowEpoch.folderIds, first, end, total,
                if (complete) CacheCoverage.Complete else coverage, now, now, seq,
            ),
            pageStart = first,
            replacedEnd = end,
            members = members,
            entities = entities.merge(),
            // Exactly the rows just read: an empty read keeps nothing.
            keepRange = first until first + members.size,
        )
        cache.evictIfNeeded()
        markLive()
        pendingAnchor = anchorAfterRebase(anchorBefore)
        return !moved
    }

    /**
     * One page read and its *after* reading. The *before* is the reading that was current when the
     * page request was SENT ([LibraryReader.send]); every successful *after* becomes the session's
     * reading, and so the next page's *before*.
     *
     * Offline, it sends nothing (§16.14) and returns null WITHOUT recording a failure — the screen
     * says offline, not that a read failed — and the read is owed to the next reconnect
     * ([readOwed]): no page request once the reader is offline, including one refused at the queue
     * ([ReaderSendRefused]), and for a page answered after the unreachable report, no *after*
     * reading, so the page is not used.
     */
    private suspend fun readPage(
        offset: Int,
        size: Int = pageSize,
        owe: () -> Unit = { readOwed = true },
        fail: (DomainError) -> Unit = { failure = it },
        /** False for one page of several bracketed together: its caller makes the *after* reading. */
        bracketed: Boolean = true,
        fill: Boolean = false,
    ): PageRead? {
        if (!reader.online) {
            owe()
            return null
        }
        // Let only the batch already requested finish off screen. The window that takes it
        // still checks the scan stamp after the read before it can extend its list.
        val request = spec
        val key = reader.sessionEpoch?.key?.takeIf { query is LibraryQuery.Songs }?.let {
            SongPage(request.listKey, offset, size, fill, it, reader.networkPathRevision)
        }
        val page = try {
            if (key == null) reader.listPage(request, offset, size, fill) else reader.songPage(key, request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (thrown: Throwable) {
            val error = thrown.asReaderError()
            when {
                thrown is ReaderSendRefused || error == DomainError.Transport.Cancelled -> owe()
                // It said it sorts and refuses to: the list goes back to the order the server always has.
                "dulcetSort" in spec.parameters && (error as? DomainError.Server.Known)?.code == 0 -> {
                    if (query == LibraryQuery.AllAlbums) reader.albumSortsRefused = true else reader.songSortsRefused = true
                }
                else -> fail(error)
            }
            return null
        }
        if (!bracketed) return page
        val after = readAfter(owe) ?: return null
        if (key != null) reader.forgetSongPage(key)
        return page.copy(after = after.reading, afterError = after.error)
    }

    private class AfterReading(val reading: ScanStatusReading?, val error: DomainError?)

    /** The *after* reading of a page, or of pages bracketed together. Null when it was not made: owed. */
    private suspend fun readAfter(owe: () -> Unit): AfterReading? {
        if (!reader.online) {
            owe()
            return null
        }
        val after = try {
            reader.epochReader.readScanStatus()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refused: ReaderSendRefused) {
            owe()
            return null
        } catch (thrown: Throwable) {
            return AfterReading(null, thrown.asReaderError())
        }
        reader.adoptScanStatus(after, readBy = this)
        return AfterReading(after, null)
    }

    /** Writes one page into an intact window, deduplicating against the rest of it. */
    private fun writePage(read: PageRead, coverage: CacheCoverage, epoch: CatalogEpoch, mode: PageMode) {
        val state = cache.listState(spec.listKey)
        val rows = read.parsed.members.size
        val pageEnd = read.offset + read.requested
        val elsewhere = cache.membersOutsidePage(spec.listKey, read.parsed.members, read.offset, pageEnd).toMutableSet()
        val members = read.parsed.members.filter { elsewhere.add(it) }
        val first = minOf(state?.firstLoadedOffset ?: read.offset, read.offset)
        val end = when (mode) {
            PageMode.Append -> read.offset + rows
            PageMode.Replace -> maxOf(state?.endLoadedOffset ?: (read.offset + rows), read.offset + rows)
            PageMode.Prepend -> state?.endLoadedOffset ?: (read.offset + rows)
        }
        val total = read.totalCount ?: state?.total
        val complete = first == 0 && (
            (rows == 0 && mode == PageMode.Append) ||
                (total != null && end >= total) ||
                // Re-reading a page of a complete window keeps it complete only if the page kept its size.
                (mode == PageMode.Replace && state?.coverage == CacheCoverage.Complete && members.size == cache.countMembersInPage(spec.listKey, read.offset, pageEnd))
            )
        val mergedCoverage = when {
            coverage != CacheCoverage.Open -> coverage
            state != null && state.coverage != CacheCoverage.Open && state.coverage != CacheCoverage.Complete -> state.coverage
            complete -> CacheCoverage.Complete
            else -> CacheCoverage.Open
        }
        val replacedEnd = when (mode) {
            PageMode.Prepend -> minOf(read.offset + read.requested, state?.firstLoadedOffset ?: Int.MAX_VALUE)
            else -> read.offset + read.requested
        }
        val now = cache.now()
        cache.writeWindowPage(
            stamp = CacheWriteStamp(read.issueSeq, now, epoch.key),
            source = CacheEntitySource.ListPage,
            state = CachedListState(
                spec.listKey, state?.windowEpoch ?: epoch.key, state?.folderIds ?: epoch.folderIds,
                first, end, total, mergedCoverage, minOf(state?.fetchedAtWall ?: now, now), now,
                maxOf(state?.issueSeq ?: 0, read.issueSeq),
            ),
            pageStart = read.offset,
            replacedEnd = replacedEnd,
            members = members,
            entities = read.parsed.entities,
        )
        reader.liveListReads[spec.listKey] = now
        if (mode == PageMode.Prepend) {
            val anchorId = viewportFirstRawId
            if (anchorId != null) {
                val newIdx = published.indexOfFirst { it.rawId == anchorId }
                if (newIdx >= 0) {
                    pendingAnchor = LibraryAnchor(anchorId, newIdx + members.size)
                }
            }
        }
        cache.evictIfNeeded()
    }

    // ---- Paging -------------------------------------------------------------------------------------

    /**
     * "Load more". Offline, it is owed and made by the next reconnect (§16.14). Online, it is made
     * now; one not made is owed exactly as if it had been asked for offline, so the revalidation
     * that "Try again" runs makes it (round-9 review, S9-2).
     */
    override fun loadMore() {
        reader.checkConfined()
        if (closed || !spec.paged || shownMeanwhile != null) return
        // A filter can hide every loaded row, leaving no rendered row to advance the viewport.
        // This explicit action moves its server cursor to the loaded end, admitting ONE more page.
        if (published.isEmpty()) {
            cache.listState(spec.listKey)?.takeIf { it.endLoadedOffset > it.firstLoadedOffset }?.let { state ->
                val lastLoaded = state.endLoadedOffset - 1
                viewport = lastLoaded..lastLoaded
                viewportSerial += 1
            }
        }
        if (!reader.online) {
            owedExtends += PageMode.Append
            return
        }
        launchRead { makeExtend(PageMode.Append, readFirstIfUnread = true, retryDiscarded = false) }
    }

    /** "Load before", as [loadMore]. */
    override fun loadBefore() {
        reader.checkConfined()
        if (closed || !spec.paged || shownMeanwhile != null) return
        if (!reader.online) {
            owedExtends += PageMode.Prepend
            return
        }
        launchRead { makeExtend(PageMode.Prepend, readFirstIfUnread = true, retryDiscarded = false) }
    }

    /**
     * Makes one extend, the person's own or an owed one, settles whether it is still owed, and
     * publishes the result. Made, or proven unneeded, the extend is no longer owed and its own
     * failure is cleared — only its own. Otherwise it is owed, with its failure, if it failed, for
     * the screen to show (round-9 review, S9-1 and S9-2).
     *
     * With [retryDiscarded] — an owed extend, made by a revalidation — a page discarded by a rebase
     * that settled the window is read once more at once, and only once, so a scan ending mid-extend
     * does not leave the extend to a later trigger (S9-1). A person's own "load more" is not retried:
     * the rebased window is what they see, and the extend is owed to the next revalidation (CONF-82).
     */
    private suspend fun makeExtend(mode: PageMode, readFirstIfUnread: Boolean, retryDiscarded: Boolean) {
        var result = extend(mode, confirming = false, readFirstIfUnread = readFirstIfUnread)
        if (retryDiscarded && result == ExtendResult.Discarded && !closed && reader.online) {
            result = extend(mode, confirming = false, readFirstIfUnread = false)
        }
        when (result) {
            ExtendResult.Made, ExtendResult.NotNeeded -> {
                owedExtends -= mode
                extendFailures -= mode
            }
            ExtendResult.Discarded, ExtendResult.NotMade -> owedExtends += mode
        }
        followChoiceAndRead()
        emitSnapshot()
    }

    /**
     * Extends the window by one page at its end ([PageMode.Append]) or its start
     * ([PageMode.Prepend]). The bracketed check runs BEFORE the write that would advance the
     * window; anything but [PageCheck.Guarded] on an intact window leaves the window as it was.
     * A window this session has not read live is read first when [readFirstIfUnread] (tear rule 2),
     * then extended if that read made it live; otherwise the extend is [ExtendResult.NotMade].
     */
    private suspend fun extend(mode: PageMode, confirming: Boolean, readFirstIfUnread: Boolean): ExtendResult {
        val state = cache.listState(spec.listKey) ?: return ExtendResult.NotMade
        val offset = when (mode) {
            PageMode.Append -> {
                if (state.coverage == CacheCoverage.Complete || holdsAllSongs(state)) return ExtendResult.NotNeeded
                // Never more than one page beyond the viewport (§16.12).
                if (!confirming && state.endLoadedOffset > viewport.last + pageSize) return ExtendResult.NotNeeded
                state.endLoadedOffset
            }
            PageMode.Prepend -> {
                if (state.firstLoadedOffset == 0) return ExtendResult.NotNeeded
                if (viewport.first >= state.firstLoadedOffset + pageSize) return ExtendResult.NotNeeded
                maxOf(0, state.firstLoadedOffset - pageSize)
            }
            PageMode.Replace -> return ExtendResult.NotNeeded
        }
        val epoch = listEpoch() ?: run {
            if (!reader.online) owedExtends += mode
            return ExtendResult.NotMade
        }
        // Tear rule 2: a window not yet read live this session is revalidated, not extended — and
        // extended once that read has made it live.
        if (!liveThisSession) {
            if (!readFirstIfUnread) return ExtendResult.NotMade
            revalidateAutomatically(RevalidateCause.Open)
            if (closed || !liveThisSession) return ExtendResult.NotMade
            return extend(mode, confirming, readFirstIfUnread = false)
        }
        val result = live {
            val gen = generation
            // The extend's own failure is its own ([extendFailures]), never the window's.
            val before = mode == PageMode.Prepend
            val size = if (before) state.firstLoadedOffset - offset else pageSize
            val read = readPage(offset, size, owe = { owedExtends += mode }, fail = { extendFailures[mode] = it }, fill = before)
                ?: return@live ExtendResult.NotMade
            if (before && read.parsed.members.size != size) {
                extendFailures[mode] = DomainError.Protocol.MalformedEnvelope
                return@live ExtendResult.NotMade
            }
            if (gen != generation || closed) return@live ExtendResult.NotMade
            val unguardedWindow = state.coverage != CacheCoverage.Open && state.coverage != CacheCoverage.Complete
            when (checkPage(windowStamp(state), read.before, read.after)) {
                PageCheck.Unread -> {
                    read.afterError?.let { extendFailures[mode] = it }
                    ExtendResult.NotMade
                }
                PageCheck.Fired, PageCheck.ScanEnded ->
                    // The page is discarded; a rebase that settled the window makes one more read
                    // of it worth making ([makeExtend]).
                    if (rebase(reader.sessionEpoch ?: epoch, attempt = 1)) ExtendResult.Discarded else ExtendResult.NotMade
                PageCheck.Scanning -> madeBy { writePage(read, CacheCoverage.UnverifiedScanning, epoch, mode) }
                PageCheck.NoEpoch -> madeBy { writePage(read, CacheCoverage.UnverifiedNoEpoch, epoch, mode) }
                PageCheck.Guarded -> if (unguardedWindow) {
                    // The window holds unguarded pages and the server is now idle under one stamp:
                    // that is the reading that ends scanning mode, so the window is rebased.
                    if (rebase(reader.sessionEpoch ?: epoch, attempt = 1)) ExtendResult.Discarded else ExtendResult.NotMade
                } else {
                    madeBy { writePage(read, CacheCoverage.Open, epoch, mode) }
                    val rows = read.parsed.members.size
                    val after = cache.listState(spec.listKey)
                    // A short page is only a CANDIDATE end: with no total it is confirmed by one
                    // more request, and only an empty page (or the total) completes the window.
                    if (mode == PageMode.Append && !confirming && rows in 1 until read.requested &&
                        after?.total == null && after?.coverage != CacheCoverage.Complete
                    ) {
                        // Unconfirmed, the end is still owed: the next extend starts past this page.
                        extend(PageMode.Append, confirming = true, readFirstIfUnread = false)
                    } else {
                        ExtendResult.Made
                    }
                }
            }
        }
        return result
    }

    /**
     * Writes a page an extend read. The write landing is this screen's own success, so an internal
     * failure an earlier step recorded no longer describes it: the reconnect that makes a re-owed
     * extend ends `live`, as every reconnect does (round-6 decision 3, round-8 review).
     */
    private fun madeBy(write: () -> Unit): ExtendResult {
        write()
        readSucceeded()
        return ExtendResult.Made
    }

    private fun windowStamp(state: CachedListState): String? {
        val key = state.windowEpoch ?: return null
        return stampOfEpochKey(key)
    }

    /**
     * Any range is accepted and clamped to the latest publication: a shell's indexes can be past
     * its end once a revalidation has shortened the list, and that is a moment to keep reading, never
     * a failure. A range entirely past the end means the last item; a reversed one, its first index.
     */
    override fun setViewport(firstIndex: Int, lastIndex: Int) {
        reader.checkConfined()
        // The rows still shown are of the order just left; a place among them is none in the new one.
        if (closed || publishedPositions.isEmpty() || shownMeanwhile != null) return
        val from = firstIndex.coerceIn(0, publishedPositions.lastIndex)
        val to = lastIndex.coerceIn(from, publishedPositions.lastIndex)
        viewportFirstRawId = published.getOrNull(from)?.rawId
        val stored = storedPlaces?.value
        if (stored == null) {
            val visiblePositions = publishedPositions.subList(from, to + 1)
            viewport = visiblePositions.min()..visiblePositions.max()
        } else {
            stored[viewportFirstRawId]?.let { viewport = it..it + (to - from) }
        }
        viewportSerial += 1
        // Whoever scrolls on no longer waits for the letter.
        if (owedLetter?.let { it.second != viewportFirstRawId } == true) owedLetter = null
        if ((query is LibraryQuery.AlbumList || query == LibraryQuery.AllAlbums || query is LibraryQuery.PlaylistList) && published.isNotEmpty()) {
            val itemsFrom = firstIndex.coerceIn(0, published.lastIndex)
            val itemsTo = lastIndex.coerceIn(itemsFrom, published.lastIndex)
            reader.lookAhead.viewportChanged(this, published, itemsFrom, itemsTo)
            if (query == WholeAlbumList.QUERY || query == LibraryQuery.AllAlbums) reader.wholeAlbums.pageMoved(this, spec.listKey)
        }
    }

    /**
     * Moves an alphabetical catalog list to [letter] (`"A"`..`"Z"` or `"#"`). When the loaded
     * window already covers [letter] (or the list is unpaged / complete / offline), anchors
     * immediately without network traffic; otherwise locates the letter's server offset with
     * bounded `size=1` probes and rebases the window under the bracketed scan-status rules.
     */
    override fun jumpToLetter(letter: String) {
        reader.checkConfined()
        if (closed || shownMeanwhile != null) return
        val target = normalizeCatalogIndexLetter(letter) ?: return
        val mode = letterJumpMode() ?: return
        owedLetter = null
        val current = published
        val state = cache.listState(spec.listKey)
        val allHere = publishedSongsOrder?.whole == true || (offlineView && (query == LibraryQuery.AllAlbums || query is LibraryQuery.Songs))
        val firstOffset = if (allHere) 0 else state?.firstLoadedOffset ?: 0
        val stripMarks = publishedOrder == LibraryItemsOrder.LocalView || reader.serverSortsAlbums
        val placement = knownPlacement(current, firstOffset, state?.windowEpoch, mode, stripMarks)
        val localIdx = placement?.let { findLocalIndexForLetter(current, target, mode, it, stripMarks) }
        val coversLocally = !spec.paged || !reader.online || state?.coverage == CacheCoverage.Complete || allHere ||
            // Only a server that lists songs by title can be searched for a letter.
            (query is LibraryQuery.Songs && !reader.listsSongsByTitle) ||
            (placement != null && current.isNotEmpty() && windowCoversLetter(current, target, firstOffset, mode, placement, stripMarks) &&
                (reader.serverUnreachable || hasRowsUnder(localIdx, current, state)))
        if (coversLocally) {
            val effectivePlacement = placement ?: CatalogLetterPlacement.LettersFirst
            val chosen = localIdx ?: fallbackIndexForLetter(current, target, effectivePlacement)
            if (chosen != null) {
                pendingAnchor = LibraryAnchor(current[chosen].rawId, chosen, chosen = true)
                emitSnapshot()
            }
            return
        }
        activeJumpJob?.cancel()
        owedLetter = target to viewportFirstRawId
        activeJumpJob = launchRead {
            performServerLetterJump(target, mode)
        }
    }

    override fun jumpToPositions(first: Int, last: Int) {
        reader.checkConfined()
        if (closed || !spec.paged || !reader.online || shownMeanwhile != null || publishedSongsOrder?.whole == true) return
        owedLetter = null
        val total = cache.listState(spec.listKey)?.total?.takeIf { it > 0 } ?: return
        val start = first.coerceIn(0, total - 1)
        // No more than a screen's worth, whatever was asked, and the page after it: a song played
        // from there goes on into the ones that follow.
        val end = minOf(last.coerceIn(start, start + pageSize) + pageSize, total - 1)
        activeJumpJob?.cancel()
        if (isLoaded(start)) {
            // Back among the loaded rows before an older jump landed: the window stays with them.
            viewport = start..last.coerceIn(start, total - 1)
            viewportFirstRawId = null
            viewportSerial += 1
            return
        }
        activeJumpJob = launchRead {
            // The read this one waited for may have brought the rows.
            if (isLoaded(start)) return@launchRead
            live {
                val epoch = listEpoch() ?: return@live
                moveWindow(start..end, epoch)
            }
            emitSnapshot()
        }
    }

    private fun isLoaded(position: Int): Boolean =
        cache.listState(spec.listKey)?.let { position in it.firstLoadedOffset until it.endLoadedOffset } == true

    /**
     * A letter goes to the top of the screen only with a screen of rows under it. Where the loaded rows end
     * sooner, the shell stops short of it, and rows that arrive later no longer bring it up.
     */
    private fun hasRowsUnder(index: Int?, rows: List<LibraryItem>, state: CachedListState?): Boolean =
        index == null || index + ROWS_UNDER_A_LETTER <= rows.size || state?.total?.let { state.endLoadedOffset >= it } == true

    /** [found] is where the letter can begin: its rows are counted from the latest of those places. */
    private fun withRowsUnder(found: IntRange, total: Int?): IntRange {
        val last = found.last + ROWS_UNDER_A_LETTER - 1
        return found.first..(if (total != null) minOf(last, total - 1).coerceAtLeast(found.first) else last)
    }

    /** Reads the window anew around [positions], wherever it stood. Returns whether there is still a screen to go on for. */
    private suspend fun moveWindow(positions: IntRange, epoch: CatalogEpoch): Boolean {
        if (closed || !reader.online) return false
        viewport = positions
        viewportFirstRawId = null
        viewportSerial += 1
        rebase(epoch, attempt = 0, anchorBefore = null)
        return !closed && reader.online
    }

    private fun knownPlacement(
        items: List<LibraryItem>,
        firstOffset: Int,
        windowEpoch: String?,
        mode: LetterJumpMode,
        stripMarks: Boolean,
    ): CatalogLetterPlacement? {
        if (mode.descending) return CatalogLetterPlacement.LettersFirst
        if (firstOffset == 0 && items.isNotEmpty()) {
            val detected = detectPlacement(itemSortText(items.first(), mode), stripArticles = mode.stripsArticles, stripMarks = stripMarks)
            cachedLeadingPlacement = Triple(windowEpoch, stripMarks, detected)
            return detected
        }
        val cached = cachedLeadingPlacement
        if (cached != null && windowEpoch != null && cached.first == windowEpoch && cached.second == stripMarks) return cached.third
        return null
    }

    private fun letterJumpMode(): LetterJumpMode? = when (val current = query) {
        is LibraryQuery.Artists -> when (localOrder?.shown) {
            "title" -> LetterJumpMode.ArtistName
            "titleDescending" -> LetterJumpMode.ArtistNameDescending
            else -> null
        }
        LibraryQuery.AllAlbums -> when (lastList?.listOrder) {
            "title" -> LetterJumpMode.AlbumSortTitle
            "artist" -> LetterJumpMode.AlbumArtist
            "titleDescending" -> LetterJumpMode.AlbumTitleDescending
            "artistDescending" -> LetterJumpMode.AlbumArtistDescending
            else -> null
        }
        is LibraryQuery.AlbumList -> when (current.type) {
            AlbumListType.AlphabeticalByName -> LetterJumpMode.AlbumSortTitle
            AlbumListType.AlphabeticalByArtist -> LetterJumpMode.AlbumArtist
            else -> null
        }
        is LibraryQuery.Songs ->
            if (publishedSongsOrder?.shown?.lowercase() == "title") LetterJumpMode.TrackTitle else null
        else -> null
    }

    private suspend fun performServerLetterJump(target: String, mode: LetterJumpMode) {
        if (closed || !reader.online || !spec.paged) return
        val sizeParameter = spec.sizeParameter ?: return
        val stripMarks = reader.serverSortsAlbums
        live {
            val epoch = listEpoch() ?: return@live
            val placement = resolveServerPlacement(epoch, sizeParameter, mode, stripMarks) ?: return@live
            val targetRank = mode.rank(catalogTargetRank(target, placement))
            val jumpToStart = if (mode.descending) target == "#" else targetRank == 0 ||
                (placement == CatalogLetterPlacement.LettersFirst && target == "A")
            val found = if (jumpToStart) {
                0..0
            } else {
                locateOffsetForLetter(targetRank, epoch, sizeParameter, mode, placement, stripMarks) ?: return@live
            }
            val totalKnown = cache.listState(spec.listKey)?.total?.takeIf { it > 0 }
            val places = if (totalKnown != null) found.first.coerceIn(0, totalKnown - 1)..found.last else found
            if (!moveWindow(withRowsUnder(places, totalKnown), epoch)) return@live
            // If the binary search stopped slightly before the target letter's first item and that
            // item landed on the next page, step forward one page so the target letter is in view.
            val rowsAfter = windowItems().first
            val stateAfter = cache.listState(spec.listKey)
            // The read failed: the rows are still those of the old place, and none of them is the letter's.
            if (stateAfter == null || places.first !in stateAfter.firstLoadedOffset..stateAfter.endLoadedOffset) return@live
            val lastRank = rowsAfter.lastOrNull()?.let { itemLetterRank(it, mode, placement, stripMarks) }
            if (lastRank != null && lastRank < targetRank &&
                stateAfter != null && stateAfter.coverage != CacheCoverage.Complete &&
                (stateAfter.total == null || stateAfter.endLoadedOffset < stateAfter.total)
            ) {
                moveWindow(withRowsUnder(stateAfter.endLoadedOffset..stateAfter.endLoadedOffset, stateAfter.total), reader.sessionEpoch ?: epoch)
            }
            val finalRows = windowItems().first
            val anchorIdx = findLocalIndexForLetter(finalRows, target, mode, placement, stripMarks)
                ?: fallbackIndexForLetter(finalRows, target, placement)
            if (anchorIdx != null) {
                viewportFirstRawId = finalRows[anchorIdx].rawId
                pendingAnchor = LibraryAnchor(finalRows[anchorIdx].rawId, anchorIdx, chosen = true)
                owedLetter = null
            }
        }
        emitSnapshot()
    }

    /** Probe a single row at [offset] and return its raw sort text, or null on error / empty page. */
    private suspend fun probeTextAt(offset: Int, sizeParameter: String, mode: LetterJumpMode): Pair<Boolean, String?>? {
        if (closed || !reader.online) return null
        val params = spec.parameters + (sizeParameter to "1") + (spec.offsetParameter to offset.toString())
        val sent = try {
            reader.sendChecked(spec.endpoint, params)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return null
        }
        val parsed = try {
            spec.parse(sent.response.body)
        } catch (_: LibraryRequestFailure) {
            return null
        }
        val text = parsed.entities.tracks.firstOrNull()?.title
            ?: parsed.entities.albums.firstOrNull()?.let {
                if (mode == LetterJumpMode.AlbumArtist || mode == LetterJumpMode.AlbumArtistDescending) it.credits.firstOrNull()?.name.orEmpty() else it.title
            }
        return (text != null) to text
    }

    /** Determines whether this server sorts letters before `#` (new Dulcet Server) or `#` before letters (Navidrome / older servers). */
    private suspend fun resolveServerPlacement(
        epoch: CatalogEpoch,
        sizeParameter: String,
        mode: LetterJumpMode,
        stripMarks: Boolean,
    ): CatalogLetterPlacement? {
        if (mode.descending) return CatalogLetterPlacement.LettersFirst
        val state = cache.listState(spec.listKey)
        if (state != null && state.firstLoadedOffset == 0) {
            val rows = itemsOf(cache.listRows(spec.listKey, 0, pageSize.toLong()), dedupe = true).first
            if (rows.isNotEmpty()) {
                val detected = detectPlacement(itemSortText(rows.first(), mode), stripArticles = mode.stripsArticles, stripMarks = stripMarks)
                cachedLeadingPlacement = Triple(epoch.key, stripMarks, detected)
                return detected
            }
        }
        val cached = cachedLeadingPlacement
        if (cached != null && epoch.key != null && cached.first == epoch.key && cached.second == stripMarks) return cached.third
        val probe = probeTextAt(0, sizeParameter, mode) ?: return null
        val detected = if (probe.first && probe.second != null) {
            detectPlacement(probe.second!!, stripArticles = mode.stripsArticles, stripMarks = stripMarks)
        } else {
            CatalogLetterPlacement.LettersFirst
        }
        cachedLeadingPlacement = Triple(epoch.key, stripMarks, detected)
        return detected
    }

    /**
     * Where the first row at or past [targetRank] can be, to within half a page, from single-row probes
     * (size=1). Three are asked at once, and what earlier jumps found narrows the search: on
     * 44,000 songs a first letter takes about six round trips, a later one fewer.
     */
    private suspend fun locateOffsetForLetter(
        targetRank: Int,
        epoch: CatalogEpoch,
        sizeParameter: String,
        mode: LetterJumpMode,
        placement: CatalogLetterPlacement,
        stripMarks: Boolean,
    ): IntRange? {
        suspend fun probeRank(offset: Int): Int? {
            val probe = probeTextAt(offset, sizeParameter, mode) ?: return null
            val text = probe.second ?: return Int.MAX_VALUE // empty page means past end of list
            return mode.rank(textLetterRank(text, stripArticles = mode.stripsArticles, placement = placement, stripMarks = stripMarks)).also { probedRanks[offset] = it }
        }

        val state = cache.listState(spec.listKey)
        val list = Triple(epoch.key, mode, stripMarks)
        if (epoch.key == null || probedRanksOf != list) probedRanks.clear()
        probedRanksOf = list
        var lo = 0
        var hi = state?.total?.takeIf { it > 0 } ?: run {
            // No X-Total-Count yet: bracket the upper bound exponentially (bounded to 12 probes).
            var bound = maxOf(pageSize, state?.endLoadedOffset ?: pageSize)
            var probes = 0
            while (probes < 12) {
                val rank = probeRank(bound) ?: return null
                if (rank >= targetRank) break
                lo = bound + 1
                bound = minOf(bound * 2, 500_000)
                probes += 1
            }
            bound
        }
        probedRanks.forEach { (offset, rank) ->
            if (rank < targetRank) lo = maxOf(lo, offset + 1) else hi = minOf(hi, offset)
        }
        val tolerance = maxOf(1, pageSize / 2)
        var steps = 0
        while (hi - lo > tolerance && steps < 8) {
            val places = (1..3).map { lo + ((hi - lo).toLong() * it / 4).toInt() }.distinct()
            val ranks = coroutineScope { places.map { async { probeRank(it) } }.awaitAll() }
            places.zip(ranks).forEach { (offset, rank) ->
                if (rank == null) return null
                if (rank < targetRank) lo = maxOf(lo, offset + 1) else hi = minOf(hi, offset)
            }
            steps += 1
        }
        return minOf(lo, hi)..hi
    }

    // ---- Presentation -------------------------------------------------------------------------------

    private fun markLive(spec: ListRequestSpec = this.spec) {
        failure = null
        if (spec === this.spec) readAnew = false
        reader.liveListReads[spec.listKey] = cache.now()
        readSucceeded(spec.listKey)
    }

    fun listAnswered(listKey: String, busy: DomainError.Server.Busy) {
        if (closed || spec.listKey != listKey || failure !== busy) return
        failure = null
        readOwed = false
        readAnew = false
        retry.update(null)
        emitSnapshot()
    }

    /** The order the last publication said its songs are in: a letter means a place in those rows. */
    private var publishedSongsOrder: LibrarySongsOrder? = null

    override fun snapshot(): LibraryPublication {
        shownMeanwhile?.let {
            // A list left deeper down has no first rows to show either, until it is read again.
            val state = cache.listState(spec.listKey)
            val lacksTop = state == null || (readAnew && state.firstLoadedOffset > 0)
            if (!offlineView && failure == null && lacksTop) return it
        }
        if (!offlineView && failure == null && query is LibraryQuery.Songs && spec.listSort == null) {
            val last = lastList
            val epoch = reader.sessionEpoch
            if (last != null && last.items.isNotEmpty() && epoch != null && needsSongAlbums(epoch)) {
                return last.copy(anchor = null)
            }
        }
        shownMeanwhile = null
        localOrder = null
        return listSnapshot().withOrder().also {
            publishedSongsOrder = it.songsOrder
            if (query is LibraryQuery.Songs || query == LibraryQuery.AllAlbums) lastList = it
        }
    }

    private val offlineView: Boolean get() = !reader.online || reader.serverUnreachable

    private fun LibraryPublication.withOrder(): LibraryPublication {
        val choice = localOrder ?: when (query) {
            LibraryQuery.AllAlbums -> {
                val choices = if (reader.serverSortsAlbums) ListSort.albums else ListSort.standardAlbums
                choices.choice(spec.listSort?.wireName ?: "title")
            }
            is LibraryQuery.Songs -> {
                val options = when {
                    songsOrder?.shown == LibrarySongsOrder.SERVER -> emptyList()
                    songsOrder?.choosable == false -> listOf(ListSort.Title)
                    songsOrder?.byServer == true -> ListSort.songs.filter { it.songVersion <= reader.songSortVersion }
                    else -> ListSort.songs
                }
                ListOrder(songsOrder?.shown?.takeUnless { it == LibrarySongsOrder.SERVER }, options.map { it.wireName })
            }
            is LibraryQuery.Artists, is LibraryQuery.PlaylistList -> ListSort.titles.choice("title")
            else -> return this
        }
        return copy(listOrder = choice.shown, orders = choice.orders)
    }

    /** Only the published rows need to live together. Read their database records in bounded batches. */
    private fun windowItems(): Pair<List<LibraryItem>, List<Int>> {
        val state = cache.listState(spec.listKey) ?: return emptyList<LibraryItem>() to emptyList()
        val batch = 1024
        if (state.endLoadedOffset - state.firstLoadedOffset <= batch) return itemsOf(cache.listRows(spec.listKey), dedupe = true)
        val items = mutableListOf<LibraryItem>()
        val positions = mutableListOf<Int>()
        val seen = mutableSetOf<CacheListMember>()
        for (start in state.firstLoadedOffset until state.endLoadedOffset step batch) {
            val rows = cache.listRows(spec.listKey, start.toLong(), start.toLong() + batch)
            val (part, places) = itemsOf(rows, dedupe = false)
            part.forEachIndexed { at, row ->
                if (seen.add(CacheListMember(rows[at].kind, row.rawId))) {
                    items += published.getOrNull(items.size)?.takeIf { it == row } ?: row
                    positions += places[at]
                }
            }
        }
        return items to positions
    }

    private fun listSnapshot(): LibraryPublication {
        storedPlaces = null
        if (offlineView && (query == LibraryQuery.AllAlbums || query is LibraryQuery.Songs)) {
            return localViewOrEmpty().also {
                val key = spec.listKey
                if (cache.listState(key) != null) {
                    storedPlaces = lazy { cache.listMembers(key).associate { row -> row.member.rawId to row.position } }
                }
            }
        }
        val restored = query == WholeAlbumList.QUERY && (!reader.online || reader.serverUnreachable) && reader.wholeAlbums.restorePage()
        // A page read before that no longer fits what the list holds now.
        if (restored) generation += 1
        val state = cache.listState(spec.listKey)
        filteredSongs(state)?.let { songs ->
            val (requested, filter) = songsChoice ?: ("title" to "all")
            val choice = localOrders("songs", songs).choice(requested)
            localOrder = choice
            val sort = choice.shown ?: "title"
            touchShown(spec.listKey)
            return allSongsPublication(
                state, reader.arrangeCategory(songs, "songs", sort, filter),
                LibrarySongsOrder(sort, choosable = true, whole = true), sorted = true,
            )
        }
        if (state == null || (state.endLoadedOffset == state.firstLoadedOffset && !liveThisSession && state.coverage != CacheCoverage.Complete)) {
            return catalogPreview() ?: localViewOrEmpty()
        }
        touchShown(spec.listKey)
        val (read, readPositions) = if (query == LibraryQuery.Starred) {
            favouriteItems().let { it to it.indices.toList() }
        } else windowItems()
        val songsOrder = songsOrder(state)?.let {
            if (!it.whole || it.byServer) it else {
                val options = localOrders("songs", read).toMutableList()
                if (reader.songSortVersion >= 2 && ListSort.RecentlyAdded !in options) options += ListSort.added
                val choice = options.choice(it.shown)
                localOrder = choice
                it.copy(shown = choice.shown ?: "title")
            }
        }
        if (query is LibraryQuery.Songs && read.isEmpty() && cache.localTracks().isNotEmpty()) return localViewOrEmpty(forceSeen = true)
        // Pending playlist creates, deletes and renames are overlaid like a pending star (§18.6).
        val items = when (query) {
            // Sorted here from the start: `getPlaylists` promises no order, and the list is all here.
            is LibraryQuery.PlaylistList -> playlistsShown(read)
            is LibraryQuery.Artists -> arrangeLocal(read, "artists")
            is LibraryQuery.AlbumList, LibraryQuery.AllAlbums -> arrangeAlbums(read)
            is LibraryQuery.Songs -> arrangeSongs(read, keepsOrder = songsOrder?.whole != true || spec.listSort != null)
            else -> read
        }
        if (songsOrder?.whole == true) return allSongsPublication(state, items, songsOrder, sorted = items !== read)
        val positions = if (items === read) readPositions else {
            val positionsById = read.indices.associate { read[it].rawId to readPositions[it] }
            items.mapIndexed { index, item -> positionsById[item.rawId] ?: index }
        }
        publishedPositions = positions
        val current = reader.sessionEpoch
        val liveUnderCurrent = liveThisSession && current != null && state.windowEpoch == current.key
        // The server went away under a letter jump: the rows on this device answer it.
        val order = if (items !== read) LibraryItemsOrder.LocalView else LibraryItemsOrder.Server
        val letter = owedLetter?.first?.takeIf { items.isNotEmpty() && (!reader.online || reader.serverUnreachable) }
        val mode = letter?.let { letterJumpMode() }
        if (letter != null && mode != null) {
            owedLetter = null
            val stripMarks = order == LibraryItemsOrder.LocalView || reader.serverSortsAlbums
            val placement = knownPlacement(items, state.firstLoadedOffset, state.windowEpoch, mode, stripMarks) ?: CatalogLetterPlacement.LettersFirst
            val place = findLocalIndexForLetter(items, letter, mode, placement, stripMarks) ?: fallbackIndexForLetter(items, letter, placement)
            if (place != null) pendingAnchor = LibraryAnchor(items[place].rawId, place, chosen = true)
        }
        if (restored && pendingAnchor == null && published.isNotEmpty()) {
            val place = items.indexOfFirst { it.rawId == viewportFirstRawId }
            if (place >= 0) pendingAnchor = LibraryAnchor(items[place].rawId, place)
        }
        val anchor = pendingAnchor.also { pendingAnchor = null }
        return LibraryPublication(
            query = query,
            sequence = 0,
            freshness = cachedFreshness(state.fetchedAtWall, liveUnderCurrent),
            coverage = state.coverage.toPublic(),
            total = if (query == LibraryQuery.Starred) items.size else state.total,
            header = null,
            items = items,
            itemsState = LibraryItemsState.Present,
            order = order,
            anchor = anchor,
            leadingOffset = positions.minOrNull() ?: state.firstLoadedOffset,
            songsOrder = songsOrder,
        )
    }

    /** Every song in the order chosen. A row's place is its place here: no row waits before or after. */
    private fun allSongsPublication(state: CachedListState?, items: List<LibraryItem>, order: LibrarySongsOrder, sorted: Boolean): LibraryPublication {
        publishedPositions = items.indices.toList()
        if (holdsPlaceInNewList) {
            holdsPlaceInNewList = false
            val before = published.indexOfFirst { it.rawId == viewportFirstRawId }
            val now = items.indexOfFirst { it.rawId == viewportFirstRawId }
            if (pendingAnchor == null && now >= 0 && now != before) pendingAnchor = LibraryAnchor(items[now].rawId, now)
        }
        val current = reader.sessionEpoch
        val anchor = pendingAnchor.also { pendingAnchor = null }
        return LibraryPublication(
            query = query,
            sequence = 0,
            freshness = cachedFreshness(state?.fetchedAtWall, liveThisSession && current != null && state?.windowEpoch == current.key),
            coverage = when {
                holdsAllSongs(state) -> state!!.coverage.toPublic()
                showsFavourites && cache.listState(favourites.listKey) == null -> LibraryCoverage.Open
                else -> LibraryCoverage.Complete
            },
            total = state?.takeIf(::holdsAllSongs)?.total ?: items.size,
            header = null,
            items = items,
            itemsState = LibraryItemsState.Present,
            order = if (sorted) LibraryItemsOrder.LocalView else LibraryItemsOrder.Server,
            anchor = anchor,
            songsOrder = order,
        )
    }

    /**
     * In the split Library/Browse shell, Listen Now and Browse can have seen albums before the
     * title-sorted catalog opens. Paint a small device view while the first real page is read and scan-checked.
     * Its order and indices can differ from the catalog, so it owns neither paging nor an anchor.
     */
    private fun catalogPreview(): LibraryPublication? {
        if ((query != WholeAlbumList.QUERY && (query != LibraryQuery.AllAlbums || spec.listSort != ListSort.Title)) ||
            !spec.paged || emptyFreshness() != LibraryFreshness.Loading || !reader.hasPersonalLibrary()) return null
        val albums = cache.previewAlbums(reader.config.homeRowSize)
        if (albums.isEmpty()) return null
        val pending = reader.overlay.pending(cache.serverId, albums.mapTo(mutableSetOf()) {
            CacheListMember(CacheItemKind.Album, it.record.rawId)
        })
        val items = arrangeAlbums(albums.map {
            it.toItem(pending[CacheListMember(CacheItemKind.Album, it.record.rawId)])
        })
        if (items.isEmpty()) return null
        publishedPositions = emptyList()
        return LibraryPublication(
            query, 0, LibraryFreshness.Loading, null, null, null,
            items, LibraryItemsState.Loading, LibraryItemsOrder.LocalView,
        )
    }

    /**
     * A list never read: offline, the local view of the cached entities that belong in it, sorted
     * locally and labelled as such (§16.14); otherwise nothing, loading or unavailable.
     */
    private fun localViewOrEmpty(forceSeen: Boolean = false): LibraryPublication {
        val rawLocal: List<LibraryItem> = if (
            forceSeen || query == LibraryQuery.Starred ||
            !reader.online ||
            reader.serverUnreachable ||
            failure is DomainError.Transport ||
            ((query is LibraryQuery.Songs || query is LibraryQuery.SongsFound || query is LibraryQuery.AlbumsFound) && failure != null)
        ) {
            when (val current = query) {
                is LibraryQuery.AlbumList -> current.among(cache.localAlbums()).let { albums ->
                    val members = albums.map { CacheListMember(CacheItemKind.Album, it.record.rawId) }
                    val pending = reader.overlay.pending(cache.serverId, members.toSet())
                    val items = albums.zip(members) { album, member -> album.toItem(pending[member]) }
                    if (current.type == AlbumListType.AlphabeticalByArtist) {
                        items.sortedWith(
                            compareBy<LibraryItem.Album> { catalogSortKey(it.artistName.orEmpty(), stripArticles = false) }
                                .thenBy { it.year ?: Int.MIN_VALUE }
                                .thenBy { catalogSortKey(it.title, stripArticles = true) }
                                .thenBy { it.rawId },
                        )
                    } else {
                        items
                    }
                }
                LibraryQuery.AllAlbums, is LibraryQuery.AlbumsFound -> cache.localAlbums().let { albums ->
                    val members = albums.map { CacheListMember(CacheItemKind.Album, it.record.rawId) }
                    val pending = reader.overlay.pending(cache.serverId, members.toSet())
                    albums.zip(members) { album, member -> album.toItem(pending[member]) }.filter { current !is LibraryQuery.AlbumsFound || it.hasEveryWordOf(current.text) }
                }
                is LibraryQuery.Artists -> cache.localArtists().let { artists ->
                    val members = artists.map { CacheListMember(CacheItemKind.Artist, it.record.rawId) }
                    val pending = reader.overlay.pending(cache.serverId, members.toSet())
                    artists.zip(members) { artist, member -> artist.toItem(pending[member]) }
                }
                is LibraryQuery.Songs, is LibraryQuery.SongsFound -> {
                    val rows = cache.localTracks().mapIndexed { index, t -> CachedListRow(index, CacheItemKind.Track, track = t) }
                    val songs = itemsOf(rows, true).first
                    if (current is LibraryQuery.SongsFound) songs.filter { it.hasEveryWordOf(current.text) } else songs
                }
                is LibraryQuery.SongsByGenre -> itemsOf(
                    cache.tracksByGenre(current.genre).mapIndexed { index, t -> CachedListRow(index, CacheItemKind.Track, track = t) }, true,
                ).first
                LibraryQuery.Starred -> favouriteItems()
                is LibraryQuery.PlaylistList -> playlistsShown(itemsOf(cache.localPlaylists().mapIndexed { index, playlist ->
                    CachedListRow(index, CacheItemKind.Playlist, playlist = playlist)
                }, true).first)
                else -> emptyList()
            }
        } else {
            emptyList()
        }
        val local = when (query) {
            is LibraryQuery.Songs -> songsChoice?.let { (sort, filter) -> reader.arrangeCategory(rawLocal, "songs", ListSort.songs.choice(sort).shown, filter) } ?: rawLocal
            is LibraryQuery.AlbumList -> arrangeAlbums(rawLocal)
            LibraryQuery.AllAlbums -> reader.arrangeCategory(rawLocal, "albums", ListSort.albums.choice(albumsChoice.first).shown, albumsChoice.second)
            is LibraryQuery.Artists -> arrangeLocal(rawLocal, "artists")
            else -> rawLocal
        }
        publishedPositions = local.indices.toList()
        val freshness = if (local.isNotEmpty()) {
            LibraryFreshness.Cached(null, (failure ?: reader.serverAway)?.let(LibraryCachedReason::Failed) ?: if (reader.online) LibraryCachedReason.Stale else offlineReason())
        } else {
            emptyFreshness()
        }
        val anchor = pendingAnchor.also { pendingAnchor = null }
        return LibraryPublication(
            query = query,
            sequence = 0,
            freshness = freshness,
            coverage = if (local.isNotEmpty()) LibraryCoverage.Open else null,
            total = null,
            header = null,
            items = local,
            itemsState = when {
                local.isNotEmpty() -> LibraryItemsState.Present
                freshness == LibraryFreshness.Loading -> LibraryItemsState.Loading
                else -> LibraryItemsState.Unavailable
            },
            order = if (local.isNotEmpty()) LibraryItemsOrder.LocalView else LibraryItemsOrder.Server,
            anchor = anchor,
            songsOrder = songsOrder(state = null)?.let { it.copy(shown = localOrder?.shown ?: it.shown) }
                ?.takeIf { local.isNotEmpty() },
        )
    }

    // ---- Viewport geometry --------------------------------------------------------------------------

    /** Offsets of the pages intersecting the viewport, aligned to the page size. */
    private fun viewportPageOffsets(): List<Int> {
        val first = (viewport.first / pageSize) * pageSize
        val last = (viewport.last / pageSize) * pageSize
        return (first..last step pageSize).toList().ifEmpty { listOf(0) }
    }

    /** The server orders albums; only the filter applies. */
    private fun arrangeAlbums(albums: List<LibraryItem>): List<LibraryItem> =
        reader.arrangeCategory(albums, "albums", null, albumsChoice.second)

    // ---- Going on with a queue ------------------------------------------------------------------------

    /**
     * The next songs or albums of this list for a queue that was started from it: those after the row the
     * queue ends with, until [count] of them can play now. [after] names the rows it holds, the last one
     * first; where none of them is found, [offset] is the place after them, as last known.
     *
     * Nothing of the list's own window is written: a screen that shows another stretch of it keeps that
     * stretch. Called on a handle that was never started.
     *
     * Null when that can't be said now: offline with nothing further here, or a read that failed.
     */
    suspend fun readOn(after: List<String>, offset: Int, count: Int, choice: Pair<String, String>?): LibraryListRun? {
        queuedChoice = choice
        if (reader.online && !reader.sortsLearned) learnServerSorts()
        spec = chosenSpec()
        val epoch = reader.sessionEpoch
        val shown = listSnapshot()
        val state = cache.listState(spec.listKey)
        val isAllHere = shown.songsOrder?.whole == true ||
            (state != null && state.coverage == CacheCoverage.Complete && state.firstLoadedOffset == 0)
        if (isAllHere || !reader.online || !spec.paged) {
            val from = placeAfter(after, shown.items) ?: if (after.isEmpty() && shown.leadingOffset == 0) 0 else return null
            if (from == shown.items.size && !isAllHere) return null
            return run(shown.items.drop(from), count, shown.leadingOffset + from, endsHere = isAllHere)
        }
        // A server that lists no songs by title is asked for them all by the page, not from here.
        if (epoch == null || (wantsAllSongs(epoch) && !reader.listsSongsByTitle)) return null
        val sizeParameter = spec.sizeParameter ?: return null
        // The list may have moved a little since: begin before the place, so the row itself is in the answer.
        val start = if (after.isEmpty()) 0 else (offset - QUEUE_OVERLAP).coerceAtLeast(0)
        val rows = mutableListOf<CacheListMember>()
        var found: LibraryListRun? = null
        // Under a filter few rows count. What is not found by then is looked for from there the next time.
        repeat(QUEUE_READS) {
            val size = (offset - start + count + QUEUE_OVERLAP - rows.size).coerceIn(count.coerceAtMost(MAX_READ), MAX_READ)
            val page = try {
                val parameters = spec.parameters + (sizeParameter to size.toString()) + (spec.offsetParameter to (start + rows.size).toString())
                val sent = reader.sendChecked(spec.endpoint, parameters)
                val parsed = spec.parse(sent.response.body)
                cache.writeEntities(CacheWriteStamp(sent.issueSeq, cache.now(), epoch.key), CacheEntitySource.ListPage, parsed.entities)
                parsed.members to sent.response.totalCount
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                return null
            }
            rows += page.first
            val ends = page.first.isEmpty() || page.second?.let { start + rows.size >= it } == true
            val items = itemsOf(rows.mapIndexedNotNull { index, row -> cachedRow(index, row) }, dedupe = true).first
            val from = placeAfter(after, items) ?: (offset - start).coerceAtMost(items.size)
            val run = run(items.drop(from), count, start + from, endsHere = ends)
            if (ends || run.items.size == count) return run
            found = run
        }
        return found
    }

    private fun cachedRow(index: Int, row: CacheListMember): CachedListRow? = when (row.kind) {
        CacheItemKind.Track -> cache.track(row.rawId)?.let { CachedListRow(index, row.kind, track = it) }
        CacheItemKind.Album -> cache.album(row.rawId)?.let { CachedListRow(index, row.kind, album = it) }
        else -> null
    }

    private fun placeAfter(after: List<String>, items: List<LibraryItem>): Int? {
        val places = items.withIndex().associate { it.value.rawId to it.index }
        return after.firstNotNullOfOrNull(places::get)?.plus(1)
    }

    private fun run(rows: List<LibraryItem>, count: Int, place: Int, endsHere: Boolean): LibraryListRun {
        val wanted = when {
            queuedChoice == null -> null
            query is LibraryQuery.Songs -> arrangeSongs(rows, keepsOrder = true)
            query is LibraryQuery.AlbumList || query == LibraryQuery.AllAlbums -> arrangeAlbums(rows)
            else -> null
        }?.mapTo(mutableSetOf()) { it.rawId }
        val plays = mutableListOf<LibraryItem>()
        var passed = 0
        for (row in rows) {
            if (plays.size == count) break
            passed += 1
            val playsNow = row !is LibraryItem.Track || row.playability != LibraryPlayability.UnavailableOffline
            if (playsNow && wanted?.contains(row.rawId) != false) plays += row
        }
        return LibraryListRun(plays, rows.take(passed).map { it.rawId }, place + passed, endsHere && passed == rows.size)
    }

    private data class AnchorSource(val firstVisibleIndex: Int, val firstVisiblePosition: Int, val order: List<String>)

    private fun firstVisibleAnchorSource(): AnchorSource? {
        if (publishedPositions.isEmpty()) return null
        val index = published.indexOfFirst { it.rawId == viewportFirstRawId }.takeIf { it >= 0 }
            ?: publishedPositions.indexOfFirst { it >= viewport.first }.takeIf { it >= 0 } ?: 0
        return AnchorSource(index, publishedPositions.getOrElse(index) { 0 }, published.map { it.rawId })
    }

    /**
     * Keeps the first visible item first across a rebase (§16.12): by id; else the nearest item
     * that preceded it in the old order and survives; else the numeric offset, clamped.
     */
    private fun anchorAfterRebase(before: AnchorSource?): LibraryAnchor? {
        before ?: return null
        val members = cache.listMembers(spec.listKey)
        val newIds = members.map { it.member.rawId }
        val byId = newIds.indexOf(before.order[before.firstVisibleIndex])
        if (byId >= 0) return LibraryAnchor(newIds[byId], byId)
        for (index in before.firstVisibleIndex - 1 downTo 0) {
            val found = newIds.indexOf(before.order[index])
            if (found >= 0) return LibraryAnchor(newIds[found], found)
        }
        val start = members.firstOrNull()?.position ?: 0
        val clamped = (before.firstVisiblePosition - start).coerceIn(0, (newIds.size - 1).coerceAtLeast(0))
        return LibraryAnchor(null, clamped)
    }
}

/** The stamp inside a stored epoch key (see [catalogEpochKey]). */
private fun stampOfEpochKey(key: String): String? = try {
    val array = LIBRARY_JSON.parseToJsonElement(key) as? kotlinx.serialization.json.JsonArray
    (array?.firstOrNull() as? kotlinx.serialization.json.JsonPrimitive)?.content
} catch (_: IllegalArgumentException) {
    null
}

/**
 * The albums known here that a list asks for, in the order its name promises. [known] is by title.
 * When an album was added is not known here, so of the newest there are none to show.
 */
private fun LibraryQuery.AlbumList.among(known: List<CachedAlbum>): List<CachedAlbum> {
    fun state(album: CachedAlbum) = album.record.userState
    return when (type) {
        AlbumListType.AlphabeticalByName, AlbumListType.AlphabeticalByArtist, AlbumListType.Random -> known
        AlbumListType.ByGenre -> known.filter { it.record.genre.equals(genre, ignoreCase = true) }
        // The server takes the years in either order.
        AlbumListType.ByYear -> known.filter { album ->
            album.record.year?.let { it in minOf(fromYear!!, toYear!!)..maxOf(fromYear, toYear) } == true
        }
        AlbumListType.Recent -> known.filter { state(it).played != null }.sortedByDescending { state(it).played }
        AlbumListType.Frequent -> known.filter { (state(it).playCount ?: 0) > 0 }.sortedByDescending { state(it).playCount }
        AlbumListType.Highest -> known.filter { (state(it).userRating ?: 0) > 0 }.sortedByDescending { state(it).userRating }
        AlbumListType.Starred -> known.filter { state(it).starred == true }
        AlbumListType.Newest -> emptyList()
    }
}

private val FAVOURITE_FILTERS = setOf("favorites", "favourites", "starred")

private enum class LetterJumpMode(val stripsArticles: Boolean, val descending: Boolean = false) {
    ArtistNameDescending(true, true),
    AlbumTitleDescending(true, true),
    AlbumArtistDescending(false, true),
    ArtistName(true),
    AlbumSortTitle(true),
    AlbumArtist(false),
    TrackTitle(false),
}

private enum class CatalogLetterPlacement {
    /** Letters A..Z (1..26), other scripts' letters (27), then numbers and signs (28). */
    LettersFirst,
    /** Leading numbers and signs (0), letters A..Z (1..26), other scripts' letters (27), trailing signs (28). */
    NonLettersFirst,
}

private const val RANK_OTHER_LETTER = 27
private const val RANK_TRAILING_NON_LETTER = 28

internal fun normalizeCatalogIndexLetter(raw: String): String? {
    val trimmed = raw.trim().uppercase()
    if (trimmed == "#") return "#"
    val first = trimmed.firstOrNull() ?: return null
    return if (first in 'A'..'Z') first.toString() else null
}

private fun effectiveCatalogText(text: String, stripArticles: Boolean, stripMarks: Boolean): String {
    val base = if (stripArticles) stripCatalogArticle(text) else text.trim()
    return if (stripMarks) stripLeadingCatalogMarks(base) else base
}

internal fun catalogIndexLetter(text: String, stripArticles: Boolean, stripMarks: Boolean = false): String {
    val effective = effectiveCatalogText(text, stripArticles, stripMarks)
    if (!startsWithCatalogLetter(effective)) return "#"
    val first = normalizeSearchText(effective).firstOrNull() ?: return "#"
    return if (first in 'a'..'z') first.uppercase() else "#"
}

private fun detectPlacement(firstItemText: String, stripArticles: Boolean, stripMarks: Boolean): CatalogLetterPlacement {
    val effective = effectiveCatalogText(firstItemText, stripArticles, stripMarks)
    return if (startsWithCatalogLetter(effective)) CatalogLetterPlacement.LettersFirst else CatalogLetterPlacement.NonLettersFirst
}

private fun catalogTargetRank(letter: String, placement: CatalogLetterPlacement): Int = when {
    letter == "#" -> if (placement == CatalogLetterPlacement.LettersFirst) RANK_TRAILING_NON_LETTER else 0
    letter.length == 1 && letter[0] in 'A'..'Z' -> (letter[0] - 'A') + 1
    else -> if (placement == CatalogLetterPlacement.LettersFirst) RANK_TRAILING_NON_LETTER else 0
}

private fun textLetterRank(text: String, stripArticles: Boolean, placement: CatalogLetterPlacement, stripMarks: Boolean): Int {
    val effective = effectiveCatalogText(text, stripArticles, stripMarks)
    if (startsWithCatalogLetter(effective)) {
        val first = normalizeSearchText(effective).firstOrNull()
        return if (first != null && first in 'a'..'z') (first - 'a') + 1 else RANK_OTHER_LETTER
    }
    if (placement == CatalogLetterPlacement.LettersFirst) return RANK_TRAILING_NON_LETTER
    val rawFirst = effective.firstOrNull()
    return if (rawFirst == null || rawFirst <= 'z') 0 else RANK_TRAILING_NON_LETTER
}

private fun itemSortText(item: LibraryItem, mode: LetterJumpMode): String = when (mode) {
    LetterJumpMode.ArtistName, LetterJumpMode.ArtistNameDescending -> (item as? LibraryItem.Artist)?.name.orEmpty()
    LetterJumpMode.AlbumSortTitle, LetterJumpMode.AlbumTitleDescending -> (item as? LibraryItem.Album)?.title.orEmpty()
    LetterJumpMode.AlbumArtist, LetterJumpMode.AlbumArtistDescending -> (item as? LibraryItem.Album)?.artistName.orEmpty()
    LetterJumpMode.TrackTitle -> (item as? LibraryItem.Track)?.title.orEmpty()
}

private fun itemLetterRank(item: LibraryItem, mode: LetterJumpMode, placement: CatalogLetterPlacement, stripMarks: Boolean): Int =
    mode.rank(textLetterRank(itemSortText(item, mode), stripArticles = mode.stripsArticles, placement = placement, stripMarks = stripMarks))

private fun LetterJumpMode.rank(rank: Int): Int = if (descending) -rank else rank

private fun findLocalIndexForLetter(
    items: List<LibraryItem>,
    target: String,
    mode: LetterJumpMode,
    placement: CatalogLetterPlacement,
    stripMarks: Boolean,
): Int? {
    if (items.isEmpty()) return null
    val targetRank = mode.rank(catalogTargetRank(target, placement))
    if (target == "#") {
        // Match the first non-letter item wherever the server places it (after Z or at the top).
        val firstNonLetter = items.indexOfFirst {
            val effective = effectiveCatalogText(itemSortText(it, mode), mode.stripsArticles, stripMarks)
            !startsWithCatalogLetter(effective)
        }
        if (firstNonLetter >= 0) return firstNonLetter
        return null
    }
    return items.indexOfFirst { itemLetterRank(it, mode, placement, stripMarks) >= targetRank }.takeIf { it >= 0 }
}

private fun fallbackIndexForLetter(items: List<LibraryItem>, target: String, placement: CatalogLetterPlacement): Int? {
    if (items.isEmpty()) return null
    return if (target == "#" && placement == CatalogLetterPlacement.NonLettersFirst) {
        items.indices.firstOrNull()
    } else {
        items.indices.lastOrNull()
    }
}

/** More rows than the largest iPad shows at once, in a list or a grid. */
private const val ROWS_UNDER_A_LETTER = 40

private fun windowCoversLetter(
    items: List<LibraryItem>,
    target: String,
    firstLoadedOffset: Int,
    mode: LetterJumpMode,
    placement: CatalogLetterPlacement,
    stripMarks: Boolean,
): Boolean {
    if (items.isEmpty()) return false
    val targetRank = mode.rank(catalogTargetRank(target, placement))
    val firstRank = itemLetterRank(items.first(), mode, placement, stripMarks)
    val lastRank = itemLetterRank(items.last(), mode, placement, stripMarks)
    val coversStart = firstLoadedOffset == 0 || targetRank > firstRank
    return coversStart && targetRank <= lastRank
}

private fun List<CacheEntities>.merge(): CacheEntities = CacheEntities(
    artists = flatMap { it.artists },
    albums = flatMap { it.albums },
    tracks = flatMap { it.tracks },
    playlists = flatMap { it.playlists },
)

private fun CacheCoverage.toPublic(): LibraryCoverage = when (this) {
    CacheCoverage.Complete -> LibraryCoverage.Complete
    CacheCoverage.Open -> LibraryCoverage.Open
    CacheCoverage.UnverifiedScanning -> LibraryCoverage.UnverifiedScanning
    CacheCoverage.UnverifiedNoEpoch -> LibraryCoverage.UnverifiedNoEpoch
    CacheCoverage.UnverifiedChanging -> LibraryCoverage.UnverifiedChanging
}

// ---- Detail screens -----------------------------------------------------------------------------------

/**
 * One album. An album seen only in a grid opens with its cached summary header at once and only
 * its track list loading (§16.14); one never seen publishes `unavailable` offline.
 */
internal class AlbumDetailWindow(
    reader: LibraryReader,
    asked: LibraryQuery.Album,
    listener: (LibraryPublication) -> Unit,
    forCar: Boolean = false,
) : ReaderHandle(reader, asked, listener, forCar) {
    /** The album asked for, or the one that has taken its place on the server since. */
    private var album = asked
    val openAlbumId: String get() = album.rawId
    private var gone = false

    /** Fresh only when its MEMBERSHIP was read under the current epoch (review finding S1). */
    private fun fresh(cached: CachedAlbum): Boolean =
        cached.detailComplete && reader.detailIsFresh(album.rawId, cached.detailFetchedEpoch)

    override fun needsRevalidation(): Boolean {
        val cached = cache.album(album.rawId) ?: return true
        return hasUnansweredRead || !fresh(cached)
    }

    override fun awaitsQuietEpoch(): Boolean =
        album.rawId in reader.detailsReadWhileScanning && reader.sessionEpoch?.scanning == false

    override fun mentionsAny(rawIds: Set<String>): Boolean =
        album.rawId in rawIds || published.any { it.rawId in rawIds }

    override suspend fun performRevalidate(requested: RevalidateCause) {
        if (closed || !reader.online) return
        val cause = takeOwed(requested)
        val cached = cache.album(album.rawId)
        // A detail read live under the current epoch within the interval is not re-read — which is
        // what lets a looked-ahead album open with zero requests (CONF-87). Nothing is read, so
        // nothing is republished either — unless a `revalidating` it published must be taken back.
        if (cause != RevalidateCause.Refresh && !hasUnansweredRead && cached != null && fresh(cached)) {
            if (revalidationPending) {
                revalidationPending = false
                emitSnapshot()
            }
            return
        }
        reader.lookAhead.cancel(album.rawId)
        if (cached != null && cause != RevalidateCause.Open) {
            inFlight += 1
            emitSnapshot()
            inFlight -= 1
        }
        val result = live {
            reader.ensureEpoch()
            reader.readAlbumDetail(album.rawId)
        }
        when (result) {
            DetailReadResult.Read -> {
                failure = null
                readSucceeded()
                gone = false
            }
            is DetailReadResult.Replaced -> {
                failure = null
                readSucceeded()
                gone = false
                album = album.copy(rawId = result.rawId)
            }
            DetailReadResult.Gone -> {
                failure = null
                readSucceeded()
                gone = true
            }
            is DetailReadResult.Failed -> failure = result.error
            DetailReadResult.Refused -> readOwed = true
        }
        emitSnapshot()
    }

    override fun snapshot(): LibraryPublication {
        val full = albumSnapshot()
        if (!album.downloadedOnly) return full
        val downloaded = reader.downloads.downloadedTrackRawIds(cache.serverId)
        if (full.itemsState == LibraryItemsState.Present) return full.onlyDownloaded(downloaded)
        return downloadedFromCachedTracks(full, downloaded) ?: full.onlyDownloaded(downloaded)
    }

    /** A song downloaded from a playlist or search may be all the cache holds of its album. */
    private fun downloadedFromCachedTracks(full: LibraryPublication, downloaded: Set<String>): LibraryPublication? {
        val tracks = cache.allTrackIdsForAlbum(album.rawId)
            .filter { it in downloaded }
            .mapNotNull { cache.track(it) }
            .sortedWith(compareBy({ it.record?.discNumber ?: Int.MAX_VALUE }, { it.record?.trackNumber ?: Int.MAX_VALUE }))
        if (tracks.isEmpty()) return null
        val pending = reader.overlay.pending(
            cache.serverId,
            tracks.mapTo(mutableSetOf()) { CacheListMember(CacheItemKind.Track, it.rawId) },
        )
        val items = tracks.map {
            it.toItem(pending[CacheListMember(CacheItemKind.Track, it.rawId)], LibraryPlayability.Downloaded)
        }
        return full.copy(
            freshness = full.freshness as? LibraryFreshness.Cached ?: cachedFreshness(null, false),
            header = full.header ?: headerFromItsSongs(tracks.mapNotNull { it.record }),
            items = items,
            itemsState = LibraryItemsState.Present,
            itemsUnavailableReason = null,
        ).onlyDownloaded(downloaded)
    }

    /**
     * An album known only through its songs, as in My Library, a playlist or a search, has its name
     * and cover on screen while it is read. An artist is named only where all of those songs agree.
     */
    private fun headerFromItsSongs(
        songs: List<CacheTrackRecord> = cache.allTrackIdsForAlbum(album.rawId).mapNotNull { cache.track(it)?.record },
    ): LibraryItem.Album? {
        val record = songs.albumFromSongs(album.rawId) ?: return null
        val member = CacheListMember(CacheItemKind.Album, album.rawId)
        return record.toItem(reader.overlay.pending(cache.serverId, setOf(member))[member], detailComplete = false)
    }

    private fun albumSnapshot(): LibraryPublication {
        val cached = cache.album(album.rawId)
        if (cached == null || cached.row.gone) {
            if (cached != null) {
                val downloaded = reader.downloads.localTrackRawIds(cache.serverId)
                val downloadedTracks = cache.allTrackIdsForAlbum(album.rawId)
                    .filter { it in downloaded }
                    .mapNotNull { cache.track(it) }
                if (downloadedTracks.isNotEmpty()) {
                    val albumMember = CacheListMember(CacheItemKind.Album, album.rawId)
                    val pending = reader.overlay.pending(
                        cache.serverId,
                        downloadedTracks.mapTo(mutableSetOf(albumMember)) { CacheListMember(CacheItemKind.Track, it.rawId) },
                    )
                    val header = cached.toItem(pending[albumMember])
                    val items = downloadedTracks.map {
                        it.toItem(pending[CacheListMember(CacheItemKind.Track, it.rawId)], LibraryPlayability.Downloaded)
                    }
                    return LibraryPublication(
                        query, 0, LibraryFreshness.Cached(cached.row.fetchedAtWall, LibraryCachedReason.Stale),
                        null, null, header, items, LibraryItemsState.Present, LibraryItemsOrder.Server,
                    )
                }
            }
            val freshness = when {
                gone || cached?.row?.gone == true -> LibraryFreshness.Unavailable(LibraryUnavailableReason.Gone)
                else -> emptyFreshness()
            }
            return LibraryPublication(
                query, 0, freshness, null, null,
                if (freshness == LibraryFreshness.Loading) headerFromItsSongs() else null, emptyList(),
                if (freshness == LibraryFreshness.Loading) LibraryItemsState.Loading else LibraryItemsState.Unavailable,
                LibraryItemsOrder.Server,
            )
        }
        cache.touchAlbum(album.rawId)
        val tracks = if (cached.detailComplete) cache.albumTracks(album.rawId) else emptyList()
        val albumMember = CacheListMember(CacheItemKind.Album, album.rawId)
        val pending = reader.overlay.pending(
            cache.serverId,
            tracks.mapTo(mutableSetOf(albumMember)) { CacheListMember(CacheItemKind.Track, it.rawId) },
        )
        val header = cached.toItem(pending[albumMember]).let {
            if (album.downloadedOnly && it.songCount == null && cached.detailComplete) it.copy(songCount = tracks.size) else it
        }
        val itemsState: LibraryItemsState
        val items: List<LibraryItem>
        val itemsUnavailable: LibraryUnavailableReason?
        if (cached.detailComplete) {
            val downloaded = reader.downloads.localTracks(cache.serverId, tracks.mapTo(mutableSetOf()) { it.rawId })
            items = tracks.map { it.toItem(pending[CacheListMember(CacheItemKind.Track, it.rawId)], reader.trackPlayability(it.rawId, downloaded)) }
            itemsState = LibraryItemsState.Present
            itemsUnavailable = null
        } else {
            items = emptyList()
            itemsUnavailable = childListUnavailableReason()
            itemsState = if (itemsUnavailable == null) LibraryItemsState.Loading else LibraryItemsState.Unavailable
        }
        val current = reader.sessionEpoch
        val live = reader.liveDetailReads.containsKey(album.rawId) && current != null &&
            cached.detailFetchedEpoch == current.key
        // A track list read while the server scanned is not a verified membership (review S2).
        val coverage = if (cached.detailComplete && album.rawId in reader.detailsReadWhileScanning) {
            LibraryCoverage.UnverifiedScanning
        } else {
            null
        }
        return LibraryPublication(
            query, 0, cachedFreshness(cached.row.fetchedAtWall, live), coverage, null, header, items, itemsState,
            LibraryItemsOrder.Server, itemsUnavailableReason = itemsUnavailable,
        )
    }

    override fun loadMore() = Unit

    override fun loadBefore() = Unit

    override fun setViewport(firstIndex: Int, lastIndex: Int) = Unit
}

/**
 * An album as Downloaded shows it (§14.5.2): only its songs that are downloaded on this
 * phone ([OnDeviceMedia]'s kept set, never a streamed copy), with the window total and running time for
 * the kept songs. The header retains the album's full song count when known. The whole album stays one tap away on the page.
 */
internal fun LibraryPublication.onlyDownloaded(downloaded: Set<String>): LibraryPublication {
    val kept = items.filter { it is LibraryItem.Track && it.rawId in downloaded }
    val durations = kept.map { (it as LibraryItem.Track).durationMilliseconds }
    val keptHeader = when (val album = header) {
        is LibraryItem.Album -> album.copy(
            durationMilliseconds = if (durations.any { it == null }) null else durations.sumOf { it ?: 0L },
        )
        else -> header
    }
    return copy(
        header = keptHeader, items = kept,
        total = kept.size.takeIf { itemsState == LibraryItemsState.Present },
        // The kept set is read in full even when the server was scanning the underlying album.
        coverage = LibraryCoverage.Complete,
    )
}

/** An artist (its albums) or a playlist (its entries, duplicates kept). One response each. */
internal class CollectionDetailWindow(
    reader: LibraryReader,
    query: LibraryQuery,
    listener: (LibraryPublication) -> Unit,
    forCar: Boolean = false,
) : ReaderHandle(reader, query, listener, forCar) {
    private val queriedId = when (query) {
        is LibraryQuery.Artist -> query.rawId
        is LibraryQuery.Playlist -> query.rawId
        else -> error("not a collection detail")
    }

    /**
     * The id read: a playlist created on this device is opened under its local id and, once the
     * server has created it, reads as the server's id (§18.6). A local id is never sent.
     */
    private val rawId: String
        get() = if (query is LibraryQuery.Playlist) reader.playlistOverlay.resolve(queriedId) else queriedId
    private val isLocalPlaylist: Boolean get() = query is LibraryQuery.Playlist && reader.playlistOverlay.isLocal(rawId)
    private val listKey: String
        get() = when (query) {
            is LibraryQuery.Artist -> canonicalListKey("getArtist", mapOf("id" to rawId))
            else -> playlistDetailListKey(rawId)
        }
    override val lock: Mutex get() = reader.listLock(listKey)
    override fun keepLists(keys: MutableSet<String>) { keys += listKey }
    private var gone = false
    private val liveThisSession: Boolean get() = listKey in reader.liveListReads

    /** A playlist whose songs the server keeps to rules. */
    val isSmart: Boolean get() = query is LibraryQuery.Playlist && rawId in cache.smartPlaylists

    override fun needsRevalidation(): Boolean {
        if (isLocalPlaylist) return false
        // The server brings it up to date for whoever opens it.
        if (isSmart) return true
        if (hasUnansweredRead) return true
        val readAt = reader.liveListReads[listKey] ?: return true
        val state = cache.listState(listKey) ?: return true
        // No epoch is never "unchanged": without a current stamp the 60-second rule spares nothing.
        val current = reader.sessionEpoch?.key ?: return true
        return state.windowEpoch != current || cache.now() - readAt >= reader.config.revalidateWithinMillis
    }

    override fun mentionsAny(rawIds: Set<String>): Boolean =
        rawId in rawIds || queriedId in rawIds || published.any { it.rawId in rawIds }

    override suspend fun performRevalidate(requested: RevalidateCause) {
        if (closed || !reader.online) return
        if (isLocalPlaylist) {
            emitSnapshot()
            return
        }
        val cause = takeOwed(requested)
        if (cause != RevalidateCause.Refresh && !needsRevalidation()) {
            if (revalidationPending) {
                revalidationPending = false
                emitSnapshot()
            }
            return
        }
        if (cache.listState(listKey) != null && cause != RevalidateCause.Open) {
            inFlight += 1
            emitSnapshot()
            inFlight -= 1
        }
        live {
            val epoch = reader.ensureEpoch()
            var seq = 0L
            try {
                if (query is LibraryQuery.Artist) {
                    val sent = reader.send("getArtist", mapOf("id" to rawId))
                    seq = sent.issueSeq
                    sent.requireOk("getArtist", mapOf("id" to rawId))
                    val now = cache.now()
                    val (artist, albums) = parseReaderArtist(sent.response.body, rawId)
                    cache.writeWholeList(
                        CacheWriteStamp(seq, now, epoch?.key), CacheEntitySource.Detail,
                        CachedListState(listKey, epoch?.key, epoch?.folderIds, 0, albums.size, null, CacheCoverage.Complete, now, now, seq),
                        albums.map { CacheListMember(CacheItemKind.Album, it.rawId) },
                        CacheEntities(artists = listOf(artist), albums = albums),
                    )
                } else {
                    reader.readPlaylistDetail(rawId, epoch) { seq = it }
                }
                failure = null
                readSucceeded()
                gone = false
                reader.liveListReads[listKey] = cache.now()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (refused: ReaderSendRefused) {
                readOwed = true
            } catch (thrown: Throwable) {
                val error = thrown.asReaderError()
                // A not-found is only a finding once the request was actually sent with a sequence.
                if (error.isNotFound() && seq > 0) {
                    gone = true
                    failure = null
                    if (query is LibraryQuery.Artist) cache.markArtistNotFound(rawId) else cache.markPlaylistNotFound(seq, rawId)
                } else {
                    failure = error
                }
            }
        }
        cache.evictIfNeeded()
        emitSnapshot()
    }

    override fun snapshot(): LibraryPublication {
        val state = cache.listState(listKey)
        val header: LibraryItem? = when (query) {
            is LibraryQuery.Artist -> (cache.artist(rawId) ?: cache.creditedArtist(rawId))?.takeUnless { it.row.gone }?.toItem(
                CacheListMember(CacheItemKind.Artist, rawId).let { reader.overlay.pending(cache.serverId, setOf(it))[it] },
            )
            else -> cache.playlist(rawId)?.takeUnless { it.row.gone }?.let { cached ->
                val member = CacheListMember(CacheItemKind.Playlist, rawId)
                reader.playlistOverlay.item(cached, reader.overlay.pending(cache.serverId, setOf(member))[member],
                    reader.playlistCovers(listOf(rawId))[rawId].orEmpty())
            }
        }
        if (query is LibraryQuery.Playlist) return playlistSnapshot(header as LibraryItem.Playlist?, state)
        if (gone) {
            return LibraryPublication(
                query, 0, LibraryFreshness.Unavailable(LibraryUnavailableReason.Gone), null, null, null,
                emptyList(), LibraryItemsState.Unavailable, LibraryItemsOrder.Server,
            )
        }
        if (header == null && state == null) {
            val freshness = emptyFreshness()
            return LibraryPublication(
                query, 0, freshness, null, null, null, emptyList(),
                if (freshness == LibraryFreshness.Loading) LibraryItemsState.Loading else LibraryItemsState.Unavailable,
                LibraryItemsOrder.Server,
            )
        }
        touchShown(listKey)
        val reason = if (state != null) null else childListUnavailableReason()
        val rows = when {
            state != null -> cache.listRows(listKey)
            // An artist opened for the first time: nothing stands there yet that the server's answer would move.
            reason == null && published.isEmpty() -> emptyList()
            // The server can't be asked: the albums other lists brought stand until its own list does.
            else -> cache.albumsBy(rawId).mapIndexed { index, album -> CachedListRow(index, CacheItemKind.Album, album = album) }
        }
        val items = itemsOf(rows, dedupe = false).first
        val itemsState = when {
            state != null -> LibraryItemsState.Present
            reason == null -> LibraryItemsState.Loading
            items.isNotEmpty() -> LibraryItemsState.Present
            else -> LibraryItemsState.Unavailable
        }
        val live = liveThisSession && reader.sessionEpoch != null && state?.windowEpoch == reader.sessionEpoch?.key
        return LibraryPublication(
            query, 0, cachedFreshness(state?.fetchedAtWall, live),
            // The server may have more of them.
            LibraryCoverage.Open.takeIf { state == null && itemsState == LibraryItemsState.Present },
            null, header, newestDiscography(items, rawId), itemsState,
            LibraryItemsOrder.Server, itemsUnavailableReason = reason.takeIf { itemsState == LibraryItemsState.Unavailable },
        )
    }

    /**
     * A playlist: the cached header and entries with pending edits overlaid (§18.6). A playlist the
     * server no longer has — told by this window's read, or by an edit's read of the same row — is
     * `gone`; so is one deleted on this device, before the server confirms it.
     */
    private fun playlistSnapshot(cachedHeader: LibraryItem.Playlist?, state: CachedListState?): LibraryPublication {
        val goneOnServer = gone || cache.playlist(rawId)?.row?.gone == true
        val entries = if (state != null) itemsOf(cache.listRows(listKey), dedupe = false).first else null
        val view = reader.playlistOverlay.overlayDetail(rawId, cachedHeader, entries)
        if (view.deletedLocally || (goneOnServer && view.header?.local != true)) {
            return LibraryPublication(
                query, 0, LibraryFreshness.Unavailable(LibraryUnavailableReason.Gone), null, null, null,
                emptyList(), LibraryItemsState.Unavailable, LibraryItemsOrder.Server,
            )
        }
        if (view.header == null && view.entries == null) {
            val freshness = emptyFreshness()
            return LibraryPublication(
                query, 0, freshness, null, null, null, emptyList(),
                if (freshness == LibraryFreshness.Loading) LibraryItemsState.Loading else LibraryItemsState.Unavailable,
                LibraryItemsOrder.Server,
            )
        }
        if (state != null) touchShown(listKey)
        val itemsUnavailable = if (view.entries != null) null else childListUnavailableReason()
        val itemsState = when {
            view.entries != null -> LibraryItemsState.Present
            itemsUnavailable == null -> LibraryItemsState.Loading
            else -> LibraryItemsState.Unavailable
        }
        val live = liveThisSession && reader.sessionEpoch != null && state?.windowEpoch == reader.sessionEpoch?.key
        return LibraryPublication(
            query, 0, cachedFreshness(state?.fetchedAtWall, live), null, null, view.header, view.entries.orEmpty(), itemsState,
            LibraryItemsOrder.Server, itemsUnavailableReason = itemsUnavailable,
        )
    }

    override fun loadMore() = Unit

    override fun loadBefore() = Unit

    override fun setViewport(firstIndex: Int, lastIndex: Int) = Unit
}

/**
 * One `getPlaylist`, written through: the playlist and its ordered entries (duplicates kept, §18.6)
 * in one transaction. The playlist screen and playlist editing both read through this; the caller
 * holds the playlist's list lock (one writer per list). [slot]: sent on a slot the caller already
 * holds ([LibraryReader.withOneSlot]). [issued] learns the request's sequence before the envelope
 * is judged, so a not-found can be recorded with it.
 */
internal suspend fun LibraryReader.readPlaylistDetail(
    rawId: String,
    epoch: CatalogEpoch?,
    slot: LibraryReader.HeldSlot? = null,
    issued: (Long) -> Unit = {},
): PlaylistDetailRead {
    val parameters = mapOf("id" to rawId)
    val sent = slot?.send("getPlaylist", parameters) ?: send("getPlaylist", parameters)
    issued(sent.issueSeq)
    sent.requireOk("getPlaylist", parameters)
    val now = cache.now()
    val listKey = playlistDetailListKey(rawId)
    val covers = playlistCovers(listOf(rawId))
    // Entries keep their duplicates (§18.6): positions are distinct, ids may repeat.
    val (playlist, entries) = parseReaderPlaylist(sent.response.body, rawId)
    cache.writeWholeList(
        CacheWriteStamp(sent.issueSeq, now, epoch?.key), CacheEntitySource.Detail,
        CachedListState(listKey, epoch?.key, epoch?.folderIds, 0, entries.size, null, CacheCoverage.Complete, now, now, sent.issueSeq),
        entries.map { CacheListMember(CacheItemKind.Track, it.rawId) },
        CacheEntities(playlists = listOf(playlist), tracks = entries.distinctBy { it.rawId }),
    )
    cache.markPlaylistDetail(sent.issueSeq, rawId)
    liveListReads[listKey] = cache.now()
    if (playlistCovers(listOf(rawId)) != covers) playlistCoversChanged(rawId)
    return PlaylistDetailRead(playlist, entries, sent.issueSeq)
}

/** [DetailLookAhead]'s read. What fails here is read when the playlist is opened. */
internal suspend fun LibraryReader.readPlaylistAhead(rawId: String) {
    try {
        listLock(playlistDetailListKey(rawId)).withLock { readPlaylistDetail(rawId, sessionEpoch) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
    }
}

/** A playlist as one `getPlaylist` read it: its header, entries in the server's order, and issue sequence. */
internal class PlaylistDetailRead(val playlist: CachePlaylistRecord, val entries: List<CacheTrackRecord>, val issueSeq: Long) {
    val ids: List<String> get() = entries.map { it.rawId }
    val entryIds: List<String>? get() = if (entries.isEmpty()) emptyList() else playlist.places?.ids
}

// ---- Item mapping -------------------------------------------------------------------------------------

internal fun CachedAlbum.toItem(pending: PendingUserState?): LibraryItem.Album = record.toItem(pending, detailComplete)

private fun CacheAlbumRecord.toItem(pending: PendingUserState?, detailComplete: Boolean): LibraryItem.Album {
    val artist = credits.firstOrNull()
    return LibraryItem.Album(
        rawId = rawId,
        title = title,
        artistName = artist?.name,
        artistRawId = artist?.artistRawId,
        year = year,
        genre = genre,
        durationMilliseconds = durationMilliseconds,
        songCount = songCount,
        artworkKey = artworkKey,
        starred = pending?.starred ?: userState.starred,
        userRating = pending?.userRating ?: userState.userRating,
        playCount = userState.playCount,
        detailComplete = detailComplete,
        releaseTypes = releaseTypes,
        originalReleaseDate = originalReleaseDate,
        releaseDate = releaseDate,
        added = added, played = userState.played,
        discographyGroup = discographyGroup(releaseTypes, songCount),
    )
}

internal fun CachedArtist.toItem(pending: PendingUserState?) = LibraryItem.Artist(
    rawId = record.rawId,
    name = record.name,
    albumCount = record.albumCount,
    artworkKey = record.artworkKey,
    starred = pending?.starred ?: record.userState.starred,
    userRating = pending?.userRating ?: record.userState.userRating,
    added = record.added, played = record.userState.played, playCount = record.userState.playCount,
)

/** A song from a streaming service passes through: it is no part of the library this device keeps. */
internal fun CacheTrackRecord.passing(): LibraryItem.Track =
    CachedTrack(this, rawId, CacheRowState(null, null, 0, 0, gone = false), metadataMissing = false).toItem(null, LibraryPlayability.Streamable)

internal fun CachedTrack.toItem(
    pending: PendingUserState?, playability: LibraryPlayability, downloadedArtistRawId: String? = null,
): LibraryItem.Track {
    val artist = record?.credits?.firstOrNull()
    return LibraryItem.Track(
        rawId = rawId,
        title = record?.title,
        albumRawId = record?.albumRawId,
        albumTitle = record?.albumTitle,
        artistName = artist?.name,
        artistRawId = artistLinkRawId,
        downloadedArtistRawId = downloadedArtistRawId,
        discNumber = record?.discNumber,
        trackNumber = record?.trackNumber,
        durationMilliseconds = record?.durationMilliseconds,
        sourceContainer = record?.sourceContainer,
        atmos = record?.atmos == true,
        trackGainDb = record?.trackGainDb, trackPeak = record?.trackPeak,
        genre = record?.genre, played = userState.played, added = record?.added,
        service = record?.service, isrc = record?.isrc, mayPreload = record?.mayPreload == true,
        artworkKey = record?.artworkKey,
        starred = pending?.starred ?: userState.starred,
        userRating = pending?.userRating ?: userState.userRating,
        playCount = record?.userState?.playCount,
        playability = playability,
        metadataMissing = metadataMissing,
    )
}

internal fun CachedPlaylist.toItem() = LibraryItem.Playlist(
    rawId = record.rawId,
    name = record.name,
    songCount = record.songCount,
    durationMilliseconds = record.durationMilliseconds,
    owner = record.owner,
    artworkKey = record.artworkKey,
    comment = record.comment,
    isPublic = record.isPublic,
    // Only the server's own `readonly: false`; a server that does not say is decided by the
    // playlist overlay, which knows the account (§18.6).
    editable = record.readonly == false,
    ownerName = record.ownerName,
    people = record.people,
    peopleNames = record.peopleNames,
    isNew = record.isNew,
    added = record.created, changed = record.changed, played = record.played, playCount = record.playCount,
)
