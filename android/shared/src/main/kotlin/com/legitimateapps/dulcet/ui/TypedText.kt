package com.legitimateapps.dulcet.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue

/** A text field's own text, for a [value] that lives outside the page. */
public class TypedText internal constructor(value: String) {
    public var text: String by mutableStateOf(value)
        private set
    /** Handed up and not seen coming back yet. */
    private val underway = ArrayDeque<String>()
    private var outside = value
    internal var send: (String) -> Unit = {}

    public fun type(next: String) {
        if (next == text) return
        text = next
        underway.addLast(next)
        send(next)
    }

    internal fun arrived(value: String) {
        // The text the field began with arrives as well, and on a slow phone only after the first letters.
        if (value == outside) return
        outside = value
        val own = underway.lastIndexOf(value)
        if (own >= 0) repeat(own + 1) { underway.removeFirst() }
        else { underway.clear(); text = value }
    }
}

/**
 * What is typed shows at once. A field that takes its text from a StateFlow gets it back a frame or more later; on a
 * slow phone the next letter then lands in the older text, and quickly typed letters are lost or swapped. A [value]
 * this field didn't send (a cleared query, a saved address) still replaces the text.
 */
@Composable
public fun rememberTypedText(value: String, onChange: (String) -> Unit): TypedText {
    val typed = remember { TypedText(value) }
    val send by rememberUpdatedState(onChange)
    typed.send = { send(it) }
    LaunchedEffect(value) { typed.arrived(value) }
    return typed
}
