package com.legitimateapps.dulcet.core

import kotlin.test.Test
import kotlin.test.assertEquals

/** The keys are made once a row; the order stays the one that compared fresh keys, for names of every sort. */
class CatalogOrderTest {
    @Test
    fun oneKeyARowKeepsTheCatalogsOrder() {
        val names = listOf(
            "The Beatles", "Beatles", "beatles", "Béatles", "Thé", "The", "The ", "Theo", "La Roux", "Las Vegas", "Los Lobos", "Le Tigre", "Les Mis",
            "Élan", "elan", "Zoë", "zoe", "Ærø", "Straße", "strasse", "Åben", "10cc", "2 Unlimited", "99 Problems", "!!!", "(What's the Story)", "\$ign", "🎵 Song",
            "Мумий", "夜に", "Double  Space", "Double Space", " Lead", "Trail ", "Tab\tbed", "Tab bed", "No\u00a0Break", "No Break", "", " ", "ﬁne", "fine",
        )
        val rows = (names + names.reversed()).mapIndexed { index, name -> name to "id-${(index * 37) % 101}" }
        fun key(name: String, strip: Boolean): String {
            val effective = if (strip) stripCatalogArticle(name) else name.trim()
            return (if (startsWithCatalogLetter(effective)) "0" else "1") + normalizeSearchText(effective).replace(Regex("\\s+"), " ").trim()
        }
        for (strip in listOf(true, false)) {
            assertEquals(
                rows.sortedWith(compareBy<Pair<String, String>> { key(it.first, strip) }.thenBy { it.second }),
                rows.sortedByCatalogKey(strip, { it.first }, { it.second }),
            )
        }
    }
}
