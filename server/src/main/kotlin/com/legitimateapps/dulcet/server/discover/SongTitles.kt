package com.legitimateapps.dulcet.server.discover

import java.text.Normalizer
import java.util.Locale

/** How Discover compares names and song versions; shared by library matching and artist popularity. */
object SongTitles {
    private val versionWords = setOf("live", "remix", "demo", "acoustic", "instrumental")
    private val separators = Regex("[^\\p{L}\\p{N}\\p{M}]+")
    fun normalizeName(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace(separators, " ").trim()
    /** A title without its trailing edition or featured-artist note, for comparing: "Blue (Deluxe Edition)" and "Blue" are one work. */
    fun work(title: String): String {
        val cut = title.indexOfAny(charArrayOf('(', '['), 1).takeIf { it > 0 } ?: title.length
        fun key(part: String) = normalizeName(part).replace(" ", "")
        return key(title.take(cut).substringBefore(" - Remaster")).ifEmpty { key(title) }.ifEmpty { title }
    }
    /** A live take, remix, demo, acoustic or instrumental version is a different song from the studio one. */
    fun sameVersion(a: String, b: String): Boolean {
        return versions(a) == versions(b)
    }
    private fun versions(title: String) = normalizeName(title).split(' ').filter { it in versionWords }.toSet()
    /** Equal for two copies of one song: the same work in the same version. */
    fun version(title: String): Any = work(title) to versions(title)
}
