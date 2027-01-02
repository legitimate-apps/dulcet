package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.Cache_album
import com.legitimateapps.dulcet.database.Cache_artist
import com.legitimateapps.dulcet.database.Cache_list
import com.legitimateapps.dulcet.database.Cache_playlist
import com.legitimateapps.dulcet.database.Cache_track
import com.legitimateapps.dulcet.database.DulcetDatabase
import com.legitimateapps.dulcet.database.SelectListAlbumRows
import com.legitimateapps.dulcet.database.SelectListArtistRows
import com.legitimateapps.dulcet.database.SelectListPlaylistRows
import com.legitimateapps.dulcet.database.SelectListTrackRows
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration.Companion.milliseconds

/**
 * The seen-cache of spec §16.10: normalized entities, list windows and pins, keyed by provider
 * instance. This file is the storage half of the reader; [LibraryReader] is the only intended
 * writer of list windows, and every read the UI makes goes through a [BoundSeenCache].
 *
 * Three properties are enforced HERE, structurally, rather than remembered by callers:
 *
 * 1. **Binding (CONF-80).** The only way to read or write a namespace is [SeenCacheStore.bind],
 *    which compares the stored binding with the presenting account and purges the namespace in
 *    one transaction on any difference, before it returns a handle.
 * 2. **Issue order.** Every write carries the [CacheWriteStamp.issueSeq] its request took when it
 *    was SENT ([BoundSeenCache.issue]); a row is rewritten only by a higher sequence, so a slow
 *    response never overwrites a faster, later one.
 * 3. **Pins survive eviction (CONF-78).** Eviction selects candidates with SQL that excludes
 *    pinned rows and rows still referenced by a window or a complete detail, so no ceiling can
 *    reach them.
 */
internal class SeenCacheStore(
    private val store: DulcetDatabaseStore,
    private val clock: SeenCacheWallClock,
    private val ceilings: SeenCacheCeilings = SeenCacheCeilings.DEFAULT,
) {
    private val database: DulcetDatabase get() = store.database

    /**
     * Row counts per namespace, kept in memory so the eviction check after a write is O(1) instead
     * of four `count(*)` scans (spec §16.13: eviction runs after a write that CROSSES a ceiling).
     * Counted exactly once per bind and whenever an eviction pass runs; maintained by the inserts
     * and deletes this store performs. A writer outside the store can only make them stale high,
     * which costs one pass that recounts and finds nothing to do.
     */
    private val counts = mutableMapOf<String, CacheRowCounts>()

    /**
     * Returns the namespace for [binding], purging it first if it was filled from a different
     * server URL or username. A namespace with no binding yet adopts [binding] and keeps its rows:
     * those can only have been seeded on upgrade from this same provider instance's mirror
     * (spec §16.17), which carried no binding of its own.
     */
    fun bind(binding: CacheBinding): BoundSeenCache {
        OwnershipBindingProbe.record("SeenCacheStore.bind")
        var discarded = 0L
        val purged = database.transactionWithResult {
            val queries = database.seenCacheQueries
            val stored = queries.selectBinding(binding.serverId).executeAsOneOrNull()
            val mediaEpoch = database.libraryDepthQueries
                .selectEntry(binding.serverId, MEDIA_BINDING_CATEGORY, MEDIA_BINDING_KEY).executeAsOneOrNull()
            val authenticatedUsernameContinuity = stored != null &&
                matchesMediaBinding(mediaEpoch, DownloadMediaBinding(
                    binding.serverId, stored.normalized_base_url, stored.username,
                )) && matchesMediaBinding(mediaEpoch, DownloadMediaBinding(
                    binding.serverId, binding.normalizedBaseUrl, binding.username,
                ))
            val matches = stored != null &&
                MediaBindingIdentity.sameEndpoint(stored.normalized_base_url, binding.normalizedBaseUrl) &&
                (stored.username == binding.username || authenticatedUsernameContinuity)
            if (stored != null && stored.username != binding.username && !authenticatedUsernameContinuity) {
                // Changes queued as another user must never be sent as this one (§16.10, §14.7).
                // A server-address change for the same username keeps them.
                val outbox = database.protectedReservedDataQueries
                discarded = outbox.countMutationsForServer(binding.serverId).executeAsOne()
                outbox.deleteMutationsForServer(binding.serverId)
            }
            if (stored != null && !matches) {
                discarded += database.wishlistQueries.countPending(binding.serverId).executeAsOne()
                OwnershipBindingProbe.record("purgeNamespace")
                queries.purgeNamespace(binding.serverId)
                check(queries.countNamespaceRows(binding.serverId).executeAsOne().sum == 0L) {
                    "binding purge left rows behind"
                }
            }
            if (stored != null && !matches) counts.remove(binding.serverId)
            if (!matches) {
                queries.insertBinding(
                    binding.serverId,
                    binding.normalizedBaseUrl,
                    binding.username,
                    clock.nowEpochMilliseconds(),
                )
            }
            stored != null && !matches
        }
        return BoundSeenCache(binding.serverId, database, clock, ceilings, purgedOnBind = purged, discardedPendingChanges = discarded) {
            counts.getOrPut(binding.serverId) { CacheRowCounts.measure(database, binding.serverId) }
        }
    }
}

private const val LISTENS_CATEGORY = "search.listens"

/** Before an album's or an artist's id where its listens are kept beside the songs'. */
internal const val ALBUM_LISTENS = "album:"
internal const val ARTIST_LISTENS = "artist:"
/** Each read binds the names up to three times. */
private const val NAMES_PER_READ = 250
private const val SEARCH_NAMES_STEP = 2_000L

/** Row counts of one namespace (see [SeenCacheStore]). */
internal class CacheRowCounts(var albums: Long, var tracks: Long, var artists: Long, var lists: Long) {
    fun measureFrom(other: CacheRowCounts) {
        albums = other.albums
        tracks = other.tracks
        artists = other.artists
        lists = other.lists
    }

    companion object {
        fun measure(database: DulcetDatabase, serverId: String): CacheRowCounts {
            val q = database.seenCacheQueries
            return CacheRowCounts(
                q.countAlbums(serverId).executeAsOne(),
                q.countTracks(serverId).executeAsOne(),
                q.countArtists(serverId).executeAsOne(),
                q.countLists(serverId).executeAsOne(),
            )
        }
    }
}

internal fun interface SeenCacheWallClock {
    fun nowEpochMilliseconds(): Long
}

/** Row-count ceilings per account (spec §16.13); deterministic and testable, unlike byte sizes. */
internal data class SeenCacheCeilings(
    val albums: Long,
    val tracks: Long,
    val artists: Long,
    val lists: Long,
    /** Lyrics documents (§18.4); a document of a pinned track is never evicted. */
    val lyrics: Long = 5_000,
    /**
     * The bytes the lyrics documents may hold together (§18.4), counted by [lyricsStoredBytes]:
     * 32 MiB, an ASSUMED figure, chosen by the maintainer at the third review, because the
     * document ceiling alone bounds the store at about 2 GiB of worst-case documents. Pinned
     * tracks' documents are never evicted, nor the one just written, so together they can take
     * the store past it. When the pinned documents alone exceed it — about 2,400 real songs, or
     * about 80 documents at every cap — every write evicts every other unpinned document, so the
     * unpinned part of the store keeps only the document just written; reads online are live, so
     * this costs a request per track, not lyrics (fourth review).
     */
    val lyricsBytes: Long = 32L * 1_048_576,
) {
    init {
        require(albums > 0 && tracks > 0 && artists > 0 && lists > 0 && lyrics > 0 && lyricsBytes > 0)
    }

    companion object {
        val DEFAULT = SeenCacheCeilings(albums = 50_000, tracks = 500_000, artists = 20_000, lists = 2_000, lyrics = 5_000)
    }
}

internal data class CacheBinding(
    val serverId: String,
    val normalizedBaseUrl: String,
    val username: String,
) {
    init {
        require(serverId.isNotBlank())
    }

    override fun toString(): String = "CacheBinding(serverId=$serverId, <redacted>)"
}

internal enum class CacheItemKind(val wireName: String) {
    Artist("artist"),
    Album("album"),
    Track("track"),
    Playlist("playlist"),
    Genre("genre");

    companion object {
        fun fromWireName(value: String): CacheItemKind =
            entries.firstOrNull { it.wireName == value } ?: error("unknown cache item kind")
    }
}

internal enum class CachePinReason(val wireName: String) {
    Download("download"),
    Queue("queue"),
    Playing("playing");

    companion object {
        fun fromWireName(value: String): CachePinReason =
            entries.firstOrNull { it.wireName == value } ?: error("unknown pin reason")
    }
}

internal enum class CacheCoverage(val wireName: String) {
    Complete("complete"),
    Open("open"),
    UnverifiedScanning("unverified_scanning"),
    UnverifiedNoEpoch("unverified_no_epoch"),

    /** The stamp kept moving across every bounded re-read with no scan reported (§16.12). */
    UnverifiedChanging("unverified_changing");

    companion object {
        fun fromWireName(value: String): CacheCoverage =
            entries.firstOrNull { it.wireName == value } ?: error("unknown coverage")
    }
}

/**
 * Where an entity write came from. Only a read that LISTS the entity as present may clear `gone`:
 * a list page, a detail read's membership, or a search result. [SongLookup] never can — under
 * the server's default missing-file setting `getSong` answers `ok` with full metadata for a file
 * that no longer exists (spec §16.11 rule 4), so its answer is not evidence of presence.
 */
internal enum class CacheEntitySource(val clearsGone: Boolean) {
    ListPage(true),
    Detail(true),
    Search(true),
    SongLookup(false),
}

/** The lowest sequence a write may carry: every request ever issued outranks it, or ties it. */
internal const val LOWEST_ISSUE_SEQ = 1L

/** The issue sequence, wall-clock and epoch a response is written under. */
internal data class CacheWriteStamp(
    val issueSeq: Long,
    val fetchedAtWall: Long,
    val fetchedEpoch: String?,
) {
    init {
        require(issueSeq > 0) { "issue sequences start at 1; 0 is reserved for seeded rows" }
    }
}

/** Per-user state. Every field is nullable because unknown is not false (spec §16.10). */
internal data class CacheUserState(
    val starred: Boolean? = null,
    val starredAt: String? = null,
    val userRating: Int? = null,
    val playCount: Long? = null,
    val played: String? = null,
    /**
     * `dulcetInLibrary` (spec §29.9): true when a live response flagged the item a member of this
     * user's My Library, false when a live response did not; null when not read from a live response.
     * False means "not a member" only on a server that advertises `dulcetLibrary` — elsewhere the
     * flag never appears — so it is acted on only through [BoundSeenCache.membershipSink].
     */
    val inLibrary: Boolean? = null,
)

internal data class CacheCredit(
    val role: CreditRole,
    val name: String,
    val artistRawId: String?,
)

internal data class CacheArtistRecord(
    val rawId: String,
    val name: String,
    val albumCount: Int? = null,
    val artworkKey: String? = null,
    val userState: CacheUserState = CacheUserState(),
    /** A mention carrying only an id and a name: it adds an unseen artist, and changes no other. */
    val nameOnly: Boolean = false,
    val added: String? = null,
)

internal data class CacheAlbumRecord(
    val rawId: String,
    val title: String,
    val credits: List<CacheCredit> = emptyList(),
    val year: Int? = null,
    val genre: String? = null,
    val durationMilliseconds: Long? = null,
    val songCount: Int? = null,
    val artworkKey: String? = null,
    val userState: CacheUserState = CacheUserState(),
    val releaseTypes: List<String> = emptyList(),
    val originalReleaseDate: String? = null,
    /** This edition's own date. Never a substitute for [originalReleaseDate], which orders a discography. */
    val releaseDate: String? = null,
    val added: String? = null,
)

internal data class CacheTrackRecord(
    val rawId: String,
    val albumRawId: String?,
    val title: String,
    val albumTitle: String? = null,
    val credits: List<CacheCredit> = emptyList(),
    val discNumber: Int? = null,
    val trackNumber: Int? = null,
    val durationMilliseconds: Long? = null,
    val sourceContainer: AudioContainer? = null,
    val artworkKey: String? = null,
    val userState: CacheUserState = CacheUserState(),
    /** Source bytes observed live; used to reconcile retained media, never a stream length. */
    val sourceSizeBytes: Long? = null,
    val sourceBitRateKbps: Int? = null,
    val atmos: Boolean = false,
    val trackGainDb: Double? = null,
    val trackPeak: Double? = null,
    val genre: String? = null,
    /** Set only while a song from a streaming service is looked up; such a song is never cached. */
    val service: String? = null,
    val isrc: String? = null,
    val added: String? = null,
    val mayPreload: Boolean = false,
)

