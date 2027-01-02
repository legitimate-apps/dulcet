package com.legitimateapps.dulcet.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** What rules choose now: how many songs, how long they play in seconds, and the covers a playlist of them is pictured with. */
@Serializable
public data class SmartPlaylistPreview(public val songCount: Int = 0, public val duration: Long = 0, public val covers: List<String> = emptyList())

/** Of the `playlists` in an answer: those with rules, by id, and whether the person asking may change these. */
internal fun JsonObject.readerSmartPlaylists(): Map<String, Boolean> = (get("playlist") as? JsonArray).orEmpty().mapNotNull { entry ->
    val playlist = entry as? JsonObject ?: return@mapNotNull null
    fun says(name: String) = (playlist[name] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull == true
    if (!says("dulcetSmart")) return@mapNotNull null
    ((playlist["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null) to says("dulcetMayEditRules")
}.toMap()

private val SMART = MapSerializer(String.serializer(), Boolean.serializer())
internal fun Map<String, Boolean>.toSmartCacheText(): String = Json.encodeToString(SMART, this)
internal fun smartPlaylists(cacheText: String?): Map<String, Boolean> =
    try { cacheText?.let { Json.decodeFromString(SMART, it) }.orEmpty() } catch (_: IllegalArgumentException) { emptyMap() }

/**
 * Playlists with rules (`dulcetSmartPlaylists`, spec §29.9). The server keeps their songs to the rules, so making one and
 * changing it takes a connection. Everything else about one is as with any playlist. The rules pass through here as the
 * text they are: the server works them out, and the sheet that changes them reads them.
 */
internal class SmartPlaylists(private val reader: LibraryReader, private val store: DiscoverStore, private val formPost: () -> Boolean) {
    /** Whether this server keeps playlists to rules. While it can't be asked, what it said last. */
    suspend fun isOffered(): Boolean = try {
        val offered = 1 in reader.readOpenSubsonicExtensions()[EXTENSION].orEmpty()
        store.putRead(CACHE_KEY, offered.toString().encodeToByteArray(), artwork = false, issue = store.nextIssue())
        offered
    } catch (_: LibraryRequestFailure) {
        store.read(CACHE_KEY)?.decodeToString() == true.toString()
    }

    suspend fun rules(id: String): String =
        (smart("getDulcetSmartPlaylist", "playlistId" to id)["rules"] as? JsonPrimitive)?.contentOrNull ?: malformed()

    /** In place of the songs [id] holds, when it is given. */
    suspend fun preview(rules: String, id: String?): SmartPlaylistPreview =
        decode { PlaylistMakerSource.WIRE.decodeFromJsonElement(SmartPlaylistPreview.serializer(), smart("previewDulcetSmartPlaylist", "rules" to rules, "playlistId" to id)) }

    /** The id the server gave it. Whoever asks again, because no answer came, does so with the same [key] and gets the same playlist. */
    suspend fun create(key: String, name: String, rules: String): String {
        val made = ask("createDulcetSmartPlaylist", "playlist", "key" to key, "name" to name, "rules" to rules)
        reader.rereadList(LibraryQuery.Playlists)
        return (made["id"] as? JsonPrimitive)?.contentOrNull ?: malformed()
    }

    suspend fun change(id: String, rules: String) {
        ask("updateDulcetSmartPlaylist", "playlist", "playlistId" to id, "rules" to rules)
        reader.rereadList(LibraryQuery.Playlists)
        reader.rereadOpen(LibraryQuery.Playlist(id))
    }

    private suspend fun smart(method: String, vararg parameters: Pair<String, String?>) = ask(method, "dulcetSmartPlaylist", *parameters)

    private suspend fun ask(method: String, child: String, vararg parameters: Pair<String, String?>): JsonObject {
        val sent = reader.sendRepeatedChecked(method, parameters.mapNotNull { (name, value) -> value?.let { name to it } }, formPost())
        return decode { parseLibraryEnvelope(sent.response.body)?.payload?.get(child) as? JsonObject } ?: malformed()
    }

    private inline fun <T> decode(read: () -> T): T = try { read() } catch (_: IllegalArgumentException) { malformed() }
    private fun malformed(): Nothing = throw LibraryRequestFailure(DomainError.Protocol.MalformedEnvelope)

    private companion object {
        const val EXTENSION = "dulcetSmartPlaylists"
        const val CACHE_KEY = "smartPlaylists:v1"
    }
}
