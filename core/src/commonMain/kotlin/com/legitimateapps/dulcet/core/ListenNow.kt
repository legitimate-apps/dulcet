package com.legitimateapps.dulcet.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/**
 * Shared shelf identifiers. Shells and system surfaces open these through the ordinary reader.
 *
 * [minimumVersion] is the `dulcetHome` version that first carries the shelf. A server that
 * advertises less is never asked for it: the shelf is empty there, and a shell hides it.
 */
public enum class ListenNowShelf(
    public val wireName: String,
    public val title: String,
    public val minimumVersion: Int = 1,
) {
    Recent("recent", "Recently Played"),
    RecentPlaylists("recentPlaylists", "Recently Played Playlists"),
    Frequent("frequent", "Heavy Rotation"),
    Newest("newest", "New on Your Server"),
    Rediscover("rediscover", "Rediscover"),
    DailyMix("dailyMix", "Daily Mix"),
    Favourites("favourites", "Your Favourites"),
    ArtistStation("artistStation", "From Your Artists"),
    GenreStation("genreStation", "From Your Genres"),
    Random("random", "Explore Your Server"),
    NewReleases("newReleases", "New Releases", 2),
    NewSongs("newSongs", "Best New Songs", 2),
    Essentials("essentials", "Essentials You Haven't Played", 2),
    TopSongs("topSongs", "Top Songs", 2),
    Christmas("christmas", "Christmas", 2),
    HiRes("hiRes", "In Hi-Res", 2),
    HearTheRest("hearTheRest", "Hear the Rest", 2),
    Because1("because1", "Because You Play", 2),
    Because2("because2", "Because You Play", 2),
    Because3("because3", "Because You Play", 2),
    ;

    /**
     * The answer also names the artist it was made from. That artist is the list's first member, so
     * the cached shelf still knows whose it is; it heads the shelf and is not one of its albums.
     */
    public val namesSeedArtist: Boolean get() = this == Because1 || this == Because2 || this == Because3

    public companion object {
        /** The shelves of a single home page that also carries the server's newest and random albums. */
        public val home: List<ListenNowShelf> = entries.filter { it.minimumVersion == 1 }
    }
}

/**
 * Uses only an advertised dulcetHome, and asks for a shelf only at a version that carries it. A valid absence uses the public REST equivalents;
 * discovery/auth/transport failures remain failures and never replace the shelf's cached answer.
 * All I/O still passes through the reader's offline rule, bounded requests and issue ordering.
 */
internal class ListenNowTransport(private val reader: LibraryReader) {
    private val discovery = Mutex()
    private var versions: Set<Int>? = null

    fun invalidate() { versions = null }

    private suspend fun offeredVersions(): Set<Int> = discovery.withLock {
        versions?.let { return@withLock it }
        val answer = try {
            val sent = reader.sendChecked("getOpenSubsonicExtensions")
            parseOpenSubsonicExtensionVersions(sent.response.body, "dulcetHome")
        } catch (failure: LibraryRequestFailure) {
            val absent = when (val error = failure.error) {
                is DomainError.Server.Known -> error.code == 70
                is DomainError.Server.HttpStatus -> error.status == 404 || error.status == 501
                else -> false
            }
            if (!absent || failure is ReaderSendRefused) throw failure
            emptySet()
        }
        versions = answer
        answer
    }

    private fun empty(): SentResponse {
        if (!reader.online || reader.identityIsRejected) throw ReaderSendRefused()
        val before = reader.sessionEpoch?.let { ScanStatusReading(it.lastScan, it.scanning) }
        return SentResponse(
            reader.cache.issue(),
            before,
            LibraryEndpointResponse(200, """{"subsonic-response":{"status":"ok","dulcetHome":{}}}""", "local://listenNow"),
        )
    }

