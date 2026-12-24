package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.db.Schema
import com.legitimateapps.dulcet.server.media.*
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.test.*

class LoudnessRecoveryTest {
    private class Audio(val config: Config) {
        val file = config.musicFolder.resolve("song.flac")
        fun tool(vararg args: String, success: Boolean = true): String {
            val child = ProcessBuilder(*args).redirectErrorStream(true).start()
            val output = child.inputStream.bufferedReader().readText()
            val exit = child.waitFor()
            // FFmpeg 6 can exit zero after reporting a fatal decoder error.
            if (success) assertEquals(0, exit, output) else assertTrue(output.isNotBlank())
            return output
        }

        fun generate(source: String, seconds: Int = 3): ByteArray {
            tool(config.ffmpeg, "-v", "error", "-y", "-f", "lavfi", "-i", "$source:d=$seconds",
                "-sample_fmt", "s16", "-frame_size", "4608", file.toString())
            return Files.readAllBytes(file)
        }

        fun packets() = tool(config.ffprobe, "-v", "error", "-show_entries", "packet=pts,duration,size,pos",
            "-of", "csv=p=0", file.toString()).trim().lines().map { row -> row.split(',').map(String::toInt) }

        fun strict(data: ByteArray, fails: Boolean, crc: Boolean = true): String {
            Files.write(file, data)
            val diagnostic = tool(config.ffmpeg, "-v", "error", "-xerror", "-err_detect",
                if (crc) "crccheck+explode" else "explode", "-threads", "1", "-i", file.toString(),
                "-f", "null", "-", success = !fails)
            if (!fails) assertTrue(diagnostic.isBlank(), diagnostic)
            return diagnostic
        }

        fun measure(data: ByteArray, duration: Double = 3.0): Measurement {
            Files.write(file, data)
            return LoudnessDecoder(config, { false }).use {
                it.decode("song.flac", duration, Files.size(file), Files.getLastModifiedTime(file).toMillis())
            }
        }
    }

    private fun audio(test: Audio.() -> Unit) {
        Fixtures.context(Files.createTempDirectory("frames")).use { Audio(it.config).test() }
    }

    private fun Audio.missingOpening(source: String, trailer: ByteArray) {
        val clean = generate(source)
        val frames = packets()
        assertEquals(4608, frames[1][0])
        val damaged = clean.copyOf(frames[0].last()) + clean.copyOfRange(frames[1].last(), clean.size) + trailer
        assertContains(strict(damaged, true), "invalid sync code")
        assertEquals(4608, packets().first()[0])
        val normalized = tool(config.ffmpeg, "-hide_banner", "-threads", "1", "-i", file.toString(),
            "-af", "ashowinfo", "-f", "null", "-", success = false)
        assertContains(normalized, "n:0 pts:0 ")
        val error = assertFailsWith<java.util.concurrent.ExecutionException> { measure(damaged) }
        assertContains(error.cause?.message.orEmpty(), "FLAC discontinuity at 0, next 4608")
    }

    @Test fun missingOpeningBeforeLoudEndingAndJunk() = audio {
        missingOpening("""aevalsrc=if(lt(n\,129024)\,0.01\,0.9)*sin(2*PI*440*t):s=44100""",
            "APETAGEX".toByteArray() + ByteArray(24))
    }

    @Test fun missingLoudOpeningWithId3Trailer() = audio {
        missingOpening("""aevalsrc=if(lt(n\,4608)\,0.9\,0.01)*sin(2*PI*440*t):s=44100""",
            "TAG".toByteArray() + ByteArray(125))
    }

