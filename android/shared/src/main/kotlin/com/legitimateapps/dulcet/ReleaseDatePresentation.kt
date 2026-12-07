package com.legitimateapps.dulcet

/** A server sentinel or a partial date-part is not a calendar year. */
public fun displayReleaseYear(year: Int?, originalReleaseDate: String? = null, preferOriginalDate: Boolean = true): String? {
    val originalYear = originalReleaseDate?.substringBefore('-')?.toIntOrNull()
    val candidates = if (preferOriginalDate) listOf(originalYear, year) else listOf(year, originalYear)
    return candidates.firstOrNull { it != null && it in 1000..9999 }?.toString()
}

public fun displayReleaseDate(date: String?): String? = date?.takeIf {
    val year = it.substringBefore('-').toIntOrNull()
    year != null && year in 1000..9999
}
