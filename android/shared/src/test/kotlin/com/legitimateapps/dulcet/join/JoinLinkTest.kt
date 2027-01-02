package com.legitimateapps.dulcet.join

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JoinLinkTest {
    @Test fun aCodeOrAServerAndNothingElse() {
        val code = "https://getdulcet.com/join/#q1.AbC-_9"
        for (same in listOf(code, "https://getdulcet.com/join#q1.AbC-_9", "dulcet://join/#q1.AbC-_9", "dulcet-dev://join#q1.AbC-_9")) {
            assertEquals(JoinLink.NewDevice(code), JoinLink.read(same), same)
        }
        assertEquals(JoinLink.NewDevice(null), JoinLink.read("dulcet://join/"))
        assertEquals(JoinLink.Server("nas:4533"), JoinLink.read("dulcet://server/#u=http%3A%2F%2Fnas%3A4533"), "Encrypted first, and asked before going on without")
        assertEquals(JoinLink.Server("https://music.example.com"), JoinLink.read("dulcet://server/#u=https%3A%2F%2Fmusic.example.com%2F"))
        for (same in listOf("dulcet://services/#s=7c3262bc-01", "dulcet-dev://services#s=7c3262bc-01", "https://getdulcet.com/services/#s=7c3262bc-01")) {
            assertEquals(JoinLink.Services("7c3262bc-01"), JoinLink.read(same), same)
        }
        assertEquals(JoinLink.Services("home", "42", "A+B & C"), JoinLink.read("dulcet://services/#s=home&person=42&personName=A%2BB%20%26%20C"))
        assertNull(JoinLink.read("dulcet://services/#s=home&person=&personName=A"))
        for (bare in listOf("dulcet://services/", "dulcet://services/#s=a%2Fb")) assertEquals(JoinLink.Services(null), JoinLink.read(bare), bare)
        for (other in listOf(null, "", "https://getdulcet.com.example.org/join/#q1.A", "http://getdulcet.com/join/#q1.A", "https://me@getdulcet.com/join/#q1.A",
            "https://getdulcet.com/song/#v=1", "https://getdulcet.com/server/#u=http%3A%2F%2Fnas", "dulcet://server/#u=nas", "dulcet://server/#u=javascript%3A1",
            "dulcet://server/#u=http%3A%2F%2Fme%3Ame%40nas", "dulcet://server/#u=http%3A%2F%2Fn%C3%A4s", "dulcet://server/#u=http%3A%2F%2Fnas%2F%3Fa",
            "dulcet://server/#u=%", "dulcet://server/")) assertNull(JoinLink.read(other), other)
    }

    @Test fun whichAddressesLeadHome() {
        for (home in listOf("nas:4533", "10.1.2.3", "box.home.arpa", "[fd00::1]:4533")) assertTrue(JoinLink.isAtHome(home), home)
        for (away in listOf("https://music.example.com", "192.0.2.7:4533", "10.example.com")) assertFalse(JoinLink.isAtHome(away), away)
        assertTrue(JoinLink.isSame("nas:4533", "http://NAS:4533/"))
        assertFalse(JoinLink.isSame("nas:4533", "http://nas"))
    }
}