    @Test fun shortClipStillRequiresOpeningFrame() = audio {
        val data = generate("anoisesrc=r=44100:seed=1")
        val frames = packets()
        val declared = 4L * 4608
        val header = java.nio.ByteBuffer.wrap(data)
        header.putLong(18, (header.getLong(18) and 0xfffffffffL.inv()) or declared)
        val clip = data.copyOf(frames[4].last())
        val duration = declared / 44100.0
        assertTrue(duration < 0.5)
        measure(clip, duration)
        val missing = clip.copyOf(frames[0].last()) + clip.copyOfRange(frames[1].last(), clip.size)
        strict(missing, false)
        assertEquals(4608, packets().first()[0])
        val error = assertFailsWith<java.util.concurrent.ExecutionException> { measure(missing, duration) }
        assertContains(error.cause?.message.orEmpty(), "FLAC discontinuity at 0, next 4608")
    }

    private fun Audio.restartedTimestamps(short: Boolean) {
        val quiet = generate("aevalsrc=0.01*sin(2*PI*440*t):s=44100")
        val first = packets()
        val loud = generate("aevalsrc=0.9*sin(2*PI*440*t):s=44100")
        val second = packets()
        val declared = if (short) 82944L else 132300L
        val damaged = if (short) quiet.copyOf(first[18].last()) else quiet
        val header = java.nio.ByteBuffer.wrap(damaged)
        if (short) header.putLong(18, (header.getLong(18) and 0xfffffffffL.inv()) or declared)
        val last = if (short) first[17] else first.last()
        damaged.fill(0, last.last() + 16)
        val joined = damaged + if (short) loud.copyOfRange(second.first().last(), second[11].last()) else loud
        assertContains(strict(joined, true), "invalid residual")

        // Both segments fit the timestamp range individually. Only their combined
        // sample count exposes the extra audio after the damaged frame.
        val rows = tool(config.ffprobe, "-v", "quiet", "-threads", "1", "-select_streams", "a:0",
            "-show_entries", "frame=pts,pkt_pos,nb_samples", "-of", "csv=p=0", file.toString())
        var end = 0L
        var observed = 0L
        var restarted = false
        for (row in rows.trim().lines()) {
            val (pts, pos, count) = row.split(',')
            val start = if (pts == "N/A") end else pts.toLong()
            if (start == 0L && end > 0) restarted = true
            end = start + count.toLong()
            assertTrue(pos.toLong() in 0 until joined.size.toLong() && end <= declared)
            observed += count.toLong()
        }
        assertTrue(restarted)
        assertEquals(if (short) 129024L else 261324L, observed)
        val error = assertFailsWith<java.util.concurrent.ExecutionException> { measure(joined, declared / 44100.0) }
        assertContains(error.cause?.message.orEmpty(), "FLAC decoded more audio than the declared total")
    }

    @Test fun joinedFlacRestartsTimestamps() = audio { restartedTimestamps(short = false) }

    @Test fun shorterSpliceRestartsTimestamps() = audio { restartedTimestamps(short = true) }

    @Test fun onlyOneMatchingUntimedRepeatAtPhysicalEofIsIgnored() = audio {
        val clean = generate("aevalsrc=0.01*sin(2*PI*440*t):s=44100")
        val reference = measure(clean)
        val frames = packets()
        val rows = frames.joinToString("\n") { (pts, count, _, pos) -> "$pts,$pos,$count" }
        val junk = clean + "APETAGEX".toByteArray() + ByteArray(24)
        assertContains(strict(junk, true), "invalid sync code")
        val wrapper = config.dataFolder.resolve("probe")
        val last = frames.last()[1]
        val repeat = "N/A,${junk.size},$last"
        fun inspect(extra: String): Measurement {
            Files.writeString(wrapper, "#!/bin/sh\ncat <<'END'\n$rows\n$extra\nEND\n")
            assertTrue(wrapper.toFile().setExecutable(true))
            return Audio(config.copy(ffprobe = wrapper.toString())).measure(junk)
        }
        assertEquals(reference, inspect(repeat))
        for (extra in listOf("N/A,${junk.size - 1},$last", "N/A,${junk.size},${last - 1}",
                "0,${junk.size},$last", "$repeat\n$repeat")) {
            assertFailsWith<java.util.concurrent.ExecutionException> { inspect(extra) }
        }
    }

