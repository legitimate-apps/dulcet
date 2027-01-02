package com.legitimateapps.dulcet

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SongLinkTest {
    @Test fun collectionsTravelOnlyInTheFragment() {
        val group = "8f3471b5-7e6a-48da-86a9-c1c07a0f47ae"
        val album = assertNotNull(SongLink.collection(SongLink.Kind.Album, "A+B", "a/3", 8, listOf("One", "Two"), 2020, group))
        val list = assertNotNull(SongLink.collection(SongLink.Kind.Playlist, "A&B", "p", 0, owner = "The DJ"))
        val web = "https://getdulcet.com/song/#v=2&k="
        assertEquals(web + "album&t=A%2BB&a=One&a=Two&y=2020&n=8&i=a%2F3&m=" + group, album.url(false))
        assertEquals(web + "playlist&t=A%26B&o=The%20DJ&n=0&i=p", list.url(false))
        for (link in listOf(album, list)) assertEquals(link, SongLink.read(link.url(true)))
        assertNull(SongLink.read(web + "playlist&t=A"))
    }

    @Test fun aSongComesBackAsItWasSent() {
        val sent = assertNotNull(SongLink.of("Rock & Roll + 100% #1?", listOf("Beyoncé", "Sigur Rós"), "愛 = 🎵",
            215, "tr-9/ä b", "8F3471B5-7E6A-48DA-86A9-C1C07A0F47AE"))
        val fragment = "#v=1&t=Rock%20%26%20Roll%20%2B%20100%25%20%231%3F&a=Beyonc%C3%A9&a=Sigur%20R%C3%B3s" +
            "&l=%E6%84%9B%20%3D%20%F0%9F%8E%B5&d=215&i=tr-9%2F%C3%A4%20b&m=8f3471b5-7e6a-48da-86a9-c1c07a0f47ae"
        val web = "https://getdulcet.com/song/"
        assertEquals(web + fragment, sent.url(false))
        assertEquals(web + fragment + "&x=dev", sent.url(true))
        for (url in listOf(sent.url(false), sent.url(true), "dulcet://song/$fragment", "dulcet-dev://song/$fragment"))
            assertEquals(sent, SongLink.read(url))

        val long = assertNotNull(SongLink.of("🎵".repeat(900), emptyList()))
        assertEquals("🎵".repeat(200), long.title)
        assertEquals(long, SongLink.read(long.url(false)))
        val text = "x".repeat(900)
        assertEquals(SongLink.of("gnos two", listOf("x".repeat(200))),
            SongLink.read("$web#v=1&t=%E2%80%AEgnos%0A%00two&a=$text&d=-5&i=$text&m=nonsense&a=%FF"))
        for (address in listOf("http://getdulcet.com/song/", "https://getdulcet.com.example.org/song/",
            "https://me@getdulcet.com/song/", "https://getdulcet.com:444/song/", "https://getdulcet.com/support/",
            "dulcet://play/", "other://song/")) assertNull(SongLink.read("$address#v=1&t=A"))
        for (suffix in listOf("?v=1&t=A", "#v=2&t=A", "#v=1", "#v=1&t=%20%0A", "#v=1&t=" + text.repeat(10)))
            assertNull(SongLink.read(web + suffix))
    }
}
