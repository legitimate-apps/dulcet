package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.api.Catalog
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
import com.legitimateapps.dulcet.server.auth.Users
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.importer.ImportOptions
import com.legitimateapps.dulcet.server.importer.NavidromeImporter
import com.legitimateapps.dulcet.server.lyrics.LrcLibProvider
import com.legitimateapps.dulcet.server.lyrics.LyricsService
import com.legitimateapps.dulcet.server.media.Artwork
import com.legitimateapps.dulcet.server.media.TranscodeParams
import com.legitimateapps.dulcet.server.media.Transcoder
import com.legitimateapps.dulcet.server.scan.Probe
import com.legitimateapps.dulcet.server.scan.Scanner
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
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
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
    val playlistMaker = com.legitimateapps.dulcet.server.playlists.PlaylistMaker(this)
    val playlistFolders = com.legitimateapps.dulcet.server.playlists.PlaylistFolders(this)
    val smartPlaylists = com.legitimateapps.dulcet.server.playlists.SmartPlaylists(this)
    val scanner = Scanner(db, config.musicFolder, Probe(config.ffprobe), atmosFolder = config.atmosFolder, afterLyricsScan = { lyricsSearch.request(); coversAhead?.request(); flacsAhead?.request() }, afterCatalogCommit={ delta -> loudness?.request(); wishFulfilment.enqueue(delta); artistPopularity.refreshLibrary(); firstReleases.refresh(); home.prepare(); radio.prepare(); songOrders.prepare() })
    override fun close() { serviceSongs.close(); playlistMaker.close(); smartPlaylists.close(); mp3Cache.close(); lyricsSearch.close(); loudness?.close(); firstYears?.close(); coversAhead?.close(); flacsAhead?.close(); discover.close(); charts.close(); discoverCache.close(); integrations.close();wishFulfilment.close();wishJobs.close();lidarrWishes.close();artistPopularity.close();similarArtists.close();firstReleases.close();discoverHttp.close() }
    val artwork = Artwork(db, config.musicFolder, config.dataFolder.resolve("cache"), config.ffmpeg, access, playlistPictures::covers, integrations.takeIf { it.configured }, apiMedia.pictureFolder).also { it.kept = apiMedia::picture }
    val transcoder = Transcoder(config.ffmpeg)
    internal val transcodeCache: Path = config.dataFolder.resolve("cache").resolve("transcode")
    internal val openSongs = com.legitimateapps.dulcet.server.media.OpenSongs()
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
        "dulcetSongSort" to listOf(1),
        "dulcetRadio" to listOf(1),
        "dulcetPlaylistMaker" to listOf(1),
        "dulcetPlaylistFolders" to listOf(1),
        "dulcetSmartPlaylists" to listOf(1),
    ) + (if(config.musicAssistant!=null)mapOf("dulcetStreaming" to listOf(1)) else emptyMap()) + (if(config.routes.isNotEmpty())mapOf("dulcetRoutes" to listOf(1)) else emptyMap()) + (if(config.discover.enabled)mapOf("dulcetDiscover" to listOf(1)) else emptyMap()) +
        (if(config.discover.wishlistEnabled)mapOf("dulcetWishlist" to listOf(1)) else emptyMap())

    fun lastScanMillis(): Long? = db.read { string("SELECT value FROM meta WHERE key = 'last_scan'") }?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    fun requestScan() = launchBackground { scanner.scan() }

    fun handlers(): Map<String, Handler> = (connections.handlers() + browseHandlers(this) + userDataHandlers(this) + com.legitimateapps.dulcet.server.api.playlistPeopleHandlers(this) + com.legitimateapps.dulcet.server.api.playlistFolderHandlers(this) + com.legitimateapps.dulcet.server.api.smartPlaylistHandlers(this) + mediaHandlers(this) + com.legitimateapps.dulcet.server.api.discoverHandlers(this) + com.legitimateapps.dulcet.server.api.wishlistHandlers(this) + com.legitimateapps.dulcet.server.api.streamingHandlers(this) + com.legitimateapps.dulcet.server.api.playlistMakerHandlers(this)).mapValues { (_, handler) ->
        { call -> com.legitimateapps.dulcet.server.api.authorizeRest(this, call); handler(call) }
    }

    fun restApi() = RestApi(users, handlers(), open = setOf("getOpenSubsonicExtensions"), db = db, clientAddresses = config.clientAddresses, auth = apiAuth)
}

