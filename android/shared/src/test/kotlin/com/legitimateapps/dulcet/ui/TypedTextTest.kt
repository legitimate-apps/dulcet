package com.legitimateapps.dulcet.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class TypedTextTest {
    @Test fun whatIsTypedOutrunsItsOwnEchoes() {
        val field = TypedText("")
        field.type("h")
        field.arrived("") // what the field began with, late on a slow phone
        assertEquals("h", field.text)
        field.type("ht")
        field.arrived("h")
        field.type("htt")
        assertEquals("htt", field.text)
        field.arrived("htt")
        field.arrived("https://music.example") // a saved address taken over
        assertEquals("https://music.example", field.text)
        field.arrived("")
        assertEquals("", field.text)
    }
}
