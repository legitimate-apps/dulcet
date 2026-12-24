package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.auth.PlaylistAction
import com.legitimateapps.dulcet.server.auth.PlaylistPerson
import com.legitimateapps.dulcet.server.auth.namesAmong
import com.legitimateapps.dulcet.server.auth.playlistOthers
import com.legitimateapps.dulcet.server.auth.playlistPeople
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.currentEntries

/** Who is in a playlist, for `dulcetLibrary` version 4: read by the people in it, changed by its maker, left by anyone else in it. */
fun playlistPeopleHandlers(ctx: ServerContext): Map<String, Handler> {
    val db = ctx.db

    /** Error 70 for everyone who is not in it, also while they may read it. */
    fun requireIn(call: Call, id: String) { if (!ctx.access.playlists.belongs(call.user.id, id)) throw SubsonicError.notFound("Playlist") }

    fun Db.Session.answer(call: Call, id: String): Reply {
        val viewer = call.user.id
        val people = playlistPeople(id)
        // Naming somebody takes the account's right to share, and so does seeing who there is to name.
        val others = if (people.first().id == viewer && ctx.access.share(viewer)) playlistOthers(id) else null
        val names = namesAmong(people + others.orEmpty())
        // Of the songs that this person is shown.
        val songs = playlistTrackRows(ctx, viewer, id, currentEntries(id)).filter { it.visible }.groupingBy { it.entry.addedBy }.eachCount()
        return ok {
            child("dulcetPlaylistPeople") {
                emptyList("people")
                people.forEach { person ->
                    add("people") {
                        this["id"] = person.id
                        this["name"] = names[person.id]
                        if (person.maker) this["maker"] = true
                        if (person.id == viewer) this["me"] = true
                        this["songs"] = songs[person.id] ?: 0
                    }
                }
                if (others != null) {
                    emptyList("others")
                    others.forEach { person: PlaylistPerson -> add("others") { this["id"] = person.id; this["name"] = names[person.id] } }
                }
            }
        }
    }

    return mapOf(
        "getDulcetPlaylistPeople" to { call ->
            val id = call.required("id")
            db.read { requireIn(call, id); answer(call, id) }
        },
        "updateDulcetPlaylistPeople" to { call ->
            val id = call.required("id")
            val add = call.params("add").filter(String::isNotEmpty).distinct()
            val remove = call.params("remove").filter(String::isNotEmpty).distinct()
            if (add.any(remove::contains)) throw SubsonicError(0, "The same person cannot be added and removed")
            val viewer = call.user.id
            db.write {
                requireIn(call, id)
                val leaves = add.isEmpty() && remove == listOf(viewer) && ctx.access.playlists.may(viewer, id, PlaylistAction.Leave)
                if (!leaves && (add.isNotEmpty() || remove.isNotEmpty())) requirePlaylist(ctx, call, id, PlaylistAction.ChangePeople)
                if (add.isNotEmpty() && !ctx.access.share(viewer)) throw SubsonicError.notAuthorized()
                add.forEach { if (ctx.users.byId(it) == null) throw SubsonicError.notFound("User") }
                val now = System.currentTimeMillis()
                // The maker is in it without a row, so adding them changes nothing either.
                add.filter { it != viewer }.forEach { execute("INSERT OR IGNORE INTO playlist_member(playlist_id,user_id,added,added_by) VALUES(?,?,?,?)", id, it, now, viewer) }
                remove.forEach { execute("DELETE FROM playlist_member WHERE playlist_id=? AND user_id=?", id, it) }
                if (leaves) ok { child("dulcetPlaylistPeople") { emptyList("people") } } else answer(call, id)
            }
        },
        "seenDulcetPlaylist" to { call ->
            val id = call.required("id")
            db.write {
                // Only somebody who was named has anything to mark; for its maker and other readers there is nothing new about it.
                requirePlaylist(ctx, call, id, PlaylistAction.Read)
                execute("UPDATE playlist_member SET seen=? WHERE playlist_id=? AND user_id=? AND seen IS NULL", System.currentTimeMillis(), id, call.user.id)
            }
            ok()
        },
    )
}
