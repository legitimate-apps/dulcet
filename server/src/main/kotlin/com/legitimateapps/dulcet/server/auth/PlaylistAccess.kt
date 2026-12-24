package com.legitimateapps.dulcet.server.auth

import com.legitimateapps.dulcet.server.db.Db

/** What a person can want with a playlist. Nothing but [Read] is possible without being able to read it. */
enum class PlaylistAction { Read, ChangeSongs, ChangeDetails, Publish, Withdraw, ChangePeople, Leave, Delete }

/** [Unknown] also stands for a playlist that exists and is not theirs to know about: answer as for an id never issued. */
enum class PlaylistAnswer { Yes, No, NeedsRight, Unknown }

/**
 * Who may see and change a playlist, for every protocol. `playlist.public` puts it in the Server Library, where
 * everyone reads it; `playlist_member` holds the people its maker named, who read it and change its songs. While
 * it is public, what everyone sees is changed only by administrators, and by its maker and members who may publish.
 * An administrator reads somebody else's private playlist only when named as a member, like anyone else.
 */
class PlaylistAccess(private val db: Db, private val mayPublish: (String) -> Boolean) {
    /** SQL for the playlists [userId] may read, for filtering before pagination. [alias] comes only from server code. */
    fun readable(userId: String, alias: String): String {
        val user = "'${userId.replace("'", "''")}'"
        return "($alias.public=1 OR $alias.owner_id=$user OR EXISTS(SELECT 1 FROM playlist_member reader WHERE reader.playlist_id=$alias.id AND reader.user_id=$user))"
    }

    /** SQL for the playlists that belong to [userId]'s own collection: made by them, shared with them by name, or kept from the Server Library. */
    fun collected(userId: String, alias: String): String {
        val user = "'${userId.replace("'", "''")}'"
        return "($alias.owner_id=$user OR EXISTS(SELECT 1 FROM playlist_member mine WHERE mine.playlist_id=$alias.id AND mine.user_id=$user) OR " +
            "EXISTS(SELECT 1 FROM library_item kept WHERE kept.user_id=$user AND kept.item_type='playlist' AND kept.item_id=$alias.id))"
    }

    /** Whether it is theirs without having to be kept: their own, or shared with them by name. */
    fun belongs(userId: String, playlistId: String): Boolean = allowed(userId, playlistId).let { PlaylistAction.ChangePeople in it || PlaylistAction.Leave in it }

    /** The people in it, for one of them to know. Nobody for anyone else, and for a playlist its maker has to themselves. */
    fun people(userId: String, playlistId: String): List<PlaylistPerson> = if (!belongs(userId, playlistId)) emptyList() else db.read { playlistPeople(playlistId) }.takeIf { it.size > 1 }.orEmpty()

    fun may(userId: String, playlistId: String, action: PlaylistAction): Boolean = answer(userId, playlistId, action) == PlaylistAnswer.Yes

    fun answer(userId: String, playlistId: String, action: PlaylistAction): PlaylistAnswer =
        db.read { standing(userId, playlistId)?.answer(action) } ?: PlaylistAnswer.Unknown

    /** Everything [userId] may do with the playlist now, for telling them; a write asks [answer] again. */
    fun allowed(userId: String, playlistId: String): Set<PlaylistAction> = db.read {
        standing(userId, playlistId)?.let { standing -> PlaylistAction.entries.filter { standing.answer(it) == PlaylistAnswer.Yes }.toSet() }.orEmpty()
    }

    private fun Db.Session.standing(userId: String, playlistId: String): Standing? = single(
        """SELECT p.public,p.owner_id,EXISTS(SELECT 1 FROM playlist_member m WHERE m.playlist_id=p.id AND m.user_id=?) AS member,
           EXISTS(SELECT 1 FROM api_playlist_rules r WHERE r.playlist_id=p.id) AS smart FROM playlist p WHERE p.id=? AND ${readable(userId, "p")}""", userId, playlistId,
    ) {
        Standing(it.bool("public"), it.bool("smart"), it.string("owner_id") == userId, it.bool("member"),
            long("SELECT COUNT(*) FROM user WHERE id=? AND is_admin=1", userId) > 0, mayPublish(userId))
    }

    /** One person before one playlist that they can read. */
    private class Standing(val public: Boolean, val smart: Boolean, val maker: Boolean, val member: Boolean, val admin: Boolean, val right: Boolean) {
        private fun only(allowed: Boolean) = if (allowed) PlaylistAnswer.Yes else PlaylistAnswer.No
        private fun withRight(allowed: Boolean) = if (!allowed) PlaylistAnswer.No else if (right) PlaylistAnswer.Yes else PlaylistAnswer.NeedsRight
        fun answer(action: PlaylistAction): PlaylistAnswer = when (action) {
            PlaylistAction.Read -> PlaylistAnswer.Yes
            // The songs of one with rules follow those, and nobody puts one in or takes one out.
            PlaylistAction.ChangeSongs -> if (smart) PlaylistAnswer.No else if (public) withRight(maker || member || admin) else only(maker || member)
            PlaylistAction.ChangeDetails -> if (public) withRight(maker || admin) else only(maker)
            PlaylistAction.Publish -> withRight(maker)
            PlaylistAction.Withdraw -> only(maker || admin)
            PlaylistAction.ChangePeople, PlaylistAction.Delete -> only(maker)
            PlaylistAction.Leave -> only(member && !maker)
        }
    }
}
