package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * My Library on a server that advertises the OpenSubsonic extension `dulcetLibrary` v1 (spec §29.9,
 * wire contract `docs/dulcet-server/dulcet-library-extension.md`): what THIS account has added,
 * apart from everything the server holds (Browse).
 *
 * The parts, each replaceable on its own:
 *
 * - [MyLibraryTransport] — every wire call: detection, paging, add and remove. [OpenSubsonicMyLibraryTransport]
 *   is the only implementation; another protocol slots in here without touching the rest.
 * - [MyLibraryStore] — the read model on the device (`my_library_state`, `my_library_item`), one
 *   namespace per account, written by full reads, by additions, by the `dulcetInLibrary` flag of
 *   every live response and by acknowledged writes, each ordered by the seen-cache issue sequence.
 * - The favourites outbox ([MutationField.InLibrary]) — adds and removes, shown at once, durable,
 *   compacted, delivered at least once (both are set-to-value) and rolled back on a permanent failure.
 * - [MyLibrary] — detection, refresh, membership and the presentation snapshot the shells draw.
 *
 * **The reader traps hold here too (§16.1, TRAPS 18–19).** There is no change token: `changed` is a
 * clock compared for equality only. Offset paging is not a snapshot: a full read is accepted only
 * when the clock and the totals are the same on its first and last page. `lastScan` never covers
 * user state, and nothing here reads it.
 */
internal const val DULCET_LIBRARY_EXTENSION = "dulcetLibrary"
internal const val DULCET_IN_LIBRARY_ATTRIBUTE = "dulcetInLibrary"
private val DULCET_LIBRARY_IMPLEMENTED_VERSIONS = setOf(1, 2, 3, 4)

/** From this version on, playlists are in My Library and in the Server Library as songs are. */
private const val DULCET_LIBRARY_PLAYLISTS_VERSION = 4

/**
 * The `dulcetLibrary` version this client speaks with the server whose capabilities these are, or
 * null when the server does not advertise one this client implements (or speaks only legacy
 * Subsonic). Null means: no My Library, and the apps behave exactly as without it.
 */
public fun CapabilitySet.dulcetLibraryVersion(): Int? =
    if (legacySubsonic) null else extensions[DULCET_LIBRARY_EXTENSION].orEmpty().filter { it in DULCET_LIBRARY_IMPLEMENTED_VERSIONS }.maxOrNull()

/** Whether the server advertises a `dulcetLibrary` version this client implements. */
public fun CapabilitySet.supportsMyLibrary(): Boolean = dulcetLibraryVersion() != null

internal fun dulcetLibraryVersionIn(versions: Set<Int>): Int? = versions.filter { it in DULCET_LIBRARY_IMPLEMENTED_VERSIONS }.maxOrNull()

/** Whether this account's server offers My Library, as last detected. Persisted per account. */
internal enum class MyLibraryAvailability { Unknown, Available, Unavailable }

/** An item's place in My Library, which drives its Add and Remove buttons. */
internal enum class MyLibraryMembership {
    /** The item itself is a member — a pending add included. */
    Added,

    /** An album that is not itself a member, some of whose songs are. */
    Partial,

    NotAdded,

    /** Nothing read yet says either way: no library read has completed and no flag was seen. */
    Unknown,
}

internal enum class MyLibrarySort { RecentlyAdded, Alphabetical }

// ---- Transport ------------------------------------------------------------------------------------

/** One page of the library as the transport read it, with the issue sequence it was sent under. */
internal data class MyLibraryPage(
    val issueSeq: Long,
    val libraryClock: String?,
    val artistCount: Int,
    val albumCount: Int,
    val songCount: Int,
    val entities: CacheEntities,
    val showsEverything: Boolean? = null,
    val publishesPlaylists: Boolean = false,
    val serverTotals: ServerLibraryTotals? = null,
) {
    val witness: MyLibraryWitness get() = MyLibraryWitness(libraryClock, artistCount, albumCount, songCount, showsEverything)
}

/** What must be the same on a read's first and last page for the read to be one state. */
internal data class MyLibraryWitness(
    val libraryClock: String?,
    val artistCount: Int,
    val albumCount: Int,
    val songCount: Int,
    val showsEverything: Boolean? = null,
)

/**
 * Every wire call My Library makes, behind one seam. Each throws [LibraryRequestFailure] (or its
 * [ReaderSendRefused]) with a [DomainError], exactly as the reader's own requests do, so the outbox
 * classifies a membership send like any other.
 */
internal interface MyLibraryTransport {
    /** The advertised versions; empty only on a valid absence answer, otherwise detection throws. */
    suspend fun advertisedVersions(): Set<Int>

    /** One page of every kind at [offset] (per kind), newest addition first; [sinceEpochMillis] limits it to additions after then. */
    suspend fun page(offset: Int, size: Int, sinceEpochMillis: Long?): MyLibraryPage

    /** Adds [target] to, or removes it from, this account's library. Idempotent on the server. */
    suspend fun setMembership(target: LibraryEntityRef, member: Boolean)

    /** Sets whether this account's Library shows everything on the server (`dulcetLibrary` v2). */
    suspend fun setShowsEverything(showsEverything: Boolean)
}

/** [MyLibraryTransport] over OpenSubsonic `/rest`, through the reader's own slots, issue order and offline rule. */
internal class OpenSubsonicMyLibraryTransport(private val reader: LibraryReader) : MyLibraryTransport {
    override suspend fun advertisedVersions():Set<Int> = reader.readOpenSubsonicExtensions()[DULCET_LIBRARY_EXTENSION].orEmpty()

    override suspend fun page(offset: Int, size: Int, sinceEpochMillis: Long?): MyLibraryPage {
        val parameters = buildMap {
            put("size", size.toString())
            put("offset", offset.toString())
            sinceEpochMillis?.let { put("since", it.toString()) }
        }
        val sent = reader.sendChecked("getDulcetLibrary", parameters)
        val body = parseReaderDulcetLibrary(sent.response.body)
        return MyLibraryPage(sent.issueSeq, body.libraryClock, body.artistCount, body.albumCount, body.songCount, body.entities, body.showsEverything, body.publishesPlaylists, body.serverTotals)
    }

    override suspend fun setMembership(target: LibraryEntityRef, member: Boolean) {
        val parameter = when (target.kind) {
            LibraryEntityKind.Track -> "id"
            LibraryEntityKind.Album -> "albumId"
            LibraryEntityKind.Artist -> "artistId"
            LibraryEntityKind.Playlist -> "playlistId"
        }
        reader.sendChecked(if (member) "addToDulcetLibrary" else "removeFromDulcetLibrary", mapOf(parameter to target.rawId))
    }