fun Application.dulcetModule(ctx: ServerContext) {
    ctx.testing.markServed()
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
            runCatching { ctx.apiAuth.maintenance() }.onFailure { if (isActive) log.warn("sign-in maintenance failed", it) }
            runCatching { ctx.journal.prune() }.onFailure { if (isActive) log.warn("change journal maintenance failed", it) }
        }
    }
    val api = ctx.restApi()
    intercept(ApplicationCallPipeline.Monitoring) { ctx.waiting.during(call) { proceed() } }
    intercept(ApplicationCallPipeline.Plugins) {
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
        get("/") { call.respondText("Dulcet Server $SERVER_VERSION\n\nIt is running. In the Dulcet app, enter the address of this page as the server address.\n", ContentType.Text.Plain) }
        val prefixes = if (ctx.config.routes.isEmpty()) listOf("") else (ctx.config.routes.map { it.prefix } + ctx.config.legacyOwnershipAnchors.map { java.net.URI(it).rawPath.orEmpty().trimEnd('/') }).distinct()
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
                ctx.serviceSongs.players?.install(this)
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

fun main(argv: Array<String>) {
    val positional = argv.filterNot { it.startsWith("--") }
    val options = argv.filter { it.startsWith("--") }.associate { option ->
        val body = option.removePrefix("--")
        if ('=' in body) body.substringBefore('=') to body.substringAfter('=') else body to "true"
    }
    refusal(System.getenv())?.let { System.err.println(it); exitProcess(2) }
    val config = Config.load(options)
    Files.createDirectories(config.dataFolder)
    val db = Db.open(config.dataFolder.resolve("dulcet.db"))
    val ctx = ServerContext(config, db)
    try { when (positional.firstOrNull() ?: "serve") {
        "serve" -> serve(ctx)
        "scan" -> {
            val result = ctx.scanner.scan()
            kotlinx.coroutines.runBlocking { ctx.wishFulfilment.drain() }
            ctx.lyricsSearch.awaitIdle()
            println("scan: $result")
        }
        "user" -> userCommand(ctx, positional.drop(1), options)
        "import" -> importCommand(ctx, positional.drop(1), options)
        else -> {
            System.err.println("usage: dulcet-server [serve|scan|user add <name> <password> [--admin]|import navidrome --url=.. --user=.. --password=.. --into=<user> [--dry-run]] [--music=DIR --data=DIR --port=N]")
            exitProcess(2)
        }
    }
    } finally { ctx.close();db.close() }
}

private fun serve(ctx: ServerContext) {
    val env = System.getenv()
    val adminUser = env["DULCET_ADMIN_USER"]
    val adminPassword = env["DULCET_ADMIN_PASSWORD"]
    if (adminUser != null && adminPassword != null && ctx.users.find(adminUser) == null) {
        ctx.users.create(adminUser, adminPassword, isAdmin = true)
        log.info("created admin user from DULCET_ADMIN_USER")
    }
    if (ctx.users.count() == 0L) log.warn("no users yet: run `dulcet-server user add <name> <password> --admin` or set DULCET_ADMIN_USER and DULCET_ADMIN_PASSWORD")
    fun sweepTranscodes() {
        runCatching { ctx.mp3Cache.sweep(ctx.transcodeCache) }
            .onFailure { log.warn("transcode sweep failed: {}", it.toString()) }
    }
    sweepTranscodes()
    // Reserve the scan synchronously before any measurement can be admitted.
    if (ctx.config.scanOnStart) ctx.scanner.startOrJoin { launchBackground(it) }
    ctx.lyricsSearch.request()
    ctx.startLoudness()
    ctx.startFirstYears()
    ctx.startCoversAhead()
    ctx.startFlacsAhead()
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
                sweepTranscodes()
                runCatching { ctx.scanner.scan(force = false) }.onFailure { log.warn("periodic scan failed: {}", it.toString()) }
            }
        }, "rescan").apply { isDaemon = true }.start()
    }
    val artworkSweep = Thread({
        try {
            Thread.sleep(5 * 60_000L)
            while (!Thread.currentThread().isInterrupted) {
                runCatching { ctx.artwork.sweep() }.onFailure { log.warn("artwork sweep failed: {}", it.toString()) }
                Thread.sleep(86_400_000L)
            }
        } catch (_: InterruptedException) {}
    }, "artwork-sweep").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    log.info("Dulcet Server {} on {}:{}, music {}", SERVER_VERSION, ctx.config.bind, ctx.config.port, ctx.config.musicFolder.fileName)
    try { embeddedServer(CIO, port = ctx.config.port, host = ctx.config.bind) { dulcetModule(ctx) }.start(wait = true) }
    finally { artworkSweep.interrupt() }
}

