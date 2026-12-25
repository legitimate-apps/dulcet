@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.legitimateapps.dulcet.core

import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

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
    /** What to picture it with, for `getCoverArt`: its playlist, the songs looked at last while that is being made, or what it starts from. */
    public val covers: List<String> = emptyList(),
    /** The chosen one of [PlaylistMakerPage.makers]; null leaves it to whoever is there. */
    public val maker: String? = null,
    /** `open`, `waiting`, `working`, `failed` or `made`. */
    public val state: String = "open",
    public val progress: Progress? = null,
    /** Why the last attempt came to nothing: `maker-full` when the maker's plan has no room for now. */
    public val problem: String? = null,
    public val playlistId: String? = null,
    public val madeAt: String? = null,
    /** Songs that came to the server since, by the artists on the playlist. */
    public val newSongs: Int = 0,
    public val canUndo: Boolean = false,
    public val notes: List<Note> = emptyList(),
    /** Songs the maker would have taken and the server doesn't have. */
    public val missing: List<Missing> = emptyList(),
) {
    public val active: Boolean get() = state == "waiting" || state == "working"

    /** [considered] is how many songs were looked at. */
    @Serializable
    public data class Progress(public val considered: Int = 0)

    /** Why a song is there. */
    @Serializable
    public data class Note(public val trackId: String, public val note: String)

    @Serializable
    public data class Missing(public val artist: String = "", public val title: String = "")
}

/** Who makes playlists here, and the listener's requests, outlines among them. */
@Serializable
public data class PlaylistMakerPage(
    /** Empty where the server has no maker: nothing about made playlists is shown then. */
    public val makers: List<Maker> = emptyList(),
    public val recipes: List<PlaylistRecipe> = emptyList(),
    /** Where the server takes the listener to be, for a request that says "tonight". */
    public val timeZone: String? = null,
) {
    /** [here] is false while the maker is away: what is asked for then waits. */
    @Serializable
    public data class Maker(public val id: String, public val name: String, public val here: Boolean = true)
}

/** Something that goes to the model with a request, in the words it gets it in. */
@Serializable
public data class PlaylistIngredient(public val kind: String, public val name: String? = null, public val count: Int? = null, public val text: String = "")

/** What a listener changes about a request; null leaves it as it is. */
public data class PlaylistRequest(public val request: String? = null, public val maker: String? = null)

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

    suspend fun tellTimeZone(name: String) {
        send("setDulcetPlaylistMaker", listOf("timeZone" to name))
    }

    /** The request under this id; null when the server has none. */
    suspend fun recipe(id: String): PlaylistRecipe? = try {
        recipe("getDulcetPlaylistRecipe", id)
    } catch (failure: LibraryRequestFailure) {
        if ((failure.error as? DomainError.Server.Known)?.code == NOT_FOUND) null else throw failure
    }

    /** Has the request made, or its playlist updated when it asks for the same as before. One the server doesn't know yet is a new one, under this [id]. */
    suspend fun make(id: String, asked: PlaylistRequest): PlaylistRecipe = recipe("makeDulcetPlaylist", id, asked)

    suspend fun cancel(id: String): PlaylistRecipe = recipe("cancelDulcetPlaylist", id)

    suspend fun undo(id: String): PlaylistRecipe = recipe("undoDulcetPlaylist", id)

    suspend fun remove(id: String) {
        checked(send("removeDulcetPlaylistRecipe", listOf("id" to id)))
    }

    /** What would go to the model with the request once it is changed as [asked]. */
    suspend fun ingredients(id: String, asked: PlaylistRequest): List<PlaylistIngredient> =
        (read("getDulcetPlaylistIngredients", "dulcetPlaylistIngredients", parameters(id, asked))["item"] as? JsonArray).orEmpty()
            .map { decode(PlaylistIngredient.serializer(), it) }

    private suspend fun recipe(endpoint: String, id: String, asked: PlaylistRequest = PlaylistRequest()): PlaylistRecipe =
        decode(PlaylistRecipe.serializer(), read(endpoint, "dulcetPlaylistRecipe", parameters(id, asked)))

    private fun parameters(id: String, asked: PlaylistRequest): List<Pair<String, String>> =
        listOfNotNull("id" to id, asked.request?.let { "request" to it }, asked.maker?.let { "maker" to it })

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
        const val NOT_FOUND = 70
        val WIRE = Json { ignoreUnknownKeys = true; coerceInputValues = true }
    }
}

