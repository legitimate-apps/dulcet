package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.api.Catalog
import com.legitimateapps.dulcet.server.api.DEFAULT_LIBRARY_SHOWS
import com.legitimateapps.dulcet.server.api.Handler
import com.legitimateapps.dulcet.server.api.LIBRARY_SHOWS_VALUES
import com.legitimateapps.dulcet.server.api.libraryShows
import com.legitimateapps.dulcet.server.api.setLibraryShows
import com.legitimateapps.dulcet.server.api.RestApi
import com.legitimateapps.dulcet.server.api.browseHandlers
import com.legitimateapps.dulcet.server.api.launchBackground
import com.legitimateapps.dulcet.server.api.mediaHandlers
import com.legitimateapps.dulcet.server.api.userDataHandlers
import com.legitimateapps.dulcet.server.auth.PasswordVault
import com.legitimateapps.dulcet.server.auth.SlowHash
import com.legitimateapps.dulcet.server.auth.Users
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.db.Schema
import com.legitimateapps.dulcet.server.importer.ImportOptions
import com.legitimateapps.dulcet.server.importer.NavidromeImporter
import com.legitimateapps.dulcet.server.lyrics.LrcLibProvider
import com.legitimateapps.dulcet.server.lyrics.LyricsService
import com.legitimateapps.dulcet.server.media.Artwork
import com.legitimateapps.dulcet.server.media.TranscodeParams
import com.legitimateapps.dulcet.server.media.Transcoder
import com.legitimateapps.dulcet.server.scan.Probe
import com.legitimateapps.dulcet.server.scan.Scanner
import com.legitimateapps.dulcet.server.v1.ApiAuth
import com.legitimateapps.dulcet.server.v1.Journal
import io.ktor.http.ContentType
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.response.respond
import io.ktor.server.routing.intercept
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.routing.route
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.PrintStream
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.sql.SQLException
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.system.exitProcess

const val SERVER_VERSION = "0.1.0"
const val USER_AGENT = "DulcetServer/$SERVER_VERSION (+https://github.com/legitimate-apps/dulcet)"

/** Settings from the environment, overridable by `--name=value` arguments. */
data class Config(
    val musicFolder: Path,
    val dataFolder: Path,
    val port: Int,
    val bind: String,
    val ffmpeg: String,
    val ffprobe: String,
    val lrclibUrl: String?,
    val musicFolderName: String = "Music",
    val scanOnStart: Boolean = true,
    val watchSeconds: Long = 0,
    val publicUrl: String? = null,
    val testMode: Boolean = false,
    val webhookAllowPrivateTargets: Boolean = false,
    val webhookAllowOtherPorts: Boolean = false,
    val trustedProxies: List<String> = emptyList(),
    val routes: List<ClientRoute> = emptyList(),
    val legacyOwnershipAnchors: List<String> = emptyList(),
    val discover: com.legitimateapps.dulcet.server.discover.DiscoverSettings = com.legitimateapps.dulcet.server.discover.DiscoverSettings(),
    val loudnessWorkers: Int = 1,
    /** Read covers before anybody opens the page that shows them. */
    val coversAhead: Boolean = true,
    /** Convert rare-format songs to FLAC ahead of time. */
    val flacsAhead: Boolean = true,
    val lightAhead: Boolean = true,
    /** How many playlists one account may ask for in a day: each costs the owner of the maker a run of a model. */
    val playlistsPerDay: Int = 30,
    val atmosFolder: Path? = null,
    val integrations: com.legitimateapps.dulcet.server.integrations.IntegrationSettings = com.legitimateapps.dulcet.server.integrations.IntegrationSettings(),
    val musicAssistant: com.legitimateapps.dulcet.server.streaming.MusicAssistantSettings? = null,
    /** Where requested albums go: `off`, `worker` or `lidarr`. Null leaves it to an administrator in the app; so do the four after it. */
    val wishDelivery: String? = null,
    val wishApproval: Boolean = false,
    val wishRootFolder: String? = null,
    val wishQualityProfile: Int? = null,
    val wishMetadataProfile: Int? = null,
    val djCacheGb: Double = 8.0,
) {
    internal val clientAddresses = com.legitimateapps.dulcet.server.auth.ClientAddresses(trustedProxies)

    companion object {
        fun load(args: Map<String, String>, env: Map<String, String> = System.getenv()): Config {
            fun value(name: String, default: String? = null): String? =
                args[name] ?: env["DULCET_" + name.uppercase().replace('-', '_')] ?: default
            val lrclibEnabled = value("lrclib", "on") != "off"
            return Config(
                musicFolder = Paths.get(value("music", "./music")!!).toAbsolutePath().normalize(),
                atmosFolder = value("atmos-folder")?.takeIf { it.isNotBlank() }?.let { Paths.get(it).toAbsolutePath().normalize() },
                dataFolder = Paths.get(value("data", "./data")!!).toAbsolutePath().normalize(),
                port = value("port", "4533")!!.toInt(),
                bind = value("bind", "0.0.0.0")!!,
                coversAhead = value("covers-ahead", "on")!!.also { require(it in setOf("on", "off")) } == "on",
                flacsAhead = value("flacs-ahead", "on")!!.also { require(it in setOf("on", "off")) } == "on",
                lightAhead = value("light-ahead", "on")!!.also { require(it in setOf("on", "off")) } == "on",
                djCacheGb = value("dj-cache-gb", "8")!!.toDouble().also { require(it.isFinite() && it >= 0) },
                playlistsPerDay = value("playlists-per-day", "30")!!.toInt().also { require(it >= 0) },
                loudnessWorkers = value("loudness-workers", "1")!!.toInt().also { require(it in 0..4) },
                ffmpeg = value("ffmpeg", "ffmpeg")!!,
                ffprobe = value("ffprobe", "ffprobe")!!,
                lrclibUrl = if (lrclibEnabled) value("lrclib-url", "https://lrclib.net") else null,
                musicFolderName = value("music-folder-name", "Music")!!,
                scanOnStart = value("scan-on-start", "true") != "false",
                watchSeconds = value("rescan-interval", "0")!!.toLong(),
                testMode = value("test-mode", "false")=="true",
                webhookAllowPrivateTargets = value("webhook-allow-private-targets", "false")=="true",
                webhookAllowOtherPorts = value("webhook-allow-other-ports", "false")=="true",
                discover = com.legitimateapps.dulcet.server.discover.DiscoverSettings.load { name, default -> value(name, default) },
                integrations = com.legitimateapps.dulcet.server.integrations.IntegrationSettings.load { name, default -> value(name, default) },
                musicAssistant = com.legitimateapps.dulcet.server.streaming.MusicAssistantSettings.load { name, default -> value(name, default) },
                wishDelivery = value("wish-delivery")?.takeIf(String::isNotBlank)?.also { require(it in setOf("off", "worker", "lidarr")) { "wish-delivery is off, worker or lidarr" } },
                wishApproval = value("wish-approval", "off").also { require(it in setOf("on", "off")) { "wish-approval is on or off" } } == "on",
                wishRootFolder = value("wish-lidarr-root-folder")?.takeIf(String::isNotBlank),
                wishQualityProfile = value("wish-lidarr-quality-profile")?.takeIf(String::isNotBlank)?.toInt(),
                wishMetadataProfile = value("wish-lidarr-metadata-profile")?.takeIf(String::isNotBlank)?.toInt(),
                routes = parseClientRoutes(value("routes")),
                legacyOwnershipAnchors = parseLegacyAnchors(value("legacy-ownership-anchors")),
                trustedProxies = value("trusted-proxies")?.trim()?.takeIf(String::isNotEmpty)?.split(',') ?: emptyList(),
                publicUrl = value("public-url")?.trimEnd('/')?.also { url ->
                    val uri = java.net.URI(url)
                    require(uri.scheme in setOf("https", "http") && uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null && uri.path.isNullOrEmpty()) { "public-url must be an origin" }
                },
            )
        }
    }
}

