package com.legitimateapps.dulcet.server.auth

import com.legitimateapps.dulcet.server.db.Db
import kotlinx.serialization.json.*

/** Live account policy for both HTTP protocols. A protocol's scopes never widen this policy. */
class AccountAccess(private val db: Db) {
    fun sourceIds(userId: String): List<String> = db.read {
        val configured = string("SELECT source_ids FROM api_user_access WHERE user_id=?", userId)
        if (configured == null) query("SELECT CAST(id AS TEXT) AS id FROM music_folder ORDER BY id") { it.string("id") }
        else Json.parseToJsonElement(configured).jsonArray.map { it.jsonPrimitive.content }
    }

    fun permissions(userId: String): JsonObject = db.read {
        val configured = string("SELECT permissions FROM api_user_access WHERE user_id=?", userId)
            ?.let { Json.parseToJsonElement(it).jsonObject } ?: JsonObject(emptyMap())
        JsonObject(mapOf("download" to JsonPrimitive(true), "share" to JsonPrimitive(true)) + configured)
    }
    fun download(userId: String): Boolean = permissions(userId)["download"]!!.jsonPrimitive.boolean
    fun share(userId: String): Boolean = permissions(userId)["share"]!!.jsonPrimitive.boolean
    fun canReadSource(userId: String, sourceId: String): Boolean = sourceId in sourceIds(userId)

    fun isUnrestricted(userId: String): Boolean = db.read {
        if (string("SELECT source_ids FROM api_user_access WHERE user_id=?", userId) != null) return@read false
        val ids = query("SELECT id FROM music_folder ORDER BY id") { it.long("id") }
        if (ids.isEmpty()) return@read false
        if (long("SELECT EXISTS(SELECT 1 FROM track WHERE folder_id < ? OR folder_id > ?)", ids.first(), ids.last()) != 0L) {
            return@read false
        }
        for (i in 0 until ids.lastIndex) {
            if (ids[i] + 1 < ids[i + 1] &&
                long("SELECT EXISTS(SELECT 1 FROM track WHERE folder_id > ? AND folder_id < ?)", ids[i], ids[i + 1]) != 0L
            ) {
                return@read false
            }
        }
        true
    }

    /** SQL for filtering before pagination. Aliases and types come only from server code. */
    fun catalogPredicate(userId: String, type: String, alias: String): String {
        val ids = sourceIds(userId)
        val unrestricted = isUnrestricted(userId)
        if (unrestricted && ids.isNotEmpty()) {
            return when (type) {
                "song", "track", "album", "artist", "source" -> "1=1"
                "genre" -> "EXISTS(SELECT 1 FROM track_genre visible_genre WHERE visible_genre.genre=$alias.key)"
                else -> "0"
            }
        }
        val numeric = ids.isNotEmpty() && ids.all { it.toLongOrNull() != null }
        val sources = if (numeric) ids.joinToString(",") { it.toLong().toString() }
        else ids.joinToString(",") { "'${it.replace("'", "''")}'" }.ifEmpty { "NULL" }
        fun folderCheck(col: String) = if (numeric) "$col IN ($sources)" else "CAST($col AS TEXT) IN ($sources)"
        return when (type) {
            "song", "track" -> folderCheck("$alias.folder_id")
            "album" -> "EXISTS(SELECT 1 FROM track visible_track WHERE visible_track.album_id=$alias.id AND ${folderCheck("visible_track.folder_id")})"
            "artist" -> "(EXISTS(SELECT 1 FROM track_artist visible_ta JOIN track visible_track ON visible_track.id=visible_ta.track_id WHERE visible_ta.artist_id=$alias.id AND ${folderCheck("visible_track.folder_id")}) OR EXISTS(SELECT 1 FROM album_artist visible_aa JOIN track visible_track ON visible_track.album_id=visible_aa.album_id WHERE visible_aa.artist_id=$alias.id AND ${folderCheck("visible_track.folder_id")}))"
            "source" -> folderCheck("$alias.id")
            "genre" -> "EXISTS(SELECT 1 FROM track_genre visible_tg JOIN track visible_track ON visible_track.id=visible_tg.track_id WHERE visible_tg.genre=$alias.key AND ${folderCheck("visible_track.folder_id")})"
            else -> "0"
        }
    }

    fun canReadCatalog(userId: String, type: String, id: String): Boolean = db.read {
        val table = when(type) { "song", "track" -> "track"; "album", "artist" -> type; "source" -> "music_folder"; "genre" -> "api_group_identity"; else -> return@read false }
        long("SELECT COUNT(*) FROM $table item WHERE item.id=? AND ${catalogPredicate(userId,type,"item")}", id) > 0
    }

    fun canReadArtwork(user: User, id: String): Boolean = db.read {
        val typed = listOf("al-" to "album", "mf-" to "track", "ar-" to "artist", "pl-" to "playlist").firstOrNull { id.startsWith(it.first) }
        val bare = typed?.let { (prefix, type) ->
            com.legitimateapps.dulcet.server.media.versionedArtworkTarget(id.removePrefix(prefix)) { target ->
                long("SELECT COUNT(*) FROM $type WHERE id=?", target) > 0
            }
        } ?: id
        val type = typed?.second ?: listOf("album", "track", "artist", "playlist").firstOrNull { long("SELECT COUNT(*) FROM $it WHERE id=?", bare)>0 } ?: return@read false
        if(type=="playlist") long("SELECT COUNT(*) FROM playlist WHERE id=? AND (owner_id=? OR public=1 OR ?=1)", bare,user.id,user.isAdmin)>0
        else canReadCatalog(user.id,type,bare)
    }
}
