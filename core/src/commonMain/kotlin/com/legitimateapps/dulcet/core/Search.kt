package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.math.abs
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark

public enum class SearchResultType {
    Track,
    Album,
    Artist,
}

public data class SearchResultItem(
    val id: ProviderItemId,
    val type: SearchResultType,
    val title: String,
    val credits: List<Credit>,
    val albumTitle: String?,
    val year: Int?,
    val duration: Duration?,
    val discNumber: Int?,
    val trackNumber: Int?,
    val sourceContainer: AudioContainer?,
    val mediaSourceId: String?,
    val artworkKey: String?,
    val albumRawId: String? = null,
    val atmos: Boolean = false,
    val trackGainDb: Double? = null,
    val trackPeak: Double? = null,
    val sourceBitRateKbps: Int? = null,
)

public data class SearchPageRequest(
    val providerInstanceId: String,
    val normalizedBaseUrl: String,
    val username: String,
    val password: String,
    val allowLocalHttp: Boolean,
    val query: String,
    val artistCount: Int,
    val artistOffset: Int,
    val albumCount: Int,
    val albumOffset: Int,
    val trackCount: Int,
    val trackOffset: Int,
) {
    init {
        require(providerInstanceId.isNotBlank())
        require(query.isNotBlank())
        require(
            listOf(
                artistCount,
                artistOffset,
                albumCount,
                albumOffset,
                trackCount,
                trackOffset,
            ).all { it >= 0 },
        )
    }

    override fun toString(): String = "SearchPageRequest(<redacted>)"
}

public data class SearchPage(
    val results: List<SearchResultItem>,
    val artistResultCount: Int,
    val albumResultCount: Int,
    val trackResultCount: Int,
    /** Raw rows consumed before display deduplication; offsets and fullness use these units. */
    val artistConsumedRowCount: Int,
    val albumConsumedRowCount: Int,
    val trackConsumedRowCount: Int,
    val artistHasMore: Boolean,
    val albumHasMore: Boolean,
    val trackHasMore: Boolean,
)

public sealed interface SearchPageResult {
    data class Loaded(val page: SearchPage) : SearchPageResult
    data class Failed(val error: DomainError) : SearchPageResult
}

internal data class SearchEndpointResponse(
    val statusCode: Int,
    val body: String,
    val redactedUrl: String,
    val retryAfter: String? = null,
)

internal fun interface SearchEndpointTransport {
    suspend fun request(parameters: Map<String, String>): SearchEndpointResponse
}

public class ServerSearch private constructor(
    private val transportFactory: (SearchPageRequest) -> SearchEndpointTransport,
) {
    public constructor(
        saltSource: SaltSource? = null,
        logSink: LogSink? = null,
        hostResolver: HostResolver = systemHostResolver(),
    ) : this(
        transportFactory = { request ->
            KtorSearchEndpointTransport(request, saltSource, logSink, hostResolver)
        },
    )

    internal constructor(transport: SearchEndpointTransport) : this({ transport })

    public suspend fun search(request: SearchPageRequest): SearchPageResult {
        val transport = transportFactory(request)
        return try {
            val response = transport.request(request.parameters())
            readBusyStatus(response.statusCode, response.retryAfter, response.body)?.let { throw SearchRequestFailure(it) }
            val envelope = parseSearchEnvelope(response.body)
                ?: throw SearchRequestFailure(statusWithoutEnvelope(response.statusCode, response.retryAfter))
            if (envelope.status != "ok") {
                val error = envelope.payload["error"] as? JsonObject
                val code = error.searchInt("code") ?: -1
                val message = error?.searchString("message").orEmpty()
                throw SearchRequestFailure(
                    AccountConnectionContract.mapSubsonicError(
                        code,
                        message,
                        response.redactedUrl,
                    ),
                )
            }
            val parsed = parseResults(request.providerInstanceId, envelope.payload)
            KnownSourceBitRates.shared.rememberAll(
                request.providerInstanceId,
                parsed.tracks.mapNotNull { t -> t.sourceBitRateKbps?.let { t.id.rawId to it } },
            )
            SearchPageResult.Loaded(
                SearchPage(
                    results = rankResults(request.query, parsed.all),
                    artistResultCount = parsed.artists.size,
                    albumResultCount = parsed.albums.size,
                    trackResultCount = parsed.tracks.size,
                    artistConsumedRowCount = parsed.rawArtistCount,
                    albumConsumedRowCount = parsed.rawAlbumCount,
                    trackConsumedRowCount = parsed.rawTrackCount,
                    artistHasMore = request.artistCount > 0 &&
                        parsed.rawArtistCount == request.artistCount,
                    albumHasMore = request.albumCount > 0 &&
                        parsed.rawAlbumCount == request.albumCount,
                    trackHasMore = request.trackCount > 0 &&
                        parsed.rawTrackCount == request.trackCount,
                ),
            )
        } catch (_: CancellationException) {
            SearchPageResult.Failed(DomainError.Transport.Cancelled)
        } catch (failure: SearchRequestFailure) {
            SearchPageResult.Failed(failure.error)
        } catch (failure: AuthenticatedEndpointFailure) {
            SearchPageResult.Failed(failure.error)
        } catch (failure: Throwable) {
            SearchPageResult.Failed(mapAccountConnectionFailure(failure))
        } finally {
            (transport as? AutoCloseableSearchTransport)?.close()
        }
    }
}

/**
 * Merges an already-visible local result set with a later server result set.
 *
 * A server row replaces the local row with the same provider-scoped opaque id in place. Local-only
 * rows retain their position, and server-only rows append in server order. IDs are compared as
 * strings through [ProviderItemId]; they are never parsed as numbers.
 */
public fun mergeSearchResults(
    localResults: List<SearchResultItem>,
    serverResults: List<SearchResultItem>,
): List<SearchResultItem> {
    val serverById = serverResults.associateBy(SearchResultItem::id)
    val emittedIds = mutableSetOf<ProviderItemId>()
    return buildList {
        localResults.forEach { local ->
            if (emittedIds.add(local.id)) add(serverById[local.id] ?: local)
        }
        serverById.values.forEach { server ->
            if (emittedIds.add(server.id)) add(server)
        }
    }
}

/** Two durations this close are one recording: a re-encode or a retag moves a length slightly. */
private const val RECORDING_DURATION_SLACK_MILLIS = 3_000L

/**
 * What makes two track rows the same recording for search's one-row-per-song rule (§16.15):
 * normalized title, primary artist, album title, disc (missing = 1) and track number. Null when the
 * row cannot say — a row with no track number, or with an empty title, artist or album, is never a
 * copy of anything, because every unknown would otherwise match every other unknown.
 */
internal data class RecordingKey(
    val title: String,
    val primaryArtist: String,
    val albumTitle: String,
    val discNumber: Int,
    val trackNumber: Int,
) {
    companion object {
        fun of(item: SearchResultItem): RecordingKey? {
            if (item.type != SearchResultType.Track) return null
            val title = item.title.normalizedUnlessEmpty() ?: return null
            val artist = item.primaryArtistName() ?: return null
            val album = item.albumTitle?.normalizedUnlessEmpty() ?: return null
            val trackNumber = item.trackNumber ?: return null
            return RecordingKey(title, artist, album, item.discNumber ?: 1, trackNumber)
        }
    }
}

private fun String.normalizedUnlessEmpty(): String? =
    normalizeSearchText(this).takeIf(String::isNotEmpty)

/** The first credited artist, or the album artist when the row states no artist credit. */
private fun SearchResultItem.primaryArtistName(): String? =
    (credits.firstOrNull { it.role == CreditRole.Artist }
        ?: credits.firstOrNull { it.role == CreditRole.AlbumArtist })
        ?.name?.normalizedUnlessEmpty()

/**
 * Whether [this] and [other] are the same recording (§16.15): equal [RecordingKey]s, and durations
 * within [RECORDING_DURATION_SLACK_MILLIS] of each other when both are known.
 */
internal fun SearchResultItem.sameRecordingAs(other: SearchResultItem): Boolean {
    val key = RecordingKey.of(this) ?: return false
    if (key != RecordingKey.of(other)) return false
    val mine = duration?.inWholeMilliseconds
    val theirs = other.duration?.inWholeMilliseconds
    return mine == null || theirs == null || abs(mine - theirs) <= RECORDING_DURATION_SLACK_MILLIS
}

