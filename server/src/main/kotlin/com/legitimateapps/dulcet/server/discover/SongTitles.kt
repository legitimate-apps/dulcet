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
    // What an edition adds to an album's name. "Taylor's Version", "Live" or "Drumless Edition" name another album.
    private val editionWords = setOf("deluxe", "edition", "remaster", "remastered", "remasters", "expanded", "anniversary", "bonus", "explicit", "clean", "reissue", "mono", "stereo")
    private val editionFillers = setOf("super", "version", "legacy", "special", "limited", "collectors", "digital", "digitally", "original", "tracks", "track", "disc", "cd", "year", "years", "mix", "the", "and", "with", "ultimate", "definitive")
    private val number = Regex("\\d+(st|nd|rd|th)?")
    private val bracket = Regex("\\s*[(\\[]([^()\\[\\]]*)[)\\]]")
    private val tail = Regex("\\s+[-–—]\\s+([^-–—]+)$")
    private val bareTail = Regex("(\\s+(super|deluxe|expanded|special|legacy|anniversary|remastered|edition|\\d+(st|nd|rd|th)))*\\s+(deluxe edition|expanded edition|anniversary edition|remastered|deluxe)$", RegexOption.IGNORE_CASE)
    private val guest = Regex("(^|\\s)(feat\\.?|ft\\.?|featuring)\\s.*$", RegexOption.IGNORE_CASE)
    private val marks = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val quotes = Regex("['’‘`´]")
    private val between = Regex("\\s*(,|&|;|/|\\+|\\sand\\s|\\sx\\s|\\swith\\s|\\svs\\.?\\s)\\s*", RegexOption.IGNORE_CASE)
    private fun fold(text: String): String {
        val plain = if (text.all { it.code < 128 }) text else Normalizer.normalize(Normalizer.normalize(text, Normalizer.Form.NFKD).replace(marks, ""), Normalizer.Form.NFKC)
        return normalizeName(plain.replace(quotes, "").replace("&", " and ")).removePrefix("the ").ifEmpty { text.trim().lowercase(Locale.ROOT) }
    }
    private fun isEdition(note: String): Boolean {
        val words = fold(note).split(' ')
        if (words.first() in setOf("feat", "ft", "featuring", "ep", "single") && (words.first() !in setOf("ep", "single") || words.size == 1)) return true
        return words.all { it in editionWords || it in editionFillers || number.matches(it) } && (words.any { it in editionWords } || ("mix" in words && words.any(number::matches)))
    }
    private fun withoutEdition(title: String): String {
        var name = bracket.replace(title) { if (isEdition(it.groupValues[1])) "" else it.value }.trim()
        tail.find(name)?.takeIf { isEdition(it.groupValues[1]) }?.let { name = name.take(it.range.first) }
        return name.replace(bareTail, "").trim().ifEmpty { title }
    }
    /** An album's name for comparing, the same for all its editions and however it is spelled: "Abbey Road (Remastered 2009)" is "Abbey Road", "Mind State" is "Mindstate". */
    fun album(title: String): String = albumWords(title).replace(" ", "")
    /** The same with its words apart, for searching elsewhere. */
    fun albumWords(title: String): String = fold(withoutEdition(title))
    /** Whether a title names no edition. */
    fun plain(title: String) = withoutEdition(title) == title.trim()
    fun artist(name: String): String = fold(name.replace(guest, "").ifBlank { name })
    /** Every name an artist credit holds, folded: the credit itself and each of several named together. */
    fun artists(credit: String): Set<String> =
        (listOf(artist(credit)) + (credit.split(guest) + credit.replace(guest, "").split(between)).filter(String::isNotBlank).map(::fold)).filter(String::isNotEmpty).toSet()
    /** The same artist, or one of several named together. */
    fun sameArtist(a: String, b: String): Boolean {
        val one = artist(a); val other = artist(b)
        fun together(name: String) = name.replace(guest, "").split(between).filter(String::isNotBlank).map(::fold)
        return one == other || one in together(b) || other in together(a)
    }
    /** A live take, remix, demo, acoustic or instrumental version is a different song from the studio one. */
    fun sameVersion(a: String, b: String): Boolean {
        return versions(a) == versions(b)
    }
    private fun versions(title: String) = normalizeName(title).split(' ').filter { it in versionWords }.toSet()
    /** Equal for two copies of one song: the same work in the same version. */
    fun version(title: String): Any = work(title) to versions(title)

    private val sameRecording = Regex("(album|lp|original|original album|main) (version|mix)|b side|(with|from) .+")
    private val otherVersion = Regex("\\b(live|remix|mix|demo|acoustic|instrumental|extended|edit|unplugged|alternate|session|sessions|rehearsal)\\b")
    /** Most titles carry no note at all, and an artist can have a thousand. */
    private val note = Regex("[(\\[]|\\s[-–—]\\s|\\b(feat|ft|featuring|edition|remastered|deluxe)\\b", RegexOption.IGNORE_CASE)
    private fun withoutNotes(title: String, drop: (String) -> Boolean): String {
        val name = bracket.replace(title) { if (drop(fold(it.groupValues[1]))) "" else it.value }.trim()
        return tail.find(name)?.takeIf { drop(fold(it.groupValues[1])) }?.let { name.take(it.range.first).trim() } ?: name
    }
    /**
     * A song's name for comparing among one artist's songs. "(Album Version)", "(Remastered 2009)" and a guest are left
     * out, since they name the same song; "(Extended Version)", "(Live)" or "(Part 2)" stay.
     */
    fun song(title: String): String = if (!note.containsMatchIn(title)) fold(title).replace(" ", "") else fold(withoutEdition(withoutNotes(title, sameRecording::matches).replace(guest, "").ifBlank { title })).replace(" ", "")
    /** Whether a title carries a note that [song] leaves out. */
    fun noted(title: String): Boolean = song(title) != fold(title).replace(" ", "")
    /** The title of the ordinary version when this is another one, such as live, extended or a remix; otherwise null. */
    fun ordinary(title: String): String? {
        if (!note.containsMatchIn(title)) return null
        val plain = withoutNotes(title, otherVersion::containsMatchIn)
        return plain.takeIf { it.isNotEmpty() && it != title.trim() }
    }
}
