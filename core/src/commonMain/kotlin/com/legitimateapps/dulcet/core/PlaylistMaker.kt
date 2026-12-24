package com.legitimateapps.dulcet.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** What a request starts from: [type] is `artist`, `album`, `track` or `playlist`. */
@Serializable
public data class PlaylistSeed(public val type: String, public val id: String)

/**
 * A request for a playlist, as the server keeps it (§30.6): an outline until somebody has it made,
 * and from then on what its playlist was made from.
 */
@Serializable
public data class PlaylistRecipe(
    public val id: String,
    /** `asked`, `suggested`, `artist`, or one a later server adds. */
    public val origin: String = "asked",
    public val title: String? = null,
    public val request: String = "",
    /** What it starts from; of a suggestion, songs that show where it goes. */
    public val seeds: List<PlaylistSeed> = emptyList(),
    /** What to picture it with, for `getCoverArt`: its playlist, the songs looked at last while that is being made, or what it starts from. */
    public val covers: List<String> = emptyList(),
    /** Why it was suggested. */
    public val because: String? = null,
    /** The chosen one of [PlaylistMakerPage.makers]; null leaves it to whoever is there. */
    public val maker: String? = null,
    /** `open`, `waiting`, `working`, `failed` or `made`. */
    public val state: String = "open",
    /** What it waits for or what is being done: `make`, `update` or `questions`. */
    @SerialName("kind") public val doing: String? = null,
    public val progress: Progress? = null,
    /** Why the last attempt came to nothing. */
    public val problem: String? = null,
    public val questions: Questions? = null,
    public val playlistId: String? = null,
    public val madeAt: String? = null,
    /** Songs that came to the server since, by the artists on the playlist. */
    public val newSongs: Int = 0,
    public val canUndo: Boolean = false,
    public val createdAt: String? = null,
    public val notes: List<Note> = emptyList(),
    /** Songs the maker would have taken and the server doesn't have. */
    public val missing: List<Missing> = emptyList(),
) {
    public val active: Boolean get() = state == "waiting" || state == "working"
    public val madeAtMilliseconds: Long? get() = madeAt?.let(::parseIsoInstantMillis)

    /** [trackIds] are the songs looked at last, [considered] how many there were. */
    @Serializable
    public data class Progress(public val startedAt: String? = null, public val step: Step = Step(), public val considered: Int = 0, public val trackIds: List<String> = emptyList())

    /** [kind] is `thinking`, `listening`, `lookup`, `artists`, `library`, `similar`, `lyrics`, `order`, `saving`, or one a later server adds. */
    @Serializable
    public data class Step(public val kind: String = "thinking", public val names: List<String> = emptyList(), public val count: Int? = null)

    /** What a maker asked back about a few typed words, and the [request] it would make of them. */
    @Serializable
    public data class Questions(public val questions: List<Question> = emptyList(), public val request: String? = null)

    @Serializable
    public data class Question(public val question: String, public val answers: List<String> = emptyList())

    /** Why a song is there. */
    @Serializable
    public data class Note(public val trackId: String, public val note: String, public val entryId: String? = null)

    @Serializable
    public data class Missing(public val artist: String = "", public val title: String = "")
}

/** Who makes playlists here, what the listener said of themselves, and their requests, outlines among them. */
@Serializable
public data class PlaylistMakerPage(
    /** Empty where the server has no maker: nothing about made playlists is shown then. */
    public val makers: List<Maker> = emptyList(),
    public val about: String = "",
    /** Artists that never go in. */
    public val never: List<String> = emptyList(),
    public val recipes: List<PlaylistRecipe> = emptyList(),
) {
    /** [here] is false while the maker is away: what is asked for then waits. */
    @Serializable
    public data class Maker(public val id: String, public val name: String, public val here: Boolean = true)
}

/** Something that goes to the model with a request, in the words it gets it in. */
@Serializable
public data class PlaylistIngredient(public val kind: String, public val name: String? = null, public val count: Int? = null, public val text: String = "")

