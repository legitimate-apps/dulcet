package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import kotlin.time.Duration.Companion.milliseconds

/**
 * The local half of §18.1 over the MIRROR's committed generation. The shells still call this until
 * they move to the reader (R2a, R3); it is deleted with the mirror (§16.18 R5). The reader's local
 * half is [SeenCacheSearch], below.
 */
public class LocalLibrarySearch internal constructor(private val store: DulcetDatabaseStore) {
    public fun search(providerInstanceId: String, query: String): List<SearchResultItem> {
        val normalized = nameSearchKey(query.trim())
        if (normalized.isEmpty()) return emptyList()
        return store.database.transactionWithResult {
            val needle = NameQuery(normalized)
            val generation = store.metadata().committedGeneration
            val queries = store.database.libraryQueries
            fun credits(kind: String, rawId: String): List<Credit> =
                queries.selectSearchCredits(providerInstanceId, kind, rawId, generation) { role, name, id ->
                    Credit(if (role == "artist") CreditRole.Artist else CreditRole.AlbumArtist,
                        name, id?.let { ProviderItemId(providerInstanceId, it) })
                }.executeAsList()
            val artists = queries.searchArtistsAtGeneration(providerInstanceId, generation, needle.anchor, needle.text, needle.pattern, needle.compact) { id, name, media ->
                SearchResultItem(ProviderItemId(providerInstanceId, id), SearchResultType.Artist,
                    name, emptyList(), null, null, null, null, null, null, media, null)
            }.executeAsList()
            val albums = queries.searchAlbumsAtGeneration(providerInstanceId, generation, needle.anchor, needle.text, needle.pattern, needle.compact) {
                    id, title, _, _, year, duration, media, artwork ->
                SearchResultItem(ProviderItemId(providerInstanceId, id), SearchResultType.Album,
                    title, credits("album", id), null, year?.toInt(), duration.milliseconds,
                    null, null, null, media, artwork)
            }.executeAsList()
            val tracks = queries.searchTracksAtGeneration(providerInstanceId, generation, needle.anchor, needle.text, needle.pattern, needle.compact) {
                    id, albumId, title, _, _, album, disc, track, duration, container, atmos, gain, peak, media, artwork ->
                SearchResultItem(ProviderItemId(providerInstanceId, id), SearchResultType.Track,
                    title, credits("track", id), album, null, duration.milliseconds,
                    disc?.toInt(), track?.toInt(), container?.let(::audioContainerFromWireName), media, artwork, albumId, atmos = atmos == 1L, trackGainDb = gain, trackPeak = peak)
            }.executeAsList()
            rankResults(query.trim(), (artists + albums + tracks).filter { it.matchesName(normalized) })
        }
    }
}

/** SQLite cannot NFKD/case-fold text. Run once for each unindexed row, including old generations. */
internal fun backfillSearchIndex(database: DulcetDatabase) = database.transaction {
    val queries = database.libraryQueries
    queries.selectArtistSearchBackfill().executeAsList().forEach {
        queries.updateArtistSearchIndex(normalizeSearchText(it.name), it.server_id, it.raw_id, it.valid_from_generation)
    }
    queries.selectAlbumSearchBackfill().executeAsList().forEach {
        queries.updateAlbumSearchIndex(normalizeSearchText(it.title), it.server_id, it.raw_id, it.valid_from_generation)
    }
    queries.selectTrackSearchBackfill().executeAsList().forEach {
        queries.updateTrackSearchIndex(normalizeSearchText(it.title), normalizeSearchText(it.album_title.orEmpty()),
            it.server_id, it.raw_id, it.valid_from_generation)
    }
    queries.selectCreditSearchBackfill().executeAsList().forEach {
        queries.updateCreditSearchIndex(normalizeSearchText(it.name), it.server_id, it.seen_key, it.valid_from_generation)
    }
}

/**
 * The local half of §16.15: the seen-cache, searched with the same normalization and the same
 * ranker as the server's results. No wire request. `gone` rows are never returned (the queries
 * exclude them), and neither are identity-only tracks, which have no title to match.
 *
 * One recording the cache holds more than once — a rescan minted a new id before the old album was
 * re-read — is one device row. The downloaded copy wins, because that is the one that plays; among
 * copies neither of which is downloaded, the most recently written wins. The server's answer, when
 * it comes, decides for itself which copies stay ([oneRowPerSongAfterTheServerAnswers]).
 */
