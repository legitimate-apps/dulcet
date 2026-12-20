package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Schema
import com.legitimateapps.dulcet.server.media.*
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.test.*

class LoudnessRecoveryTest {
    @Test fun onlyLastFrameMayFail() {
        Fixtures.context(Files.createTempDirectory("frames")).use { ctx ->
            val file = ctx.config.musicFolder.resolve("song.flac")
            Fixtures.track(file, seconds = 3.0)
            val probe = ProcessBuilder(Fixtures.ffprobe, "-v", "error", "-show_entries", "packet=pos",
                "-of", "csv=p=0", file.toString()).start()
            val offsets = probe.inputStream.bufferedReader().readLines().map(String::toInt)
            assertEquals(0, probe.waitFor())
            val bytes = Files.readAllBytes(file)
            LoudnessDecoder(ctx.config, { false }).use { decoder ->
                fun measure(data: ByteArray, duration: Double = 3.0): Double {
                    Files.write(file, data)
                    return decoder.decode("song.flac", duration, Files.size(file), Files.getLastModifiedTime(file).toMillis()).gain
                }
                // Keep the frame header intact but destroy the residual data.
                fun corrupt(index: Int) = bytes.clone().apply {
                    fill(0, offsets[index] + 16, offsets.getOrElse(index + 1) { size })
                }
                val reference = measure(bytes.copyOf(offsets.last()))
                assertFails { measure(corrupt(offsets.size / 2)) }
                assertFails { measure(corrupt(offsets.lastIndex - 1)) }
                assertFails { measure(bytes.copyOf(offsets[offsets.size / 2])) }
                assertFails { measure(corrupt(offsets.lastIndex), 6.0) }
                assertEquals(reference, measure(corrupt(offsets.lastIndex)), 0.1)
            }
        }
    }

    @Test fun migrationReopensOldCooldownOnce() {
        Fixtures.context(Files.createTempDirectory("upgrade")).use { ctx ->
            Fixtures.track(ctx.config.musicFolder.resolve("song.flac"))
            ctx.scanner.scan()
            ctx.db.write {
                execute("PRAGMA user_version=11")
                execute("INSERT INTO loudness_retry SELECT id,3,? FROM track", Long.MAX_VALUE)
            }
            Schema.migrate(ctx.db)
            Loudness(ctx.db, ctx.config).use { assertEquals(1, it.runPass()) }
        }
    }

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end)
            Thread.sleep(25)
        }
    }

    @Test fun resumesWhenSlotsReturn() {
        Fixtures.context(Files.createTempDirectory("slots")).use { ctx ->
            Fixtures.track(ctx.config.musicFolder.resolve("song.flac"))
            ctx.scanner.scan()
            Loudness(ctx.db, ctx.config).use { pass ->
                val release = CountDownLatch(1)
                repeat(8) { pass.decoder.pool.submit { release.await() } }
                pass.request()
                await { pass.saturated }
                release.countDown()
                await { ctx.db.read { long("SELECT count(measured_album_gain) FROM track") == 1L } }
                assertEquals(0L, ctx.db.read { long("SELECT count(*) FROM loudness_retry") })
            }
        }
    }

    @Test fun launchWaitDoesNotConsumeDeadline() {
        Fixtures.context(Files.createTempDirectory("busy")).use { ctx ->
            Fixtures.track(ctx.config.musicFolder.resolve("song.flac"))
            ctx.scanner.scan()
            var first = true
            val until = System.nanoTime() + 1_500_000_000
            Loudness(ctx.db, ctx.config, timeoutMillis = 1000) {
                if (first) { first = false; false } else System.nanoTime() < until
            }.use {
                val count = it.runPass()
                assertEquals(0L, ctx.db.read { long("SELECT count(*) FROM loudness_retry") })
                assertEquals(1, count)
            }
        }
    }
}
