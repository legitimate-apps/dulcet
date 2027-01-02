package com.legitimateapps.dulcet.core

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * My Library for the Apple shells (spec §29.9), over the reader session of one
 * [AppleLibraryReaderClient]: what this account has added on a server that advertises
 * `dulcetLibrary`, apart from everything the server holds (Browse).
 *
 * **Shape** (§7.1–§7.3, CLAUDE.md trap 17). As [AppleLibraryPlaylistClient]: every call returns at
 * once, every delivery arrives on the main thread, and no Kotlin exception crosses. Membership
 * outcomes (`saved`, `notSaved`, `held`, `superseded`, `notRecorded`) arrive on
 * [AppleLibraryReaderClient.subscribeFavouriteOutcomes] with field `inLibrary`, value 1 or 0.
 *
 * **When the server does not offer it**, every publication says `availability = "unavailable"` with
 * empty lists, and the shell shows Browse exactly as it does today.
 */
@OptIn(ExperimentalAtomicApi::class)
public class AppleMyLibraryClient(private val reader: AppleLibraryReaderClient) {
    // Reader-thread state.
    private val subscriptions = mutableListOf<AppleMyLibrarySubscription>()
    private var sequence = 0
    /** The session whose changes this client listens to; a new session (a relaunch of the reader) gets its own. */
    private var listeningTo: LibraryReaderSession? = null

    /**
     * Publishes My Library sorted by [sort] — `recentlyAdded` (default for any other value) or
     * `alphabetical` — now and after every change, until closed.
     */
    public fun subscribe(sort: String, listener: AppleMyLibraryListener): AppleMyLibrarySubscription {
        val subscription = AppleMyLibrarySubscription(reader, this, sort.toSort(), listener)
        reader.onSession { session ->
            subscriptions += subscription
            if (listeningTo !== session) {
                listeningTo = session
                session.myLibrary.requestRefreshOnReconnect()
                session.myLibrary.addChangeListener { if (listeningTo === session) publishAll(session, onlyChanges = true) }
            }
            publish(session, subscription)
        }
        return subscription
    }

    /**
     * Detects the extension if this connection has not, then brings the device's library up to the
     * server's. Call it when My Library becomes visible; a reconnect refreshes by itself.
     */
    public fun refresh(completion: (AppleMyLibraryRefresh) -> Unit): AppleLibraryReaderOperation =
        reader.operation(completion, failed = { kind -> AppleMyLibraryRefresh("unknown", "failed", kind) }) { session ->
            val outcome = session.myLibrary.refresh()
            val availability = session.myLibrary.availability().appleKind()
            when (outcome) {
                MyLibraryRefreshOutcome.Unavailable -> AppleMyLibraryRefresh(availability, "unavailable", null)
                MyLibraryRefreshOutcome.Unchanged -> AppleMyLibraryRefresh(availability, "unchanged", null)
                is MyLibraryRefreshOutcome.Incremental -> AppleMyLibraryRefresh(availability, "incremental", null)
                is MyLibraryRefreshOutcome.Full -> AppleMyLibraryRefresh(availability, if (outcome.stable) "full" else "unsettled", null)
                is MyLibraryRefreshOutcome.Failed -> AppleMyLibraryRefresh(availability, "failed", outcome.error.readerErrorKind())
            }
        }

    /** Recomputes local playability after a download/cache or reachability change, without I/O; quick ones together. */
    public fun refreshLocal() { reader.onSession { session -> session.myLibrary.changedSoon() } }

