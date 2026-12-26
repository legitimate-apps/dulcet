package com.legitimateapps.dulcet.server.media

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.musicFile
import kotlinx.coroutines.runBlocking
import java.nio.file.Files

/**
 * Converts songs in formats no app plays into cached FLACs ahead of time, so first play does not
 * wait for ffmpeg. Newest songs first, one at a time, paused while [busy] and between songs.
 */
internal class FlacsAhead(
    private val ctx: ServerContext,
    private val cacheLimit: Long = Mp3Cache.DEFAULT_LIMIT,
    internal var limitMillis: Long = 300_000L,
    busy: () -> Boolean,
) : Ahead("flacs-ahead", busy) {

    /** False when songs are left to be converted later. */
    override fun pass(): Boolean {
        waitWhileBusy()
        if (closed) return true
        stopped = true
        skipped.values.removeIf { System.nanoTime() >= it }
        val songs = rareSongs()
        skipped.keys.retainAll(songs.toHashSet())
        val pending = songs.filter { it !in skipped }
        if (pending.isEmpty()) { stopped = false; return skipped.isEmpty() }

        val cacheRoot = ctx.transcodeCache
        Files.createDirectories(cacheRoot)
        val share = cacheLimit / 3
        var (totalBytes, flacBytes) = ctx.mp3Cache.usage(cacheRoot)
        val started = System.nanoTime()
        var total = 0
        var failed = 0
        try {
            for ((index, relative) in pending.withIndex()) {
                if (closed || requested) return true
                waitWhileBusy()
                if (closed || requested) return true
                if (flacBytes >= share || totalBytes >= cacheLimit) {
                    stopped = false
                    return skipped.isEmpty()
                }
                if (freeSpace(cacheRoot) < SPARE_BYTES) {
                    log.warn("FLACs are not made ahead: the disk for them is nearly full")
                    return false
                }
                val source = musicFile(ctx.config.musicFolder, ctx.config.musicFolder.resolve(relative))
                val identity = source?.let { runCatching { SourceIdentity.read(it) }.getOrNull() }
                if (source == null || identity == null) {
                    skipped[relative] = System.nanoTime() + SKIP_NANOS
                    if (++failed == STOP_AFTER) return false
                    continue
                }
                val target = transcodeFile(cacheRoot, source, identity, OutputFormat.FLAC, 0, null) {
                    ctx.db.read { string("SELECT identity FROM track_file_identity_v2 WHERE path=? AND legacy_cache=1", relative) == identity.stamp }
                }
                val mark = target.path.resolveSibling(".ahead-${target.key}")
                if (Files.exists(target.path) || Files.exists(mark)) {
                    failed = 0
                    continue
                }
                Files.createDirectories(target.path.parent)
                val before = System.nanoTime()
                val made = convertOne(source, target.path, identity) ?: return false
                if (made) {
                    runCatching { if (!Files.exists(mark)) Files.createFile(mark) }
                    val size = runCatching { Files.size(target.path) }.getOrDefault(0L)
                    totalBytes += size
                    flacBytes += size
                    total++
                    failed = 0
                } else {
                    skipped[relative] = System.nanoTime() + SKIP_NANOS
                    if (++failed == STOP_AFTER) return false
                }
                if (index < pending.lastIndex && flacBytes < share && totalBytes < cacheLimit) {
                    pause(maxOf(PAUSE_MILLIS, (System.nanoTime() - before) / 1_000_000L))
                }
            }
            stopped = false
            return skipped.isEmpty()
        } finally {
            if (total > 0) log.info("FLACs made ahead: {} of {} songs in {} s", total, pending.size, (System.nanoTime() - started) / 1_000_000_000)
        }
    }

    /** True when made, false when the song failed, null when the pass should yield because transcoding is busy. */
    private fun convertOne(source: java.nio.file.Path, target: java.nio.file.Path, identity: SourceIdentity): Boolean? {
        repeat(3) {
            if (closed || requested) return null
            try {
                runBlocking {
                    ctx.transcoder.convert(source, target, OutputFormat.FLAC, 0, null, prefetch = true, nice = true, timeoutMillis = limitMillis, identity = identity)
                }
                return Files.exists(target)
            } catch (_: TranscodeBusyException) {
                pause(PAUSE_MILLIS * 4)
                waitWhileBusy()
            } catch (_: Exception) {
                return false
            }
        }
        return null
    }

    private fun freeSpace(cacheRoot: java.nio.file.Path): Long =
        runCatching { Files.getFileStore(cacheRoot).usableSpace }.getOrDefault(0L)

    private fun rareSongs(): List<String> = ctx.db.read {
        query(
            """SELECT t.path FROM track t
               WHERE lower(t.suffix) NOT IN ($PLAYED_SQL)
                 AND NOT EXISTS (SELECT 1 FROM track_profile p WHERE p.track_id = t.id AND p.profile LIKE '%Dolby Atmos%')
               ORDER BY t.created DESC, t.album_id, t.disc_no, t.track_no, t.id""",
        ) { it.string("path") }
    }

    internal companion object {
        private val PLAYED_SUFFIXES = listOf(
            "mp3", "mp4", "m4a", "m4b", "alac",
            "wav", "wave", "flac",
            "ogg", "oga", "opus",
            "aac", "adts",
        )
        private val PLAYED_SQL = PLAYED_SUFFIXES.joinToString(",") { "'$it'" }
    }
}