/** What a listener changes about a request; null leaves it as it is. */
public data class PlaylistRequest(
    public val title: String? = null,
    public val request: String? = null,
    public val seeds: List<PlaylistSeed>? = null,
    public val maker: String? = null,
)

/**
 * The listener's side of playlists made on request, over the server's `dulcetPlaylistMaker`. Each
 * answer is read leniently: a field this version doesn't know is left out, and so is a request it
 * cannot read.
 */
internal class PlaylistMakerSource(private val send: suspend (endpoint: String, parameters: List<Pair<String, String>>) -> LibraryEndpointResponse) {
    suspend fun page(): PlaylistMakerPage {
        val page = decode(PlaylistMakerPage.serializer(), read("getDulcetPlaylistMaker", "dulcetPlaylistMaker"))
        val recipes = read("getDulcetPlaylistRecipes", "dulcetPlaylistRecipes")["recipe"] as? JsonArray
        return page.copy(recipes = recipes.orEmpty().mapNotNull { runCatching { WIRE.decodeFromJsonElement(PlaylistRecipe.serializer(), it) }.getOrNull() })
    }

    suspend fun recipe(id: String): PlaylistRecipe = recipe("getDulcetPlaylistRecipe", id)

    /** Keeps [asked] without having it made. */
    suspend fun save(id: String?, asked: PlaylistRequest): PlaylistRecipe = recipe("saveDulcetPlaylistRecipe", id, asked)

    /**
     * Has the request made, or its playlist updated when it asks for the same as before. A new one
     * is kept first: asked for twice, because an answer was lost on the way, it is still one playlist.
     */
    suspend fun make(id: String?, asked: PlaylistRequest): PlaylistRecipe =
        if (id == null) recipe("makeDulcetPlaylist", save(null, asked).id) else recipe("makeDulcetPlaylist", id, asked)

    /** Has a maker ask back about what was typed, before anything is made. */
    suspend fun ask(id: String?, asked: PlaylistRequest): PlaylistRecipe = recipe("askDulcetPlaylistQuestions", save(id, asked).id)

    suspend fun cancel(id: String): PlaylistRecipe = recipe("cancelDulcetPlaylist", id)

    suspend fun undo(id: String): PlaylistRecipe = recipe("undoDulcetPlaylist", id)

    suspend fun remove(id: String) {
        checked(send("removeDulcetPlaylistRecipe", listOf("id" to id)))
    }

    /** What would go to the model with [asked], stored or only typed so far. */
    suspend fun ingredients(id: String?, asked: PlaylistRequest): List<PlaylistIngredient> =
        (read("getDulcetPlaylistIngredients", "dulcetPlaylistIngredients", parameters(id, asked))["item"] as? JsonArray).orEmpty()
            .map { decode(PlaylistIngredient.serializer(), it) }

    suspend fun describe(about: String?, never: List<String>?): PlaylistMakerPage = decode(
        PlaylistMakerPage.serializer(),
        read("setDulcetPlaylistMaker", "dulcetPlaylistMaker", listOfNotNull(about?.let { "about" to it }) + repeated("never", never)),
    )

    private suspend fun recipe(endpoint: String, id: String?, asked: PlaylistRequest = PlaylistRequest()): PlaylistRecipe =
        decode(PlaylistRecipe.serializer(), read(endpoint, "dulcetPlaylistRecipe", parameters(id, asked)))

    private fun parameters(id: String?, asked: PlaylistRequest): List<Pair<String, String>> =
        listOfNotNull(id?.let { "id" to it }, asked.title?.let { "title" to it }, asked.request?.let { "request" to it }, asked.maker?.let { "maker" to it }) +
            repeated("seed", asked.seeds?.map { "${it.type}:${it.id}" })

    /** An empty list is said as one empty value; one left out changes nothing. */
    private fun repeated(name: String, values: List<String>?): List<Pair<String, String>> =
        values?.ifEmpty { listOf("") }.orEmpty().map { name to it }