    @Test fun understatedTotalCannotHideLaterAudio() = audio {
        val data = generate("""aevalsrc=if(lt(n\,129024)\,0.01\,0.9)*sin(2*PI*440*t):s=44100""")
        val frames = packets()
        val declared = 82944L
        val header = java.nio.ByteBuffer.wrap(data)
        header.putLong(18, (header.getLong(18) and 0xfffffffffL.inv()) or declared)
        val index = frames.indexOfFirst { it[0] == 78336 }
        data.fill(0, frames[index].last() + 16, frames[index + 1].last())
        assertContains(strict(data, true), "invalid residual")
        val duration = tool(config.ffprobe, "-v", "error", "-show_entries", "format=duration",
            "-of", "csv=p=0", file.toString()).trim().toDouble()
        assertEquals(declared / 44100.0, duration, 0.000001)
        val last = tool(config.ffprobe, "-v", "error", "-show_entries", "packet=pts,duration",
            "-of", "csv=p=0", file.toString()).trim().lines().last()
        assertEquals("129024,3276", last)
        val error = assertFailsWith<java.util.concurrent.ExecutionException> { measure(data, duration) }
        assertContains(error.cause?.message.orEmpty(), "FLAC frame exceeds declared total")
    }

    @Test fun cleanFileIsWholeWhateverLengthWasDeclaredOrGuessed() = audio {
        val data = generate("anoisesrc=r=44100:seed=1")
        val reference = measure(data)
        val header = java.nio.ByteBuffer.wrap(data)
        header.putLong(18, (header.getLong(18) and 0xfffffffffL.inv()) or (3L * 44100 - 3000))
        assertEquals(reference, measure(data, 3.0 - 3000 / 44100.0))

        val mp3 = file.resolveSibling("song.mp3")
        tool(config.ffmpeg, "-v", "error", "-f", "lavfi", "-i", "anoisesrc=r=44100:seed=1:d=3", "-q:a", "2",
            "-write_xing", "0", "-id3v2_version", "0", mp3.toString())
        LoudnessDecoder(config, { false }).use {
            val result = it.decode("song.mp3", 6.0, Files.size(mp3), Files.getLastModifiedTime(mp3).toMillis())
            assertEquals(reference.gain, result.gain, 0.5)
        }
    }

    @Test fun junkCannotEraseLoudFinalFrame() = audio {
        val clean = generate("""aevalsrc=if(lt(n\,129024)\,0.01\,0.9)*sin(2*PI*440*t):s=44100""")
        val last = packets().last()
        assertEquals(129024, last.first())
        val full = measure(clean)
        val leadingTag = byteArrayOf(73, 68, 51, 3, 0, 0, 0, 0, 1, 0) + ByteArray(128)
        assertEquals(full, measure(leadingTag + clean))
        val quiet = measure(clean.copyOf(last.last()))
        assertTrue(quiet.gain - full.gain > 30 && full.peak > 50 * quiet.peak)
        val junk = clean + "APETAGEX".toByteArray() + ByteArray(24)
        assertContains(strict(junk, true), "invalid sync code")
        assertEquals(last[2] + 32, packets().last()[2])
        assertEquals(full, measure(junk))
    }

    @Test fun earlierCrcFailureWithIndependentTailDamage() = audio {
        val data = generate("anoisesrc=r=44100:seed=1")
        val frames = packets()
        val second = frames[1]
        assertEquals(9225, second[2])
        val last = frames.last().last()
        val damaged = data.copyOf(last + 30)
        assertTrue(strict(damaged, true).isNotEmpty())
        damaged.fill(0, second.last() + 7, second.last() + 7 + 9216)
        strict(damaged.copyOf(last), false, crc = false)
        assertContains(strict(damaged, true), "CRC error at PTS 4608")
        assertEquals(frames.dropLast(1) + listOf(frames.last().toMutableList().apply { this[2] = 30 }), packets())
        assertFailsWith<java.util.concurrent.ExecutionException> { measure(damaged) }
    }

