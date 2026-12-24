package com.legitimateapps.dulcet.server.scan

/**
 * Which of the [former] albums (id to its songs) has all the songs it still holds in one album now.
 * [now] is where each song is. Kept by album, since comparing every new album with every former one
 * takes minutes when a large library gets many.
 */
internal class FormerAlbums(former: Map<String, List<String>>, now: Map<String, String>) {
    private val places = former.mapValuesTo(HashMap()) { (_, songs) -> songs.mapNotNullTo(HashSet()) { now[it] } }
    private val holders = HashMap<String, MutableSet<String>>().apply {
        for ((id, albums) in places) for (album in albums) getOrPut(album) { HashSet() }.add(id)
    }

    /** The former albums whose songs are all in [album]. */
    fun wholeIn(album: String): List<String> = holders[album].orEmpty().filter { places.getValue(it).size == 1 }

    /** All songs of [album] go to [to]. */
    fun move(album: String, to: String) {
        if (album == to) return
        val moved = holders.remove(album) ?: return
        for (id in moved) places.getValue(id).let { it.remove(album); it.add(to) }
        holders.getOrPut(to) { HashSet() }.addAll(moved)
    }
}