    suspend fun read(parameters: Map<String, String>): SentResponse {
        val shelf = ListenNowShelf.entries.first { it.wireName == parameters["shelf"] }
        val size = parameters["size"] ?: "20"
        val seed = parameters["id"]?.takeIf { it.isNotBlank() }
        val sent = when {
            seed != null -> similar(size, seed)
            shelf.minimumVersion in offeredVersions() -> return home(shelf, size)
            // No public REST answer stands in for a shelf this server never offered.
            shelf.minimumVersion > 1 -> return empty()
            shelf == ListenNowShelf.Recent || shelf == ListenNowShelf.Frequent ||
                shelf == ListenNowShelf.Newest || shelf == ListenNowShelf.Random ->
                reader.sendChecked("getAlbumList2", mapOf("type" to shelf.wireName, "size" to size))
            shelf == ListenNowShelf.Favourites -> reader.sendChecked("getStarred2")
            shelf == ListenNowShelf.ArtistStation -> similarFromRecent(size)
            // Plain REST has no timestamped loved-but-unheard query, affinity mix or genre profile.
            // An empty, hidden shelf is honest; random songs are never called personal picks.
            else -> return empty()
        }
        val payload = sent.response.okPayload()
        val raw = (payload["albumList2"] ?: payload["starred2"] ?: payload["similarSongs2"]) as? JsonObject
        val max = size.toInt().coerceIn(1, 50)
        val albums = (raw?.get("album") as? JsonArray).orEmpty().take(max)
        val songs = (raw?.get("song") as? JsonArray).orEmpty().take(max - albums.size)
        val content = buildJsonObject { put("album", JsonArray(albums)); put("song", JsonArray(songs)) }
        return SentResponse(sent.issueSeq, sent.before, sent.response.copy(body = buildJsonObject {
            put("subsonic-response", buildJsonObject { put("status", "ok"); put("dulcetHome", content) })
        }.toString()))
    }

    /** Error 70 is a shelf this server does not know: nothing to show, never a failed page. */
    private suspend fun home(shelf: ListenNowShelf, size: String): SentResponse = try {
        reader.sendChecked("getDulcetHome", mapOf("shelf" to shelf.wireName, "size" to size))
    } catch (failure: LibraryRequestFailure) {
        if ((failure.error as? DomainError.Server.Known)?.code != 70 || failure is ReaderSendRefused) throw failure
        empty()
    }

    /** Similar songs use a representative song from a recently played album; no song-level recency is inferred. */
    private suspend fun similarFromRecent(size: String): SentResponse {
        val recent = reader.sendChecked("getAlbumList2", mapOf("type" to "recent", "size" to "1"))
        val album = parseReaderAlbumList(recent.response.body).firstOrNull()
            ?: return empty()
        val detail = reader.sendChecked("getAlbum", mapOf("id" to album.rawId))
        val song = parseReaderAlbum(detail.response.body, album.rawId).second.firstOrNull()
            ?: return empty()
        return similar(size, song.rawId)
    }

    private suspend fun similar(size: String, seedRawId: String): SentResponse = try {
        reader.sendChecked("getSimilarSongs2", mapOf("id" to seedRawId, "count" to size))
    } catch (failure: LibraryRequestFailure) {
        val absent = when(val error = failure.error) {
            is DomainError.Server.Known -> error.code == 70
            is DomainError.Server.HttpStatus -> error.status == 404 || error.status == 501
            else -> false
        }
        if(!absent || failure is ReaderSendRefused) throw failure
        empty()
    }

}

internal fun listenNowSpec(shelf: ListenNowShelf, seedRawId: String? = null): ListRequestSpec = ListRequestSpec(
    endpoint = "listenNow",
    parameters = listOfNotNull("shelf" to shelf.wireName, seedRawId?.let { "id" to it }).toMap(),
    listKey = "listenNow:v1:${shelf.wireName}" + (seedRawId?.let { ":seed:$it" } ?: ""),
    paged = false,
    sizeParameter = "size",
    singlePageSize = 20,
) { body ->
    val content = parseLibraryEnvelope(body)?.payload?.get("dulcetHome") as? JsonObject
        ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
    fun envelope(key: String) = buildJsonObject {
        put("subsonic-response", buildJsonObject { put("status", "ok"); put(key, content) })
    }.toString()
    val playlists = parseReaderPlaylists(envelope("playlists"))
    val parsed = parseReaderStarred(envelope("starred2")).copy(playlists=playlists)
    // The seed artist arrives as an id and a name only. It must not blank the picture, album count
    // or favourite the cache already holds for that artist.
    val entities = parsed.copy(artists =
        if (shelf.namesSeedArtist) parsed.artists.take(1).map { it.copy(nameOnly = true) } else emptyList())
    ParsedList(
        entities.artists.map { CacheListMember(CacheItemKind.Artist, it.rawId) } +
            entities.playlists.map { CacheListMember(CacheItemKind.Playlist, it.rawId) } +
            entities.albums.map { CacheListMember(CacheItemKind.Album, it.rawId) } +
            entities.tracks.map { CacheListMember(CacheItemKind.Track, it.rawId) },
        entities,
    )
}
