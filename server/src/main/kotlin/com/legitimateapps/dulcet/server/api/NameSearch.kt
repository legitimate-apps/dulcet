package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.fold
import org.sqlite.Function

private fun caseFold(value: String) = fold(value).replace("ß", "ss").replace('ς', 'σ')

// Keep identity, ordering and exact credit comparisons on their original fold.
private fun nameSearchKey(value: String): String {
    val folded = caseFold(value.replace("´", ""))
    val key = buildString(folded.length) {
        fun space() {
            if (isNotEmpty() && last() != ' ') append(' ')
        }
        folded.forEachIndexed { index, c ->
            when {
                c in "'’‘‛ʼʻ`′." -> Unit
                c.isLetterOrDigit() -> append(c)
                c == '&' -> {
                    space()
                    append("and ")
                }
                c == '$' && (folded.getOrNull(index - 1)?.isLetter() == true ||
                    folded.getOrNull(index + 1)?.isLetter() == true) -> append('s')
                c == '!' && folded.getOrNull(index - 1)?.isLetter() == true &&
                    folded.getOrNull(index + 1)?.isLetter() == true -> append('i')
                else -> space()
            }
        }
    }.trimEnd()
    return key.ifEmpty { caseFold(value) }
}

/**
 * The single catalog connection owns this disposable projection. Warm at startup or on first use,
 * then keep it transactional with scans. Never rewrite the identity keys or journal.
 * Fold fields separately so punctuation-only names survive alongside ordinary credits.
 */
private val fields = mapOf(
    "artist" to listOf("name"),
    "album" to listOf("name", "album_artist"),
    "track" to listOf("title", "album", "artist", "album_artist"),
)

internal fun Db.Session.prepareNameSearch() {
    if (long("SELECT count(*) FROM sqlite_temp_master WHERE name='names_track'") != 0L) return
    Function.create(connection, "name_key", object : Function() {
        override fun xFunc() {
            val raw = value_text(0).orEmpty()
            val key = nameSearchKey(raw)
            // Join inside a name only, never across a title/credit boundary.
            result(if ('-' in raw || '/' in raw) key + " " + key.replace(" ", "") else key)
        }
    })
    for ((table, columns) in fields) {
        fun keys(prefix: String) = columns.joinToString(" || ' ' || ") { "name_key($prefix$it)" }
        execute("CREATE TEMP TABLE names_$table (id TEXT PRIMARY KEY, words TEXT)")
        execute("INSERT INTO names_$table SELECT id, ${keys("")} FROM $table")
        for (event in listOf("INSERT", "UPDATE", "DELETE")) {
            val remove = if (event == "INSERT") "" else "DELETE FROM names_$table WHERE id=old.id;"
            val add = if (event == "DELETE") "" else """
                INSERT OR REPLACE INTO names_$table VALUES (new.id, ${keys("new.")});"""
            val action = if (event == "UPDATE") "UPDATE OF id, ${columns.joinToString()}" else event
            execute("CREATE TEMP TRIGGER names_${table}_$event AFTER $action ON main.$table BEGIN $remove $add END")
        }
    }
}

internal fun nameWords(raw: String) = nameSearchKey(raw).split(' ').filter(String::isNotEmpty)

internal fun nameClause(table: String, alias: String, words: List<String>): Pair<String, List<Any?>> {
    if (words.isEmpty()) return "1=1" to emptyList()
    val matches = words.joinToString(" AND ") { "instr(words, ?) > 0" }
    return "$alias.id IN (SELECT id FROM names_$table WHERE $matches)" to words
}

// Checkpoint restore replaces main without firing the catalog triggers.
internal fun Db.Session.resetNameSearch() {
    for (table in fields.keys) {
        for (event in listOf("INSERT", "UPDATE", "DELETE")) {
            execute("DROP TRIGGER IF EXISTS temp.names_${table}_$event")
        }
        execute("DROP TABLE IF EXISTS temp.names_$table")
    }
}