    /** Missing metadata only, selected by shared retention policy. Sequential reader requests
     * use the normal epoch/cache/concurrency path; an offline reader sends nothing. */
    public fun warmAutomaticDownloadDetails(albumIds: List<String>, trackIds: List<String>, playlistIds: List<String>,
        loadPlaylistIndex: Boolean, completion: (AppleMyLibraryRefresh) -> Unit): AppleLibraryReaderOperation =
        reader.operation(completion, failed = { AppleMyLibraryRefresh("unknown", "failed", it) }) { session ->
            val library = session.reader
            if (!library.online) return@operation AppleMyLibraryRefresh("unknown", "offline", null)
            if (loadPlaylistIndex) library.rereadList(LibraryQuery.Playlists)
            for ((index, id) in albumIds.distinct().withIndex()) {
                if (!library.online) break
                library.readAlbumDetail(id)
                // Start the first resolved album at once, then publish bounded batches while a
                // large collection warms. The executor need not wait for all its metadata.
                if (index % 10 == 0) publishAll(session)
            }
            for (id in trackIds.distinct()) {
                if (!library.online) break
                try {
                    val sent = library.send("getSong", mapOf("id" to id))
                    sent.requireOk("getSong", mapOf("id" to id))
                    parseLookupSong(sent.response.body, id)?.let { track ->
                        library.cache.writeEntities(CacheWriteStamp(sent.issueSeq, library.cache.now(), null),
                            CacheEntitySource.SongLookup, CacheEntities(tracks = listOf(track)))
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Throwable) { }
            }
            for (id in playlistIds.distinct()) {
                if (!library.online) break
                try { library.readPlaylistDetail(id, library.ensureEpoch()) }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Throwable) { }
            }
            publishAll(session)
            AppleMyLibraryRefresh(session.myLibrary.availability().appleKind(), "warmed", null)
        }

    /** Adds an `artist`, `album` or `track`. False for any other kind, a blank id or a closed client. */
    public fun add(kind: String, rawId: String): Boolean = reader.changeInLibrary(kind, rawId, member = true)

    /** Removes one; an album also takes out its member songs, and an album-only track removes that album. False as for [add]. */
    public fun remove(kind: String, rawId: String): Boolean = remove(kind, rawId, null)

    /** Supplies the album identity used by an album-only track's label to the same write decision. */
    public fun remove(kind: String, rawId: String, albumRawId: String?): Boolean =
        reader.changeInLibrary(kind, rawId, member = false, albumRawId = albumRawId)

    /**
     * Sets whether this account's Library shows everything on the server (`dulcetLibrary` v2).
     * Sends it, stores it on success and publishes; answers false when it could not be sent.
     * Never queued offline.
     */
    public fun setShowsEverything(value: Boolean, completion: (Boolean) -> Unit): AppleLibraryReaderOperation =
        reader.operation(completion, failed = { false }) { session ->
            session.myLibrary.setShowsEverything(value)
        }

    // ---- Internals ----------------------------------------------------------------------------------

    internal fun unregister(subscription: AppleMyLibrarySubscription) {
        subscriptions -= subscription
    }

    /** Reader thread. */
    internal fun republish(subscription: AppleMyLibrarySubscription) {
        reader.onSession { session -> if (subscription in subscriptions) publish(session, subscription) }
    }

    /**
     * [onlyChanges]: every song the player keeps or lets go of asks for this, and mostly nothing of My Library
     * is different. The app copies the whole library for each publication, on its main thread.
     */
    private fun publishAll(session: LibraryReaderSession, onlyChanges: Boolean = false) {
        subscriptions.toList().forEach { publish(session, it, onlyChanges) }
    }

    private fun publish(session: LibraryReaderSession, subscription: AppleMyLibrarySubscription, onlyChanges: Boolean = false) {
        val publication = try {
            session.myLibrary.snapshot(subscription.sort).toApple(++sequence, session.reader)
        } catch (_: Throwable) {
            return
        }
        if (onlyChanges && subscription.last?.let(publication::saysTheSameAs) == true) return
        subscription.last = publication
        subscription.emit(publication)
    }
}

public interface AppleMyLibraryListener {
    public fun onMyLibraryPublication(publication: AppleMyLibraryPublication)
}

@OptIn(ExperimentalAtomicApi::class)
public class AppleMyLibrarySubscription internal constructor(
    private val reader: AppleLibraryReaderClient,
    private val owner: AppleMyLibraryClient,
    initialSort: MyLibrarySort,
    listener: AppleMyLibraryListener,
) {
    private val listener = AtomicReference<AppleMyLibraryListener?>(listener)

    /** Reader thread only. */
    internal var sort: MyLibrarySort = initialSort
        private set

    /** Reader thread only. */
    internal var last: AppleMyLibraryPublication? = null

    /** Re-sorts: `recentlyAdded` or `alphabetical`. A new publication follows. */
    public fun setSort(sort: String) {
        val parsed = sort.toSort()
        reader.onReader {
            this.sort = parsed
            owner.republish(this)
        }
    }

    public fun close() {
        if (listener.exchange(null) == null) return
        reader.onReader { owner.unregister(this) }
    }

    /** Reader thread. */
    internal fun emit(publication: AppleMyLibraryPublication) {
        if (listener.load() == null) return
        reader.onMain { if (!reader.isClosed) listener.load()?.onMyLibraryPublication(publication) }
    }
}

