package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.fold
import com.legitimateapps.dulcet.server.lyrics.LyricsText
import com.legitimateapps.dulcet.server.media.OutputFormat
import com.legitimateapps.dulcet.server.media.SourceIdentity
import com.legitimateapps.dulcet.server.media.Mp3Cache
import com.legitimateapps.dulcet.server.media.Mp3Layout
import com.legitimateapps.dulcet.server.media.transcodeFile
import com.legitimateapps.dulcet.server.v1.hash
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

private data class Media(val id: String, val path: Path, val suffix: String, val contentType: String, val bitrate: Int, val codec: String?, val channels: Int?, val sampleRate: Int?, val bitDepth: Int?, val duration: Double = 0.0)

/** A long song in studio quality fits. */
private const val FLAC_ROOM = 512L * 1024 * 1024

/** stream, download, getCoverArt, getTranscodeDecision, getTranscodeStream, getLyrics, getLyricsBySongId. */
fun mediaHandlers(ctx: ServerContext): Map<String, Handler> {

    /** The song's file, for a caller who may have it at the moment the path is read. */
    fun media(id: String, call: Call): Media? = ctx.db.read {
        if (call.isDownload && !ctx.access.download(call.user.id)) throw SubsonicError.notAuthorized()
        if (!ctx.access.canReadCatalog(call.user.id, "track", id)) return@read null
        single("SELECT id, path, suffix, content_type, bitrate, codec, channels, sample_rate, bit_depth, duration FROM track WHERE id = ?", id) {
            Media(
                it.string("id"), ctx.config.musicFolder.resolve(it.string("path")), it.string("suffix"), it.string("content_type"),
                it.intOrNull("bitrate") ?: 0, it.stringOrNull("codec"), it.intOrNull("channels"), it.intOrNull("sample_rate"), it.intOrNull("bit_depth"), it.double("duration"),
            )
        }
    }?.let { media -> com.legitimateapps.dulcet.server.musicFile(ctx.config.musicFolder, media.path)?.let { media.copy(path = it) } }

    fun atmos(id: String, call: Call): Media? {
        val root = ctx.config.atmosFolder
        if (root != null) {
            val copy = ctx.db.read {
                single("SELECT f.* FROM atmos_copy c JOIN atmos_file f ON f.path=c.path WHERE c.track_id=?", id) {
                    Media(id, Path.of(it.string("path")), it.string("suffix"), it.string("content_type"),
                        it.intOrNull("bitrate") ?: 0, it.stringOrNull("codec"), it.intOrNull("channels"), it.intOrNull("sample_rate"), it.intOrNull("bit_depth"))
                }
            }
            if (copy != null) com.legitimateapps.dulcet.server.musicFile(root, copy.path)?.let { return copy.copy(path = it) }
        }
        val native = ctx.db.read { string("SELECT profile FROM track_profile WHERE track_id=? AND profile LIKE '%Dolby Atmos%'", id) }
        return if (native != null) media(id, call) else null
    }

    fun requested(call: Call): Media {
        val id = call.required("id")
        if (call.method == "stream") call.param("mix")?.let { mix ->
            val path = ctx.db.read {
                ctx.dj.files.use(mix, id) { ctx.access.canReadCatalog(call.user.id, "track", it) }
            } ?: throw SubsonicError.notFound("Mix")
            return Media(id, path, "flac", "audio/flac", 0, "flac", null, null, null)
        }
        return (if (call.param("rendition") == "atmos") atmos(id, call) else media(id, call)) ?: throw SubsonicError.notFound("Song")
    }

    fun prefetch(call: Call) = listOf("Purpose", "Sec-Purpose").any {
        call.ktor.request.headers[it]?.contains("prefetch", ignoreCase = true) == true
    }

    val cacheRoot = ctx.transcodeCache

    /**
     * Legacy CBR MP3 uses a sparse, range-addressable cache. Other zero-offset transcodes
     * are cached once complete, so a repeat request is served from disk
     * with an exact length and byte ranges. A first request that asks for a range waits for the
     * whole transcode, one conversion for all who ask meanwhile; one without a range streams live while the cache
     * file is written beside it.
     */
    suspend fun transcode(call: Call, media: Media, format: OutputFormat, bitrate: Int, channels: Int?, offset: Int, legacy: Boolean = false): Unit = ctx.wholeSongs.Conversion(media.path).use { conversion ->
        val type = ContentType.parse(format.contentType)
        val prefetch = prefetch(call)
        if (offset > 0) {
            val process = withContext(Dispatchers.IO) {
                conversion.start()
                ctx.transcoder.start(media.path, format, bitrate, channels, offset, prefetch)
            }
            call.ktor.respond(ProcessContent(call, process, type, null, null))
            return@use
        }
        val identity = withContext(Dispatchers.IO) { SourceIdentity.read(media.path) }
        fun target(encoder: String? = null, length: Long = 0) =
            transcodeFile(cacheRoot, media.path, identity, format, bitrate, channels, encoder, length) {
                ctx.db.read { string("SELECT identity FROM track_file_identity_v2 WHERE path=(SELECT path FROM track WHERE id=?) AND legacy_cache=1", media.id) == identity.stamp }
            }
        if (legacy && format == OutputFormat.MP3 && channels == null && bitrate in Mp3Layout.rates &&
            media.duration > 0 && media.duration <= Int.MAX_VALUE) {
            val served = withContext(Dispatchers.IO) {
                val layout = Mp3Layout(bitrate, media.duration)
                val encoder = ctx.transcoder.mp3Version(prefetch)
                val path = target(encoder, layout.length).path
                val tag = path.fileName.toString().removeSuffix(".blocks")
                val blocks = try {
                    Files.createDirectories(path.parent)
                    ctx.mp3Cache.File(media.path, path, layout, identity, conversion::start)
                } catch (_: java.io.IOException) { return@withContext false }
                blocks.use { serveMp3(call, it, "\"$tag\"", prefetch) }
                true
            }
            if (served) return@use
        }
        withContext(Dispatchers.IO) {
            val (key, cached) = target()
            suspend fun serveReady() = ctx.mp3Cache.serveCached(cached) { serveFile(call, ctx.wholeSongs, cached, type, cached = it) }
            if (serveReady()) return@withContext
            val readyDir = runCatching { Files.createDirectories(cached.parent) }.isSuccess
            val waited = try {
                if (readyDir && call.ktor.request.headers[HttpHeaders.Range] != null) {
                    ctx.transcoder.convert(media.path, cached, format, bitrate, channels, prefetch, identity = identity) {
                        ctx.wholeSongs.Conversion(media.path).apply { start() }
                    }
                    true
                } else ctx.transcoder.awaitMaking(cached)
            } catch (_: java.util.concurrent.TimeoutException) {
                call.ktor.respond(HttpStatusCode.GatewayTimeout)
                return@withContext
            } catch (_: java.io.IOException) { false }
            if (waited && serveReady()) return@withContext
            // Only ffmpeg can write a FLAC's length into the header of the file it keeps, and it stops altogether when that file has no room left.
            val alone = format == OutputFormat.FLAC
            // Some drives say 0 when they can't tell.
            val room = !alone || runCatching { Files.getFileStore(cached.parent).usableSpace }.getOrDefault(0L) !in 1 until FLAC_ROOM
            val temporary = if (!readyDir || !room) null else try { Files.createTempFile(cached.parent, key, ".part") } catch (_: java.io.IOException) { null }
            val process = try {
                conversion.start()
                ctx.transcoder.start(media.path, format, bitrate, channels, 0, prefetch, file = temporary.takeIf { alone })
            } catch (error: Exception) { temporary?.let { runCatching { Files.deleteIfExists(it) } }; throw error }
            try { call.ktor.respond(ProcessContent(call, process, type, temporary, cached, copies = !alone) { SourceIdentity.read(media.path) == identity }) }
            catch (error: Exception) { process.destroyForcibly(); temporary?.let { runCatching { Files.deleteIfExists(it) } }; throw error }
        }
    }

    return mapOf(
        "stream" to stream@{ call ->
            if (call.param("mix") == null) call.param("id")?.takeIf(ctx.serviceSongs::isId)?.let { id ->
                ctx.serviceSongs.serve(call, id, prefetch(call))
                return@stream Reply.Handled
            }
            val media = requested(call)
            if (!prefetch(call)) ctx.serviceSongs.ahead(call.user.id, media.id)
            val format = call.param("format")?.takeIf(String::isNotEmpty)
            val maxBitRate = call.int("maxBitRate", 0)
            val offset = call.int("timeOffset", 0)
            val target = when {
                call.param("mix") == null && call.param("rendition") == "atmos" -> null
                format == "raw" -> null
                format != null -> OutputFormat.byLegacyName(format) ?: if (format.equals(media.suffix, true)) null else OutputFormat.MP3
                maxBitRate > 0 && (media.bitrate == 0 || media.bitrate > maxBitRate) -> OutputFormat.MP3
                offset > 0 -> OutputFormat.MP3
                else -> null
            }
            if (target == null || (target.suffix.equals(media.suffix, true) && maxBitRate == 0 && offset == 0)) {
                serveFile(call, ctx.wholeSongs, media.path, ContentType.parse(media.contentType))
            } else {
                val bitrate = if (maxBitRate > 0) maxBitRate else defaultBitrate(target)
                transcode(call, media, target, bitrate, null, offset, legacy = true)
            }
            Reply.Handled
        },
        "download" to { call ->
            val media = requested(call)
            serveFile(call, ctx.wholeSongs, media.path, ContentType.parse(media.contentType), attachment = true)
            Reply.Handled
        },
        "getCoverArt" to { call ->
            val id = call.required("id")
            val image = withContext(Dispatchers.IO) {
                com.legitimateapps.dulcet.server.streaming.ServiceKind.symbol(id)?.let { com.legitimateapps.dulcet.server.media.Image(it, "image/png") } ?: if (ctx.serviceSongs.isId(id) || ctx.serviceSongs.isShown(call.user.id, id)) ctx.serviceSongs.cover(call.user.id, id, call.intOrNull("size")) else ctx.artwork.image(id, call.intOrNull("size"), call.user)
            } ?: throw SubsonicError.notFound("Artwork")
            val tag = "\"${hash(image.bytes)}\""
            call.ktor.response.headers.append(HttpHeaders.ETag, tag)
            call.ktor.response.headers.append(HttpHeaders.CacheControl, "private, max-age=${image.cacheSeconds ?: 315360000}")
            if (call.ktor.request.headers[HttpHeaders.IfNoneMatch]?.split(',')?.map(String::trim)?.any { it == tag || it == "W/$tag" || it == "*" } == true)
                call.ktor.respond(HttpStatusCode.NotModified)
            else call.ktor.respond(ByteContent(image.bytes, ContentType.parse(image.contentType)))
            Reply.Handled
        },
        "getTranscodeDecision" to handler@{ call ->
            val mediaId = call.required("mediaId")
            val mediaType = call.required("mediaType")
            if (mediaType != "song") throw SubsonicError(0, "Unsupported mediaType: $mediaType")
            val profile = runCatching { Json.parseToJsonElement(call.body ?: "{}").jsonObject }.getOrNull()
                ?: throw SubsonicError(10, "Invalid client profile")
            // A song from a service comes in one form, which every app plays, whatever limit it names.
            if (ctx.serviceSongs.isId(mediaId)) return@handler ok { put(decide(ctx, Media(mediaId, Path.of(""), "mp3", "audio/mpeg", com.legitimateapps.dulcet.server.streaming.ServiceSongs.BITRATE, "mp3", 2, 44_100, null), JsonObject(profile - "maxAudioBitrate" - "transcodingProfiles"))) }
            val media = media(mediaId, call) ?: throw SubsonicError.notFound("Song")
            val mix = if (profile["atmos"] == JsonPrimitive(true)) atmos(mediaId, call) else null
            ok { put(decide(ctx, mix ?: media, profile, fallback = if (mix != null) media else null)) }
        },
        "getTranscodeStream" to stream@{ call ->
            val mediaId = call.param("mediaId")
            val token = call.param("transcodeParams")
            if (mediaId.isNullOrEmpty() || token.isNullOrEmpty() || call.param("mediaType").isNullOrEmpty()) {
                call.ktor.respondText("missing required parameter", status = HttpStatusCode.BadRequest)
                return@stream Reply.Handled
            }
            val media = media(mediaId, call)
            if (media == null) {
                call.ktor.respondText("Not Found\n", status = HttpStatusCode.NotFound)
                return@stream Reply.Handled
            }
            val decoded = ctx.transcodeParams.decode(token)
            if (decoded == null || decoded.trackId != mediaId) {
                call.ktor.respondText("Bad Request\n", status = HttpStatusCode.BadRequest)
                return@stream Reply.Handled
            }
            if (!prefetch(call)) ctx.serviceSongs.ahead(call.user.id, media.id)
            transcode(call, media, decoded.format, decoded.bitrateKbps, decoded.channels, call.int("offset", 0))
            Reply.Handled
        },
        "getLyricsBySongId" to lyrics@{ call ->
            val id = call.required("id")
            ctx.serviceSongs.takeIf { it.isId(id) }?.find(call.user.id, id)?.let { song ->
                val texts = withContext(Dispatchers.IO) { ctx.lyrics.lookUp(song.artist, song.title, song.album, song.seconds) }
                return@lyrics ok { child("lyricsList") { texts.forEach { text -> add(structured(text, song.artist, song.title)) } } }
            }
            val song = ctx.db.read { single("SELECT artist, title FROM track WHERE id = ?", id) { it.string("artist") to it.string("title") } }
                ?: throw SubsonicError.notFound("Song")
            val texts = withContext(Dispatchers.IO) { ctx.lyrics.forTrack(id) }.orEmpty()
            // A lyrics service may have been asked meanwhile.
            authorizeRest(ctx, call)
            ok {
                child("lyricsList") {
                    texts.forEach { text -> add(structured(text, song.first, song.second)) }
                }
            }
        },
        "getLyrics" to { call ->
            val artist = call.param("artist").orEmpty()
            val title = call.param("title").orEmpty()
            val id = ctx.db.read {
                single(
                    "SELECT t.id FROM track t WHERE ${ctx.access.catalogPredicate(call.user.id,"track","t")} AND lower(t.title) = lower(?) AND (? = '' OR t.id IN (SELECT track_id FROM track_artist WHERE artist_id IN (SELECT id FROM artist WHERE search = ?))) LIMIT 1",
                    title, artist, fold(artist),
                ) { it.string("id") }
            }
            val text = id?.let { withContext(Dispatchers.IO) { ctx.lyrics.forTrack(it) } }?.firstOrNull()
                ?.takeIf { ctx.access.canReadCatalog(call.user.id, "track", id) }
            ok {
                child("lyrics") {
                    if (text != null) {
                        this["artist"] = artist
                        this["title"] = title
                        value = text.lines.joinToString("\n") { it.text }
                    }
                }
            }
        },
    )
}