internal data class CachePlaylistRecord(
    val rawId: String,
    val name: String,
    val songCount: Int? = null,
    val durationMilliseconds: Long? = null,
    val owner: String? = null,
    val artworkKey: String? = null,
    val comment: String? = null,
    /** Navidrome omits `public` when it is false; null is "not stated". */
    val isPublic: Boolean? = null,
    /**
     * The server's statement that this user may not edit the playlist (OpenSubsonic `readonly`).
     * Null when the server did not say — never read as "editable" (spec §18.6).
     */
    val readonly: Boolean? = null,
    /** The maker's name as people know them; [owner] is the account's. */
    val ownerName: String? = null,
    /** `dulcetLibrary` version 4, for the person asking; null when the server did not say. */
    val inLibrary: Boolean? = null,
    /** Someone shared it with this account by name. */
    val shared: Boolean? = null,
    val mayRename: Boolean? = null,
    /** May flip [isPublic] from what it is now: put it in the Server Library, or take it out. */
    val mayPublish: Boolean? = null,
    val mayDelete: Boolean? = null,
    /** How many people are in it, the maker included; null for a playlist nobody shares. */
    val people: Int? = null,
    /** The first of them by name, the maker first. */
    val peopleNames: List<PlaylistPerson> = emptyList(),
    /** Someone shared it with this account, which hasn't opened it yet. */
    val isNew: Boolean = false,
    /** Entry identities and contributors in playlist order. Null in a response without the songs, which leaves what is known. */
    val places: PlaylistPlaces? = null,
    val created: String? = null,
    val changed: String? = null,
    val played: String? = null,
    val playCount: Long? = null,
)

/** Entities carried by one response, written with it in one transaction. */
internal data class CacheEntities(
    val artists: List<CacheArtistRecord> = emptyList(),
    val albums: List<CacheAlbumRecord> = emptyList(),
    val tracks: List<CacheTrackRecord> = emptyList(),
    val playlists: List<CachePlaylistRecord> = emptyList(),
    /** Only with an answer that lists all playlists. */
    val playlistFolders: PlaylistFoldersRead? = null,
)

internal data class CacheListMember(val kind: CacheItemKind, val rawId: String)

internal data class CachedListState(
    val listKey: String,
    val windowEpoch: String?,
    val folderIds: Set<String>?,
    val firstLoadedOffset: Int,
    val endLoadedOffset: Int,
    val total: Int?,
    val coverage: CacheCoverage,
    val fetchedAtWall: Long?,
    val lastAccessWall: Long,
    val issueSeq: Long,
)

internal data class CachedListPosition(val position: Int, val member: CacheListMember)

internal data class StoredCatalogEpoch(
    val lastScan: String?,
    val folderIds: Set<String>,
    val scanning: Boolean,
    val readAtWall: Long,
)

/** What a cached entity carries beyond its record: how and when it was learned. */
internal data class CacheRowState(
    val fetchedAtWall: Long?,
    val fetchedEpoch: String?,
    val issueSeq: Long,
    val lastAccessWall: Long,
    val gone: Boolean,
)

internal data class CachedArtist(val record: CacheArtistRecord, val row: CacheRowState)

internal data class AlbumSleeveWords(val title: String, val artist: String?, val artistRawId: String?, val fromAlbum: Boolean)

internal data class CachedAlbum(
    val record: CacheAlbumRecord,
    val row: CacheRowState,
    val detailComplete: Boolean,
    /**
     * The epoch the album's MEMBERSHIP was read under — never its summary's, which a later list
     * page refreshes without re-reading the tracks. Null when unknown (seeded) or when the detail
     * was read while the server was scanning: either way, not current.
     */
    val detailFetchedEpoch: String? = null,
)

internal data class CachedTrack(
    val record: CacheTrackRecord?,
    val rawId: String,
    val row: CacheRowState,
    val metadataMissing: Boolean,
    /** Navigation can resolve a name-only primary credit without changing server metadata. */
    val artistLinkRawId: String? = record?.credits?.firstOrNull()?.artistRawId,
    /** Per-user state, carried even for an identity-only row, whose record is null (§16.20 rule 4). */
    val userState: CacheUserState = record?.userState ?: CacheUserState(),
)

internal data class CachedPlaylist(
    val record: CachePlaylistRecord,
    val row: CacheRowState,
    val detailComplete: Boolean,
)

/** One window member with its entity, as [BoundSeenCache.listRows] returns it. */
internal data class CachedListRow(
    val position: Int,
    val kind: CacheItemKind,
    val album: CachedAlbum? = null,
    val artist: CachedArtist? = null,
    val track: CachedTrack? = null,
    val playlist: CachedPlaylist? = null,
    val genre: String? = null,
) {
    init {
        require(listOfNotNull(album, artist, track, playlist, genre).size == 1) { "a row carries exactly one entity" }
    }

    val rawId: String
        get() = album?.record?.rawId ?: artist?.record?.rawId ?: track?.rawId ?: playlist?.record?.rawId
            ?: checkNotNull(genre)
}

internal data class CachePin(val kind: CacheItemKind, val rawId: String, val reason: CachePinReason)

internal data class EvictionReport(
    val lists: List<String>,
    val albums: List<String>,
    val tracks: List<String>,
    val artists: List<String>,
) {
    val isEmpty: Boolean get() = lists.isEmpty() && albums.isEmpty() && tracks.isEmpty() && artists.isEmpty()
}

/** The outcome of writing a successful album detail read (spec §16.11 gone rules 1 and 3). */
internal data class AlbumDetailWrite(
    val albumGone: Boolean,
    val tracksMarkedGone: List<String>,
    val membershipApplied: Boolean,
)

/** Seen-cache counts for the offline search label (spec §16.15). */
/**
 * One track's stored lyrics: the kept layers in the server's order, with when they were read, how
 * many layers of the answer were dropped to fit the caps, and what the document's rows hold.
 */
internal data class CachedLyrics(
    val source: LyricsSource,
    val layers: List<LyricsLayer>,
    val fetchedAtWall: Long,
    val issueSeq: Long,
    val droppedLayers: Int = 0,
    val storedBytes: Long = 0,
)

/**
 * What one lyrics document's rows hold, in bytes (§18.4): every string's UTF-8 length and eight
 * bytes per integer, with the account and track keys counted twice in every row, because SQLite
 * stores a rowid table's primary key again in its index. It is the budget's measure, not the file
 * size, and it reads low: OBSERVED 2026-09-24 against SQLite files filled with the lyrics tables
 * the way this store writes them (§18.4), it is 0.94 to 0.99 of the pages a document at every cap
 * occupies, 0.92 to 0.98 for a 60-line song, and 0.87 for a one-line one.
 */
internal fun lyricsStoredBytes(
    serverId: String,
    trackRawId: String,
    source: LyricsSource,
    layers: List<LyricsLayer>,
): Long {
    val keys = 2 * (lyricsUtf8Length(serverId) + lyricsUtf8Length(trackRawId))
    val header = keys + lyricsUtf8Length(source.cacheWireName()) + 5 * INTEGER_BYTES
    return header + layers.sumOf { layer ->
        val ordinal = 2 * INTEGER_BYTES
        keys + ordinal + 2 * INTEGER_BYTES + lyricsUtf8Length(layer.language) + lyricsUtf8Length(layer.kind) +
            lyricsUtf8Length(layer.displayArtist) + lyricsUtf8Length(layer.displayTitle) +
            layer.lines.sumOf { line -> keys + 2 * ordinal + INTEGER_BYTES + lyricsUtf8Length(line.text) }
    }
}

private const val INTEGER_BYTES = 8L

/** How many eviction candidates one query reads (ASSUMED; any positive number is correct). */
private const val LYRICS_EVICTION_BATCH = 64L

internal fun LyricsSource.cacheWireName(): String = when (this) {
    LyricsSource.SongLyricsExtension -> "songLyrics"
    LyricsSource.LegacyGetLyrics -> "getLyrics"
}

internal fun lyricsSourceFromCacheWireName(value: String): LyricsSource = when (value) {
    "songLyrics" -> LyricsSource.SongLyricsExtension
    "getLyrics" -> LyricsSource.LegacyGetLyrics
    else -> error("unknown cached lyrics source")
}

internal data class SeenCacheCounts(val artists: Long, val albums: Long, val tracks: Long)

/** A song whose cover stands for its album in a playlist's picture (§18.6). */
internal data class PlaylistCover(val trackRawId: String, val albumRawId: String?, val artworkKey: String?)

/** How many covers a playlist's picture shows. */
internal const val PLAYLIST_COVERS = 4
private const val LISTS_AT_ONCE = 400

/** Named covers first, as on the playlist's page; more than four, so an album without a picture can give up its place. */
internal fun List<PlaylistCover>.onePerAlbum(): List<PlaylistCover> =
    sortedBy { it.artworkKey == null }.distinctBy { it.albumRawId ?: it.artworkKey ?: it.trackRawId }.take(PLAYLIST_COVERS * 2)

/**
 * One account's namespace. Obtainable only through [SeenCacheStore.bind]; there is no other
 * constructor path, which is what makes the binding check impossible to skip.
 */
