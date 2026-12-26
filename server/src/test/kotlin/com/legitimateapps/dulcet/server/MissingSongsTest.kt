package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.scan.MissingSongs
import com.legitimateapps.dulcet.server.scan.Probe
import com.legitimateapps.dulcet.server.scan.ScanResult
import com.legitimateapps.dulcet.server.scan.Scanner
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.io.path.name
import kotlin.test.*

/** Only a deleted song leaves the catalog, not one the scan did not get to see. */
class MissingSongsTest {
    private val root = createTempDirectory("missing-songs").toRealPath()
    private val music = root.resolve("music")
    private val away = root.resolve("away")
    private fun folder(name: String) = music.resolve(name)
    private fun leave(name: String) { if (Files.exists(folder(name))) Files.move(folder(name), away) }
    private fun comeBack(name: String) { if (Files.exists(away)) Files.move(away, folder(name)) }

    /** Folders A, B and C with a song each, scanned; [test] then scans with something happening before each folder is listed. */
    private fun library(test: Db.(((Path) -> Any?) -> ScanResult) -> Unit) {
        for (name in listOf("A", "B", "C")) Fixtures.track(folder(name).resolve("1.mp3"), 0.3, mapOf("title" to name, "album" to name, "artist" to name))
        Db.temporary().use { db ->
            db.write { execute("INSERT INTO music_folder VALUES(1,'Music',?)", music.toString()) }
            assertEquals(3, Scanner(db, music, Probe(Fixtures.ffprobe)).scan()!!.added)
            db.test { device -> Scanner(db, music, Probe(Fixtures.ffprobe), deviceOf = device).scan(force = false)!! }
        }
    }
    private fun Db.songs() = read { query("SELECT title FROM track ORDER BY title") { it.string("title") } }.joinToString("")

    @Test fun aFolderThatIsAwayForAMomentKeepsItsSongs() = library { scan ->
        var moments = 1
        val result = scan { directory ->
            if (directory == folder("A") && moments-- > 0) leave("B")
            if (directory == folder("C")) comeBack("B")
            null
        }
        assertEquals("ABC", songs())
        assertEquals(null to 0, result.refused to result.removed)
        assertEquals(3, result.unchanged)
    }

    @Test fun aFolderThatKeepsComingAndGoingChangesNothing() = library { scan ->
        val result = scan { directory ->
            if (directory == folder("A")) leave("B")
            if (directory == folder("C")) comeBack("B")
            null
        }
        assertEquals("ABC", songs())
        assertNotNull(result.refused)
    }

    @Test fun aDriveThatGoesDuringTheWalkAndStaysAwayTakesNoSongsAlong() = library { scan ->
        // What an unmounted drive leaves behind: its folder, empty and on the drive below.
        var mounted = true
        val result = scan { directory ->
            if (directory == folder("B")) { mounted = false; for (name in listOf("B", "C")) Files.delete(folder(name).resolve("1.mp3")) }
            if (mounted || directory.name != "music") "drive" else "below"
        }
        assertEquals("ABC", songs())
        assertNotNull(result.refused)
    }

    @Test fun aFolderThatCannotBeLookedIntoKeepsItsSongs() = library { scan ->
        // Its names can be listed and nothing else, which to the walk looked like no music at all.
        Files.setPosixFilePermissions(folder("B"), PosixFilePermissions.fromString("r--r--r--"))
        try {
            if (Files.isReadable(folder("B").resolve("1.mp3"))) return@library // A user nothing is refused to.
            assertNotNull(scan { null }.refused)
            assertEquals("ABC", songs())
        } finally { Files.setPosixFilePermissions(folder("B"), PosixFilePermissions.fromString("rwxr-xr-x")) }
    }

    @Test fun aNestedMountIsRememberedAcrossScanners() = library { scan ->
        val drive = folder("B/drive")
        Fixtures.track(drive.resolve("2.mp3"), 0.4, mapOf("title" to "D"))
        assertEquals(1, scan { it == drive }.added)
        Files.delete(drive.resolve("2.mp3"))
        assertEquals(0, scan { false }.removed)
        assertEquals("ABCD", songs())
        assertEquals(1, scan { it == drive }.removed)
    }

    @Test fun anEmptyMountKeepsItsSongsUntilAFullScan() = library { scan ->
        Files.delete(folder("B").resolve("1.mp3"))
        assertEquals(0, scan { MissingSongs.deviceOf(it) }.removed)
        assertEquals("ABC", songs())
        val result = Scanner(this, music, Probe(Fixtures.ffprobe)).scan()!!
        assertEquals(null to 1, result.refused to result.removed)
        assertEquals("AC", songs())
        // Still there, but no longer where a scan looks: under a hidden folder, and behind a link to a folder.
        Files.move(folder("A"), folder(".A"))
        Files.move(folder("C"), root.resolve("C"))
        Files.createSymbolicLink(folder("C"), root.resolve("C"))
        Fixtures.track(folder("D").resolve("1.mp3"), 0.4, mapOf("title" to "D", "album" to "D", "artist" to "D"))
        assertEquals(2, Scanner(this, music, Probe(Fixtures.ffprobe)).scan()!!.removed)
        assertEquals("D", songs())
    }
}
