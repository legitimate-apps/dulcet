package com.legitimateapps.dulcet.server.media

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.musicFile
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** First a start for everyone, then a minute. Reserve room by rate, but decode each piece only once. */
internal class LightAhead(
    private val ctx: ServerContext,
    private val cacheLimit: Long = Mp3Cache.DEFAULT_LIMIT,
    private val busy: () -> Boolean = playback(ctx),
) : Ahead("light-ahead", { ctx.transcoder.active || busy() }) {
    private companion object {
        // A player may already have the whole song. Its reports outlive the HTTP request.
        fun playback(ctx: ServerContext): () -> Boolean {
            var next = System.nanoTime()
            var playing = false
            return {
                if (ctx.scanner.isScanning || ctx.waiting.active()) true else {
                    if (System.nanoTime() >= next) {
                        val now = System.currentTimeMillis()
                        playing = ctx.db.read {
                            long("""SELECT EXISTS(SELECT 1 FROM now_playing n LEFT JOIN api_now_playing a
                                ON a.user_id=n.user_id AND a.device_id=n.client
                                WHERE (a.device_id IS NULL AND n.at>?) OR (a.expires_at>? AND json_extract(a.payload,'$.state')!='paused'))""",
                                now - 120_000, now) != 0L
                        }
                        next = System.nanoTime() + 500_000_000L
                    }
                    playing
                }
            }
        }
    }

    private val root = ctx.transcodeCache
    private class Song(val path: String, val stamp: String, val duration: Double, val bitrate: Int)
    private class Start(val path: Path, val layout: Mp3Layout, val length: Int)

    private fun songs(): List<Song> = ctx.db.read {
        query("""WITH recent AS (
                    SELECT item_id,played,row_number() OVER (PARTITION BY user_id ORDER BY played DESC,item_id) AS place
                    FROM annotation WHERE item_type='song' AND played>0
                ), wanted AS (
                    SELECT item_id AS id,played,0 AS priority,0 AS added FROM recent WHERE place<=100
                    UNION ALL SELECT track_id,0,1,0 FROM playlist_track
                    UNION ALL SELECT item_id,0,1,0 FROM annotation WHERE item_type='song' AND starred IS NOT NULL
                    UNION ALL SELECT item_id,0,2,added FROM library_item WHERE item_type='song'
                )
                SELECT t.path,i.identity,t.duration,t.bitrate FROM wanted w JOIN track t ON t.id=w.id
                JOIN track_file_identity_v2 i ON i.path=t.path
                WHERE t.duration>0 AND t.duration<=2147483647 AND t.bitrate>96
                GROUP BY t.id ORDER BY min(w.priority),max(w.played) DESC,max(w.added) DESC,t.created DESC,t.id""") {
            Song(it.string("path"), it.string("identity"), it.double("duration"), it.int("bitrate"))
        }
    }

    private fun stop() = closed || requested || busy()
    private fun interrupted() = ctx.transcoder.active || stop()

    override fun pass(): Boolean {
        while (!closed && !requested) {
            try { return fill() } catch (_: TranscodeBusyException) {
                // A listener may have filled the cache. Recount before resuming.
                pause(PAUSE_MILLIS)
            }
        }
        return true
    }

    private fun fill(): Boolean {
        waitWhileBusy()
        if (closed || requested) return true
        stopped = true
        skipped.values.removeIf { System.nanoTime() >= it }
        val candidates = songs()
        skipped.keys.retainAll(candidates.mapTo(HashSet()) { it.stamp })
        val songs = candidates.filter { it.stamp !in skipped }
        if (songs.isEmpty()) { stopped = false; return skipped.isEmpty() }
        Files.createDirectories(root)
        val disk = Files.getFileStore(root)
        if (disk.usableSpace < SPARE_BYTES) return false
        val music = ctx.config.musicFolder.toRealPath()
        val encoder = ctx.transcoder.versionAhead(root, ::stop)
        val unit = disk.blockSize
        fun allocated(bytes: Long) = (bytes + unit - 1) / unit * unit
        var failed = 0
        for (blocks in listOf(1, 20)) {
            waitWhileBusy()
            val usage = ctx.mp3Cache.usage(root, ::interrupted)
            var room = minOf(cacheLimit / 3 - usage.light, cacheLimit - usage.total)
            if (room <= 0) break
            val work = HashMap<Song, MutableList<Start>>()
            val rates = if (blocks == 1) listOf(96) else listOf(96, 128, 192, 256)
            for (rate in rates) for (song in songs) {
                if (room <= 0) break
                if (rate >= song.bitrate || song.stamp in skipped) continue
                if (interrupted()) throw TranscodeBusyException()
                val layout = Mp3Layout(rate, song.duration)
                val length = minOf(layout.length, blocks * layout.block.toLong()).toInt()
                val path = transcodePath(root, music.resolve(song.path), song.stamp, OutputFormat.MP3, rate, null, encoder, layout.length).path
                val light = Mp3Cache.light(path)
                val have = light.toFile().length()
                if (have >= length || ctx.mp3Cache.ready(path, layout, (length - 1) / layout.block + 1)) continue
                val need = allocated(length.toLong()) - allocated(have)
                if (need > room) continue
                room -= need
                work.getOrPut(song) { mutableListOf() }.add(Start(light, layout, length))
            }
            for (song in songs) {
                val starts = work[song] ?: continue
                if (interrupted()) throw TranscodeBusyException()
                if (disk.usableSpace < SPARE_BYTES) return false
                val before = System.nanoTime()
                try {
                    prepare(music, song, starts)
                    failed = 0
                } catch (busy: TranscodeBusyException) {
                    throw busy
                } catch (_: Exception) {
                    skipped[song.stamp] = System.nanoTime() + SKIP_NANOS
                    if (++failed == STOP_AFTER) return false
                }
                pause(((System.nanoTime() - before) / 1_000_000).coerceIn(PAUSE_MILLIS, 2_000))
            }
        }
        stopped = false
        return skipped.isEmpty()
    }

    private fun prepare(music: Path, song: Song, starts: List<Start>) {
        val source = checkNotNull(musicFile(music, music.resolve(song.path)))
        check(SourceIdentity.read(source).stamp == song.stamp)
        val audio = starts.associateWith { start ->
            ByteArrayOutputStream(start.length).apply {
                if (Files.exists(start.path)) write(Files.readAllBytes(start.path))
            }
        }
        val outputs = mutableMapOf<Int, Path>()
        try {
            for (start in starts) outputs[start.layout.rate] = Files.createTempFile(root, "block", ".part")
            for (number in 0L until 20L) {
                val missing = starts.filter {
                    val offset = it.layout.block * number
                    offset < it.length && offset == audio.getValue(it).size().toLong()
                }
                if (missing.isEmpty()) continue
                waitWhileBusy()
                if (closed || requested) throw TranscodeBusyException()
                val paths = missing.associate { it.layout.rate to outputs.getValue(it.layout.rate) }
                ctx.mp3Cache.prepare(missing.map { it.path }, number) { parts ->
                    ctx.transcoder.blocksAhead(source, missing.first().layout.Part(number), paths) {
                        closed || requested || (parts.values.none { it.wanted } && busy())
                    }
                    for (start in missing) {
                        val part = start.layout.Part(number)
                        val output = Files.newInputStream(paths.getValue(start.layout.rate)).use { it.readNBytes(part.frames * start.layout.frame) }
                        val bytes = part.audio(output)
                        audio.getValue(start).write(bytes)
                        parts.getValue(start.path).bytes.complete(bytes)
                    }
                }
            }
            check(SourceIdentity.read(source).stamp == song.stamp)
            for ((start, bytes) in audio) {
                if (stop()) throw TranscodeBusyException()
                check(bytes.size() == start.length)
                val part = outputs.getValue(start.layout.rate)
                Files.write(part, bytes.toByteArray())
                Files.createDirectories(start.path.parent)
                Files.move(part, start.path, ATOMIC_MOVE, REPLACE_EXISTING)
            }
        } finally { outputs.values.forEach { Files.deleteIfExists(it) } }
    }
}