internal class BoundSeenCache internal constructor(
    val serverId: String,
    private val database: DulcetDatabase,
    private val clock: SeenCacheWallClock,
    private val ceilings: SeenCacheCeilings,
    /** True when [SeenCacheStore.bind] found a different binding and purged this namespace. */
    val purgedOnBind: Boolean,
    /** Queued favourite and rating changes this bind discarded because the username changed. */
    val discardedPendingChanges: Long = 0,
    private val rowCounts: () -> CacheRowCounts,
) {
    fun fitsAlbumCopy(total: Int): Boolean = total > 0 && total <= ceilings.albums && ceilings.lists > 1
    var openLists: () -> Set<String> = { emptySet() }
    var openAlbums: () -> Set<String> = { emptySet() }
    private val queries get() = database.seenCacheQueries
    internal val depthQueries get() = database.libraryDepthQueries
    private val releaseMetadata by lazy {
        depthQueries.selectAlbumMetadata(serverId).executeAsList()
            .associate { it.raw_id to decodeAlbumMetadata(it.value_) }.toMutableMap()
    }
    private fun releaseMetadata(rawId: String): AlbumReleaseMetadata = releaseMetadata[rawId] ?: AlbumReleaseMetadata()
    internal fun depthPut(category: String, rawId: String, value: String, sequence: Long = issue()) {
        depthQueries.putEntry(serverId, category, rawId, value, sequence)
        if (category == "albumMetadata") releaseMetadata[rawId] = decodeAlbumMetadata(value)
    }
    /** Playlists with rules by id, and whether this person may change those: what the last answer that lists every playlist said. */
    var smartPlaylists: Map<String, Boolean> = smartPlaylists(depthValue(SMART_PLAYLISTS, SMART_PLAYLISTS))
        private set
    internal fun keepSmartPlaylists(said: Map<String, Boolean>, issueSeq: Long) {
        if (said == smartPlaylists) return
        depthPut(SMART_PLAYLISTS, SMART_PLAYLISTS, said.toSmartCacheText(), issueSeq)
        smartPlaylists = said
    }
    /** Worldwide listens by song id, as search answers stated them (`dulcetListens`), kept for the next search and for offline. */
    private val listens by lazy {
        depthQueries.selectSearchListens(serverId).executeAsList()
            .mapNotNull { row -> row.value_.toLongOrNull()?.let { row.raw_id to it } }.toMap(HashMap())
    }
    fun listens(trackRawId: String): Long? = listens[trackRawId]
    fun albumListens(rawId: String): Long? = listens[ALBUM_LISTENS + rawId]
    fun artistListens(rawId: String): Long? = listens[ARTIST_LISTENS + rawId]
    fun rememberListens(stated: Map<String, Long>, issueSeq: Long) {
        val changed = stated.filter { (id, count) -> listens[id] != count }
        if (changed.isEmpty()) return
        database.transaction { changed.forEach { (id, count) -> depthPut(LISTENS_CATEGORY, id, count.toString(), issueSeq) } }
        listens.putAll(changed)
    }

    /** The names here, for a mistyped search. Read by [learnSearchNames]. */
    val searchNames = SearchNames()
    private val namesReadTo = LongArray(4)

    /**
     * Reads one step of the names not yet in [searchNames], also those another connection wrote.
     * False when there are none left. A first full read takes many steps, so the caller can let
     * a keystroke in between two.
     */
    fun learnSearchNames(): Boolean {
        fun step(table: Int, query: (after: Long) -> List<Pair<Long, String?>>): Boolean {
            val rows = query(namesReadTo[table])
            var before: String? = null
            for ((_, name) in rows) {
                if (name != null && name != before) searchNames.add(name)
                before = name
            }
            rows.lastOrNull()?.let { namesReadTo[table] = it.first }
            return rows.size >= SEARCH_NAMES_STEP
        }
        return step(0) { queries.selectArtistNamesAfter(it, serverId, SEARCH_NAMES_STEP) { row, name -> row to name }.executeAsList() } ||
            step(1) { queries.selectAlbumNamesAfter(it, serverId, SEARCH_NAMES_STEP) { row, name -> row to name }.executeAsList() } ||
            step(2) { queries.selectCreditNamesAfter(it, serverId, SEARCH_NAMES_STEP) { row, name -> row to name }.executeAsList() } ||
            step(3) { queries.selectTrackNamesAfter(it, serverId, SEARCH_NAMES_STEP) { row, name -> row to name }.executeAsList() }
    }

    /** A row already read may have a new name. Before the first read there is nothing to keep up. */
    private fun noteSearchName(name: String) {
        if (!searchNames.isEmpty) searchNames.add(normalizeSearchText(name))
    }

    internal fun depthValue(category: String, rawId: String): String? =
        depthQueries.selectEntry(serverId, category, rawId).executeAsOneOrNull()
    internal fun putDepthValue(category: String, rawId: String, value: String) {
        depthQueries.putEntry(serverId, category, rawId, value, 0)
    }
    /** Two reads for all of them: with one for each song, a list without its server asked 90,000 times for 45,000 songs. */
    internal fun localTracks(): List<CachedTrack> {
        val credits = queries.selectTrackCredits(serverId).executeAsList().groupBy(
            keySelector = { it.owner_raw_id },
            valueTransform = { CacheCredit(creditRoleFromCacheWireName(it.role), it.name, it.artist_raw_id) },
        )
        return queries.selectSeenTracks(serverId).executeAsList().map { it.toCached(credits[it.raw_id].orEmpty()) }
            .sortedByCatalogKey(stripArticles = false, { it.record?.title.orEmpty() }, { it.rawId })
    }

    /**
     * Told the `dulcetInLibrary` flag of every artist, album and track a live response writes, with
     * the response's issue sequence, inside the write's transaction (spec §29.9). Set by My Library
     * only while the account's server advertises the extension; null otherwise, so on any other
     * server the flag's absence is never read as "not a member".
     */
    var membershipSink: ((kind: CacheItemKind, rawId: String, member: Boolean, issueSeq: Long, albumRawId: String?) -> Unit)? = null

    private fun noteMembership(
        kind: CacheItemKind,
        rawId: String,
        state: CacheUserState,
        issueSeq: Long,
        albumRawId: String? = null,
    ) {
        val member = state.inLibrary ?: return
        membershipSink?.invoke(kind, rawId, member, issueSeq, albumRawId)
    }

    /**
     * Takes the issue sequence for a request about to be SENT. Durable, so a request issued after
     * a relaunch still outranks every row written before it; the counter is shared across
     * accounts, which costs nothing and keeps a single ordering.
     */
    fun issue(): Long = database.transactionWithResult {
        queries.initializeIssueCounter()
        queries.advanceIssueCounter()
        queries.selectIssueCounter().executeAsOne()
    }

    fun now(): Long = clock.nowEpochMilliseconds()

    // ---- Epoch ----------------------------------------------------------------------------------

    fun storedEpoch(): StoredCatalogEpoch? =
        queries.selectEpoch(serverId).executeAsOneOrNull()?.let {
            StoredCatalogEpoch(it.last_scan, decodeIdSet(it.folder_ids), it.scanning == 1L, it.read_at_wall)
        }

    fun saveEpoch(epoch: StoredCatalogEpoch) {
        queries.saveEpoch(
            serverId,
            epoch.lastScan,
            encodeIdSet(epoch.folderIds),
            if (epoch.scanning) 1 else 0,
            epoch.readAtWall,
        )
    }

    // ---- Entity writes --------------------------------------------------------------------------

    /**
     * Writes entities carried by one response. Each row is rewritten only when [stamp] outranks
     * the row's issue sequence. Returns the raw ids of rows this write actually changed.
     */
    fun writeEntities(stamp: CacheWriteStamp, source: CacheEntitySource, entities: CacheEntities): Set<String> =
        database.transactionWithResult { writeEntitiesInTransaction(stamp, source, entities) }

    /**
     * Keeps what the device was told about tracks outside a library read (AutoPlay's answer,
     * §14.8) for tracks this namespace holds no row for, so a relaunch can name their queue rows
     * without the network. Insert-only, at the lowest issue sequence: a row the reader already
     * holds (fresher, gone or identity-only) is left exactly as it is, and any later read
     * rewrites these. Written as a song lookup, so it is neither presence nor membership.
     * Returns the raw ids written.
     */
    fun rememberUnseenTracks(tracks: List<CacheTrackRecord>): Set<String> = database.transactionWithResult {
        rememberSourceBitRates(tracks)
        val stamp = CacheWriteStamp(LOWEST_ISSUE_SEQ, now(), null)
        val written = mutableSetOf<String>()
        for (track in tracks.distinctBy { it.rawId }) {
            if (queries.selectTrackIssueSeq(serverId, track.rawId).executeAsOneOrNull() != null) continue
            val unclaimed = track.copy(userState = track.userState.copy(inLibrary = null))
            if (upsertTrack(stamp, CacheEntitySource.SongLookup, unclaimed, albumOrdinal = null)) written += track.rawId
        }
        written
    }

    private fun writeEntitiesInTransaction(
        stamp: CacheWriteStamp,
        source: CacheEntitySource,
        entities: CacheEntities,
    ): Set<String> {
        val written = mutableSetOf<String>()
        entities.artists.forEach { if (upsertArtist(stamp, it)) written += it.rawId }
        entities.albums.forEach { if (upsertAlbumSummary(stamp, source, it)) written += it.rawId }
        rememberSourceBitRates(entities.tracks)
        entities.tracks.forEach { if (upsertTrack(stamp, source, it, albumOrdinal = null)) written += it.rawId }
        if (entities.playlists.isNotEmpty()) {
            // A server with playlists in two libraries leaves `dulcetInLibrary` out where it is false (spec §29.9). Null stays for one that never says.
            val unsaid = if (keepsTwoPlaylistLists()) false else null
            entities.playlists.forEach { if (upsertPlaylist(stamp, it.copy(inLibrary = it.inLibrary ?: unsaid))) written += it.rawId }
        }
        entities.playlistFolders?.let { keepPlaylistFolders(it, stamp.issueSeq) }
        return written
    }

    private fun rememberSourceBitRates(tracks: List<CacheTrackRecord>) {
        KnownSourceBitRates.shared.rememberAll(serverId, tracks.mapNotNull { t -> t.sourceBitRateKbps?.let { t.rawId to it } })
    }

    private fun keepsTwoPlaylistLists(): Boolean =
        database.myLibraryQueries.selectState(serverId).executeAsOneOrNull()?.let { it.advertised == 1L && it.playlist_libraries == 1L } == true

    private fun upsertArtist(stamp: CacheWriteStamp, artist: CacheArtistRecord): Boolean {
        val existing = queries.selectArtistIssueSeq(serverId, artist.rawId).executeAsOneOrNull()
        if (artist.nameOnly && existing != null) return false
        val state = artist.userState
        if (!artist.nameOnly) noteMembership(CacheItemKind.Artist, artist.rawId, state, stamp.issueSeq)
        if (existing == null) {
            queries.insertArtist(
                serverId, artist.rawId, artist.name, normalizeSearchText(artist.name),
                artist.albumCount?.toLong(), artist.artworkKey, state.starred.asFlag(), state.starredAt,
                state.userRating?.toLong(), stamp.fetchedAtWall, stamp.fetchedEpoch, stamp.issueSeq,
                now(), artist.added, state.played, state.playCount,
            )
            rowCounts().artists += 1
            return true
        }
        if (existing >= stamp.issueSeq) return false
        noteSearchName(artist.name)
        queries.updateArtist(
            added = artist.added, played = state.played, play_count = state.playCount,
            name = artist.name,
            normalized_name = normalizeSearchText(artist.name),
            album_count = artist.albumCount?.toLong(),
            artwork_key = artist.artworkKey,
            starred = state.starred.asFlag(),
            starred_at = state.starredAt,
            user_rating = state.userRating?.toLong(),
            fetched_at_wall = stamp.fetchedAtWall,
            fetched_epoch = stamp.fetchedEpoch,
            issue_seq = stamp.issueSeq,
            server_id = serverId,
            raw_id = artist.rawId,
        )
        return true
    }

    private fun upsertAlbumSummary(
        stamp: CacheWriteStamp,
        source: CacheEntitySource,
        album: CacheAlbumRecord,
    ): Boolean {
        val existing = queries.selectAlbumSequences(serverId, album.rawId).executeAsOneOrNull()
        val state = album.userState
        noteMembership(CacheItemKind.Album, album.rawId, state, stamp.issueSeq)
        val artist = album.credits.firstOrNull()
        if (existing == null) {
            queries.insertAlbum(
                serverId, album.rawId, album.title, normalizeSearchText(album.title), artist?.name,
                artist?.artistRawId, album.year?.toLong(), album.genre, album.durationMilliseconds,
                album.songCount?.toLong(), album.artworkKey, state.starred.asFlag(), state.starredAt,
                state.userRating?.toLong(), state.playCount, state.played, stamp.fetchedAtWall,
                stamp.fetchedEpoch, stamp.issueSeq, now(), album.added,
            )
            rowCounts().albums += 1
        } else {
            if (existing.issue_seq >= stamp.issueSeq) return false
            noteSearchName(album.title)
            queries.updateAlbumSummary(
                added = album.added,
                title = album.title,
                normalized_title = normalizeSearchText(album.title),
                artist_name = artist?.name,
                artist_raw_id = artist?.artistRawId,
                year = album.year?.toLong(),
                genre = album.genre,
                duration_milliseconds = album.durationMilliseconds,
                song_count = album.songCount?.toLong(),
                artwork_key = album.artworkKey,
                starred = state.starred.asFlag(),
                starred_at = state.starredAt,
                user_rating = state.userRating?.toLong(),
                play_count = state.playCount,
                played = state.played,
                fetched_at_wall = stamp.fetchedAtWall,
                fetched_epoch = stamp.fetchedEpoch,
                issue_seq = stamp.issueSeq,
                clears_gone = if (source.clearsGone) 1 else 0,
                server_id = serverId,
                raw_id = album.rawId,
            )
        }
        depthPut("albumMetadata", album.rawId, encodeAlbumMetadata(album), stamp.issueSeq)
        replaceCredits("album", album.rawId, album.credits)
        return true
    }

    private fun upsertTrack(
        stamp: CacheWriteStamp,
        source: CacheEntitySource,
        track: CacheTrackRecord,
        albumOrdinal: Int?,
    ): Boolean {
        val existing = queries.selectTrackIssueSeq(serverId, track.rawId).executeAsOneOrNull()
        val state = track.userState
        noteMembership(CacheItemKind.Track, track.rawId, state, stamp.issueSeq, track.albumRawId)
        val artist = track.credits.firstOrNull()
        if (existing == null) {
            queries.insertTrack(
                serverId, track.rawId, track.albumRawId, albumOrdinal?.toLong(), track.title,
                normalizeSearchText(track.title), track.albumTitle,
                normalizeSearchText(track.albumTitle.orEmpty()), artist?.name, artist?.artistRawId,
                track.discNumber?.toLong(), track.trackNumber?.toLong(), track.durationMilliseconds,
                track.sourceContainer?.cacheWireName(), track.artworkKey, state.starred.asFlag(),
                state.starredAt, state.userRating?.toLong(), state.playCount, state.played,
                stamp.fetchedAtWall, stamp.fetchedEpoch, stamp.issueSeq, now(), if (track.atmos) 1L else 0L,
                track.trackGainDb, track.trackPeak, track.genre, track.added,
            )
            rowCounts().tracks += 1
        } else {
            if (existing >= stamp.issueSeq) return false
            noteSearchName(track.title)
            queries.updateTrack(
                added = track.added,
                album_raw_id = track.albumRawId,
                title = track.title,
                normalized_title = normalizeSearchText(track.title),
                album_title = track.albumTitle,
                normalized_album_title = normalizeSearchText(track.albumTitle.orEmpty()),
                artist_name = artist?.name,
                artist_raw_id = artist?.artistRawId,
                disc_number = track.discNumber?.toLong(),
                track_number = track.trackNumber?.toLong(),
                duration_milliseconds = track.durationMilliseconds,
                source_container = track.sourceContainer?.cacheWireName(),
                atmos = if (track.atmos) 1L else 0L,
                track_gain_db = track.trackGainDb, track_peak = track.trackPeak, genre = track.genre,
                artwork_key = track.artworkKey,
                starred = state.starred.asFlag(),
                starred_at = state.starredAt,
                user_rating = state.userRating?.toLong(),
                play_count = state.playCount,
                played = state.played,
                fetched_at_wall = stamp.fetchedAtWall,
                fetched_epoch = stamp.fetchedEpoch,
                issue_seq = stamp.issueSeq,
                clears_gone = if (source.clearsGone) 1 else 0,
                server_id = serverId,
                raw_id = track.rawId,
            )
        }
        val previousSource = database.offlineLibraryQueries.selectSourceSnapshot(serverId, track.rawId).executeAsOneOrNull()
        database.offlineLibraryQueries.upsertSourceSnapshot(serverId, track.rawId,
            track.durationMilliseconds ?: previousSource?.duration_milliseconds,
            track.sourceSizeBytes ?: previousSource?.size_bytes)
        database.offlineLibraryQueries.markChangedSourceStale(serverId, track.rawId,
            track.durationMilliseconds, track.sourceSizeBytes)
        database.offlineLibraryQueries.adoptLiveSourceSnapshot(track.durationMilliseconds,
            track.sourceSizeBytes, serverId, track.rawId)
        replaceCredits("track", track.rawId, track.credits)
        return true
    }

    private fun upsertPlaylist(stamp: CacheWriteStamp, playlist: CachePlaylistRecord): Boolean {
        val existing = queries.selectPlaylistSequences(serverId, playlist.rawId).executeAsOneOrNull()
        if (existing == null) {
            queries.insertPlaylist(
                serverId, playlist.rawId, playlist.name, playlist.songCount?.toLong(),
                playlist.durationMilliseconds, playlist.owner, playlist.artworkKey,
                stamp.fetchedAtWall, stamp.fetchedEpoch, stamp.issueSeq, now(),
                playlist.comment, playlist.isPublic?.toLong(), playlist.readonly?.toLong(),
                playlist.ownerName, playlist.inLibrary?.toLong(), playlist.shared?.toLong(),
                playlist.mayRename?.toLong(), playlist.mayPublish?.toLong(), playlist.mayDelete?.toLong(),
                playlist.people?.toLong(), playlist.places?.toCacheText(), playlist.peopleNames.toCacheText(), playlist.isNew.toLong(),
                playlist.created, playlist.changed, playlist.played, playlist.playCount,
            )
            return true
        }
        if (existing.issue_seq >= stamp.issueSeq) return false
        queries.updatePlaylist(
            created = playlist.created, changed = playlist.changed, played = playlist.played, play_count = playlist.playCount,
            name = playlist.name,
            song_count = playlist.songCount?.toLong(),
            duration_milliseconds = playlist.durationMilliseconds,
            owner = playlist.owner,
            artwork_key = playlist.artworkKey,
            comment = playlist.comment,
            is_public = playlist.isPublic?.toLong(),
            readonly = playlist.readonly?.toLong(),
            owner_name = playlist.ownerName,
            in_library = playlist.inLibrary?.toLong(),
            shared = playlist.shared?.toLong(),
            may_rename = playlist.mayRename?.toLong(),
            may_publish = playlist.mayPublish?.toLong(),
            may_delete = playlist.mayDelete?.toLong(),
            people = playlist.people?.toLong(),
            added_by = playlist.places?.toCacheText(),
            people_names = playlist.peopleNames.toCacheText(),
            // Opened here is opened, whatever a server says that hasn't heard of it.
            is_new = if (playlist.isNew && existing.is_new == PLAYLIST_OPENED) PLAYLIST_OPENED else playlist.isNew.toLong(),
            fetched_at_wall = stamp.fetchedAtWall,
            fetched_epoch = stamp.fetchedEpoch,
            issue_seq = stamp.issueSeq,
            server_id = serverId,
            raw_id = playlist.rawId,
        )
        return true
    }

    private fun replaceCredits(ownerKind: String, ownerRawId: String, credits: List<CacheCredit>) {
        queries.deleteCredits(serverId, ownerKind, ownerRawId)
        credits.groupBy { it.role }.forEach { (role, forRole) ->
            forRole.forEachIndexed { ordinal, credit ->
                noteSearchName(credit.name)
                queries.insertCredit(
                    serverId, ownerKind, ownerRawId, role.cacheWireName(), ordinal.toLong(),
                    credit.name, credit.artistRawId, normalizeSearchText(credit.name),
                )
            }
        }
    }

    // ---- Detail writes (spec §16.11 gone rules) -------------------------------------------------

    /**
     * A successful `getAlbum`: the album's complete track list NOW. A cached track of the album
     * that is absent from it is `gone` (rule 1); an album whose list is empty is `gone` (rule 3).
     *
     * Two orders apply, deliberately separately (§16.10): each track's SUMMARY fields are rewritten
     * only when [stamp] outranks that row's `issue_seq`, while the album's MEMBERSHIP — which rows
     * are its tracks and in what order — is rewritten in full, in one transaction, whenever [stamp]
     * outranks the album's previous DETAIL read, however recently a search or list touched a row.
     * [detailEpoch] is the epoch the membership was read under, or null while the server scans.
     */
    fun writeAlbumDetail(
        stamp: CacheWriteStamp,
        album: CacheAlbumRecord,
        tracks: List<CacheTrackRecord>,
        detailEpoch: String? = stamp.fetchedEpoch,
    ): AlbumDetailWrite = database.transactionWithResult {
        rememberSourceBitRates(tracks)
        upsertAlbumSummary(stamp, CacheEntitySource.Detail, album)
        val sequences = queries.selectAlbumSequences(serverId, album.rawId).executeAsOne()
        if (sequences.detail_issue_seq >= stamp.issueSeq) {
            return@transactionWithResult AlbumDetailWrite(albumGone = false, tracksMarkedGone = emptyList(), membershipApplied = false)
        }
        val previouslyPresentIds = queries.selectAlbumTrackIds(serverId, album.rawId).executeAsList().toSet()
        tracks.forEachIndexed { ordinal, track ->
            upsertTrack(stamp, CacheEntitySource.Detail, track.copy(albumRawId = album.rawId), albumOrdinal = null)
            queries.updateTrackMembership(album.rawId, ordinal.toLong(), serverId, track.rawId)
        }
        val present = tracks.mapTo(mutableSetOf()) { it.rawId }
        val absent = queries.selectAlbumTrackIds(serverId, album.rawId).executeAsList().filter { it !in present }
        absent.forEach { rawId -> queries.markTrackGone(issue_seq = stamp.issueSeq, server_id = serverId, raw_id = rawId) }
        val markedGone = absent.filter { queries.selectTrack(serverId, it).executeAsOneOrNull()?.gone == 1L }
        reassociateRescannedDownloads(markedGone, tracks, previouslyPresentIds)
        val albumGone = tracks.isEmpty()
        if (albumGone) {
            queries.markAlbumGoneByDetail(stamp.issueSeq, serverId, album.rawId)
        } else {
            queries.markAlbumDetail(stamp.issueSeq, detailEpoch, serverId, album.rawId)
        }
        AlbumDetailWrite(albumGone = albumGone, tracksMarkedGone = markedGone, membershipApplied = true)
    }

    private data class RescanTrackKey(
        val normalizedTitle: String,
        val discNumber: Long?,
        val trackNumber: Long?,
        val durationMilliseconds: Long,
    )

    /**
     * When a server rescan regenerates track IDs within the same album, unambiguously 1-to-1
     * re-associate complete/stale downloads from the gone track to its newly-appearing replacement
     * so downloaded files remain playable without re-downloading. A match needs the same title,
     * disc, track number and duration, no conflicting container, and no conflicting source size
     * when both are known. Runs inside [writeAlbumDetail]'s transaction.
     */
    private fun reassociateRescannedDownloads(
        goneRawIds: List<String>,
        presentTracks: List<CacheTrackRecord>,
        previouslyPresentIds: Set<String>,
    ) {
        if (goneRawIds.isEmpty() || presentTracks.isEmpty()) return
        val downloadsQueries = database.downloadsQueries
        val offlineQueries = database.offlineLibraryQueries

        // Group ALL gone tracks (not only downloaded ones) by key so a duplicate gone track
        // makes the key ambiguous instead of falsely looking 1-to-1.
        val allGoneByKey = goneRawIds.mapNotNull { oldRawId ->
            val track = queries.selectTrack(serverId, oldRawId).executeAsOneOrNull() ?: return@mapNotNull null
            val normalizedTitle = track.normalized_title?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val duration = track.duration_milliseconds ?: return@mapNotNull null
            RescanTrackKey(normalizedTitle, track.disc_number, track.track_number, duration) to track
        }.groupBy({ it.first }, { it.second })
        if (allGoneByKey.isEmpty()) return

        val presentByKey = presentTracks.mapNotNull { track ->
            val normalizedTitle = normalizeSearchText(track.title).takeIf(String::isNotBlank) ?: return@mapNotNull null
            val duration = track.durationMilliseconds ?: return@mapNotNull null
            RescanTrackKey(
                normalizedTitle = normalizedTitle,
                discNumber = track.discNumber?.toLong(),
                trackNumber = track.trackNumber?.toLong(),
                durationMilliseconds = duration,
            ) to track
        }.groupBy({ it.first }, { it.second })

        allGoneByKey.forEach { (key, matchingGone) ->
            if (matchingGone.size != 1) return@forEach
            val matchingPresent = presentByKey[key] ?: return@forEach
            if (matchingPresent.size != 1) return@forEach
            val oldTrack = matchingGone.single()
            val newTrack = matchingPresent.single()
            // Never steal a deleted track's download onto an already-present sibling track.
            if (newTrack.rawId in previouslyPresentIds) return@forEach
            val oldDownloads = downloadsQueries.selectDownloadsForItem(serverId, oldTrack.raw_id).executeAsList()
                .filter { it.state == "complete" || it.state == "stale" }
            if (oldDownloads.isEmpty()) return@forEach
            val oldContainer = oldTrack.source_container
            val newContainer = newTrack.sourceContainer?.cacheWireName()
            if (oldContainer != null && newContainer != null && oldContainer != newContainer) return@forEach

            var movedAny = false
            oldDownloads.forEach { dl ->
                if (downloadsQueries.selectDownloadByIdentity(serverId, newTrack.rawId, dl.transcode_profile)
                        .executeAsOneOrNull() != null
                ) {
                    return@forEach
                }
                // A different source file under the same title, position and duration (a re-rip,
                // a remaster) is not the downloaded one: leave it to download afresh.
                val downloadedSize = dl.source_size_bytes
                val newSize = newTrack.sourceSizeBytes
                if (downloadedSize != null && newSize != null && downloadedSize != newSize) return@forEach
                val retention = offlineQueries.selectRetention(serverId, oldTrack.raw_id, dl.transcode_profile)
                    .executeAsOneOrNull()
                downloadsQueries.deleteDownload(dl.download_id)
                downloadsQueries.insertExistingDownload(
                    server_id = serverId,
                    raw_id = newTrack.rawId,
                    transcode_profile = dl.transcode_profile,
                    download_id = dl.download_id,
                    state = dl.state,
                    file_relative_path = dl.file_relative_path,
                    expected_byte_length = dl.expected_byte_length,
                    file_size_bytes = dl.file_size_bytes,
                )
                downloadsQueries.insertDownloadPolicyState(
                    server_id = serverId,
                    raw_id = newTrack.rawId,
                    transcode_profile = dl.transcode_profile,
                    expected_container = dl.expected_container,
                    source_duration_milliseconds = newTrack.durationMilliseconds ?: dl.source_duration_milliseconds,
                    source_size_bytes = newSize ?: dl.source_size_bytes,
                    enqueue_sequence = dl.enqueue_sequence,
                    auth_generation = dl.auth_generation,
                    updated_at_wall_clock = dl.updated_at_wall_clock,
                )
                if (dl.delivered_codec != null || dl.delivered_bitrate_kbps != null) {
                    downloadsQueries.updateDownloadDeliveredFormat(
                        expected_container = dl.expected_container,
                        delivered_codec = dl.delivered_codec,
                        delivered_bitrate_kbps = dl.delivered_bitrate_kbps,
                        server_id = serverId,
                        raw_id = newTrack.rawId,
                        transcode_profile = dl.transcode_profile,
                    )
                }
                if (retention != null) {
                    offlineQueries.upsertRetention(
                        serverId,
                        newTrack.rawId,
                        dl.transcode_profile,
                        retention.explicit_download,
                        retention.automatic_download,
                        retention.added_rank,
                        retention.last_access_wall,
                    )
                }
                queries.insertPin(serverId, "track", newTrack.rawId, "download")
                movedAny = true
            }
            if (movedAny) {
                offlineQueries.selectSourceSnapshot(serverId, oldTrack.raw_id).executeAsOneOrNull()?.let { snap ->
                    offlineQueries.upsertSourceSnapshot(
                        serverId,
                        newTrack.rawId,
                        newTrack.durationMilliseconds ?: snap.duration_milliseconds,
                        // The new track's own reading, as [upsertTrack] stored it; the gone
                        // track's only when the server sent none.
                        newTrack.sourceSizeBytes ?: snap.size_bytes,
                    )
                }
                if (downloadsQueries.selectDownloadsForItem(serverId, oldTrack.raw_id).executeAsList().isEmpty()) {
                    queries.deletePin(serverId, "track", oldTrack.raw_id, "download")
                }
            }
        }
    }

    /**
     * Code 70 on a detail read (rule 2). The album is gone, and with it every cached track of it:
     * a Subsonic album exists because its songs do, so a missing album has no present songs.
     */
    fun markAlbumNotFound(issueSeq: Long, albumRawId: String): Boolean = database.transactionWithResult {
        val applied = queries.markAlbumGoneByDetail(issueSeq, serverId, albumRawId).value > 0
        if (applied) {
            queries.selectAlbumTrackIds(serverId, albumRawId).executeAsList().forEach { rawId ->
                queries.markTrackGone(issue_seq = issueSeq, server_id = serverId, raw_id = rawId)
            }
        }
        applied
    }

    fun markArtistNotFound(artistRawId: String) {
        queries.markArtistGone(serverId, artistRawId)
    }

    fun markPlaylistNotFound(issueSeq: Long, playlistRawId: String) = database.transaction {
        queries.markPlaylistGoneByDetail(issueSeq, serverId, playlistRawId)
        if (queries.deleteList(serverId, playlistDetailListKey(playlistRawId)).value > 0) rowCounts().lists -= 1
    }

    /** Tracks the server silently dropped on a playlist write: mark gone so local Search stops offering them. */
    fun markTracksNotFound(issueSeq: Long, trackRawIds: Collection<String>) {
        if (trackRawIds.isEmpty()) return
        database.transaction {
            trackRawIds.forEach { rawId ->
                queries.markTrackGone(issue_seq = issueSeq, server_id = serverId, raw_id = rawId)
            }
        }
    }

    fun markPlaylistDetail(issueSeq: Long, playlistRawId: String) {
        queries.markPlaylistDetail(issueSeq, serverId, playlistRawId)
    }

    // ---- Lists and windows ----------------------------------------------------------------------

    /**
     * Writes one page of a window and its entities in one transaction (spec §16.10: a cached window
     * never references an entity that is not cached). [members] replace positions
     * `[pageStart, maxOf(replacedEnd, pageStart + members.size))`; when [keepRange] is given, every
     * member outside it is dropped in the same transaction (a rebase, §16.12) — an empty [keepRange]
     * keeps nothing. And when the state carries the server's total, every member at or beyond it is
     * dropped: a page that came back short or empty names positions the server no longer has, and
     * the replaced range alone can be empty (a page of no rows at its own start replaces nothing).
     */
    fun writeWindowPage(
        stamp: CacheWriteStamp,
        source: CacheEntitySource,
        state: CachedListState,
        pageStart: Int,
        replacedEnd: Int,
        members: List<CacheListMember>,
        entities: CacheEntities,
        keepRange: IntRange? = null,
    ) = database.transaction {
        writeEntitiesInTransaction(stamp, source, entities)
        saveListInTransaction(state)
        queries.deleteListMembersInRange(serverId, state.listKey, pageStart.toLong(), maxOf(replacedEnd, pageStart + members.size).toLong())
        members.forEachIndexed { index, member ->
            queries.insertListMember(serverId, state.listKey, (pageStart + index).toLong(), member.kind.wireName, member.rawId)
        }
        if (keepRange != null) {
            queries.deleteListMembersOutside(serverId, state.listKey, keepRange.first.toLong(), keepRange.last.toLong() + 1)
        }
        state.total?.let { total ->
            queries.deleteListMembersInRange(serverId, state.listKey, maxOf(total, 0).toLong(), Long.MAX_VALUE)
        }
    }

    /** The unpaged artist index can be larger than the device can hold as a second list. */
    fun writeArtistList(stamp: CacheWriteStamp, state: CachedListState, body: String) = database.transaction {
        saveListInTransaction(state)
        queries.deleteListMembers(serverId, state.listKey)
        var size = 0
        readArtists(body) { artist ->
            upsertArtist(stamp, artist)
            queries.insertListMember(serverId, state.listKey, (size++).toLong(), CacheItemKind.Artist.wireName, artist.rawId)
        }
        saveListInTransaction(state.copy(endLoadedOffset = size))
    }

    /** Replaces a whole single-response list (one server read, §16.12) and its entities. */
    fun writeWholeList(
        stamp: CacheWriteStamp,
        source: CacheEntitySource,
        state: CachedListState,
        members: List<CacheListMember>,
        entities: CacheEntities,
    ) = database.transaction {
        writeEntitiesInTransaction(stamp, source, entities)
        saveListInTransaction(state)
        queries.deleteListMembers(serverId, state.listKey)
        members.forEachIndexed { index, member ->
            queries.insertListMember(serverId, state.listKey, index.toLong(), member.kind.wireName, member.rawId)
        }
    }

    /** Makes the list [state] names hold the rows of the list [from], and nothing else. */
    fun copyList(from: String, state: CachedListState) = database.transaction {
        saveListInTransaction(state)
        queries.deleteListMembers(serverId, state.listKey)
        queries.copyListMembers(to_list = state.listKey, server_id = serverId, from_list = from)
    }

    fun saveListState(state: CachedListState) = saveListInTransaction(state)

    private fun saveListInTransaction(state: CachedListState) {
        val folders = state.folderIds?.let(::encodeIdSet)
        val inserted = queries.insertListIfAbsent(
            serverId, state.listKey, state.windowEpoch, folders,
            state.firstLoadedOffset.toLong(), state.endLoadedOffset.toLong(), state.total?.toLong(),
            state.coverage.wireName, state.fetchedAtWall, state.lastAccessWall, state.issueSeq,
        ).value
        if (inserted > 0) rowCounts().lists += 1
        queries.updateList(
            window_epoch = state.windowEpoch,
            folder_ids = folders,
            first_loaded_offset = state.firstLoadedOffset.toLong(),
            end_loaded_offset = state.endLoadedOffset.toLong(),
            total = state.total?.toLong(),
            coverage = state.coverage.wireName,
            fetched_at_wall = state.fetchedAtWall,
            last_access_wall = state.lastAccessWall,
            issue_seq = state.issueSeq,
            server_id = serverId,
            list_key = state.listKey,
        )
    }

    fun listState(listKey: String): CachedListState? =
        queries.selectList(serverId, listKey).executeAsOneOrNull()?.toState()

    fun listMembers(listKey: String): List<CachedListPosition> =
        queries.selectListMembers(serverId, listKey).executeAsList().map {
            CachedListPosition(it.position.toInt(), CacheListMember(CacheItemKind.fromWireName(it.item_kind), it.raw_id))
        }

    /** For each of these playlists that was read on this device, one cover for each album among its first songs, in its order. */
    fun playlistCovers(playlistRawIds: Collection<String>): Map<String, List<PlaylistCover>> {
        fun among(songs: Long, playlists: Collection<String>) = playlists.chunked(LISTS_AT_ONCE).flatMap { some ->
            queries.selectListTrackCovers(serverId, some.map(::playlistDetailListKey), songs) { list, track, album, artwork -> list to PlaylistCover(track, album, artwork) }
                .executeAsList()
        }.groupBy({ playlistRawIdOfDetailKey(it.first)!! }, { it.second }).mapValues { it.value.onePerAlbum() }
        val first = among(12, playlistRawIds)
        // Twelve songs are nearly always enough; the others are looked through further.
        val short = first.filterValues { covers -> covers.count { it.artworkKey != null } < PLAYLIST_COVERS }.keys
        return if (short.isEmpty()) first else first + among(60, short)
    }

    fun deleteList(listKey: String) = database.transaction { deleteListInTransaction(listKey) }

    private fun deleteListInTransaction(listKey: String) {
        if (queries.deleteList(serverId, listKey).value > 0) rowCounts().lists -= 1
        playlistRawIdOfDetailKey(listKey)?.let { queries.clearPlaylistDetail(serverId, it) }
    }

    /** Records that a window and its entities were SHOWN (§16.13: eviction is by last access). */
    fun touchList(listKey: String) = database.transaction {
        val now = now()
        queries.touchList(now, serverId, listKey)
        queries.touchListAlbums(now, serverId, listKey)
        queries.touchListArtists(now, serverId, listKey)
        queries.touchListTracks(now, serverId, listKey)
        queries.touchListPlaylists(now, serverId, listKey)
    }

    fun touchAlbum(albumRawId: String) = database.transaction {
        val now = now()
        queries.touchAlbum(now, serverId, albumRawId)
        queries.touchAlbumTracks(now, serverId, albumRawId)
    }

    // ---- Entity reads ---------------------------------------------------------------------------

    fun artist(rawId: String): CachedArtist? =
        queries.selectArtist(serverId, rawId).executeAsOneOrNull()?.toCached()

    fun album(rawId: String): CachedAlbum? =
        queries.selectAlbum(serverId, rawId).executeAsOneOrNull()?.toCached(credits("album", rawId))

    internal fun downloadedArtist(song: CacheTrackRecord): CacheCredit? {
        val credits = song.albumRawId?.let { credits("album", it) }.orEmpty() + song.credits
        return credits.firstOrNull { it.role == CreditRole.AlbumArtist && it.artistRawId != null }
            ?: credits.firstOrNull { it.role == CreditRole.Artist && it.artistRawId != null }
    }

    /** The same cover a library album row can show, even before the album's detail was read. */
    internal fun albumArtworkKey(rawId: String): String? {
        val album = queries.selectAlbum(serverId, rawId).executeAsOneOrNull()
        if (album?.gone == 1L) return null
        return album?.artwork_key ?: queries.selectAlbumSiblingArtwork(serverId, rawId).executeAsOneOrNull()
    }

    /** What to print on a made cover: the album's title and first artist. */
    internal fun albumSleeveWords(rawId: String): AlbumSleeveWords? {
        fun first(credits: List<CacheCredit>, role: CreditRole) = credits.firstOrNull { it.role == role }
        album(rawId)?.let { album ->
            if (album.row.gone || album.record.title.isBlank()) return null
            val artist = first(album.record.credits, CreditRole.AlbumArtist) ?: album.record.credits.firstOrNull()
            return AlbumSleeveWords(album.record.title, artist?.name, artist?.artistRawId, fromAlbum = true)
        }
        val song = trackIdsForAlbum(rawId).firstNotNullOfOrNull { id ->
            track(id)?.record?.takeUnless { it.albumTitle.isNullOrBlank() }
        } ?: return null
        val artist = first(song.credits, CreditRole.AlbumArtist)
        return AlbumSleeveWords(song.albumTitle!!, artist?.name, artist?.artistRawId, fromAlbum = false)
    }

    fun track(rawId: String): CachedTrack? =
        queries.selectTrack(serverId, rawId).executeAsOneOrNull()?.toCached(credits("track", rawId))

    /** Named songs in queue order, omitting gone and identity-only rows. */
    fun queueTracks(rawIds: List<String>): List<CachedTrack> = rawIds.chunked(256).flatMap { ids ->
        val tracks = queries.selectTracksForSearch(serverId, ids).executeAsList().associateBy { it.raw_id }
        val credits = searchCredits("track", ids)
        // A name-only credit links only when exactly one artist has that spelling.
        val names = credits.values.mapNotNull { it.firstOrNull() }
            .filter { it.artistRawId == null && it.name.isNotBlank() }
            .associate { it.name to normalizeSearchText(it.name) }
        val artists = if (names.isEmpty()) emptyMap() else {
            queries.selectArtistsNamed(serverId, names.values.distinct()).executeAsList()
                .filter { it.normalized_name == names[it.name] }.groupBy { it.name }
        }
        ids.mapNotNull { id ->
            val track = tracks[id] ?: return@mapNotNull null
            val songCredits = credits[id].orEmpty()
            val artist = songCredits.firstOrNull()?.takeIf { it.name.isNotBlank() }
            val link = artist?.let { it.artistRawId ?: artists[it.name]?.singleOrNull()?.raw_id }
            track.toCached(songCredits, link)
        }
    }

    fun cachedPlaces(rawId: String): PlaylistPlaces? =
        queries.selectPlaylistAddedBy(serverId, rawId).executeAsOneOrNull()?.added_by?.let { playlistPlaces(it) }

    fun playlist(rawId: String): CachedPlaylist? =
        queries.selectPlaylist(serverId, rawId).executeAsOneOrNull()?.toCached()

    /** Who is in a playlist now, as the server answered a change of it. */
    fun adoptPlaylistPeople(rawId: String, people: List<PlaylistPerson>, issueSeq: Long) {
        val named = people.takeIf { it.size > 1 }.orEmpty()
        queries.adoptPlaylistPeople(named.size.toLong().takeIf { it > 0 }, named.take(PLAYLIST_PEOPLE_NAMED).toCacheText(), issueSeq, serverId, rawId)
    }

    fun adoptPlaylistLeft(rawId: String, issueSeq: Long) = queries.adoptPlaylistLeft(issueSeq, serverId, rawId)

    /** The person opened it; the server is still to be told ([playlistsOpened]). */
    fun markPlaylistOpened(rawId: String) = queries.markPlaylistOpened(serverId, rawId)

    fun playlistsOpened(): List<String> = queries.selectPlaylistsOpened(serverId).executeAsList()

    /** The server knows it was opened. A list asked for before that may still say it is new, and is older than [issueSeq]. */
    fun adoptPlaylistSeen(rawId: String, issueSeq: Long) {
        val row = queries.selectPlaylistSequences(serverId, rawId).executeAsOneOrNull() ?: return
        queries.adoptPlaylistSeen(maxOf(row.issue_seq, issueSeq), serverId, rawId)
    }

    /** The album's present tracks in server order (gone tracks excluded). */
    fun albumTracks(albumRawId: String): List<CachedTrack> =
        queries.selectAlbumTracks(serverId, albumRawId, ::Cache_track).executeAsList().map { it.toCached(credits("track", it.raw_id)) }

    /** Every cached track referencing [albumRawId], including tracks seen via search or playlists. */
    fun trackIdsForAlbum(albumRawId: String): List<String> =
        queries.selectTrackIdsForAlbum(serverId, albumRawId).executeAsList()

    /** The album a cached track is on, or null when the track or its album is not known here. */
    fun albumRawIdOf(trackRawId: String): String? =
        queries.selectTrackAlbum(serverId, trackRawId).executeAsOneOrNull()?.album_raw_id

    /** The present songs of My Library's albums, each with its album. */
    fun libraryAlbumSongs(): Map<String, String> =
        queries.selectLibraryAlbumSongs(serverId).executeAsList().associate { it.raw_id to it.album_raw_id!! }

    /** The cached songs My Library's rows name, and the present songs of its albums. */
    fun libraryTracks(): List<LibraryTrack> {
        val credits = HashMap<String, MutableList<CacheCredit>>()
        queries.selectLibraryTrackCredits(serverId).executeAsList().forEach {
            credits.getOrPut(it.owner_raw_id) { ArrayList() } += CacheCredit(creditRoleFromCacheWireName(it.role), it.name, it.artist_raw_id)
        }
        return queries.selectLibraryTracks(serverId, ::Cache_track).executeAsList().map {
            LibraryTrack(it.raw_id, it.album_raw_id, it.gone == 1L, it.toRecord(credits[it.raw_id].orEmpty()))
        }
    }

    /** The albums that are in My Library themselves, by id: one read of them and one of their credits. */
    fun libraryAlbums(): Map<String, CachedAlbum> {
        val credits = HashMap<String, MutableList<CacheCredit>>()
        queries.selectLibraryAlbumCredits(serverId).executeAsList().forEach {
            credits.getOrPut(it.owner_raw_id) { ArrayList() } += CacheCredit(creditRoleFromCacheWireName(it.role), it.name, it.artist_raw_id)
        }
        return queries.selectLibraryAlbums(serverId).executeAsList().associate { it.raw_id to it.toCached(credits[it.raw_id].orEmpty()) }
    }

    class LibraryTrack(val rawId: String, val albumRawId: String?, val gone: Boolean, val record: CacheTrackRecord?)

    /**
     * Puts the songs of My Library's albums as a complete read listed them ([albumBySong]): a song
     * cached under another album moves, and a cached song of an added album that was not listed is
     * `gone`, as one absent from its album's detail read is (§16.11 rule 1). Inside a transaction.
     */
    fun placeLibraryAlbumSongs(albumBySong: Map<String, String?>, memberAlbums: Set<String>, issueSeq: Long) {
        val held = libraryAlbumSongs()
        albumBySong.forEach { (rawId, album) ->
            if (album != null && album in memberAlbums && held[rawId] != album) queries.updateTrackAlbum(album, serverId, rawId)
        }
        held.keys.forEach { rawId ->
            if (rawId !in albumBySong) queries.markTrackGone(issue_seq = issueSeq, server_id = serverId, raw_id = rawId)
        }
    }

    /** Every cached track referencing [albumRawId], including tracks marked gone on rescan. */
    fun allTrackIdsForAlbum(albumRawId: String): List<String> =
        queries.selectAllTrackIdsForAlbum(serverId, albumRawId).executeAsList()

    /** Every cached album, for the local "Available offline" view (§16.14), sorted locally. */
    fun localAlbums(): List<CachedAlbum> =
        queries.selectLocalAlbums(serverId, -1).executeAsList()
            .map { it.toCached(credits("album", it.raw_id)) }
            .sortedByCatalogKey(stripArticles = true, { it.record.title }, { it.record.rawId })

    /** A bounded first paint of the catalog uses the primary credit, just as a grid page does. */
    fun previewAlbums(limit: Int): List<CachedAlbum> =
        queries.selectLocalAlbums(serverId, -1).executeAsList()
            .sortedByCatalogKey(stripArticles = true, { it.title }, { it.raw_id })
            .take(limit.coerceAtLeast(0))
            .map {
                it.toCached(primaryCredit(CreditRole.AlbumArtist, it.artist_name, it.artist_raw_id))
            }

    fun localPlaylists(): List<CachedPlaylist> = queries.selectLocalPlaylists(serverId).executeAsList().map { it.toCached() }

    fun localArtists(): List<CachedArtist> =
        (queries.selectLocalArtists(serverId).executeAsList().map { it.toCached() } +
            queries.selectAlbumArtists(serverId).executeAsList().map { nameOnlyArtist(it.artist_raw_id!!, it.artist_name!!) })
            .sortedByCatalogKey(stripArticles = true, { it.record.name }, { it.record.rawId })

    /** The albums any list has brought of an artist, whose own page may never have been read. */
    fun albumsBy(artistRawId: String): List<CachedAlbum> =
        queries.selectAlbumsByArtist(serverId, artistRawId).executeAsList()
            .map { it.toCached(primaryCredit(CreditRole.AlbumArtist, it.artist_name, it.artist_raw_id)) }

    /** The songs any page has brought of a genre, album by album. */
    fun tracksByGenre(genre: String): List<CachedTrack> =
        queries.selectTracksByGenre(serverId, genre, 500).executeAsList().mapNotNull(::track)

    /** An artist without an entry of its own here, by the name on an album or a song. */
    fun creditedArtist(artistRawId: String): CachedArtist? =
        queries.selectCreditedName(serverId, artistRawId).executeAsOneOrNull()?.let { nameOnlyArtist(artistRawId, it) }

    private fun nameOnlyArtist(rawId: String, name: String) =
        CachedArtist(CacheArtistRecord(rawId, name, nameOnly = true), CacheRowState(null, null, 0, 0, false))

    /**
     * A whole window's members with their entities, in server order, in one statement per item
     * kind — a publication's cost must not grow by statements per item (review finding S7). Gone
     * entities are excluded. Credits are the row's primary artist, which is all a list row shows.
     */
    fun membersOutsidePage(key: String, members: List<CacheListMember>, start: Int, end: Int): Set<CacheListMember> = buildSet {
        members.groupBy { it.kind }.forEach { (kind, rows) ->
            rows.chunked(LISTS_AT_ONCE).forEach { chunk ->
                queries.membersOutsidePage(serverId, kind.wireName, chunk.map { it.rawId }, key, start.toLong(), end.toLong())
                    .executeAsList().forEach { add(CacheListMember(kind, it)) }
            }
        }
    }

    fun countMembersInPage(key: String, start: Int, end: Int): Int =
        queries.countMembersInPage(serverId, key, start.toLong(), end.toLong()).executeAsOne().toInt()

    fun listRows(listKey: String, start: Long = 0, end: Long = Long.MAX_VALUE): List<CachedListRow> {
        val rows = mutableListOf<CachedListRow>()
        val fallbackArtwork = queries.selectListAlbumArtworkFallbacks(serverId, listKey, start, end).executeAsList()
            .mapNotNull { row -> row.artwork_key?.let { row.album_raw_id to it } }
            .toMap()
        queries.selectListAlbumRows(serverId, listKey, start, end).executeAsList().forEach {
            val table = it.asTable()
            var album = table.toCached(primaryCredit(CreditRole.AlbumArtist, table.artist_name, table.artist_raw_id))
            if (album.record.artworkKey == null) {
                fallbackArtwork[table.raw_id]?.let { artwork ->
                    album = album.copy(record = album.record.copy(artworkKey = artwork))
                }
            }
            rows += CachedListRow(it.position.toInt(), CacheItemKind.Album, album = album)
        }
        queries.selectListArtistRows(serverId, listKey, start, end).executeAsList().forEach {
            rows += CachedListRow(it.position.toInt(), CacheItemKind.Artist, artist = it.asTable().toCached())
        }
        queries.selectListTrackRows(serverId, listKey, start, end).executeAsList().forEach {
            val table = it.asTable()
            rows += CachedListRow(it.position.toInt(), CacheItemKind.Track, track = table.toCached(primaryCredit(CreditRole.Artist, table.artist_name, table.artist_raw_id)))
        }
        queries.selectListPlaylistRows(serverId, listKey, start, end).executeAsList().forEach {
            rows += CachedListRow(it.position.toInt(), CacheItemKind.Playlist, playlist = it.asTable().toCached())
        }
        queries.selectListGenreRows(serverId, listKey, start, end).executeAsList().forEach {
            rows += CachedListRow(it.position.toInt(), CacheItemKind.Genre, genre = it.raw_id)
        }
        rows.sortBy { it.position }
        return rows
    }

    /** Acknowledged hearts can be newer than the last complete getStarred2, even after relaunch. */
    fun favouriteRows(listKey: String, pending: Set<CacheListMember>): List<CachedListRow> {
        val since = listState(listKey)?.issueSeq ?: -1L
        val rows = listRows(listKey).associateByTo(linkedMapOf()) { CacheListMember(it.kind, it.rawId) }
        fun add(row: CachedListRow) { rows[CacheListMember(row.kind, row.rawId)] = row }
        queries.selectNewFavouriteArtists(serverId, since).executeAsList().forEach {
            add(CachedListRow(0, CacheItemKind.Artist, artist = it.toCached()))
        }
        queries.selectNewFavouriteAlbums(serverId, since).executeAsList().forEach {
            add(CachedListRow(0, CacheItemKind.Album, album = it.toCached(primaryCredit(CreditRole.AlbumArtist, it.artist_name, it.artist_raw_id))))
        }
        queries.selectNewFavouriteTracks(serverId, since).executeAsList().forEach {
            add(CachedListRow(0, CacheItemKind.Track, track = it.toCached(primaryCredit(CreditRole.Artist, it.artist_name, it.artist_raw_id))))
        }
        for ((kind, id) in pending - rows.keys) {
            when (kind) {
                CacheItemKind.Artist -> artist(id)?.takeUnless { it.row.gone }?.let { add(CachedListRow(0, kind, artist = it)) }
                CacheItemKind.Album -> album(id)?.takeUnless { it.row.gone }?.let { add(CachedListRow(0, kind, album = it)) }
                CacheItemKind.Track -> track(id)?.takeUnless { it.row.gone }?.let { add(CachedListRow(0, kind, track = it)) }
                else -> Unit
            }
        }
        return rows.values.sortedBy { it.kind.ordinal }
    }

    private fun primaryCredit(role: CreditRole, name: String?, artistRawId: String?): List<CacheCredit> =
        listOfNotNull(name?.let { CacheCredit(role, it, artistRawId) })

    private fun credits(ownerKind: String, rawId: String): List<CacheCredit> =
        queries.selectCredits(serverId, ownerKind, rawId).executeAsList().map {
            CacheCredit(creditRoleFromCacheWireName(it.role), it.name, it.artist_raw_id)
        }

    // ---- Local search support (consumed by the local half of §16.15) ------------------------------

    fun counts(): SeenCacheCounts = SeenCacheCounts(
        artists = queries.countSearchableArtists(serverId).executeAsOne(),
        albums = queries.countSearchableAlbums(serverId).executeAsOne(),
        tracks = queries.countSearchableTracks(serverId).executeAsOne(),
    )

    /** Candidates only. The search layer checks the original names before ranking. */
    fun searchArtists(needle: NameQuery): List<CachedArtist> =
        queries.searchCachedArtists(serverId, needle.anchor, needle.text, needle.pattern, needle.compact).executeAsList().map { it.toCached() }

    /** [holds] leaves rows out before their credits are read. */
    fun searchAlbums(needle: NameQuery, holds: (rawId: String) -> Boolean, checkCurrent: () -> Unit): List<CachedAlbum> =
        queries.searchCachedAlbums(serverId, needle.anchor, needle.text, needle.pattern, needle.compact).executeAsList()
            .filter { holds(it.raw_id) }.chunked(256).flatMap { batch ->
            checkCurrent()
            val credits = searchCredits("album", batch.map { it.raw_id })
            batch.map { it.toCached(credits[it.raw_id].orEmpty()) }
        }

    fun searchTracks(needle: NameQuery, holds: (rawId: String, albumRawId: String?) -> Boolean, checkCurrent: () -> Unit): List<CachedTrack> =
        queries.searchCachedTracks(serverId, needle.anchor, needle.text, needle.pattern, needle.compact).executeAsList()
            .filter { holds(it.raw_id, it.album_raw_id) }.chunked(256).flatMap { batch ->
            checkCurrent()
            val credits = searchCredits("track", batch.map { it.raw_id })
            batch.map { it.toCached(credits[it.raw_id].orEmpty()) }
        }

    /** What carries one of [names] (normalized) as its own name, its album's or a credit, read by index. */
    fun artistsNamed(names: List<String>): List<CachedArtist> =
        names.chunked(NAMES_PER_READ).flatMap { queries.selectArtistsNamed(serverId, it).executeAsList() }.map { it.toCached() }

    fun albumsNamed(names: List<String>): List<CachedAlbum> = albumsForSearch(albumIdsNamed(names))

    fun tracksNamed(names: List<String>, checkCurrent: () -> Unit): List<CachedTrack> =
        tracksForSearch(trackIdsNamed(names), checkCurrent)

    fun albumIdsNamed(names: List<String>): List<String> =
        names.chunked(NAMES_PER_READ).flatMap { queries.selectAlbumIdsNamed(serverId, it).executeAsList() }.distinct()

    fun trackIdsNamed(names: List<String>): List<String> =
        names.chunked(NAMES_PER_READ).flatMap { queries.selectTrackIdsNamed(serverId, it).executeAsList() }.distinct()

    fun artistsForSearch(rawIds: List<String>): List<CachedArtist> =
        rawIds.chunked(256).flatMap { queries.selectArtistsForSearch(serverId, it).executeAsList() }.map { it.toCached() }

    fun albumsForSearch(rawIds: List<String>): List<CachedAlbum> = rawIds.chunked(256).flatMap { ids ->
        val credits = searchCredits("album", ids)
        queries.selectAlbumsForSearch(serverId, ids).executeAsList().map { it.toCached(credits[it.raw_id].orEmpty()) }
    }

    fun tracksForSearch(rawIds: List<String>, checkCurrent: () -> Unit): List<CachedTrack> = rawIds.chunked(256).flatMap { ids ->
        checkCurrent()
        val credits = searchCredits("track", ids)
        queries.selectTracksForSearch(serverId, ids).executeAsList().map { it.toCached(credits[it.raw_id].orEmpty()) }
    }

    /** A row by its name alone: [normalized] is the name as stored for searching. */
    data class NamedRow(val rawId: String, val name: String, val normalized: String, val albumRawId: String? = null,
        val artist: ArtistStanding = ArtistStanding.Unknown)

    fun artistNamesBetween(from: String, to: String): List<NamedRow> =
        queries.selectArtistNamesBetween(serverId, from, to) { id, name, normalized, starred, albums ->
            NamedRow(id, name, normalized.orEmpty(), artist = ArtistStanding(starred == 1L, albums?.toInt() ?: 0))
        }.executeAsList()

    fun albumTitlesBetween(from: String, to: String): List<NamedRow> =
        queries.selectAlbumTitlesBetween(serverId, from, to) { id, title, normalized -> NamedRow(id, title.orEmpty(), normalized.orEmpty()) }.executeAsList()

    fun trackTitlesBetween(from: String, to: String): List<NamedRow> =
        queries.selectTrackTitlesBetween(serverId, from, to) { id, album, title, normalized ->
            NamedRow(id, title.orEmpty(), normalized.orEmpty(), album)
        }.executeAsList()

    fun creditNamesBetween(from: String, to: String): List<String> =
        queries.selectCreditNamesBetween(serverId, from, to).executeAsList()

    // Batch sizes stay below SQLite's 999-variable limit on older devices.
    private fun searchCredits(ownerKind: String, rawIds: List<String>): Map<String, List<CacheCredit>> =
        queries.selectCreditsForSearch(serverId, ownerKind, rawIds).executeAsList().groupBy(
            keySelector = { it.owner_raw_id },
            valueTransform = { CacheCredit(creditRoleFromCacheWireName(it.role), it.name, it.artist_raw_id) },
        )

    // ---- Pins (spec §16.13) ---------------------------------------------------------------------

    /**
     * Pins an entity. A track that is not cached gets an identity-only row marked
     * metadata-missing, refilled by its next live read — a pin never points at nothing.
     */
    fun pin(kind: CacheItemKind, rawId: String, reason: CachePinReason) = database.transaction {
        require(kind != CacheItemKind.Genre)
        if (kind == CacheItemKind.Track && queries.insertIdentityOnlyTrack(serverId, rawId, now()).value > 0) {
            rowCounts().tracks += 1
        }
        queries.insertPin(serverId, kind.wireName, rawId, reason.wireName)
    }

    fun unpin(kind: CacheItemKind, rawId: String, reason: CachePinReason) {
        queries.deletePin(serverId, kind.wireName, rawId, reason.wireName)
    }

    fun pins(): List<CachePin> = queries.selectPins(serverId).executeAsList().map {
        CachePin(CacheItemKind.fromWireName(it.item_kind), it.raw_id, CachePinReason.fromWireName(it.reason))
    }

    // ---- Eviction (spec §16.13, CONF-78) --------------------------------------------------------

    /**
     * Called after writes; cheap unless a ceiling has actually been crossed, because it compares
     * the in-memory counts first (spec §16.13). A pass then recounts exactly and evicts in one
     * transaction, in a BATCH down to [SeenCacheCeilings] minus 1%, so the next write does not
     * trigger another pass.
     *
     * Order within a pass: windows over the window ceiling go first, least-recently-accessed first.
     * Then, per entity kind over its ceiling, orphans of that kind go least-recently-accessed first.
     * When no orphan remains: under TRACK pressure the least-recently-accessed complete album detail
     * is released (the album keeps its summary; its tracks stop being members and become orphans);
     * under album or artist pressure — or when no detail is left to release — a further whole window
     * is released. An entity is an orphan when it is unpinned and no window or complete detail
     * references it; the candidate queries encode that, so no ceiling can select a pinned row.
     */
    fun evictIfNeeded(): EvictionReport {
        val known = rowCounts()
        if (known.lists <= ceilings.lists && known.albums <= ceilings.albums &&
            known.tracks <= ceilings.tracks && known.artists <= ceilings.artists
        ) {
            return EvictionReport(emptyList(), emptyList(), emptyList(), emptyList())
        }
        return database.transactionWithResult { evictInTransaction(known) }
    }

    private fun evictInTransaction(known: CacheRowCounts): EvictionReport {
        known.measureFrom(CacheRowCounts.measure(database, serverId))
        val lists = mutableListOf<String>()
        val albums = mutableListOf<String>()
        val tracks = mutableListOf<String>()
        val artists = mutableListOf<String>()

        // Only read these when track or artist metadata actually crosses its ceiling. Preserve
        // the rows that identify a stream's fallback cover, including two distinct namesakes
        // when their shared credit is ambiguous. The artwork budget accounts for the image files.
        val streamSources by lazy { database.offlineLibraryQueries.selectStreamArtwork(serverId).executeAsList() }
        val streamSiblings by lazy { streamSources.mapNotNullTo(mutableSetOf()) { it.sibling_id } }
        val streamArtists by lazy {
            buildSet {
                for (source in streamSources) {
                    source.artist_id?.let(::add)
                    source.namesake_id?.let(::add)
                }
            }
        }

        fun target(ceiling: Long): Long = ceiling - maxOf(1L, ceiling / 100)

        // A visible window and its members can exceed the soft limits until it closes.
        val releasable by lazy {
            val open = openLists()
            queries.listsByLastAccess(serverId).executeAsList().filterNot { it in open }.toMutableSet()
        }
        fun releaseOneList(kind: CacheItemKind? = null): Boolean {
            if (releasable.isEmpty()) return false
            val holding = kind?.let { queries.listsHoldingKind(serverId, it.wireName).executeAsList().toSet() }
            val key = releasable.firstOrNull { holding == null || it in holding } ?: return false
            releasable.remove(key)
            deleteListInTransaction(key)
            lists += key
            return true
        }

        val shownAlbums by lazy { openAlbums() }
        fun releaseOneDetail(): Boolean {
            val album = queries.selectReleasableDetails(serverId, 1L + shownAlbums.size).executeAsList()
                .firstOrNull { it !in shownAlbums } ?: return false
            queries.releaseDetail(serverId, album)
            return true
        }

        if (known.lists > ceilings.lists) {
            while (known.lists > target(ceilings.lists) && releaseOneList()) Unit
        }

        fun reduce(
            count: () -> Long,
            ceiling: Long,
            candidates: (Long) -> List<String>,
            delete: (String) -> Unit,
            release: () -> Boolean,
        ) {
            if (count() <= ceiling) return
            while (count() > target(ceiling)) {
                val evictable = candidates(count() - target(ceiling))
                if (evictable.isNotEmpty()) evictable.forEach(delete) else if (!release()) return
            }
        }

        reduce(
            count = { known.albums },
            ceiling = ceilings.albums,
            candidates = { limit ->
                queries.selectEvictableAlbums(serverId, limit + shownAlbums.size).executeAsList()
                    .asSequence().filterNot(shownAlbums::contains).take(limit.toInt()).toList()
            },
            delete = { rawId ->
                queries.deleteCredits(serverId, "album", rawId)
                queries.deleteAlbum(serverId, rawId)
                depthQueries.deleteEntry(serverId, "albumMetadata", rawId)
                releaseMetadata.remove(rawId)
                known.albums -= 1
                albums += rawId
            },
            release = { releaseOneList(CacheItemKind.Album) },
        )
        reduce(
            count = { known.tracks },
            ceiling = ceilings.tracks,
            candidates = { limit ->
                queries.selectEvictableTracks(serverId, limit + streamSiblings.size).executeAsList()
                    .asSequence().filterNot(streamSiblings::contains).take(limit.toInt()).toList()
            },
            delete = { rawId ->
                queries.deleteCredits(serverId, "track", rawId)
                // A track's lyrics go with it: "seen" is defined per item (§16.13), and lyrics
                // left behind would be reachable by nothing but a stale id.
                database.lyricsCacheQueries.deleteLyrics(serverId, rawId)
                queries.deleteTrack(serverId, rawId)
                depthQueries.deleteEntry(serverId, LISTENS_CATEGORY, rawId)
                known.tracks -= 1
                tracks += rawId
            },
            release = { releaseOneDetail() || releaseOneList(CacheItemKind.Track) },
        )
        reduce(
            count = { known.artists },
            ceiling = ceilings.artists,
            candidates = { limit ->
                queries.selectEvictableArtists(serverId, limit + streamArtists.size).executeAsList()
                    .asSequence().filterNot(streamArtists::contains).take(limit.toInt()).toList()
            },
            delete = { rawId ->
                queries.deleteArtist(serverId, rawId)
                known.artists -= 1
                artists += rawId
            },
            release = { releaseOneList(CacheItemKind.Artist) },
        )
        return EvictionReport(lists, albums, tracks, artists)
    }

    // ---- Lyrics (§18.4) -------------------------------------------------------------------------

    /**
     * The cached lyrics document of one track, or null when none was ever stored. A document with
     * no layers is the stored fact "the server has no lyrics for this track". Reading does not
     * touch; [touchLyrics] does, so a probe cannot reorder eviction.
     */
    fun lyrics(trackRawId: String): CachedLyrics? {
        val lyricsQueries = database.lyricsCacheQueries
        val header = lyricsQueries.selectLyricsHeader(serverId, trackRawId).executeAsOneOrNull() ?: return null
        val lines = lyricsQueries.selectLyricsLines(serverId, trackRawId).executeAsList()
            .groupBy { it.layer_ordinal }
        val layers = lyricsQueries.selectLyricsLayers(serverId, trackRawId).executeAsList().map { layer ->
            LyricsLayer(
                language = layer.language,
                synced = layer.synced == 1L,
                offset = layer.offset_milliseconds.milliseconds,
                lines = lines[layer.layer_ordinal].orEmpty().map { line ->
                    LyricsLine(text = line.text, start = line.start_milliseconds?.milliseconds)
                },
                kind = layer.kind,
                displayArtist = layer.display_artist,
                displayTitle = layer.display_title,
            )
        }
        return CachedLyrics(
            source = lyricsSourceFromCacheWireName(header.source),
            layers = layers,
            fetchedAtWall = header.fetched_at_wall,
            issueSeq = header.issue_seq,
            droppedLayers = header.dropped_layers.toInt(),
            storedBytes = header.stored_bytes,
        )
    }

    /**
     * Writes one track's lyrics document, replacing the stored one only when [issueSeq] is higher
     * than the stored document's (a slow answer never overwrites a newer one). Returns whether it
     * wrote. [droppedLayers] is how many layers of the answer did not fit the caps. Evicts the
     * least recently accessed unpinned documents past the lyrics ceiling or the byte budget in the
     * same transaction.
     */
    fun writeLyrics(
        issueSeq: Long,
        trackRawId: String,
        source: LyricsSource,
        layers: List<LyricsLayer>,
        droppedLayers: Int = 0,
    ): Boolean = database.transactionWithResult {
        require(droppedLayers >= 0)
        val lyricsQueries = database.lyricsCacheQueries
        val stored = lyricsQueries.selectLyricsHeader(serverId, trackRawId).executeAsOneOrNull()
        if (stored != null && stored.issue_seq >= issueSeq) return@transactionWithResult false
        lyricsQueries.deleteLyrics(serverId, trackRawId)
        val now = clock.nowEpochMilliseconds()
        lyricsQueries.insertLyricsHeader(
            serverId,
            trackRawId,
            source.cacheWireName(),
            now,
            issueSeq,
            now,
            droppedLayers.toLong(),
            lyricsStoredBytes(serverId, trackRawId, source, layers),
        )
        layers.forEachIndexed { layerOrdinal, layer ->
            lyricsQueries.insertLyricsLayer(
                serverId,
                trackRawId,
                layerOrdinal.toLong(),
                layer.language,
                if (layer.synced) 1L else 0L,
                layer.offset.inWholeMilliseconds,
                layer.kind,
                layer.displayArtist,
                layer.displayTitle,
            )
            layer.lines.forEachIndexed { lineOrdinal, line ->
                lyricsQueries.insertLyricsLine(
                    serverId,
                    trackRawId,
                    layerOrdinal.toLong(),
                    lineOrdinal.toLong(),
                    line.start?.inWholeMilliseconds,
                    line.text,
                )
            }
        }
        evictLyricsInTransaction(written = trackRawId)
        true
    }

    fun touchLyrics(trackRawId: String) {
        database.lyricsCacheQueries.touchLyrics(clock.nowEpochMilliseconds(), serverId, trackRawId)
    }

    /**
     * Lyrics documents evicted past [SeenCacheCeilings.lyrics] or [SeenCacheCeilings.lyricsBytes],
     * least recently accessed first, never a pinned track's and never the document just [written]
     * (the read that wrote it publishes it next). Past either bound the store is brought one per
     * cent below it, so a store at its bound does not evict on every write.
     */
    private fun evictLyricsInTransaction(written: String): List<String> {
        val lyricsQueries = database.lyricsCacheQueries
        var count = lyricsQueries.countLyrics(serverId).executeAsOne()
        var bytes = lyricsQueries.sumLyricsBytes(serverId).executeAsOne()
        if (count <= ceilings.lyrics && bytes <= ceilings.lyricsBytes) return emptyList()
        val countTarget = if (count > ceilings.lyrics) ceilings.lyrics - maxOf(1L, ceilings.lyrics / 100) else count
        val bytesTarget =
            if (bytes > ceilings.lyricsBytes) ceilings.lyricsBytes - maxOf(1L, ceilings.lyricsBytes / 100) else bytes
        val evicted = mutableListOf<String>()
        while (count > countTarget || bytes > bytesTarget) {
            // A bounded batch per query: every candidate read is either deleted or ends the loop,
            // and a deleted one is not read again.
            val batch = lyricsQueries.selectEvictableLyrics(serverId, written, LYRICS_EVICTION_BATCH).executeAsList()
            if (batch.isEmpty()) break
            for (candidate in batch) {
                if (count <= countTarget && bytes <= bytesTarget) break
                lyricsQueries.deleteLyrics(serverId, candidate.raw_id)
                evicted += candidate.raw_id
                count -= 1
                bytes -= candidate.stored_bytes
            }
        }
        return evicted
    }

    // ---- Mapping --------------------------------------------------------------------------------

    private fun Cache_list.toState() = CachedListState(
        listKey = list_key,
        windowEpoch = window_epoch,
        folderIds = folder_ids?.let(::decodeIdSet),
        firstLoadedOffset = first_loaded_offset.toInt(),
        endLoadedOffset = end_loaded_offset.toInt(),
        total = total?.toInt(),
        coverage = CacheCoverage.fromWireName(coverage),
        fetchedAtWall = fetched_at_wall,
        lastAccessWall = last_access_wall,
        issueSeq = issue_seq,
    )

    private fun Cache_artist.toCached() = CachedArtist(
        CacheArtistRecord(
            rawId = raw_id,
            name = name,
            albumCount = album_count?.toInt(),
            artworkKey = artwork_key,
            userState = CacheUserState(starred.asBoolean(), starred_at, user_rating?.toInt(), play_count, played),
            added = added,
        ),
        CacheRowState(fetched_at_wall, fetched_epoch, issue_seq, last_access_wall, gone == 1L),
    )

    private fun Cache_album.toCached(credits: List<CacheCredit>) = CachedAlbum(
        CacheAlbumRecord(
            rawId = raw_id,
            title = title,
            credits = credits,
            year = year?.toInt(),
            genre = genre,
            durationMilliseconds = duration_milliseconds,
            songCount = song_count?.toInt(),
            artworkKey = artwork_key,
            userState = CacheUserState(starred.asBoolean(), starred_at, user_rating?.toInt(), play_count, played),
            releaseTypes = releaseMetadata(raw_id).types,
            originalReleaseDate = releaseMetadata(raw_id).originalDate,
            releaseDate = releaseMetadata(raw_id).editionDate,
            added = added,
        ),
        CacheRowState(fetched_at_wall, fetched_epoch, issue_seq, last_access_wall, gone == 1L),
        detailComplete = detail_complete == 1L,
        detailFetchedEpoch = detail_fetched_epoch,
    )

    // A legacy or incomplete track can name its artist without supplying an id. Resolve the
    // name against this binding at read time so a later, second artist with the same name
    // withdraws the link. The artist-name index narrows the lookup; the displayed spelling
    // must also agree. No derived identity is written to the credit table.
    internal fun artistLinkFor(credit: CacheCredit?): String? {
        if (credit == null || credit.name.isBlank()) return null
        return credit.artistRawId ?: queries.selectArtistsWithExactCreditName(serverId, normalizeSearchText(credit.name), credit.name)
            .executeAsList().singleOrNull()
    }

    private fun Cache_track.toRecord(credits: List<CacheCredit>): CacheTrackRecord? = title?.let {
        CacheTrackRecord(
            rawId = raw_id,
            albumRawId = album_raw_id,
            title = it,
            albumTitle = album_title,
            credits = credits,
            discNumber = disc_number?.toInt(),
            trackNumber = track_number?.toInt(),
            durationMilliseconds = duration_milliseconds,
            sourceContainer = source_container?.let(::audioContainerFromCacheWireName),
            atmos = atmos == 1L,
            trackGainDb = track_gain_db, trackPeak = track_peak, genre = genre, added = added,
            artworkKey = artwork_key,
            userState = CacheUserState(starred.asBoolean(), starred_at, user_rating?.toInt(), play_count, played),
        )
    }

    private fun Cache_track.toCached(
        credits: List<CacheCredit>,
        artistLink: String? = artistLinkFor(credits.firstOrNull()),
    ) = CachedTrack(
        record = toRecord(credits),
        rawId = raw_id,
        row = CacheRowState(fetched_at_wall, fetched_epoch, issue_seq, last_access_wall, gone == 1L),
        artistLinkRawId = artistLink,
        metadataMissing = metadata_missing == 1L,
        userState = CacheUserState(starred.asBoolean(), starred_at, user_rating?.toInt(), play_count, played),
    )

    private fun Cache_playlist.toCached() = CachedPlaylist(
        CachePlaylistRecord(
            raw_id, name, song_count?.toInt(), duration_milliseconds, owner, artwork_key,
            comment, is_public?.let { it == 1L }, readonly?.let { it == 1L },
            owner_name, in_library?.let { it == 1L }, shared?.let { it == 1L },
            may_rename?.let { it == 1L }, may_publish?.let { it == 1L }, may_delete?.let { it == 1L },
            people?.toInt(), playlistPeople(people_names), isNew = is_new == 1L,
            created = created, changed = changed, played = played, playCount = play_count,
        ),
        CacheRowState(fetched_at_wall, fetched_epoch, issue_seq, last_access_wall, gone == 1L),
        detailComplete = detail_complete == 1L,
    )
}

