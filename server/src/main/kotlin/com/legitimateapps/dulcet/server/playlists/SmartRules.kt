package com.legitimateapps.dulcet.server.playlists

import com.legitimateapps.dulcet.server.fold
import com.legitimateapps.dulcet.server.v1.ApiProblem
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.random.Random
import kotlinx.serialization.json.*

/** A song as the rules see it, with what its listener did to it. */
internal class SmartSong(
    val id: String, val title: String, val album: String, val kind: String, val comment: String?,
    val year: Int?, val seconds: Int, val bitRate: Int, val sampleRate: Int?, val track: Int?, val disc: Int?, val bpm: Int?, val size: Long,
    val plays: Int, val rating: Int, val favorite: Boolean, val lastPlayed: Long?, val added: Long, val compilation: Boolean, val lossless: Boolean,
    /** The place among all songs by artist, year, album and number, which is how a list stands that asks for no other order. */
    val place: Long,
)

/** What takes a table of its own to know, asked for only when a rule needs it. Lists by song id; those not in it have none. */
internal interface SmartFacts {
    /** Everybody credited as [role], and the name as it is written on the song. */
    fun credits(role: String): Map<String, List<String>>
    val genres: Map<String, List<String>>
    val atmos: Set<String>
    val listeners: Map<String, Int>
    /** The songs of a playlist, or null when it is gone or its songs are none of the owner's business. */
    fun playlist(id: String): Set<String>?
}

/**
 * The rules a playlist fills itself by, as Music has them on the Mac: all of them or any, groups of rules among them, a
 * limit, and whether they go on working. [read] refuses what it doesn't know. A rule that was passed over in silence
 * would leave a list of songs that nobody asked for.
 */
