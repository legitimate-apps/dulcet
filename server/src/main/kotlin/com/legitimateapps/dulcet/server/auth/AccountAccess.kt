package com.legitimateapps.dulcet.server.auth

import com.legitimateapps.dulcet.server.db.Db
import kotlinx.serialization.json.*

/** Live account policy for both HTTP protocols. A protocol's scopes never widen this policy. */
class AccountAccess(private val db: Db) {
    private class Policy(val sources: String?, val permissions: String?)

    /** Null for somebody without an account, for one because it was just deleted: they may do nothing and see nothing. */
    private fun Db.Session.policy(userId: String): Policy? =
        single("SELECT a.source_ids,a.permissions FROM user u LEFT JOIN api_user_access a ON a.user_id=u.id WHERE u.id=?", userId) { Policy(it.stringOrNull("source_ids"), it.stringOrNull("permissions")) }

    fun sourceIds(userId: String): List<String> = db.read {
        val configured = (policy(userId) ?: return@read emptyList()).sources
        if (configured == null) query("SELECT CAST(id AS TEXT) AS id FROM music_folder ORDER BY id") { it.string("id") }
        else Json.parseToJsonElement(configured).jsonArray.map { it.jsonPrimitive.content }
    }

    /** What holds now: what was set for the account, the defaults, and what comes with being an administrator. */
    fun permissions(userId: String): JsonObject = db.read {
        val policy = policy(userId) ?: return@read JsonObject(listOf("download", "share", "publishPlaylists").associateWith { JsonPrimitive(false) })
        val admin = long("SELECT COUNT(*) FROM user WHERE id=? AND is_admin=1", userId) > 0
        JsonObject(mapOf("download" to JsonPrimitive(true), "share" to JsonPrimitive(true), "publishPlaylists" to JsonPrimitive(false)) +
            stored(policy) + if (admin) mapOf("publishPlaylists" to JsonPrimitive(true)) else emptyMap())
    }
    /** Only what an administrator set. A change starts from this, so that no default and no role is written into the account. */
    fun storedPermissions(userId: String): JsonObject = db.read { policy(userId)?.let(::stored) ?: JsonObject(emptyMap()) }
    private fun stored(policy: Policy) = policy.permissions?.let { Json.parseToJsonElement(it).jsonObject } ?: JsonObject(emptyMap())
    fun download(userId: String): Boolean = permissions(userId)["download"]!!.jsonPrimitive.boolean
    fun share(userId: String): Boolean = permissions(userId)["share"]!!.jsonPrimitive.boolean
    /** Whether they may put a playlist where everyone sees it, and change it there. An administrator always may. */
    fun publishPlaylists(userId: String): Boolean = permissions(userId)["publishPlaylists"]!!.jsonPrimitive.boolean
    val playlists = PlaylistAccess(db, ::publishPlaylists)
    fun canReadSource(userId: String, sourceId: String): Boolean = sourceId in sourceIds(userId)

    fun isUnrestricted(userId: String): Boolean = db.read {
        if (policy(userId)?.let { it.sources == null } != true) return@read false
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
        val (ids, unrestricted) = db.read { sourceIds(userId) to isUnrestricted(userId) }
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
        // The + keeps SQLite from starting at the folder. It can't know that a folder holds most of the library, and went
        // through every song of it once per artist, album or playlist.
        fun folderCheck(col: String) = if (numeric) "+$col IN ($sources)" else "CAST($col AS TEXT) IN ($sources)"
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
        val bare = typed?.let { id.removePrefix(it.first) }?.let { if (typed.second == "artist" || typed.second == "playlist") com.legitimateapps.dulcet.server.media.artworkTarget(it) { a -> long("SELECT COUNT(*) FROM ${typed.second} WHERE id=?", a) > 0 } else it } ?: id
        val type = typed?.second ?: listOf("album", "track", "artist", "playlist").firstOrNull { long("SELECT COUNT(*) FROM $it WHERE id=?", bare)>0 } ?: return@read false
        if(type=="playlist") playlists.may(user.id,bare,PlaylistAction.Read)
        else canReadCatalog(user.id,type,bare)
    }
}