/** [PlaylistMakerSource] through an account's reader: its offline rule, request bound and identity apply. */
internal class PlaylistMakerReader(private val reader: LibraryReader, private val store: DiscoverStore, private val formPost: () -> Boolean) {
    private val source = PlaylistMakerSource { endpoint, parameters ->
        try {
            reader.sendRepeatedChecked(endpoint, parameters, formPost()).response
        } catch (failure: LibraryRequestFailure) {
            // The limit is on playlists made, so only this one request is told of a busy server: the reader goes on reading.
            throw if (failure.reason == "rate-limited") LibraryRequestFailure(DomainError.Server.Busy(null)) else failure
        }
    }

    /** What this device last read: the outlines are there before any request, and offline. */
    fun cachedPage(): PlaylistMakerPage? = try {
        store.read(CACHE_KEY)?.let { PlaylistMakerSource.WIRE.decodeFromString(PlaylistMakerPage.serializer(), it.decodeToString()) }
    } catch (_: IllegalArgumentException) {
        null
    }

    /** [timeZone] is this device's. The server is told when it has another. */
    suspend fun page(timeZone: String? = null): PlaylistMakerPage {
        val issue = store.nextIssue()
        val page = if (offered()) source.page() else PlaylistMakerPage()
        if (timeZone != null && timeZone != page.timeZone && page.makers.isNotEmpty()) try { source.tellTimeZone(timeZone) } catch (_: LibraryRequestFailure) {}
        store.putRead(CACHE_KEY, PlaylistMakerSource.WIRE.encodeToString(PlaylistMakerPage.serializer(), page).encodeToByteArray(), artwork = false, issue = issue)
        return page
    }

    /** The outline on an artist's page, or the request behind the playlist made of it; null without a maker, or with too few songs. */
    suspend fun artist(rawId: String): PlaylistRecipe? {
        val known = cachedPage() ?: page()
        return if (known.makers.isEmpty() || !offered()) null else source.recipe("artist:$rawId")
    }

    suspend fun recipe(id: String): PlaylistRecipe? = source.recipe(id)?.let { shown(it) }

    /** Something asked for whose answer never came. [id] is the request's own, also where it was asked for without one, and [madeAt] when its playlist was made before. */
    private class Unanswered(val given: String?, val asked: PlaylistRequest, val id: String, val madeAt: String?)
    private var unanswered: Unanswered? = null

    /**
     * Has a request made, a new one without an [id], or its playlist updated when it asks for the same as before. The answer can be lost on the
     * way while the server has the request. So a new one goes under an id made here, and one asked for again is looked for first: it is still one
     * playlist, and one of the day's.
     */
    suspend fun make(id: String?, asked: PlaylistRequest): PlaylistRecipe {
        val lost = unanswered?.takeIf { it.given == id && it.asked == asked }
        val there = lost?.let { source.recipe(it.id) }
        if (there != null && (there.active || there.madeAt != lost?.madeAt)) {
            unanswered = null
            return shown(there)
        }
        val going = lost ?: Unanswered(id, asked, id ?: Uuid.random().toString(), id?.let(::madeAt))
        unanswered = going
        return source.make(going.id, asked).also { unanswered = null }
    }

    suspend fun cancel(id: String) = source.cancel(id)
    suspend fun undo(id: String) = shown(source.undo(id), changed = true)
    suspend fun remove(id: String) = source.remove(id)
    suspend fun ingredients(id: String, asked: PlaylistRequest) = source.ingredients(id, asked)

    private suspend fun offered(): Boolean =
        PlaylistMakerSource.VERSION in reader.readOpenSubsonicExtensions()[PlaylistMakerSource.EXTENSION].orEmpty()

    /** When each playlist was made, as last heard here. */
    private val heard = mutableMapOf<String, String?>()

    private fun madeAt(id: String): String? = heard[id] ?: cachedPage()?.recipes?.firstOrNull { it.id == id }?.madeAt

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
    }
}