/**
 * One state of My Library.
 *
 * - [availability]: `available`, `unavailable` (the server does not offer it: show Browse only) or
 *   `unknown` (not yet detected on this device).
 * - [syncState]: `never` (no complete read yet), `syncing`, `current` (read this session),
 *   `cached` (from an earlier session), `offline` (the reader is offline: the lists are the
 *   device's and no refresh failure is reported) or `failed` (the last refresh failed; [errorKind]
 *   says why, the lists still show what the device has).
 * - Lists hold only items whose details the device has; [membership] covers every item. Music
 *   that is only downloaded is not in them; it is under Downloaded.
 */
public class AppleMyLibraryPublication internal constructor(
    public val sequence: Int,
    public val availability: String,
    public val syncState: String,
    public val errorKind: String?,
    /** 0 when never read. */
    public val lastReadAtEpochMillis: Long,
    public val albums: List<AppleMyLibraryAlbum>,
    public val artists: List<AppleMyLibraryArtist>,
    public val songs: List<AppleMyLibrarySong>,
    public val showsEverything: Boolean,
    public val canChooseShows: Boolean,
    /** The server keeps playlists in My Library and in the Server Library; without it there is one list. */
    public val playlistLibraries: Boolean,
    /** This account may put playlists in the Server Library. */
    public val publishesPlaylists: Boolean,
    /** What the server holds, each -1 while it has not said. */
    public val serverArtistCount: Int,
    public val serverAlbumCount: Int,
    public val serverSongCount: Int,
    public val serverGenreCount: Int,
    public val serverPlaylistCount: Int,
    /** Non-null only when a category filter removed items from [albums], [artists], or [songs]. */
    public val allAlbums: List<AppleMyLibraryAlbum>? = null,
    public val allArtists: List<AppleMyLibraryArtist>? = null,
    public val allSongs: List<AppleMyLibrarySong>? = null,
    private val snapshot: MyLibrarySnapshot,
) {
    /** The order shown and the available directions for each category. Recently Added has a fixed order. */
    public val albumOrder: String? get() = snapshot.albumOrder.shown
    public val albumOrders: List<String> get() = snapshot.albumOrder.orders
    public val artistOrder: String? get() = snapshot.artistOrder.shown
    public val artistOrders: List<String> get() = snapshot.artistOrder.orders
    public val songOrder: String? get() = snapshot.songOrder.shown
    public val songOrders: List<String> get() = snapshot.songOrder.orders

    /**
     * `added` (a member, a pending add, or a track belonging to a member album), `partial` (an
     * album some of whose songs are members), `notAdded` or `unknown`, for an `artist`, `album` or
     * `track`; `unknown` for any other kind.
     */
    public fun membership(kind: String, rawId: String): String = membership(kind, rawId, null)

    /**
     * Like [membership], using [albumRawId] when supplied so a track on a member album reads as
     * `added` even before that album's tracks are cached locally.
     */
    public fun membership(kind: String, rawId: String, albumRawId: String?): String {
        val entity = LibraryEntityKind.fromWireName(kind) ?: return "unknown"
        return snapshot.membership(entity.cacheKind, rawId, albumRawId).appleKind()
    }

    /** The same library, and everything in it as playable as in [other]. */
    internal fun saysTheSameAs(other: AppleMyLibraryPublication): Boolean = snapshot == other.snapshot &&
        albums.map { it.playability } == other.albums.map { it.playability } &&
        songs.map { it.playability to it.artistRawId } == other.songs.map { it.playability to it.artistRawId }

    /** How many songs of each album are members, by the album's id; music only downloaded here is not counted. */
    public val memberSongCounts: Map<String, Int> get() = snapshot.memberSongCounts

    /** True when removing the track means removing its member album, not an explicit song row. */
    public fun trackHasOnlyAlbumMembership(rawId: String, albumRawId: String?): Boolean =
        snapshot.trackHasOnlyAlbumMembership(rawId, albumRawId)
}