    private suspend fun read(endpoint: String, child: String, parameters: List<Pair<String, String>> = emptyList()): JsonObject =
        checked(send(endpoint, parameters))[child] as? JsonObject ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)

    private fun checked(response: LibraryEndpointResponse): JsonObject =
        parseLibraryEnvelope(response.body)?.payload ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)

    private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, value: JsonElement): T = try {
        WIRE.decodeFromJsonElement(serializer, value)
    } catch (_: IllegalArgumentException) {
        throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
    }

    companion object {
        const val EXTENSION = "dulcetPlaylistMaker"
        const val VERSION = 1
        val WIRE = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    }
}

/** [PlaylistMakerSource] through an account's reader: its offline rule, request bound and identity apply. */
internal class PlaylistMakerReader(private val reader: LibraryReader, private val store: DiscoverStore, formPost: Boolean) {
    private val source = PlaylistMakerSource { endpoint, parameters -> reader.sendRepeatedChecked(endpoint, parameters, formPost).response }

    /** What this device last read: the outlines are there before any request, and offline. */
    fun cachedPage(): PlaylistMakerPage? = try {
        store.read(CACHE_KEY)?.let { PlaylistMakerSource.WIRE.decodeFromString(PlaylistMakerPage.serializer(), it.decodeToString()) }
    } catch (_: IllegalArgumentException) {
        null
    }

    suspend fun page(): PlaylistMakerPage {
        val issue = store.nextIssue()
        val page = if (offered()) source.page() else PlaylistMakerPage()
        store.putRead(CACHE_KEY, PlaylistMakerSource.WIRE.encodeToString(PlaylistMakerPage.serializer(), page).encodeToByteArray(), artwork = false, issue = issue)
        return page
    }

    /** The outline on an artist's page, or the request behind the playlist made of it; null without a maker, or with too few songs. */
    suspend fun artist(rawId: String): PlaylistRecipe? {
        val known = cachedPage() ?: page()
        if (known.makers.isEmpty() || !offered()) return null
        return try {
            source.recipe("artist:$rawId")
        } catch (failure: LibraryRequestFailure) {
            if ((failure.error as? DomainError.Server.Known)?.code == NOT_FOUND) null else throw failure
        }
    }

    suspend fun recipe(id: String) = shown(source.recipe(id))
    suspend fun save(id: String?, asked: PlaylistRequest) = source.save(id, asked)
    suspend fun make(id: String?, asked: PlaylistRequest) = source.make(id, asked)
    suspend fun ask(id: String?, asked: PlaylistRequest) = source.ask(id, asked)
    suspend fun cancel(id: String) = source.cancel(id)
    suspend fun undo(id: String) = shown(source.undo(id), changed = true)
    suspend fun remove(id: String) = source.remove(id)
    suspend fun ingredients(id: String?, asked: PlaylistRequest) = source.ingredients(id, asked)
    suspend fun describe(about: String?, never: List<String>?) = source.describe(about, never)

    private suspend fun offered(): Boolean =
        PlaylistMakerSource.VERSION in reader.readOpenSubsonicExtensions()[PlaylistMakerSource.EXTENSION].orEmpty()

    /** When each playlist was made, as last heard here. */
    private val heard = mutableMapOf<String, String?>()

    /** A list the maker put in place is news to this device, which nothing else tells it: its playlists are read again. */
    private suspend fun shown(recipe: PlaylistRecipe, changed: Boolean = false): PlaylistRecipe {
        val playlist = recipe.playlistId ?: return recipe.also { heard[it.id] = null }
        val news = changed || (recipe.id in heard && heard[recipe.id] != recipe.madeAt) || reader.cache.playlist(playlist) == null
        heard[recipe.id] = recipe.madeAt
        if (news) {
            reader.rereadList(LibraryQuery.Playlists)
            reader.rereadOpen(LibraryQuery.Playlist(playlist))
        }
        return recipe
    }

    private companion object {
        const val CACHE_KEY = "playlistMaker:v1"
        const val NOT_FOUND = 70
    }
}