internal class SmartRules private constructor(
    /** As they were given, for showing and changing them. */
    val json: JsonObject,
    /** My Library when true, else everything on the server its owner can see. */
    val fromLibrary: Boolean,
    private val top: Group,
    private val limit: Limit?,
    /** Whether the songs go on following the rules. Otherwise they are chosen once. */
    val live: Boolean,
    private val zone: ZoneId,
) {
    private sealed interface Condition
    private class Group(val all: Boolean, val conditions: List<Condition>) : Condition
    private class Rule(val field: Field, val operator: String, val text: String, val low: Long, val high: Long, val unit: ChronoUnit?) : Condition
    private class Limit(val most: Long, val unit: String, val by: String)

    private val rules: List<Rule> = top.rules()
    private fun Group.rules(): List<Rule> = conditions.flatMap { if (it is Group) it.rules() else listOf(it as Rule) }

    /** The playlists they name. */
    val playlists: Set<String> = rules.filter { it.field == Field.playlist }.mapTo(LinkedHashSet()) { it.text }

    /** What another choice of songs can come from, besides the songs themselves. */
    val hangsOn: Set<Cause> = buildSet {
        for (rule in rules) rule.field.cause?.let(::add)
        if (rules.any { it.unit != null }) add(Cause.Time)
        limit?.let { CAUSES[it.by]?.let(::add) }
        if (fromLibrary || rules.any { it.field == Field.added }) add(Cause.Library)
    }

    /** Things that happen on the server, as bits. Their values are stored. */
    enum class Cause(val bit: Int) { Plays(1), Favorites(2), Ratings(4), Library(8), Time(16) }

    private enum class Type(vararg val operators: String) {
        Text("contains", "notContains", "is", "isNot", "startsWith", "endsWith"),
        Number("is", "isNot", "greaterThan", "lessThan", "between"),
        Day("is", "isNot", "after", "before", "between", "inLast", "notInLast"),
        Flag("is"),
        Playlist("is", "isNot"),
    }

    @Suppress("EnumEntryName") // As they are in the JSON.
    private enum class Field(val type: Type, val cause: Cause? = null) {
        title(Type.Text), artist(Type.Text), album(Type.Text), albumArtist(Type.Text), composer(Type.Text), genre(Type.Text), comment(Type.Text), kind(Type.Text),
        year(Type.Number), duration(Type.Number), plays(Type.Number, Cause.Plays), rating(Type.Number, Cause.Ratings),
        bpm(Type.Number), bitRate(Type.Number), sampleRate(Type.Number), track(Type.Number), disc(Type.Number),
        added(Type.Day), lastPlayed(Type.Day, Cause.Plays),
        favorite(Type.Flag, Cause.Favorites), compilation(Type.Flag), lossless(Type.Flag), atmos(Type.Flag),
        playlist(Type.Playlist),
    }

    /**
     * The songs of [all] that fit, in the order the list has them. [current] are the songs it holds now: one that chooses
     * at random keeps those that still fit and only fills up, or it would be another list on every device each time.
     */
    fun choose(all: List<SmartSong>, facts: SmartFacts, current: List<String>, now: Long = System.currentTimeMillis(), random: Random = Random): List<SmartSong> {
        val fits = Tests(facts, now).of(top)
        val fitting = all.filter(fits)
        if (limit == null) return fitting.sortedBy { it.place }.take(MOST_SONGS)
        if (limit.by != "random") return fitting.sortedWith(order(limit.by, facts)).upTo(limit, passOver = false)
        val byId = fitting.associateBy { it.id }
        val staying = current.distinct().mapNotNull(byId::get)
        val taken = staying.mapTo(HashSet()) { it.id }
        return (staying + fitting.filter { it.id !in taken }.shuffled(random)).upTo(limit, passOver = true)
    }

    /** As many from the start as there is room for. [passOver] goes on behind one that is too long, where the order says nothing. */
    private fun List<SmartSong>.upTo(limit: Limit, passOver: Boolean): List<SmartSong> {
        val chosen = ArrayList<SmartSong>()
        var room = limit.most
        for (song in this) {
            val takes = when (limit.unit) { "songs" -> 1L; "minutes", "hours" -> song.seconds.toLong(); else -> song.size }
            if (takes > room) { if (passOver) continue else break }
            chosen += song; room -= takes
            if (room == 0L || chosen.size == MOST_SONGS) break
        }
        return chosen
    }

    private fun order(by: String, facts: SmartFacts): Comparator<SmartSong> {
        val folded = HashMap<String, String>()
        fun name(of: (SmartSong) -> String?) = compareBy<SmartSong> { song -> folded.getOrPut(of(song).orEmpty()) { fold(of(song).orEmpty()) } }
        val first: Comparator<SmartSong> = when (by) {
            "title" -> name { it.title }
            "album" -> name { it.album }
            "genre" -> name { facts.genres[it.id]?.firstOrNull() }
            "highestRating" -> compareByDescending { it.rating }
            "lowestRating" -> compareBy { it.rating }
            "mostPlayed" -> compareByDescending<SmartSong> { it.plays }.thenByDescending { it.lastPlayed ?: 0 }
            "leastPlayed" -> compareBy<SmartSong> { it.plays }.thenBy { it.lastPlayed ?: 0 }
            "mostRecentlyPlayed" -> compareByDescending { it.lastPlayed ?: 0 }
            "leastRecentlyPlayed" -> compareBy { it.lastPlayed ?: 0 }
            "mostRecentlyAdded" -> compareByDescending { it.added }
            "leastRecentlyAdded" -> compareBy { it.added }
            "mostPopular" -> compareByDescending { facts.listeners[it.id] ?: 0 }
            else -> compareBy { 0 } // By artist, which is how they stand anyway.
        }
        return first.thenBy { it.place }
    }

    private inner class Tests(private val facts: SmartFacts, now: Long) {
        private val moment = Instant.ofEpochMilli(now).atZone(zone)
        private val folded = HashMap<String, String>()
        private fun folded(text: String) = folded.getOrPut(text) { fold(text) }
        private fun start(day: Long): Long = LocalDate.ofEpochDay(day).atStartOfDay(zone).toInstant().toEpochMilli()

        fun of(condition: Condition): (SmartSong) -> Boolean = when (condition) {
            is Group -> { val tests = condition.conditions.map(::of); if (condition.all) { song -> tests.all { it(song) } } else { song -> tests.any { it(song) } } }
            is Rule -> of(condition)
        }

        private fun of(rule: Rule): (SmartSong) -> Boolean = when (rule.field.type) {
            Type.Text -> text(rule, texts(rule.field))
            Type.Number -> { val value = number(rule.field); val fits = inside(rule); { song -> fits(value(song)?.toLong()) } }
            Type.Day -> { val value = day(rule.field); val fits = days(rule); { song -> fits(value(song)) } }
            Type.Flag -> { val value = flag(rule.field); { song -> value(song) == (rule.low == 1L) } }
            Type.Playlist -> {
                val songs = facts.playlist(rule.text)
                // Of a playlist that is gone nothing is known, not even what isn't in it.
                if (songs == null) { _ -> false } else { song -> (song.id in songs) == (rule.operator == "is") }
            }
        }

        private fun texts(field: Field): (SmartSong) -> List<String> = when (field) {
            Field.title -> { song -> listOf(song.title) }
            Field.album -> { song -> listOf(song.album) }
            Field.kind -> { song -> listOf(song.kind) }
            Field.comment -> { song -> listOfNotNull(song.comment) }
            Field.genre -> facts.genres.let { all -> { song -> all[song.id].orEmpty() } }
            else -> facts.credits(when (field) { Field.albumArtist -> "albumartist"; Field.composer -> "composer"; else -> "artist" }).let { all -> { song -> all[song.id].orEmpty() } }
        }

        /** Any of several artists or genres is enough, and none of them may be what is ruled out. */
        private fun text(rule: Rule, texts: (SmartSong) -> List<String>): (SmartSong) -> Boolean {
            val wanted = fold(rule.text)
            val fits: (String) -> Boolean = when (rule.operator) {
                "contains", "notContains" -> { text -> wanted in text }
                "startsWith" -> { text -> text.startsWith(wanted) }
                "endsWith" -> { text -> text.endsWith(wanted) }
                else -> { text -> text == wanted }
            }
            val negative = rule.operator == "notContains" || rule.operator == "isNot"
            return { song -> texts(song).map(::folded).ifEmpty { listOf("") }.any(fits) != negative }
        }

        private fun number(field: Field): (SmartSong) -> Int? = when (field) {
            Field.year -> SmartSong::year
            Field.duration -> SmartSong::seconds
            Field.plays -> SmartSong::plays
            Field.rating -> SmartSong::rating
            Field.bpm -> SmartSong::bpm
            Field.bitRate -> SmartSong::bitRate
            Field.sampleRate -> SmartSong::sampleRate
            Field.track -> SmartSong::track
            else -> SmartSong::disc
        }

        /** What isn't known is only known not to be something. */
        private fun inside(rule: Rule): (Long?) -> Boolean = when (rule.operator) {
            "is" -> { value -> value == rule.low }
            "isNot" -> { value -> value != rule.low }
            "greaterThan" -> { value -> value != null && value > rule.low }
            "lessThan" -> { value -> value != null && value < rule.low }
            else -> { value -> value != null && value in rule.low..rule.high }
        }

        private fun day(field: Field): (SmartSong) -> Long? = if (field == Field.added) SmartSong::added else SmartSong::lastPlayed

        /** Days begin and end where the rules were made. A song that was never played was not played lately. */
        private fun days(rule: Rule): (Long?) -> Boolean {
            if (rule.unit != null) {
                val since = moment.minus(rule.low, rule.unit).toInstant().toEpochMilli()
                return if (rule.operator == "inLast") { at -> at != null && at >= since } else { at -> at == null || at < since }
            }
            val from = start(rule.low); val until = start(rule.high + 1)
            return when (rule.operator) {
                "isNot" -> { at -> at == null || at !in from until until }
                "after" -> { at -> at != null && at >= until }
                "before" -> { at -> at != null && at < from }
                else -> { at -> at != null && at in from until until }
            }
        }

        private fun flag(field: Field): (SmartSong) -> Boolean = when (field) {
            Field.favorite -> SmartSong::favorite
            Field.compilation -> SmartSong::compilation
            Field.lossless -> SmartSong::lossless
            else -> facts.atmos.let { all -> { song -> song.id in all } }
        }
    }

    companion object {
        private const val MOST_SONGS = 10_000
        private const val MOST_RULES = 100
        private const val DEEPEST = 5
        private const val LONGEST_TEXT = 500
        private val UNITS = mapOf("days" to ChronoUnit.DAYS, "weeks" to ChronoUnit.WEEKS, "months" to ChronoUnit.MONTHS)
        /** How much each unit of a limit is, in what [upTo] counts. */
        private val LIMITS = mapOf("songs" to 1L, "minutes" to 60L, "hours" to 3_600L, "megabytes" to 1_000_000L, "gigabytes" to 1_000_000_000L)
        /** What a list can be chosen by, and what that hangs on. */
        private val CAUSES: Map<String, Cause?> = mapOf(
            "random" to null, "title" to null, "artist" to null, "album" to null, "genre" to null, "mostPopular" to null,
            "highestRating" to Cause.Ratings, "lowestRating" to Cause.Ratings, "mostPlayed" to Cause.Plays, "leastPlayed" to Cause.Plays,
            "mostRecentlyPlayed" to Cause.Plays, "leastRecentlyPlayed" to Cause.Plays, "mostRecentlyAdded" to Cause.Library, "leastRecentlyAdded" to Cause.Library,
        )

        fun read(text: String): SmartRules = read(runCatching { Json.parseToJsonElement(text) as JsonObject }.getOrElse { wrong("rules is not a JSON object") })

        fun read(json: JsonObject): SmartRules {
            json.only("from", "match", "rules", "limit", "live", "zone")
            val top = group(json, 1)
            if (count(top) > MOST_RULES) wrong("There are at most $MOST_RULES rules")
            val limit = json["limit"]?.takeIf { it != JsonNull }?.let { limit(it as? JsonObject ?: wrong("limit is an object")) }
            if (top.conditions.isEmpty() && limit == null) wrong("Rules or a limit are needed")
            val zone = json.word("zone")?.let { name -> runCatching { ZoneId.of(name) }.getOrElse { wrong("$name is not a time zone") } } ?: ZoneId.of("UTC")
            return SmartRules(json, json.choice("from", "library", "server") == "library", top, limit, json.flag("live") ?: true, zone)
        }

        private fun count(group: Group): Int = group.conditions.sumOf { if (it is Group) 1 + count(it) else 1 }

        private fun group(json: JsonObject, depth: Int): Group {
            if (depth > DEEPEST) wrong("Groups of rules go at most $DEEPEST deep")
            val rules = json["rules"]?.let { it as? JsonArray ?: wrong("rules is a list") }.orEmpty().map { it as? JsonObject ?: wrong("A rule is an object") }
            return Group(json.choice("match", "all", "any") == "all", rules.map { rule ->
                if ("rules" !in rule) rule(rule)
                else { rule.only("match", "rules"); group(rule, depth + 1).also { if (it.conditions.isEmpty()) wrong("A group needs rules") } }
            })
        }

        private fun rule(json: JsonObject): Rule {
            json.only("field", "operator", "value", "to", "unit")
            val name = json.word("field") ?: wrong("A rule needs a field")
            val field = Field.entries.firstOrNull { it.name == name } ?: wrong("There is no field $name")
            val operator = json.word("operator") ?: wrong("$name needs an operator")
            if (operator !in field.type.operators) wrong("$name can't be used with $operator")
            val recent = operator == "inLast" || operator == "notInLast"
            if ("to" in json != (operator == "between")) wrong("to belongs to between, and only there")
            if ("unit" in json != recent) wrong("unit belongs to inLast and notInLast, and only there")
            fun rule(text: String = "", low: Long = 0, high: Long = low, unit: ChronoUnit? = null) = Rule(field, operator, text, low, high, unit)
            fun day(key: String) = json.word(key)?.let { runCatching { LocalDate.parse(it).toEpochDay() }.getOrNull() } ?: wrong("$name needs days such as 2026-12-24")
            fun number(key: String) = (json[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it in 0..Int.MAX_VALUE.toLong() } ?: wrong("$name needs a whole number")
            return when (field.type) {
                Type.Text -> {
                    val text = json.word("value") ?: wrong("$name needs a text")
                    if (text.length > LONGEST_TEXT || text.isBlank() && operator !in setOf("is", "isNot")) wrong("$name needs a text of 1 to $LONGEST_TEXT characters")
                    rule(text)
                }
                Type.Number -> if (operator == "between") between(number("value"), number("to")).let { rule(low = it.first, high = it.last) } else rule(low = number("value"))
                Type.Day -> when {
                    recent -> rule(low = number("value").also { if (it !in 1..10_000) wrong("$name goes back 1 to 10000") }, unit = UNITS[json.word("unit")] ?: wrong("unit is one of ${UNITS.keys.joinToString()}"))
                    operator == "between" -> between(day("value"), day("to")).let { rule(low = it.first, high = it.last) }
                    else -> rule(low = day("value"))
                }
                Type.Flag -> rule(low = if (json.flag("value") ?: wrong("$name is true or false")) 1 else 0)
                Type.Playlist -> rule(json.word("value")?.takeIf { it.isNotEmpty() && it.length <= LONGEST_TEXT } ?: wrong("$name needs an id"))
            }
        }

        private fun between(low: Long, high: Long) = if (low <= high) low..high else high..low

        private fun limit(json: JsonObject): Limit {
            json.only("count", "unit", "by")
            val count = (json["count"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it in 1..1_000_000 } ?: wrong("count is a whole number from 1")
            val unit = json.word("unit") ?: "songs"
            val by = json.word("by") ?: "random"
            if (by !in CAUSES) wrong("by is one of ${CAUSES.keys.joinToString()}")
            return Limit(count * (LIMITS[unit] ?: wrong("unit is one of ${LIMITS.keys.joinToString()}")), unit, by)
        }

        private fun wrong(what: String): Nothing = throw ApiProblem(400, "invalid-request", what)
        private fun JsonObject.only(vararg names: String) { (keys - names.toSet()).firstOrNull()?.let { wrong("There is no $it here") } }
        private fun JsonObject.word(name: String): String? = get(name)?.takeIf { it != JsonNull }?.let { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content ?: wrong("$name is text") }
        private fun JsonObject.flag(name: String): Boolean? = get(name)?.takeIf { it != JsonNull }?.let { (it as? JsonPrimitive)?.takeIf { value -> !value.isString }?.booleanOrNull ?: wrong("$name is true or false") }
        private fun JsonObject.choice(name: String, vararg of: String): String = (word(name) ?: of.first()).also { if (it !in of) wrong("$name is ${of.joinToString(" or ")}") }

        /** What a file is, in the word people know it by. */
        fun kind(codec: String?, suffix: String): String = when {
            codec == null -> suffix
            codec.startsWith("pcm_") -> suffix
            codec == "wavpack" -> "WavPack"
            else -> codec
        }.let { if (it == "WavPack") it else it.uppercase(Locale.ROOT) }
    }
}