private const val SMART_PLAYLISTS = "smartPlaylists"

/** `cache_playlist.is_new` of a playlist opened here that the server still calls new. */
private const val PLAYLIST_OPENED = 2L

/** The list key under which a playlist's ordered entries are cached (duplicates kept, §18.6). */
internal fun playlistDetailListKey(playlistRawId: String): String =
    canonicalListKey("getPlaylist", mapOf("id" to playlistRawId))

private fun playlistRawIdOfDetailKey(listKey: String): String? {
    val prefix = "getPlaylist?id="
    if (!listKey.startsWith(prefix) || listKey.indexOf('&') >= 0) return null
    return decodeListKeyComponent(listKey.removePrefix(prefix))
}

/**
 * The list key of spec §16.9: the endpoint plus its sorted non-credential parameters, excluding
 * paging and protocol parameters. Components are percent-encoded so that an opaque id containing
 * `&` or `=` cannot make two different requests share a key.
 */
internal fun canonicalListKey(endpoint: String, parameters: Map<String, String>): String {
    val kept = parameters.entries
        .filter { it.key !in LIST_KEY_EXCLUDED_PARAMETERS }
        .sortedBy { it.key }
    if (kept.isEmpty()) return endpoint
    return endpoint + "?" + kept.joinToString("&") { entry ->
        encodeListKeyComponent(entry.key) + "=" + encodeListKeyComponent(entry.value)
    }
}