/** Everything a handler needs, built once per process (and once per test). */
class ServerContext(val config: Config, val db: Db, lyricsProvider: com.legitimateapps.dulcet.server.lyrics.LyricsProvider? = null) : AutoCloseable {
    private val key: ByteArray = PasswordVault.keyFromDataFolder(config.dataFolder)
    init {
        db.write {
            execute("INSERT INTO music_folder(id,name,path) VALUES(1,?,?) ON CONFLICT(id) DO UPDATE SET name=excluded.name,path=excluded.path WHERE name!=excluded.name OR path!=excluded.path", config.musicFolderName, config.musicFolder.toString())
        }
    }
    // Before the journal, which may forget rows in the same commit.
    internal val knownWords = com.legitimateapps.dulcet.server.api.NameSearch(db).words
    val users = Users(db, PasswordVault(key))
    val accountGuesses = com.legitimateapps.dulcet.server.auth.AccountGuesses()
    val journal = com.legitimateapps.dulcet.server.v1.Journal(db, config.dataFolder)
    val connections = Connections(this)
    val testing = com.legitimateapps.dulcet.server.v1.TestMode(this)
    val apiAuth = com.legitimateapps.dulcet.server.v1.ApiAuth(this)
    val apiUsers = com.legitimateapps.dulcet.server.v1.ApiUsers(this)
    val access = com.legitimateapps.dulcet.server.auth.AccountAccess(db)
    val apiCatalog = com.legitimateapps.dulcet.server.v1.ApiCatalog(this)
    val apiUserData = com.legitimateapps.dulcet.server.v1.ApiUserData(this)
    val apiPlaylistMaker = com.legitimateapps.dulcet.server.v1.ApiPlaylistMaker(this)
    val apiPlaylistFolders = com.legitimateapps.dulcet.server.v1.ApiPlaylistFolders(this)
    val apiSmartPlaylists = com.legitimateapps.dulcet.server.v1.ApiSmartPlaylists(this)
    val apiMedia = com.legitimateapps.dulcet.server.v1.ApiMedia(this)
    val apiEvents = com.legitimateapps.dulcet.server.v1.ApiEvents(this)
    val apiQueue = com.legitimateapps.dulcet.server.v1.ApiQueue(this)
    val apiSync = com.legitimateapps.dulcet.server.v1.ApiSync(this)
    val apiWebhooks = com.legitimateapps.dulcet.server.v1.ApiWebhooks(this, config.webhookAllowPrivateTargets, config.webhookAllowOtherPorts)
    val apiMcp = com.legitimateapps.dulcet.server.v1.ApiMcp(this)
    val dulcetApi = com.legitimateapps.dulcet.server.v1.DulcetApi(this)
    internal val songPictures = com.legitimateapps.dulcet.server.media.SongPictures(db)
    internal val playlistPictures = com.legitimateapps.dulcet.server.media.PlaylistPictures(db, access, songPictures)
    val catalog = Catalog(db, access).also { it.ownPictures = songPictures::albums }
    internal val songOrders = com.legitimateapps.dulcet.server.api.SongOrders(db, access)
    internal val librarySnapshots = com.legitimateapps.dulcet.server.api.LibrarySnapshots(db, access)
    internal val catalogCounts = com.legitimateapps.dulcet.server.api.CatalogCounts(db, access, catalog)
    val home = HomeRecommendations(this)
    val radioSkips = RadioSkips(db)
    val radio = RadioStations(this)
    val discoverHttp = com.legitimateapps.dulcet.server.discover.PoliteHttp()
    val discoverCache = com.legitimateapps.dulcet.server.discover.DiscoverCache(db)
    val musicBrainz = com.legitimateapps.dulcet.server.discover.MusicBrainzClient(discoverHttp,discoverCache,config.discover)
    val deezer = com.legitimateapps.dulcet.server.discover.DeezerClient(discoverHttp,discoverCache,config.discover)
    val charts = com.legitimateapps.dulcet.server.discover.Charts(discoverHttp,discoverCache,config.discover,deezer)
    val albumIdentity = com.legitimateapps.dulcet.server.discover.AlbumIdentity(deezer,musicBrainz)
    val songIdentity = com.legitimateapps.dulcet.server.discover.SongIdentity(deezer,musicBrainz,albumIdentity)
    val listenBrainz = com.legitimateapps.dulcet.server.discover.ListenBrainzClient(discoverHttp,discoverCache,config.discover)
    private val knownSongs = com.legitimateapps.dulcet.server.discover.KnownSongs(db, deezer)
    /** Tools beside Dulcet (Lidarr, Jellyfin, Emby), each only when configured, and Deezer where the server may ask it about artists. */
    val integrations = com.legitimateapps.dulcet.server.integrations.Integrations.from(config.integrations,discoverHttp,discoverCache,testingOverride={config.testMode && testing.discoverArtworkAllowLoopback},
        deezer=com.legitimateapps.dulcet.server.integrations.DeezerArtistImages(knownSongs,discoverCache,config.discover.deezerImagesUrl) { discoverArtwork.artistPhoto(it) }.takeIf { listenBrainz.popularityConfigured }).also { chain ->
        // A library artist whose Connections photo changed is journalled, so v1 clients re-read its artwork reference.
        chain.onArtistImageChanged = { key -> db.write { execute("INSERT INTO api_journal(type,id,op,at) SELECT 'artist',id,'upsert',? FROM artist WHERE mbz_artist_id=? OR id=?",System.currentTimeMillis(),key,key.removePrefix(com.legitimateapps.dulcet.server.integrations.Integrations.LIBRARY)) } }
        // /rest artist coverArt ids carry the photo's version, so clients that cache by id see a new photo.
        if (chain.configured) catalog.artistImageVersion = { id, mbid -> chain.artistImageVersion(com.legitimateapps.dulcet.server.integrations.ArtistRef(mbid, "", id)) }
    }
    /** Which of an artist's songs people know, for everything that ranks songs. */
    val artistPopularity = com.legitimateapps.dulcet.server.discover.ArtistPopularity(listenBrainz, knownSongs, com.legitimateapps.dulcet.server.discover.SongPopularity(db),
        busy = { transcoder.active || waiting.any() }, photos = com.legitimateapps.dulcet.server.integrations.LibraryArtistPhotos(db, knownSongs, integrations).takeIf { integrations.configured })
    val similarArtists = com.legitimateapps.dulcet.server.discover.SimilarArtists(listenBrainz)
    val firstReleases = com.legitimateapps.dulcet.server.discover.FirstReleases(db, musicBrainz, identity = albumIdentity)
    val discoverArtwork = com.legitimateapps.dulcet.server.discover.CoverArtClient(discoverHttp,discoverCache,config.discover,testingOverride={config.testMode && testing.discoverArtworkAllowLoopback})
    val wishlist = com.legitimateapps.dulcet.server.wishlist.WishlistService(this)
    val discoverMatcher = com.legitimateapps.dulcet.server.discover.DiscoverMatcher(db,access,rejectedForUser=wishlist::rejectionLookup)
    val wishFulfilment = com.legitimateapps.dulcet.server.wishlist.WishFulfilment(this)
    val wishJobs = com.legitimateapps.dulcet.server.wishlist.WishJobs(this)
    /** The first user of [wishJobs]; the wishes know nothing of it. */
    val lidarrWishes = com.legitimateapps.dulcet.server.integrations.LidarrWishes(this)
    val discover = com.legitimateapps.dulcet.server.discover.DiscoverService(this)
    val apiWishlist = com.legitimateapps.dulcet.server.v1.ApiWishlist(this)
    val apiWishJobs = com.legitimateapps.dulcet.server.v1.ApiWishJobs(this)
    val apiDiscover = com.legitimateapps.dulcet.server.v1.ApiDiscover(this)
    internal val dj = com.legitimateapps.dulcet.server.dj.Dj(this)
    val playlistMaker = com.legitimateapps.dulcet.server.playlists.PlaylistMaker(this)
    val playlistFolders = com.legitimateapps.dulcet.server.playlists.PlaylistFolders(this)
    val smartPlaylists = com.legitimateapps.dulcet.server.playlists.SmartPlaylists(this)
    val scanner = Scanner(db, config.musicFolder, Probe(config.ffprobe), atmosFolder = config.atmosFolder, afterLyricsScan = { lyricsSearch.request(); coversAhead?.request(); flacsAhead?.request(); lightAhead?.request() }, afterCatalogCommit={ delta -> loudness?.request(); wishFulfilment.enqueue(delta); artistPopularity.refreshLibrary(); firstReleases.refresh(); home.prepare(); radio.prepare(); songOrders.prepare() })
    override fun close() { serviceSongs.close(); playlistMaker.close(); smartPlaylists.close(); lightAhead?.close(); mp3Cache.close(); lyricsSearch.close(); loudness?.close(); firstYears?.close(); coversAhead?.close(); flacsAhead?.close(); discover.close(); charts.close(); discoverCache.close(); integrations.close();wishFulfilment.close();wishJobs.close();lidarrWishes.close();artistPopularity.close();similarArtists.close();firstReleases.close();discoverHttp.close() }
    val artwork = Artwork(db, config.musicFolder, config.dataFolder.resolve("cache"), config.ffmpeg, access, playlistPictures::covers, integrations.takeIf { it.configured }, apiMedia.pictureFolder, scanner).also { it.kept = apiMedia::picture }
    val transcoder = Transcoder(config.ffmpeg)
    internal val transcodeCache: Path = config.dataFolder.resolve("cache").resolve("transcode")
    private val openSongs = com.legitimateapps.dulcet.server.media.OpenSongs()
    internal val wholeSongs = com.legitimateapps.dulcet.server.media.WholeSongs(openSongs)
    internal val mp3Cache = com.legitimateapps.dulcet.server.media.Mp3Cache(transcoder)
    private var loudness: com.legitimateapps.dulcet.server.media.Loudness? = null
    fun startLoudness() {
        loudness = com.legitimateapps.dulcet.server.media.Loudness(db, config) { scanner.isScanning || transcoder.active }
        loudness?.request()
    }
    private var firstYears: com.legitimateapps.dulcet.server.scan.FirstYears? = null
    fun startFirstYears() {
        firstYears = com.legitimateapps.dulcet.server.scan.FirstYears(db, config.musicFolder, Probe(config.ffprobe), busy = { scanner.isScanning || transcoder.active || waiting.any() }) {
            home.prepare(); radio.prepare(); songOrders.prepare()
        }.also { it.start() }
    }
    internal val waiting = com.legitimateapps.dulcet.server.media.WaitingRequests()
    private var coversAhead: com.legitimateapps.dulcet.server.v1.CoversAhead? = null
    fun startCoversAhead() {
        if (!config.coversAhead) return
        coversAhead = com.legitimateapps.dulcet.server.v1.CoversAhead(this) { scanner.isScanning || transcoder.active || waiting.any() }
        coversAhead?.request()
    }
    private var flacsAhead: com.legitimateapps.dulcet.server.media.FlacsAhead? = null
    fun startFlacsAhead() {
        if (!config.flacsAhead) return
        flacsAhead = com.legitimateapps.dulcet.server.media.FlacsAhead(this) { scanner.isScanning || transcoder.active || waiting.any() }
        flacsAhead?.request()
    }
    private var lightAhead: com.legitimateapps.dulcet.server.media.LightAhead? = null
    fun startLightAhead() {
        if (!config.lightAhead) return
        val worker = com.legitimateapps.dulcet.server.media.LightAhead(this)
        lightAhead = worker
        apiEvents.subscribe { event ->
            when (event.type) {
                "play.recorded", "playlist.changed", "itemState.changed" -> worker.request()
            }
        }
        worker.request()
    }
    /** Songs from streaming services, played through Music Assistant where one is configured. */
    internal val streamingSecret: String = java.security.MessageDigest.getInstance("SHA-256").digest(key + "streamingPlayers".toByteArray()).take(16).joinToString("") { "%02x".format(it) }
    val serviceSongs = com.legitimateapps.dulcet.server.streaming.ServiceSongs(this, config.musicAssistant)
    val transcodeParams = TranscodeParams(java.security.MessageDigest.getInstance("SHA-256").digest(key + "transcodeParams".toByteArray()))
    val lyrics = LyricsService(db, config.musicFolder, lyricsProvider ?: config.lrclibUrl?.let { LrcLibProvider(it, USER_AGENT) })
    internal val lyricsSearch = com.legitimateapps.dulcet.server.lyrics.LyricsSearch(db, config.musicFolder, lyrics)

