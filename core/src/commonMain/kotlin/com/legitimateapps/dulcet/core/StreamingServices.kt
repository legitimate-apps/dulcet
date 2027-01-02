package com.legitimateapps.dulcet.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** A streaming service this person has connected, or somebody shares with them ([own] false). */
@Serializable
public data class StreamingConnection(
    public val id: String,
    public val service: String,
    public val account: String? = null,
    public val own: Boolean = false,
    /** False when the service stopped taking the sign-in. */
    public val working: Boolean = true,
    public val label: String? = null,
    public val sharedBy: String? = null,
)

/** What Radio may play new songs from, the first asked first, and what can be connected. */
@Serializable
public data class StreamingServicesPage(
    public val service: List<StreamingConnection> = emptyList(),
    /** Empty where the server plays from no service. */
    public val available: List<String> = emptyList(),
    /** What else can be connected, for a place below those. */
    public val more: List<String> = emptyList(),
    /** How each service is shown; empty on a server that leaves that to the app. */
    public val about: List<StreamingServiceKind> = emptyList(),
    public val person: String? = null,
    public val personName: String? = null,
)

/** A streaming service as the server describes it, so that one this app has never heard of can be connected too. */
@Serializable
public data class StreamingServiceKind(
    public val service: String,
    public val name: String,
    /** `#RRGGBB`, behind the symbol. */
    public val color: String? = null,
    /** What somebody needs there, in a few words. */
    public val needs: String? = null,
    /** False until a song of it has been heard. */
    public val tried: Boolean = true,
    /** For `getCoverArt`: a white symbol on nothing. */
    public val symbol: String? = null,
    public val needsApp: Boolean = false,
)

@Serializable
public data class StreamingChoice(public val value: JsonPrimitive, public val title: String? = null) {
    public val text: String get() = value.content
}

@Serializable
public data class StreamingField(
    public val key: String,
    /** `text`, `secret`, `switch`, `choice` or `note`. */
    public val type: String = "text",
    /** At a service that is signed in to on its own page, [StreamingStep.url]: the cookie that holds this value then. */
    public val cookie: String? = null,
    /** Once [cookie] is there, the value is all of that site's cookies, as a browser sends them. */
    public val whole: Boolean = false,
    public val label: String? = null,
    public val help: String? = null,
    public val link: String? = null,
    /** What the link is called; the app has a word for it where nothing is said. */
    public val linkTitle: String? = null,
    public val required: Boolean = false,
    public val advanced: Boolean = false,
    public val value: JsonPrimitive? = null,
    public val error: String? = null,
    public val options: List<StreamingChoice> = emptyList(),
) {
    public val text: String? get() = value?.content
}

/** One step of connecting a service. */
@Serializable
public data class StreamingStep(
    public val id: String,
    public val service: String,
    /** `form`, `open`, `wait`, `done` or `failed`. */
    public val type: String,
    public val title: String? = null,
    public val text: String? = null,
    public val url: String? = null,
    public val code: String? = null,
    /** Apple Music only: with it an iPhone signs in by itself. */
    public val developerToken: String? = null,
    public val progress: String? = null,
    public val error: String? = null,
    public val fields: List<StreamingField> = emptyList(),
    public val shortUrl: String? = null,
    public val person: String? = null,
    public val personName: String? = null,
    public val homeOnly: Boolean = false,
) {
    /** Never writes out the token or the address of the page. */
    override fun toString(): String = "StreamingStep($service, $type)"
}

/** What was typed into a field. */
public class StreamingAnswer(public val key: String, public val value: String, public val isSwitch: Boolean = false)

/** How much somebody plays an artist outside this server. */
public class StreamingTaste(public val artist: String, public val weight: Double)

/** How much somebody plays a song outside this server. */
public class StreamingPlayed(public val artist: String, public val title: String, public val weight: Double)

/** What a station has, or with a service would have, beside the library's songs. [brings] is false for one that plays only those. */
@Serializable
public class StreamingFinds(public val brings: Boolean = false, public val song: List<StreamingFind> = emptyList())

/** A song to show. It can be played once its [id] is a service song's. */
@Serializable
public class StreamingFind(public val id: String, public val title: String, public val artist: String, public val coverArt: String? = null, public val playable: Boolean = false)

/** A song the library lacks, to be looked for at the person's services. [key] is the app's own, to know it again. */
public class StreamingWanted(
    public val key: String, public val artist: String, public val title: String, public val isrc: String? = null,
    public val disc: Int? = null, public val track: Int? = null, public val duration: Int? = null,
)

/** The album those songs are on: with it a service is asked for the album instead of for each song. */
public class StreamingWantedAlbum(public val title: String, public val artist: String, public val tracks: Int? = null)

/** What the services have of the songs asked for. [waiting] are still being looked for. */
internal class StreamingFound(val found: List<Pair<String, CacheTrackRecord>>, val waiting: List<String>, val missing: List<String>, val albumFound: Boolean?)

/** The person's streaming services, over the server's `dulcetStreaming`. */
internal class StreamingServicesSource(private val send: suspend (endpoint: String, parameters: List<Pair<String, String>>) -> LibraryEndpointResponse) {
    suspend fun page(): StreamingServicesPage = page("getDulcetStreaming")
    suspend fun order(ids: List<String>): StreamingServicesPage = page("orderDulcetStreaming", ids.map { "id" to it })
    suspend fun disconnect(id: String): StreamingServicesPage = page("disconnectDulcetStreaming", listOf("id" to id))
    suspend fun finds(station: String): StreamingFinds = read(StreamingFinds.serializer(), "getDulcetStreamingFinds", "dulcetStreamingFinds", listOf("station" to station))
    suspend fun connect(service: String, app: String = "dulcet"): StreamingStep =
        step("connectDulcetStreaming", listOf("service" to service, "app" to app))
    suspend fun step(id: String): StreamingStep = step("getDulcetStreamingStep", listOf("id" to id))
    suspend fun answer(id: String, answers: List<StreamingAnswer>): StreamingStep = step(
        "answerDulcetStreamingStep",
        listOf("id" to id, "values" to JsonObject(answers.associate { it.key to if (it.isSwitch) JsonPrimitive(it.value == "true") else JsonPrimitive(it.value) }).toString()),
    )

