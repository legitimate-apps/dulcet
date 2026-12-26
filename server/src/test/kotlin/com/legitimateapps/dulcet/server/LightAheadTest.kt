package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.media.*
import kotlinx.coroutines.runBlocking
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class LightAheadTest {
    private val root = createTempDirectory("light-ahead")
    private val music = Files.createDirectory(root.resolve("music")).toRealPath()
    private val source = music.resolve("song.wav")

    private fun library(ffmpeg: String = Fixtures.ffmpeg, test: (ServerContext) -> Unit) {
        Fixtures.track(source, 6.5)
        val config = Config(music, root.resolve("data"), 0, "127.0.0.1", ffmpeg, Fixtures.ffprobe, null,
            discover = com.legitimateapps.dulcet.server.discover.DiscoverSettings(enabled = false))
        Db.temporary().use { db ->
            ServerContext(config, db).use { ctx ->
                ctx.scanner.scan()
                val user = ctx.users.create("listener", "pw", false)
                db.write {
                    execute("UPDATE track SET bitrate=256")
                    execute("INSERT INTO library_item SELECT ?,'song',id,1 FROM track WHERE path='song.wav'", user.id)
                }
                test(ctx)
            }
        }
    }

    private fun path(ctx: ServerContext, layout: Mp3Layout): Path =
        transcodeFile(ctx.transcodeCache, source, SourceIdentity.read(source), OutputFormat.MP3, layout.rate, null,
            ctx.transcoder.mp3Version(false), layout.length).path

    @Test fun playbackStopsEvenAStalledEncoder() {
        val started = root.resolve("started")
        val encoder = Files.writeString(root.resolve("encoder"), """#!/bin/sh
            case "${'$'}*" in *song.wav*) touch '$started'; exec sleep 30 ;; esac
            exec '${Fixtures.ffmpeg}' "${'$'}@"
        """)
        encoder.toFile().setExecutable(true)
        library(encoder.toString()) { ctx ->
            LightAhead(ctx).use { worker ->
                worker.request()
                val until = System.nanoTime() + 10_000_000_000L
                while (!Files.exists(started) && System.nanoTime() < until) Thread.sleep(10)
                assertTrue(Files.exists(started))
                ctx.db.write {
                    execute("INSERT INTO now_playing SELECT user_id,'player',item_id,? FROM library_item", System.currentTimeMillis())
                }
                val deadline = System.nanoTime() + 1_000_000_000L
                while (ctx.transcoder.active && System.nanoTime() < deadline) Thread.sleep(5)
                assertFalse(ctx.transcoder.active)
                assertEquals(0L, ctx.mp3Cache.usage(ctx.transcodeCache).light)
            }
        }
    }

    @Test fun oneStartFitsBesideASparseSongAndLeavesFirst() {
        Fixtures.track(music.resolve("other.wav"), 1.0)
        library { ctx ->
            val cache = Files.createDirectories(ctx.transcodeCache)
            val wanted = cache.resolve("requested.blocks")
            RandomAccessFile(wanted.toFile(), "rw").use { it.seek(100_000_000); it.write(1) }
            val used = ctx.mp3Cache.usage(cache).total
            val share = 48_000L
            assertTrue(LightAhead(ctx, cacheLimit = 3 * share).pass())
            val usage = ctx.mp3Cache.usage(cache)
            assertTrue(usage.light in 1L..share)
            assertTrue(Files.exists(Mp3Cache.light(path(ctx, Mp3Layout(96, 6.5)))))
            ctx.mp3Cache.sweep(cache, used)
            assertTrue(Files.exists(wanted))
            assertEquals(0L, ctx.mp3Cache.usage(cache).light)
        }
    }

    @Test fun startsAndSeekedPartsMatchLiveEncoding() = library { ctx ->
        assertTrue(LightAhead(ctx).pass())
        assertFalse(Files.exists(Mp3Cache.light(path(ctx, Mp3Layout(256, 6.5)))))
        runBlocking {
            for (rate in listOf(96, 128, 192)) {
                val layout = Mp3Layout(rate, 6.5)
                ctx.mp3Cache.File(source, path(ctx, layout), layout) { fail("Missing prepared block") }.use { warm ->
                    ctx.mp3Cache.File(source, root.resolve("cold-$rate"), layout).use { cold ->
                        for (position in listOf(0L, layout.block.toLong(), 2L * layout.block)) {
                            assertContentEquals(cold.block(position, true), warm.block(position, true))
                        }
                    }
                }
            }
        }
    }
}
