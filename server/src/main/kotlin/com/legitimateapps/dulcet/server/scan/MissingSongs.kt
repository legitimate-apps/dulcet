package com.legitimateapps.dulcet.server.scan

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * Tells songs that were deleted from songs a walk through the music folder did not get to see. To a
 * walk a file it cannot read, or one on a drive that is gone just then, looks like one that is not
 * there, and what is not there leaves the catalog with its playlists' and libraries' use of it.
 */
internal class MissingSongs(private val root: Path, private val mixesRoot: Path?, private val device: (Path) -> Any?) {
    private val devices = HashMap<Path, Any?>()

    // Device numbers change on remount. Remember where the drive changed instead.
    fun mounts(): Set<String> = devices.keys.filter { it != root && devices[it] != devices[it.parent] }
        .mapTo(HashSet()) { root.relativize(it).toString().replace('\\', '/') }

    /** The walk is about to list [directory]. The first walk of a scan says which drive it is on. */
    fun entering(directory: Path) {
        val now = device(directory)
        if (devices.getOrPut(directory) { now } != now) throw IOException("The music folder is on another drive than before")
    }

    /**
     * False when one of [missed] is there after all, so the walk has to be made again. Throws when that
     * cannot be found out, or when a folder above one is no longer the drive the walk began on.
     */
    fun areGone(missed: Collection<String>): Boolean {
        val listed = HashMap<Path, Set<String>>()
        if (missed.any { isThere(it, listed) }) return false
        // Last, since what was just looked for is also not found while its drive is away.
        missed.flatMapTo(HashSet()) { path -> generateSequence(root.resolve(path).parent) { it.parent }.takeWhile { it.startsWith(root) } }
            .filter { it in devices && (it == root || Files.exists(it, NOFOLLOW_LINKS)) }.forEach(::entering)
        return true
    }

    /** Whether a walk would find the song now: by the names the folders list, as a walk does. */
    private fun isThere(path: String, listed: MutableMap<Path, Set<String>>): Boolean = try {
        var file = root
        val names = Path.of(path).map { it.toString() }
        names.withIndex().all { (index, name) ->
            val directory = file
            file = file.resolve(name)
            !name.startsWith(".") && name in listed.getOrPut(directory) { Files.newDirectoryStream(directory).use { all -> all.mapTo(HashSet()) { it.fileName.toString() } } } && run {
                val found = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (index < names.lastIndex) found.isDirectory && file != mixesRoot
                else name.substringAfterLast('.', "").lowercase() in TrackInfo.AUDIO_SUFFIXES &&
                    (found.isRegularFile || found.isSymbolicLink && file.toRealPath().let { it.startsWith(root) && Files.isRegularFile(it) })
            }
        }
    } catch (_: NoSuchFileException) { false } catch (_: NotDirectoryException) { false }
    catch (error: java.nio.file.DirectoryIteratorException) { throw error.cause!! }

    companion object {
        /** Null where the system does not number its drives. */
        fun deviceOf(directory: Path): Any? =
            try { Files.getAttribute(directory, "unix:dev", NOFOLLOW_LINKS) } catch (_: UnsupportedOperationException) { null } catch (_: IllegalArgumentException) { null }
    }
}