private fun defaultBitrate(format: OutputFormat): Int = when (format.codec) {
    "opus" -> 128
    "flac" -> 0
    else -> 192
}

private fun structured(text: LyricsText, artist: String, title: String): Node = Node("structuredLyrics").apply {
    this["displayArtist"] = artist
    this["displayTitle"] = title
    this["kind"] = "main"
    this["lang"] = text.language
    this["synced"] = text.synced
    if (text.synced && text.offsetMillis != 0L) this["offset"] = text.offsetMillis
    text.lines.forEach { line ->
        add("line") {
            line.startMillis?.let { this["start"] = it }
            this["value"] = line.text
        }
    }
}

/** Direct play or a transcode, from the flat client profile Dulcet sends (OpenSubsonic `transcoding`). */
private fun decide(ctx: ServerContext, media: Media, profile: JsonObject, fallback: Media? = null): Node {
    fun JsonObject.strings(key: String): List<String> = (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase() }.orEmpty()
    fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    val sourceContainer = containerOf(media.suffix)
    val sourceCodec = (media.codec ?: media.suffix).lowercase()
    // The profile's bitrates are bits per second (OpenSubsonic transcoding); the catalog's are kbps.
    val maxBitrate = profile.int("maxAudioBitrate")?.takeIf { it > 0 }?.let { it / 1000 }
    val maxTranscodeBitrate = profile.int("maxTranscodingAudioBitrate")?.takeIf { it > 0 }?.let { it / 1000 }
    val reasons = ArrayList<String>()
    val direct = (profile["directPlayProfiles"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    var canDirect = false
    for (candidate in direct) {
        val containers = candidate.strings("containers")
        val codecs = candidate.strings("audioCodecs")
        val protocols = candidate.strings("protocols")
        val maxChannels = candidate.int("maxAudioChannels")
        if (containers.isNotEmpty() && sourceContainer !in containers && media.suffix.lowercase() !in containers) continue
        if (codecs.isNotEmpty() && sourceCodec !in codecs) continue
        if (protocols.isNotEmpty() && "http" !in protocols) continue
        if (maxChannels != null && maxChannels > 0 && (media.channels ?: 2) > maxChannels) continue
        canDirect = true
        break
    }
    if (!canDirect) reasons.add(if (direct.isEmpty()) "no direct play profile" else "container or codec not supported")
    if (canDirect && maxBitrate != null && media.bitrate > maxBitrate) {
        canDirect = false
        reasons.add("audio bitrate not supported")
    }
    if (fallback != null && (!canDirect || (maxBitrate != null && media.bitrate == 0))) return decide(ctx, fallback, profile)
    var transcode: Triple<OutputFormat, Int, Int?>? = null
    if (!canDirect) {
        for (candidate in (profile["transcodingProfiles"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }) {
            val protocol = (candidate["protocol"] as? JsonPrimitive)?.contentOrNull?.lowercase()
            if (protocol != null && protocol != "http") continue
            val container = (candidate["container"] as? JsonPrimitive)?.contentOrNull ?: continue
            val format = OutputFormat.forProfile(container, (candidate["audioCodec"] as? JsonPrimitive)?.contentOrNull) ?: continue
            val cap = listOfNotNull(maxTranscodeBitrate, maxBitrate).minOrNull()
            val bitrate = if (format.codec == "flac") 0 else minOf(cap ?: defaultBitrate(format), if (media.bitrate > 0) maxOf(media.bitrate, 32) else Int.MAX_VALUE).coerceAtLeast(32)
            val channels = candidate.int("maxAudioChannels")?.takeIf { it > 0 && (media.channels ?: 2) > it }
            transcode = Triple(format, bitrate, channels)
            break
        }
    }
    return Node("transcodeDecision").apply {
        if (fallback != null) this["rendition"] = "atmos"
        this["canDirectPlay"] = canDirect
        this["canTranscode"] = transcode != null
        if (!canDirect) strings("transcodeReason", reasons)
        if (!canDirect && transcode == null) this["errorReason"] = "no compatible transcoding profile"
        transcode?.let { (format, bitrate, channels) -> this["transcodeParams"] = ctx.transcodeParams.encode(media.id, format, bitrate, channels) }
        child("sourceStream") {
            this["protocol"] = "http"
            this["container"] = sourceContainer
            this["codec"] = sourceCodec
            this["audioChannels"] = media.channels ?: 2
            this["audioBitrate"] = media.bitrate * 1000
            media.sampleRate?.let { this["audioSamplerate"] = it }
            media.bitDepth?.takeIf { it > 0 }?.let { this["audioBitdepth"] = it }
        }
        transcode?.let { (format, bitrate, channels) ->
            child("transcodeStream") {
                this["protocol"] = "http"
                this["container"] = format.container
                this["codec"] = format.codec
                this["audioChannels"] = channels ?: media.channels ?: 2
                this["audioBitrate"] = bitrate * 1000
                media.sampleRate?.let { this["audioSamplerate"] = if (format.codec == "opus") 48000 else it }
            }
        }
    }
}

private fun containerOf(suffix: String): String = when (suffix.lowercase()) {
    "m4a", "m4b", "mp4", "alac" -> "mp4"
    "oga", "opus", "ogg" -> "ogg"
    "aac" -> "aac"
    else -> suffix.lowercase()
}

private suspend fun serveMp3(call: Call, file: Mp3Cache.File, tag: String, prefetch: Boolean) {
    val length = file.layout.length
    val headers = call.ktor.request.headers
    val range = headers[HttpHeaders.Range]?.takeIf { (headers[HttpHeaders.IfRange] ?: tag) == tag }
        ?.let { parseRange(it, length) }
    if (range != null && range.first < 0) {
        call.ktor.response.headers.append(HttpHeaders.ContentRange, "bytes */$length")
        call.ktor.respond(HttpStatusCode.RequestedRangeNotSatisfiable, "")
        return
    }
    val start = range?.first ?: 0L
    val end = range?.last ?: length - 1
    // Acquire before committing response headers so a saturated encoder can still return 429.
    file.admitIfNeeded(start, end, foreground = !prefetch)
    val first = file.block(start, foreground = !prefetch)
    call.ktor.response.headers.append(HttpHeaders.ETag, tag)
    call.ktor.response.headers.append(HttpHeaders.AcceptRanges, "bytes")
    if (range != null) call.ktor.response.headers.append(HttpHeaders.ContentRange, "bytes $start-$end/$length")
    call.ktor.respond(object : OutgoingContent.WriteChannelContent() {
        override val contentType = ContentType.parse("audio/mpeg")
        override val contentLength = end - start + 1
        override val status = if (range == null) HttpStatusCode.OK else HttpStatusCode.PartialContent
        override suspend fun writeTo(channel: ByteWriteChannel) {
            withContext(Dispatchers.IO) {
                var position = start
                val lease = Lease(call)
                while (position <= end) {
                    lease.check()
                    val bytes = if (position == start) first else file.continuation(position)
                    val offset = (position % file.layout.block).toInt()
                    val count = minOf((bytes.size - offset).toLong(), end - position + 1).toInt()
                    channel.writeFully(bytes, offset, offset + count)
                    channel.flush()
                    position += count
                }
            }
        }
    })
}

/** Breaks a long answer off soon after the key that asked for it has ended. */
private class Lease(private val call: Call) {
    private var asked = System.nanoTime()
    fun check() {
        val now = System.nanoTime()
        if (now - asked < 2_000_000_000L) return
        asked = now
        if (!call.stillIn()) throw java.io.IOException("Signed out while this was being sent")
    }
}

/**
 * Serves a file with single-range support: 200 with the whole file, 206 for a range, 416 when unsatisfiable.
 * By its mark a download that was cut off goes on where it stopped, and starts anew when the file has changed since.
 */
private suspend fun serveFile(call: Call, songs: com.legitimateapps.dulcet.server.media.WholeSongs, path: Path, type: ContentType, attachment: Boolean = false, cached: FileChannel? = null) {
    val identity = if (cached == null) withContext(Dispatchers.IO) { SourceIdentity.read(path) } else null
    val length = identity?.size ?: cached!!.size()
    // What is kept has its source and its making in its name.
    val tag = identity?.tag ?: "\"${path.fileName}-$length\""
    val headers = call.ktor.request.headers
    val range = headers[HttpHeaders.Range]?.takeIf { (headers[HttpHeaders.IfRange] ?: tag) == tag }?.let { parseRange(it, length) }
    val extra = ArrayList<Pair<String, String>>()
    extra.add(HttpHeaders.ETag to tag)
    extra.add(HttpHeaders.AcceptRanges to "bytes")
    if (attachment) extra.add(HttpHeaders.ContentDisposition to "attachment; filename=\"${path.fileName.toString().replace("\"", "")}\"")
    when {
        range == null -> call.ktor.respond(FileContent(call, songs, path, 0, length, type, HttpStatusCode.OK, extra, cached, !attachment))
        range.first < 0 -> {
            call.ktor.response.headers.append(HttpHeaders.ContentRange, "bytes */$length")
            call.ktor.respond(HttpStatusCode.RequestedRangeNotSatisfiable, "")
        }
        else -> {
            extra.add(HttpHeaders.ContentRange to "bytes ${range.first}-${range.last}/$length")
            call.ktor.respond(FileContent(call, songs, path, range.first, range.last - range.first + 1, type, HttpStatusCode.PartialContent, extra, cached, !attachment))
        }
    }
}

/** null: no usable range (serve whole); first = -1: unsatisfiable. */
internal fun parseRange(header: String, length: Long): LongRange? {
    if (!header.startsWith("bytes=")) return null
    val spec = header.removePrefix("bytes=").trim()
    if (spec.contains(',')) return null
    val dash = spec.indexOf('-')
    if (dash < 0) return null
    val startText = spec.substring(0, dash).trim()
    val endText = spec.substring(dash + 1).trim()
    if (startText.isEmpty()) {
        val suffix = endText.toLongOrNull() ?: return null
        if (suffix <= 0) return -1L..-1L
        return maxOf(0, length - suffix) until length
    }
    val start = startText.toLongOrNull() ?: return null
    if (start >= length) return -1L..-1L
    val end = endText.toLongOrNull()?.coerceAtMost(length - 1) ?: (length - 1)
    if (end < start) return null
    return start..end
}

private class FileContent(
    private val call: Call,
    private val songs: com.legitimateapps.dulcet.server.media.WholeSongs,
    private val path: Path,
    private val start: Long,
    private val length: Long,
    override val contentType: ContentType,
    override val status: HttpStatusCode,
    extra: List<Pair<String, String>>,
    private val cached: FileChannel?,
    private val ahead: Boolean,
) : OutgoingContent.WriteChannelContent() {
    override val contentLength: Long = length
    override val headers: Headers = headersOf(*extra.map { it.first to listOf(it.second) }.toTypedArray())

    override suspend fun writeTo(channel: ByteWriteChannel) {
        withContext(Dispatchers.IO) {
            suspend fun copy(readAt: (ByteBuffer, Long) -> Int) {
                val buffer = ByteArray(64 * 1024)
                var remaining = length
                val lease = Lease(call)
                while (remaining > 0) {
                    lease.check()
                    val count = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = readAt(ByteBuffer.wrap(buffer, 0, count), start + length - remaining)
                    if (read < 0) break
                    channel.writeFully(buffer, 0, read)
                    remaining -= read
                }
            }
            if (cached != null) copy(cached::read) else songs.open(path, ahead).use { copy(it::read) }
        }
    }
}

/** Streams a transcode as it is produced; with [temporary]/[cached] it also keeps a copy, kept only when ffmpeg finished cleanly. */
private class ProcessContent(
    private val call: Call,
    private val process: Process,
    override val contentType: ContentType,
    private val temporary: Path?,
    private val cached: Path?,
    /** Off where ffmpeg writes [temporary] itself. */
    private val copies: Boolean = true,
    private val unchanged: () -> Boolean = { true },
) : OutgoingContent.WriteChannelContent() {
    override val status: HttpStatusCode = HttpStatusCode.OK
    override suspend fun writeTo(channel: ByteWriteChannel) {
        var complete = false
        var copy = temporary?.takeIf { copies }?.let { path ->
            runCatching { Files.newOutputStream(path) }.onFailure { runCatching { Files.deleteIfExists(path) } }.getOrNull()
        }
        try {
            withContext(Dispatchers.IO) {
                val input = process.inputStream
                val buffer = ByteArray(32 * 1024)
                val lease = Lease(call)
                while (true) {
                    lease.check()
                    val read = input.read(buffer)
                    if (read < 0) break
                    val out = copy
                    if (out != null) {
                        try { out.write(buffer, 0, read) } catch (_: java.io.IOException) {
                            runCatching { out.close() }
                            copy = null
                            temporary?.let { runCatching { Files.deleteIfExists(it) } }
                        }
                    }
                    channel.writeFully(buffer, 0, read)
                    channel.flush()
                }
                complete = process.waitFor() == 0 && unchanged()
            }
        } finally {
            process.destroy()
            val out = copy
            val kept = out != null || !copies
            if (out != null && runCatching { out.close() }.isFailure) complete = false
            if (temporary != null) {
                if (complete && kept && cached != null) runCatching { Files.move(temporary, cached, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
                runCatching { Files.deleteIfExists(temporary) }
            }
        }
    }
}

private class ByteContent(private val bytes: ByteArray, override val contentType: ContentType) : OutgoingContent.ByteArrayContent() {
    override val contentLength: Long = bytes.size.toLong()
    override fun bytes(): ByteArray = bytes
}