public class AppleMyLibraryAlbum internal constructor(
    public val rawId: String,
    public val title: String,
    public val artistName: String?,
    public val artistRawId: String?,
    /** 0 when unknown. */
    public val year: Int,
    public val artworkKey: String?,
    /** -1 when unknown. */
    public val songCount: Int,
    /** False when the album is shown only for its member songs. */
    public val explicitlyAdded: Boolean,
    public val memberSongCount: Int,
    /** An add or remove of it, or of one of its member songs, has not reached the server yet. */
    public val pending: Boolean,
    /**
     * `downloaded` when one of its songs is on this device, `streamable` online, otherwise
     * `unavailableOffline`: nothing of it can play now, so play actions are not offered.
     */
    public val playability: String?,
    /** When it, or the newest song of it here, was added; null where the server gives no times (`dulcetLibrary` before version 3). */
    public val addedAtEpochMillis: Long?,
    public val starred: Boolean? = null,
    /** -1 when unknown. */
    public val userRating: Int = -1,
)

public class AppleMyLibraryArtist internal constructor(
    public val rawId: String,
    public val name: String,
    public val artworkKey: String?,
    /** -1 when unknown. */
    public val albumCount: Int,
    public val explicitlyAdded: Boolean,
    public val pending: Boolean,
    /** When the newest of what shows them was added: the artist, an album or a song. Null as for an album. */
    public val addedAtEpochMillis: Long?,
    public val starred: Boolean? = null,
    /** -1 when unknown. */
    public val userRating: Int = -1,
)

public class AppleMyLibrarySong internal constructor(
    public val rawId: String,
    public val title: String,
    public val albumRawId: String?,
    public val albumTitle: String?,
    public val artistName: String?,
    public val artistRawId: String?,
    /** -1 when unknown. */
    public val durationMilliseconds: Long,
    public val artworkKey: String?,
    public val pending: Boolean,
    public val sourceContainer: String?,
    public val playability: String?,
    public val atmos: Boolean = false,
    public val trackGainDb: Double? = null,
    public val trackPeak: Double? = null,
    /** When it was added, or its album where it is in through that alone. Null as for an album. */
    public val addedAtEpochMillis: Long? = null,
    public val genre: String? = null,
    /** -1 when unknown. */
    public val playCount: Long = -1L,
    /** When this account last played it. */
    public val playedAtEpochMillis: Long? = null,
    /** -1 when unknown. */
    public val discNumber: Int = -1,
    /** -1 when unknown. */
    public val trackNumber: Int = -1,
    public val starred: Boolean? = null,
    /** -1 when unknown. */
    public val userRating: Int = -1,
)

/**
 * How a refresh ended. [outcome]: `unchanged`, `incremental`, `full`, `unsettled` (the library kept
 * changing during every read; the device keeps what it had and reads again next time),
 * `unavailable` or `failed` ([errorKind]: the reader's vocabulary, or `cancelled`, `closed`,
 * `internalFailure` when the refresh never ran).
 */
public class AppleMyLibraryRefresh internal constructor(
    public val availability: String,
    public val outcome: String,
    public val errorKind: String?,
)

// ---- Closed vocabularies -------------------------------------------------------------------------------

private fun String.toSort(): MyLibrarySort = if (this == "alphabetical") MyLibrarySort.Alphabetical else MyLibrarySort.RecentlyAdded

internal fun MyLibraryAvailability.appleKind(): String = when (this) {
    MyLibraryAvailability.Available -> "available"
    MyLibraryAvailability.Unavailable -> "unavailable"
    MyLibraryAvailability.Unknown -> "unknown"
}

internal fun MyLibraryMembership.appleKind(): String = when (this) {
    MyLibraryMembership.Added -> "added"
    MyLibraryMembership.Partial -> "partial"
    MyLibraryMembership.NotAdded -> "notAdded"
    MyLibraryMembership.Unknown -> "unknown"
}

internal fun MyLibrarySyncState.appleKind(): String = when (this) {
    MyLibrarySyncState.Never -> "never"
    MyLibrarySyncState.Syncing -> "syncing"
    MyLibrarySyncState.Current -> "current"
    MyLibrarySyncState.Cached -> "cached"
    MyLibrarySyncState.Offline -> "offline"
    MyLibrarySyncState.Failed -> "failed"
}