internal class SeenCacheSearch(
    private val cache: BoundSeenCache,
    /** Which of these rows play offline, so a recording's downloaded copy is the one kept. */
    private val downloads: DownloadedTrackSource = DownloadedTrackSource.None,
) {
    data class Matches(val items: List<SearchResultItem>, val userStates: Map<CacheListMember, CacheUserState>)

    /**
     * [library] limits the search to My Library, before typing mistakes are considered. One or two
     * letters bring only the rows that would stand first ([firstLetters]) unless [everything] is asked for.
     */
    fun search(
        query: String,
        library: MyLibrarySearchable? = null,
        everything: Boolean = false,
        checkCurrent: () -> Unit = {},
    ): Matches {
        val trimmed = query.trim()
        val normalized = nameSearchKey(trimmed)
        if (normalized.isEmpty()) return Matches(emptyList(), emptyMap())
        val needle = NameQuery(normalized)
        val provider = cache.serverId
        val userStates = mutableMapOf<CacheListMember, CacheUserState>()
        val standings = HashMap<String, ArtistStanding>()
        val first = if (everything) FirstLetters.None else firstLetters(normalized, library, checkCurrent)
        val artists = (first.artists ?: cache.searchArtists(needle)).filter {
            library.holds(SearchResultType.Artist, it.record.rawId) && normalized.matchesField(it.record.name)
        }.map {
            userStates[CacheListMember(CacheItemKind.Artist, it.record.rawId)] = it.record.userState
            standings[it.record.rawId] = it.record.standing(cache.artistListens(it.record.rawId))
            it.record.toSearchResult(provider)
        }
        checkCurrent()
        val albums = (first.albums ?: cache.searchAlbums(needle, { library.holds(SearchResultType.Album, it) }, checkCurrent)).filter { cached ->
            library.holds(SearchResultType.Album, cached.record.rawId) &&
                (normalized.matchesField(cached.record.title) || cached.record.credits.any { normalized.matchesField(it.name) })
        }.map {
            userStates[CacheListMember(CacheItemKind.Album, it.record.rawId)] = it.record.userState
            it.record.toSearchResult(provider)
        }
        checkCurrent()
        val matches = (first.tracks ?: cache.searchTracks(needle, { id, album -> library.holds(SearchResultType.Track, id, album) }, checkCurrent)).filter { cached ->
            val track = cached.record ?: return@filter false
            library.holds(SearchResultType.Track, track.rawId, track.albumRawId) &&
                (normalized.matchesField(track.title) || normalized.matchesField(track.albumTitle) ||
                    track.credits.any { normalized.matchesField(it.name) })
        }
        val downloaded = if (matches.isEmpty()) {
            emptySet()
        } else {
            runCatching { downloads.localTrackRawIds(cache.serverId) }.getOrDefault(emptySet())
        }
        val tracks = collapseDuplicateRecordings(matches, downloaded, provider)
        checkCurrent()
        tracks.forEach { userStates[CacheListMember(CacheItemKind.Track, it.rawId)] = it.userState }
        val typed = artists + albums + tracks.mapNotNull { it.record?.toSearchResult(provider) }
        val found = if (typed.size >= SearchTypos.ENOUGH_ROWS) typed else {
            // Also the copies collapsed above: they are the same songs, not further ones.
            val already = typed.mapTo(HashSet()) { it.id.rawId }.apply { matches.mapTo(this) { it.rawId } }
            typed + mistyped(trimmed, already, userStates, library, checkCurrent)
        }
        // "kid cudi day n nite", without the song: its artist and their songs. My Library stays empty then, and shows the server's.
        if (found.isEmpty() && library == null) artistIn(normalized)?.let { return search(it, checkCurrent = checkCurrent) }
        return Matches(
            rankResultsStably(trimmed, found, { standings[it] ?: cache.artist(it)?.record.standing(cache.artistListens(it)) }, cache::albumListens) { id ->
                SongStanding(cache.listens(id), userStates[CacheListMember(CacheItemKind.Track, id)]?.playCount)
            },
            userStates,
        )
    }

    /** The longest artist's name that the search begins or ends with, with more beside it. */
    private fun artistIn(normalized: String): String? {
        val words = normalized.split(' ').filter(String::isNotEmpty)
        val typed = TypedName(normalized)
        for (size in words.size - 1 downTo 1) for (part in setOf(words.take(size), words.takeLast(size))) {
            val name = part.joinToString(" ")
            if (cache.searchArtists(NameQuery(name)).any { typed.holdsName(it.record.name) && nameSearchKey(it.record.name).removePrefix("the ") == name.removePrefix("the ") }) return name
        }
        return null
    }

    /** The rows of each kind that would stand first, or null where too few begin with the text: then all are read. */
    private class FirstLetters(val artists: List<CachedArtist>?, val albums: List<CachedAlbum>?, val tracks: List<CachedTrack>?) {
        companion object { val None = FirstLetters(null, null, null) }
    }

    /**
     * One or two letters stand somewhere in most of a library, and nobody reads that far. Where at
     * least [FIRST_ROWS] names of a kind begin with the text, those lead the ranking, after what is
     * named or carries exactly the text. Only these are read, found by index, so the first letter
     * answers as fast as the next.
     */
    private fun firstLetters(text: String, library: MyLibrarySearchable?, checkCurrent: () -> Unit): FirstLetters {
        val letter = text.first()
        if (text.length > 2 || !letter.isLetterOrDigit() || letter.isSurrogate()) return FirstLetters.None
        val between = OPENING_PUNCTUATION + (letter.toString() to (letter + 1).toString())
        fun beginning(type: SearchResultType, read: (from: String, to: String) -> List<BoundSeenCache.NamedRow>) =
            between.flatMap { (from, to) -> read(from, to) }.mapNotNull { row ->
                val key = nameSearchKey(row.name)
                val same = key.sameName(text)
                row.takeIf { (same || key.startsWith(text)) && library.holds(type, row.rawId, row.albumRawId) }?.let { it to same }
            }
        fun leading(rows: List<Pair<BoundSeenCache.NamedRow, Boolean>>, listens: (String) -> Long?): List<String>? = if (rows.size < FIRST_ROWS) null else {
            rows.sortedWith(compareBy({ !it.second }, { !it.first.artist.favourite }, { -(listens(it.first.rawId) ?: 0) }, { -it.first.artist.albums }, { it.first.normalized }, { it.first.rawId })).take(FIRST_ROWS).map { it.first.rawId }
        }
        val artists = leading(beginning(SearchResultType.Artist, cache::artistNamesBetween), cache::artistListens)
        checkCurrent()
        // A song can be in My Library without its album, so albums named exactly this count wherever they are.
        val albumsNamed = mutableSetOf<String>()
        val albums = leading(beginning(SearchResultType.Album) { from, to ->
            cache.albumTitlesBetween(from, to).onEach { if (nameSearchKey(it.name).sameName(text)) albumsNamed += it.normalized }
        }, cache::albumListens)
        val tracks = leading(beginning(SearchResultType.Track, cache::trackTitlesBetween), cache::listens)
        checkCurrent()
        val exactly = if (albums == null && tracks == null) emptyList() else {
            (between.flatMap { (from, to) -> cache.creditNamesBetween(from, to) }.filter { nameSearchKey(it).sameName(text) } +
                albumsNamed).distinct()
        }
        return FirstLetters(
            artists?.let(cache::artistsForSearch),
            albums?.let { cache.albumsForSearch((it + cache.albumIdsNamed(exactly)).distinct()) },
            tracks?.let { cache.tracksForSearch((it + cache.trackIdsNamed(exactly)).distinct(), checkCurrent) },
        )
    }

    /**
     * What a search that found hardly anything may have meant: rows that hold every typed word,
     * each as typed or a typing mistake away ([SearchTypos]). The names holding the typed word that
     * the fewest names hold are read; [TypedName] checks the other words.
     */
    private fun mistyped(
        query: String,
        already: Set<String>,
        userStates: MutableMap<CacheListMember, CacheUserState>,
        library: MyLibrarySearchable?,
        checkCurrent: () -> Unit,
    ): List<SearchResultItem> {
        val typed = TypedName(query)
        while (cache.learnSearchNames()) checkCurrent()
        val known = cache.searchNames
        val provider = cache.serverId
        fun lookUp(correctKnownWords: Boolean): List<SearchResultItem> {
            val narrowest = typed.words.mapIndexed { at, word ->
                val uses = known.uses(word)
                val itself = if (uses > 0) listOf(word) else emptyList()
                if (uses >= SearchTypos.ENOUGH_ROWS && !correctKnownWords) itself
                else itself + known.near(word, last = at == typed.words.lastIndex, limit = NEAREST_WORDS)
            }.filter { it.isNotEmpty() }.minByOrNull { it.sumOf(known::uses) } ?: return emptyList()
            val names = known.holding(narrowest, limit = NEAREST_NAMES)
            checkCurrent()
            fun means(item: SearchResultItem) = item.id.rawId !in already &&
                library.holds(item.type, item.id.rawId, item.albumRawId) && typed.rank(item) != null
            val artists = cache.artistsNamed(names).mapNotNull { artist ->
                artist.record.toSearchResult(provider).takeIf(::means)?.also {
                    userStates[CacheListMember(CacheItemKind.Artist, it.id.rawId)] = artist.record.userState
                }
            }
            val albums = cache.albumsNamed(names).mapNotNull { album ->
                album.record.toSearchResult(provider).takeIf(::means)?.also {
                    userStates[CacheListMember(CacheItemKind.Album, it.id.rawId)] = album.record.userState
                }
            }
            val songs = cache.tracksNamed(names, checkCurrent).filter { it.record?.toSearchResult(provider)?.let(::means) == true }
            val downloaded = if (songs.isEmpty()) emptySet() else {
                runCatching { downloads.localTrackRawIds(cache.serverId) }.getOrDefault(emptySet())
            }
            val tracks = collapseDuplicateRecordings(songs, downloaded, provider)
            tracks.forEach { userStates[CacheListMember(CacheItemKind.Track, it.rawId)] = it.userState }
            return artists + albums + tracks.mapNotNull { it.record?.toSearchResult(provider) }
        }
        val found = lookUp(correctKnownWords = false)
        // "john lenin": both words exist, together they name nothing.
        return if (found.isEmpty() && already.isEmpty() && typed.words.size > 1) lookUp(correctKnownWords = true) else found
    }

    /**
     * One device row per recording: the downloaded copy, else the most recently written. Rows that
     * cannot name their recording ([RecordingKey.of] is null) are never collapsed into anything.
     */
    private fun collapseDuplicateRecordings(
        matches: List<CachedTrack>,
        downloaded: Set<String>,
        provider: String,
    ): List<CachedTrack> {
        val kept = mutableListOf<CachedTrack>()
        val rows = mutableListOf<SearchResultItem?>()
        val indexesByRecording = HashMap<RecordingKey, MutableList<Int>>()
        fun keep(cached: CachedTrack, track: SearchResultItem?, recording: RecordingKey?) {
            if (recording != null) indexesByRecording.getOrPut(recording) { mutableListOf() } += kept.size
            kept += cached
            rows += track
        }
        for (cached in matches) {
            val track = cached.record?.toSearchResult(provider)
            val recording = track?.let { RecordingKey.of(it) }
            // sameRecordingAs refuses a row that cannot name its recording, and needs the lengths
            // to agree; rows it refuses stand on their own rather than merging into a neighbour.
            val at = if (track == null || recording == null) {
                null
            } else {
                indexesByRecording[recording]?.firstOrNull { rows[it]?.let(track::sameRecordingAs) == true }
            }
            when (if (at == null) null else preferred(kept[at], cached, downloaded)) {
                // Equally recent, neither downloaded: neither is "the one" yet, so both stand.
                null, Preference.Neither -> keep(cached, track, recording)
                Preference.Candidate -> {
                    kept[at!!] = cached
                    rows[at] = track
                }
                Preference.Held -> Unit
            }
        }
        return kept
    }

    private enum class Preference { Held, Candidate, Neither }

    /**
     * The downloaded copy wins; between two of a kind the newer write wins — never by id order.
     * Two rows written by the same read are equally recent, and neither is "the most recently
     * written": both stand until the server's answer decides which copies of that song remain.
     */
    private fun preferred(held: CachedTrack, candidate: CachedTrack, downloaded: Set<String>): Preference {
        val heldDownloaded = held.rawId in downloaded
        val candidateDownloaded = candidate.rawId in downloaded
        if (heldDownloaded != candidateDownloaded) {
            return if (candidateDownloaded) Preference.Candidate else Preference.Held
        }
        return when {
            candidate.row.issueSeq > held.row.issueSeq -> Preference.Candidate
            candidate.row.issueSeq < held.row.issueSeq -> Preference.Held
            else -> Preference.Neither
        }
    }

    /** What this device has seen, for the offline label: "1,204 albums and 9,870 tracks". */
    fun counts(): SeenCacheCounts = cache.counts()
}

