package com.legitimateapps.dulcet.server

import java.security.MessageDigest
import java.text.Normalizer

/** Case- and accent-insensitive key used for search and for grouping names that differ only in case. */
fun fold(value: String): String {
    val decomposed = if (value.all { it < '\u0080' }) value else Normalizer.normalize(value, Normalizer.Form.NFKD)
    val builder = StringBuilder(decomposed.length)
    var space = false
    for (character in decomposed) {
        if (character >= '\u0080' && Character.getType(character) == Character.NON_SPACING_MARK.toInt()) continue
        if (character == ' ' || character == '\t' || character == '\n' || character == '\r' || character == '\u000B' || character == '\u000C') {
            if (builder.isNotEmpty() && !space) { builder.append(' '); space = true }
        } else {
            builder.append(character.lowercaseChar())
            space = false
        }
    }
    return builder.toString().trim()
}

/**
 * A release date a person could be told, or null. Taggers pad a date known only to the year as
 * 1 January and an unknown one as year 1, and a real 1 January release is rare, so neither counts as a full date.
 */
fun fullDate(value: String?): java.time.LocalDate? = value?.takeIf { it.length == 10 }
    ?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }?.takeIf { it.year >= 1900 && it.dayOfYear > 1 }

/**
 * Opaque, deterministic identifiers. They are derived from content (MusicBrainz ids or tags), not
 * from the file path, so moving a folder keeps every id and with it every star, rating, play count,
 * playlist entry and My Library membership. Clients must treat them as opaque strings.
 */
object Ids {
    fun of(kind: String, vararg parts: String?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(kind.toByteArray())
        for (part in parts) {
            digest.update(0)
            digest.update((part ?: "").toByteArray())
        }
        return digest.digest().take(11).joinToString("") { "%02x".format(it) }.let { hex ->
            // Base36 keeps ids short and URL-safe without looking like an integer.
            java.math.BigInteger(hex, 16).toString(36).padStart(17, '0')
        }
    }
}

const val UNKNOWN_ARTIST = "[Unknown Artist]"
const val UNKNOWN_ALBUM = "[Unknown Album]"
const val VARIOUS_ARTISTS = "Various Artists"

private val ARTICLES = listOf("The ", "El ", "La ", "Los ", "Las ", "Le ", "Les ")
const val IGNORED_ARTICLES = "The El La Los Las Le Les"

fun sortName(name: String): String {
    for (article in ARTICLES) {
        if (name.length > article.length && name.startsWith(article, ignoreCase = true)) {
            return name.substring(article.length)
        }
    }
    return name
}

/**
 * Sort key for alphabetical catalog lists (songs, albums, artists): letters of any Unicode script
 * first (accents and case folded as [fold] does), then numbers and signs, keeping their existing
 * order among themselves.
 */
fun catalogSortKey(value: String): String {
    val trimmed = value.trim()
    val folded = fold(trimmed)
    val startsWithLetter = trimmed.isNotEmpty() && Character.isLetter(trimmed.codePointAt(0))
    return (if (startsWithLetter) "0" else "1") + folded
}

fun indexLetter(name: String): String {
    val effective = sortName(name).trim()
    if (effective.isEmpty() || !Character.isLetter(effective.codePointAt(0))) return "#"
    val first = fold(effective).firstOrNull() ?: return "#"
    return if (first in 'a'..'z') first.uppercase() else "#"
}
