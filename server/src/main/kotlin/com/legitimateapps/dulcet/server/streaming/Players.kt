package com.legitimateapps.dulcet.server.streaming

import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.path
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import com.legitimateapps.dulcet.server.v1.BodyRead
import com.legitimateapps.dulcet.server.v1.readBodyLimited
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.route
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.net.URI
import java.util.UUID

/** Sends Music Assistant a command. */
internal typealias Command = suspend (String, java.time.Duration, kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) -> kotlinx.serialization.json.JsonElement

/** A song's address at Music Assistant, good until its player is given another. */
internal class Handed(val address: URI)

/**
 * The players Dulcet signs on with. Each is a UPnP MediaRenderer, the kind that fetches a song as a
 * file: Music Assistant declares the length of what it hands one and answers byte ranges. A player
 * holds one song, so as many songs are ready at once as there are players in use.
 *
 * A player reports that it plays for as long as its song is in use here. What the listener's own
 * device does (pause, jump) is between it and this server.
 */
internal class Players(private val assistant: MusicAssistant, private val settings: MusicAssistantSettings, private val secret: String, count: Int, private val scope: CoroutineScope, private val port: Int = 4533) {
    inner class Player(val number: Int) {
        val udn = "uuid:" + UUID.nameUUIDFromBytes("$secret $number".toByteArray())
        /** The song it was handed last, from Music Assistant's own stream address. */
        @Volatile var address: URI? = null
        val lock = Mutex()
        /** Its name for Music Assistant's queue commands, known once it has signed on. */
        @Volatile var queue: String? = null
        @Volatile var playing = false
        @Volatile var uri = ""
        @Volatile var metadata = ""
        @Volatile var since = 0L
        @Volatile var handed: CompletableDeferred<Unit>? = null
        /** The last command to play something, until Music Assistant has answered it. */
        @Volatile var asked: Job? = null
        val seconds get() = duration.find(metadata)?.groupValues?.get(1)?.split(':')?.fold(0.0) { sum, part -> sum * 60 + (part.toDoubleOrNull() ?: 0.0) }?.toInt() ?: 0
        // Never reaches the end: Music Assistant would take the song for finished and let go of it.
        val position get() = if (!playing) 0 else ((System.nanoTime() - since) / 1_000_000_000).toInt().coerceIn(0, (seconds - 15).coerceAtLeast(0))
    }

    private val path = "/players/$secret"
    @Volatile private var authority: String? = null

    fun callback(call: ApplicationCall) = call.request.path().startsWith("$path/")
    /** Tells this running server from one on a copy of its data. */
    private val run = UUID.randomUUID().toString()
    val all = List(count) { Player(it + 1) }
    private val log = LoggerFactory.getLogger("dulcet-streaming")
    private val signing = Mutex()
    private val refused: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Has [player] fetch [media] (a Music Assistant uri), asked for by [by], and answers with the address it is handed. */
    suspend fun play(player: Player, media: String, by: Command = assistant::call): Handed = try { hand(player, media, by) } catch (error: MusicAssistantFailure) {
        if (error.status == 409 || player.queue != null && !UNAVAILABLE.containsMatchIn(error.details)) throw error
        // It lost sight of the player, as after a restart on either side.
        player.queue = null
        signOn()
        hand(player, media, by)
    }

    private suspend fun hand(player: Player, media: String, by: Command): Handed = player.lock.withLock {
        // The command before this one is over first, or its song's address would be taken for this one's.
        player.asked?.join()
        val queue = player.queue ?: throw MusicAssistantFailure(0, "${player.udn} is not available")
        val handed = CompletableDeferred<Unit>()
        player.address = null
        player.handed = handed
        // Outlives a caller that gives up: Music Assistant goes on with it all the same.
        val asked = scope.async { runCatching { by("player_queues/play_media", COMMAND) { put("queue_id", queue); put("media", media); put("option", "replace") } } }
        player.asked = asked
        try {
            // The address may come first, but a second command while the first runs would restart the song.
            (withTimeoutOrNull(HANDOVER_MILLIS) { asked.await() } ?: throw MusicAssistantFailure(0, "the service took too long")).getOrThrow()
            withTimeoutOrNull(2_000) { handed.await() }
            Handed(player.address ?: throw MusicAssistantFailure(0, "no address for the song"))
        } finally { player.handed = null }
    }