private val LIST_KEY_EXCLUDED_PARAMETERS = setOf("offset", "size", "count", "u", "t", "s", "p", "apiKey", "v", "c", "f")

private fun encodeListKeyComponent(value: String): String = buildString {
    value.forEach { character ->
        when (character) {
            '%', '&', '=', '?' -> append('%').append(character.code.toString(16).uppercase().padStart(2, '0'))
            else -> append(character)
        }
    }
}

private fun decodeListKeyComponent(value: String): String =
    value.replace("%3F", "?").replace("%3D", "=").replace("%26", "&").replace("%25", "%")

internal fun encodeIdSet(ids: Set<String>): String = JsonArray(ids.sorted().map(::JsonPrimitive)).toString()

internal fun decodeIdSet(encoded: String): Set<String> =
    LIBRARY_JSON.parseToJsonElement(encoded).jsonArray.mapTo(mutableSetOf()) { it.jsonPrimitive.content }

private fun Boolean?.asFlag(): Long? = this?.let { if (it) 1L else 0L }

private fun Long?.asBoolean(): Boolean? = this?.let { it == 1L }

private fun CreditRole.cacheWireName(): String = when (this) {
    CreditRole.Artist -> "artist"
    CreditRole.AlbumArtist -> "album_artist"
}

private fun creditRoleFromCacheWireName(value: String): CreditRole = when (value) {
    "artist" -> CreditRole.Artist
    "album_artist" -> CreditRole.AlbumArtist
    else -> error("unknown credit role")
}

