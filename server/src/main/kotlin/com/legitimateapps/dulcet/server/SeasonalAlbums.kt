package com.legitimateapps.dulcet.server

/**
 * Which albums are Christmas or holiday records. Neither the title nor the genre tag settles it
 * alone: "Christmas Music" is tagged on ordinary records that share one seasonal song with a
 * reissue, "holiday" is also a singer and a trip, and some Christmas records never say so on the
 * cover. So the songs must agree, and how many must agree depends on what the album says of itself.
 */
object SeasonalAlbums {
    private val namesChristmas = Regex("\\b(christmas\\w*|xmas|x-mas|noel|navidad|weihnacht\\w*|yule\\w*|nutcracker)\\b")
    private val hintsSeason = Regex("\\b(holidays?|\\w*holiday|december|santa|snow|winter|ho ho ho|mistletoe|advent|hanukkah|chanukah)\\b")
    private val genre = Regex("\\b(christmas|xmas|holiday|noel|weihnacht\\w*)\\b")
    /** Songs about nothing else. */
    private val carol = Regex(
        "\\b(christmas\\w*|xmas|x-mas|santa(?! (monica|fe|cruz|barbara|ana|maria|rosa|clara))|jingle|sleigh|silent night|stille nacht|holy night|noel|rudolph|frosty|let it snow|" +
            "winter wonderland|drummer boy|mistletoe|joy to the world|yule\\w*|in a manger|hark|adeste|o come|god rest|kings|reindeer|(?<!billie )holidays?|auld lang|" +
            "chestnuts|(silver|of the|those) bells|emm?anuel|bethlehem|herald angels|we have heard on high|midnight clear|deck the halls?|the holly|navidad|nutcracker|sugar ?plum|good king|grinch|snowman|feliz|merry little|what child)\\b",
    )
    /** Songs that fit a holiday record and many others. */
    private val wintry = Regex("\\b(december|snow\\w*|winter\\w*|new year\\w*|bells?|star|merry|angels?|toy\\w*|peace|ave maria|gift\\w*|baby it'?s cold)\\b")

    /** A song whose title alone says Christmas, wherever it is held. Stricter than [carol], which only has to be right for most of an album. */
    private val christmasSong = Regex(
        "\\b(christmas\\w*|xmas|x-mas|santa claus|jingle bells?|jingle bell rock|sleigh ride|silent night|o holy night|noel|rudolph the|frosty the|let it snow|winter wonderland|little drummer boy|" +
            "mistletoe|joy to the world|away in a manger|hark!? the herald|o come|god rest ye|feliz navidad|deck the halls?|silver bells|auld lang)\\b",
    )
    fun isChristmasSong(title: String) = christmasSong.containsMatchIn(fold(title))

    fun isSeasonal(title: String, artist: String, genres: Collection<String>, songs: List<String>): Boolean {
        if (songs.isEmpty()) return false
        // A word the artist is named for says nothing about the season (Billie Holiday, Noel Gallagher).
        val own = fold(artist).split(' ').toSet()
        fun says(pattern: Regex) = pattern.findAll(fold(title)).any { it.value !in own }
        val folded = songs.map { fold(it) }
        val carols = folded.count { carol.containsMatchIn(it) }.toDouble() / songs.size
        val fitting = folded.count { carol.containsMatchIn(it) || wintry.containsMatchIn(it) }.toDouble() / songs.size
        val tagged = genres.any { genre.containsMatchIn(fold(it)) }
        return when {
            says(namesChristmas) -> tagged || fitting >= 0.2
            says(hintsSeason) -> carols >= 0.2 || (tagged && fitting > 0)
            tagged -> carols >= 0.3
            else -> carols >= 0.45
        }
    }
}
