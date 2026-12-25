package com.legitimateapps.dulcet.core

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The last few answers of a calculation that depends on its [Key] alone. A player asks whether it may
 * still read before every read, and at a song's start it reads a byte at a time: the addresses in that
 * question are the same each time, and taking one apart costs more than the read.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class Remembered<Key : Any, Answer : Any>(private val limit: Int = 16) {
    private val answers = AtomicReference<Map<Key, Answer>>(emptyMap())

    /** What [calculate] answers for [key]; a null answer or a failure is calculated again each time. */
    fun answer(key: Key, calculate: (Key) -> Answer?): Answer? {
        val known = answers.load()
        known[key]?.let { return it }
        // Two threads may both calculate; one of the answers, which are equal, is then forgotten.
        return calculate(key)?.also { answers.store((if (known.size < limit) known else emptyMap()) + (key to it)) }
    }
}
