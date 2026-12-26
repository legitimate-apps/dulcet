package com.legitimateapps.dulcet.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/** Who put a song into a playlist that several people share (spec §29.9). */
internal data class PlaylistAdder(val id: String, val name: String, val me: Boolean) {
    companion object {
        /** The person at this device, for a song added here that the server has not answered for yet. */
        val Me = PlaylistAdder(id = "", name = "", me = true)
    }
}

/** An entry of `getPlaylist`: who put it in, or null where the server does not know. */
internal fun JsonObject.playlistAdder(): PlaylistAdder? {
    fun text(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()
    val me = (get("dulcetAddedByMe") as? JsonPrimitive)?.booleanOrNull == true
    val name = text("dulcetAddedBy")
    return if (name.isBlank() && !me) null else PlaylistAdder(text("dulcetAddedById"), name, me)
}

/** The old cache grouped songs by contributor. New lists group positions instead. */
internal data class PlaylistPlaces(
    val ids: List<String>?,
    val adders: Map<String, PlaylistAdder>,
    val bySong: Boolean = false,
) {
    fun toCacheText(): String = if (bySong) adders.grouped().toString() else JsonObject(buildMap {
        ids?.let { put("ids", JsonArray(it.map(::JsonPrimitive))) }
        put("adders", adders.grouped())
    }).toString()
}

private fun Map<String, PlaylistAdder>.grouped() = JsonArray(
    entries.groupBy({ it.value }, { it.key }).map { (who, songs) ->
        JsonArray(listOf(JsonPrimitive(who.id), JsonPrimitive(who.name), JsonPrimitive(who.me), JsonArray(songs.map(::JsonPrimitive))))
    },
)

internal fun playlistPlaces(cacheText: String): PlaylistPlaces {
    val value = Json.parseToJsonElement(cacheText)
    val fields = value as? JsonObject
    val ids = fields?.get("ids")?.jsonArray?.map { it.jsonPrimitive.content }
    val adders = mutableMapOf<String, PlaylistAdder>()
    (fields?.get("adders") ?: value).jsonArray.forEach { row ->
        val (id, name, me, songs) = row.jsonArray
        val who = PlaylistAdder(id.jsonPrimitive.content, name.jsonPrimitive.content, me.jsonPrimitive.boolean)
        songs.jsonArray.forEach { adders[it.jsonPrimitive.content] = who }
    }
    return PlaylistPlaces(ids, adders, bySong = fields == null)
}