    /** Advertised by getOpenSubsonicExtensions. `dulcetRequests` says that what someone asks for goes to a program that can get it. */
    val extensions: Map<String, List<Int>> get() = fixedExtensions + (if(config.discover.wishlistEnabled && wishJobs.delivery().to!=com.legitimateapps.dulcet.server.wishlist.WishJobs.OFF)mapOf("dulcetRequests" to listOf(1)) else emptyMap())
    private val fixedExtensions: Map<String, List<Int>> = linkedMapOf(
        "formPost" to listOf(1),
        "songLyrics" to listOf(1, 2),
        "transcodeOffset" to listOf(1),
        "transcoding" to listOf(1),
        "dulcetLibrary" to listOf(1, 2, 3, 4),
        "dulcetAtmos" to listOf(1),
        "dulcetMp3Ranges" to listOf(1),
        "dulcetHome" to listOf(1, 2),
        "dulcetLyricsSearch" to listOf(1),
        "dulcetSongSort" to listOf(1, 2),
        "dulcetAlbumSort" to listOf(1),
        "dulcetRadio" to listOf(1),
        "dulcetDj" to listOf(1),
        "dulcetPlaylistMaker" to listOf(1),
        "dulcetPlaylistFolders" to listOf(1),
        "dulcetSmartPlaylists" to listOf(1),
    ) + (if(config.musicAssistant!=null)mapOf("dulcetStreaming" to listOf(1)) else emptyMap()) + (if(config.routes.isNotEmpty())mapOf("dulcetRoutes" to listOf(1)) else emptyMap()) + (if(config.discover.enabled)mapOf("dulcetDiscover" to listOf(1)) else emptyMap()) +
        (if(config.discover.wishlistEnabled)mapOf("dulcetWishlist" to listOf(1)) else emptyMap())