/** Everything belongs to a search that is not of My Library. */
private fun MyLibrarySearchable?.holds(type: SearchResultType, rawId: String, albumRawId: String? = null): Boolean =
    this == null || holds(type, rawId, albumRawId)

/** How many names of a kind must begin with a letter or two before only those are read. */
internal const val FIRST_ROWS = 200

/** Where names begin that open with a sign, which searching skips: "(I Can't Get No)", "¿", "“". */
private val OPENING_PUNCTUATION = listOf("" to "0", ":" to "a", "{" to "\u00C0", "\u2000" to "\u3040")

private const val NEAREST_WORDS = 3
private const val NEAREST_NAMES = 250

// One mapping from a cached record to a search row, used for BOTH halves: a server row and the
// local row it replaces are built by the same code from the same fields, so replacing one with the
// other changes a row's content only where the server's data actually differs.

internal fun CacheArtistRecord.toSearchResult(providerInstanceId: String) = SearchResultItem(
    id = ProviderItemId(providerInstanceId, rawId),
    type = SearchResultType.Artist,
    title = name,
    credits = emptyList(),
    albumTitle = null,
    year = null,
    duration = null,
    discNumber = null,
    trackNumber = null,
    sourceContainer = null,
    mediaSourceId = null,
    artworkKey = artworkKey,
)