    override suspend fun setShowsEverything(showsEverything: Boolean) {
        reader.sendChecked("setDulcetLibraryShows", mapOf("shows" to if (showsEverything) "everything" else "added"))
    }
}

/** The versions [name] is advertised at in a `getOpenSubsonicExtensions` answer; empty when absent. */
internal fun parseOpenSubsonicExtensionVersions(body: String, name: String): Set<Int> {
    val payload = parseLibraryEnvelope(body)?.payload ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
    val extensions = payload["openSubsonicExtensions"].toExtensionMapOrNull()
        ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
    return extensions[name].orEmpty()
}

// ---- Store ----------------------------------------------------------------------------------------

internal data class MyLibraryState(
    val advertised: Boolean?,
    val libraryClock: String?,
    val complete: Boolean,
    val readIssueSeq: Long,
    val readAtWall: Long?,
    val showsEverything: Boolean = false,
    val canChooseShows: Boolean = false,
    /** Null where the server has one list of playlists. */
    val playlistLibraries: PlaylistLibraries? = null,
)

internal data class MyLibraryMember(val kind: CacheItemKind, val rawId: String, val rank: Long)

/**
 * The read model of one account's library. Every write is ordered by issue sequence, so a slow read
 * never overwrites what a newer read or acknowledgement wrote; rows saying "not a member" are kept
 * only until a full read issued after them, so they cannot be undone by an older read.
 */
internal class MyLibraryStore(private val database: DulcetDatabase, private val cache: BoundSeenCache) {
    private val queries get() = database.myLibraryQueries
    private val serverId: String get() = cache.serverId

    fun state(): MyLibraryState? = queries.selectState(serverId).executeAsOneOrNull()?.let {
        MyLibraryState(
            it.advertised?.let { flag -> flag == 1L },
            it.library_clock,
            it.complete == 1L,
            it.read_issue_seq,
            it.read_at_wall,
            it.shows_everything == 1L,
            it.can_choose_shows == 1L,
            if (it.advertised == 1L && it.playlist_libraries == 1L) PlaylistLibraries(publishes = it.publishes_playlists == 1L) else null,
        )
    }

    /** [MyLibraryState.playlistLibraries], held between writes: every playlist row asks for it. */
    fun playlistLibraries(): PlaylistLibraries? =
        (heldPlaylistLibraries ?: PlaylistLibrariesHeld(state()?.playlistLibraries).also { heldPlaylistLibraries = it }).value

    private class PlaylistLibrariesHeld(val value: PlaylistLibraries?)

    private var heldPlaylistLibraries: PlaylistLibrariesHeld? = null

    fun setAdvertised(advertised: Boolean, canChooseShows: Boolean = false, playlistLibraries: Boolean = false) {
        database.transaction {
            queries.ensureState(serverId)
            queries.updateAdvertised(
                advertised = if (advertised) 1L else 0L,
                can_choose_shows = if (advertised && canChooseShows) 1L else 0L,
                playlist_libraries = if (advertised && playlistLibraries) 1L else 0L,
                server_id = serverId,
            )
        }
        heldPlaylistLibraries = null
    }

    fun setPublishesPlaylists(publishes: Boolean) {
        queries.updatePublishesPlaylists(if (publishes) 1L else 0L, serverId)
        heldPlaylistLibraries = null
    }

    fun setShowsEverything(showsEverything: Boolean) = database.transaction {
        queries.ensureState(serverId)
        queries.updateShowsEverything(if (showsEverything) 1L else 0L, serverId)
    }

    /** The server's membership of [target] as last read, and the issue of that read; null when unknown. */
    fun serverState(target: LibraryEntityRef): Pair<Int?, Long>? {
        if (target.kind == LibraryEntityKind.Playlist) {
            return cache.playlist(target.rawId)?.let { (if (it.record.inLibrary == true) 1 else 0) to it.row.issueSeq }
        }
        val row = queries.selectItem(serverId, target.kind.cacheKind.wireName, target.rawId).executeAsOneOrNull()
        if (row != null) return row.member.toInt() to row.issue_seq
        val state = state() ?: return null
        return if (state.complete) 0 to state.readIssueSeq else null
    }

    /** Membership as the device knows it, without pending changes; null when unknown. */
    fun isMember(kind: CacheItemKind, rawId: String): Boolean? {
        val row = queries.selectItem(serverId, kind.wireName, rawId).executeAsOneOrNull()
        if (row != null) return row.member == 1L
        return if (state()?.complete == true) false else null
    }

    fun members(): List<MyLibraryMember> = queries.selectMembers(serverId).executeAsList().map {
        MyLibraryMember(CacheItemKind.fromWireName(it.item_kind), it.raw_id, it.added_rank)
    }

    /** Adopt-on-echo for a membership change the server acknowledged (§16.20 rule 5). */
    fun adopt(target: LibraryEntityRef, member: Boolean, issueSeq: Long) = database.transaction {
        // Whose library a playlist is in stands on its own row, as `getPlaylists` says it.
        if (target.kind == LibraryEntityKind.Playlist) {
            database.seenCacheQueries.adoptPlaylistInLibrary(if (member) 1L else 0L, issueSeq, serverId, target.rawId)
        } else write(target.kind.cacheKind, target.rawId, member, issueSeq, insertIfAbsent = true)
    }

    /** The `dulcetInLibrary` flag of a live response. A "not a member" flag only updates a row the device has. */
    fun noteFlag(kind: CacheItemKind, rawId: String, member: Boolean, issueSeq: Long) = database.transaction {
        write(kind, rawId, member, issueSeq, insertIfAbsent = member)
    }

    private fun write(kind: CacheItemKind, rawId: String, member: Boolean, issueSeq: Long, insertIfAbsent: Boolean) {
        queries.ensureState(serverId)
        val row = queries.selectItem(serverId, kind.wireName, rawId).executeAsOneOrNull()
        if (row == null && !insertIfAbsent) return
        if (row != null && row.issue_seq >= issueSeq) return
        val rank = when {
            !member -> row?.added_rank ?: 0L
            row != null && row.member == 1L -> row.added_rank
            else -> takeRanks(1)
        }
        queries.upsertItem(serverId, kind.wireName, rawId, if (member) 1L else 0L, rank, issueSeq)
    }

    private fun takeRanks(count: Int): Long {
        val next = queries.selectState(serverId).executeAsOne().next_rank
        queries.updateNextRank(next + count, serverId)
        return next
    }

