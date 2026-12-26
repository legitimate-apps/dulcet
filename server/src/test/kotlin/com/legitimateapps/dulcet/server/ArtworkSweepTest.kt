package com.legitimateapps.dulcet.server

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** Cleaning the picture cache deletes files, so it must only ever find the ones nobody needs. */
class ArtworkSweepTest {
    private val day = 86_400_000L

    @Test fun onlyPicturesNobodyNeedsAreDeleted() {
        val root = createTempDirectory("dulcet-art-sweep")
        val ctx = Fixtures.context(root)
        try {
            val now = System.currentTimeMillis()
            val cache = ctx.config.dataFolder.resolve("cache/art")
            fun file(path: String, ageDays: Int, base: Path = cache) = base.resolve(path).also {
                Files.createDirectories(it.parent); Files.write(it, byteArrayOf(1, 2, 3)); Files.setLastModifiedTime(it, FileTime.fromMillis(now - ageDays * day))
            }
            fun identity(letter: Char) = letter.toString().repeat(64)
            fun embedded(letter: Char, ageDays: Int) = file("embedded/${identity(letter).take(2)}/${identity(letter)}", ageDays)
            val artRoot = ctx.apiMedia.pictureFolder
            fun source(letter: Char, there: Boolean) {
                ctx.db.write {
                    execute("INSERT INTO api_artwork VALUES(?,'image/jpeg')", "img_$letter")
                    execute("INSERT INTO api_artwork_source VALUES(?,?,'image/jpeg')", "embedded|${identity(letter)}", "img_$letter")
                }
                if (there) Files.write(artRoot.resolve("img_$letter"), byteArrayOf(1))
            }
            // Nothing in the library: a folder that isn't mounted looks the same, and then everything stays.
            val gone = embedded('a', 60)
            ctx.artwork.sweep(now)
            assertTrue(Files.exists(gone), "An empty library says nothing about the pictures")

            ctx.db.write { for (letter in "bcd") execute("INSERT INTO track_file_identity_v2(path,identity) VALUES(?,?)", "$letter.flac", identity(letter)) }
            val needed = embedded('b', 60)
            val twice = embedded('c', 60).also { source('c', there = true) }
            val lost = embedded('d', 60).also { source('d', there = false) }
            val fresh = embedded('e', 1)
            val listShown = file("playlists/${identity('1')}.jpg", 5)
            val listOld = file("playlists/${identity('2')}.jpg", 40)
            val resized = file("ab/${"ab".repeat(16)}_300.jpg", 400)
            val oldVariant = file("img_${identity('4')}_300_${identity('5')}", 1, artRoot)
            val newVariant = file("img_${identity('4')}_256.jpg", 400, artRoot)
            val keptOriginal = file("img_${identity('4')}", 400, artRoot)
            val strangers = listOf(file("embedded/readme.txt", 400), file("embedded/ff/short", 400), file("playlists/notes.jpg", 400), file("keep.jpg", 400, ctx.config.musicFolder))
            val linked = file("outside.jpg", 400, root)
            val link = cache.resolve("playlists/${identity('3')}.jpg").also { Files.createSymbolicLink(it, linked) }
            val foreignFolder = root.resolve("other/${identity('f')}").also { Files.createDirectories(it.parent); Files.write(it, byteArrayOf(1)); Files.setLastModifiedTime(it, FileTime.fromMillis(now - 400 * day)) }
            Files.createSymbolicLink(cache.resolve("embedded/ff").also { Files.walk(it).sorted(Comparator.reverseOrder()).forEach(Files::delete) }, foreignFolder.parent)
            ctx.db.write { for (letter in "bz") execute("INSERT INTO api_artwork_none VALUES(?)", "embedded|${identity(letter)}"); execute("INSERT INTO api_artwork_none VALUES('folder|something else')") }

            ctx.artwork.sweep(now)

            assertFalse(Files.exists(gone), "No song has this picture any more")
            assertTrue(Files.exists(needed), "A song still has it and there is no other copy")
            assertFalse(Files.exists(twice), "The shared copy is there")
            assertTrue(Files.exists(lost), "The shared copy is only noted, not there")
            assertTrue(Files.exists(fresh), "A scan may be about to add its song")
            assertTrue(Files.exists(listShown)); assertFalse(Files.exists(listOld))
            assertFalse(Files.exists(oldVariant)); assertTrue(Files.exists(newVariant)); assertTrue(Files.exists(keptOriginal))
            assertTrue(Files.exists(resized)); assertTrue(strangers.filter { it.fileName.toString() != "short" }.all { Files.exists(it) }, "Not ours to delete")
            assertTrue(Files.exists(linked)); assertTrue(Files.exists(foreignFolder), "Nothing behind a link is touched")
            assertEquals(listOf("embedded|${identity('b')}", "folder|something else"), ctx.db.read { query("SELECT key FROM api_artwork_none ORDER BY key") { it.string("key") } })
            assertTrue(Files.isSymbolicLink(link))
        } finally { ctx.close(); ctx.db.close(); root.toFile().deleteRecursively() }
    }

    /** A picture of a playlist that is still shown must not be drawn again every month. */
    @Test fun aPlaylistPictureThatIsShownStaysYoung() {
        val file = createTempDirectory("dulcet-art-young").resolve("picture.jpg")
        Files.write(file, byteArrayOf(1))
        val now = System.currentTimeMillis()
        Files.setLastModifiedTime(file, FileTime.fromMillis(now - 20 * day))
        com.legitimateapps.dulcet.server.media.Artwork.shown(file, now)
        assertTrue(Files.getLastModifiedTime(file).toMillis() > now - day)
        val before = Files.getLastModifiedTime(file)
        com.legitimateapps.dulcet.server.media.Artwork.shown(file, now + 1_000)
        assertEquals(before, Files.getLastModifiedTime(file), "At most one write a day")
        file.parent.toFile().deleteRecursively()
    }
}