internal fun AudioContainer.cacheWireName(): String = when (this) {
    AudioContainer.Mp3 -> "mp3"
    AudioContainer.Mp4 -> "mp4"
    AudioContainer.Wav -> "wav"
    AudioContainer.Flac -> "flac"
    AudioContainer.Ogg -> "ogg"
    AudioContainer.AdtsAac -> "adts_aac"
    AudioContainer.Other -> "other"
}

internal fun audioContainerFromCacheWireName(value: String): AudioContainer? =
    AudioContainer.entries.firstOrNull { it.cacheWireName() == value }

/**
 * Normalizes seen-cache rows that carry no normalized search text — rows seeded on upgrade from a
 * mirror that was never backfilled. Idempotent: it selects only rows with a NULL column.
 */
internal fun backfillSeenCacheNormalization(database: DulcetDatabase) {
    val queries = database.seenCacheQueries
    queries.selectArtistsMissingNormalization().executeAsList().forEach {
        queries.updateArtistNormalization(normalizeSearchText(it.name), it.server_id, it.raw_id)
    }
    queries.selectAlbumsMissingNormalization().executeAsList().forEach {
        queries.updateAlbumNormalization(normalizeSearchText(it.title), it.server_id, it.raw_id)
    }
    queries.selectTracksMissingNormalization().executeAsList().forEach {
        queries.updateTrackNormalization(
            normalizeSearchText(it.title.orEmpty()),
            normalizeSearchText(it.album_title.orEmpty()),
            it.server_id,
            it.raw_id,
        )
    }
    queries.selectCreditsMissingNormalization().executeAsList().forEach {
        queries.updateCreditNormalization(
            normalizeSearchText(it.name),
            it.server_id,
            it.owner_kind,
            it.owner_raw_id,
            it.role,
            it.ordinal,
        )
    }
}