    /**
     * A full read: [listed] holds every member, per kind newest first, each with the issue of the
     * page that listed it; [firstIssueSeq] is the first page's. Members not listed, written by
     * anything issued before the read, are no longer members.
     */
    fun applyFull(
        listed: Map<CacheItemKind, List<Pair<String, Long>>>,
        firstIssueSeq: Long,
        libraryClock: String?,
        wall: Long,
        showsEverything: Boolean? = null,
    ) =
        database.transaction {
            queries.ensureState(serverId)
            writeListed(listed)
            val keep = listed.flatMap { (kind, items) -> items.map { kind.wireName to it.first } }.toSet()
            queries.selectMembersIssuedBefore(serverId, firstIssueSeq).executeAsList()
                .filter { (it.item_kind to it.raw_id) !in keep }
                .forEach { queries.demoteItem(firstIssueSeq, serverId, it.item_kind, it.raw_id) }
            queries.deleteNonMembers(serverId, firstIssueSeq)
            queries.updateRead(libraryClock, 1L, firstIssueSeq, wall, serverId)
            if (showsEverything != null) queries.updateShowsEverything(if (showsEverything) 1L else 0L, serverId)
        }

    /** An additions-only read the totals proved complete: [listed] are added; nothing is demoted. */
    fun applyAdditions(
        listed: Map<CacheItemKind, List<Pair<String, Long>>>,
        firstIssueSeq: Long,
        libraryClock: String?,
        wall: Long,
        showsEverything: Boolean? = null,
    ) =
        database.transaction {
            queries.ensureState(serverId)
            writeListed(listed)
            queries.updateRead(libraryClock, 1L, maxOf(firstIssueSeq, state()?.readIssueSeq ?: 0L), wall, serverId)
            if (showsEverything != null) queries.updateShowsEverything(if (showsEverything) 1L else 0L, serverId)
        }

    /**
     * Writes listed members, ranked by the server's newest-first order above every rank given so
     * far. A listing ranks a row its own page wrote (the flag of the same response) but never one a
     * later read or acknowledgement wrote.
     *
     * Each list is ordered within its kind only, and the wire carries no added time, so ranks are
     * aligned from the newest of each kind: the newest artist, album and song of one read share a
     * rank. Order across kinds — an album shown for its songs among albums added themselves — is
     * exact only for additions this device made or read in a later refresh (spec §29.9).
     */
    private fun writeListed(listed: Map<CacheItemKind, List<Pair<String, Long>>>) {
        val longest = listed.values.maxOfOrNull { it.size } ?: 0
        if (longest == 0) return
        val base = takeRanks(longest + 1)
        listed.forEach { (kind, items) ->
            items.forEachIndexed { index, (rawId, issueSeq) ->
                val row = queries.selectItem(serverId, kind.wireName, rawId).executeAsOneOrNull()
                if (row != null && row.issue_seq > issueSeq) return@forEachIndexed
                val rank = if (row != null && row.member == 1L && row.issue_seq < issueSeq && row.added_rank >= base) row.added_rank
                    else base + (longest - index)
                queries.upsertItem(serverId, kind.wireName, rawId, 1L, rank, maxOf(issueSeq, row?.issue_seq ?: 0L))
            }
        }
    }

    /** Every member id of [kind], without pending changes. */
    fun memberIds(kind: CacheItemKind): Set<String> = queries.selectMemberIds(serverId, kind.wireName).executeAsList().toSet()
}

// ---- Presentation ---------------------------------------------------------------------------------

internal data class MyLibraryAlbum(
    val record: CacheAlbumRecord,
    val explicitlyAdded: Boolean,
    val memberSongCount: Int,
    val pending: Boolean,
    val rank: Long,
    /** Shown only because songs of it are downloaded on this device: not a member on the server. */
    val deviceOnly: Boolean = false,
)

internal data class MyLibraryArtist(
    val record: CacheArtistRecord,
    val explicitlyAdded: Boolean,
    val pending: Boolean,
    val rank: Long,
    /** Shown only for downloaded music on this device. */
    val deviceOnly: Boolean = false,
)

/** [deviceOnly]: downloaded on this device and not a member on the server. */
internal data class MyLibrarySong(val record: CacheTrackRecord, val pending: Boolean, val rank: Long, val deviceOnly: Boolean = false)

/**
 * The rank of music shown only because it is downloaded: below every member, because the device
 * keeps no time for a download that could be compared with a member's rank (spec §29.9).
 */
internal const val MY_LIBRARY_DEVICE_RANK: Long = Long.MIN_VALUE / 2

/** Where the device's copy of the library stands. */
internal enum class MyLibrarySyncState { Never, Syncing, Current, Cached, Offline, Failed }

internal data class MyLibrarySnapshot(
    val availability: MyLibraryAvailability,
    val syncState: MyLibrarySyncState,
    val lastError: DomainError?,
    val lastReadAtWall: Long?,
    val albums: List<MyLibraryAlbum>,
    val artists: List<MyLibraryArtist>,
    val songs: List<MyLibrarySong>,
    /** Effective explicit members (pending changes applied), by kind. */
    val memberIds: Map<CacheItemKind, Set<String>>,
    /** Albums with at least one effective member song. */
    val albumsWithMemberSongs: Set<String>,
    /** Cached tracks belonging to an effective member album. */
    val tracksOfMemberAlbums: Set<String> = emptySet(),
    /** True when the device has a complete read, so absence means "not a member". */
    val complete: Boolean,
    /** Effective member songs of each album, before any sort or filter: music only downloaded here is not counted. */
    val memberSongCounts: Map<String, Int> = emptyMap(),
    /** True when the account chose Library to show everything on the server (`dulcetLibrary` v2). */
    val showsEverything: Boolean = false,
    /** True when the server advertises `dulcetLibrary` v2, so the person can choose what Library shows. */
    val canChooseShows: Boolean = false,
    val playlistLibraries: PlaylistLibraries? = null,
    /** What the server last said it holds; null from a server that does not say, and before the first answer. */
    val serverTotals: ServerLibraryTotals? = null,
) {
    /**
     * The albums to say an artist has. The server's count is of its whole discography; offline, or
     * for an artist shown only for downloaded music, "N albums" is what this device holds under that
     * artist (round 5: an artist with one album on the device said 8).
     */
    fun albumCountFor(artist: MyLibraryArtist): Int? =
        if (syncState == MyLibrarySyncState.Offline || artist.deviceOnly) {
            albums.count { album -> album.record.credits.any { it.artistRawId == artist.record.rawId } }
        } else artist.record.albumCount

    fun membership(kind: CacheItemKind, rawId: String, albumRawId: String? = null): MyLibraryMembership = when {
        // A playlist's own row says whose library it is in ([LibraryItem.Playlist.inMyLibrary]).
        availability != MyLibraryAvailability.Available || kind == CacheItemKind.Playlist -> MyLibraryMembership.Unknown
        rawId in memberIds[kind].orEmpty() -> MyLibraryMembership.Added
        kind == CacheItemKind.Track && (
            rawId in tracksOfMemberAlbums ||
                (albumRawId != null && albumRawId in memberIds[CacheItemKind.Album].orEmpty())
            ) -> MyLibraryMembership.Added
        kind == CacheItemKind.Album && rawId in albumsWithMemberSongs -> MyLibraryMembership.Partial
        complete -> MyLibraryMembership.NotAdded
        else -> MyLibraryMembership.Unknown
    }

    fun trackHasOnlyAlbumMembership(rawId: String, albumRawId: String?): Boolean {
        if (availability != MyLibraryAvailability.Available || rawId in memberIds[CacheItemKind.Track].orEmpty()) return false
        return rawId in tracksOfMemberAlbums ||
            (albumRawId != null && albumRawId in memberIds[CacheItemKind.Album].orEmpty())
    }
}