    /** The connection [player]'s song really comes from. Music Assistant looks for the song elsewhere when its own account is busy. */
    suspend fun source(player: Player): String? =
        (((player.queue?.let { queue -> assistant.call("player_queues/get") { put("queue_id", queue) } } as? JsonObject)?.get("current_item") as? JsonObject)?.get("streamdetails") as? JsonObject)?.text("provider")

    /** Lets go of the player's song, at Music Assistant too. Afterwards nothing of it can still arrive. */
    suspend fun release(player: Player) = player.lock.withLock {
        val asked = player.asked ?: return@withLock
        asked.join()
        player.playing = false
        player.queue?.let { queue ->
            runCatching { assistant.call("player_queues/clear") { put("queue_id", queue) } }
                .onSuccess { player.asked = null }
        }
        Unit
    }

    /** The players Music Assistant can reach just now. */
    val ready get() = all.filter { it.queue != null }

    /**
     * Makes Music Assistant know the players and waits for the first it can reach. Called again it
     * takes in those that have come since and leaves out those it has lost.
     */
    suspend fun signOn() = signing.withLock {
        learnStreams()
        suspend fun dlna() = assistant.call("config/providers").objects().firstOrNull { it.text("domain") == "dlna" }?.text("instance_id")
        val provider = dlna() ?: run { assistant.call("config/providers/setup") { put("provider_domain", "dlna") }; dlna() }
            ?: throw MusicAssistantFailure(0, "Music Assistant has no DLNA player provider")
        val held = (assistant.call("config/providers/get_value") { put("instance_id", provider); put("key", ADDRESSES) } as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val home = settings.playerUrl?.let { URI(it).resolve("/").toString().trimEnd('/') }
            ?: withContext(Dispatchers.IO) { ownAddress(settings.url, port) }
        authority = URI(home).rawAuthority
        val ours = all.map { "$home$path/${it.number}/description.xml" }
        // A server on a copy of this one's data has the same players. Both signing on would take turns at replacing each other.
        held.filter { "$path/" in it && it !in ours }.distinctBy { it.substringBefore(path) }.forEach { address ->
            val other = assistant.header(address, RUN)
            if (other != null && other != run) throw MusicAssistantFailure(0, "another Dulcet Server with a copy of this data answers at ${address.substringBefore(path)} and plays for Music Assistant")
        }
        val told = held.containsAll(ours)
        if (!told) assistant.call("config/providers/save") {
            put("provider_domain", "dlna"); put("instance_id", provider)
            putJsonObject("values") { put(ADDRESSES, JsonArray((held.filterNot { "$path/" in it || "/players/" in it && it.startsWith(home) } + ours).map(::JsonPrimitive))) }
        }
        for (attempt in 0..30) {
            val known = assistant.call("players/all").objects().filter { (it["available"] as? JsonPrimitive)?.contentOrNull == "true" }
                .flatMap { found -> found["protocols"].objects().mapNotNull { it.text("protocol_id") }.map { it to found.text("player_id") } }.toMap()
            for (player in all) {
                val queue = known[player.udn]
                if (queue == null) player.queue = null else if (player.queue != queue) prepare(player, queue)
            }
            if (ready.isNotEmpty()) return@withLock
            // It looks for players it lost only now and then; starting its provider again makes it look now.
            if (attempt == 0 && told) assistant.call("config/providers/reload") { put("instance_id", provider) }
            delay(1_000)
        }
        throw MusicAssistantFailure(0, "Music Assistant did not reach this server's players at $home. Where it needs another address, set integration-music-assistant-player-url")
    }

    private suspend fun prepare(player: Player, queue: String) {
        assistant.call("config/players/save") {
            put("player_id", queue)
            putJsonObject("values") { put("${player.udn}||protocol||playback_quality", "compressed"); put("hide_in_ui", true) }
        }
        assistant.call("config/player_queues/save") { put("queue_id", queue); putJsonObject("values") { put("volume_normalization", "disabled") } }
        assistant.call("player_queues/autoplay") { put("queue_id", queue); put("autoplay_enabled", false) }
        assistant.call("player_queues/crossfade") { put("queue_id", queue); put("crossfade_enabled", false) }
        player.queue = queue
    }

    // ---- what Music Assistant asks of a player ---------------------------------------------------

    fun install(route: Route) = route.route("$path/{player}/{rest...}") {
        handle {
            // Reached from anywhere this server is, but meant for Music Assistant alone.
            if (!fromAssistant(call)) return@handle call.respondText("", status = HttpStatusCode.NotFound)
            val player = call.parameters["player"]?.toIntOrNull()?.let { all.getOrNull(it - 1) }
            val rest = call.parameters.getAll("rest").orEmpty().joinToString("/")
            when {
                player == null -> call.respondText("", status = HttpStatusCode.NotFound)
                call.request.httpMethod == HttpMethod.Get && rest == "description.xml" -> xml(call, description(player))
                call.request.httpMethod == HttpMethod.Get && rest.endsWith(".xml") -> services[rest.removeSuffix(".xml")]?.let { xml(call, actions(it)) } ?: call.respondText("", status = HttpStatusCode.NotFound)
                call.request.httpMethod == HttpMethod.Post -> control(call, player)
                call.request.httpMethod.value == "SUBSCRIBE" -> {
                    call.response.header("SID", "uuid:${UUID.randomUUID()}"); call.response.header("TIMEOUT", "Second-1800")
                    call.respondText("")
                }
                else -> call.respondText("")
            }
        }
    }

    /**
     * Whether a call can be Music Assistant's: from the home network and through no proxy. Its own
     * address is not asked for, since a container's calls arrive under another one. The secret in the
     * path is what keeps everybody else out.
     */
    private fun fromAssistant(call: RoutingCall): Boolean {
        val peer = call.request.local.remoteAddress.substringBefore('%')
        // Music Assistant can stand in the same network as a trusted proxy, so its address alone says nothing.
        val ok = fromHome(call) &&
            call.request.headers.getAll("Host")?.singleOrNull()?.equals(authority, ignoreCase = true) == true &&
            call.request.headers.names().none { it.startsWith("X-Forwarded-", ignoreCase = true) }
        if (!ok && refused.size < 20 && refused.add(peer)) log.warn("refused a call to this server's players from outside the home network or through a proxy")
        return ok
    }

    /** Where Music Assistant serves songs, by its own account when this server signed on. A song is fetched from nowhere else, whoever hands over the address. */
    @Volatile private var streams: Set<Pair<String, Int>> = emptySet()

    private fun fromStreams(address: URI) = address.scheme == "http" && address.userInfo == null && address.host != null && (address.host to address.port) in streams

    private suspend fun learnStreams() {
        suspend fun setting(key: String) = (assistant.call("config/core/get_value") { put("domain", "streams"); put("key", key) } as? JsonPrimitive)?.contentOrNull
        val port = setting("bind_port")?.toIntOrNull() ?: throw MusicAssistantFailure(0, "Music Assistant did not say where it serves songs")
        val named = setting("publish_ip")?.takeUnless { it == "auto" }
        val own = (assistant.call("info") as? JsonObject)?.text("base_url")
        streams = listOfNotNull(named, URI(settings.url).host, own?.let { runCatching { URI(it).host }.getOrNull() }).map { it to port }.toSet()
    }

    private suspend fun xml(call: RoutingCall, text: String) = call.also { it.response.header(RUN, run) }.respondText("<?xml version=\"1.0\"?>$text", ContentType.Text.Xml)

    private suspend fun control(call: RoutingCall, player: Player) {
        val action = call.request.header("SOAPACTION")?.trim('"').orEmpty()
        val name = action.substringAfter('#')
        val body = when (val read = call.readBodyLimited(200_000) { true }) {
            is BodyRead.Ok -> read.text
            BodyRead.TooLarge -> return call.respondText("", status = HttpStatusCode.PayloadTooLarge)
            BodyRead.TimedOut -> { call.response.header("Retry-After", "5"); return call.respondText("", status = HttpStatusCode.TooManyRequests) }
            BodyRead.Busy -> { call.response.header("Retry-After", "5"); return call.respondText("", status = HttpStatusCode.TooManyRequests) }
        }
        val given = element.findAll(body).associate { it.groupValues[1] to unescape(it.groupValues[2]) }
        val answer: List<Pair<String, Any>> = when (name) {
            "SetAVTransportURI" -> {
                val address = given["CurrentURI"].orEmpty()
                player.uri = address; player.metadata = given["CurrentURIMetaData"].orEmpty(); player.playing = false; player.since = System.nanoTime()
                runCatching { URI(address) }.getOrNull()?.takeIf(::fromStreams)?.let { player.address = it; player.handed?.complete(Unit) }
                emptyList()
            }
            "Play" -> { player.since = System.nanoTime(); player.playing = true; emptyList() }
            "Stop" -> { player.playing = false; emptyList() }
            "GetTransportInfo" -> listOf("CurrentTransportState" to if (player.playing) "PLAYING" else "STOPPED", "CurrentTransportStatus" to "OK", "CurrentSpeed" to "1")
            "GetPositionInfo" -> listOf("Track" to 1, "TrackDuration" to clock(player.seconds), "TrackMetaData" to player.metadata, "TrackURI" to player.uri, "RelTime" to clock(player.position), "AbsTime" to clock(player.position), "RelCount" to 0, "AbsCount" to 0)
            "GetMediaInfo" -> listOf("NrTracks" to 1, "MediaDuration" to clock(player.seconds), "CurrentURI" to player.uri, "CurrentURIMetaData" to player.metadata, "NextURI" to "", "NextURIMetaData" to "", "PlayMedium" to "NETWORK", "RecordMedium" to "", "WriteStatus" to "")
            "GetTransportSettings" -> listOf("PlayMode" to "NORMAL", "RecQualityMode" to "")
            "GetDeviceCapabilities" -> listOf("PlayMedia" to "NETWORK", "RecMedia" to "", "RecQualityModes" to "")
            "GetCurrentTransportActions" -> listOf("Actions" to "Play,Stop,Seek")
            "GetVolume" -> listOf("CurrentVolume" to 100)
            "GetMute" -> listOf("CurrentMute" to 0)
            "GetProtocolInfo" -> listOf("Source" to "", "Sink" to "http-get:*:audio/mpeg:*")
            "GetCurrentConnectionIDs" -> listOf("ConnectionIDs" to "0")
            else -> emptyList()
        }
        xml(call, """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:${name}Response xmlns:u="${escape(action.substringBefore('#'))}">${answer.joinToString("") { (key, value) -> "<$key>${escape(value.toString())}</$key>" }}</u:${name}Response></s:Body></s:Envelope>""")
    }

    private fun description(player: Player): String {
        val list = services.keys.joinToString("") { name ->
            "<service><serviceType>urn:schemas-upnp-org:service:$name:1</serviceType><serviceId>urn:upnp-org:serviceId:$name</serviceId>" +
                "<SCPDURL>$path/${player.number}/$name.xml</SCPDURL><controlURL>$path/${player.number}/$name/control</controlURL><eventSubURL>$path/${player.number}/$name/event</eventSubURL></service>"
        }
        return """<root xmlns="urn:schemas-upnp-org:device-1-0"><specVersion><major>1</major><minor>0</minor></specVersion><device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>""" +
            "<friendlyName>Dulcet ${player.number}</friendlyName><manufacturer>Dulcet</manufacturer><modelName>Dulcet Server</modelName><UDN>${player.udn}</UDN><serviceList>$list</serviceList></device></root>"
    }

    /** One service's actions, each "Name in,in -> out,out". */
    private fun actions(service: List<String>): String {
        val variables = LinkedHashMap<String, String>()
        val list = service.joinToString("") { line ->
            val (name, given, answered) = Regex("(\\w+) ?([\\w,]*) ?-> ?([\\w,]*)").matchEntire(line)!!.destructured
            fun arguments(names: String, direction: String) = names.split(',').filter(String::isNotEmpty).joinToString("") { argument ->
                val variable = related[argument] ?: "A_ARG_TYPE_$argument"
                variables[variable] = numbers[argument] ?: "string"
                "<argument><name>$argument</name><direction>$direction</direction><relatedStateVariable>$variable</relatedStateVariable></argument>"
            }
            "<action><name>$name</name><argumentList>${arguments(given, "in")}${arguments(answered, "out")}</argumentList></action>"
        }
        val table = variables.entries.joinToString("") { (name, type) ->
            val limits = if (name == "Volume") "<allowedValueRange><minimum>0</minimum><maximum>100</maximum><step>1</step></allowedValueRange>" else ""
            "<stateVariable sendEvents=\"no\"><name>$name</name><dataType>$type</dataType>$limits</stateVariable>"
        }
        return """<scpd xmlns="urn:schemas-upnp-org:service-1-0"><specVersion><major>1</major><minor>0</minor></specVersion><actionList>$list</actionList><serviceStateTable>$table<stateVariable sendEvents="yes"><name>LastChange</name><dataType>string</dataType></stateVariable></serviceStateTable></scpd>"""
    }

    internal companion object {
        val FORWARDED = listOf("Forwarded", "X-Forwarded-For", "X-Real-IP", "Via")
        val UNAVAILABLE = Regex("unavailable|not available")
        const val ADDRESSES = "manual_discovery_ip_addresses"
        const val RUN = "X-Dulcet-Run"
        const val HANDOVER_MILLIS = 20_000L
        /** Longer than Music Assistant itself waits for a song's first sound, which is 30 s. */
        val COMMAND: java.time.Duration = java.time.Duration.ofSeconds(60)
        val duration = Regex("duration=\"([0-9:.]+)\"")
        val element = Regex("<(\\w+)>([^<]*)</\\w+>")
        val services = mapOf(
            "AVTransport" to listOf(
                "SetAVTransportURI InstanceID,CurrentURI,CurrentURIMetaData ->", "SetNextAVTransportURI InstanceID,NextURI,NextURIMetaData ->",
                "Play InstanceID,Speed ->", "Stop InstanceID ->", "Seek InstanceID,Unit,Target ->",
                "GetTransportInfo InstanceID -> CurrentTransportState,CurrentTransportStatus,CurrentSpeed",
                "GetPositionInfo InstanceID -> Track,TrackDuration,TrackMetaData,TrackURI,RelTime,AbsTime,RelCount,AbsCount",
                "GetMediaInfo InstanceID -> NrTracks,MediaDuration,CurrentURI,CurrentURIMetaData,NextURI,NextURIMetaData,PlayMedium,RecordMedium,WriteStatus",
                "GetCurrentTransportActions InstanceID -> Actions", "GetTransportSettings InstanceID -> PlayMode,RecQualityMode",
                "GetDeviceCapabilities InstanceID -> PlayMedia,RecMedia,RecQualityModes",
            ),
            "RenderingControl" to listOf("GetVolume InstanceID,Channel -> CurrentVolume", "SetVolume InstanceID,Channel,DesiredVolume ->", "GetMute InstanceID,Channel -> CurrentMute"),
            "ConnectionManager" to listOf("GetProtocolInfo -> Source,Sink", "GetCurrentConnectionIDs -> ConnectionIDs"),
        )
        val related = mapOf(
            "CurrentURI" to "AVTransportURI", "CurrentURIMetaData" to "AVTransportURIMetaData", "NextURI" to "NextAVTransportURI", "NextURIMetaData" to "NextAVTransportURIMetaData",
            "CurrentTransportState" to "TransportState", "CurrentTransportStatus" to "TransportStatus", "CurrentSpeed" to "TransportPlaySpeed", "Speed" to "TransportPlaySpeed",
            "Track" to "CurrentTrack", "TrackDuration" to "CurrentTrackDuration", "TrackMetaData" to "CurrentTrackMetaData", "TrackURI" to "CurrentTrackURI",
            "RelTime" to "RelativeTimePosition", "AbsTime" to "AbsoluteTimePosition", "RelCount" to "RelativeCounterPosition", "AbsCount" to "AbsoluteCounterPosition",
            "NrTracks" to "NumberOfTracks", "MediaDuration" to "CurrentMediaDuration", "Actions" to "CurrentTransportActions", "PlayMode" to "CurrentPlayMode",
            "CurrentVolume" to "Volume", "DesiredVolume" to "Volume", "CurrentMute" to "Mute", "Unit" to "A_ARG_TYPE_SeekMode", "Target" to "A_ARG_TYPE_SeekTarget",
            "Source" to "SourceProtocolInfo", "Sink" to "SinkProtocolInfo", "ConnectionIDs" to "CurrentConnectionIDs",
        )
        val numbers = mapOf("InstanceID" to "ui4", "Track" to "ui4", "NrTracks" to "ui4", "RelCount" to "i4", "AbsCount" to "i4", "CurrentVolume" to "ui2", "DesiredVolume" to "ui2", "CurrentMute" to "boolean")
        fun clock(seconds: Int) = "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
        /** Whether a call comes straight from the home network, through no proxy that says so. */
        internal fun fromHome(call: io.ktor.server.application.ApplicationCall): Boolean {
            val near = runCatching { InetAddress.getByName(call.request.local.remoteAddress.substringBefore('%')) }.getOrNull()
                ?.let { it.isLoopbackAddress || it.isSiteLocalAddress || it.isLinkLocalAddress || it.address.size == 16 && it.address[0].toInt() and 0xfe == 0xfc } ?: false
            return near && FORWARDED.none { call.request.header(it) != null }
        }

        fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        fun unescape(text: String) = text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
    }
}
