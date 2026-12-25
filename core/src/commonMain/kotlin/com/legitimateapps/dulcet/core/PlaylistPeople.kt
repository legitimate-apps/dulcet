package com.legitimateapps.dulcet.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Someone in a playlist, or who could be. [id] tells people apart: two may have one name, which some answers then add the account to. */
@Serializable
public data class PlaylistPerson(
    public val id: String,
    public val name: String,
    /** The person asking. */
    public val me: Boolean = false,
    public val maker: Boolean = false,
    /** How many songs in it they put there. */
    public val songs: Int = 0,
)

/** Who is in a playlist, its maker first; nobody after leaving it. [others] can be added, and is null for everyone who may not add. */
@Serializable
public data class PlaylistPeoplePage(public val people: List<PlaylistPerson> = emptyList(), public val others: List<PlaylistPerson>? = null)

/** How many people the server names on a playlist itself. */
internal const val PLAYLIST_PEOPLE_NAMED = 5

/** `dulcetPeopleNames` of a playlist; an entry without a name is left out. */
internal fun JsonObject.playlistPeopleNames(): List<PlaylistPerson> = (get("dulcetPeopleNames") as? JsonArray).orEmpty().mapNotNull { entry ->
    val person = entry as? JsonObject ?: return@mapNotNull null
    fun text(name: String) = (person[name] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    PlaylistPerson(text("id") ?: return@mapNotNull null, text("name") ?: return@mapNotNull null,
        me = (person["me"] as? JsonPrimitive)?.booleanOrNull == true)
}

internal fun List<PlaylistPerson>.toCacheText(): String? =
    if (isEmpty()) null else PlaylistMakerSource.WIRE.encodeToString(ListSerializer(PlaylistPerson.serializer()), this)

internal fun playlistPeople(cacheText: String?): List<PlaylistPerson> =
    cacheText?.let { PlaylistMakerSource.WIRE.decodeFromString(ListSerializer(PlaylistPerson.serializer()), it) }.orEmpty()

/**
 * The people of playlists on a server with two libraries of them (`dulcetLibrary` version 4, spec §29.9). A change
 * shows at once, on the page and on every list that names them, and is taken back when the server refuses it.
 * Nothing waits for a connection but the word that a playlist was opened.
 */
internal class PlaylistPeople(private val reader: LibraryReader, private val store: DiscoverStore, private val formPost: () -> Boolean) {
    private class Change(val add: Set<String>, val remove: Set<String>)

    /** Shown and not answered yet, by playlist. */
    private val waiting = mutableMapOf<String, List<Change>>()
    private val sending = Mutex()

    /** What this device last read, with the changes on their way. */
    fun cached(id: String): PlaylistPeoplePage? = stored(id)?.let { waiting[id].orEmpty().fold(it, ::after) }

    /** Null where the server keeps one list of playlists: it is asked nothing. */
    suspend fun read(id: String): PlaylistPeoplePage? {
        if (reader.playlistLibraries() == null) return null
        val issue = store.nextIssue()
        keep(id, pageOf(reader.sendRepeatedChecked("getDulcetPlaylistPeople", listOf("id" to id), formPost())), issue)
        return cached(id)
    }

    /** [shown] gets the page as it will be, before anything is sent. A refusal is thrown once the change is taken back. */
    suspend fun change(id: String, add: List<String>, remove: List<String>, shown: (PlaylistPeoplePage) -> Unit): PlaylistPeoplePage? {
        val change = Change(add.toSet(), remove.toSet())
        waiting[id] = waiting[id].orEmpty() + change
        cached(id)?.let(shown)
        reader.republishPlaylists(setOf(id))
        var left = false
        try {
            sending.withLock {
                val issue = store.nextIssue()
                val sent = reader.sendRepeatedChecked(
                    "updateDulcetPlaylistPeople", listOf("id" to id) + add.map { "add" to it } + remove.map { "remove" to it }, formPost(),
                )
                val page = pageOf(sent)
                keep(id, page, issue)
                left = page.people.isEmpty()
                if (left) reader.cache.adoptPlaylistLeft(id, sent.issueSeq)
                else reader.cache.adoptPlaylistPeople(id, named(id, page.people), sent.issueSeq)
            }
        } finally {
            val rest = waiting[id].orEmpty() - change
            if (rest.isEmpty()) waiting -= id else waiting[id] = rest
            reader.republishPlaylists(setOf(id))
        }
        if (left) {
            reader.rereadList(LibraryQuery.Playlists)
            reader.rereadOpen(LibraryQuery.Playlist(id))
        }
        return cached(id)
    }

    /** The person opened the playlist: it is new no longer, here at once and on their other devices once the server hears it. */
    suspend fun opened(id: String) {
        reader.cache.markPlaylistOpened(id)
        reader.republishPlaylists(setOf(id))
        sendOpened()
    }

    /** Goes out in a reconnect too, whose requests a reader that is still offline sends only for an outbox. */
    suspend fun sendOpened() = withContext(OutboxRequests) {
        for (id in reader.cache.playlistsOpened()) {
            val issue = try {
                reader.sendRepeatedChecked("seenDulcetPlaylist", listOf("id" to id), formPost()).issueSeq
            } catch (failure: LibraryRequestFailure) {
                // One that can't be read any more has nothing left to say. Anything else is sent at the next connection.
                if ((failure.error as? DomainError.Server.Known)?.code != NOT_FOUND) return@withContext
                0L
            }
            reader.cache.adoptPlaylistSeen(id, issue)
        }
    }

    /** [item] with the changes on their way. */
    fun shown(item: LibraryItem.Playlist): LibraryItem.Playlist {
        if (item.rawId !in waiting) return item
        val people = (cached(item.rawId) ?: return item).people.takeIf { it.size > 1 }.orEmpty()
        return item.copy(people = people.size.takeIf { it > 0 }, peopleNames = named(item.rawId, people).take(PLAYLIST_PEOPLE_NAMED))
    }

    /** Named as the playlist names them where it does: the page adds the account to a name that others who could be added share. */
    private fun named(id: String, people: List<PlaylistPerson>): List<PlaylistPerson> {
        val known = reader.cache.playlist(id)?.record?.peopleNames.orEmpty().associate { it.id to it.name }
        return people.map { PlaylistPerson(it.id, known[it.id] ?: it.name, it.me) }
    }

    private fun after(page: PlaylistPeoplePage, change: Change): PlaylistPeoplePage {
        val gone = page.people.filter { it.id in change.remove && !it.maker }
        if (gone.any { it.me }) return PlaylistPeoplePage()
        val come = page.others.orEmpty().filter { it.id in change.add }
        return PlaylistPeoplePage(
            people = page.people - gone.toSet() + come,
            others = page.others?.let { others -> (others - come.toSet() + gone.map { PlaylistPerson(it.id, it.name) }).sortedBy { it.name.lowercase() } },
        )
    }

    private fun pageOf(sent: SentResponse): PlaylistPeoplePage = try {
        val answer = parseLibraryEnvelope(sent.response.body)?.payload?.get("dulcetPlaylistPeople") as? JsonObject
        PlaylistMakerSource.WIRE.decodeFromJsonElement(PlaylistPeoplePage.serializer(), answer ?: throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope))
    } catch (_: IllegalArgumentException) {
        throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)
    }

    private fun keep(id: String, page: PlaylistPeoplePage, issue: Long) = store.putRead(
        CACHE_KEY + id, PlaylistMakerSource.WIRE.encodeToString(PlaylistPeoplePage.serializer(), page).encodeToByteArray(), artwork = false, issue = issue,
    )

    private fun stored(id: String): PlaylistPeoplePage? = try {
        store.read(CACHE_KEY + id)?.let { PlaylistMakerSource.WIRE.decodeFromString(PlaylistPeoplePage.serializer(), it.decodeToString()) }
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        const val CACHE_KEY = "playlistPeople:v1:"
        const val NOT_FOUND = 70
    }
}