internal sealed interface MyLibraryRefreshOutcome {
    /** The server does not advertise `dulcetLibrary`: nothing was read and My Library is not offered. */
    data object Unavailable : MyLibraryRefreshOutcome

    /** The library clock is the one the device holds: nothing changed. */
    data object Unchanged : MyLibraryRefreshOutcome

    /** Only additions; the totals proved nothing was removed. */
    data class Incremental(val added: Int) : MyLibraryRefreshOutcome

    /** Every member was read again. [stable] is false when the library kept changing across every attempt. */
    data class Full(val members: Int, val stable: Boolean) : MyLibraryRefreshOutcome

    data class Failed(val error: DomainError) : MyLibraryRefreshOutcome
}

/**
 * My Library for one reader session. Confined to the reader's thread like everything the session
 * holds; listeners are called there, and nothing thrown leaves an entry point except a refresh's
 * failure of the device's own database, which [refresh] reports as [MyLibraryRefreshOutcome.Failed]
 * with no server error — never a Kotlin exception to the boundary (TRAPS 17).
 */
internal class MyLibrary(
    private val reader: LibraryReader,
    private val store: MyLibraryStore,
    private val favourites: LibraryFavourites,
    private val outbox: MutationOutbox,
    private val transport: MyLibraryTransport = OpenSubsonicMyLibraryTransport(reader),
    private val config: MyLibraryConfig = MyLibraryConfig(),
) : MembershipDelivery {
    private val lock = Mutex()
    private val listeners = mutableListOf<() -> Unit>()
    private var detectedThisConnection = false
    private var refreshRequested = false
    private var syncing = false
    private var lastError: DomainError? = null
    private var serverTotals: ServerLibraryTotals? = null
    private var refreshedThisSession = false
    private var publishedOnline = true

    init {
        favourites.membershipDelivery = this
        reader.playlistLibraries = { guarded(null) { store.playlistLibraries() } }
        if (availability() == MyLibraryAvailability.Available) installSink()
        // Outcomes, not change listeners: the session's change-listener count stays the searches'
        // and windows' own (a closed search must leave it at zero).
        favourites.addOutcomeListener { outcome -> if (outcome.field == MutationField.InLibrary) changed() }
        reader.addVisibleSurface {
            // Revalidate an offered library, or retry detection a shell requested but which never
            // obtained an answer (offline or failed). An account not asked for, or known to lack
            // the extension, costs no discovery request here.
            if (reader.online) {
                detectedThisConnection = false
                when (availability()) {
                    MyLibraryAvailability.Available -> launchRefresh()
                    MyLibraryAvailability.Unknown -> if (refreshRequested) launchRefresh()
                    MyLibraryAvailability.Unavailable -> Unit
                }
            } else if (publishedOnline) {
                // Gone offline: republish once, so every row's playability and the status say so.
                // A download change while offline notifies through the reader's local-collections hook.
                publishedOnline = false
                changed()
            }
            publishedOnline = reader.online
        }
    }

    // ---- MembershipDelivery -----------------------------------------------------------------------

    override fun availability(): MyLibraryAvailability = guarded(MyLibraryAvailability.Unknown) {
        when (store.state()?.advertised) {
            true -> MyLibraryAvailability.Available
            false -> MyLibraryAvailability.Unavailable
            null -> MyLibraryAvailability.Unknown
        }
    }

    override suspend fun setMembership(target: LibraryEntityRef, member: Boolean) = transport.setMembership(target, member)

    // ---- Entry points -----------------------------------------------------------------------------

    fun addChangeListener(listener: () -> Unit) {
        reader.checkConfined()
        listeners += listener
    }

    fun removeChangeListener(listener: () -> Unit) {
        reader.checkConfined()
        listeners.removeAll { it === listener }
    }

    /** Adds [target]. Shown at once; sent when online, else on reconnect. */
    fun add(target: LibraryEntityRef): MutationRecord {
        reader.checkConfined()
        return favourites.setInLibrary(target, true).also { changed() }
    }

    /**
     * Removes [target]. An album also takes its member songs out, so an album shown because of
     * its songs leaves My Library when the person removes it. A track whose membership comes only
     * from its album removes that album; an explicit track member keeps its own remove operation.
     */
    fun remove(target: LibraryEntityRef, albumRawId: String? = null): MutationRecord {
        reader.checkConfined()
        if (target.kind == LibraryEntityKind.Album) {
            val snapshot = snapshot(MyLibrarySort.RecentlyAdded)
            snapshot.memberIds[CacheItemKind.Track].orEmpty()
                .filter { trackId -> guarded(null) { reader.cache.track(trackId)?.record?.albumRawId } == target.rawId }
                .forEach { favourites.setInLibrary(LibraryEntityRef(LibraryEntityKind.Track, it), false) }
            changed()
            if (snapshot.memberIds[CacheItemKind.Album].orEmpty().contains(target.rawId).not() &&
                snapshot.membership(CacheItemKind.Album, target.rawId) != MyLibraryMembership.Unknown
            ) {
                return MutationRecord.Unchanged
            }
        } else if (target.kind == LibraryEntityKind.Track) {
            val snapshot = snapshot(MyLibrarySort.RecentlyAdded)
            val albumId = albumRawId ?: guarded(null) { reader.cache.track(target.rawId)?.record?.albumRawId }
            if (albumId != null && snapshot.trackHasOnlyAlbumMembership(target.rawId, albumId)) {
                return remove(LibraryEntityRef(LibraryEntityKind.Album, albumId))
            }
        }
        return favourites.setInLibrary(target, false).also { changed() }
    }

    fun membership(target: LibraryEntityRef, albumRawId: String? = null): MyLibraryMembership {
        reader.checkConfined()
        return snapshot(MyLibrarySort.RecentlyAdded).membership(target.kind.cacheKind, target.rawId, albumRawId)
    }

    /**
     * Detects the extension if this connection has not, then brings the device's library up to the
     * server's. One runs at a time; a call made while one runs waits for it and runs again.
     */
    suspend fun refresh(): MyLibraryRefreshOutcome {
        reader.checkConfined()
        refreshRequested = true
        return lock.withLock {
            syncing = true
            changed()
            val outcome = try {
                refreshLocked()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: LibraryRequestFailure) {
                MyLibraryRefreshOutcome.Failed(failure.error)
            } catch (failure: Throwable) {
                reader.uncaughtFailures += failure
                MyLibraryRefreshOutcome.Failed(DomainError.Protocol.MalformedEnvelope)
            } finally {
                syncing = false
            }
            lastError = (outcome as? MyLibraryRefreshOutcome.Failed)?.error
            refreshedThisSession = refreshedThisSession || outcome !is MyLibraryRefreshOutcome.Failed
            changed()
            if (outcome !is MyLibraryRefreshOutcome.Failed) reader.scope.launch { guardedSuspend { readArtistPictures() } }
            outcome
        }
    }

    private val picturesAskedFor = mutableSetOf<String>()

    /**
     * An artist who is here only for a song or an album is known by the name in its credits, which carry
     * no picture. One `getArtists` answers for all of them, and each is asked for once.
     */
    private suspend fun readArtistPictures() {
        if (!reader.online || availability() != MyLibraryAvailability.Available) return
        val missing = snapshot(MyLibrarySort.RecentlyAdded).artists.filter { it.record.artworkKey == null }
            .mapTo(mutableSetOf()) { it.record.rawId }.apply { removeAll(picturesAskedFor) }
        if (missing.isEmpty()) return
        picturesAskedFor += missing
        val sent = try {
            reader.sendChecked("getArtists", emptyMap())
        } catch (_: LibraryRequestFailure) {
            // Another refresh asks again.
            picturesAskedFor -= missing
            return
        }
        val artists = parseReaderArtists(sent.response.body).filter { it.rawId in missing }
        reader.cache.writeEntities(CacheWriteStamp(sent.issueSeq, reader.cache.now(), null), CacheEntitySource.ListPage, CacheEntities(artists = artists))
        if (artists.any { it.artworkKey != null }) changed()
    }

    /**
     * Sets whether this account's Library shows everything on the server (`dulcetLibrary` v2).
     * Sends to the server, stores on success and publishes; answers false when it could not be
     * sent (offline, server without v2, or request failure). Never queued offline.
     */
    suspend fun setShowsEverything(value: Boolean): Boolean {
        reader.checkConfined()
        return lock.withLock {
            try {
                if (!reader.canSend) return@withLock false
                if (availability() != MyLibraryAvailability.Available || store.state()?.canChooseShows != true) {
                    return@withLock false
                }
                transport.setShowsEverything(value)
                store.setShowsEverything(value)
                changed()
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LibraryRequestFailure) {
                false
            } catch (failure: Throwable) {
                reader.uncaughtFailures += failure
                false
            }
        }
    }

    /** What the shells draw: every list sorted by [sort], and every item's membership. */
    fun snapshot(sort: MyLibrarySort): MyLibrarySnapshot {
        reader.checkConfined()
        return guarded(null) { buildSnapshot(sort) } ?: MyLibrarySnapshot(
            availability(), MyLibrarySyncState.Failed, lastError, null, emptyList(), emptyList(), emptyList(), emptyMap(), emptySet(), emptySet(), false,
        )
    }

    private var searchable: MyLibrarySearchable? = null

    /**
     * What a search of My Library may find, or null when the server offers none: then the ordinary
     * search answers. It is what was added or downloaded, whatever the Library's lists are set to show,
     * and the songs of every added album. Kept until something changes.
     */
    fun searchable(): MyLibrarySearchable? {
        reader.checkConfined()
        val state = store.state()
        if (availability() != MyLibraryAvailability.Available) return null
        return (searchable ?: buildSearchable().also { searchable = it }).copy(
            complete = state?.complete == true,
            error = lastError.takeIf { state?.complete != true && !syncing },
        )
    }

    private fun buildSearchable(): MyLibrarySearchable {
        val cache = reader.cache
        val members = mutableSetOf<Pair<CacheItemKind, String>>()
        store.members().forEach { members += it.kind to it.rawId }
        outbox.all().filter { it.field == MutationField.InLibrary }.forEach { change ->
            val key = change.target.kind.cacheKind to change.target.rawId
            if (change.value == 1) members += key else members -= key
        }
        fun ids(kind: CacheItemKind) = members.filter { it.first == kind }.mapTo(mutableSetOf()) { it.second }
        val artists = ids(CacheItemKind.Artist)
        val albums = ids(CacheItemKind.Album)
        val addedAlbums = albums.toSet()
        val songs = ids(CacheItemKind.Track)
        songs += guarded(DownloadedTrackSets.Empty) { reader.downloads.trackSets(cache.serverId) }.downloaded
        songs.forEach { id ->
            val record = cache.track(id)?.record ?: return@forEach
            record.albumRawId?.let(albums::add)
            record.credits.mapNotNullTo(artists) { it.artistRawId }
        }
        albums.forEach { id -> cache.album(id)?.record?.credits?.mapNotNullTo(artists) { it.artistRawId } }
        addedAlbums.forEach { songs += cache.trackIdsForAlbum(it) }
        return MyLibrarySearchable(artists, albums, songs, addedAlbums)
    }

    // ---- Internals --------------------------------------------------------------------------------

    private suspend fun refreshLocked(): MyLibraryRefreshOutcome {
        if (!detectedThisConnection) {
            val version = dulcetLibraryVersionIn(transport.advertisedVersions())
            val advertised = version != null
            val canChooseShows = (version ?: 0) >= 2
            val before = availability()
            val playlistsBefore = store.playlistLibraries()
            store.setAdvertised(advertised, canChooseShows, playlistLibraries = (version ?: 0) >= DULCET_LIBRARY_PLAYLISTS_VERSION)
            // The rows held were read before the server said whose they are and what may be done with them.
            if ((playlistsBefore == null) != (store.playlistLibraries() == null)) playlistsChanged()
            detectedThisConnection = true
            if (advertised) installSink() else reader.cache.membershipSink = null
            if (before != availability() && reader.canSend) {
                // Resolve waiting changes after a definitive answer: send if offered, otherwise
                // refuse with CapabilityUnsupported, including when the server withdrew support.
                reader.scope.launch { guardedSuspend { favourites.flush() } }
            }
        }
        if (availability() != MyLibraryAvailability.Available) return MyLibraryRefreshOutcome.Unavailable
        val state = store.state()
        val probe = transport.page(0, 1, null)
        writePage(probe)
        probe.showsEverything?.let { store.setShowsEverything(it) }
        store.playlistLibraries()?.let { held ->
            if (held.publishes != probe.publishesPlaylists) store.setPublishesPlaylists(probe.publishesPlaylists)
            // The clock moves for a playlist kept elsewhere, or taken off the server, as for a song.
            if (held.publishes != probe.publishesPlaylists || state?.libraryClock != probe.libraryClock) playlistsChanged()
        }
        if (state?.complete == true && state.libraryClock != null && probe.libraryClock == state.libraryClock) {
            return MyLibraryRefreshOutcome.Unchanged
        }
        if (state?.complete == true && state.libraryClock != null) {
            additions(state.libraryClock)?.let { return it }
        }
        return full()
    }

    /** A `since` read of additions, accepted only when the totals prove nothing was removed; else null. */
    private suspend fun additions(heldClock: String): MyLibraryRefreshOutcome? {
        val heldMillis = parseIsoInstantMillis(heldClock) ?: return null
        val read = readAll(sinceEpochMillis = heldMillis - config.sinceSlackMillis) ?: return null
        val (pages, listed) = read
        val last = pages.last().witness
        val held = mapOf(
            CacheItemKind.Artist to store.memberIds(CacheItemKind.Artist),
            CacheItemKind.Album to store.memberIds(CacheItemKind.Album),
            CacheItemKind.Track to store.memberIds(CacheItemKind.Track),
        )
        fun union(kind: CacheItemKind) = (held[kind].orEmpty() + listed[kind].orEmpty().map { it.first }).size
        // N ⊆ held ∪ added-since and N ⊇ added-since; equal sizes make them equal (§29.9).
        if (union(CacheItemKind.Artist) != last.artistCount ||
            union(CacheItemKind.Album) != last.albumCount ||
            union(CacheItemKind.Track) != last.songCount
        ) {
            return null
        }
        store.applyAdditions(listed, pages.first().issueSeq, last.libraryClock, reader.cache.now(), last.showsEverything)
        return MyLibraryRefreshOutcome.Incremental(listed.values.sumOf { it.size })
    }

    private suspend fun full(): MyLibraryRefreshOutcome {
        var attempt = 0
        while (true) {
            attempt += 1
            val read = readAll(sinceEpochMillis = null)
            if (read != null) {
                val (pages, listed) = read
                val last = pages.last().witness
                store.applyFull(listed, pages.first().issueSeq, last.libraryClock, reader.cache.now(), last.showsEverything)
                return MyLibraryRefreshOutcome.Full(listed.values.sumOf { it.size }, stable = true)
            }
            if (attempt >= config.maxFullAttempts) {
                // The library kept changing under every read: keep what the device has, mark the
                // read incomplete so the next refresh reads again, and say so.
                return MyLibraryRefreshOutcome.Full(store.members().size, stable = false)
            }
        }
    }

    /**
     * Pages until every kind's list ends. Null when the witness moved between the first and last
     * page — the read was not one state — so the caller must not treat it as complete.
     */
    private suspend fun readAll(sinceEpochMillis: Long?): Pair<List<MyLibraryPage>, Map<CacheItemKind, List<Pair<String, Long>>>>? {
        val pages = mutableListOf<MyLibraryPage>()
        val listed = mapOf<CacheItemKind, MutableList<Pair<String, Long>>>(
            CacheItemKind.Artist to mutableListOf(), CacheItemKind.Album to mutableListOf(), CacheItemKind.Track to mutableListOf(),
        )
        val seen = mutableSetOf<Pair<CacheItemKind, String>>()
        var offset = 0
        while (true) {
            val page = transport.page(offset, config.pageSize, sinceEpochMillis)
            writePage(page)
            pages += page
            fun take(kind: CacheItemKind, ids: List<String>) = ids.forEach { id ->
                if (seen.add(kind to id)) listed.getValue(kind) += id to page.issueSeq
            }
            take(CacheItemKind.Artist, page.entities.artists.map { it.rawId })
            take(CacheItemKind.Album, page.entities.albums.map { it.rawId })
            take(CacheItemKind.Track, page.entities.tracks.map { it.rawId })
            val more = page.entities.artists.size >= config.pageSize ||
                page.entities.albums.size >= config.pageSize ||
                page.entities.tracks.size >= config.pageSize
            if (!more) break
            offset += config.pageSize
            if (pages.size > config.maxPages) throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
        }
        if (pages.first().witness != pages.last().witness) return null
        return pages to listed
    }

    private fun writePage(page: MyLibraryPage) {
        serverTotals = page.serverTotals
        reader.cache.writeEntities(CacheWriteStamp(page.issueSeq, reader.cache.now(), null), CacheEntitySource.ListPage, page.entities)
    }

    private var publishedAlbumTrackIds = emptySet<String>()

    private fun installSink() {
        reader.cache.membershipSink = { kind, rawId, member, issueSeq, albumRawId ->
            if (kind != CacheItemKind.Playlist && kind != CacheItemKind.Genre) {
                val before = store.isMember(kind, rawId)
                store.noteFlag(kind, rawId, member, issueSeq)
                if (before != member) {
                    scheduleChanged()
                } else if (kind == CacheItemKind.Track && rawId !in publishedAlbumTrackIds && albumRawId != null) {
                    if (store.isMember(CacheItemKind.Album, albumRawId) == true ||
                        outbox.pendingFor(LibraryEntityRef(LibraryEntityKind.Album, albumRawId), MutationField.InLibrary)?.value == 1
                    ) {
                        scheduleChanged()
                    }
                }
            }
        }
    }

    private var changeScheduled = false

    /** A flag changed inside a cache write's transaction: tell listeners once it has committed. */
    private fun scheduleChanged() {
        if (changeScheduled) return
        changeScheduled = true
        reader.scope.launch {
            changeScheduled = false
            changed()
        }
    }

    /** Shows every list of playlists again, and reads the server's once more if this device has it. */
    private fun playlistsChanged() {
        guarded(Unit) { reader.republishPlaylists(emptySet()) }
        if (!reader.canSend || reader.cache.listState(canonicalListKey("getPlaylists", emptyMap())) == null) return
        reader.scope.launch { guardedSuspend { reader.rereadList(LibraryQuery.Playlists) } }
    }

    private fun launchRefresh() {
        reader.scope.launch { guardedSuspend { refresh() } }
    }

    internal fun preferencesChanged() {
        reader.checkConfined()
        changed()
    }

    private fun changed() {
        searchable = null
        listeners.toList().forEach { listener -> guarded(Unit) { listener() } }
    }

    private fun buildSnapshot(sort: MyLibrarySort): MyLibrarySnapshot {
        val availability = availability()
        val state = store.state()
        val ranks = mutableMapOf<Pair<CacheItemKind, String>, Long>()
        store.members().forEach { ranks[it.kind to it.rawId] = it.rank }
        val pendingKeys = mutableSetOf<Pair<CacheItemKind, String>>()
        outbox.all().filter { it.field == MutationField.InLibrary }.forEach { change ->
            val key = change.target.kind.cacheKind to change.target.rawId
            pendingKeys += key
            if (change.value == 1) ranks[key] = Long.MAX_VALUE else ranks.remove(key)
        }
        val members = ranks.keys.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
        val cache = reader.cache

        val memberSongs = members[CacheItemKind.Track].orEmpty().mapNotNull { id ->
            val record = cache.track(id)?.record ?: return@mapNotNull null
            MyLibrarySong(record, (CacheItemKind.Track to id) in pendingKeys, ranks.getValue(CacheItemKind.Track to id))
        }
        // Downloaded music is the person's own on this device (CORPUS §5c): it joins every list here,
        // online and offline, without a server write (spec §28, 2026-11-26). Its pinned metadata is
        // always cached (§16.14), so these rows paint with no network.
        val memberSongIds = members[CacheItemKind.Track].orEmpty()
        // One read of the downloads per snapshot, shared by every row: the device-only songs and
        // each song's playability need the same pass over the download table.
        val downloads = guarded(DownloadedTrackSets.Empty) { reader.downloads.trackSets(cache.serverId) }
        val deviceSongs = downloads.downloaded
            .filter { it !in memberSongIds }
            .mapNotNull { id -> cache.track(id)?.record?.let { MyLibrarySong(it, pending = false, rank = MY_LIBRARY_DEVICE_RANK, deviceOnly = true) } }
        val songs = memberSongs + deviceSongs
        val memberSongsByAlbum = memberSongs.filter { it.record.albumRawId != null }.groupBy { it.record.albumRawId!! }
        val songsByAlbum = songs.filter { it.record.albumRawId != null }.groupBy { it.record.albumRawId!! }
        val memberTrackAlbums = members[CacheItemKind.Track].orEmpty().mapNotNullTo(mutableSetOf()) { cache.track(it)?.record?.albumRawId }
        val tracksOfMemberAlbums = buildSet {
            members[CacheItemKind.Album].orEmpty().forEach { albumId ->
                addAll(cache.trackIdsForAlbum(albumId))
            }
        }
        publishedAlbumTrackIds = tracksOfMemberAlbums

        val albumIds = members[CacheItemKind.Album].orEmpty() + songsByAlbum.keys
        val albums = albumIds.mapNotNull { id ->
            val explicit = id in members[CacheItemKind.Album].orEmpty()
            val record = cache.album(id)?.record ?: songsByAlbum[id]?.first()?.record?.let { song ->
                CacheAlbumRecord(rawId = id, title = song.albumTitle ?: return@let null, credits = song.credits, artworkKey = song.artworkKey)
            } ?: return@mapNotNull null
            val albumMemberSongs = memberSongsByAlbum[id].orEmpty()
            val deviceOnly = !explicit && albumMemberSongs.isEmpty()
            val rank = when {
                deviceOnly -> MY_LIBRARY_DEVICE_RANK
                else -> maxOf(if (explicit) ranks.getValue(CacheItemKind.Album to id) else Long.MIN_VALUE, albumMemberSongs.maxOfOrNull { it.rank } ?: Long.MIN_VALUE)
            }
            MyLibraryAlbum(record, explicit, albumMemberSongs.size, (CacheItemKind.Album to id) in pendingKeys || albumMemberSongs.any { it.pending }, rank, deviceOnly)
        }

        val artistRanks = mutableMapOf<String, Long>()
        val artistPending = mutableSetOf<String>()
        val artistsFromMembers = mutableSetOf<String>()
        fun contribute(artistId: String?, rank: Long, pending: Boolean, deviceOnly: Boolean) {
            if (artistId == null) return
            artistRanks[artistId] = maxOf(artistRanks[artistId] ?: Long.MIN_VALUE, rank)
            if (pending) artistPending += artistId
            if (!deviceOnly) artistsFromMembers += artistId
        }
        members[CacheItemKind.Artist].orEmpty().forEach { contribute(it, ranks.getValue(CacheItemKind.Artist to it), (CacheItemKind.Artist to it) in pendingKeys, false) }
        albums.forEach { album -> album.record.credits.forEach { contribute(it.artistRawId, album.rank, album.pending, album.deviceOnly) } }
        songs.forEach { song -> song.record.credits.forEach { contribute(it.artistRawId, song.rank, song.pending, song.deviceOnly) } }
        val artists = artistRanks.mapNotNull { (id, rank) ->
            val record = cache.artist(id)?.record ?: run {
                val name = (albums.flatMap { it.record.credits } + songs.flatMap { it.record.credits })
                    .firstOrNull { it.artistRawId == id }?.name ?: return@mapNotNull null
                CacheArtistRecord(rawId = id, name = name)
            }
            MyLibraryArtist(record, id in members[CacheItemKind.Artist].orEmpty(), id in artistPending, rank, deviceOnly = id !in artistsFromMembers)
        }

        val syncState = when {
            syncing -> MyLibrarySyncState.Syncing
            // Offline is not a failure: the lists are the device's, and the shells say "You're
            // offline" rather than "Couldn't refresh" (§16.14).
            !reader.online -> MyLibrarySyncState.Offline
            lastError != null -> MyLibrarySyncState.Failed
            state?.complete != true -> MyLibrarySyncState.Never
            refreshedThisSession -> MyLibrarySyncState.Current
            else -> MyLibrarySyncState.Cached
        }
        return MyLibrarySnapshot(
            availability = availability,
            syncState = syncState,
            lastError = if (syncState == MyLibrarySyncState.Offline) null else lastError,
            lastReadAtWall = state?.readAtWall,
            albums = ordered(sort, albums.sortedWith(order(sort, { it.rank }, { it.record.title }, { it.record.rawId }, stripArticles = true)), "myLibrary.albums", { it.record.rawId }, { it.rank }) { entry ->
                val r = entry.record
                LibraryItem.Album(r.rawId, r.title, r.credits.firstOrNull()?.name, r.credits.firstOrNull()?.artistRawId, r.year, r.genre, r.durationMilliseconds, r.songCount, r.artworkKey, r.userState.starred, r.userState.userRating, r.userState.playCount, false, r.releaseTypes, r.originalReleaseDate, discographyGroup(r.releaseTypes), r.releaseDate)
            },
            artists = ordered(sort, artists.sortedWith(order(sort, { it.rank }, { it.record.name }, { it.record.rawId }, stripArticles = true)), "myLibrary.artists", { it.record.rawId }, { it.rank }) { entry ->
                val r = entry.record
                LibraryItem.Artist(r.rawId, r.name, r.albumCount, r.artworkKey, r.userState.starred, r.userState.userRating)
            },
            songs = ordered(sort, songs.sortedWith(order(sort, { it.rank }, { it.record.title }, { it.record.rawId }, stripArticles = false)), "myLibrary.songs", { it.record.rawId }, { it.rank }) { entry ->
                val r = entry.record
                LibraryItem.Track(r.rawId, r.title, r.albumRawId, r.albumTitle, r.credits.firstOrNull()?.name, r.credits.firstOrNull()?.artistRawId, r.discNumber, r.trackNumber, r.durationMilliseconds, r.sourceContainer, r.artworkKey, r.userState.starred, r.userState.userRating, r.userState.playCount, reader.trackPlayability(r.rawId, downloads.local), false, atmos = r.atmos,
                trackGainDb = r.trackGainDb, trackPeak = r.trackPeak, genre = r.genre, played = r.userState.played)
            },
            memberIds = members,
            albumsWithMemberSongs = memberTrackAlbums,
            tracksOfMemberAlbums = tracksOfMemberAlbums,
            memberSongCounts = memberSongsByAlbum.mapValues { it.value.size },
            complete = state?.complete == true,
            showsEverything = availability == MyLibraryAvailability.Available && state?.canChooseShows == true && state.showsEverything,
            canChooseShows = availability == MyLibraryAvailability.Available && state?.canChooseShows == true,
            playlistLibraries = state?.playlistLibraries,
            serverTotals = serverTotals.takeIf { availability == MyLibraryAvailability.Available },
        )
    }

    /** Recently Added is newest first whatever order and filter were chosen on the pages of one kind. */
    private fun <T> ordered(
        sort: MyLibrarySort, items: List<T>, category: String, id: (T) -> String, rank: (T) -> Long, item: (T) -> LibraryItem,
    ): List<T> = if (sort == MyLibrarySort.RecentlyAdded) items else reader.applyMyLibraryCategory(items, category, id, rank, item = item)

    private fun <T> order(sort: MyLibrarySort, rank: (T) -> Long, name: (T) -> String, id: (T) -> String, stripArticles: Boolean): Comparator<T> = when (sort) {
        MyLibrarySort.RecentlyAdded -> compareByDescending<T> { rank(it) }.thenBy { id(it) }
        MyLibrarySort.Alphabetical -> compareBy<T> { catalogSortKey(name(it), stripArticles = stripArticles) }.thenBy { id(it) }
    }

    private inline fun <T> guarded(fallback: T, block: () -> T): T = try {
        block()
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: Throwable) {
        fallback
    }

    private suspend inline fun guardedSuspend(block: () -> Unit) {
        try {
            block()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            reader.uncaughtFailures += failure
        }
    }
}