private fun SelectListAlbumRows.asTable() = Cache_album(server_id, raw_id, title, normalized_title, artist_name, artist_raw_id, year, genre, duration_milliseconds, song_count, artwork_key, starred, starred_at, user_rating, play_count, played, detail_complete, detail_issue_seq, detail_fetched_epoch, fetched_at_wall, fetched_epoch, issue_seq, last_access_wall, gone, added)
private fun SelectListArtistRows.asTable() = Cache_artist(server_id, raw_id, name, normalized_name, album_count, artwork_key, starred, starred_at, user_rating, fetched_at_wall, fetched_epoch, issue_seq, last_access_wall, gone, added, played, play_count)
private fun SelectListTrackRows.asTable() = Cache_track(server_id, raw_id, album_raw_id, album_ordinal, title, normalized_title, album_title, normalized_album_title, artist_name, artist_raw_id, disc_number, track_number, duration_milliseconds, source_container, artwork_key, starred, starred_at, user_rating, play_count, played, fetched_at_wall, fetched_epoch, issue_seq, last_access_wall, gone, metadata_missing, atmos, track_gain_db, track_peak, genre, added)
private fun SelectListPlaylistRows.asTable() = Cache_playlist(server_id, raw_id, name, song_count, duration_milliseconds, owner, artwork_key, detail_complete, detail_issue_seq, fetched_at_wall, fetched_epoch, issue_seq, last_access_wall, gone, comment, is_public, readonly, owner_name, in_library, shared, may_rename, may_publish, may_delete, people, added_by, people_names, is_new, created, changed, played, play_count)

private fun Boolean.toLong(): Long = if (this) 1L else 0L