    fun lastScanMillis(): Long? = db.read { string("SELECT value FROM meta WHERE key = 'last_scan'") }?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    fun requestScan() = launchBackground { scanner.scan() }

    fun handlers(): Map<String, Handler> = (connections.handlers() + browseHandlers(this) + userDataHandlers(this) + com.legitimateapps.dulcet.server.api.playlistPeopleHandlers(this) + com.legitimateapps.dulcet.server.api.playlistFolderHandlers(this) + com.legitimateapps.dulcet.server.api.smartPlaylistHandlers(this) + mediaHandlers(this) + com.legitimateapps.dulcet.server.api.discoverHandlers(this) + com.legitimateapps.dulcet.server.api.wishlistHandlers(this) + com.legitimateapps.dulcet.server.api.streamingHandlers(this) + com.legitimateapps.dulcet.server.api.playlistMakerHandlers(this) + com.legitimateapps.dulcet.server.api.djHandlers(this)).mapValues { (_, handler) ->
        { call -> com.legitimateapps.dulcet.server.api.authorizeRest(this, call); handler(call) }
    }

    fun restApi() = RestApi(users, handlers(), open = setOf("getOpenSubsonicExtensions"), db = db, clientAddresses = config.clientAddresses, auth = apiAuth, accountGuesses = accountGuesses)
}

