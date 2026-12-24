package com.legitimateapps.dulcet.server.discover

import java.util.UUID

typealias ExternalIds = Map<String, String>
enum class DiscoverKind(val wire: String, val registryKey: String, val catalogType: String) {
    Artist("artist", "musicbrainzArtistId", "artist"), Album("album", "musicbrainzReleaseGroupId", "album"), Song("song", "musicbrainzRecordingId", "track");
    companion object { fun parse(value: String): DiscoverKind = entries.firstOrNull { it.wire == value } ?: throw IllegalArgumentException("Invalid discover kind") }
}
fun canonicalMbid(value: String): String {
    val id = UUID.fromString(value).toString()
    require(id.equals(value, true)) { "Invalid MusicBrainz id" }
    return id
}
/** An album in Deezer's catalogue; it stands in for the MusicBrainz id until that is known. */
const val DEEZER_ALBUM = "deezerAlbumId"
const val DEEZER_ARTIST = "deezerArtistId"
/** A song's ISRC, which every catalogue and streaming service gives; it stands in for the MusicBrainz id until that is known. */
const val SONG_ISRC = "isrc"
private const val ISRC = "isrc:"
/** The id a wish of this kind can be made with before its MusicBrainz id is known. */
val DiscoverKind.openKey: String? get() = when (this) { DiscoverKind.Album -> DEEZER_ALBUM; DiscoverKind.Song -> SONG_ISRC; DiscoverKind.Artist -> null }
private val ISRC_FORM = Regex("[A-Z]{2}[A-Z0-9]{3}\\d{7}")
fun isrcOrNull(value: String?): String? = value?.uppercase()?.replace("-", "")?.takeIf(ISRC_FORM::matches)
private const val DEEZER = "deezer:"
private val DEEZER_ID = Regex("\\d{1,20}")
/** What names an item for wishes and pages: its MusicBrainz id, or `deezer:` and the album's number there, or `isrc:` and the song's. */
fun ExternalIds.target(kind: DiscoverKind): String? = get(kind.registryKey) ?: when (kind) {
    DiscoverKind.Album -> get(DEEZER_ALBUM)?.let { DEEZER + it }
    DiscoverKind.Song -> get(SONG_ISRC)?.let { ISRC + it }
    DiscoverKind.Artist -> null
}
fun targetIds(kind: DiscoverKind, target: String): ExternalIds = when {
    kind == DiscoverKind.Album && target.startsWith(DEEZER) -> mapOf(DEEZER_ALBUM to target.removePrefix(DEEZER))
    kind == DiscoverKind.Song && target.startsWith(ISRC) -> mapOf(SONG_ISRC to target.removePrefix(ISRC))
    else -> mapOf(kind.registryKey to target)
}
/** The number of a `deezer:` target, null for any other. */
fun deezerId(target: String): String? = target.takeIf { it.startsWith(DEEZER) }?.removePrefix(DEEZER)?.also { require(DEEZER_ID.matches(it)) { "Invalid id" } }
data class LibraryRef(val id: String, val type: String)
data class ExternalLink(val relation: String, val url: String)
data class Availability(val status: String = "notHeld", val libraryItems: List<LibraryRef> = emptyList(), val matchedBy: String? = null, val matchedTrackCount: Int? = null, val totalTrackCount: Int? = null, val editionReleaseId: String? = null, val completeness: String = "unknown")
data class DiscoverItem(val id: String = "", val kind: DiscoverKind, val title: String, val artist: String? = null, val year: Int? = null, val releaseDate: String? = null, val externalIds: ExternalIds = emptyMap(), val artworkId: String? = null, val links: List<ExternalLink> = emptyList(), val wishable: Boolean = true, val availability: Availability = Availability(), val disc: Int? = null, val position: Int? = null, val listenCount: Long? = null, val artistMbids: List<String> = emptyList(), val primaryType: String? = null,
    /** Whether this server holds one of the item's artists, for the person asking. Null where it was not looked up. */
    val artistHeld: Boolean? = null,
    /** An album page's artist in the library, where there is one. */
    val artistItem: LibraryRef? = null)
data class CacheAge(val fetchedAt: Long, val ageSeconds: Long, val stale: Boolean)
data class DiscoverPage<T>(val items: List<T>, val nextCursor: String?, val age: CacheAge)
data class PageRequest(val limit: Int = 20, val cursor: String? = null) { init { require(limit in 1..100) { "Limit must be 1..100" } } }
data class UpstreamPage<T>(val items: List<T>, val total: Int, val offset: Int)
data class Edition(val releaseMbid:String,val releaseGroupMbid:String,val tracks:List<EditionTrack>,val links:List<ExternalLink> = emptyList(),val releaseDate:String? = null)
data class EditionTrack(val disc:Int,val position:Int,val recordingMbid:String?,val title:String,val artist:String,val durationMillis:Long?,val isrc:String?=null)
fun <T,R> Cached<T>.map(transform:(T)->R)=Cached(transform(value),age,generation,dependencies)
fun <T> combineCached(parts:List<Cached<*>>,value:T):Cached<T> {
    require(parts.isNotEmpty())
    val age=parts.minBy { it.age.fetchedAt }.age.copy(stale=parts.any { it.age.stale })
    val generation=java.security.MessageDigest.getInstance("SHA-256").digest(parts.joinToString(":") { it.generation }.toByteArray()).joinToString("") { "%02x".format(it) }
    return Cached(value,age,generation,parts.flatMap { it.dependencies.entries }.associate { it.key to it.value })
}
data class PlaylistSummary(val id:String,val title:String,val creator:String?,val trackCount:Int?,val artworkId:String?=null)
data class PlaylistEntry(val position:Int,val item:DiscoverItem)
data class DiscoverPlaylist(val summary:PlaylistSummary,val entries:List<PlaylistEntry>)
data class DiscoverArtistPage(val item:DiscoverItem,val albums:DiscoverPage<DiscoverItem>)
data class DiscoverAlbumPage(val item:DiscoverItem,val editions:List<Edition>,val selectedReleaseId:String?,val tracks:DiscoverPage<DiscoverItem>)
data class DiscoverPlaylistPage(val summary:PlaylistSummary,val entries:DiscoverPage<PlaylistEntry>)
