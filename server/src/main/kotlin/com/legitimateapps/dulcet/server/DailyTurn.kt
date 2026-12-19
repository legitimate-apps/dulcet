package com.legitimateapps.dulcet.server

import java.time.LocalDate
import kotlin.math.ln
import kotlin.random.Random

/**
 * The order of a shelf that changes daily: the same all day, unrelated the next. An item's place
 * comes from the day and its own id, so an item that joins or leaves the pool during the day does
 * not reshuffle the others. A radio station takes the same turn from its session instead of the day.
 */
class DailyTurn(private val seed: Long) {
    constructor(day: LocalDate) : this(day.toEpochDay() * 1_000_003)

    /** Items in this turn's order. One of twice the [weight] is twice as likely to come before another, so strong picks turn up more often and weak ones still have their turn. */
    fun <T> order(items: List<T>, id: (T) -> String, weight: (T) -> Double = { 1.0 }): List<T> =
        items.map { item ->
            val chance = Random(seed + id(item).hashCode()).nextDouble()
            Triple(-ln(1.0 - chance) / weight(item), id(item), item)
        }.sortedWith(compareBy({ it.first }, { it.second })).map { it.third }

    companion object {
        /**
         * The first [size] of [items], at most [most] from one [group] and one of each [same], with no two
         * of a group side by side while another can go between them. When that leaves the shelf short the
         * items passed over fill it, after the rest and copies last. Reads no further than it needs to.
         */
        fun <T> spread(items: Sequence<T>, size: Int, most: Int, group: (T) -> Any, same: (T) -> Any = { it as Any }): List<T> {
            val taken = HashMap<Any, Int>()
            val seen = HashSet<Any>()
            val first = ArrayList<T>()
            val over = ArrayList<T>()
            val copies = ArrayList<T>()
            for (item in items) {
                if (first.size == size) break
                when {
                    !seen.add(same(item)) -> copies.add(item)
                    taken.merge(group(item), 1, Int::plus)!! > most -> over.add(item)
                    else -> first.add(item)
                }
            }
            return listOf(first, over, copies).fold(emptyList()) { shelf, next ->
                shelf + apart(next.take(size - shelf.size), shelf.lastOrNull()?.let(group), group)
            }
        }

        /** [items] with those of one group apart as far as their numbers allow, otherwise in the order given. */
        private fun <T> apart(items: List<T>, before: Any?, group: (T) -> Any): List<T> {
            val rest = items.toMutableList()
            val left = items.groupingBy(group).eachCount().toMutableMap()
            var last = before
            return buildList {
                while (rest.isNotEmpty()) {
                    // A group with more than half of what is left has to go now, or its items meet at the end.
                    val due = left.entries.firstOrNull { it.value * 2 > rest.size && it.key != last }?.key
                    val next = rest.indexOfFirst { if (due != null) group(it) == due else group(it) != last }.coerceAtLeast(0)
                    val item = rest.removeAt(next)
                    last = group(item)
                    left[last!!] = left.getValue(last!!) - 1
                    add(item)
                }
            }
        }
    }
}