// ---- Search in a reader (spec §16.15) ----------------------------------------------------------------

/** §18.1's timing and paging. The debounce and the two-character minimum are core policy. */
internal data class LibrarySearchConfig(
    val debounceMillis: Long = 250,
    val minimumServerQueryLength: Int = 2,
    /** Rows asked of `search3` per type. */
    val serverPageSize: Int = 30,
    /**
     * How long a query waits for the server's answer, from when its request is due, before it says
     * `deviceServerFailed(timeout)` (spec §16.15). The request is not abandoned: an answer arriving
     * later still replaces that label. The wait for a free request slot counts, because the person
     * is waiting through it too. The figure is ASSUMED.
     */
    val serverAnswerDeadlineMillis: Long = 8_000,
    val searchLyrics: Boolean = false,
) {
    init {
        require(debounceMillis >= 0)
        require(minimumServerQueryLength >= 1)
        require(serverPageSize in 1..500)
        require(serverAnswerDeadlineMillis > 0)
    }
}

/** Where one result row came from. A row the server returned is [Server] even if it was also local. */
internal enum class SearchResultSource {
    /** The server's search returned it in this query. */
    Server,

    /** Found in what this device has seen, and not (or not yet) returned by the server. */
    Device,
}

/**
 * The honest scope of a whole result list (§16.15). The counts are the seen-cache's own, so "no
 * match" can be told from "no match among what this device has seen".
 */
internal sealed interface SearchScope {
    /** The server search completed and the device's rows were merged into it. */
    data object ServerAndDevice : SearchScope

    /** Fewer than two characters, or the server request is still pending: "On this device". */
    data object DeviceWhileServerPending : SearchScope

    /** The server is unreachable: "Searching what's available offline — N albums and M tracks". */
    data class DeviceOffline(val seen: SeenCacheCounts) : SearchScope

    /**
     * The server search failed with [error]; the device's rows stand, with the device label. When
     * a quiet re-read of a query the server had already answered fails, the rows shown stay as they
     * were, and a row that answer returned keeps [SearchResultSource.Server].
     */
    data class DeviceServerFailed(val error: DomainError, val seen: SeenCacheCounts) : SearchScope
}

/**
 * One row as shells draw it. [favourite] and [rating] carry any pending local change (§16.20).
 * [playability] is set for tracks only, by the same rule as a window's track rows: `downloaded`,
 * else `streamable` while the reader is online, else `unavailableOffline` — so offline search dims
 * and badges what cannot play (§16.14). Albums and artists carry none.
 */
internal data class LibrarySearchRow(
    val item: SearchResultItem,
    val source: SearchResultSource,
    val favourite: Boolean?,
    val rating: Int?,
    val playability: LibraryPlayability? = null,
    /** How often this person has played it, from the seen-cache; breaks ties for the Top Result. */
    val playCount: Long? = null,
    /**
     * Worldwide listens, when the server states them (Dulcet Server's `dulcetListens`); null when it does not, which is
     * every other server. After the person's own listening, breaks ties for the Top Result.
     */
    val listens: Long? = null,
    /** How many albums the server has of an artist; the fuller of two artists that match alike comes first. */
    val albumCount: Int? = null,
    val lyricLine: String? = null,
    val lyricOnly: Boolean = false,
)

internal data class LibrarySearchPublication(
    /** The text as typed, for matching a publication to the field it answers. */
    val query: String,
    /** 1-based, in delivery order. */
    val sequence: Int,
    val scope: SearchScope,
    val rows: List<LibrarySearchRow>,
    /**
     * The place in [rows] of the best match for [query], or null when no row matches well enough
     * to lead (see [topResultIndex]). The rows themselves never move for it.
     */
    val topResultIndex: Int? = null,
    /** The server's answer to [query] is on its way. False when it is not asked: too few letters for it. */
    val serverPending: Boolean = false,
)

/**
 * Search as you type, over one [LibraryReader] (§16.15, §18.1).
 *
 * - **Local first, synchronously.** Every keystroke publishes the seen-cache's ranked matches
 *   before [updateQuery] returns — from the first character, and with no request issued.
 * - **Server after a pause.** Short queries normally stay local until submitted. Typing waits for
 *   [LibrarySearchConfig.debounceMillis] without another keystroke; a keystroke cancels the pending
 *   or in-flight server request, and an answer to an older query is never published.
 * - **No flicker when the server answers.** The server's rows replace the device's rows of the same
 *   opaque id in place, device-only rows keep their positions, and server-only rows append
 *   ([mergeSearchResults], unchanged from §18.1). Both halves are built from seen-cache records by
 *   one mapping, so a replaced row changes only where the server's data does. No empty or loading
 *   list is ever published between the device's rows and the merged ones.
 * - **Order, precisely.** Within one query rows never move: the device's rows are ranked once, and
 *   the server's answer replaces in place and appends. Across a keystroke the list is ranked again,
 *   over everything this device now holds — including rows the previous query's server answer wrote
 *   through — so a row appended at the bottom for one query takes its ranked place on the next. The
 *   ranker is total ([rankResultsStably]), so two rows kept across a keystroke keep their relative
 *   order unless their match tiers change or the server has stated new listens, and never reorder by
 *   arrival. The shells list rows by [rankedRows], where a server-only row stands at its rank.
 * - **One label while the server is unreachable.** Once `search3` has failed as unreachable, the
 *   device's rows for later keystrokes are published as `deviceOffline` at once rather than
 *   `deviceWhileServerPending`, so the label does not alternate on every keystroke; the server is
 *   still asked after the debounce, and its first answer restores the pending scope.
 * - **Write-through.** The server's entities are written into the seen-cache as a search read
 *   ([CacheEntitySource.Search]), so the next keystroke finds them locally. Result lists are not
 *   cached (§16.15).
 *
 * **Threading, enforced.** Every entry point is confined to the reader's own thread and checks it
 * as the reader does — a call from any other thread throws `IllegalStateException`, a facade bug.
 * Publications are delivered on the reader's thread; the platform facade hops them to the main
 * thread (§16.18, trap 17). On the reader's thread nothing throws.
 */
