package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * My Library on a server that advertises the OpenSubsonic extension `dulcetLibrary` (spec §29.9,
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
 * clock compared for equality only. A scan moves it only for a person whose library rows it had to
 * rewrite, not for songs it brings to an added album. Offset paging is not a snapshot: a full read is
 * accepted only when the clock and the totals are the same on its first and last page. `lastScan`
 * never covers user state, and nothing here reads it.
 */
internal const val DULCET_LIBRARY_EXTENSION = "dulcetLibrary"
internal const val DULCET_IN_LIBRARY_ATTRIBUTE = "dulcetInLibrary"
private val DULCET_LIBRARY_IMPLEMENTED_VERSIONS = setOf(1, 2, 3, 4)

/** From this version on, an added album's songs are among the library's songs, and one of them can leave alone. */
private const val DULCET_LIBRARY_ALBUM_SONGS_VERSION = 3

/** From this version on, playlists are in My Library and in the Server Library as songs are. */
private const val DULCET_LIBRARY_PLAYLISTS_VERSION = 4

/** Between the server's `changed` and the figures over the library's songs in a stored clock ([MyLibraryPage.libraryClock]). */
private const val SONGS_IN_CLOCK = " songs="

/** Whether a stored library clock is of a read that listed the songs of added albums (version 3). */
internal fun libraryClockCoversAlbumSongs(clock: String?): Boolean = clock?.contains(SONGS_IN_CLOCK) == true

/**
 * [clock] once the server started a new history: equal to no clock it can send and no moment to ask
 * additions from, so the next refresh reads the whole library. The songs it covers stay named, so
 * downloads are judged by the last complete read until that one ends.
 */
internal fun libraryClockOfAnEarlierServer(clock: String?): String? =
    clock?.let { if (SONGS_IN_CLOCK in it) SONGS_IN_CLOCK + it.substringAfter(SONGS_IN_CLOCK) else "" }

/**
 * Whether [songs] are the songs the complete read behind [clock] named; true for a read before version 3,
 * which names none. What the device holds can drift from that read in between: a list or an album page
 * says otherwise, or a change made here was saved.
 */
internal fun libraryClockNamesSongs(clock: String?, songs: () -> Set<String>): Boolean =
    clock == null || !libraryClockCoversAlbumSongs(clock) || clock.substringAfterLast(':') == librarySongSet(songs())

/**
 * `songSet` of `dulcetLibrary` version 3 over [ids], in any order: the 64-bit FNV-1a hash of each
 * id's UTF-8 bytes, summed modulo 2^64, as 16 hexadecimal digits.
 */
internal fun librarySongSet(ids: Iterable<String>): String {
    var sum = 0uL
    for (id in ids) {
        var hash = 0xcbf29ce484222325uL
        for (byte in id.encodeToByteArray()) hash = (hash xor byte.toUByte().toULong()) * 0x100000001b3uL
        sum += hash
    }
    return sum.toString(16).padStart(16, '0')
}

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

/** The entries of one page, those its filter hides as well, and the order of both. */
private class OrderedEntries<T>(val shown: List<T>, val all: List<T>, val order: ListOrder)

internal enum class MyLibrarySort { RecentlyAdded, Alphabetical, UnfilteredByName }

// ---- Transport ------------------------------------------------------------------------------------

/**
 * One page of the library as the transport read it, with the issue sequence it was sent under.
 * [libraryClock] is compared for equality only. From version 3 on it also carries how many songs
 * there are and which ([songSet]), because a scan that brings an added album a song, or swaps one,
 * moves neither `changed` nor always the count.
 */
internal data class MyLibraryPage(
    val issueSeq: Long,
    val libraryClock: String?,
    val artistCount: Int,
    val albumCount: Int,
    val songCount: Int,
    val entities: CacheEntities,
    val showsEverything: Boolean? = null,
    val publishesPlaylists: Boolean = false,
    /** Another figure than the last one says that `getPlaylists` has news. */
    val playlistSet: String? = null,
    val songSet: String? = null,
    /** The listed songs that are in through their album alone. */
    val songsByAlbum: Set<String> = emptySet(),
    /** When each listed item came into the library, where the server says it. */
    val addedAt: Map<Pair<CacheItemKind, String>, Long> = emptyMap(),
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

    /**
     * One page of every kind at [offset] (per kind), newest addition first; [sinceEpochMillis] limits
     * it to additions after then. [albumSongs] (version 3): the songs of added albums are listed and
     * counted too.
     */
    suspend fun page(offset: Int, size: Int, sinceEpochMillis: Long?, albumSongs: Boolean): MyLibraryPage

    /**
     * Adds [target] to, or removes it from, this account's library. Idempotent on the server. With
     * [albumSongs] (version 3) a removed song leaves alone, also out of an added album, and a removed
     * album takes its songs along. [removedAgoMillis]: how long ago the person removed it, so what was
     * added since then on another device stays.
     */
    suspend fun setMembership(target: LibraryEntityRef, member: Boolean, albumSongs: Boolean, removedAgoMillis: Long)

    /** Sets whether this account's Library shows everything on the server (`dulcetLibrary` v2). */
    suspend fun setShowsEverything(showsEverything: Boolean)
}

/** [MyLibraryTransport] over OpenSubsonic `/rest`, through the reader's own slots, issue order and offline rule. */
internal class OpenSubsonicMyLibraryTransport(private val reader: LibraryReader) : MyLibraryTransport {
    override suspend fun advertisedVersions():Set<Int> = reader.readOpenSubsonicExtensions()[DULCET_LIBRARY_EXTENSION].orEmpty()

    override suspend fun page(offset: Int, size: Int, sinceEpochMillis: Long?, albumSongs: Boolean): MyLibraryPage {
        val parameters = buildMap {
            put("size", size.toString())
            put("offset", offset.toString())
            sinceEpochMillis?.let { put("since", it.toString()) }
            if (albumSongs) put("albumSongs", "true")
        }
        val sent = reader.sendChecked("getDulcetLibrary", parameters)
        val body = parseReaderDulcetLibrary(sent.response.body)
        val clock = if (body.songSet == null) body.libraryClock else body.libraryClock?.let { "$it$SONGS_IN_CLOCK${body.songCount}:${body.songSet}" }
        return MyLibraryPage(sent.issueSeq, clock, body.artistCount, body.albumCount, body.songCount, body.entities, body.showsEverything,
            publishesPlaylists = body.publishesPlaylists, playlistSet = body.playlistSet, serverTotals = body.serverTotals, songSet = body.songSet, songsByAlbum = body.songsByAlbum, addedAt = body.addedAt)
    }

    override suspend fun setMembership(target: LibraryEntityRef, member: Boolean, albumSongs: Boolean, removedAgoMillis: Long) {
        val parameter = when (target.kind) {
            LibraryEntityKind.Track -> "id"
            LibraryEntityKind.Album -> "albumId"
            LibraryEntityKind.Artist -> "artistId"
            LibraryEntityKind.Playlist -> "playlistId"
        }
        val parameters = mapOf(parameter to target.rawId)
        if (member) reader.sendChecked("addToDulcetLibrary", parameters)
        else reader.sendChecked("removeFromDulcetLibrary", if (albumSongs && target.kind != LibraryEntityKind.Playlist) parameters + ("albumSongs" to "true") + ("removedAgo" to removedAgoMillis.toString()) else parameters)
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

internal data class MyLibraryMember(val kind: CacheItemKind, val rawId: String, val added: LibraryAdded)

/**
 * Where an item stands among the additions: [at] is when it was added, epoch milliseconds (version 3;
 * null before), [rank] the order the device keeps, larger is newer, which decides alone without a time.
 */
internal data class LibraryAdded(val rank: Long, val at: Long?) : Comparable<LibraryAdded> {
    override fun compareTo(other: LibraryAdded): Int =
        compareValuesBy(this, other, { it.at ?: Long.MIN_VALUE }, { it.rank })

    companion object {
        /** A change still waiting: the newest by rank, with the time it was made at. */
        fun pending(at: Long?) = LibraryAdded(Long.MAX_VALUE, at)
    }
}

/**
 * The added albums and songs, each with its place among the additions, while this device's pending changes are applied to
 * them oldest first, which is the order they are sent in. With [albumSongs] (version 3) by the rules the
 * server will follow: a song taken out of an added album leaves that album's other songs, and an
 * album takes its songs along. Shared by what the shells draw and what Automatic Downloads keeps.
 */
internal class LibraryMembers(
    private val albumSongs: Boolean,
    private val albumOf: (trackRawId: String) -> String?,
    private val songsOf: (albumRawId: String) -> Collection<String>,
) {
    val albums = mutableMapOf<String, LibraryAdded>()
    val songs = mutableMapOf<String, LibraryAdded>()

    /** Songs a pending change takes out: not in the library, whatever is known of their album. */
    val takenOut = mutableSetOf<String>()

    /** What a change made on this device at [madeAt] stands at: with that time only where the server has times. */
    fun pending(madeAt: Long) = LibraryAdded.pending(madeAt.takeIf { albumSongs })

    fun apply(kind: LibraryEntityKind, rawId: String, member: Boolean, madeAt: Long) {
        when (kind) {
            LibraryEntityKind.Artist, LibraryEntityKind.Playlist -> Unit
            LibraryEntityKind.Album -> {
                if (member) {
                    albums[rawId] = pending(madeAt)
                    if (albumSongs) takenOut -= songsOf(rawId).toSet()
                } else {
                    albums.remove(rawId)
                    if (albumSongs) songs.keys.filter { albumOf(it) == rawId }.forEach { songs.remove(it) }
                }
            }
            LibraryEntityKind.Track -> if (member) {
                songs[rawId] = pending(madeAt)
                takenOut -= rawId
            } else {
                songs.remove(rawId)
                if (albumSongs) {
                    takenOut += rawId
                    val album = albumOf(rawId)
                    albums.remove(album)?.let { added -> songsOf(album!!).forEach { if (it !in takenOut) songs.getOrPut(it) { added } } }
                }
            }
        }
    }

    /** Every song of the library and its place: from version 3 on an added album's songs too, with the album's. */
    fun allSongs(): Map<String, LibraryAdded> {
        if (!albumSongs) return songs
        val all = LinkedHashMap(songs)
        albums.forEach { (album, added) -> songsOf(album).forEach { if (it !in takenOut) all.getOrPut(it) { added } } }
        return all
    }
}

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

    /** What this session's server was found to speak; null until it was asked. */
    var speaksAlbumSongs: Boolean? = null

    /** Whether an added album's songs are in the library (version 3): as found this session, else as last read. */
    fun albumSongs(): Boolean = speaksAlbumSongs ?: libraryClockCoversAlbumSongs(state()?.libraryClock)

    /** Whether any song of the album [target] is in by itself, where removing the album takes it out too. */
    fun holdsSongsOf(target: LibraryEntityRef): Boolean = target.kind == LibraryEntityKind.Album && albumSongs() &&
        cache.trackIdsForAlbum(target.rawId).any { isMember(CacheItemKind.Track, it) == true }

    /** Every song of the library as the server last said it, without pending changes. */
    fun songIds(): Set<String> = memberIds(CacheItemKind.Track) + cache.libraryAlbumSongs().keys

    /** The server's membership of [target] as last read, and the issue of that read; null when unknown. */
    fun serverState(target: LibraryEntityRef): Pair<Int?, Long>? {
        if (target.kind == LibraryEntityKind.Playlist) {
            return cache.playlist(target.rawId)?.let { (if (it.record.inLibrary == true) 1 else 0) to it.row.issueSeq }
        }
        val row = queries.selectItem(serverId, target.kind.cacheKind.wireName, target.rawId).executeAsOneOrNull()
        if (row?.member != 1L && target.kind == LibraryEntityKind.Track && albumSongs()) {
            val album = cache.albumRawIdOf(target.rawId)?.let { queries.selectItem(serverId, CacheItemKind.Album.wireName, it).executeAsOneOrNull() }
            if (album?.member == 1L) return 1 to maxOf(album.issue_seq, row?.issue_seq ?: 0)
        }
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
        MyLibraryMember(CacheItemKind.fromWireName(it.item_kind), it.raw_id, LibraryAdded(it.added_rank, it.added_at))
    }

    /**
     * Adopt-on-echo for a membership change the server acknowledged (§16.20 rule 5). [madeAt]: when it
     * was made here, which stands as the added time until a read brings the server's (version 3).
     */
    fun adopt(target: LibraryEntityRef, member: Boolean, issueSeq: Long, madeAt: Long) = database.transaction {
        // Whose library a playlist is in stands on its own row, as `getPlaylists` says it.
        if (target.kind == LibraryEntityKind.Playlist) {
            database.seenCacheQueries.adoptPlaylistInLibrary(if (member) 1L else 0L, issueSeq, serverId, target.rawId)
            return@transaction
        }
        if (!member && albumSongs()) adoptAlbumSongs(target, issueSeq)
        write(target.kind.cacheKind, target.rawId, member, issueSeq, insertIfAbsent = true, madeAt = madeAt.takeIf { albumSongs() })
    }

    /** What the server did beside the acknowledged removal itself (version 3): see [LibraryMembers]. */
    private fun adoptAlbumSongs(removed: LibraryEntityRef, issueSeq: Long) {
        when (removed.kind) {
            LibraryEntityKind.Artist, LibraryEntityKind.Playlist -> Unit
            LibraryEntityKind.Album -> cache.trackIdsForAlbum(removed.rawId).forEach { write(CacheItemKind.Track, it, member = false, issueSeq, insertIfAbsent = false) }
            LibraryEntityKind.Track -> {
                val album = cache.albumRawIdOf(removed.rawId) ?: return
                val row = queries.selectItem(serverId, CacheItemKind.Album.wireName, album).executeAsOneOrNull() ?: return
                if (row.member != 1L || row.issue_seq >= issueSeq) return
                cache.trackIdsForAlbum(album).filter { it != removed.rawId && isMember(CacheItemKind.Track, it) != true }.forEach {
                    queries.upsertItem(serverId, CacheItemKind.Track.wireName, it, 1L, row.added_rank, issueSeq, row.added_at)
                }
                write(CacheItemKind.Album, album, member = false, issueSeq, insertIfAbsent = false)
            }
        }
    }

    /** The `dulcetInLibrary` flag of a live response. A "not a member" flag only updates a row the device has. */
    fun noteFlag(kind: CacheItemKind, rawId: String, member: Boolean, issueSeq: Long) = database.transaction {
        write(kind, rawId, member, issueSeq, insertIfAbsent = member)
    }

    private fun write(kind: CacheItemKind, rawId: String, member: Boolean, issueSeq: Long, insertIfAbsent: Boolean, madeAt: Long? = null) {
        queries.ensureState(serverId)
        val row = queries.selectItem(serverId, kind.wireName, rawId).executeAsOneOrNull()
        if (row == null && !insertIfAbsent) return
        if (row != null && row.issue_seq >= issueSeq) return
        val rank = when {
            !member -> row?.added_rank ?: 0L
            row != null && row.member == 1L -> row.added_rank
            else -> takeRanks(1)
        }
        queries.upsertItem(serverId, kind.wireName, rawId, if (member) 1L else 0L, rank, issueSeq, if (row?.member == 1L) row.added_at else madeAt)
    }

    private fun takeRanks(count: Int): Long {
        val next = queries.selectState(serverId).executeAsOne().next_rank
        queries.updateNextRank(next + count, serverId)
        return next
    }

    /**
     * A full read: [listed] holds every member, per kind newest first, each with the issue of the
     * page that listed it; [firstIssueSeq] is the first page's. Members not listed, written by
     * anything issued before the read, are no longer members. From version 3 on [albumBySong] holds
     * every song of the library with its album, those in through their album alone included.
     */
    fun applyFull(
        listed: Map<CacheItemKind, List<Pair<String, Long>>>,
        firstIssueSeq: Long,
        libraryClock: String?,
        wall: Long,
        showsEverything: Boolean? = null,
        addedAt: Map<Pair<CacheItemKind, String>, Long> = emptyMap(),
        albumBySong: Map<String, String?>? = null,
    ) =
        database.transaction {
            queries.ensureState(serverId)
            writeListed(listed, addedAt)
            val keep = listed.flatMap { (kind, items) -> items.map { kind.wireName to it.first } }.toSet()
            queries.selectMembersIssuedBefore(serverId, firstIssueSeq).executeAsList()
                .filter { (it.item_kind to it.raw_id) !in keep }
                .forEach { queries.demoteItem(firstIssueSeq, serverId, it.item_kind, it.raw_id) }
            queries.deleteNonMembers(serverId, firstIssueSeq)
            if (albumBySong != null) cache.placeLibraryAlbumSongs(albumBySong, memberIds(CacheItemKind.Album), firstIssueSeq)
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
        addedAt: Map<Pair<CacheItemKind, String>, Long> = emptyMap(),
    ) =
        database.transaction {
            queries.ensureState(serverId)
            writeListed(listed, addedAt)
            queries.updateRead(libraryClock, 1L, maxOf(firstIssueSeq, state()?.readIssueSeq ?: 0L), wall, serverId)
            if (showsEverything != null) queries.updateShowsEverything(if (showsEverything) 1L else 0L, serverId)
        }

    /**
     * Writes listed members, ranked by the server's newest-first order above every rank given so
     * far. A listing ranks a row its own page wrote (the flag of the same response) but never one a
     * later read or acknowledgement wrote.
     *
     * From version 3 on each item says when it was added, so ranks follow that across the kinds.
     * Before, each list is ordered within its kind only, and ranks are
     * aligned from the newest of each kind: the newest artist, album and song of one read share a
     * rank. Order across kinds — an album shown for its songs among albums added themselves — is
     * then exact only for additions this device made or read in a later refresh (spec §29.9).
     */
    private fun writeListed(listed: Map<CacheItemKind, List<Pair<String, Long>>>, addedAt: Map<Pair<CacheItemKind, String>, Long>) {
        val longest = listed.values.maxOfOrNull { it.size } ?: 0
        if (longest == 0) return
        if (addedAt.isNotEmpty()) {
            val times = listed.flatMap { (kind, items) -> items.map { addedAt[kind to it.first] ?: 0L } }.distinct().sorted()
            val base = takeRanks(times.size)
            val rankOf = times.withIndex().associate { (index, time) -> time to base + index }
            listed.forEach { (kind, items) ->
                items.forEach { (rawId, issueSeq) ->
                    val row = queries.selectItem(serverId, kind.wireName, rawId).executeAsOneOrNull()
                    if (row == null || row.issue_seq <= issueSeq) {
                        queries.upsertItem(serverId, kind.wireName, rawId, 1L, rankOf.getValue(addedAt[kind to rawId] ?: 0L), issueSeq, addedAt[kind to rawId])
                    }
                }
            }
            return
        }
        val base = takeRanks(longest + 1)
        listed.forEach { (kind, items) ->
            items.forEachIndexed { index, (rawId, issueSeq) ->
                val row = queries.selectItem(serverId, kind.wireName, rawId).executeAsOneOrNull()
                if (row != null && row.issue_seq > issueSeq) return@forEachIndexed
                val rank = if (row != null && row.member == 1L && row.issue_seq < issueSeq && row.added_rank >= base) row.added_rank
                    else base + (longest - index)
                queries.upsertItem(serverId, kind.wireName, rawId, 1L, rank, maxOf(issueSeq, row?.issue_seq ?: 0L), null)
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
    /** When the newest of what shows it was added, the album or a song of it; epoch milliseconds, version 3 only. */
    val addedAt: Long? = null,
)

internal data class MyLibraryArtist(
    val record: CacheArtistRecord,
    val explicitlyAdded: Boolean,
    val pending: Boolean,
    val rank: Long,
    /** When the newest of what shows them was added: the artist, an album or a song. As [MyLibraryAlbum.addedAt]. */
    val addedAt: Long? = null,
)

/**
 * [addedAt]: when it was added,
 * or its album where it is in through that alone; epoch milliseconds, version 3 only.
 */
internal data class MyLibrarySong(val record: CacheTrackRecord, val pending: Boolean, val rank: Long, val addedAt: Long? = null)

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
    /** Effective members (pending changes applied), by kind: the explicit ones, and with [albumSongs] every song of an added album. */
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
    /** True when an added album's songs are in [songs] and one of them can leave alone (`dulcetLibrary` v3). */
    val albumSongs: Boolean = false,
    /** Songs a pending change takes out of the library, whatever is known of their album. */
    val takenOutSongs: Set<String> = emptySet(),
    /** What the server last said it holds; null from a server that does not say, and before the first answer. */
    val serverTotals: ServerLibraryTotals? = null,
    /** Albums that were not added themselves and have every song in the library, as [CacheAlbumRecord.songCount] counts them. */
    val wholeAlbums: Set<String> = emptySet(),
    val albumOrder: ListOrder = ListOrder(null, emptyList()),
    val artistOrder: ListOrder = ListOrder(null, emptyList()),
    val songOrder: ListOrder = ListOrder(null, emptyList()),
    /** Unfiltered collections before category filters are applied, for counts and artist pages. */
    val allAlbums: List<MyLibraryAlbum> = albums,
    val allArtists: List<MyLibraryArtist> = artists,
    val allSongs: List<MyLibrarySong> = songs,
) {
    /**
     * The albums to say an artist has. The server's count is of its whole discography; offline
     * "N albums" is what My Library holds under that artist (round 5: an artist with one album on the device said 8).
     */
    fun albumCountFor(artist: MyLibraryArtist): Int? =
        if (syncState == MyLibrarySyncState.Offline) {
            allAlbums.count { album -> album.record.credits.any { it.artistRawId == artist.record.rawId } }
        } else artist.record.albumCount

    fun membership(kind: CacheItemKind, rawId: String, albumRawId: String? = null): MyLibraryMembership = when {
        // A playlist's own row says whose library it is in ([LibraryItem.Playlist.inMyLibrary]).
        availability != MyLibraryAvailability.Available || kind == CacheItemKind.Playlist -> MyLibraryMembership.Unknown
        rawId in memberIds[kind].orEmpty() -> MyLibraryMembership.Added
        kind == CacheItemKind.Track && rawId !in takenOutSongs && (
            rawId in tracksOfMemberAlbums ||
                (albumRawId != null && albumRawId in memberIds[CacheItemKind.Album].orEmpty())
            ) -> MyLibraryMembership.Added
        kind == CacheItemKind.Album && rawId in wholeAlbums -> MyLibraryMembership.Added
        kind == CacheItemKind.Album && rawId in albumsWithMemberSongs -> MyLibraryMembership.Partial
        complete -> MyLibraryMembership.NotAdded
        else -> MyLibraryMembership.Unknown
    }

    /** Whether removing the track means removing its album: never where one song can leave alone ([albumSongs]). */
    fun trackHasOnlyAlbumMembership(rawId: String, albumRawId: String?): Boolean {
        if (albumSongs || availability != MyLibraryAvailability.Available || rawId in memberIds[CacheItemKind.Track].orEmpty()) return false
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
        favourites.onUserStateChanged = { changedSoon() }
        reader.playlistLibraries = { guarded(null) { store.playlistLibraries() } }
        if (availability() == MyLibraryAvailability.Available) installSink()
        // Outcomes, not change listeners: the session's change-listener count stays the searches'
        // and windows' own (a closed search must leave it at zero).
        favourites.addOutcomeListener { outcome ->
            if (outcome.field == MutationField.InLibrary) {
                // What was tapped shows already. That it arrived can wait a moment, that it was refused can't.
                if (outcome is MutationOutcome.Saved) changedSoon() else changed()
                if (outcome is MutationOutcome.Saved && outcome.sent) readAfterWrite(outcome)
            }
        }
        reader.myLibraryFailedAgain = { if (lastError?.automaticRetryFloorMillis() != null) refresh() }
        reader.onNetworkUnconstrained {
            if (reader.online && refreshedThisSession) reader.scope.launch { guardedSuspend { readArtistPictures() } }
        }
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
                changedSoon()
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

    /** When this session's own adds reached the server: a removal tapped before that still means them. */
    private val addsSent = mutableMapOf<String, Long>()

    override suspend fun setMembership(target: LibraryEntityRef, member: Boolean, madeAt: Long) {
        val cache = reader.cache
        val meant = when (target.kind) {
            LibraryEntityKind.Artist, LibraryEntityKind.Playlist -> emptyList()
            LibraryEntityKind.Album -> cache.trackIdsForAlbum(target.rawId)
            LibraryEntityKind.Track -> listOfNotNull(cache.albumRawIdOf(target.rawId))
        } + target.rawId
        val since = maxOf(madeAt, meant.maxOf { addsSent[it] ?: madeAt })
        transport.setMembership(target, member, store.albumSongs(), (cache.now() - since).coerceAtLeast(0))
        if (member) addsSent[target.rawId] = cache.now()
    }

    // ---- Entry points -----------------------------------------------------------------------------

    fun requestRefreshOnReconnect() {
        reader.checkConfined()
        refreshRequested = true
    }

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
        var serverHolds: Boolean? = null
        if (store.albumSongs()) {
            when (target.kind) {
                // The whole album is wanted: a song still waiting to leave it stays.
                LibraryEntityKind.Album -> pendingChanges()
                    .filter { it.target.kind == LibraryEntityKind.Track && it.value == 0 && reader.cache.albumRawIdOf(it.target.rawId) == target.rawId }
                    .forEach { favourites.setInLibrary(it.target, true) }
                // The album waits to leave and takes this song along, so the song has to be added again after it.
                LibraryEntityKind.Track -> if (reader.cache.albumRawIdOf(target.rawId)?.let { pendingAlbum(it) } == false) serverHolds = false
                LibraryEntityKind.Artist, LibraryEntityKind.Playlist -> Unit
            }
        }
        return favourites.setInLibrary(target, true, serverHolds).also { changedByHand() }
    }

    private fun pendingChanges(): List<PendingMutation> = outbox.all().filter { it.field == MutationField.InLibrary }

    /** Whether a pending change adds the album (true) or removes it (false); null when none does. */
    private fun pendingAlbum(rawId: String): Boolean? =
        outbox.pendingFor(LibraryEntityRef(LibraryEntityKind.Album, rawId), MutationField.InLibrary)?.let { it.value == 1 }

    /**
     * Removes [target]. An album also takes its member songs out, so an album shown because of
     * its songs leaves My Library when the person removes it. A track in through its album leaves
     * alone from `dulcetLibrary` version 3 on. Before, a track whose membership comes only
     * from its album removes that album; an explicit track member keeps its own remove operation.
     */
    fun remove(target: LibraryEntityRef, albumRawId: String? = null): MutationRecord {
        reader.checkConfined()
        if (store.albumSongs()) {
            // A song of the album still waiting to come in goes with it.
            if (target.kind == LibraryEntityKind.Album) pendingChanges()
                .filter { it.target.kind == LibraryEntityKind.Track && it.value == 1 && reader.cache.albumRawIdOf(it.target.rawId) == target.rawId }
                .forEach { favourites.setInLibrary(it.target, false, serverHolds = false) }
            val held = when (target.kind) {
                LibraryEntityKind.Artist, LibraryEntityKind.Playlist -> null
                LibraryEntityKind.Album -> true.takeIf { store.holdsSongsOf(target) }
                LibraryEntityKind.Track -> (albumRawId ?: reader.cache.albumRawIdOf(target.rawId))
                    ?.let { album -> true.takeIf { pendingAlbum(album) ?: (store.isMember(CacheItemKind.Album, album) == true) } }
            }
            return favourites.setInLibrary(target, false, held).also { changedByHand() }
        }
        if (target.kind == LibraryEntityKind.Album) {
            val snapshot = snapshot(MyLibrarySort.RecentlyAdded)
            snapshot.memberIds[CacheItemKind.Track].orEmpty()
                .filter { trackId -> guarded(null) { reader.cache.track(trackId)?.record?.albumRawId } == target.rawId }
                .forEach { favourites.setInLibrary(LibraryEntityRef(LibraryEntityKind.Track, it), false) }
            changedByHand()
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
        return favourites.setInLibrary(target, false).also { changedByHand() }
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
            onlyStatusChanged = true
            try { tellListeners() } finally { onlyStatusChanged = false }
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
            changedSoon()
            reader.myLibraryRetry.update(lastError?.automaticRetryFloorMillis(), lastError)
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
        if (!reader.online || reader.networkConstrained || availability() != MyLibraryAvailability.Available) return
        soon?.join()
        val missing = (lastBuilt?.second ?: snapshot(MyLibrarySort.RecentlyAdded)).artists.filter { it.record.artworkKey == null }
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
        if (artists.any { it.artworkKey != null }) changedSoon()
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

    /**
     * A read that begins says so with the lists as they stand: building them again takes a large
     * library a second or more, and what the read brings has them built again when it ends.
     */
    private var onlyStatusChanged = false
    private var lastBuilt: Pair<MyLibrarySort, MyLibrarySnapshot>? = null

    /** What the shells draw: every list sorted by [sort], and every item's membership. */
    fun snapshot(sort: MyLibrarySort): MyLibrarySnapshot {
        reader.checkConfined()
        val standing = lastBuilt.takeIf { onlyStatusChanged && it?.first == sort }?.second
        if (standing != null) {
            guarded(null) {
                val state = syncState(store.state())
                standing.copy(syncState = state, lastError = lastError.takeIf { state != MyLibrarySyncState.Offline })
            }?.let { return it }
        }
        val started = reader.config.monotonic.markNow()
        val built = guarded(null) { buildSnapshot(sort) }
        buildTook = started.elapsedNow()
        builtAt = reader.config.monotonic.markNow()
        lastBuilt = built?.let { sort to it }
        return built ?: MyLibrarySnapshot(
            availability(), MyLibrarySyncState.Failed, lastError, null, emptyList(), emptyList(), emptyList(), emptyMap(), emptySet(), emptySet(), false,
        )
    }

    private var searchable: MyLibrarySearchable? = null

    /**
     * What a search of My Library may find, or null when the server offers none: then the ordinary
     * search answers. It is what was added, whatever the Library's lists are set to show,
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

    /** The figure `getPlaylists` was last asked for with; none yet when the app starts. */
    private var playlistSet: String? = null

    private suspend fun refreshLocked(): MyLibraryRefreshOutcome {
        var playlistsMoved = false
        if (!detectedThisConnection) {
            val version = dulcetLibraryVersionIn(transport.advertisedVersions())
            val advertised = version != null
            val canChooseShows = (version ?: 0) >= 2
            store.speaksAlbumSongs = version?.let { it >= DULCET_LIBRARY_ALBUM_SONGS_VERSION }
            val before = availability()
            val playlistsBefore = store.playlistLibraries()
            store.setAdvertised(advertised, canChooseShows, playlistLibraries = (version ?: 0) >= DULCET_LIBRARY_PLAYLISTS_VERSION)
            // The rows held were read before the server said whose they are and what may be done with them.
            playlistsMoved = (playlistsBefore == null) != (store.playlistLibraries() == null)
            detectedThisConnection = true
            if (advertised) installSink() else reader.cache.membershipSink = null
            if (before != availability() && reader.canSend) {
                // Resolve waiting changes after a definitive answer: send if offered, otherwise
                // refuse with CapabilityUnsupported, including when the server withdrew support.
                reader.scope.launch { guardedSuspend { favourites.flush() } }
            }
        }
        if (availability() != MyLibraryAvailability.Available) {
            if (playlistsMoved) playlistsChanged()
            return MyLibraryRefreshOutcome.Unavailable
        }
        val state = store.state()
        val probe = transport.page(0, 1, null, store.albumSongs())
        writePage(probe)
        probe.showsEverything?.let { store.setShowsEverything(it) }
        // Where `changed` stands still a scan changed the songs, or this is the first read that lists
        // the songs of added albums: neither is an addition `since` could list.
        val written = state?.libraryClock?.substringBefore(SONGS_IN_CLOCK) != probe.libraryClock?.substringBefore(SONGS_IN_CLOCK)
        store.playlistLibraries()?.let { held ->
            if (held.publishes != probe.publishesPlaylists) store.setPublishesPlaylists(probe.publishesPlaylists)
            if (held.publishes != probe.publishesPlaylists || probe.playlistSet != playlistSet) playlistsMoved = true
            playlistSet = probe.playlistSet
        }
        if (playlistsMoved) playlistsChanged()
        if (state?.complete == true && state.libraryClock != null && probe.libraryClock == state.libraryClock &&
            libraryClockNamesSongs(state.libraryClock, store::songIds)
        ) {
            return MyLibraryRefreshOutcome.Unchanged
        }
        if (state?.complete == true && state.libraryClock != null && written &&
            libraryClockCoversAlbumSongs(state.libraryClock) == libraryClockCoversAlbumSongs(probe.libraryClock)
        ) {
            additions(state.libraryClock)?.let { return it }
        }
        return full()
    }

    /** A `since` read of additions, accepted only when the totals prove nothing was removed; else null. */
    private suspend fun additions(heldClock: String): MyLibraryRefreshOutcome? {
        val heldMillis = parseIsoInstantMillis(heldClock.substringBefore(SONGS_IN_CLOCK)) ?: return null
        val read = readAll(sinceEpochMillis = heldMillis - config.sinceSlackMillis) ?: return null
        val (pages, listed) = read
        val last = pages.last().witness
        val songSet = pages.last().songSet
        val held = mapOf(
            CacheItemKind.Artist to store.memberIds(CacheItemKind.Artist),
            CacheItemKind.Album to store.memberIds(CacheItemKind.Album),
            CacheItemKind.Track to store.memberIds(CacheItemKind.Track),
        )
        fun union(kind: CacheItemKind) = (held[kind].orEmpty() + listed[kind].orEmpty().map { it.first }).size
        // N ⊆ held ∪ added-since and N ⊇ added-since; equal sizes make them equal (§29.9).
        // A scan also takes songs away, which the sizes cannot prove: the songs are compared themselves.
        // The pages read are in the cache by now, and with them the songs of an album just added. Only what
        // the device would then hold counts: a listed song it has under another album needs the full read.
        val sameSongs = if (songSet == null) union(CacheItemKind.Track) == last.songCount
            else librarySongSet(
                store.songIds() + listed[CacheItemKind.Track].orEmpty().map { it.first } +
                    listed[CacheItemKind.Album].orEmpty().flatMap { reader.cache.trackIdsForAlbum(it.first) },
            ) == songSet
        if (union(CacheItemKind.Artist) != last.artistCount || union(CacheItemKind.Album) != last.albumCount || !sameSongs) return null
        store.applyAdditions(listed, pages.first().issueSeq, last.libraryClock, reader.cache.now(), last.showsEverything, read.addedAt)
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
                store.applyFull(listed, pages.first().issueSeq, last.libraryClock, reader.cache.now(), last.showsEverything,
                    read.addedAt, read.albumBySong.takeIf { pages.last().songSet != null })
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
     * What a read listed. [listed]: the explicit members, each with the issue of its page.
     * [albumBySong]: every listed song with its album, those in through their album alone included.
     */
    private data class LibraryRead(
        val pages: List<MyLibraryPage>,
        val listed: Map<CacheItemKind, List<Pair<String, Long>>>,
        val albumBySong: Map<String, String?>,
        val addedAt: Map<Pair<CacheItemKind, String>, Long>,
    )

    /**
     * Pages until every kind's list ends. Null when the witness moved between the first and last
     * page — the read was not one state — so the caller must not treat it as complete.
     */
    private suspend fun readAll(sinceEpochMillis: Long?): LibraryRead? {
        val albumSongs = store.albumSongs()
        val pages = mutableListOf<MyLibraryPage>()
        val listed = mapOf<CacheItemKind, MutableList<Pair<String, Long>>>(
            CacheItemKind.Artist to mutableListOf(), CacheItemKind.Album to mutableListOf(), CacheItemKind.Track to mutableListOf(),
        )
        val seen = mutableSetOf<Pair<CacheItemKind, String>>()
        val albumBySong = mutableMapOf<String, String?>()
        val addedAt = mutableMapOf<Pair<CacheItemKind, String>, Long>()
        var offset = 0
        while (true) {
            val page = transport.page(offset, config.pageSize, sinceEpochMillis, albumSongs)
            writePage(page)
            pages += page
            fun take(kind: CacheItemKind, ids: List<String>) = ids.forEach { id ->
                if (seen.add(kind to id)) listed.getValue(kind) += id to page.issueSeq
            }
            take(CacheItemKind.Artist, page.entities.artists.map { it.rawId })
            take(CacheItemKind.Album, page.entities.albums.map { it.rawId })
            take(CacheItemKind.Track, page.entities.tracks.map { it.rawId }.filter { it !in page.songsByAlbum })
            page.entities.tracks.forEach { albumBySong[it.rawId] = it.albumRawId }
            addedAt += page.addedAt
            val more = page.entities.artists.size >= config.pageSize ||
                page.entities.albums.size >= config.pageSize ||
                page.entities.tracks.size >= config.pageSize
            if (!more) break
            offset += config.pageSize
            if (pages.size > config.maxPages) throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
        }
        if (pages.first().witness != pages.last().witness) return null
        return LibraryRead(pages, listed, albumBySong, addedAt)
    }

    private fun writePage(page: MyLibraryPage) {
        serverTotals = page.serverTotals
        reader.serverTotals = page.serverTotals
        writingLibraryPage = true
        try {
            reader.cache.writeEntities(CacheWriteStamp(page.issueSeq, reader.cache.now(), null), CacheEntitySource.ListPage, page.entities)
        } finally {
            writingLibraryPage = false
        }
    }

    private var writingLibraryPage = false

    private var songsToRead = false
    private var readScheduled = false

    /**
     * An added album's songs, and what is left of an album one song was taken out of, are the
     * server's to say (version 3), so they are read once the last of a run of changes is through.
     * Until that read no download is released ([OfflineLibraryProjection.members]).
     */
    private fun readAfterWrite(saved: MutationOutcome.Saved) {
        if (!store.albumSongs()) return
        if (saved.target.kind != LibraryEntityKind.Artist) songsToRead = true
        if (!songsToRead || guarded(true) { outbox.first { it.field == MutationField.InLibrary && it.failures == 0 } != null }) return
        songsToRead = false
        readSoon()
    }

    /** The server's number of playlists comes with the library. */
    internal fun playlistsSaved() {
        if (availability() == MyLibraryAvailability.Available) readSoon()
    }

    private fun readSoon() {
        if (readScheduled) return
        readScheduled = true
        reader.scope.launch {
            readScheduled = false
            guardedSuspend { refresh() }
        }
    }

    /** Held items an answer said are none, each with the library clock held when a read was started for it. */
    private val doubted = mutableMapOf<Pair<CacheItemKind, String>, String?>()
    private var publishedAlbumTrackIds = emptySet<String>()

    private fun installSink() {
        reader.cache.membershipSink = sink@{ kind, rawId, member, issueSeq, albumRawId ->
            if (kind != CacheItemKind.Playlist && kind != CacheItemKind.Genre) {
                val before = store.isMember(kind, rawId)
                if (before == true && !member && store.albumSongs()) {
                    // Not a removal yet: when one song leaves an added album, the server puts rows for the
                    // others in the album's place, and only a read of the library names them. Until then
                    // the item stays, or its songs would be gone from here and their downloads deleted.
                    // One read per item and state of the library, so a list that keeps saying so reads nothing more.
                    val clock = store.state()?.libraryClock
                    if (!writingLibraryPage && (kind to rawId !in doubted || doubted[kind to rawId] != clock)) {
                        doubted[kind to rawId] = clock
                        readSoon()
                    }
                    return@sink
                }
                if (member) doubted -= kind to rawId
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
            changedSoon()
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
        publishedOnline = reader.online
        changedSoon()
    }

    private var toldByHand = false

    /** What someone did shows at once; several things done together, such as ten selected songs taken out, show as one. */
    private fun changedByHand() {
        searchable = null
        if (toldByHand) return
        toldByHand = true
        reader.scope.launch {
            toldByHand = false
            changed()
        }
    }

    private fun changed() {
        searchable = null
        soon?.cancel()
        soon = null
        tellListeners()
    }

    private var soon: Job? = null
    private var builtAt: ComparableTimeMark? = null
    private var buildTook = Duration.ZERO

    /**
     * What the device or the server did shows at once too, unless the lists were built a moment ago:
     * then everything that comes meanwhile is one change. The larger the library, the longer the moment,
     * so a first read shows the lists growing without spending its time on building them.
     */
    internal fun changedSoon() {
        reader.checkConfined()
        searchable = null
        if (soon != null) return
        val wait = builtAt?.let { (buildTook * 3).coerceIn(100.milliseconds, 2.seconds) - it.elapsedNow() } ?: Duration.ZERO
        if (!wait.isPositive()) return changed()
        soon = reader.scope.launch {
            delay(wait)
            soon = null
            changed()
        }
    }

    private fun tellListeners() {
        listeners.toList().forEach { listener -> guarded(Unit) { listener() } }
    }

    private val playReads = mutableMapOf<Pair<String, ListSort>, Long>()

    private fun refreshPlays(category: String, order: ListSort) {
        if (!reader.online || !order.byPlays) return
        val key = category to order
        val now = reader.cache.now()
        if (playReads[key]?.let { now - it in 0L until 60_000L } == true) return
        playReads[key] = now
        reader.scope.launch {
            try {
                if (!reader.online) return@launch
                if (category != "myLibrary.artists") reader.learnServerSorts()
                val spec = when (category) {
                    "myLibrary.artists" -> ListRequestSpec.of(LibraryQuery.Artists())
                    "myLibrary.albums" -> {
                        val requested = when {
                            reader.serverSortsAlbums -> order
                            order in ListSort.plays -> ListSort.MostPlayed
                            else -> ListSort.LastPlayed
                        }
                        ListRequestSpec.albumsSorted(requested, reader.serverSortsAlbums)
                    }
                    else -> if (reader.songSortVersion > 0) ListRequestSpec.songsSorted(order) else return@launch
                }
                val size = spec.sizeParameter
                val parameters = if (size == null) spec.parameters else spec.parameters +
                    mapOf(size to reader.config.pageSize.toString(), spec.offsetParameter to "0")
                val sent = reader.sendChecked(spec.endpoint, parameters)
                val entities = spec.parse(sent.response.body).entities
                val cache = reader.cache
                cache.writeEntities(CacheWriteStamp(sent.issueSeq, cache.now(), reader.sessionEpoch?.key), CacheEntitySource.ListPage, entities)
                reader.playsChanged()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LibraryRequestFailure) {
                // The saved rows stand until the next read.
            }
        }
    }

    private fun buildSnapshot(sort: MyLibrarySort): MyLibrarySnapshot {
        val availability = availability()
        val state = store.state()
        val albumSongs = store.albumSongs()
        val cache = reader.cache
        // One read of every song the library's rows name and of its albums' songs, not one per song.
        val cached = cache.libraryTracks().associateBy { it.rawId }
        val songsByMemberAlbum = cached.values.filter { !it.gone && it.albumRawId != null }.groupBy({ it.albumRawId!! }, { it.rawId })
        val storedAlbums = mutableSetOf<String>()
        val songsOf = { album: String -> if (album in storedAlbums) songsByMemberAlbum[album].orEmpty() else cache.trackIdsForAlbum(album) }
        val library = LibraryMembers(albumSongs, { cached[it]?.albumRawId ?: cache.albumRawIdOf(it) }, songsOf)
        val artistMembers = mutableMapOf<String, LibraryAdded>()
        store.members().forEach {
            when (it.kind) {
                CacheItemKind.Artist -> artistMembers[it.rawId] = it.added
                CacheItemKind.Album -> { library.albums[it.rawId] = it.added; storedAlbums += it.rawId }
                else -> library.songs[it.rawId] = it.added
            }
        }
        val allPending = outbox.all()
        val pendingKeys = mutableSetOf<Pair<CacheItemKind, String>>()
        allPending.filter { it.field == MutationField.InLibrary }.forEach { change ->
            pendingKeys += change.target.kind.cacheKind to change.target.rawId
            library.apply(change.target.kind, change.target.rawId, change.value == 1, change.wallClock)
            if (change.target.kind == LibraryEntityKind.Artist) {
                if (change.value == 1) artistMembers[change.target.rawId] = library.pending(change.wallClock) else artistMembers.remove(change.target.rawId)
            }
        }
        val tracksOfMemberAlbums = library.albums.keys.flatMapTo(mutableSetOf()) { album -> songsOf(album).filter { it !in library.takenOut } }
        if (albumSongs) library.albums.keys.forEach { album ->
            if ((CacheItemKind.Album to album) in pendingKeys) songsOf(album).forEach { pendingKeys += CacheItemKind.Track to it }
        }
        val added = buildMap {
            artistMembers.forEach { (id, place) -> put(CacheItemKind.Artist to id, place) }
            library.albums.forEach { (id, place) -> put(CacheItemKind.Album to id, place) }
            library.allSongs().forEach { (id, place) -> put(CacheItemKind.Track to id, place) }
        }
        // Where the server says when, the order is that of the times, however the device came to know of
        // each item. Every list below takes the largest rank of what shows an item, and the time with it.
        val places = if (albumSongs) added.values.distinct().sorted() else emptyList()
        val rankOf = places.withIndex().associate { (index, place) -> place to index.toLong() }
        val ranks = added.mapValues { (_, place) -> rankOf[place] ?: place.rank }
        val addedAt = { rank: Long -> if (rank in places.indices) places[rank.toInt()].at else null }
        val members = ranks.keys.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }

        val songs = members[CacheItemKind.Track].orEmpty().mapNotNull { id ->
            val record = cached[id]?.record ?: cache.track(id)?.record ?: return@mapNotNull null
            MyLibrarySong(record, (CacheItemKind.Track to id) in pendingKeys, ranks.getValue(CacheItemKind.Track to id), addedAt = addedAt(ranks.getValue(CacheItemKind.Track to id)))
        }
        // One read of the downloads per snapshot, shared by every row, for whether each song can play.
        // Music that is only downloaded is not listed here: it is under Downloaded (spec §28, 2026-12-23).
        val downloads = guarded(DownloadedTrackSets.Empty) { reader.downloads.trackSets(cache.serverId) }
        val songsByAlbum = songs.filter { it.record.albumRawId != null }.groupBy { it.record.albumRawId!! }
        val memberTrackAlbums = songsByAlbum.keys.toSet()
        publishedAlbumTrackIds = tracksOfMemberAlbums

        val cachedAlbums = cache.libraryAlbums()
        // Earlier libraries can hold an album without listing its songs as members.
        val knownSongs = (songs.map { it.record } + tracksOfMemberAlbums.mapNotNull { cached[it]?.record }).distinctBy { it.rawId }
        val knownByAlbum = knownSongs.groupBy { it.albumRawId }
        val albumIds = members[CacheItemKind.Album].orEmpty() + songsByAlbum.keys
        val albums = albumIds.mapNotNull { id ->
            val explicit = id in members[CacheItemKind.Album].orEmpty()
            val record = (cachedAlbums[id] ?: cache.album(id))?.record ?: songsByAlbum[id]?.first()?.record?.let { song ->
                CacheAlbumRecord(rawId = id, title = song.albumTitle ?: return@let null, credits = song.credits, artworkKey = song.artworkKey)
            } ?: return@mapNotNull null
            val albumMemberSongs = songsByAlbum[id].orEmpty()
            val rank = maxOf(if (explicit) ranks.getValue(CacheItemKind.Album to id) else Long.MIN_VALUE, albumMemberSongs.maxOfOrNull { it.rank } ?: Long.MIN_VALUE)
            MyLibraryAlbum(record.copy(userState = record.userState.withSongs(knownByAlbum[id].orEmpty())), explicit, albumMemberSongs.size, (CacheItemKind.Album to id) in pendingKeys || albumMemberSongs.any { it.pending }, rank, addedAt(rank))
        }

        val artistRanks = mutableMapOf<String, Long>()
        val artistPending = mutableSetOf<String>()
        fun contribute(artistId: String?, rank: Long, pending: Boolean) {
            if (artistId == null) return
            artistRanks[artistId] = maxOf(artistRanks[artistId] ?: Long.MIN_VALUE, rank)
            if (pending) artistPending += artistId
        }
        members[CacheItemKind.Artist].orEmpty().forEach { contribute(it, ranks.getValue(CacheItemKind.Artist to it), (CacheItemKind.Artist to it) in pendingKeys) }
        albums.forEach { album -> album.record.credits.forEach { contribute(it.artistRawId, album.rank, album.pending) } }
        songs.forEach { song -> song.record.credits.forEach { contribute(it.artistRawId, song.rank, song.pending) } }
        val creditedNames by lazy(LazyThreadSafetyMode.NONE) {
            buildMap {
                albums.forEach { album -> album.record.credits.forEach { credit -> credit.artistRawId?.let { if (it !in this) put(it, credit.name) } } }
                songs.forEach { song -> song.record.credits.forEach { credit -> credit.artistRawId?.let { if (it !in this) put(it, credit.name) } } }
            }
        }
        val albumArtists = albums.associate { it.record.rawId to it.record.credits }
        val songsByArtist = mutableMapOf<String, MutableList<CacheTrackRecord>>()
        for (song in knownSongs) {
            val credits = song.credits + albumArtists[song.albumRawId].orEmpty()
            credits.mapNotNull { it.artistRawId }.distinct().forEach { songsByArtist.getOrPut(it) { mutableListOf() } += song }
        }
        val artists = artistRanks.mapNotNull { (id, rank) ->
            val record = cache.artist(id)?.record ?: run {
                val name = creditedNames[id] ?: return@mapNotNull null
                CacheArtistRecord(rawId = id, name = name)
            }
            MyLibraryArtist(record.copy(userState = record.userState.withSongs(songsByArtist[id].orEmpty())), id in members[CacheItemKind.Artist].orEmpty(), id in artistPending, rank, addedAt = addedAt(rank))
        }

        val pendingUser = if (allPending.any { it.field != MutationField.InLibrary }) {
            buildMap<CacheListMember, PendingUserState> {
                allPending.forEach { change ->
                    if (change.field == MutationField.InLibrary) return@forEach
                    val member = change.target.member
                    val current = this[member] ?: PendingUserState()
                    this[member] = when (change.field) {
                        MutationField.Starred -> current.copy(starred = change.value == 1)
                        MutationField.Rating -> current.copy(userRating = change.value)
                        MutationField.InLibrary -> current
                    }
                }
            }
        } else emptyMap()
        fun CacheUserState.overlaid(kind: CacheItemKind, rawId: String): CacheUserState {
            val pending = pendingUser[CacheListMember(kind, rawId)] ?: return this
            return copy(starred = pending.starred ?: starred, userRating = pending.userRating ?: userRating)
        }
        val overlaidSongs = if (pendingUser.isEmpty()) songs else songs.map { it.copy(record = it.record.copy(userState = it.record.userState.overlaid(CacheItemKind.Track, it.record.rawId))) }
        val overlaidAlbums = if (pendingUser.isEmpty()) albums else albums.map { it.copy(record = it.record.copy(userState = it.record.userState.overlaid(CacheItemKind.Album, it.record.rawId))) }
        val overlaidArtists = if (pendingUser.isEmpty()) artists else artists.map { it.copy(record = it.record.copy(userState = it.record.userState.overlaid(CacheItemKind.Artist, it.record.rawId))) }

        val syncState = syncState(state)
        fun <T> ordered(
            items: List<T>, category: String, name: (T) -> String, id: (T) -> String, rank: (T) -> Long, item: (T) -> LibraryItem,
        ): OrderedEntries<T> {
            if (sort == MyLibrarySort.RecentlyAdded) {
                val sorted = items.sortedWith(compareByDescending<T> { rank(it) }.thenBy { id(it) })
                return OrderedEntries(sorted, sorted, ListOrder("recentlyAdded", emptyList()))
            }
            if (sort == MyLibrarySort.UnfilteredByName) {
                val sorted = items.sortedByCatalogKey(stripArticles = category != "myLibrary.songs", name, id)
                return OrderedEntries(sorted, sorted, ListOrder("title", emptyList()))
            }
            var order = ListOrder(null, emptyList())
            val sorted = reader.applyMyLibraryCategory(items, category, id, rank, onOrder = { shown, requested ->
                order = shown
                if (availability == MyLibraryAvailability.Available && requested != null) refreshPlays(category, requested)
            }, item = item)
            // The car and the artists' pages show all of them, in the same order.
            val all = if (sorted.size == items.size) sorted else reader.applyMyLibraryCategory(items, category, id, rank, filtered = false, item = item)
            return OrderedEntries(sorted, all, order)
        }
        val orderedAlbums = ordered(overlaidAlbums, "myLibrary.albums", { it.record.title }, { it.record.rawId }, { it.rank }) { entry ->
            val r = entry.record
            LibraryItem.Album(r.rawId, r.title, r.credits.firstOrNull()?.name, r.credits.firstOrNull()?.artistRawId, r.year, r.genre, r.durationMilliseconds, r.songCount, r.artworkKey, r.userState.starred, r.userState.userRating, r.userState.playCount, false, r.releaseTypes, r.originalReleaseDate, discographyGroup(r.releaseTypes), r.releaseDate, played = r.userState.played)
        }
        val orderedArtists = ordered(overlaidArtists, "myLibrary.artists", { it.record.name }, { it.record.rawId }, { it.rank }) { entry ->
            val r = entry.record
            LibraryItem.Artist(r.rawId, r.name, r.albumCount, r.artworkKey, r.userState.starred, r.userState.userRating, played = r.userState.played, playCount = r.userState.playCount)
        }
        val orderedSongs = ordered(overlaidSongs, "myLibrary.songs", { it.record.title }, { it.record.rawId }, { it.rank }) { entry ->
            val r = entry.record
            LibraryItem.Track(r.rawId, r.title, r.albumRawId, r.albumTitle, r.credits.firstOrNull()?.name, r.credits.firstOrNull()?.artistRawId, r.discNumber, r.trackNumber, r.durationMilliseconds, r.sourceContainer, r.artworkKey, r.userState.starred, r.userState.userRating, r.userState.playCount, reader.trackPlayability(r.rawId, downloads.local), false, atmos = r.atmos,
                trackGainDb = r.trackGainDb, trackPeak = r.trackPeak, genre = r.genre, played = r.userState.played)
        }
        return MyLibrarySnapshot(
            availability = availability,
            syncState = syncState,
            lastError = if (syncState == MyLibrarySyncState.Offline) null else lastError,
            lastReadAtWall = state?.readAtWall,
            albums = orderedAlbums.shown, albumOrder = orderedAlbums.order,
            artists = orderedArtists.shown, artistOrder = orderedArtists.order,
            songs = orderedSongs.shown, songOrder = orderedSongs.order,
            memberIds = members,
            albumsWithMemberSongs = memberTrackAlbums,
            wholeAlbums = overlaidAlbums.mapNotNullTo(mutableSetOf()) { album ->
                album.record.rawId.takeIf { !album.explicitlyAdded && album.memberSongCount > 0 && album.record.songCount?.let { album.memberSongCount >= it } == true }
            },
            tracksOfMemberAlbums = tracksOfMemberAlbums,
            memberSongCounts = songsByAlbum.mapValues { it.value.size },
            complete = state?.complete == true,
            showsEverything = availability == MyLibraryAvailability.Available && state?.canChooseShows == true && state.showsEverything,
            canChooseShows = availability == MyLibraryAvailability.Available && state?.canChooseShows == true,
            playlistLibraries = state?.playlistLibraries,
            albumSongs = albumSongs,
            takenOutSongs = library.takenOut,
            serverTotals = serverTotals.takeIf { availability == MyLibraryAvailability.Available },
            allAlbums = orderedAlbums.all,
            allArtists = orderedArtists.all,
            allSongs = orderedSongs.all,
        )
    }

    private fun syncState(state: MyLibraryState?): MyLibrarySyncState = when {
        syncing -> MyLibrarySyncState.Syncing
        // Offline is not a failure: the lists are the device's, and the shells say "You're
        // offline" rather than "Couldn't refresh" (§16.14).
        !reader.online -> MyLibrarySyncState.Offline
        lastError != null -> MyLibrarySyncState.Failed
        state?.complete != true -> MyLibrarySyncState.Never
        refreshedThisSession -> MyLibrarySyncState.Current
        else -> MyLibrarySyncState.Cached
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
    /** [madeAt]: when the person made the change, on this device's clock. */
    suspend fun setMembership(target: LibraryEntityRef, member: Boolean, madeAt: Long)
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
