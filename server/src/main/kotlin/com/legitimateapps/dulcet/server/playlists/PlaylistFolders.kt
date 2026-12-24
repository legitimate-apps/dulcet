package com.legitimateapps.dulcet.server.playlists

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.v1.ApiProblem

/** One person's folder: in another one, or at the top. */
data class PlaylistFolder(val id: String, val name: String, val parent: String?)

/**
 * The folders a person keeps the playlists of their library in. They are that person's alone: nobody else sees them, and
 * a shared playlist is in a folder of its own choosing for everybody in it. The device that makes a folder chooses its
 * id, so one can be made and filled without a connection, and whatever arrives twice is done once. Everything here lives
 * in tables of its own, which a server without this part ignores.
 */
class PlaylistFolders(private val ctx: ServerContext) {
    private val db = ctx.db

    init {
        db.write {
            execute("""CREATE TABLE IF NOT EXISTS api_playlist_folder(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,id TEXT NOT NULL,name TEXT NOT NULL,parent TEXT,
                PRIMARY KEY(user_id,id),FOREIGN KEY(user_id,parent) REFERENCES api_playlist_folder(user_id,id)) WITHOUT ROWID""")
            execute("""CREATE TABLE IF NOT EXISTS api_playlist_place(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,playlist_id TEXT NOT NULL REFERENCES playlist(id) ON DELETE CASCADE,folder_id TEXT NOT NULL,
                PRIMARY KEY(user_id,playlist_id),FOREIGN KEY(user_id,folder_id) REFERENCES api_playlist_folder(user_id,id)) WITHOUT ROWID""")
            // A playlist that leaves somebody's library, whichever way, leaves its folder: shared with them again, it is one they have yet to see.
            execute("""CREATE TRIGGER IF NOT EXISTS api_playlist_place_unnamed AFTER DELETE ON playlist_member BEGIN DELETE FROM api_playlist_place WHERE user_id=OLD.user_id AND playlist_id=OLD.playlist_id
                AND NOT EXISTS(SELECT 1 FROM library_item WHERE user_id=OLD.user_id AND item_type='playlist' AND item_id=OLD.playlist_id); END""")
            execute("""CREATE TRIGGER IF NOT EXISTS api_playlist_place_left AFTER DELETE ON library_item WHEN OLD.item_type='playlist' BEGIN DELETE FROM api_playlist_place WHERE user_id=OLD.user_id AND playlist_id=OLD.item_id
                AND NOT EXISTS(SELECT 1 FROM playlist WHERE id=OLD.item_id AND owner_id=OLD.user_id) AND NOT EXISTS(SELECT 1 FROM playlist_member WHERE user_id=OLD.user_id AND playlist_id=OLD.item_id); END""")
        }
    }

    fun list(userId: String): List<PlaylistFolder> = db.read {
        query("SELECT id,name,parent FROM api_playlist_folder WHERE user_id=? ORDER BY name COLLATE NOCASE,id", userId) { it.folder() }
    }

    /** The folder of each playlist that is in one. */
    fun places(userId: String): Map<String, String> = db.read {
        query("SELECT place.playlist_id,place.folder_id FROM api_playlist_place place JOIN playlist p ON p.id=place.playlist_id WHERE place.user_id=? AND ${ctx.access.playlists.collected(userId, "p")} ORDER BY p.id", userId) {
            it.string("playlist_id") to it.string("folder_id")
        }.toMap()
    }

    /** The folder [playlistId] is in. */
    fun place(userId: String, playlistId: String): String? = db.read { string("SELECT folder_id FROM api_playlist_place WHERE user_id=? AND playlist_id=?", userId, playlistId) }

    /** All of it as text, which is another one after any change. */
    fun state(userId: String): List<String> = list(userId).map { "folder ${it.id} in ${it.parent}: ${it.name}" } + places(userId).map { (playlist, folder) -> "$playlist in $folder" }

    /** A folder that is there already stays as it is: the answer to making it was lost. In one that is gone by now, a new folder is made at the top. */
    fun create(userId: String, id: String, name: String, parent: String?): PlaylistFolder = db.write {
        if (!ID.matches(id)) throw ApiProblem(400, "invalid-request", "An id is made of letters, digits, dots, dashes and underscores")
        folder(userId, id) ?: run {
            if (long("SELECT COUNT(*) FROM api_playlist_folder WHERE user_id=?", userId) >= MOST) throw ApiProblem(409, "conflict", "There are $MOST folders already")
            execute("INSERT INTO api_playlist_folder(user_id,id,name,parent) VALUES(?,?,?,?)", userId, id, named(name), parent?.takeIf { folder(userId, it) != null })
            folder(userId, id)!!
        }
    }

    /** What is null stays as it was. An empty [parent] is the top. */
    fun change(userId: String, id: String, name: String?, parent: String?): PlaylistFolder = db.write {
        val old = folder(userId, id) ?: throw gone()
        val into = if (parent == null) old.parent else parent.ifEmpty { null }
        var above = into
        while (above != null) {
            // Two devices without a connection can each make a sound move that the other's turns into a circle.
            if (above == id) throw ApiProblem(409, "conflict", "A folder cannot be in itself")
            above = (folder(userId, above) ?: throw gone()).parent
        }
        execute("UPDATE api_playlist_folder SET name=?,parent=? WHERE user_id=? AND id=?", name?.let(::named) ?: old.name, into, userId, id)
        folder(userId, id)!!
    }

    /** What was in it moves up to where it was itself. */
    fun delete(userId: String, id: String) = db.write {
        val old = folder(userId, id) ?: return@write
        execute("UPDATE api_playlist_folder SET parent=? WHERE user_id=? AND parent=?", old.parent, userId, id)
        if (old.parent == null) execute("DELETE FROM api_playlist_place WHERE user_id=? AND folder_id=?", userId, id)
        else execute("UPDATE api_playlist_place SET folder_id=? WHERE user_id=? AND folder_id=?", old.parent, userId, id)
        execute("DELETE FROM api_playlist_folder WHERE user_id=? AND id=?", userId, id)
    }

    /** Puts them into [folder], or into none. Returns how many: those that are not in the person's library stay out of it. */
    fun move(userId: String, playlistIds: List<String>, folder: String?): Int = db.write {
        if (folder != null && folder(userId, folder) == null) throw gone()
        playlistIds.filter { long("SELECT COUNT(*) FROM playlist p WHERE p.id=? AND ${ctx.access.playlists.collected(userId, "p")}", it) > 0 }.onEach {
            if (folder == null) execute("DELETE FROM api_playlist_place WHERE user_id=? AND playlist_id=?", userId, it)
            else execute("INSERT INTO api_playlist_place(user_id,playlist_id,folder_id) VALUES(?,?,?) ON CONFLICT(user_id,playlist_id) DO UPDATE SET folder_id=excluded.folder_id", userId, it, folder)
        }.size
    }

    private fun Db.Session.folder(userId: String, id: String): PlaylistFolder? = single("SELECT id,name,parent FROM api_playlist_folder WHERE user_id=? AND id=?", userId, id) { it.folder() }

    private fun Db.Row.folder() = PlaylistFolder(string("id"), string("name"), stringOrNull("parent"))

    private fun named(name: String) = name.trim().also { if (it.isEmpty() || it.length > LONGEST_NAME) throw ApiProblem(400, "invalid-request", "A name has 1 to $LONGEST_NAME characters") }

    private fun gone() = ApiProblem(404, "not-found")

    private companion object {
        const val MOST = 1000
        const val LONGEST_NAME = 200
        val ID = Regex("[A-Za-z0-9._-]{1,64}")
    }
}
