package com.legitimateapps.dulcet.server.auth

import com.legitimateapps.dulcet.server.db.Db

/** Somebody in a playlist, or, with neither [maker] nor [member], somebody who could be. */
class PlaylistPerson(val id: String, val account: String, val display: String?, val maker: Boolean = false, val member: Boolean = false, val opened: Boolean = true) {
    val name: String get() = display ?: account
}

private const val PERSON = "u.id,u.name,(SELECT display_name FROM api_profile WHERE user_id=u.id) AS display"
private fun person(row: Db.Row, maker: Boolean = false, member: Boolean = false, opened: Boolean = true) =
    PlaylistPerson(row.string("id"), row.string("name"), row.stringOrNull("display"), maker, member, opened)

/** Everybody in the playlist: its maker, then the others in the order they were named. Who may know them is for [PlaylistAccess] to say. */
internal fun Db.Session.playlistPeople(playlistId: String): List<PlaylistPerson> =
    query("SELECT $PERSON FROM playlist p JOIN user u ON u.id=p.owner_id WHERE p.id=?", playlistId) { person(it, maker = true) } +
        query("SELECT $PERSON,m.seen FROM playlist_member m JOIN playlist p ON p.id=m.playlist_id JOIN user u ON u.id=m.user_id WHERE m.playlist_id=? AND u.id<>p.owner_id ORDER BY m.added,m.rowid", playlistId) {
            person(it, member = true, opened = it.longOrNull("seen") != null)
        }

/** Every account but those in the playlist, by name: whom its maker can still add. */
internal fun Db.Session.playlistOthers(playlistId: String): List<PlaylistPerson> = query(
    "SELECT $PERSON FROM user u WHERE u.id NOT IN (SELECT owner_id FROM playlist WHERE id=? UNION SELECT user_id FROM playlist_member WHERE playlist_id=?)", playlistId, playlistId,
) { person(it) }.sortedWith(compareBy({ it.name.lowercase() }, { it.account.lowercase() }, { it.id }))

/** What each is called where all of [people] are shown together: with the account name behind it where two share a name. */
internal fun namesAmong(people: List<PlaylistPerson>): Map<String, String> {
    val twice = people.groupingBy { it.name.lowercase() }.eachCount().filterValues { it > 1 }.keys
    return people.associate { it.id to if (it.name.lowercase() in twice && it.name != it.account) "${it.name} (${it.account})" else it.name }
}