internal fun MyLibrarySnapshot.toApple(sequence: Int, reader: LibraryReader? = null): AppleMyLibraryPublication {
    val downloaded = reader?.downloads?.downloadedTrackRawIds(reader.cache.serverId).orEmpty()
    val downloadedAlbums = if (reader == null) emptySet() else downloaded.mapNotNullTo(mutableSetOf()) { reader.cache.track(it)?.record?.albumRawId }
    fun mapAlbum(album: MyLibraryAlbum): AppleMyLibraryAlbum {
        val credit = album.record.credits.firstOrNull { it.role == CreditRole.AlbumArtist } ?: album.record.credits.firstOrNull()
        return AppleMyLibraryAlbum(
            album.record.rawId, album.record.title, credit?.name, credit?.artistRawId, album.record.year ?: 0,
            album.record.artworkKey, album.record.songCount ?: -1, album.explicitlyAdded, album.memberSongCount, album.pending,
            reader?.let { albumPlayability(album.record.rawId in downloadedAlbums, it.songsCanStream).appleKind() }, album.addedAt,
            starred = album.record.userState.starred, userRating = album.record.userState.userRating ?: -1,
        )
    }
    fun mapArtist(artist: MyLibraryArtist): AppleMyLibraryArtist =
        AppleMyLibraryArtist(artist.record.rawId, artist.record.name, artist.record.artworkKey, albumCountFor(artist) ?: -1, artist.explicitlyAdded, artist.pending, artist.addedAt,
            starred = artist.record.userState.starred, userRating = artist.record.userState.userRating ?: -1)
    fun mapSong(song: MyLibrarySong): AppleMyLibrarySong {
        val credit = song.record.credits.firstOrNull()
        return AppleMyLibrarySong(
            song.record.rawId, song.record.title, song.record.albumRawId, song.record.albumTitle,
            credit?.name, credit?.artistRawId ?: reader?.cache?.artistLinkFor(credit), song.record.durationMilliseconds ?: -1L, song.record.artworkKey, song.pending, song.record.sourceContainer?.appleKind(),
            reader?.trackPlayability(song.record.rawId, downloaded)?.appleKind(), atmos = song.record.atmos,
            trackGainDb = song.record.trackGainDb, trackPeak = song.record.trackPeak, addedAtEpochMillis = song.addedAt,
            genre = song.record.genre, playCount = song.record.userState.playCount ?: -1L,
            playedAtEpochMillis = song.record.userState.played?.let(::parseIsoInstantMillis),
            discNumber = song.record.discNumber ?: -1, trackNumber = song.record.trackNumber ?: -1,
            starred = song.record.userState.starred, userRating = song.record.userState.userRating ?: -1,
        )
    }
    val available = availability != MyLibraryAvailability.Unavailable
    return AppleMyLibraryPublication(
    sequence = sequence,
    availability = availability.appleKind(),
    syncState = syncState.appleKind(),
    errorKind = lastError?.readerErrorKind(),
    lastReadAtEpochMillis = lastReadAtWall ?: 0L,
    albums = if (available) albums.map(::mapAlbum) else emptyList(),
    artists = if (available) artists.map(::mapArtist) else emptyList(),
    songs = if (available) songs.map(::mapSong) else emptyList(),
    showsEverything = if (available) showsEverything else false,
    canChooseShows = if (available) canChooseShows else false,
    playlistLibraries = playlistLibraries != null,
    publishesPlaylists = playlistLibraries?.publishes == true,
    serverArtistCount = serverTotals?.artists ?: -1,
    serverAlbumCount = serverTotals?.albums ?: -1,
    serverSongCount = serverTotals?.songs ?: -1,
    serverGenreCount = serverTotals?.genres ?: -1,
    serverPlaylistCount = serverTotals?.playlists ?: -1,
    // Filters only remove items, so comparing sizes tells whether the unfiltered list differs.
    allAlbums = if (available && allAlbums.size != albums.size) allAlbums.map(::mapAlbum) else null,
    allArtists = if (available && allArtists.size != artists.size) allArtists.map(::mapArtist) else null,
    allSongs = if (available && allSongs.size != songs.size) allSongs.map(::mapSong) else null,
    snapshot = this,
)
}
