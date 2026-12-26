package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.auth.User
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import kotlin.test.*

/** dulcetRadio's stations over catalog rows written directly: paging, order, who may see what. */
class RadioStationsTest {
    private val december = java.time.LocalDate.parse("2026-12-19").atTime(12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    private fun mbid(n: Int) = "00000000-0000-4000-8000-%012d".format(n)

    private fun world(block: suspend HomeStorefrontTest.World.() -> Unit) = HomeStorefrontTest().world(block)

    /** Every song of [pages] pages of [size], following the session each reply hands back. */
    private fun HomeStorefrontTest.World.listen(user: User, id: String, session: String, pages: Int, size: Int = 25): List<String> {
        var pinned = session
        val heard = ArrayList<String>()
        repeat(pages) {
            val page = ctx.radio.station(user.id, id, null, pinned, heard.size, size, december)!!
            pinned = page.session
            heard += page.songs
        }
        return heard
    }

    private fun HomeStorefrontTest.World.rock(artists: Int, songs: Int = 8, folder: Int = 1, from: Int = 1) {
        for (n in from until from + artists) { artist("A$n", mbid(n)); album("R$n", "A$n", songs = songs, listeners = 100L * n, genre = "Rock", folder = folder) }
    }

    @Test fun `one session never repeats a song across pages until all have played, and another session plays another order`() = world {
        val alice = ctx.users.create("alice", "password", false)
        rock(12)
        ready()
        val all = (1..12).flatMap { a -> (1..8).map { "R$a/$it" } }.toSet()
        val one = listen(alice, "genre:rock", "first", pages = 4)
        assertEquals(100, one.size)
        assertEquals(all, one.take(96).toSet(), "the first 96 are every song once")
        assertEquals(96, one.take(96).distinct().size)
        // The same session asked again, in other page sizes, gives the same order.
        assertEquals(one, listen(alice, "genre:rock", "first", pages = 2, size = 50))
        val two = listen(alice, "genre:rock", "second", pages = 4)
        assertNotEquals(one.take(25), two.take(25))
        assertEquals(all, two.take(96).toSet())
    }

    @Test fun `of the songs somebody plays elsewhere only those in their own library are known by it, and a live take is not the song`() = world {
        val alice = ctx.users.create("alice", "password", false)
        ctx.db.write { execute("INSERT INTO music_folder(id,name,path) VALUES(2,'Private','/private')") }
        rock(2)
        rock(1, folder = 2, from = 9)
        ready()
        val titles = ctx.db.read { query("SELECT id,title FROM track") { it.string("id") to it.string("title") } }.toMap()
        ctx.db.write { execute("INSERT OR REPLACE INTO api_user_access(user_id,source_ids) VALUES(?,'[\"1\"]')", alice.id) }
        fun played(artist: String, title: String) = com.legitimateapps.dulcet.server.streaming.StreamingServices.Played(artist, title, 2.0)
        val held = ctx.radio.held(alice.id, listOf(
            played("a1 feat. Somebody", titles.getValue("R1/3") + " (Deluxe Edition)"), played("A2", titles.getValue("R2/1") + " (Live)"),
            played("A2", "Never Heard Here"), played("Nobody", titles.getValue("R1/1")), played("A9", titles.getValue("R9/1")),
        ))
        assertEquals(mapOf("R1/3" to 2.0), held)
    }

    @Test fun `a song of a station waved off after some seconds is a skip, and nothing else is`() = world {
        val alice = ctx.users.create("alice", "password", false)
        val skips = ctx.radioSkips
        skips.given(alice.id, "you", "one", 0, listOf("a", "b", "c", "d", "e", "f"))
        skips.given(alice.id, "you", "two", 0, listOf("x", "y"))
        /** Plays the songs one after another, each beginning so many seconds after the one before, and says what counted as waved off. */
        fun after(vararg songs: Pair<String, Int>, device: (Int) -> String = { "phone" }, heard: String? = null): Set<String> {
            var at = 1_000_000L
            ctx.db.write {
                execute("DELETE FROM radio_skip"); skips.started(this, alice.id, "phone", "-", 0)
                songs.forEachIndexed { i, (id, seconds) -> at += seconds * 1000L; if (i > 0 && songs[i - 1].first == heard) skips.heard(this, alice.id, listOf(heard)); skips.started(this, alice.id, device(i), id, at) }
            }
            return skips.of(alice.id, Long.MAX_VALUE).keys
        }
        assertEquals(setOf("a"), after("a" to 0, "a" to 10, "b" to 5), "an app says every few seconds that it still plays")
        assertEquals(setOf("c"), after("a" to 0, "b" to 1, "c" to 2, "d" to 9), "looking for one")
        assertEquals(emptySet(), after("a" to 0, "b" to 100), "paused, no line, or simply heard")
        assertEquals(emptySet(), after("a" to 0, "b" to 40, heard = "a"), "short, and counted as played")
        assertEquals(emptySet(), after("a" to 0, "d" to 10), "picked by hand")
        assertEquals(emptySet(), after("a" to 0, "album" to 10, "b" to 10), "something else")
        assertEquals(emptySet(), after("a" to 0, "x" to 10), "a new station")
        assertEquals(emptySet(), after("a" to 0, "b" to 10, device = { if (it == 0) "phone" else "car" }), "another device")
        // An artist: not for one evening, not while they hear as many, and only for some weeks.
        val day = 86_400_000L
        assertEquals(1.0, RadioSkips.artist(listOf(100 * day, 100 * day + 1, 100 * day + 2), 0, 101 * day))
        assertEquals(0.5, RadioSkips.artist(listOf(100 * day, 103 * day), 0, 104 * day))
        assertEquals(1.0, RadioSkips.artist(listOf(100 * day, 103 * day), 1, 104 * day))
        assertEquals(1.0, RadioSkips.artist(listOf(100 * day, 103 * day), 0, 150 * day))
    }

    @Test fun `no two songs side by side are by one artist while others are left`() = world {
        val alice = ctx.users.create("alice", "password", false)
        rock(10)
        ready()
        for (session in listOf("a", "b", "c")) {
            val artists = listen(alice, "genre:rock", session, pages = 3).map { it.substringBefore('/') }
            assertTrue(artists.zipWithNext().none { (x, y) -> x == y }, "$session: $artists")
        }
    }

    @Test fun `an artist station opens on the artist, plays it about one song in three and the rest by others of its kind`() = world {
        val alice = ctx.users.create("alice", "password", false)
        rock(8, songs = 12)
        ready()
        val page = ctx.radio.station(alice.id, null, "ar-A3", "s", 0, 30, december)!!
        assertEquals("artist:ar-A3", page.id); assertEquals("A3", page.title)
        assertTrue(page.songs.first().startsWith("R3/"))
        val own = page.songs.count { it.startsWith("R3/") }
        assertTrue(own in 7..14, "$own of 30: ${page.songs}")
        assertEquals(page.songs, ctx.radio.station(alice.id, page.id, null, page.session, 0, 30, december)!!.songs, "the reply's id carries on the same station")
    }

    @Test fun `what follows an artist is by the likes of them, with their own between, from the folders the account may read`() = world {
        val alice = ctx.users.create("alice", "password", false)
        val bob = ctx.users.create("bob", "password", false)
        ctx.db.write { execute("INSERT INTO music_folder(id,name,path) VALUES(2,'Private','/private')") }
        rock(8, songs = 12)
        rock(3, folder = 2, from = 20)
        // Pop, and far better known, with a trace of rock: the genre alone would bring it all the time.
        artist("Pop", mbid(40)); album("Pop", "Pop", listeners = 1_000_000, genre = "Pop"); album("PopRock", "Pop", songs = 1, listeners = 10, genre = "Rock")
        ready()
        ctx.db.write { execute("INSERT OR REPLACE INTO api_user_access(user_id,source_ids) VALUES(?,'[\"1\"]')", bob.id) }
        val heard = "R3/1"
        assertEquals(emptyList(), ctx.radio.following(alice.id, mapOf("ar-A3" to 1.0), setOf(heard), 30), "nobody waits for the library to be read")
        listOf(alice, bob).forEach { ctx.radio.page(it.id, december) }
        fun after(user: User) = List(4) { ctx.radio.following(user.id, mapOf("ar-A3" to 1.0), setOf(heard), 30) }
        for (songs in after(alice)) {
            val artists = songs.map { it.substringBefore('/') }
            assertEquals(30, songs.toSet().size); assertFalse(heard in songs)
            assertNotEquals("R3", artists.first(), "it has just been heard"); assertTrue(artists.count { it == "R3" } in 7..11, "$artists")
            assertTrue(artists.zipWithNext().none { (x, y) -> x == y }, "$artists")
            assertTrue(artists.count { it.startsWith("Pop") } <= 5, "$artists")
        }
        fun private(ids: List<String>) = ids.filter { it.substringBefore('/') in setOf("R20", "R21", "R22") }
        assertTrue(private(after(alice).flatten()).isNotEmpty(), "control: alice hears the private folder")
        assertEquals(emptyList(), private(after(bob).flatten()))
        val similar = ctx.radio.similarArtists(bob.id, "ar-A3", 20)
        assertEquals("ar-A8", similar.first(), "as close as the others here, and the best known"); assertEquals("ar-Pop", similar.last()); assertTrue(similar.none { it.startsWith("ar-A2") && it != "ar-A2" }, "$similar")
    }

    @Test fun `Discovery goes on with the library for someone who has played nothing yet`() = world {
        val alice = ctx.users.create("alice", "password", false)
        rock(8, songs = 12)
        ready()
        assertEquals(50, listen(alice, "discovery", "s", pages = 2).toSet().size)
    }

    @Test fun `an artist is at home in the genre it is most of, whatever else its songs are tagged with`() {
        fun artist(vararg tags: String) = RadioLibrary.Artist("a", "A", null, tags.map { song -> RadioLibrary.Song("a", "a", 1.0, 2010, song.split(", "), false, 1.0, "") })
        fun RadioLibrary.Artist.of(genre: String) = atHome(RadioLibrary.Genre(genre, genre, emptyList()))
        val gaga = artist("pop, dance pop, electropop, synth pop, disco", "pop, dance pop, electronic, disco", "pop, dance pop, electropop, house")
        assertEquals(1.0, gaga.of("dance pop"), "a kind of pop, and no other kind is more hers")
        assertEquals(1.0, gaga.of("pop"))
        assertTrue(gaga.of("electronic") < 0.3 && gaga.of("rock") == 0.0)
        val monkeys = artist("indie rock, garage rock, rock, pop rock", "indie rock, rock", "alternative rock, rock")
        assertEquals(1.0, monkeys.of("rock"))
        assertTrue(monkeys.of("pop") < 0.4, "one pop rock song is rock before it is pop")
    }

    @Test fun `a genre is pictured by one of its artists or by a cover, and nobody is on the page twice`() = world {
        val alice = ctx.users.create("alice", "password", false)
        rock(30, songs = 12)
        ready()
        fun rock(): RadioStations.Tile {
            val page = ctx.radio.page(alice.id, december)
            val shown = page.filter { it.id != "yours" }.flatMap { it.stations }.mapNotNull { it.coverArt }
            assertEquals(shown.distinct(), shown)
            return page.single { it.id == "genres" }.stations.single { it.id == "genre:rock" }
        }
        assertNull(rock().artistId)
        assertTrue(rock().coverArt!!.startsWith("al-"), "no photo of anybody")
        ctx.catalog.artistImageVersion = { id, _ -> "p$id" }
        assertTrue(rock().coverArt!!.startsWith("ar-${rock().artistId}_p"))
        ctx.catalog.artistImageVersion = { _, _ -> "same" }
        assertNull(rock().artistId, "the one photo is on an artist's station already")
    }

    @Test fun `a hidden folder is in no station or tile for an account without it`() = world {
        val alice = ctx.users.create("alice", "password", false)
        val bob = ctx.users.create("bob", "password", false)
        ctx.db.write { execute("INSERT INTO music_folder(id,name,path) VALUES(2,'Private','/private')") }
        rock(6)
        rock(6, folder = 2, from = 20)
        ready()
        ctx.db.write { execute("INSERT OR REPLACE INTO api_user_access(user_id,source_ids) VALUES(?,'[\"1\"]')", bob.id) }
        fun hidden(songs: List<String>) = songs.filter { it.removePrefix("R").substringBefore('/').toInt() >= 20 }
        assertTrue(hidden(listen(alice, "genre:rock", "s", pages = 4)).isNotEmpty(), "control: alice hears the private folder")
        assertEquals(emptyList(), hidden(listen(bob, "genre:rock", "s", pages = 4)))
        assertEquals(emptyList(), hidden(listen(bob, "discovery", "s", pages = 2)))
        assertEquals(emptyList(), hidden(listen(bob, "artist:ar-A1", "s", pages = 4)))
        assertNull(ctx.radio.station(bob.id, null, "ar-A20", "s", 0, 25, december), "an artist only in the hidden folder")
        assertNotNull(ctx.radio.station(alice.id, null, "ar-A20", "s", 0, 25, december), "control")
        val tiles = ctx.radio.page(bob.id, december).flatMap { it.stations }
        assertTrue(tiles.none { it.artistId?.removePrefix("ar-A")?.toInt()?.let { n -> n >= 20 } == true }, tiles.map { it.id }.toString())
        assertTrue(ctx.radio.page(alice.id, december).flatMap { it.stations }.any { it.artistId == "ar-A20" }, "control: alice is offered the hidden artist")
    }

    @Test fun `another account's plays, stars and library change none of the caller's stations`() = world {
        val alice = ctx.users.create("alice", "password", false)
        val bob = ctx.users.create("bob", "password", false)
        rock(12)
        ready()
        fun bobs() = ctx.radio.page(bob.id, december).map { s -> s.id to s.stations.map { it.id } } to
            listOf("unheard", "genre:rock", "artist:ar-A1").map { listen(bob, it, "s", pages = 2) }
        val before = bobs()
        val alicesUnheard = listen(alice, "unheard", "s", pages = 2)
        for (n in 1..8) { annotate(alice, "song", "R12/$n", plays = 20); annotate(alice, "song", "R11/$n", starred = 1); add(alice, "song", "R10/$n") }
        add(alice, "album", "R9"); add(alice, "artist", "ar-A8")
        assertEquals(before, bobs())
        val after = listen(alice, "unheard", "s", pages = 2)
        assertNotEquals(alicesUnheard, after, "control: the same signals change alice's own Unheard")
        assertTrue(after.none { it.startsWith("R12/") || it.startsWith("R11/") || it.startsWith("R10/") }, after.toString())
        assertTrue("you" in ctx.radio.page(alice.id, december).first().stations.map { it.id }, "control: alice now has Your Station")
        assertTrue("you" !in ctx.radio.page(bob.id, december).first().stations.map { it.id })
    }

    @Test fun `a station from a small pool never runs out and plays every song once a round`() = world {
        val alice = ctx.users.create("alice", "password", false)
        artist("P1", mbid(1)); album("Polka 1", "P1", songs = 3, genre = "Polka")
        artist("P2", mbid(2)); album("Polka 2", "P2", songs = 3, genre = "Polka")
        rock(3)
        ready()
        annotate(alice, "song", "R1/1", plays = 2)
        val songs = listen(alice, "genre:polka", "s", pages = 3, size = 10)
        assertEquals(30, songs.size)
        val all = (1..2).flatMap { a -> (1..3).map { "Polka $a/$it" } }.toSet()
        songs.chunked(6).forEach { round -> assertEquals(all, round.toSet(), songs.toString()) }
        // Seven songs are left on the one album started, under the 25 a personal station needs.
        assertTrue("rest" !in ctx.radio.page(alice.id, december).first().stations.map { it.id })
    }

    @Test fun `songs heard on page one leave page two as it was`() = world {
        val alice = ctx.users.create("alice", "password", false)
        rock(12)
        ready()
        annotate(alice, "song", "R1/1", plays = 1)
        val first = ctx.radio.station(alice.id, "unheard", null, "s", 0, 25, december)!!
        assertEquals(first.songs, ctx.radio.station(alice.id, "unheard", null, "s", 0, 25, december + 4_000)!!.songs, "the first page asked for again by an app that got no answer")
        val untouched = ctx.radio.station(alice.id, "unheard", null, first.session, 25, 25, december + 60_000)!!.songs
        // The first page is played through: each song's count and time move on, as a scrobble does.
        ctx.db.write { for (id in first.songs) execute("INSERT OR REPLACE INTO annotation(user_id,item_type,item_id,play_count,played) VALUES(?,'song',?,1,?)", alice.id, id, december + 30_000) }
        val next = ctx.radio.station(alice.id, "unheard", null, first.session, 25, 25, december + 60_000)!!
        assertEquals(untouched, next.songs)
        assertTrue(next.songs.none { it in first.songs })
        assertTrue(ctx.radio.station(alice.id, "unheard", null, "fresh", 0, 50, december + 600_000)!!.songs.none { it in first.songs }, "control: a new session leaves them out")
    }

    @Test fun `a decade goes by when the album first came out, and a collection or undated reissue gives none`() = world {
        val alice = ctx.users.create("alice", "password", false)
        artist("A", mbid(1))
        album("Remastered", "A", songs = 120, date = "2014-01-01", genre = "Rock")
        album("Greatest Hits", "A", songs = 120, date = "2019-01-01", titles = { "Hit $it" })
        album("Twentieth Anniversary Edition", "A", songs = 120, date = "2024-01-01", titles = { "Bonus $it" })
        album("Plain", "A", songs = 120, date = "2001-05-05", titles = { "Plain $it" })
        ctx.db.write {
            execute("UPDATE album SET mbz_album_id=? WHERE id='Remastered'", mbid(50))
            execute("INSERT INTO album_first_release(mbz_album_id,released,compilation) VALUES(?,'1994-03-01',0)", mbid(50))
            execute("UPDATE album SET compilation=1 WHERE id='Greatest Hits'")
        }
        ready()
        val decades = ctx.radio.page(alice.id, december).single { it.id == "decades" }.stations.map { it.id }
        assertEquals(listOf("decade:2000", "decade:1990"), decades)
        assertTrue(listen(alice, "decade:1990", "s", pages = 2).all { it.startsWith("Remastered/") })
    }

    @Test fun `an unknown station is error 70`() = testApplication {
        world {
            ctx.users.create("alice", "password", false)
            rock(3)
            ready()
            application { dulcetModule(ctx) }
            for (id in listOf("nope", "genre:nope", "decade:1850", "artist:ar-nobody")) {
                val reply = client.rest("getDulcetStation", "alice", "password", "id" to id, "session" to "s")
                assertEquals(70, reply["error"]!!.jsonObject["code"]!!.jsonPrimitive.int, id)
            }
            assertEquals(70, client.rest("getDulcetStation", "alice", "password", "artistId" to "ar-nobody", "session" to "s")["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
            val good = client.rest("getDulcetStation", "alice", "password", "id" to "genre:rock", "session" to "s")["dulcetStation"]!!.jsonObject
            assertEquals(25, good["song"]!!.jsonArray.size, "control: a known station answers, going round its 24 songs")
            assertTrue(good["session"]!!.jsonPrimitive.content.startsWith("s~"))
        }
    }
}
