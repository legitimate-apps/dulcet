package com.legitimateapps.dulcet.server.media

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** A metadata-only identity is not trusted to detect edits when Unix ctime is unavailable.
 * Callers must first validate the path against the music root.
 */
internal data class SourceIdentity(val stamp: String, val hasChangeTime: Boolean, val size: Long, val modified: java.nio.file.attribute.FileTime) {
    val tag get() = "\"$stamp\""

    companion object {
        fun read(path: Path) = trackFileIdentity(path)
    }
}

/** Track scans never read audio bytes just to establish an unchanged-file identity. */
internal fun trackFileIdentity(file: Path): SourceIdentity = fileIdentity(file, contentFallback = false)

/** Artwork keeps the content-digest fallback for providers without Unix ctime. */
internal fun artworkFileIdentity(file: Path): String = fileIdentity(file, contentFallback = true).stamp

private fun fileIdentity(file: Path, contentFallback: Boolean): SourceIdentity {
    val attributes = Files.readAttributes(file, BasicFileAttributes::class.java)
    val changeTime = try { Files.getAttribute(file, "unix:ctime") }
        catch (_: UnsupportedOperationException) { null }
        catch (_: IllegalArgumentException) { null }
    val content = if (changeTime == null && contentFallback) {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        java.util.HexFormat.of().formatHex(digest.digest())
    } else ""
    // Never the file key: it holds the device number, which a network mount gets anew each time it is
    // mounted, so every file looked changed after a restart. A replaced file has a new change time.
    val stamp = "$file|${attributes.size()}|${attributes.lastModifiedTime()}|$changeTime|$content"
    val digest = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(stamp.toByteArray()))
    // The scanner stores these under versioned names; change those names with this format. A
    // metadata-only baseline is distinguishable so gaining ctime later can adopt it without a mass probe.
    return SourceIdentity(if (changeTime == null && !contentFallback) "metadata-only:$digest" else digest, changeTime != null, attributes.size(), attributes.lastModifiedTime())
}
