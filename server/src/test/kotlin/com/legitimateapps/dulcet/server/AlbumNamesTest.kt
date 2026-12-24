package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.discover.SongTitles
import kotlin.test.*

/** What counts as the same album decides whether the server says it has one, and which one is fetched. */
class AlbumNamesTest {
    @Test fun editionsAreOneAlbumAndOtherAlbumsAreNot() {
        for ((a, b) in listOf("Abbey Road" to "Abbey Road (Remastered 2009)", "Abbey Road" to "Abbey Road (Super Deluxe Edition)", "Abbey Road" to "Abbey Road (2019 Mix)", "Pinkerton" to "Pinkerton - Deluxe Edition", "Nevermind" to "Nevermind (30th Anniversary Super Deluxe)",
            "Kind of Blue" to "Kind Of Blue (Legacy Edition)", "Homogénic" to "homogenic", "Don’t Stop" to "Dont Stop", "Rock & Roll" to "Rock and Roll", "Espresso - Single" to "Espresso", "Stay (feat. Mikky Ekko)" to "Stay", "The Wall" to "Wall", "Mind State" to "Mindstate", "★" to "★"))
            assertEquals(SongTitles.album(a), SongTitles.album(b), "$a = $b")
        for ((a, b) in listOf("1989" to "1989 (Taylor's Version)", "Weezer (Blue Album)" to "Weezer (Green Album)", "Alive" to "Alive (Live)", "Random Access Memories" to "Random Access Memories (Drumless Edition)", "Espresso" to "Espresso (Working Late Remixes)", "Abbey Road" to "Abbey Road - A Tribute To The Beatles", "+" to "÷"))
            assertNotEquals(SongTitles.album(a), SongTitles.album(b), "$a / $b")
        for ((a, b) in listOf("Beyoncé" to "Beyonce", "The Beatles" to "Beatles", "JAY-Z & Kanye West" to "Kanye West", "Daft Punk feat. Pharrell" to "Daft Punk", "Simon & Garfunkel" to "Simon and Garfunkel", "AC/DC" to "AC/DC")) assertTrue(SongTitles.sameArtist(a, b), "$a = $b")
        assertFalse(SongTitles.sameArtist("Queen", "Queens of the Stone Age"))
    }
}