    @Test fun tailIncludesAllCleanFramesWithOrWithoutTag() = audio {
        val data = generate("""aevalsrc=if(lt(n\,124416)\,0.01\,0.8)*sin(2*PI*440*t):s=44100""")
        val frames = packets()
        val last = frames.last().last()
        val prefix = data.copyOf(last)
        strict(prefix, false)
        val reference = measure(prefix)
        assertTrue(reference.peak > 0.7)
        val damaged = data.copyOf(last + 30)
        assertTrue(strict(damaged, true).isNotEmpty())
        assertEquals(reference, measure(damaged))
        assertEquals(reference, measure(damaged + "TAG".toByteArray() + ByteArray(125)))
        assertFailsWith<java.util.concurrent.ExecutionException> { measure(damaged, 6.0) }
        val earlier = frames[frames.lastIndex - 1].last()
        val multi = damaged.clone().apply { fill(0, earlier + 16, last) }
        assertTrue(strict(multi, true).isNotEmpty())
        assertEquals(measure(data.copyOf(earlier)), measure(multi))
    }

    @Test fun exactHalfSecondBoundEvenInsideCatalogTolerance() = audio {
        val data = generate("anoisesrc=r=44100:seed=1", 40)
        val frames = packets()
        val before = frames.indexOfLast { it.first() < 44100 * 39.5 }
        val cut = frames[before].last()
        val short = data.copyOf(cut)
        strict(short, false)
        assertTrue(frames[before].first() > 44100 * 39.3)
        assertFailsWith<java.util.concurrent.ExecutionException> { measure(short, 40.0) }
        for (i in listOf(20, before, before + 1)) {
            val corrupt = data.clone().apply { fill(0, frames[i].last() + 12, frames[i].last() + 100) }
            assertContains(strict(corrupt, true), "CRC error")
            if (i <= before) assertFailsWith<java.util.concurrent.ExecutionException> { measure(corrupt, 40.0) }
            else assertEquals(measure(data.copyOf(frames[i].last()), 40.0), measure(corrupt, 40.0))
        }
    }

    // FFmpeg 6 decodes and filters on two threads. A decoder message written between the parts of an
    // ashowinfo line joins that line without the "[flac @" that names its source.
    @Test fun decoderMessageInsideAnotherLogLineStillCountsAsTheDecoders() = audio {
        val data = generate("anoisesrc=r=44100:seed=1", 40)
        val frame = packets().last { it.first() < 44100 * 39.7 }
        val corrupt = data.clone().apply { fill(0, frame.last() + 12, frame.last() + 100) }
        assertContains(strict(corrupt, true), "CRC error")
        val wrapper = config.dataFolder.resolve("ffmpeg")
        Files.writeString(wrapper, """#!/bin/sh
            { "${config.ffmpeg}" "${'$'}@" 2>&1; echo ${'$'}? > '${config.dataFolder}/exit'; } |
                sed -E 's/^\[flac @ [^]]*\] \[error\] //; s/\[dec:flac @ [^]]*\] //'
            exit "${'$'}(cat '${config.dataFolder}/exit')"
        """.trimIndent())
        check(wrapper.toFile().setExecutable(true))
        val expected = measure(data.copyOf(frame.last()), 40.0)
        Files.write(file, corrupt)
        LoudnessDecoder(config.copy(ffmpeg = wrapper.toString()), { false }).use {
            assertEquals(expected, it.decode("song.flac", 40.0, Files.size(file), Files.getLastModifiedTime(file).toMillis()))
        }
    }

