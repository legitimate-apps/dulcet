package com.legitimateapps.dulcet.join

import com.legitimateapps.dulcet.core.AndroidOwnDevice
import kotlin.test.Test
import kotlin.test.assertEquals

class NewDevicesTest {
    private fun iPhone(id: String, by: String?) = AndroidOwnDevice(id, "iPhone", "phone", "Pixel", null, null, isThisOne = id == "me", letInById = by)

    @Test
    fun whatWasLetInHereIsKnownByWhoSaidYesAndNotByItsName() {
        val all = listOf(iPhone("me", null), iPhone("elsewhere", "other"), iPhone("here", "me"), iPhone("before", "session"), iPhone("old", null))
        assertEquals(listOf("elsewhere", "old"), unknown(all, emptySet(), setOf("session")).map { it.id })
        assertEquals(emptyList(), unknown(all, null), "The first look asks about nobody")
    }
}