/** The items a search of My Library may find ([MyLibrary.searchable]). */
internal data class MyLibrarySearchable(
    val artists: Set<String>,
    val albums: Set<String>,
    val songs: Set<String>,
    /** Added whole: a song read since then belongs through its album. */
    val addedAlbums: Set<String>,
    /** The device has read the whole library, so what is not found is not in it. */
    val complete: Boolean = false,
    /** Why it has not, when the read failed. */
    val error: DomainError? = null,
) {
    fun holds(type: SearchResultType, rawId: String, albumRawId: String?): Boolean = when (type) {
        SearchResultType.Artist -> rawId in artists
        SearchResultType.Album -> rawId in albums
        SearchResultType.Track -> rawId in songs || (albumRawId != null && albumRawId in addedAlbums)
    }
}

internal data class MyLibraryConfig(
    val pageSize: Int = 500,
    val maxFullAttempts: Int = 3,
    /** How far before the held clock a `since` read starts; the totals check makes any value safe. */
    val sinceSlackMillis: Long = 60_000,
    /** A library this many pages deep is not one; the read stops rather than paging for ever. */
    val maxPages: Int = 2_000,
)

/** Where a My Library change is sent, and whether it can be (spec §29.9). */
internal interface MembershipDelivery {
    fun availability(): MyLibraryAvailability
    suspend fun setMembership(target: LibraryEntityRef, member: Boolean)
}

/**
 * Epoch milliseconds of an ISO-8601 UTC instant as the server writes `changed`
 * (`2026-10-12T18:04:11.532Z`), or null when it is not one. Used only to start a `since` read;
 * the clock itself is compared for equality, never ordered.
 */
internal fun parseIsoInstantMillis(value: String): Long? {
    val match = Regex("""^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,9}))?Z$""").matchEntire(value) ?: return null
    val (y, mo, d, h, mi, s, frac) = match.destructured
    val year = y.toInt()
    val month = mo.toInt()
    val day = d.toInt()
    if (month !in 1..12 || day !in 1..31) return null
    // Days from civil (Howard Hinnant's algorithm).
    val yy = if (month <= 2) year - 1 else year
    val era = (if (yy >= 0) yy else yy - 399) / 400
    val yoe = yy - era * 400
    val mp = (month + 9) % 12
    val doy = (153 * mp + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    val days = era.toLong() * 146097 + doe - 719468
    val millis = frac.padEnd(3, '0').take(3).ifEmpty { "0" }.toLong()
    return ((days * 24 + h.toLong()) * 60 + mi.toLong()) * 60_000 + s.toLong() * 1_000 + millis
}