    @Test fun renamedContainerCannotUseFlacRecovery() = audio {
        tool(config.ffmpeg, "-v", "error", "-f", "lavfi", "-i", "sine=duration=3", "-f", "wav", file.toString())
        val wav = Files.readAllBytes(file)
        assertEquals("RIFF", wav.take(4).toByteArray().decodeToString())
        assertFailsWith<java.util.concurrent.ExecutionException> { measure(wav) }
    }

    @Test fun migrationReopensOldCooldownOnce() {
        val root = Files.createTempDirectory("upgrade")
        val database = root.resolve("catalog.db")
        val config = Fixtures.context(root).use { it.config }
        Db.open(database).use { db ->
            ServerContext(config, db).use { ctx ->
                Fixtures.track(config.musicFolder.resolve("song.flac"))
                ctx.scanner.scan()
                db.write {
                    execute("PRAGMA user_version=13")
                    execute("INSERT INTO loudness_retry SELECT id,3,? FROM track", Long.MAX_VALUE)
                }
                Schema.migrate(db)
                assertEquals(Schema.VERSION.toLong(), db.read { long("PRAGMA user_version") })
                Loudness(db, config).use { assertEquals(1, it.runPass()) }
                db.write {
                    execute("INSERT INTO loudness_retry SELECT id,2,? FROM track", Long.MAX_VALUE)
                }
            }
        }
        Db.open(database).use { db ->
            assertEquals(2L, db.read { long("SELECT attempts FROM loudness_retry") })
            assertEquals(Long.MAX_VALUE, db.read { long("SELECT due FROM loudness_retry") })
        }
    }

    @Test fun closeDoesNotWaitForStuckSlots() {
        Fixtures.context(Files.createTempDirectory("close")).use { ctx ->
            Fixtures.track(ctx.config.musicFolder.resolve("song.flac"))
            ctx.scanner.scan()
            val release = CountDownLatch(1)
            val entered = CountDownLatch(8)
            val pass = Loudness(ctx.db, ctx.config)
            try {
                repeat(8) {
                    pass.decoder.pool.submit {
                        entered.countDown()
                        while (release.count > 0) runCatching { release.await() }
                    }
                }
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                val existing = Thread.getAllStackTraces().keys
                pass.request()
                await { pass.saturated }
                val coordinator = Thread.getAllStackTraces().keys.single { it.name == "loudness" && it !in existing }
                await { coordinator.state == Thread.State.TIMED_WAITING }
                val closing = kotlin.concurrent.thread { pass.close() }
                closing.join(1000)
                coordinator.join(1000)
                assertFalse(closing.isAlive || coordinator.isAlive)
                assertTrue(pass.decoder.atCapacity())
                assertEquals(8L, pass.decoder.pool.taskCount)
                assertEquals(0L, ctx.db.read { long("SELECT count(*) FROM loudness_retry") })
            } finally {
                release.countDown()
                pass.close()
            }
        }
    }

    @Test fun hungChildIsKilledAfterAdmissionPause() = audio {
        Fixtures.track(file)
        val pid = config.dataFolder.resolve("pid")
        val script = config.dataFolder.resolve("hang")
        Files.writeString(script, "#!/bin/sh\necho \$\$ > '$pid'\nexec sleep 30\n")
        assertTrue(script.toFile().setExecutable(true))
        val start = System.nanoTime()
        LoudnessDecoder(config.copy(ffmpeg = script.toString()), { System.nanoTime() - start < 1_500_000_000 }, 1000).use {
            assertFailsWith<java.util.concurrent.TimeoutException> {
                it.decode("song.flac", 1.0, Files.size(file), Files.getLastModifiedTime(file).toMillis())
            }
            assertTrue(System.nanoTime() - start in 2_300_000_000..6_000_000_000)
            val child = Files.readString(pid).trim().toLong()
            await { ProcessHandle.of(child).map { handle -> !handle.isAlive }.orElse(true) }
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
                assertEquals(0L, ctx.db.read { long("SELECT count(*) FROM loudness_retry") })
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