internal fun CacheAlbumRecord.toSearchResult(providerInstanceId: String) = SearchResultItem(
    id = ProviderItemId(providerInstanceId, rawId),
    type = SearchResultType.Album,
    title = title,
    credits = credits.toSearchCredits(providerInstanceId),
    albumTitle = null,
    year = year,
    duration = durationMilliseconds?.milliseconds,
    discNumber = null,
    trackNumber = null,
    sourceContainer = null,
    mediaSourceId = null,
    artworkKey = artworkKey,
)

internal fun CacheTrackRecord.toSearchResult(providerInstanceId: String) = SearchResultItem(
    id = ProviderItemId(providerInstanceId, rawId),
    type = SearchResultType.Track,
    title = title,
    credits = credits.toSearchCredits(providerInstanceId),
    albumTitle = albumTitle,
    year = null,
    duration = durationMilliseconds?.milliseconds,
    discNumber = discNumber,
    trackNumber = trackNumber,
    sourceContainer = sourceContainer,
    atmos = atmos,
    trackGainDb = trackGainDb, trackPeak = trackPeak,
    mediaSourceId = null,
    artworkKey = artworkKey,
    albumRawId = albumRawId,
)

private fun List<CacheCredit>.toSearchCredits(providerInstanceId: String): List<Credit> = map { credit ->
    Credit(credit.role, credit.name, credit.artistRawId?.let { ProviderItemId(providerInstanceId, it) })
}

private fun SearchResultItem.matchesName(query: String): Boolean =
    query.matchesField(title) || query.matchesField(albumTitle) || credits.any { query.matchesField(it.name) }

private fun String.matchesField(field: String?): Boolean {
    if (field == null) return false
    val key = nameSearchKey(field)
    return this in key || key.sameName(this)
}
