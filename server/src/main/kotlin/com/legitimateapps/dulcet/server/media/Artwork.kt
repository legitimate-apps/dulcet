package com.legitimateapps.dulcet.server.media

import com.legitimateapps.dulcet.server.plain
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.hash
import java.awt.Color
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import org.slf4j.LoggerFactory

/** [cacheSeconds] is how long a client may keep the bytes for a stable id; null means indefinitely. */
class Image(val bytes: ByteArray, val contentType: String, val cacheSeconds: Long? = null) {
    fun cachedFor(seconds: Long?) = if (seconds == cacheSeconds) this else Image(bytes, contentType, seconds)
}

/**
 * The artist or playlist an `ar-` or `pl-` cover art id names, without its prefix: the id itself when there is one, otherwise
 * the id before a trailing `_<version>` (see Catalog.artistCoverArt and [playlistCoverArt]). Any version is accepted, old or
 * current, so an id a client saved earlier keeps answering with the current picture. Ids stay opaque: this never parses them.
 */
fun artworkTarget(id: String, exists: (String) -> Boolean): String =
    if (exists(id) || !id.contains('_')) id else id.substringBeforeLast('_').takeIf(exists) ?: id

/**
 * Resolves a cover art id (`al-`, `mf-`, `ar-`, `pl-` or a bare catalog id) to image bytes: a
 * folder image (cover.jpg and friends) or the picture embedded in a file. Resized copies are
 * written once to a disk cache keyed by the source and the size. Successful original embedded
 * pictures are cached by validated source metadata identity as well. An item with no picture gets a
 * generated placeholder, as other OpenSubsonic servers do, so a client never shows a broken image.
 */