    suspend fun cancel(id: String) { payload(send("cancelDulcetStreamingStep", listOf("id" to id))) }

    suspend fun playedElsewhere(artists: List<StreamingTaste>, songs: List<StreamingPlayed>) {
        payload(send("setDulcetStreamingTaste", listOf(
            "artists" to JsonObject(artists.associate { it.artist to JsonPrimitive(it.weight) }).toString(),
            "songs" to JsonArray(songs.map { JsonObject(mapOf("artist" to JsonPrimitive(it.artist), "title" to JsonPrimitive(it.title), "weight" to JsonPrimitive(it.weight))) }).toString(),
        )))
    }

    /** At most [MOST] songs, in the order they would play. */
    suspend fun find(songs: List<StreamingWanted>, album: StreamingWantedAlbum?): StreamingFound {
        val asked = JsonArray(songs.take(MOST).map { song ->
            JsonObject(buildMap {
                put("key", JsonPrimitive(song.key))
                put("artist", JsonPrimitive(song.artist))
                put("title", JsonPrimitive(song.title))
                song.isrc?.let { put("isrc", JsonPrimitive(it)) }
                put("disc", JsonPrimitive(song.disc))
                put("track", JsonPrimitive(song.track))
                put("duration", JsonPrimitive(song.duration))
                song.duration?.let { put("seconds", JsonPrimitive(it)) }
            })
        })
        val on = album?.let {
            JsonObject(buildMap { put("title", JsonPrimitive(it.title)); put("artist", JsonPrimitive(it.artist)); it.tracks?.let { count -> put("tracks", JsonPrimitive(count)) } })
        }
        val answer = payload(send("findDulcetStreamingSongs", listOfNotNull("songs" to asked.toString(), on?.let { "album" to it.toString() })))["dulcetStreamingSongs"] as? JsonObject
            ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
        fun keys(name: String) = (answer[name] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        return StreamingFound(
            found = (answer["found"] as? JsonArray).orEmpty().mapNotNull { row ->
                val key = ((row as? JsonObject)?.get("key") as? JsonPrimitive)?.content ?: return@mapNotNull null
                val song = row["song"] as? JsonObject ?: return@mapNotNull null
                val id = (song["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val title = songs.firstOrNull { it.key == key }?.title ?: return@mapNotNull null
                // Only what a service plays belongs here; anything else would pass for the library's. Uploads carry
                // additions such as "(CC-BY)", so it goes by the name the page shows.
                song.lookupTrack(id).takeIf { it.service != null }?.let { key to if (title.isBlank()) it else it.copy(title = title) }
            },
            waiting = keys("waiting"), missing = keys("missing"),
            albumFound = (answer["albumFound"] as? JsonPrimitive)?.booleanOrNull,
        )
    }

    private suspend fun page(endpoint: String, parameters: List<Pair<String, String>> = emptyList()) = read(StreamingServicesPage.serializer(), endpoint, "dulcetStreaming", parameters)
    private suspend fun step(endpoint: String, parameters: List<Pair<String, String>>) = read(StreamingStep.serializer(), endpoint, "dulcetStreamingStep", parameters)

    private suspend fun <T> read(serializer: KSerializer<T>, endpoint: String, child: String, parameters: List<Pair<String, String>>): T {
        val value: JsonElement = payload(send(endpoint, parameters))[child] ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
        return try { WIRE.decodeFromJsonElement(serializer, value) } catch (_: IllegalArgumentException) { throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope) }
    }

    private fun payload(response: LibraryEndpointResponse): JsonObject =
        parseLibraryEnvelope(response.body)?.payload ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)

    companion object {
        const val EXTENSION = "dulcetStreaming"
        const val VERSION = 1
        const val MOST = 25
        val WIRE = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    }
}

/** [StreamingServicesSource] through an account's reader: its offline rule, request bound and identity apply. */
internal class StreamingServicesReader(private val reader: LibraryReader) {
    // What somebody types here is a password as often as not, so it goes in the body, never in an address.
    private val source = StreamingServicesSource { endpoint, parameters -> reader.sendRepeatedChecked(endpoint, parameters, formPost = true).response }

    suspend fun page(): StreamingServicesPage =
        if (StreamingServicesSource.VERSION in reader.readOpenSubsonicExtensions()[StreamingServicesSource.EXTENSION].orEmpty()) source.page() else StreamingServicesPage()

    suspend fun order(ids: List<String>) = source.order(ids)
    suspend fun disconnect(id: String) = source.disconnect(id)
    suspend fun finds(station: String) = source.finds(station)
    suspend fun connect(service: String, app: String) = source.connect(service, app)
    suspend fun step(id: String) = source.step(id)
    suspend fun answer(id: String, answers: List<StreamingAnswer>) = source.answer(id, answers)
    suspend fun cancel(id: String) = source.cancel(id)
    suspend fun find(songs: List<StreamingWanted>, album: StreamingWantedAlbum?) = source.find(songs, album)
    suspend fun playedElsewhere(artists: List<StreamingTaste>, songs: List<StreamingPlayed>) = source.playedElsewhere(artists, songs)
}
