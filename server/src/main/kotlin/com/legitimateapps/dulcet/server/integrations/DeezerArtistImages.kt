package com.legitimateapps.dulcet.server.integrations

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.discover.ArtistPhotos
import com.legitimateapps.dulcet.server.discover.CacheKey
import com.legitimateapps.dulcet.server.discover.DiscoverCache
import com.legitimateapps.dulcet.server.discover.KnownSongs
import com.legitimateapps.dulcet.server.discover.UpstreamResponse
import com.legitimateapps.dulcet.server.media.Artwork

/**
 * Photos from Deezer, for artists held here only. Whose photo it is was settled when the server asked for the artist's
 * best known songs: songs held here must be theirs (see [KnownSongs]). So this source never searches, it only fetches
 * the picture that was named then.
 */
internal class DeezerArtistImages(private val known: KnownSongs, private val cache: DiscoverCache, private val imagesUrl: String, private val fetch: suspend (String) -> UpstreamResponse) : ArtistImageSource {
    override val knowsLibraryArtists: Boolean get() = true
    override suspend fun artistImage(artist: ArtistRef, reach: Reach): RemoteImage? {
        val photo = known.photo(artist.libraryId, artist.musicBrainzId) ?: return null
        return cachedImage(cache, CacheKey(imagesUrl, "/artist-photo", mapOf("picture" to photo)), "deezer:$photo") { fetch(photo) }?.takeUnless { Artwork.tooLargePixels(it.bytes) || isOneColour(it.bytes) }
    }
    /** Some artists there have a plain black square for a picture. An album cover says more. */
    private fun isOneColour(bytes: ByteArray): Boolean {
        val image = Artwork.decodeImage(bytes) ?: return false
        val seen = (0 until 32).flatMap { y -> (0 until 32).map { x -> image.getRGB(x * image.width / 32, y * image.height / 32) } }
        return listOf(16, 8, 0).all { shift -> seen.maxOf { it shr shift and 255 } - seen.minOf { it shr shift and 255 } < 12 }
    }
}

/** Which artists held here have no photo yet, for the queue that asks Deezer about artists. */
internal class LibraryArtistPhotos(private val db: Db, private val known: KnownSongs, private val images: Integrations) : ArtistPhotos {
    private fun ref(id: String): ArtistRef? = db.read { single("SELECT name,mbz_artist_id FROM artist WHERE id=?", id) { ArtistRef(it.stringOrNull("mbz_artist_id")?.takeIf(String::isNotBlank), it.string("name"), id) } }

    override fun candidates(): List<String> = known.withoutPhotoAnswer().filter { id -> ref(id)?.let { !images.isPictured(it) } == true }
    /** Asks the operator's own tools first: only an artist none of them can picture is a reason to ask Deezer again. */
    override suspend fun missing(artist: String): Boolean = images.artistImage(ref(artist) ?: return false, Reach.Library) == null
    override suspend fun found(artist: String) {
        val ref = ref(artist)?.takeIf { known.photo(artist, it.musicBrainzId) != null && !images.isPictured(it) } ?: return
        // The picture's own source being away is no reason to ask for the artist again: the next look fetches it.
        try { images.artistImage(ref, Reach.Library) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
    }
}