private fun userCommand(ctx: ServerContext, args: List<String>, options: Map<String, String>) {
    when (args.firstOrNull()) {
        "add" -> {
            val name = args.getOrNull(1) ?: error("user add <name> <password>")
            val password = args.getOrNull(2) ?: System.getenv("DULCET_USER_PASSWORD") ?: System.console()?.readPassword("Password: ")?.concatToString() ?: error("Set DULCET_USER_PASSWORD or supply the password interactively")
            if (ctx.users.find(name) != null) ctx.users.setPassword(name, password) else ctx.users.create(name, password, options["admin"] == "true")
            println("user $name ready")
        }
        "list" -> ctx.users.all().forEach { println("${it.name}${if (it.isAdmin) " (admin)" else ""}") }
        "token" -> {
            val user = ctx.users.find(args.getOrNull(1) ?: error("user token <name> [--scopes=scope,scope]")) ?: error("Unknown user")
            val scopes = options["scopes"]?.split(',')?.toSet() ?: com.legitimateapps.dulcet.server.v1.API_SCOPES.filter { it !in com.legitimateapps.dulcet.server.v1.ApiAuth.ADMIN_SCOPES || user.isAdmin }.toSet()
            println(ctx.apiAuth.bootstrapPersonal(user, scopes))
        }
        // The owner's way to set a person's Library, as the person does in the app.
        "library" -> {
            val user = ctx.users.find(args.getOrNull(1) ?: error("user library <name> [everything|added]")) ?: error("Unknown user")
            args.getOrNull(2)?.let { shows ->
                require(shows in LIBRARY_SHOWS_VALUES) { "user library <name> [everything|added]" }
                ctx.db.write { setLibraryShows(user.id, shows, System.currentTimeMillis()) }
            }
            println("${user.name}: ${ctx.db.read { libraryShows(user.id) }}")
        }
        else -> error("user add <name> <password> [--admin] | user list | user library <name> [everything|added]")
    }
}

private fun importCommand(ctx: ServerContext, args: List<String>, options: Map<String, String>) {
    require(args.firstOrNull() == "navidrome") { "only `import navidrome` exists so far" }
    val into = ctx.users.find(options["into"] ?: error("--into=<dulcet user>")) ?: error("no such Dulcet user")
    val report = NavidromeImporter(ctx).run(
        ImportOptions(
            url = options["url"] ?: error("--url"),
            username = options["user"] ?: error("--user"),
            password = options["password"] ?: System.getenv("DULCET_IMPORT_PASSWORD") ?: error("--password or DULCET_IMPORT_PASSWORD"),
            intoUserId = into.id,
            dryRun = options["dry-run"] == "true",
        ),
    )
    println(report.summary())
}