class Artwork(private val db: Db, private val musicFolder: Path, private val cacheFolder: Path, private val ffmpeg: String, private val access: com.legitimateapps.dulcet.server.auth.AccountAccess,
              /** What the picture of a playlist is put together from for a user, as cover art ids. */
              private val playlistCovers: (playlistId: String, userId: String) -> List<String>,
              /** An artist photo from the Connections layer, asked only after the library's own files. */
              private val artistImages: com.legitimateapps.dulcet.server.integrations.Integrations? = null,
              /** Where one copy is kept for all songs with the same picture. */
              private val sharedPictures: Path? = null,
              private val scanner: com.legitimateapps.dulcet.server.scan.Scanner? = null) {

    private sealed interface Source {
        data class FolderFile(val path: Path, val artistStamp: String? = null) : Source
        data class Embedded(val path: Path) : Source
        class Remote(val key: String, val image: Image) : Source
        /** A playlist's picture, put together from these. */
        class Several(val covers: List<Source>) : Source
        /** Primary source, with further sources queried only when the primary cannot be used. */
        class Fallback(val first: Source, val more: () -> List<Source>) : Source
    }

    /** Where a picture is, known without reading it. [key] changes when the picture may have. */
    internal class Original(val key: String, private val read: () -> Pair<Image, Boolean>?, private val instead: () -> Image) {
        /** The picture and whether it came from the primary source, or the placeholder and false when it cannot be read. */
        fun load(): Pair<Image, Boolean> = runCatching(read).getOrNull() ?: (instead() to false)
        /** The picture, or null when the file has none. Throws when that could not be found out. */
        fun loadOrThrow(): Image? = read()?.takeIf { it.second }?.first
    }

    /**
     * [image] without the reading, which can take a program or a slow disk and so belongs outside the database.
     * A playlist that shows no cover has no picture: null.
     */
    internal fun original(id: String, user: com.legitimateapps.dulcet.server.auth.User): Original? {
        val found = find(id, user) ?: return null
        val source = found.source
        val key = source?.let(::key) ?: return if (found.ofPlaylist) null else Original("placeholder", { null }, { placeholder(null) })
        return Original(key, { onPictureRead?.invoke(); loadWithSource(source)?.let { it.image to !it.substitute } }, { (source as? Source.Several)?.covers?.firstNotNullOfOrNull { picture(it, null) } ?: placeholder(null) })
    }

    /** Names the picture as it is now; null when its file is gone. */
    private fun key(source: Source): String? = when (source) {
        is Source.Remote -> "remote|${source.key}"
        is Source.FolderFile -> source.file()?.let(::stamp)
        is Source.Embedded -> stamp(source.path)?.let { "embedded|$it" }
        // All are asked for at once: a request waits for files a few times only.
        is Source.Several -> source.covers.map { runCatching { key(it) } }.mapNotNull { it.getOrThrow() }.takeIf { it.isNotEmpty() }?.let { "several|" + hash(it.joinToString("\n")) }
        is Source.Fallback -> key(source.first) ?: source.more().firstNotNullOfOrNull(::key)
    }

    /**
     * The picture in the song file or folder picture [file], for reading it before anybody asks. No copy of
     * the file's own is kept, since most songs of an album hold the same one. Null when the file is not there.
     */
    internal fun ahead(file: Path, embedded: Boolean): Original? {
        val stamp = readStamp(file) ?: return null
        return Original(if (embedded) "embedded|$stamp" else stamp, {
            onPictureRead?.invoke()
            com.legitimateapps.dulcet.server.musicFile(musicFolder, file)?.let { found ->
                val bytes = if (!embedded) readBounded(found) else readIfPresent(cachedPicture(stamp)) ?: extractAhead(found)
                bytes?.takeUnless(::tooLargePixels)?.let { Image(it, sniff(it)) to true }
            }
        }, { placeholder(null) })
    }

    /** The picture kept under an [Original.key], if there is one. */
    internal var kept: (key: String) -> ByteArray? = { null }
    private fun keptImage(key: String): Image? = kept(key)?.let { Image(it, sniff(it)) }

    internal var onPictureRead: (() -> Unit)? = null
    internal var aheadLimitMillis = 30_000L
    internal var identity: (Path) -> String = ::artworkFileIdentity
    private fun stamp(file: Path): String? {
        val files = RequestFiles.current ?: return readStamp(file)
        return files.stamps.get(file) { readStamp(file) }
    }

    private fun Source.FolderFile.file() = if (artistStamp == null) path else artistFolderImage(path)

    private fun readStamp(file: Path): String? = runCatching { com.legitimateapps.dulcet.server.musicFile(musicFolder, file)?.let(identity) }.getOrNull()

    internal var checkExecutor: Executor = Dispatchers.IO.asExecutor()
    private val checking = HashSet<String>()
    private val recent = ConcurrentHashMap<String, Long>()
    private var checks: Checks? = null

    // A check that finishes after another scan can only mark its own scan's pictures.
    private fun checks(): Checks {
        val scan = db.read { string("SELECT value FROM meta WHERE key='discover_scan_stamp'") }
        return synchronized(checking) {
            checks?.takeIf { it.scan == scan } ?: Checks(scan).also { checks = it }
        }
    }

    private inner class Checks(val scan: String?) {
        val changed = ConcurrentHashMap.newKeySet<String>()

        fun later(key: String, different: () -> Boolean) {
            synchronized(checking) {
                if (key in changed || checking.size >= 4) return
                val last = recent[key]
                if (last != null && System.nanoTime() - last < CHECK_NANOS) return
                if (!checking.add(key)) return
            }
            checkExecutor.execute {
                try {
                    if (runCatching(different).getOrDefault(false)) changed.add(key)
                } finally {
                    recent[key] = System.nanoTime()
                    synchronized(checking) { checking.remove(key) }
                }
            }
        }
    }

    private fun different(source: Source, scanned: String): Boolean {
        val path = when (source) {
            is Source.Embedded -> source.path
            is Source.FolderFile -> source.file() ?: return Files.list(source.path).use { files ->
                val names = if (source.path == musicFolder) ROOT_ARTIST_FILE_NAMES else ARTIST_FILE_NAMES
                files.noneMatch { it.fileName.toString().lowercase() in names }
            }
            else -> return false
        }
        // A failed lookup on a sleeping share is not proof that the file is gone.
        if (Files.notExists(path)) return Files.isReadable(path.parent)
        if (!Files.isReadable(path)) return false
        return readStamp(path)?.let { it != scanned.removePrefix("embedded|") } ?: false
    }

    /** null means the id names nothing at all (error 70); a known item without art gets a placeholder. */
    fun image(id: String, size: Int?, user: com.legitimateapps.dulcet.server.auth.User? = null): Image? {
        val (source, cacheSeconds) = find(id, user, sized = size != null && bucketSize(size) > 0) ?: return null
        source?.let { picture(it, size, cacheSeconds) }?.let { return it }
        if (source !is Source.Several) return placeholder(size).cachedFor(cacheSeconds)
        // Until all covers of a playlist have been read it shows the first that can be, and clients ask again soon.
        return (source.covers.firstNotNullOfOrNull { picture(it, size) } ?: placeholder(size)).cachedFor(STAND_IN_CACHE_SECONDS)
    }

    private fun picture(source: Source, size: Int?, cacheSeconds: Long? = null): Image? {
        val bucket = size?.let(::bucketSize) ?: 0
        val scanned = if (bucket <= 0) null else {
            val files = mutableMapOf<String, Source>()
            val checks = checks()
            scannedKey(source, files)?.takeUnless { files.keys.any { it in checks.changed } }?.also { stamp ->
                finished(variant(stamp, bucket))?.let { image ->
                    for ((key, file) in files) checks.later(key) { different(file, key) }
                    return image.cachedFor(cacheSeconds?.coerceAtMost(600L) ?: 600L)
                }
            }
        }
        val verified = scanned?.takeIf { key(unwrap(source)) == it }
        val loaded = runCatching { loadWithSource(source) }.getOrNull() ?: return null
        val image = when {
            bucket <= 0 -> loaded.image
            loaded.substitute -> shrunk(loaded.image, bucket)
            else -> resized(loaded.source, loaded.image, bucket, verified?.takeIf { key(loaded.source) == it })
        }
        return image.cachedFor(if (loaded.substitute) FALLBACK_CACHE_SECONDS else cacheSeconds)
    }

    private fun scannedKey(source: Source, files: MutableMap<String, Source>): String? {
        val leaf = unwrap(source)
        val key = when (leaf) {
            is Source.FolderFile -> (leaf.artistStamp ?: scanner?.folderPicture(musicFolder.relativize(leaf.path).toString()))?.takeIf { isHex(it, 64) }
            is Source.Embedded -> db.read {
                string("SELECT identity FROM track_file_identity_v2 WHERE path=?", musicFolder.relativize(leaf.path).toString())
                    ?.takeIf { isHex(it, 64) }?.let { "embedded|$it" }
            }
            is Source.Several -> {
                val keys = leaf.covers.map { scannedKey(it, files) ?: return null }
                return "several|" + hash(keys.joinToString("\n"))
            }
            else -> null
        } ?: return null
        files[key] = leaf
        return key
    }

    private data class Found(val source: Source?, val cacheSeconds: Long?, val ofPlaylist: Boolean)

    private fun find(id: String, user: com.legitimateapps.dulcet.server.auth.User?, sized: Boolean = false): Found? {
        if(user != null && !access.canReadArtwork(user,id)) return null
        val playlistId = if (id.startsWith("pl-")) artworkTarget(id.removePrefix("pl-")) { exists("playlist", it) } else id.takeIf { exists("playlist", it) }
        if (playlistId != null) {
            val visible = user != null && access.playlists.may(user.id, playlistId, com.legitimateapps.dulcet.server.auth.PlaylistAction.Read)
            if (!visible) return null
        }
        var cacheSeconds: Long? = null
        val source = when {
            id.startsWith("al-") -> albumSource(id.removePrefix("al-"), user) ?: if (exists("album", id.removePrefix("al-"))) null else return null
            id.startsWith("mf-") -> trackSource(id.removePrefix("mf-"), user) ?: if (exists("track", id.removePrefix("mf-"))) null else return null
            id.startsWith("ar-") -> artworkTarget(id.removePrefix("ar-")) { exists("artist", it) }.let { artist ->
                artistSource(artist, user, sized).also { cacheSeconds = it.second }.first ?: if (exists("artist", artist)) null else return null }
            playlistId != null -> playlistCovers(playlistId, user!!.id).let { covers ->
                // An id without a version, or with an earlier one, may stand for another picture tomorrow.
                if (id != playlistCoverArt(playlistId, covers)) cacheSeconds = STAND_IN_CACHE_SECONDS
                covers.mapNotNull { find(it, user, sized)?.source }.let { if (it.size > 1) Source.Several(it) else it.firstOrNull() }
            }
            exists("album", id) -> albumSource(id, user)
            exists("track", id) -> trackSource(id, user)
            exists("artist", id) -> artistSource(id, user, sized).also { cacheSeconds = it.second }.first
            else -> return null
        }
        return Found(source, cacheSeconds, playlistId != null)
    }

    private fun exists(table: String, id: String): Boolean = db.read { long("SELECT COUNT(*) FROM $table WHERE id = ?", id) > 0 }

    private fun albumEmbeddedSources(albumId: String, artTrackId: String?, user: com.legitimateapps.dulcet.server.auth.User?, skip: Path? = null): List<Source> {
        val list = ArrayList<Source>()
        artTrackId?.let { trackId ->
            if (user == null || access.canReadCatalog(user.id, "track", trackId)) trackPath(trackId)?.takeIf { it != skip }?.let { list += Source.Embedded(it) }
        }
        if (user != null) {
            db.read { query("SELECT t.id FROM track t WHERE t.album_id=? AND t.has_embedded_art=1 AND ${access.catalogPredicate(user.id,"track","t")} ORDER BY t.id LIMIT 3", albumId) { it.string("id") } }
                .mapNotNull { trackPath(it)?.takeIf { p -> p != skip }?.let(Source::Embedded) }.filterNot { it in list }.let(list::addAll)
        }
        return list
    }

    private fun albumSource(albumId: String, user: com.legitimateapps.dulcet.server.auth.User? = null): Source? {
        val row = db.read { single("SELECT folder_art, art_track_id FROM album WHERE id = ?", albumId) { it.stringOrNull("folder_art") to it.stringOrNull("art_track_id") } } ?: return null
        row.first?.let { art ->
            val directory = Path.of(art).parent?.toString().orEmpty()
            if(user == null || db.read { long("SELECT COUNT(*) FROM track t WHERE t.album_id=? AND t.parent_dir=? AND ${access.catalogPredicate(user.id,"track","t")}",albumId,directory)>0 })
                return Source.Fallback(Source.FolderFile(musicFolder.resolve(art))) { albumEmbeddedSources(albumId, row.second, user) }
        }
        row.second?.let { trackId ->
            if(user == null || access.canReadCatalog(user.id,"track",trackId)) trackPath(trackId)?.let { path ->
                return Source.Fallback(Source.Embedded(path)) { albumEmbeddedSources(albumId, null, user, skip = path) }
            }
        }
        if(user != null) {
            val found = db.read { query("SELECT t.id FROM track t WHERE t.album_id=? AND t.has_embedded_art=1 AND ${access.catalogPredicate(user.id,"track","t")} ORDER BY t.id LIMIT 3",albumId) { it.string("id") } }
                .mapNotNull { trackPath(it)?.let(Source::Embedded) }
            if (found.isNotEmpty()) return if (found.size == 1) found[0] else Source.Fallback(found[0]) { found.drop(1) }
        }
        return null
    }

    private fun trackSource(trackId: String, user: com.legitimateapps.dulcet.server.auth.User? = null): Source? {
        val row = db.read { single("SELECT path, has_embedded_art, album_id FROM track WHERE id = ?", trackId) { Triple(it.string("path"), it.bool("has_embedded_art"), it.string("album_id")) } } ?: return null
        if (row.second) return Source.Fallback(Source.Embedded(musicFolder.resolve(row.first))) { listOfNotNull(albumSource(row.third, user)) }
        return albumSource(row.third, user)
    }

    private fun artistAlbumSources(artistId: String, user: com.legitimateapps.dulcet.server.auth.User?, skipAlbum: String? = null): List<Source> =
        db.read { query("SELECT album_id FROM album_artist WHERE artist_id = ?", artistId) { it.string("album_id") } }
            .filter { it != skipAlbum && (user == null || access.canReadCatalog(user.id, "album", it)) }
            .asSequence().mapNotNull { albumSource(it, user) }.take(4).toList()

    /** The artist's source and how long a client may keep it: a library file indefinitely, a Connections photo a
     * day (the tool may replace it), and a stand-in (album cover or placeholder) briefly, so a photo that arrives
     * later is not hidden behind it and a client can tell it is not the artist's own picture. */
    private fun artistSource(artistId: String, user: com.legitimateapps.dulcet.server.auth.User?, sized: Boolean): Pair<Source?, Long?> {
        val artistImage = db.read {
            single("SELECT t.parent_dir,t.folder_id FROM track t JOIN album_artist aa ON aa.album_id = t.album_id WHERE aa.artist_id = ? AND ${if(user==null) "1" else access.catalogPredicate(user.id,"track","t")} ORDER BY t.id LIMIT 1", artistId) { it.string("parent_dir") to it.string("folder_id") }
        }?.let { (dir, folder) ->
            val parent = dir.takeIf(String::isNotEmpty)?.let { musicFolder.resolve(it).parent } ?: return@let null
            val stamp = if (sized) scanner?.artistPicture(artistId, folder) else null
            if (stamp != null) {
                val checks = checks()
                val key = if (stamp == "none") "artist|$artistId|$folder" else stamp
                if (key !in checks.changed) {
                    if (stamp == "none") {
                        checks.later(key) { artistFolderImage(parent)?.let(Files::isReadable) == true }
                        return@let null
                    }
                    if (isHex(stamp, 64)) return@let Source.FolderFile(parent, stamp)
                }
            }
            artistFolderImage(parent)?.let { Source.FolderFile(it) }
        }
        if (artistImage != null) return Source.Fallback(artistImage) { listOfNotNull(remoteArtistImage(artistId)) + artistAlbumSources(artistId, user) } to null
        remoteArtistImage(artistId)?.let { return Source.Fallback(it) { artistAlbumSources(artistId, user) } to REMOTE_CACHE_SECONDS }
        val albums = db.read { query("SELECT album_id FROM album_artist WHERE artist_id = ?", artistId) { it.string("album_id") } }.filter { user == null || access.canReadCatalog(user.id,"album",it) }
        val first = albums.firstNotNullOfOrNull { albumId -> albumSource(albumId, user)?.let { albumId to it } }
        return first?.let { (albumId, source) -> Source.Fallback(source) { artistAlbumSources(artistId, user, skipAlbum = albumId) } } to STAND_IN_CACHE_SECONDS
    }

    private fun artistFolderImage(folder: Path?): Path? {
        if (folder == null) return null
        val files = RequestFiles.current ?: return artistFolderImage(musicFolder, folder)
        return files.folders.get(folder) { artistFolderImage(musicFolder, folder) }
    }

    private fun remoteArtistImage(artistId: String): Source? {
        val source = artistImages ?: return null
        val row = db.read { single("SELECT name, mbz_artist_id FROM artist WHERE id = ?", artistId) { it.string("name") to it.stringOrNull("mbz_artist_id") } } ?: return null
        // Library pages ask only the operator's own tools; a failure falls back to the album cover. Inside a database
        // transaction (catalog pages render artwork references there) only the cache is read, and a refresh is queued:
        // a slow tool must never hold the lock every other request and the scanner wait on.
        val ref = com.legitimateapps.dulcet.server.integrations.ArtistRef(row.second?.takeIf(String::isNotBlank), row.first, artistId)
        val reach = com.legitimateapps.dulcet.server.integrations.Reach.Library
        val held = db.heldByCurrentThread()
        val image = when (val cached = source.cachedArtistImageLookup(ref, reach, queueRefresh = held)) {
            is com.legitimateapps.dulcet.server.integrations.Integrations.CachedLookup.Hit -> cached.image
            com.legitimateapps.dulcet.server.integrations.Integrations.CachedLookup.NoPhoto -> null
            com.legitimateapps.dulcet.server.integrations.Integrations.CachedLookup.Miss ->
                if (held) null
                else runCatching { kotlinx.coroutines.runBlocking { source.artistImage(ref, reach) } }.getOrNull()
        }
        image ?: return null
        return Source.Remote(image.key, Image(image.bytes, image.contentType))
    }

    /** A sized copy of an image from outside the library, through the same resize cache as library art. */
    fun sized(key: String, image: Image, size: Int): Image = resized(Source.Remote(key, image), image, size)

    /** [image] in the size asked for, kept nowhere. */
    fun shrunk(image: Image, size: Int): Image {
        val edge = bucketSize(size)
        if (edge <= 0) return image
        if (tooLargePixels(image.bytes)) return placeholder(edge)
        val decoded = decodeImage(image.bytes)?.takeIf { it.width > edge || it.height > edge } ?: return image
        return Image(encodeJpeg(scale(decoded, edge)), "image/jpeg")
    }

    private fun trackPath(trackId: String): Path? = db.read { string("SELECT path FROM track WHERE id = ?", trackId) }?.let(musicFolder::resolve)

    private data class Loaded(val source: Source, val image: Image, val substitute: Boolean)

    private fun loadWithSource(source: Source, tried: MutableSet<Source> = HashSet()): Loaded? = when (source) {
        is Source.Fallback -> loadWithSource(source.first, tried)
            ?: source.more().firstNotNullOfOrNull { loadWithSource(it, tried) }?.copy(substitute = true)
        else -> if (!tried.add(source)) null else load(source)?.let { Loaded(source, it, substitute = false) }
    }

    private fun load(source: Source): Image? = when (source) {
        is Source.FolderFile -> source.file()?.let { com.legitimateapps.dulcet.server.musicFile(musicFolder, it) }?.let { file ->
            keptImage(identity(file)) ?: readBounded(file)?.let { Image(it, sniff(it)) }
        }?.takeUnless { tooLargePixels(it.bytes) }
        is Source.Embedded -> com.legitimateapps.dulcet.server.musicFile(musicFolder, source.path)?.let(::embeddedImage)?.takeUnless { tooLargePixels(it.bytes) }
        is Source.Remote -> source.image.takeUnless { it.bytes.size > MAX_IMAGE_BYTES || tooLargePixels(it.bytes) }
        is Source.Several -> together(source)
        is Source.Fallback -> loadWithSource(source)?.image
    }

    /**
     * Drawn once and kept until one of the covers changes. It opens no song file: a cover inside one counts once it has
     * been read ahead ([com.legitimateapps.dulcet.server.v1.CoversAhead]), and until all have been this is null.
     */
    private fun together(source: Source.Several): Image? {
        val covers = source.covers.mapNotNull { cover -> key(cover)?.let { it to cover } }
        val drawn = cacheFolder.resolve("art/playlists").resolve(hash(covers.joinToString("\n") { it.first }) + ".jpg")
        readIfPresent(drawn)?.let { shown(drawn); return Image(it, "image/jpeg") }
        val images = covers.map { (key, cover) ->
            val primary = unwrap(cover)
            val loaded = (if (primary is Source.Embedded) alreadyRead(key.removePrefix("embedded|"))?.let { Loaded(primary, it, substitute = false) }
                else loadWithSource(cover)?.takeUnless { it.substitute }) ?: return null
            loaded
        }
        // One at a time: a list of playlists asks for all of them at once. And from the copies the apps ask for, since
        // reading four whole covers can take a second.
        val bytes = synchronized(drawing) {
            readIfPresent(drawn)?.also { shown(drawn) } ?: run {
                val pictures = (images zip places(images.size, TOGETHER_EDGE)).mapNotNull { (loaded, place) ->
                    decodeImage(resized(loaded.source, loaded.image, maxOf(place.width, place.height)).bytes)
                }
                if (pictures.isEmpty()) return null
                encodeJpeg(square(pictures, TOGETHER_EDGE)).also { write(drawn, it) }
            }
        }
        return Image(bytes, "image/jpeg")
    }
    private val drawing = Any()

    private fun readIfPresent(file: Path): ByteArray? = readBounded(file)

    private fun write(file: Path, bytes: ByteArray) {
        runCatching {
            Files.createDirectories(file.parent)
            val temporary = Files.createTempFile(file.parent, "art", ".tmp")
            try {
                Files.write(temporary, bytes)
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally { runCatching { Files.deleteIfExists(temporary) } }
        }
    }

    // Fixed stripes avoid an unbounded path-to-lock map and duplicate concurrent extraction.
    private val embeddedLocks = Array(64) { Any() }

    private fun cachedPicture(stamp: String): Path = cacheFolder.resolve("art/embedded").resolve(stamp.take(2)).resolve(stamp)

    /** Source resolution and account access run before this cache is consulted. */
    private fun embeddedImage(file: Path): Image? = synchronized(embeddedLocks[(file.hashCode() and Int.MAX_VALUE) % embeddedLocks.size]) {
        val key = artworkFileIdentity(file)
        alreadyRead(key)?.let { return@synchronized it }
        val bytes = extractEmbedded(file) ?: return@synchronized null
        // Do not persist an extraction that raced a retag or file replacement.
        if (key == artworkFileIdentity(file)) write(cachedPicture(key), bytes)
        Image(bytes, sniff(bytes))
    }

    /** The picture of a song file that somebody asked for earlier or that was read ahead; that one is shared by all songs that hold the same picture. */
    private fun alreadyRead(stamp: String): Image? =
        readIfPresent(cachedPicture(stamp))?.let { Image(it, sniff(it)) } ?: keptImage("embedded|$stamp")

    private fun sweepDirectory(folder: Path, visit: (Iterable<Path>) -> Unit) {
        try {
            Files.newDirectoryStream(folder).use(visit)
        } catch (error: Exception) {
            if (error !is IOException && error !is DirectoryIteratorException && error !is SecurityException) throw error
            log.warn("Skipping artwork cache directory {}: {}", folder, error.plain())
        }
    }

    private fun sweepVariants() {
        val art = cacheFolder.resolve("art")
        if (!Files.isDirectory(art, LinkOption.NOFOLLOW_LINKS)) return
        val copies = ArrayList<Pair<Path, BasicFileAttributes>>()
        sweepDirectory(art) { buckets ->
            for (bucket in buckets) {
                val prefix = bucket.fileName.toString()
                if (!isHex(prefix, 2) || !Files.isDirectory(bucket, LinkOption.NOFOLLOW_LINKS)) continue
                sweepDirectory(bucket) { entries ->
                    for (file in entries) {
                        val name = file.fileName.toString()
                        if (!name.startsWith(prefix) || !VARIANT.matches(name)) continue
                        val attrs = runCatching { Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()
                        if (attrs?.isRegularFile == true) copies.add(file to attrs)
                    }
                }
            }
        }
        var bytes = copies.sumOf { it.second.size() }
        if (bytes <= VARIANT_BUDGET) return
        copies.sortBy { it.second.lastModifiedTime() }
        for ((file, attrs) in copies) {
            if (bytes <= VARIANT_BUDGET) break
            synchronized(variantLock(file)) {
                runCatching {
                    if (Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS) == attrs.lastModifiedTime() && Files.deleteIfExists(file))
                        bytes -= attrs.size()
                }
            }
        }
    }

    /** Only a complete scan tells us which original pictures the library no longer uses. */
    fun sweep(now: Long = System.currentTimeMillis()) {
        val start = System.nanoTime()
        recent.values.removeIf { start - it >= CHECK_NANOS }
        sweepVariants()
        if (scanner?.lastScanReadable == false || !Files.isReadable(musicFolder)) return
        val sample = db.read { string("SELECT path FROM track LIMIT 1") }
        if (sample != null && com.legitimateapps.dulcet.server.musicFile(musicFolder, musicFolder.resolve(sample)) == null) return
        val originals = HashSet<String>()
        val (identities, shared, staleNone) = db.read {
            val ids = query("SELECT identity FROM track_file_identity_v2") { it.string("identity") }.toHashSet()
            val pictures = scanner?.pictureFiles().orEmpty()
            if (ids.isEmpty() || "missing" in ids || "missing" in pictures || long("SELECT EXISTS(SELECT 1 FROM track_unreadable_v1)") != 0L) return@read null
            // Without change times the scanner and the artwork reader use different stamps for audio.
            val uncertain = ids.any { it.startsWith("metadata-only:") }
            val sources = HashMap<String, String>()
            query<Unit>("SELECT key,artwork_id FROM api_artwork_source") {
                val key = it.string("key")
                val id = it.string("artwork_id")
                // A source row survives a retag. Another song may still use the same original.
                if (key.startsWith("embedded|")) {
                    val stamp = key.removePrefix("embedded|")
                    sources[stamp] = id
                    if (uncertain || stamp in ids) originals.add(id)
                } else if (!isHex(key, 64) || key in pictures) originals.add(id)
            }
            originals.addAll(query("SELECT id FROM api_artwork_grant WHERE expires>?", now) { it.string("id") })
            val none = query("SELECT key FROM api_artwork_none WHERE key>='embedded|' AND key<'embedded}'") { it.string("key") }.filter { it.removePrefix("embedded|") !in ids }
            Triple(ids, sources, none)
        } ?: return
        if (scanner?.lastScanReadable == false) return
        val sweepOriginals = sample != null && scanner?.lastScanReadable == true

        var files = 0
        var bytes = 0L
        val art = cacheFolder.resolve("art")
        if (Files.isDirectory(art, LinkOption.NOFOLLOW_LINKS)) {
            val embedded = art.resolve("embedded")
            if (Files.isDirectory(embedded, LinkOption.NOFOLLOW_LINKS)) {
                sweepDirectory(embedded) { buckets ->
                    for (bucket in buckets) {
                        val prefix = bucket.fileName.toString()
                        if (!isHex(prefix, 2) || !Files.isDirectory(bucket, LinkOption.NOFOLLOW_LINKS)) continue
                        sweepDirectory(bucket) { entries ->
                            for (entry in entries) {
                                val name = entry.fileName.toString()
                                if (!isHex(name, 64) || !name.startsWith(prefix)) continue
                                val attrs = runCatching { Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull() ?: continue
                                if (!attrs.isRegularFile || now - attrs.lastModifiedTime().toMillis() <= EMBEDDED_KEEP_MILLIS) continue
                                if (name !in identities || shared[name]?.let { sharedExists(sharedPictures, it) } == true) {
                                    if (runCatching { Files.deleteIfExists(entry) }.getOrDefault(false)) { files++; bytes += attrs.size() }
                                }
                            }
                        }
                    }
                }
            }
            val playlists = art.resolve("playlists")
            if (Files.isDirectory(playlists, LinkOption.NOFOLLOW_LINKS)) {
                sweepDirectory(playlists) { entries ->
                    for (entry in entries) {
                        val name = entry.fileName.toString()
                        if (name.length != 68 || !name.endsWith(".jpg") || !isHex(name.substring(0, 64), 64)) continue
                        val attrs = runCatching { Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull() ?: continue
                        if (!attrs.isRegularFile || now - attrs.lastModifiedTime().toMillis() < PLAYLIST_KEEP_MILLIS) continue
                        if (runCatching { Files.deleteIfExists(entry) }.getOrDefault(false)) { files++; bytes += attrs.size() }
                    }
                }
            }
        }
        sharedPictures?.takeIf { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }?.let { root ->
            sweepDirectory(root) { entries ->
                for (entry in entries) {
                    val name = entry.fileName.toString()
                    val original = sweepOriginals && name.startsWith("img_") && isHex(name.substring(4), 64)
                    if (!original && !OLD_API_VARIANT.matches(name)) continue
                    val attrs = runCatching { Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull() ?: continue
                    if (original && (name in originals || now - attrs.lastModifiedTime().toMillis() <= EMBEDDED_KEEP_MILLIS)) continue
                    if (attrs.isRegularFile && runCatching { Files.deleteIfExists(entry) }.getOrDefault(false)) { files++; bytes += attrs.size() }
                }
            }
        }
        for (chunk in staleNone.chunked(SWEEP_DELETE_BATCH)) {
            db.write { batch("DELETE FROM api_artwork_none WHERE key = ?", chunk.map { listOf(it) }) }
        }
        log.debug("artwork cache swept: {} files, {} bytes", files, bytes)
    }

    private fun sharedExists(root: Path?, artwork: String): Boolean =
        root != null && runCatching { Files.size(root.resolve(artwork)) > 0 }.getOrDefault(false)

    /** Null only when ffmpeg went through the file and found none; not when it could not start or had to be stopped. */
    private fun extractAhead(file: Path): ByteArray? {
        val process = startExtraction(file, listOf("nice", "-n", "19"))
        // Reading what it prints has no end of its own while a drive hangs.
        val stopped = java.util.concurrent.atomic.AtomicBoolean()
        java.util.concurrent.CompletableFuture.delayedExecutor(aheadLimitMillis, TimeUnit.MILLISECONDS).execute { if (process.isAlive) { stopped.set(true); process.destroyForcibly() } }
        val bytes = readStreamBounded(process.inputStream, process)
        val exit = process.waitFor()
        // 126 and 127 come from nice, for a program it cannot run; 128 and a signal's number from one that was ended.
        if (bytes == null) return null
        if (stopped.get() || exit == 126 || exit == 127 || exit in 129..159) throw java.io.IOException("ffmpeg did not finish: $exit")
        return bytes.takeIf { it.isNotEmpty() && exit == 0 }
    }

    private fun startExtraction(file: Path, before: List<String> = emptyList()): Process =
        ProcessBuilder(before + listOf(ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin") + AUDIO_INPUT_ARGS + listOf("-i", file.toString(), "-an", "-map", "0:v:0", "-c:v", "copy", "-frames:v", "1", "-f", "image2pipe", "-"))
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()

    private fun extractEmbedded(file: Path): ByteArray? {
        val process = startExtraction(file)
        val bytes = readStreamBounded(process.inputStream, process) ?: return null
        if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroyForcibly()
        return bytes.takeIf { it.isNotEmpty() && process.exitValue() == 0 }
    }

    private tailrec fun unwrap(source: Source): Source = if (source is Source.Fallback) unwrap(source.first) else source

    private val variantLocks = Array(64) { Any() }
    private fun variantLock(file: Path) = variantLocks[(file.hashCode() and Int.MAX_VALUE) % variantLocks.size]

    private fun variant(sourceKey: String, edge: Int): Path {
        val key = hash("resize-v2|$sourceKey").take(32)
        return cacheFolder.resolve("art").resolve(key.take(2)).resolve("${key}_$edge.jpg")
    }

    private fun finished(file: Path): Image? = synchronized(variantLock(file)) {
        readIfPresent(file)?.let { shown(file); Image(it, "image/jpeg") }
    }

    private fun resized(source: Source, original: Image, size: Int, scanned: String? = null): Image {
        val clamped = bucketSize(size)
        if (clamped <= 0) return original
        val key = scanned ?: "bytes|${(source as? Source.Remote)?.key}|" + hash(original.bytes)
        val cached = variant(key, clamped)
        finished(cached)?.let { return it }
        val larger = if (2 * clamped <= TILE_EDGE) resized(source, original, TILE_EDGE, key) else original
        val decoded = decodeImage(larger.bytes) ?: return original
        if (decoded.width <= clamped && decoded.height <= clamped) return original
        val bytes = encodeJpeg(scale(decoded, clamped))
        synchronized(variantLock(cached)) { write(cached, bytes) }
        return Image(bytes, "image/jpeg")
    }

    internal fun placeholder(size: Int?): Image {
        val edge = if (size == null || size <= 0) 600 else bucketSize(size).let { if (it in 1..1024) it else 1024 }
        val cached = cacheFolder.resolve("art").resolve("placeholder_$edge.png")
        readIfPresent(cached)?.let { return Image(it, "image/png") }
        val image = BufferedImage(edge, edge, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.color = Color(0x2B, 0x2D, 0x33)
        g.fillRect(0, 0, edge, edge)
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Color(0x6C, 0x70, 0x7A)
        // A simple eighth note: head and stem.
        val unit = edge / 10
        g.fillOval(3 * unit, 6 * unit, 3 * unit, 2 * unit)
        g.fillRect(5 * unit + unit / 2, 2 * unit, unit / 2, 5 * unit)
        g.fillRect(5 * unit + unit / 2, 2 * unit, 2 * unit, unit / 2)
        g.dispose()
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "png", out)
        val bytes = out.toByteArray()
        write(cached, bytes)
        return Image(bytes, "image/png")
    }

    companion object {
        private val log = LoggerFactory.getLogger(Artwork::class.java)
        const val MAX_IMAGE_BYTES = 20 * 1024 * 1024
        const val MAX_IMAGE_PIXELS = 50_000_000L
        /** Cached longest-edge sizes; includes every size requested by the apps, Discover artist tiles, collage tiles and default placeholder. */
        val SIZES = intArrayOf(96, 256, 500, 512, 600, 1024, 2048, 3000)
        fun bucketSize(size: Int): Int = if (size <= 0) 0 else SIZES.firstOrNull { it >= size } ?: 0
        const val REMOTE_CACHE_SECONDS = 86_400L

        internal fun readBounded(file: Path, limit: Int = MAX_IMAGE_BYTES): ByteArray? =
            if (!Files.isRegularFile(file)) null else try {
                if (Files.size(file) > limit) null else Files.newInputStream(file).use { it.readNBytes(limit + 1) }.takeIf { it.isNotEmpty() && it.size <= limit }
            } catch (_: NoSuchFileException) { null } catch (_: Exception) { null }

        private fun readStreamBounded(stream: java.io.InputStream, process: Process, limit: Int = MAX_IMAGE_BYTES): ByteArray? {
            val bytes = stream.use { it.readNBytes(limit + 1) }
            if (bytes.size > limit) { process.destroyForcibly(); return null }
            return bytes
        }

        private fun <T> withReader(bytes: ByteArray, block: (javax.imageio.ImageReader, Long) -> T): T? {
            if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) return null
            return runCatching {
                ImageIO.createImageInputStream(ByteArrayInputStream(bytes))?.use { stream ->
                    val readers = ImageIO.getImageReaders(stream)
                    if (!readers.hasNext()) return@runCatching null
                    val reader = readers.next()
                    try {
                        reader.input = stream
                        val w = reader.getWidth(0).toLong(); val h = reader.getHeight(0).toLong()
                        block(reader, if (w <= 0 || h <= 0) Long.MAX_VALUE else w * h)
                    } finally { reader.dispose() }
                }
            }.getOrNull()
        }

        internal fun tooLargePixels(bytes: ByteArray): Boolean =
            bytes.size > MAX_IMAGE_BYTES || (withReader(bytes) { _, pixels -> pixels > MAX_IMAGE_PIXELS } ?: false)

        internal fun decodeImage(bytes: ByteArray): BufferedImage? =
            withReader(bytes) { reader, pixels -> if (pixels > MAX_IMAGE_PIXELS) null else reader.read(0) }
        const val STAND_IN_CACHE_SECONDS = 300L
        const val FALLBACK_CACHE_SECONDS = 60L
        private const val DAY_MILLIS = 86_400_000L
        private const val EMBEDDED_KEEP_MILLIS = 7 * DAY_MILLIS
        private const val PLAYLIST_KEEP_MILLIS = 30 * DAY_MILLIS
        private const val SWEEP_DELETE_BATCH = 500
        /** The size the apps ask for in a grid of albums. */
        private const val TILE_EDGE = 512
        private const val TOGETHER_EDGE = 2 * TILE_EDGE
        private val CHECK_NANOS = TimeUnit.MINUTES.toNanos(10)
        private const val VARIANT_BUDGET = 1L shl 30
        private val VARIANT = Regex("[0-9a-f]{32}_[0-9]{1,4}s?[.]jpg")
        private val OLD_API_VARIANT = Regex("img_[0-9a-f]{64}_[0-9]{1,4}_[0-9a-f]{64}")

        /** Marks a drawn playlist picture as shown, writing its timestamp at most once a day. */
        fun shown(file: Path, now: Long = System.currentTimeMillis()) {
            runCatching {
                val attrs = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (attrs.isRegularFile && now - attrs.lastModifiedTime().toMillis() >= DAY_MILLIS)
                    Files.setLastModifiedTime(file, FileTime.fromMillis(now))
            }
        }

        private fun isHex(text: String, length: Int): Boolean =
            text.length == length && text.all { it in '0'..'9' || it in 'a'..'f' }
        /** Artist pictures in an artist folder, in preference order, matched in any letter case. Only `artist`: in a
         * multi-disc layout (Artist/Album/CD1) the folder above the tracks is the album, whose `folder`, `cover`,
         * `poster` or `thumb` picture is the album's own. */
        val ARTIST_FILE_NAMES = listOf("artist.jpg", "artist.jpeg", "artist.png")
        /** The library root is shared by every artist of a flat layout, so it keeps only the original names. */
        val ROOT_ARTIST_FILE_NAMES = listOf("artist.jpg", "artist.png")

        /** The picture in [folder] (the parent of an album folder) that stands for its artist, if any. The scanner
         * uses the same choice to invalidate artists when that picture changes. */
        fun artistFolderImage(root: Path, folder: Path?): Path? {
            val dir = folder?.normalize() ?: return null
            val top = root.normalize()
            if (!dir.startsWith(top)) return null
            if (dir == top) return ROOT_ARTIST_FILE_NAMES.firstNotNullOfOrNull { com.legitimateapps.dulcet.server.musicFile(root, dir.resolve(it)) }
            val names = runCatching { Files.list(dir).use { files -> files.map { it.fileName.toString() }.toList() } }.getOrNull() ?: return null
            val byName = names.groupBy { it.lowercase() }.mapValues { (_, same) -> same.min() }
            return ARTIST_FILE_NAMES.firstNotNullOfOrNull { name -> byName[name]?.let { com.legitimateapps.dulcet.server.musicFile(root, dir.resolve(it)) } }
        }

        fun sniff(bytes: ByteArray): String = when {
            bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
            bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "image/png"
            bytes.size >= 12 && String(bytes, 8, 4) == "WEBP" -> "image/webp"
            bytes.size >= 6 && String(bytes, 0, 3) == "GIF" -> "image/gif"
            else -> "application/octet-stream"
        }

        /** In halves as far as that goes: in one big step most of the picture is left out, which breaks thin lines and letters. */
        fun scale(source: BufferedImage, edge: Int): BufferedImage {
            val ratio = minOf(edge.toDouble() / source.width, edge.toDouble() / source.height)
            val width = maxOf(1, (source.width * ratio).toInt())
            val height = maxOf(1, (source.height * ratio).toInt())
            var picture = source
            while (picture.width >= 2 * width && picture.height >= 2 * height) picture = drawn(picture, picture.width / 2, picture.height / 2, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            return drawn(picture, width, height, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        }

        private fun drawn(source: BufferedImage, width: Int, height: Int, interpolation: Any): BufferedImage {
            val target = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
            val g = target.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, interpolation)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(source, 0, 0, width, height, null)
            g.dispose()
            return target
        }

        /** Where up to four covers stand in a square, as in the apps: two side by side, a third under them. */
        private fun places(count: Int, edge: Int): List<Rectangle> {
            val half = edge / 2
            return when (count) {
                1 -> listOf(Rectangle(0, 0, edge, edge))
                2 -> listOf(Rectangle(0, 0, half, edge), Rectangle(half, 0, half, edge))
                3 -> listOf(Rectangle(0, 0, half, half), Rectangle(half, 0, half, half), Rectangle(0, half, edge, half))
                else -> listOf(Rectangle(0, 0, half, half), Rectangle(half, 0, half, half), Rectangle(0, half, half, half), Rectangle(half, half, half, half))
            }
        }

        /** Each of [pictures] fills its place. */
        private fun square(pictures: List<BufferedImage>, edge: Int): BufferedImage {
            val target = BufferedImage(edge, edge, BufferedImage.TYPE_INT_RGB)
            val g = target.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            for ((picture, place) in pictures zip places(pictures.size, edge)) {
                val ratio = maxOf(place.width.toDouble() / picture.width, place.height.toDouble() / picture.height)
                val width = maxOf(place.width, (picture.width * ratio).toInt())
                val height = maxOf(place.height, (picture.height * ratio).toInt())
                g.clip = place
                g.drawImage(picture, place.x + (place.width - width) / 2, place.y + (place.height - height) / 2, width, height, null)
            }
            g.dispose()
            return target
        }

        fun encodeJpeg(image: BufferedImage): ByteArray {
            val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
            val out = ByteArrayOutputStream()
            ImageIO.createImageOutputStream(out).use { stream ->
                writer.output = stream
                val params = writer.defaultWriteParam.apply {
                    compressionMode = ImageWriteParam.MODE_EXPLICIT
                    compressionQuality = 0.85f
                }
                writer.write(null, IIOImage(image, null, null), params)
            }
            writer.dispose()
            return out.toByteArray()
        }
    }
}