fun Application.dulcetModule(ctx: ServerContext) {
    ctx.testing.markServed()
    ctx.dj.files.start()
    ctx.wishFulfilment.start(this)
    ctx.wishJobs.start(this)
    ctx.lidarrWishes.start(this)
    monitor.subscribe(io.ktor.server.application.ServerReady) { ctx.serviceSongs.start() }
    monitor.subscribe(io.ktor.server.application.ApplicationStopping) { ctx.close() }
    launch(kotlinx.coroutines.Dispatchers.IO) {
        while(isActive) {
            delay(1000)
            runCatching { ctx.apiWebhooks.maintenance() }.onFailure { log.warn("webhook maintenance failed") }
        }
    }
    launch {
        while (isActive) {
            delay(60_000)
            // A pass that fails must not end the ones after it; one that the closing server cuts short is no failure.
            runCatching { ctx.apiAuth.maintenance() }.onFailure { if (isActive) log.warn("sign-in maintenance failed: {}", it.plain()) }
            runCatching { ctx.apiEvents.maintenance() }.onFailure { if (isActive) log.warn("event maintenance failed: {}", it.plain()) }
            runCatching { ctx.journal.prune() }.onFailure { if (isActive) log.warn("change journal maintenance failed: {}", it.plain()) }
        }
    }
    val api = ctx.restApi()
    // The engine's uncaught-error report can include the entire request, even a signed media address.
    intercept(ApplicationCallPipeline.Monitoring) {
        try {
            ctx.waiting.during(call) { proceed() }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (call.response.isCommitted) {
                if (error !is IOException) log.warn("Response interrupted: {}", error.plain())
                throw kotlinx.coroutines.CancellationException("Response interrupted")
            }
            log.error("Request failed: {}", error.plain())
            call.respond(io.ktor.http.HttpStatusCode.InternalServerError)
        }
    }
    val players = ctx.serviceSongs.players
    intercept(ApplicationCallPipeline.Plugins) {
        if (players?.callback(call) == true) return@intercept
        try {
            ctx.connections.receive(call)
            ctx.connections.legacyDiscoveryDocument(call)?.let { document ->
                call.response.headers.append("Cache-Control", "no-store")
                call.respondText(document.toString(), ContentType.Application.Json)
                finish(); return@intercept
            }
        } catch (error: com.legitimateapps.dulcet.server.v1.ApiProblem) {
            call.response.headers.append("Cache-Control", "private, no-store")
            call.respond(io.ktor.http.HttpStatusCode.fromValue(error.status))
            finish(); return@intercept
        }
    }
    routing {
        // Where somebody looks first who has just started it: the address that worked here is the one the app wants.
        get("/") {
            if ("text/html" in call.request.headers[io.ktor.http.HttpHeaders.Accept].orEmpty()) StartPage.respond(call)
            else call.respondText("Dulcet Server\n\nIt is running. In the Dulcet app, enter the address of this page as the server address.\n", ContentType.Text.Plain)
        }
        players?.install(this)
        val prefixes = if (ctx.config.routes.isEmpty()) listOf("") else (ctx.config.routes.map { it.prefix } + listOfNotNull(ctx.config.publicUrl?.let { "" }) + ctx.config.legacyOwnershipAnchors.map { java.net.URI(it).rawPath.orEmpty().trimEnd('/') }).distinct()
        prefixes.forEach { prefix ->
            // Separate subtrees prevent Ktor from merging root/nested path nodes and
            // running another mount's interceptors around this mount's handlers.
            createChild(object : RouteSelector() {
                override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int) = RouteSelectorEvaluation.Transparent
            }).route(prefix.ifEmpty { "/" }) {
                intercept(ApplicationCallPipeline.Call) {
                    if (!ctx.connections.matchesMount(call, prefix)) {
                        call.response.headers.append("Cache-Control", "private, no-store")
                        call.respond(io.ktor.http.HttpStatusCode.fromValue(421))
                        finish(); return@intercept
                    }
                    proceed()
                }
                api.install(this)
                ctx.serviceSongs.services?.install(this)
                ctx.dulcetApi.install(this, prefix)
            }
        }
    }
}

private val log = LoggerFactory.getLogger("dulcet-server")

/** Why the server doesn't start: a password that stands in our own examples is known to everybody. */
internal fun refusal(env: Map<String, String>): String? =
    if (env["DULCET_ADMIN_PASSWORD"]?.trim()?.lowercase()?.replace('-', ' ') != "change me") null
    else "Dulcet Server doesn't start with the example's password: write your own in the line DULCET_ADMIN_PASSWORD (in compose.yml, or wherever you set it), and start it again."

private class CliException(val code: Int, override val message: String) : RuntimeException(message)

private val heldLocks = java.util.concurrent.ConcurrentHashMap.newKeySet<Path>()