internal class LibrarySearchSession(
    private val reader: LibraryReader,
    private val config: LibrarySearchConfig = LibrarySearchConfig(),
    private val listener: (LibrarySearchPublication) -> Unit,
    /** Called once, by the first [close]: the owner unregisters what it registered for this search. */
    private val onClose: () -> Unit = {},
    /**
     * My Library, for a search of only that: every row then comes from the device, which holds the
     * whole of it, and no request is sent. Null answers search everything, as when this is absent.
     */
    private val library: () -> MyLibrarySearchable? = { null },
) {
    private val cache: BoundSeenCache get() = reader.cache
    private val local = SeenCacheSearch(reader.cache, ::localTrackIds)
    private var localTracks: Set<String>? = null
    private var downloadRevision = reader.downloadRevision

    /** Typing and the server's answer share one check of the files until the downloads change. */
    private fun localTrackIds(): Set<String> {
        if (downloadRevision != reader.downloadRevision) {
            downloadRevision = reader.downloadRevision
            localTracks = null
        }
        return localTracks ?: reader.downloads.localTrackRawIds(cache.serverId).also { localTracks = it }
    }

    /** Dulcet Server answers one letter with the best-known names that begin with it; others with whatever holds it. */
    private val minimumServerQueryLength: Int get() = if (reader.listsSongsByTitle) 1 else config.minimumServerQueryLength
    private var text = ""
    private var explicit = false
    private var generation = 0L
    private var serverJob: Job? = null
    private var issuedOnPath: Long? = null
    private var busyUntil: ComparableTimeMark? = null
    private var lyricsOwed = false
    private val authorized = reader.captureRequestAuthorization()

    /** Says `deviceServerFailed(timeout)` if [serverJob]'s answer is not in by the deadline. */
    private var deadlineJob: Job? = null
    private var sequence = 0
    private var closed = false
    private var scope: SearchScope = SearchScope.DeviceWhileServerPending
    private var items: List<SearchResultItem> = emptyList()
    private var lyricOnly: Set<ProviderItemId> = emptySet()
    private var lyricLines: Map<ProviderItemId, String> = emptyMap()
    private var serverIds: Set<ProviderItemId> = emptySet()

    /** What the shown rows were looked for in; null for everything. */
    private var searchedLibrary: MyLibrarySearchable? = null
    /** Reads the names a mistyped search needs, a step at a time, before someone mistypes. */
    private val namesJob: Job = reader.scope.launch { while (cache.learnSearchNames()) yield() }

    /** The last `search3` failed as unreachable, and none has succeeded since. */
    private var serverUnreachable = false

    /**
     * When the server answer now shown was read, and under which epoch; null when none is shown.
     * A reconnect leaves a current answer alone by the windows' own rule (§16.11 rule 3).
     */
    private var serverReadAt: Long? = null
    private var serverReadEpoch: String? = null

    val query: String get() = text

    val isClosed: Boolean get() = closed

    /** One keystroke: publishes the device's rows and schedules the server's. Returns false on a local failure. */
    fun updateQuery(
        value: String,
        typedAt: TimeMark = reader.config.monotonic.markNow(),
        checkCurrent: () -> Unit = {},
    ): Boolean {
        reader.checkConfined()
        try {
            query(value, typedAt, checkCurrent)
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return false
        }
    }

    private fun query(
        value: String,
        typedAt: TimeMark = reader.config.monotonic.markNow(),
        checkCurrent: () -> Unit = {},
    ) {
        if (closed) return
        checkCurrent()
        generation += 1
        cancelServerRead()
        lyricsOwed = false
        if (text.trim() != value.trim()) explicit = false
        text = value
        val trimmed = value.trim()
        val mine = library()
        searchedLibrary = mine
        val matches = local.search(trimmed, mine, checkCurrent = checkCurrent)
        val device = matches.items
        checkCurrent()
        serverIds = emptySet()
        serverReadAt = null
        serverReadEpoch = null
        items = device
        lyricLines = emptyMap()
        lyricOnly = emptySet()
        if (!reader.online) {
            scope = SearchScope.DeviceOffline(local.counts())
            publish(matches.userStates, checkCurrent)
            return
        }
        if (mine != null) {
            scope = when {
                mine.complete -> SearchScope.ServerAndDevice
                mine.error != null -> SearchScope.DeviceServerFailed(mine.error, local.counts())
                else -> SearchScope.DeviceWhileServerPending
            }
            // Not a guess from what this device happens to have seen: these rows are the library's own.
            serverIds = device.mapTo(mutableSetOf()) { it.id }
            publish(matches.userStates, checkCurrent)
            return
        }
        scope = if (serverUnreachable) SearchScope.DeviceOffline(local.counts()) else SearchScope.DeviceWhileServerPending
        publish(matches.userStates, checkCurrent)
        if (!asksServer(trimmed)) return
        val submitted = generation
        serverJob = reader.scope.launch {
            delay(config.debounceMillis - typedAt.elapsedNow().inWholeMilliseconds)
            if (submitted != generation || closed) return@launch
            startDeadline(submitted)
            readPage(trimmed, submitted) { outcome ->
                adopt(outcome, items, ::mergeSearchResults)
            }
        }
    }

    private fun asksServer(trimmed: String): Boolean {
        if (explicit) return trimmed.isNotEmpty()
        if (normalizeSearchText(trimmed).isEmpty()) return false
        if (trimmed.length >= minimumServerQueryLength) return true
        return when (trimmed.singleOrNull()?.code ?: return false) {
            in 0x3040..0x30ff, in 0x3100..0x312f, in 0x31f0..0x31ff, in 0x3400..0x9fff,
            in 0xac00..0xd7af, in 0xf900..0xfaff, in 0xff66..0xff9f -> true
            else -> false
        }
    }

    fun submit(value: String) {
        val trimmed = value.trim()
        if (closed || trimmed.isEmpty() || trimmed != text.trim() || asksServer(trimmed)) return
        explicit = true
        updateQuery(text)
    }

    private fun cancelServerRead() {
        serverJob?.cancel()
        serverJob = null
        issuedOnPath = null
        deadlineJob?.cancel()
        deadlineJob = null
    }

    /**
     * The bound on `deviceWhileServerPending` (§16.15): a request that waits for a slot behind
     * stalled reads, or hangs until the transport's own timeout, would otherwise leave the person
     * looking at "searching the server" for as long as that takes. At the deadline the query says
     * it timed out, keeping the device's rows; the request runs on, and its answer is adopted when
     * it lands, as any answer to the current query is.
     */
    private fun startDeadline(submitted: Long) {
        deadlineJob?.cancel()
        deadlineJob = reader.scope.launch {
            delay(config.serverAnswerDeadlineMillis)
            if (submitted != generation || closed || scope != SearchScope.DeviceWhileServerPending) return@launch
            try {
                scope = SearchScope.DeviceServerFailed(DomainError.Transport.Timeout, local.counts())
                publish()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // As in updateQuery: the rows already published stand, and nothing crosses the facade.
            }
        }
    }

    /**
     * Takes a server outcome in: [merge] places the server's rows among the device's, which have
     * first been reduced to one per song ([oneRowPerSongAfterTheServerAnswers]).
     */
    private fun adopt(
        outcome: ServerOutcome,
        device: List<SearchResultItem>,
        merge: (device: List<SearchResultItem>, server: List<SearchResultItem>) -> List<SearchResultItem>,
    ) {
        when (outcome) {
            is ServerOutcome.Read -> {
                serverUnreachable = false
                serverIds = outcome.items.mapTo(mutableSetOf()) { it.id }
                items = withoutNeedlessGuesses(merge(oneRowPerSongAfterTheServerAnswers(device, outcome.items), outcome.items))
                serverReadAt = outcome.readAt
                serverReadEpoch = outcome.epochKey
                scope = SearchScope.ServerAndDevice
            }
            is ServerOutcome.Failed -> {
                serverUnreachable = outcome.error == DomainError.Transport.Unreachable
                scope = if (outcome.error == DomainError.Transport.Unreachable || !reader.online) {
                    SearchScope.DeviceOffline(local.counts())
                } else {
                    SearchScope.DeviceServerFailed(outcome.error, local.counts())
                }
            }
        }
    }

    /** The device alone found hardly anything and guessed at typing mistakes; the server's answer can make that needless. */
    private fun withoutNeedlessGuesses(rows: List<SearchResultItem>): List<SearchResultItem> {
        val query = text.trim()
        val normalized = nameSearchKey(query)
        val typed = TypedName(query)
        val ranks = rows.associate { it.id to matchRank(normalized, it, typed) }
        // The artist of a search that nothing here answered, while the server did.
        if (serverIds.isNotEmpty() && rows.any { it.id !in serverIds && ranks[it.id] == TypedName.HELD_NAME_RANK }) {
            return rows.filter { it.id in serverIds || ranks[it.id] != TypedName.HELD_NAME_RANK && ranks[it.id] != TypedName.UNEXPLAINED_RANK }
        }
        val guesses = rows.filter { ranks.getValue(it.id) >= TypedName.TYPO_RANK }.mapTo(HashSet()) { it.id }
        if (guesses.isEmpty() || rows.size - guesses.size < SearchTypos.ENOUGH_ROWS) return rows
        return rows.filter { it.id in serverIds || it.id !in guesses }
    }

    /** Runs the current query again, as if retyped: on request. */
    fun refresh(): Boolean {
        reader.checkConfined()
        return updateQuery(text)
    }

    /** Something was added to My Library or taken out: a search of it answers again when that changes its rows. */
    fun libraryChanged() {
        reader.checkConfined()
        if (closed || text.isBlank()) return
        try {
            if (library() != searchedLibrary) query(text)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // As in updateQuery: the rows already published stand, and nothing crosses the facade.
        }
    }

    /** Reapply the recording choices to the current answer without disturbing a request in flight. */
    private fun refreshDeviceMatches() {
        val device = local.search(text, searchedLibrary).items
        if (serverReadAt == null) {
            items = device
            if (searchedLibrary != null) serverIds = device.mapTo(mutableSetOf()) { it.id }
            return
        }
        val server = items.filter { it.id in serverIds && it.id !in lyricOnly }
        val lyrics = items.filter { it.id in lyricOnly }
        val kept = oneRowPerSongAfterTheServerAnswers(device, server)
        items = withoutNeedlessGuesses(keepPositions(kept.filterNot { it.id in lyricOnly }, server)) + lyrics
    }

    /** Recomputes local playability for already-published rows without reading the server. */
    fun republishLocalPlayability() {
        reader.checkConfined()
        if (closed) return
        try {
            if (downloadRevision != reader.downloadRevision && text.isNotBlank()) refreshDeviceMatches()
            publish()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // As in updateQuery: the rows already published stand, and nothing crosses the facade.
        }
    }

    /**
     * The reader's visible-surface hook: the reader went offline, or a reconnect is revalidating
     * the screen (§16.14 step 3). Never throws.
     *
     * - **Offline:** the query re-runs on the device at once, under `deviceOffline`.
     * - **A server answer is shown and current** — read within
     *   [LibraryReaderConfig.revalidateWithinMillis] under the current epoch, the windows' own rule
     *   (§16.11 rule 3): left alone. No request, no publication.
     * - **A server answer is shown and older:** re-read QUIETLY — no debounce and no intermediate
     *   publication, so neither the label nor any row's source flips while it is in flight. Rows
     *   shown keep their positions; the answer replaces in place and appends, as within one query
     *   (§18.1), and a row that neither the server nor the device still matches is dropped. A
     *   failure keeps the rows shown and names itself in the scope.
     * - **Offline or failed while online:** retry the current query in place.
     * - **Waiting:** leave the current request and its deadline alone unless it was sent on a
     *   path the platform has since replaced. Reissue that request without changing the scope
     *   or rows. A query still in debounce or waiting for a slot can use the new path itself.
     */
    fun revalidate() {
        reader.checkConfined()
        if (closed) return
        try {
            when {
                !reader.online || library() != null -> query(text)
                scope == SearchScope.ServerAndDevice -> if (!serverAnswerIsCurrent()) reReadQuietly()
                scope == SearchScope.DeviceWhileServerPending -> {
                    val issued = issuedOnPath
                    if (issued != null && issued != reader.networkPathRevision) reReadQuietly()
                }
                else -> reReadQuietly()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // As in updateQuery: the rows already published stand, and nothing crosses the facade.
        }
    }

    internal fun retryOnForeground() {
        if (closed || serverJob?.isActive == true || searchedLibrary != null || !authorized()) return
        val error = (scope as? SearchScope.DeviceServerFailed)?.error
        if (lyricsOwed || error?.automaticRetryFloorMillis() != null || (scope is SearchScope.DeviceOffline && serverUnreachable)) {
            reReadQuietly(foregroundRetry = true)
        }
    }

    private fun serverAnswerIsCurrent(): Boolean {
        val readAt = serverReadAt ?: return false
        val epoch = reader.sessionEpoch?.key ?: return false
        return serverReadEpoch == epoch && cache.now() - readAt < reader.config.revalidateWithinMillis
    }

    private fun reReadQuietly(foregroundRetry: Boolean = false) {
        val trimmed = text.trim()
        if (!asksServer(trimmed)) {
            if (scope != SearchScope.DeviceWhileServerPending) query(text)
            return
        }
        val submitted = ++generation
        cancelServerRead()
        serverJob = reader.scope.launch {
            if (scope == SearchScope.DeviceWhileServerPending) startDeadline(submitted)
            readPage(trimmed, submitted, foregroundRetry) { outcome ->
                adopt(outcome, local.search(trimmed).items) { device, server -> keepPositions(device, server) }
            }
        }
    }

    /** The rows shown, in place, refreshed from [device] and [server]; then what is new. */
    private fun keepPositions(device: List<SearchResultItem>, server: List<SearchResultItem>): List<SearchResultItem> {
        val deviceById = device.associateBy { it.id }
        val serverIdsNow = server.mapTo(mutableSetOf()) { it.id }
        val kept = items.mapNotNull { shown -> deviceById[shown.id] ?: shown.takeIf { it.id in serverIdsNow } }
        val keptIds = kept.mapTo(mutableSetOf()) { it.id }
        return mergeSearchResults(kept + device.filter { it.id !in keptIds }, server)
    }

    /**
     * §16.15's one row per song once the server has answered: a device-only song that is the same
     * recording as a song the server returned is that song's stale copy and is dropped. What is
     * left of the device's rows is what the server did not return — and a page that filled up
     * proves nothing about the songs it left out, so those stay, as do every downloaded copy (the
     * one that plays offline) and every album and artist row.
     */
    private fun oneRowPerSongAfterTheServerAnswers(
        device: List<SearchResultItem>,
        server: List<SearchResultItem>,
    ): List<SearchResultItem> {
        val returned = server.filter { it.type == SearchResultType.Track && RecordingKey.of(it) != null }
        if (returned.isEmpty()) return device
        val downloaded = if (device.any { it.type == SearchResultType.Track }) {
            runCatching { localTrackIds() }.getOrDefault(emptySet())
        } else {
            emptySet()
        }
        return device.filter { local ->
            local.type != SearchResultType.Track ||
                local.id in serverIds ||
                local.id.rawId in downloaded ||
                returned.none(local::sameRecordingAs)
        }
    }

    /** A pending favourite or rating changed: republish if any row shows one of [rawIds]. */
    fun republishPendingChanges(rawIds: Set<String>) {
        reader.checkConfined()
        if (!closed && items.any { it.id.rawId in rawIds }) {
            try {
                publish()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // As in updateQuery: nothing crosses the facade.
            }
        }
    }

    /** Tracks learned gone from the server: drop them from the published search rows at once. */
    fun removeGoneTracks(rawIds: Set<String>) {
        reader.checkConfined()
        if (closed || rawIds.isEmpty()) return
        val remaining = items.filterNot { it.type == SearchResultType.Track && it.id.rawId in rawIds }
        if (remaining.size == items.size) return
        items = remaining
        try {
            publish()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // As in updateQuery: nothing crosses the facade.
        }
    }

    /** Idempotent; cancels the server request. Nothing is published after it. */
    fun close() {
        reader.checkConfined()
        if (closed) return
        closed = true
        namesJob.cancel()
        cancelServerRead()
        try {
            onClose()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
        }
    }

    private sealed interface ServerOutcome {
        data class Read(val items: List<SearchResultItem>, val readAt: Long, val epochKey: String?) : ServerOutcome
        data class Failed(val error: DomainError) : ServerOutcome
    }

    /** A child of the same debounced job. Publish the normal page before waiting for this optional read. */
    private suspend fun readPage(
        query: String,
        submitted: Long,
        foregroundRetry: Boolean = false,
        accept: (ServerOutcome) -> Unit,
    ) = coroutineScope {
        // A new keystroke replaces the query, but the server still asked us to wait.
        val previous = (scope as? SearchScope.DeviceServerFailed)?.error
        val retry = foregroundRetry || previous is DomainError.Server.Busy || previous?.isGatewayFailure == true
        busyUntil?.let { delay(-it.elapsedNow()) }
        if (!authorized() || (retry && !reader.foreground)) return@coroutineScope
        val lyrics = if (config.searchLyrics && query.splitToSequence(' ', '\t', '\n', '\r')
                .filter { word -> word.any(Char::isLetterOrDigit) }.take(3).count() == 3
        ) async { readLyrics(query, submitted) } else null
        var outcome = readServer(query, retry)
        var floor = LIBRARY_BUSY_FLOOR
        while (submitted == generation && !closed) {
            val error = (outcome as? ServerOutcome.Failed)?.error ?: break
            if (error !is DomainError.Server.Busy && !error.isGatewayFailure) break
            deadlineJob?.cancel()
            accept(outcome)
            publish()
            floor = waitForRetry(error, floor, submitted)
            outcome = readServer(query, retry = true)
        }
        if (submitted != generation || closed) return@coroutineScope
        deadlineJob?.cancel()
        deadlineJob = null
        if (outcome is ServerOutcome.Read) {
            lyricLines = emptyMap()
            lyricOnly = emptySet()
        }
        accept(outcome)
        publish()
        if (outcome !is ServerOutcome.Read) {
            lyrics?.cancel()
            return@coroutineScope
        }
        val matches = lyrics?.await().orEmpty()
        if (matches.isEmpty() || submitted != generation || closed) return@coroutineScope
        val shown = items.mapTo(mutableSetOf()) { it.id }
        val extra = matches.keys.filterNot { it.id in shown }
        lyricOnly = extra.mapTo(mutableSetOf()) { it.id }
        lyricLines = matches.mapKeys { it.key.id }
        serverIds = serverIds + lyricLines.keys
        items = items + extra
        publish()
    }

    private suspend fun waitForRetry(error: DomainError, floor: Duration, submitted: Long): Duration {
        val wait = ((error as? DomainError.Server.Busy)?.retryAfter ?: floor).coerceIn(floor, LIBRARY_BUSY_CAP)
        val until = reader.config.monotonic.markNow() + wait
        if (error is DomainError.Server.Busy) busyUntil = maxOf(busyUntil ?: until, until)
        if (closed || submitted != generation || !reader.foreground || !authorized()) throw CancellationException("This search is over")
        delay(wait)
        // The other half of this search may have been given a longer wait.
        busyUntil?.let { delay(-it.elapsedNow()) }
        if (closed || submitted != generation || !reader.foreground || !authorized()) throw CancellationException("This search is over")
        return (floor * 2).coerceAtMost(LIBRARY_BUSY_CAP)
    }

    private suspend fun readLyrics(query: String, submitted: Long): Map<SearchResultItem, String> {
        var floor = LIBRARY_BUSY_FLOOR
        while (submitted == generation && !closed) {
            try {
                lyricsOwed = false
                if (1 !in reader.readOpenSubsonicExtensions()["dulcetLyricsSearch"].orEmpty()) return emptyMap()
                val epoch = reader.sessionEpoch?.key
                val sent = reader.sendChecked("searchDulcetLyrics", mapOf("query" to query, "count" to "20", "offset" to "0"))
                val songs = parseReaderLyricsSearch(sent.response.body)
                if (songs.isEmpty()) return emptyMap()
                val tracks = songs.map { completeSearchTrack(it.first) }
                cache.writeEntities(CacheWriteStamp(sent.issueSeq, cache.now(), epoch), CacheEntitySource.Search, CacheEntities(tracks = tracks))
                cache.evictIfNeeded()
                return tracks.indices.associate { tracks[it].toSearchResult(cache.serverId) to songs[it].second }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                val error = (failure as? LibraryRequestFailure)?.error ?: return emptyMap()
                if (submitted != generation || (error !is DomainError.Server.Busy && !error.isGatewayFailure)) return emptyMap()
                lyricsOwed = true
                floor = waitForRetry(error, floor, submitted)
            }
        }
        return emptyMap()
    }

    private suspend fun readServer(query: String, retry: Boolean): ServerOutcome {
        val epochKey = reader.sessionEpoch?.key
        return try {
            val size = config.serverPageSize.toString()
            // The issue sequence is taken as the request is SENT (LibraryReader.send), so a slower
            // answer never overwrites a newer read.
            val parameters = linkedMapOf(
                "query" to query,
                "artistCount" to size, "artistOffset" to "0",
                "albumCount" to size, "albumOffset" to "0",
                "songCount" to size, "songOffset" to "0",
            )
            val sent = reader.send(
                "search3", parameters, issued = {
                    // A slot may have opened after the account or the foreground changed.
                    if (!authorized() || closed || (retry && !reader.foreground)) throw CancellationException("This search is over")
                    issuedOnPath = reader.networkPathRevision
                },
            ).requireOk("search3", parameters)
            val parsed = parseReaderSearch3(sent.response.body)
            val entities = parsed.copy(tracks = parsed.tracks.map(::completeSearchTrack))
            cache.writeEntities(CacheWriteStamp(sent.issueSeq, cache.now(), epochKey), CacheEntitySource.Search, entities)
            cache.evictIfNeeded()
            cache.rememberListens(parseReaderSearch3Listens(sent.response.body), sent.issueSeq)
            val provider = cache.serverId
            ServerOutcome.Read(
                rankResultsStably(
                    query,
                    entities.artists.map { it.toSearchResult(provider) } +
                        entities.albums.map { it.toSearchResult(provider) } +
                        entities.tracks.map { it.toSearchResult(provider) },
                    artists = { id -> entities.artists.firstOrNull { it.rawId == id }.standing(cache.artistListens(id)) },
                    albumListens = cache::albumListens,
                ) { id -> SongStanding(cache.listens(id), entities.tracks.firstOrNull { it.rawId == id }?.userState?.playCount) },
                readAt = cache.now(),
                epochKey = epochKey,
            )
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Throwable) {
            ServerOutcome.Failed(failure.asReaderError())
        }
    }

    /** A sparse search hit can omit recording details we already know for this same song. */
    private fun completeSearchTrack(track: CacheTrackRecord): CacheTrackRecord {
        if (!track.albumTitle.isNullOrBlank() && track.albumRawId != null && track.artworkKey != null) return track
        val previous = cache.track(track.rawId)?.takeUnless { it.row.gone }?.record ?: return track
        val albumId = track.albumRawId ?: previous.albumRawId
        if (albumId != previous.albumRawId) return track
        return track.copy(
            albumRawId = albumId,
            albumTitle = track.albumTitle?.takeIf(String::isNotBlank) ?: previous.albumTitle,
            artworkKey = track.artworkKey ?: previous.artworkKey,
        )
    }

    private fun publish(
        userStates: Map<CacheListMember, CacheUserState> = emptyMap(),
        checkCurrent: () -> Unit = {},
    ) {
        if (closed) return
        checkCurrent()
        val pending = reader.overlay.pending(cache.serverId, items.mapTo(mutableSetOf()) { it.member() })
        val downloaded = if (items.any { it.type == SearchResultType.Track }) {
            localTrackIds()
        } else {
            emptySet()
        }
        // Offline, an album or an artist says honestly whether anything of it will play: it does
        // when at least one of its songs is on this device (§16.14). A download index that cannot
        // be read leaves them unmarked rather than stopping the results.
        val offline = !reader.songsCanStream && items.any { it.type != SearchResultType.Track }
        val local = if (offline) {
            if (items.any { it.type == SearchResultType.Track }) downloaded
            else runCatching { localTrackIds() }.getOrNull()
        } else null
        val playableAlbums = mutableSetOf<String>()
        val playableArtists = mutableSetOf<String>()
        if (local != null) {
            local.mapNotNull { cache.track(it)?.record }.forEach { track ->
                val album = track.albumRawId?.let(cache::album)?.record
                track.albumRawId?.let(playableAlbums::add)
                (album?.credits.orEmpty() + track.credits).mapNotNullTo(playableArtists) { it.artistRawId }
            }
        }
        val albums = mutableMapOf<String, CacheAlbumRecord?>()
        val rows = items.map { result ->
            checkCurrent()
            val item = if (result.type == SearchResultType.Track &&
                (result.albumTitle.isNullOrBlank() || result.artworkKey == null)
            ) {
                val album = result.albumRawId?.let { id ->
                    if (id !in albums) albums[id] = cache.album(id)?.takeUnless { it.row.gone }?.record
                    albums[id]
                }
                result.copy(
                    albumTitle = result.albumTitle?.takeIf(String::isNotBlank) ?: album?.title,
                    artworkKey = result.artworkKey ?: album?.artworkKey,
                )
            } else result
            val member = item.member()
            val state = userStates[member] ?: userState(item)
            val overlay = pending[member]
            LibrarySearchRow(
                item = item,
                lyricLine = lyricLines[item.id],
                lyricOnly = item.id in lyricOnly,
                source = if (item.id in serverIds) SearchResultSource.Server else SearchResultSource.Device,
                favourite = overlay?.starred ?: state?.starred,
                rating = overlay?.userRating ?: state?.userRating,
                playCount = state?.playCount,
                listens = when (item.type) {
                    SearchResultType.Track -> cache.listens(item.id.rawId)
                    SearchResultType.Album -> cache.albumListens(item.id.rawId)
                    SearchResultType.Artist -> cache.artistListens(item.id.rawId)
                },
                albumCount = if (item.type == SearchResultType.Artist) cache.artist(item.id.rawId)?.record?.albumCount else null,
                playability = when {
                    item.type == SearchResultType.Track -> reader.trackPlayability(item.id.rawId, downloaded)
                    local == null -> null
                    item.id.rawId in (if (item.type == SearchResultType.Album) playableAlbums else playableArtists) ->
                        LibraryPlayability.Downloaded
                    else -> LibraryPlayability.UnavailableOffline
                },
            )
        }
        checkCurrent()
        val top = topResultIndex(text, rows.dropLastWhile { it.lyricOnly })
            ?: rows.indexOfFirst { it.lyricLine != null }.takeIf { it >= 0 }
        checkCurrent()
        sequence += 1
        val serverPending = scope == SearchScope.DeviceWhileServerPending && asksServer(text.trim())
        // Both shells use the device-only empty state for a search confined to the cache.
        val shown = if (rows.isEmpty() && text.isNotBlank() && scope == SearchScope.DeviceWhileServerPending && !serverPending) {
            SearchScope.DeviceOffline(this.local.counts())
        } else scope
        listener(LibrarySearchPublication(text, sequence, shown, rows, top, serverPending = serverPending))
    }

    private fun SearchResultItem.member(): CacheListMember = CacheListMember(
        when (type) {
            SearchResultType.Artist -> CacheItemKind.Artist
            SearchResultType.Album -> CacheItemKind.Album
            SearchResultType.Track -> CacheItemKind.Track
        },
        id.rawId,
    )

    private fun userState(item: SearchResultItem): CacheUserState? = when (item.type) {
        SearchResultType.Artist -> cache.artist(item.id.rawId)?.record?.userState
        SearchResultType.Album -> cache.album(item.id.rawId)?.record?.userState
        SearchResultType.Track -> cache.track(item.id.rawId)?.userState
    }
}

private interface AutoCloseableSearchTransport {
    fun close()
}

private class KtorSearchEndpointTransport(
    request: SearchPageRequest,
    saltSource: SaltSource?,
    logSink: LogSink?,
    hostResolver: HostResolver,
) : SearchEndpointTransport, AutoCloseableSearchTransport {
    private val client = AuthenticatedEndpointClient(
        credentials = AuthenticatedEndpointCredentials(
            normalizedBaseUrl = request.normalizedBaseUrl,
            username = request.username,
            password = request.password,
            allowLocalHttp = request.allowLocalHttp,
        ),
        operationName = "search.query",
        saltSource = saltSource,
        logSink = logSink,
        hostResolver = hostResolver,
    )

    override suspend fun request(parameters: Map<String, String>): SearchEndpointResponse {
        val response = client.request("search3", parameters)
        return SearchEndpointResponse(
            statusCode = response.statusCode,
            body = response.body.decodeToString(),
            redactedUrl = response.redactedUrl,
            retryAfter = response.headers.retryAfter,
        )
    }

    override fun close() {
        client.close()
    }
}

private fun SearchPageRequest.parameters(): Map<String, String> = linkedMapOf(
    "query" to query,
    "artistCount" to artistCount.toString(),
    "artistOffset" to artistOffset.toString(),
    "albumCount" to albumCount.toString(),
    "albumOffset" to albumOffset.toString(),
    "songCount" to trackCount.toString(),
    "songOffset" to trackOffset.toString(),
)

private data class SearchEnvelope(val status: String, val payload: JsonObject)

private data class ParsedSearchResults(
    val artists: List<SearchResultItem>,
    val albums: List<SearchResultItem>,
    val tracks: List<SearchResultItem>,
    // Sizes BEFORE de-duplication (every row is parsed or the page fails, so these are the array
    // sizes). `hasMore` asks whether the server filled the page we requested, which is a question
    // about what the server sent -- not about what survives de-duplication -- and a caller's offset
    // advances by the same count. Answering from the de-duplicated size makes a full page holding a
    // repeated row read as short, and a short page means "last page", so every later page is
    // silently dropped. Spec 18.1: a server repeating a row inside one response is ASSUMED, not
    // observed; the `distinctBy` below exists for it.
    val rawArtistCount: Int,
    val rawAlbumCount: Int,
    val rawTrackCount: Int,
) {
    val all: List<SearchResultItem> get() = artists + albums + tracks
}

private val SEARCH_JSON = Json { ignoreUnknownKeys = true }

private fun parseSearchEnvelope(body: String): SearchEnvelope? = try {
    val root = SEARCH_JSON.parseToJsonElement(body) as? JsonObject ?: return null
    val payload = root["subsonic-response"] as? JsonObject ?: return null
    SearchEnvelope(payload.searchString("status") ?: return null, payload)
} catch (_: IllegalArgumentException) {
    null
}

private fun parseResults(
    providerInstanceId: String,
    payload: JsonObject,
): ParsedSearchResults {
    val container = payload["searchResult3"] as? JsonObject ?: searchMalformed()
    val artists = container.searchArrayOrEmpty("artist").map { element ->
        val artist = element as? JsonObject ?: searchMalformed()
        SearchResultItem(
            id = ProviderItemId(providerInstanceId, artist.searchRequiredOpaqueId("id")),
            type = SearchResultType.Artist,
            title = artist.searchRequiredString("name"),
            credits = emptyList(),
            albumTitle = null,
            year = null,
            duration = null,
            discNumber = null,
            trackNumber = null,
            sourceContainer = null,
            mediaSourceId = null,
            artworkKey = artist.searchOptionalOpaqueId("coverArt"),
        )
    }
    val albums = container.searchArrayOrEmpty("album").map { element ->
        val album = element as? JsonObject ?: searchMalformed()
        SearchResultItem(
            id = ProviderItemId(providerInstanceId, album.searchRequiredOpaqueId("id")),
            type = SearchResultType.Album,
            title = album.searchRequiredString("name"),
            credits = album.searchCredit(providerInstanceId, CreditRole.AlbumArtist),
            albumTitle = null,
            year = album.searchInt("year"),
            duration = album.searchDuration(),
            discNumber = null,
            trackNumber = null,
            sourceContainer = null,
            mediaSourceId = null,
            artworkKey = album.searchOptionalOpaqueId("coverArt"),
        )
    }
    val tracks = container.searchArrayOrEmpty("song").map { element ->
        val track = element as? JsonObject ?: searchMalformed()
        SearchResultItem(
            id = ProviderItemId(providerInstanceId, track.searchRequiredOpaqueId("id")),
            type = SearchResultType.Track,
            title = track.searchRequiredString("title"),
            credits = track.searchCredit(providerInstanceId, CreditRole.Artist),
            albumTitle = track.searchString("album"),
            year = track.searchInt("year"),
            duration = track.searchDuration(),
            discNumber = track.searchInt("discNumber"),
            trackNumber = track.searchInt("track"),
            sourceContainer = track.searchAudioContainer(),
            atmos = track.hasAtmosMix(),
            trackGainDb = track.songGainDb(),
            trackPeak = track.songPeak(),
            sourceBitRateKbps = track.searchInt("bitRate")?.takeIf { it > 0 },
            mediaSourceId = null,
            artworkKey = track.searchOptionalOpaqueId("coverArt"),
            albumRawId = track.searchOptionalOpaqueId("albumId"),
        )
    }
    return ParsedSearchResults(
        artists = artists.distinctBy { it.id.rawId },
        albums = albums.distinctBy { it.id.rawId },
        tracks = tracks.distinctBy { it.id.rawId },
        rawArtistCount = artists.size,
        rawAlbumCount = albums.size,
        rawTrackCount = tracks.size,
    )
}

internal fun rankResults(query: String, results: List<SearchResultItem>): List<SearchResultItem> {
    val normalizedQuery = nameSearchKey(query)
    val typed = TypedName(query)
    return results.withIndex().sortedWith(
        compareBy<IndexedValue<SearchResultItem>>(
            { matchRank(normalizedQuery, it.value, typed) },
            { typeRank(it.value.type) },
            { it.index },
        ),
    ).map(IndexedValue<SearchResultItem>::value)
}

/** What is known about how much a song is played: worldwide when the server says so, and by this person. */
internal data class SongStanding(val listens: Long?, val plays: Long?) {
    companion object { val Unknown = SongStanding(null, null) }
}

/** What puts one of two artists first whose names match alike: a favourite, then the one with more albums here. */
internal data class ArtistStanding(val favourite: Boolean, val albums: Int, val listens: Long = 0) {
    companion object { val Unknown = ArtistStanding(false, 0) }
}

internal fun CacheArtistRecord?.standing(listens: Long?): ArtistStanding =
    if (this == null) ArtistStanding.Unknown else ArtistStanding(userState.starred == true, albumCount ?: 0, listens ?: 0)

/**
 * [rankResults] with a total order: ties within a match tier and type never break on input order.
 * The reader's search uses it for both halves, so the same rows rank the same way whichever order
 * the database or the server returned them in, and a keystroke that keeps a row keeps it in the
 * same place relative to the rows it kept too.
 *
 * Songs found by their artist or album, not by their own title, all match alike. They go by
 * [standing]: worldwide listens, then this person's plays, then album order (newest album first,
 * its songs as on the record). A song that is here more than once, on its album and on a best-of,
 * stands there once, from the earliest album; its other copies follow all of these. Artists that match alike go by [artists]: "b" brings the Beatles before
 * a name from one compilation. Songs and albums that match alike by their own names go by worldwide listens too,
 * an ordinary recording before another version, songs then by this person's plays: "rad" is Radioactive before Radar. Everything else that ties goes
 * by title. The opaque id settles what is left.
 *
 * A song that has an artist's name for its title stands among that artist's songs, by listens:
 * "queen" is Bohemian Rhapsody before somebody's song called Queen, and "creep" still Radiohead's.
 */
internal fun rankResultsStably(
    query: String,
    results: List<SearchResultItem>,
    artists: (artistRawId: String) -> ArtistStanding = { ArtistStanding.Unknown },
    albumListens: (albumRawId: String) -> Long? = { null },
    standing: (trackRawId: String) -> SongStanding = { SongStanding.Unknown },
): List<SearchResultItem> {
    val normalizedQuery = nameSearchKey(query)
    val typed = TypedName(query)
    val albumYears = HashMap<String, Int>()
    results.forEach { if (it.type == SearchResultType.Album && it.year != null) albumYears[it.id.rawId] = it.year }
    // A single letter can bring most of the library here, so the comparators are made once.
    class Ranked(
        val item: SearchResultItem, val match: Int, val type: Int, val title: String,
        val listens: Long = 0, val plays: Long = 0, val year: Int = 0,
        /** A song that only carries the name searched for. */
        val carried: Boolean = false,
        val artist: ArtistStanding = ArtistStanding.Unknown,
    ) {
        /** Another copy of this song stands for it. */
        var isCopy = false
        val otherVersion by lazy(LazyThreadSafetyMode.NONE) { !carried && isOtherVersion(item) }
    }
    val byStanding = Comparator<Ranked> { a, b ->
        var order = b.listens.compareTo(a.listens)
        if (order == 0) order = b.plays.compareTo(a.plays)
        if (order == 0) order = b.year.compareTo(a.year)
        if (order == 0) order = a.item.albumTitle.orEmpty().compareTo(b.item.albumTitle.orEmpty(), ignoreCase = true)
        if (order == 0) order = a.item.albumRawId.orEmpty().compareTo(b.item.albumRawId.orEmpty())
        if (order == 0) order = (a.item.discNumber ?: 1).compareTo(b.item.discNumber ?: 1)
        if (order == 0) order = (a.item.trackNumber ?: Int.MAX_VALUE).compareTo(b.item.trackNumber ?: Int.MAX_VALUE)
        order
    }
    val matches = results.map { matchRank(normalizedQuery, it, typed) }
    val artistNamed = results.indices.any { results[it].type == SearchResultType.Artist && isOwnName(matches[it]) } &&
        results.any { it.type == SearchResultType.Track && (standing(it.id.rawId).listens ?: 0) > 0 }
    return results.mapIndexed { index, it ->
        val match = matches[index].let { own -> if (artistNamed && it.type == SearchResultType.Track && isOwnName(own)) own + 1 else own }
        val title = normalizeSearchText(it.title)
        if (it.type == SearchResultType.Artist) return@mapIndexed Ranked(it, match, typeRank(it.type), title, artist = artists(it.id.rawId))
        if (it.type == SearchResultType.Album) return@mapIndexed Ranked(it, match, typeRank(it.type), title, listens = albumListens(it.id.rawId) ?: 0)
        val known = standing(it.id.rawId)
        if (!isCarriedMatch(match)) return@mapIndexed Ranked(it, match, typeRank(it.type), title, known.listens ?: 0, known.plays ?: 0)
        Ranked(it, match, typeRank(it.type), title, known.listens ?: 0, known.plays ?: 0,
            it.year ?: it.albumRawId?.let(albumYears::get) ?: 0, carried = true)
    }.also { ranked ->
        for (copies in ranked.filter(Ranked::carried).groupBy { Triple(it.match, it.title, it.item.credits.firstOrNull()?.name) }.values) {
            if (copies.size == 1) continue
            val first = copies.minWith(compareBy({ isOtherVersion(it.item) }, { if (it.year > 0) it.year else Int.MAX_VALUE }, { it.item.albumTitle.orEmpty() }, { it.item.id.rawId }))
            copies.forEach { it.isCopy = it !== first }
        }
    }.sortedWith { a, b ->
        var order = a.match.compareTo(b.match)
        if (order == 0) order = a.type.compareTo(b.type)
        if (order == 0) order = a.isCopy.compareTo(b.isCopy)
        if (order == 0 && a.carried && b.carried) order = byStanding.compare(a, b)
        if (order == 0) order = b.artist.favourite.compareTo(a.artist.favourite)
        if (order == 0) order = b.artist.listens.compareTo(a.artist.listens)
        if (order == 0) order = a.otherVersion.compareTo(b.otherVersion)
        if (order == 0) order = b.listens.compareTo(a.listens)
        if (order == 0) order = b.plays.compareTo(a.plays)
        if (order == 0) order = b.artist.albums.compareTo(a.artist.albums)
        if (order == 0) order = a.title.compareTo(b.title)
        if (order == 0) order = a.item.id.rawId.compareTo(b.item.id.rawId)
        order
    }.map(Ranked::item)
}

private fun isCarriedMatch(match: Int): Boolean = match % 2 == 1

/** The query is the whole of the result's own name, or one or more typing mistakes away from it. */
private fun isOwnName(match: Int): Boolean =
    match == 0 || match >= TypedName.TYPO_RANK && (match - TypedName.TYPO_RANK) % TypedName.RANKS_PER_MISTAKE == 0

/** One of the rows has every word that was typed, or nearly. Without one they are only alike: an artist whose song isn't here. */
internal fun LibrarySearchPublication.holdsAllWords(): Boolean {
    val normalized = nameSearchKey(query.trim())
    val typed = TypedName(query)
    return rows.any { it.lyricLine != null || it.lyricOnly || matchRank(normalized, it.item, typed).let { rank -> rank != TypedName.HELD_NAME_RANK && rank != TypedName.UNEXPLAINED_RANK } }
}

/** Where the core's own ranking puts each row, songs found only by their lyrics last as the server listed them. */
internal fun LibrarySearchPublication.rankedRows(): List<LibrarySearchRow> {
    val ordinary = rows.takeWhile { !it.lyricOnly }
    val byId = ordinary.associateBy { it.item.id }
    val songs = ordinary.filter { it.item.type == SearchResultType.Track }
        .associate { it.item.id.rawId to SongStanding(it.listens, it.playCount) }
    val artists = ordinary.filter { it.item.type == SearchResultType.Artist }
        .associate { it.item.id.rawId to ArtistStanding(it.favourite == true, it.albumCount ?: 0, it.listens ?: 0) }
    val albums = ordinary.filter { it.item.type == SearchResultType.Album }.associate { it.item.id.rawId to it.listens }
    return rankResultsStably(query.trim(), ordinary.map(LibrarySearchRow::item), { artists[it] ?: ArtistStanding.Unknown }, albums::get) { songs[it] ?: SongStanding.Unknown }
        .map { byId.getValue(it.id) } + rows.drop(ordinary.size)
}

/**
 * The match tier -- exact, prefix, word start, substring, none -- doubled, plus one when the best
 * match is on the result's album or credits rather than its own title. A result named by the query
 * thus ranks ahead of the rows that merely carry that name: an artist searched by its exact name
 * comes before every track credited to it, an album before its own tracks.
 *
 * A result that nowhere holds the text as typed ranks after all of these, by its words ([TypedName]).
 */
private fun matchRank(query: String, result: SearchResultItem, typed: TypedName): Int {
    val ownTier = matchTier(query, result.title)
    val carriedTier = buildList {
        result.albumTitle?.let(::add)
        addAll(result.credits.map(Credit::name))
    }.minOfOrNull { matchTier(query, it) } ?: NO_MATCH_TIER
    if (minOf(ownTier, carriedTier) == NO_MATCH_TIER) return typed.rank(result)
        ?: if (result.type == SearchResultType.Artist && typed.holdsName(result.title)) TypedName.HELD_NAME_RANK else TypedName.UNEXPLAINED_RANK
    return if (ownTier <= carriedTier) ownTier * 2 else carriedTier * 2 + 1
}

internal fun TypedName.rank(result: SearchResultItem): Int? =
    rank(result.title, listOfNotNull(result.albumTitle) + result.credits.map(Credit::name))

/**
 * The row that should lead a search, as a place in [rows], or null when none is a good enough
 * answer to lead. The best match wins: [matchRank] first, so a row named by the query beats rows
 * that merely carry the name. Among equal matches an artist leads an album and an album leads a
 * song (the opposite of the list's own order, which is for scanning, not for leading). Songs that
 * share a title (the original, covers, a live session) then go, in this order, to:
 *
 * 1. what the person favourited;
 * 2. the one they play most, once they play it at least [OFTEN_PLAYED] times. A marked alternate
 *    needs that much of a lead over the matching ordinary recording to show a personal preference;
 * 3. the recording whose title and album are free of alternate-version markers;
 * 4. worldwide listens ([LibrarySearchRow.listens]) among recordings in the same version tier.
 *
 * Artists that share a rank go by favourite, listens, then how many albums the server has of them. A name typed whole
 * leads one with more to it: "radiohead no surprises" is the song before "No Surprises / Running From Demons".
 *
 * Title and opaque id settle ties independently of the order in which rows arrive. A match that
 * only sits inside a word (`matchRank` above 5) leads nothing. A name one typing mistake away leads
 * when nothing matches as typed, and so does one typed whole beside its artist's: "creep radiohead".
 */
internal fun topResultIndex(query: String, rows: List<LibrarySearchRow>): Int? {
    val normalizedQuery = nameSearchKey(query.trim())
    if (normalizedQuery.isEmpty()) return null
    val typed = TypedName(query)
    data class Candidate(val index: Int, val row: LibrarySearchRow) {
        val title = normalizeSearchText(row.item.title)
        val match = matchRank(normalizedQuery, row.item, typed)
        val alternate = isOtherVersion(row.item)
        val plays = row.playCount ?: 0L
    }
    val candidates = rows.mapIndexed(::Candidate).filter {
        it.match <= TOP_RESULT_WORST_RANK || it.match == TypedName.NAMED_RANK || it.match == TypedName.HELD_NAME_RANK ||
            it.match >= TypedName.TYPO_RANK && (it.match - TypedName.TYPO_RANK) % TypedName.RANKS_PER_MISTAKE <= TOP_RESULT_WORST_RANK
    }
    val ordinaryPlaysByTitle = mutableMapOf<String, Long>()
    for (candidate in candidates) {
        if (candidate.row.item.type == SearchResultType.Track && !candidate.alternate) {
            ordinaryPlaysByTitle[candidate.title] = maxOf(ordinaryPlaysByTitle[candidate.title] ?: 0L, candidate.plays)
        }
    }
    fun personalPlays(candidate: Candidate): Long {
        val baseline = if (candidate.alternate) ordinaryPlaysByTitle[candidate.title] ?: 0L else 0L
        return if (candidate.plays - baseline >= OFTEN_PLAYED) candidate.plays else 0L
    }
    return candidates.minWithOrNull(
        compareBy<Candidate>(
            { it.match },
            { it.match == TypedName.NAMED_RANK && !typed.namesWhole(it.row.item.title) },
            { leadRank(it.row.item.type) },
            { it.row.favourite != true },
            { -personalPlays(it) },
            { it.alternate },
            { -(it.row.listens ?: 0L) },
            { -(it.row.albumCount ?: 0) },
            { it.title },
            { it.row.item.id.rawId },
        ),
    )?.index
}

/** Plays after which a version counts as the person's choice rather than a try. */
private const val OFTEN_PLAYED = 3L

private val OTHER_VERSION_WORDS = Regex("""\b(live|session|sessions|version|remix|acoustic|demo|instrumental|cover|tribute|karaoke|unplugged|rehearsal)\b""", RegexOption.IGNORE_CASE)

/** A song whose own title or whose album's title says it is another take on a song: "(triple j Like a Version)", "Live at ...". */
private fun isOtherVersion(item: SearchResultItem): Boolean {
    if (item.type != SearchResultType.Track) return false
    return OTHER_VERSION_WORDS.containsMatchIn(item.title) || item.albumTitle?.let(OTHER_VERSION_WORDS::containsMatchIn) == true
}

private const val TOP_RESULT_WORST_RANK = 5

private fun leadRank(type: SearchResultType): Int = when (type) {
    SearchResultType.Artist -> 0
    SearchResultType.Album -> 1
    SearchResultType.Track -> 2
}

private fun matchTier(query: String, candidate: String): Int {
    val value = nameSearchKey(candidate)
    return when {
        value.sameName(query) -> 0
        value.startsWith(query) -> 1
        value.hasWordStartingWith(query) -> 2
        value.contains(query) -> 3
        else -> NO_MATCH_TIER
    }
}

private const val NO_MATCH_TIER = 4

private fun String.hasWordStartingWith(query: String): Boolean {
    var atWordStart = true
    indices.forEach { index ->
        val character = this[index]
        if (character.isLetterOrDigit()) {
            if (atWordStart && regionMatches(index, query, 0, query.length)) return true
            atWordStart = false
        } else {
            atWordStart = true
        }
    }
    return false
}

private fun typeRank(type: SearchResultType): Int = when (type) {
    SearchResultType.Track -> 0
    SearchResultType.Album -> 1
    SearchResultType.Artist -> 2
}

private fun JsonObject.searchCredit(
    providerInstanceId: String,
    role: CreditRole,
): List<Credit> {
    val name = searchString("artist")?.takeIf(String::isNotBlank) ?: return emptyList()
    return listOf(
        Credit(
            role = role,
            name = name,
            id = searchOptionalOpaqueId("artistId")?.let {
                ProviderItemId(providerInstanceId, it)
            },
        ),
    )
}

private fun JsonObject.searchDuration(): Duration? = when (val seconds = searchInt("duration")) {
    null -> null
    in 0..Int.MAX_VALUE -> seconds.seconds
    else -> searchMalformed()
}

private fun JsonObject.searchAudioContainer(): AudioContainer? =
    audioContainerOf(searchString("suffix"), searchString("contentType"))

private fun JsonObject.searchArrayOrEmpty(name: String): JsonArray = when (val value = get(name)) {
    null -> JsonArray(emptyList())
    is JsonArray -> value
    else -> searchMalformed()
}

private fun JsonObject.searchRequiredString(name: String): String =
    searchString(name)?.takeIf(String::isNotBlank) ?: searchMalformed()

private fun JsonObject.searchString(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.searchRequiredOpaqueId(name: String): String =
    searchOptionalOpaqueId(name) ?: searchMalformed()

private fun JsonObject.searchOptionalOpaqueId(name: String): String? {
    val value = get(name) ?: return null
    val primitive = value as? JsonPrimitive ?: searchMalformed()
    return primitive.contentOrNull?.takeIf(String::isNotBlank) ?: searchMalformed()
}

private fun JsonObject?.searchInt(name: String): Int? =
    (this?.get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

private class SearchRequestFailure(val error: DomainError) : Exception()

private fun searchMalformed(): Nothing =
    throw SearchRequestFailure(DomainError.Protocol.MalformedEnvelope)