/** Process-level exclusive lock on `server.lock`. The file stays on disk so another process never locks a new inode. */
internal fun tryServerLock(dataFolder: Path): AutoCloseable? {
    Files.createDirectories(dataFolder)
    val file = dataFolder.toAbsolutePath().normalize().resolve("server.lock")
    // POSIX fcntl releases every lock a process holds on an inode when any descriptor to it closes.
    if (!heldLocks.add(file)) return null
    val channel = try { FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE) }
        catch (error: Throwable) { heldLocks.remove(file); throw error }
    val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
        catch (error: Throwable) { runCatching { channel.close() }; heldLocks.remove(file); throw error }
    if (lock == null) { runCatching { channel.close() }; heldLocks.remove(file); return null }
    return AutoCloseable { try { runCatching { lock.release() }; runCatching { channel.close() } } finally { heldLocks.remove(file) } }
}

/** A lock file error never stops `serve`; a held lock is waited out briefly for a stopping server. */
internal fun acquireServeLock(dataFolder: Path, err: PrintStream, waitMillis: Long = 60_000L): AutoCloseable {
    fun attempt(): AutoCloseable? = try { tryServerLock(dataFolder) } catch (error: IOException) {
        log.warn("could not lock {}/server.lock ({}); continuing anyway", dataFolder, describeIo(error))
        AutoCloseable {}
    }
    attempt()?.let { return it }
    err.println("Waiting for another dulcet-server on $dataFolder to stop...")
    val deadline = System.nanoTime() + waitMillis * 1_000_000L
    while (System.nanoTime() < deadline) {
        Thread.sleep(minOf(250L, ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L)))
        attempt()?.let { return it }
    }
    throw CliException(1, "Another dulcet-server is still running on $dataFolder; stop it before starting a new one.")
}

private fun describeIo(error: IOException): String = when (error) {
    is AccessDeniedException -> "Permission denied: ${error.file}${error.reason?.let { " ($it)" } ?: ""}"
    is NoSuchFileException -> "File not found: ${error.file}"
    is FileSystemException -> listOfNotNull(error.reason, error.file).joinToString(": ").ifEmpty { error.toString() }
    else -> error.message?.takeUnless { it.isBlank() || "?" in it || "://" in it } ?: error.javaClass.simpleName
}

private val TOP_USAGE = """
    usage: dulcet-server [serve|scan|user|import] [--music=DIR --data=DIR --port=N]
      serve   start the server
      scan    scan the music folder
      user    manage accounts (run `dulcet-server user` for help)
      import  import user data from another server
""".trimIndent()

private val USER_USAGE = """
    usage:
      dulcet-server user add <name> [--admin]
      dulcet-server user list
      dulcet-server user token <name> [--scopes=scope,scope]
      dulcet-server user library <name> [everything|added]

    Password for `user add`: set DULCET_USER_PASSWORD or enter it at the prompt
    (a password argument after <name> is accepted too, though visible to other local users).
""".trimIndent()

fun main(argv: Array<String>) {
    val code = runCli(argv)
    if (code != 0) exitProcess(code)
}

internal fun runCli(
    argv: Array<String>,
    env: Map<String, String> = System.getenv(),
    out: PrintStream = System.out,
    err: PrintStream = System.err,
    promptPassword: (() -> String?)? = System.console()?.let { console -> { console.readPassword("Password: ")?.concatToString() } },
    busyTimeoutMillis: Int = Db.COMMAND_BUSY_TIMEOUT_MILLIS,
    serveLockWaitMillis: Long = 60_000L,
): Int {
    val positional = argv.filterNot { it.startsWith("--") }
    val options = argv.filter { it.startsWith("--") }.associate { option ->
        val body = option.removePrefix("--")
        if ('=' in body) body.substringBefore('=') to body.substringAfter('=') else body to "true"
    }
    return try {
        when (positional.firstOrNull() ?: "serve") {
            "serve" -> {
                refusal(env)?.let { throw CliException(2, it) }
                val config = Config.load(options, env)
                acquireServeLock(config.dataFolder, err, serveLockWaitMillis).use {
                    Db.open(config.dataFolder.resolve("dulcet.db")).use { db ->
                        ServerContext(config, db).use { ctx -> serve(ctx, env) }
                    }
                }
            }
            "scan" -> {
                val config = Config.load(options, env)
                val lock = tryServerLock(config.dataFolder)
                    ?: throw CliException(1, "Dulcet Server is running on ${config.dataFolder}; it looks for new music by itself, or at once after POST /dulcet/v1/admin/scans or /rest/startScan. To scan from here, stop it first.")
                lock.use {
                    Db.open(config.dataFolder.resolve("dulcet.db")).use { db ->
                        ServerContext(config, db).use { ctx ->
                            val result = ctx.scanner.scan()
                            kotlinx.coroutines.runBlocking { ctx.wishFulfilment.drain() }
                            ctx.lyricsSearch.awaitIdle()
                            out.println("scan: $result")
                        }
                    }
                }
            }
            "user" -> userCommand(dataFolder(options, env), positional.drop(1), options, env, out, promptPassword, busyTimeoutMillis)
            "import" -> importCommand(positional.drop(1), options, env, out)
            else -> throw CliException(2, TOP_USAGE)
        }
        0
    } catch (error: CliException) {
        err.println(error.message)
        error.code
    } catch (error: IllegalArgumentException) {
        err.println(error.message?.takeUnless { "?" in it || "://" in it } ?: "Invalid argument.")
        2
    } catch (error: SQLException) {
        val busy = error is org.sqlite.SQLiteException && (error.resultCode.code and 0xff) in setOf(5, 6)
        err.println(if (busy) "Database is busy after waiting ${busyTimeoutMillis / 1000} seconds; try again once the current server operation finishes." else "Database error: ${error.plain()}")
        1
    } catch (error: IOException) {
        err.println(describeIo(error))
        1
    } catch (error: UnsupportedOperationException) {
        err.println(error.message ?: "Unsupported operation.")
        1
    }
}

private fun dataFolder(options: Map<String, String>, env: Map<String, String>): Path =
    Paths.get(options["data"] ?: env["DULCET_DATA"] ?: "./data").toAbsolutePath().normalize()

private fun openExisting(dataFolder: Path, busyTimeoutMillis: Int, vararg tables: String): Db {
    val file = dataFolder.resolve("dulcet.db")
    if (!Files.isRegularFile(file)) throw CliException(1, "No database found in $dataFolder; start dulcet-server serve first, or pass --data=DIR.")
    val db = Db.openExisting(file, busyTimeoutMillis)
    try {
        db.read {
            val version = long("PRAGMA user_version").toInt()
            if (version < Schema.VERSION) throw CliException(1, "Database in $dataFolder uses schema version $version (expected ${Schema.VERSION}); start dulcet-server serve once to upgrade it.")
            if (version > Schema.VERSION) throw CliException(1, "Database in $dataFolder uses newer schema version $version (expected ${Schema.VERSION}); use the matching version of dulcet-server.")
            val missing = tables.any { long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?", it) == 0L } ||
                ("user" in tables && (query("PRAGMA table_info(user)") { it.string("name") }.none { it == "password_hash" } || long("SELECT EXISTS(SELECT 1 FROM user WHERE password_hash IS NULL)") != 0L))
            if (missing) throw CliException(1, "Database in $dataFolder is not ready for this command; start dulcet-server serve once first.")
        }
        return db
    } catch (error: Throwable) {
        runCatching { db.close() }.onFailure { error.addSuppressed(it) }
        throw error
    }
}

private fun serve(ctx: ServerContext, env: Map<String, String>) {
    val adminUser = env["DULCET_ADMIN_USER"]
    val adminPassword = env["DULCET_ADMIN_PASSWORD"]
    if (adminUser != null && adminPassword != null && ctx.users.find(adminUser) == null) {
        ctx.users.create(adminUser, adminPassword, isAdmin = true)
        log.info("Created an administrator account")
    }
    if (ctx.users.count() == 0L) log.info("Create the first account with `dulcet-server user add <name> --admin`")
    val transcodeSweep = Thread({
        try {
            while (!Thread.currentThread().isInterrupted) {
                runCatching { ctx.mp3Cache.sweep(ctx.transcodeCache) }
                    .onFailure { log.warn("transcode sweep failed: {}", it.plain()) }
                Thread.sleep(5 * 60_000L)
            }
        } catch (_: InterruptedException) {}
    }, "transcode-sweep").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    // Reserve the scan synchronously before any measurement can be admitted.
    if (ctx.config.scanOnStart) ctx.scanner.startOrJoin(force = false) { launchBackground(it) }
    ctx.lyricsSearch.request()
    ctx.startLoudness()
    ctx.startFirstYears()
    ctx.startCoversAhead()
    ctx.startFlacsAhead()
    ctx.startLightAhead()
    ctx.playlistMaker.start()
    ctx.smartPlaylists.start()
    // Fills the song popularity tables from answers already stored, without waiting for a scan to finish.
    ctx.artistPopularity.refreshLibrary()
    ctx.firstReleases.refresh()
    launchBackground { ctx.home.prepare(); ctx.radio.prepare() }
    if (ctx.config.watchSeconds > 0) {
        Thread({
            while (true) {
                Thread.sleep(ctx.config.watchSeconds * 1000)
                runCatching { ctx.scanner.scan(force = false) }.onFailure { log.warn("periodic scan failed: {}", it.plain()) }
            }
        }, "rescan").apply { isDaemon = true }.start()
    }
    val artworkSweep = Thread({
        try {
            Thread.sleep(5 * 60_000L)
            while (!Thread.currentThread().isInterrupted) {
                runCatching { ctx.artwork.sweep() }.onFailure { log.warn("artwork sweep failed: {}", it.plain()) }
                Thread.sleep(86_400_000L)
            }
        } catch (_: InterruptedException) {}
    }, "artwork-sweep").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    log.info("Dulcet Server {} on {}:{}, music {}", SERVER_VERSION, ctx.config.bind, ctx.config.port, ctx.config.musicFolder.fileName)
    try { embeddedServer(CIO, port = ctx.config.port, host = ctx.config.bind) { dulcetModule(ctx) }.start(wait = true) }
    finally { transcodeSweep.interrupt(); artworkSweep.interrupt() }
}

private fun userCommand(
    dataFolder: Path,
    args: List<String>,
    options: Map<String, String>,
    env: Map<String, String>,
    out: PrintStream,
    promptPassword: (() -> String?)?,
    busyTimeoutMillis: Int,
) {
    when (args.firstOrNull()) {
        "add" -> {
            if (args.size !in 2..3) throw CliException(2, "usage: dulcet-server user add <name> [--admin]")
            val name = args[1]
            if (name.isBlank()) throw CliException(2, "User name cannot be empty.")
            val adminOption = options["admin"]
            if (adminOption != null && adminOption !in setOf("true", "false")) throw CliException(2, "Expected --admin or --admin=true|false.")
            val isAdmin = adminOption == "true"
            val password = when {
                args.size >= 3 -> args[2]
                "DULCET_USER_PASSWORD" in env -> env.getValue("DULCET_USER_PASSWORD")
                promptPassword != null -> promptPassword() ?: throw CliException(2, "No password entered.")
                else -> throw CliException(2, "No terminal for a password prompt; set DULCET_USER_PASSWORD or run with an interactive terminal.")
            }
            if (password.isEmpty()) throw CliException(2, "Password cannot be empty.")
            val dbFile = dataFolder.resolve("dulcet.db")
            if (!Files.exists(dbFile)) {
                tryServerLock(dataFolder)?.use {
                    if (!Files.exists(dbFile)) {
                        val vault = PasswordVault.fromDataFolder(dataFolder)
                        Db.open(dbFile).use { db ->
                            db.write { ApiAuth.install(this) }
                            Users(db, vault).create(name, password, isAdmin)
                        }
                        out.println("user $name ready")
                        return
                    }
                }
            }
            openExisting(dataFolder, busyTimeoutMillis, "user").use { db ->
                val vault = PasswordVault.fromDataFolder(dataFolder)
                val users = Users(db, vault)
                val sealed = vault.seal(password)
                val hash = SlowHash.hash(password)
                db.write {
                    Journal.rememberExternalWrite(this, dataFolder)
                    if (Users.find(this, name) != null) users.setPasswordSealed(this, name, sealed, hash)
                    else users.createSealed(this, name, sealed, hash, isAdmin)
                }
            }
            out.println("user $name ready")
        }
        "list" -> {
            if (args.size != 1) throw CliException(2, "usage: dulcet-server user list")
            openExisting(dataFolder, busyTimeoutMillis, "user").use { db ->
                db.read { Users.all(this) }.forEach { out.println("${it.name}${if (it.isAdmin) " (admin)" else ""}") }
            }
        }
        "token" -> {
            if (args.size != 2) throw CliException(2, "usage: dulcet-server user token <name> [--scopes=scope,scope]")
            val name = args[1]
            val requested = options["scopes"]?.let { raw ->
                val parts = raw.split(',').map(String::trim)
                if (parts.isEmpty() || parts.any(String::isEmpty)) throw CliException(2, "Scopes list cannot be empty.")
                val unknown = parts.filter { it !in ApiAuth.SCOPES }
                if (unknown.isNotEmpty()) throw CliException(2, "Unknown scope: ${unknown.joinToString(", ")}.")
                parts.toSet()
            }
            openExisting(dataFolder, busyTimeoutMillis, "user", "api_grant", "api_credential").use { db ->
                val user = db.read { Users.find(this, name) } ?: throw CliException(1, "Unknown user: $name")
                val scopes = requested ?: ApiAuth.SCOPES.filter { it !in ApiAuth.ADMIN_SCOPES || user.isAdmin }.toSet()
                val forbidden = scopes.filter { it in ApiAuth.ADMIN_SCOPES && !user.isAdmin }
                if (forbidden.isNotEmpty()) throw CliException(1, "User ${user.name} is not an administrator and cannot hold scope: ${forbidden.joinToString(", ")}.")
                out.println(ApiAuth.createPersonalToken(db, user, scopes))
            }
        }
        // The owner's way to set a person's Library, as the person does in the app.
        "library" -> {
            if (args.size !in 2..3) throw CliException(2, "usage: dulcet-server user library <name> [everything|added]")
            val name = args[1]
            val target = args.getOrNull(2)?.also { shows ->
                if (shows !in LIBRARY_SHOWS_VALUES) throw CliException(2, "Expected `everything` or `added`, got: $shows.")
            }
            val tables = if (target != null) arrayOf("user", "api_profile") else arrayOf("user")
            openExisting(dataFolder, busyTimeoutMillis, *tables).use { db ->
                val user = db.read { Users.find(this, name) } ?: throw CliException(1, "Unknown user: $name")
                val shows = if (target != null) {
                    db.write {
                        Journal.rememberExternalWrite(this, dataFolder)
                        setLibraryShows(user.id, target, System.currentTimeMillis())
                    }
                    target
                } else {
                    db.read {
                        if (long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='api_profile'") > 0L) libraryShows(user.id)
                        else DEFAULT_LIBRARY_SHOWS
                    }
                }
                out.println("${user.name}: $shows")
            }
        }
        else -> throw CliException(2, USER_USAGE)
    }
}

private fun importCommand(args: List<String>, options: Map<String, String>, env: Map<String, String>, out: PrintStream) {
    if (args.firstOrNull() != "navidrome") throw CliException(2, "usage: dulcet-server import navidrome --url=URL --user=NAME --into=LOCAL_USER [--password=PW] [--dry-run]")
    val intoName = options["into"]?.takeIf(String::isNotBlank) ?: throw CliException(2, "Missing --into=<dulcet user>.")
    val url = options["url"]?.takeIf(String::isNotBlank) ?: throw CliException(2, "Missing --url=<server url>.")
    val username = options["user"]?.takeIf(String::isNotBlank) ?: throw CliException(2, "Missing --user=<remote user>.")
    val password = options["password"] ?: env["DULCET_IMPORT_PASSWORD"]
        ?: throw CliException(2, "Set DULCET_IMPORT_PASSWORD or pass --password=<remote password>.")
    val config = Config.load(options, env)
    val lock = tryServerLock(config.dataFolder)
        ?: throw CliException(1, "Dulcet Server is running on ${config.dataFolder}; stop it before running import, then start it again.")
    lock.use {
        Db.open(config.dataFolder.resolve("dulcet.db")).use { db ->
            ServerContext(config, db).use { ctx ->
                val into = ctx.users.find(intoName) ?: throw CliException(1, "Unknown Dulcet user: $intoName")
                val report = try {
                    NavidromeImporter(ctx).run(
                        ImportOptions(url = url, username = username, password = password, intoUserId = into.id, dryRun = options["dry-run"] == "true"),
                    )
                } catch (error: IllegalStateException) {
                    throw CliException(1, error.message ?: "Import failed.")
                }
                out.println(report.summary())
            }
        }
    }
}
