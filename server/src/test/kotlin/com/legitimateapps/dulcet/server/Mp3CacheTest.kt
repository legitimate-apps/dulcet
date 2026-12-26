package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.media.Mp3Cache
import com.legitimateapps.dulcet.server.media.Mp3Layout
import com.legitimateapps.dulcet.server.media.OutputFormat
import com.legitimateapps.dulcet.server.media.Transcoder
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlinx.coroutines.*

class Mp3CacheTest {
    @Test fun oneDamagedFrameDoesNotLoseTheSong() = runBlocking {
        val root = createTempDirectory("mp3-frame")
        val source = root.resolve("source.flac")
        Fixtures.track(source, seconds = 10.0)
        RandomAccessFile(source.toFile(), "rw").use {
            val offset = it.length() / 5
            it.seek(offset)
            val byte = it.read()
            it.seek(offset)
            it.write(byte xor 64)
        }
        Mp3Cache(Transcoder(Fixtures.ffmpeg)).use { cache ->
            val file = cache.File(source, root.resolve("damaged.mp3"), Mp3Layout(256, 10.0))
            val bytes = file.use { read(it) }
            assertEquals(file.layout.length, bytes.size.toLong())
            val pcm = run("-i", Files.write(root.resolve("check.mp3"), bytes).toString(), "-f", "s16le", "-")
            assertTrue(pcm.takeLast(48000).any { it != 0.toByte() })
        }
        root.toFile().deleteRecursively()
        Unit
    }

    @Test fun secondForegroundWaitsForTheFirst() = runBlocking {
        val root = createTempDirectory("mp3-wait")
        val encoder = Transcoder(Fixtures.ffmpeg)
        val source = root.resolve("long.flac")
        Fixtures.track(source, seconds = 120.0)
        val live = mutableListOf<Process>()
        try {
            repeat(4) { live += encoder.mp3Block(source, 320, 0, 5000, foreground = it == 3) }
            launch(Dispatchers.IO) { delay(100); live[3].destroyForcibly() }
            val second = encoder.mp3Block(source, 256, 0, 2, foreground = true)
            second.inputStream.readBytes()
            assertEquals(0, second.waitFor())
        } finally {
            live.forEach { it.destroyForcibly(); it.waitFor() }
            root.toFile().deleteRecursively()
        }
        Unit
    }

    @Test fun longTrackSurvivesRangeClose() {
        val root = createTempDirectory("mp3-long")
        val cache = Mp3Cache(Transcoder(Fixtures.ffmpeg))
        val path = root.resolve("long.blocks")
        val source = Files.createFile(root.resolve("source"))
        RandomAccessFile(path.toFile(), "rw").use { it.setLength(80L * 1024 * 1024) }
        cache.File(source, path, Mp3Layout(256, 3600.0)).close()
        assertTrue(Files.exists(path))
        cache.sweep(root)
        assertTrue(Files.exists(path))
        root.toFile().deleteRecursively()
    }

    @Test fun sweepUsesGlobalLastAccessAndSkipsOpenFiles() = runBlocking {
        val root = createTempDirectory("mp3-sweep")
        val cache = Mp3Cache(Transcoder(Fixtures.ffmpeg))
        fun cached(name: String, age: Long): java.nio.file.Path {
            val path = root.resolve(name)
            Files.createDirectories(path.parent)
            Files.write(path, ByteArray(100))
            Files.setAttribute(path, "lastAccessTime", java.nio.file.attribute.FileTime.fromMillis(age * 1000))
            return path
        }
        val recent = cached("01/recent.aac", 9)
        val older = cached("02/older.mp3", 2)
        val playing = cached("03/playing.blocks", 1)
        val streaming = cached("04/streaming.opus", 1)
        val source = Files.createTempFile("source", ".flac")
        cache.File(source, playing, Mp3Layout(256, 10.0)).use {
            assertTrue(cache.serveCached(streaming) {
                cache.sweep(root, cache.usage(root).total - 1)
                assertFalse(Files.exists(older))
                for (path in listOf(recent, playing, streaming)) assertTrue(Files.exists(path))
            })
        }
        cache.sweep(root, 0)
        for (path in listOf(recent, playing, streaming)) assertFalse(Files.exists(path))
        Files.delete(source)
        root.toFile().deleteRecursively()
        Unit
    }

    @Test fun evictedDataCannotLeaveAReadyHole() = runBlocking {
        val root = createTempDirectory("mp3-hole")
        val source = root.resolve("source.flac")
        Fixtures.track(source, seconds = 7.0)
        Mp3Cache(Transcoder(Fixtures.ffmpeg)).use { cache ->
            val file = cache.File(source, root.resolve("cached.mp3"), Mp3Layout(256, 7.0))
            val expected = read(file)
            Files.delete(file.path)
            // An out-of-order writer re-created the path after eviction of the old file.
            RandomAccessFile(file.path.toFile(), "rw").use { it.setLength(expected.size.toLong()) }
            assertContentEquals(expected, read(file))
            file.close()
            cache.File(source, file.path, file.layout).use { reopened ->
                assertContentEquals(expected, read(reopened))
            }
        }
        root.toFile().deleteRecursively()
        Unit
    }

    @Test fun sourceChangeAndAdmissionAreCheckedBeforeEveryEncode() = runBlocking {
        val root = createTempDirectory("mp3-change")
        val source = root.resolve("source.flac")
        Fixtures.track(source, seconds = 7.0)
        Mp3Cache(Transcoder(Fixtures.ffmpeg)).use { cache ->
            val layout = Mp3Layout(256, 7.0)
            val path = root.resolve("entry")
            val streams = List(14) { cache.File(source, path, layout).also { it.admitStream(false) } }
            cache.File(source, path, layout).use { next ->
                assertFailsWith<com.legitimateapps.dulcet.server.media.TranscodeBusyException> { next.admitStream(false) }
                next.admitStream(true)
                val warm = cache.File(source, root.resolve("warm"), layout)
                warm.use {
                    read(it)
                    cache.File(source, path, layout).use { second ->
                        second.admitStream(true)
                        assertFailsWith<com.legitimateapps.dulcet.server.media.TranscodeBusyException> {
                            cache.File(source, path, layout).use { extra -> extra.admitStream(true) }
                        }
                        it.admitIfNeeded(0, layout.length - 1, foreground = false)
                        assertTrue(it.continuation(layout.block.toLong()).isNotEmpty())
                    }
                }
                next.block(0, true)
                val time = Files.getLastModifiedTime(source)
                Files.write(source, byteArrayOf(0), java.nio.file.StandardOpenOption.APPEND)
                Files.setLastModifiedTime(source, time)
                assertFailsWith<java.io.IOException> { next.continuation(layout.block.toLong()) }
            }
            streams.forEach { it.close() }
        }
        root.toFile().deleteRecursively()
        Unit
    }

    @Test fun emptyOrFailedBlockIsNeverReady() = runBlocking {
        val root = createTempDirectory("mp3-failure")
        val input = Files.createFile(root.resolve("source"))
        val script = root.resolve("encoder")
        for (code in listOf(0, 1)) {
            Files.writeString(script, "#!/bin/sh\nexit $code\n")
            script.toFile().setExecutable(true)
            Mp3Cache(Transcoder(script.toString())).use { cache ->
                val file = cache.File(input, root.resolve("test.mp3"), Mp3Layout(256, 1.0))
                assertFails { file.block(0, true) }
                assertFails { file.block(0, true) }
                file.close()
            }
        }
        root.toFile().deleteRecursively()
        Unit
    }

    private fun run(vararg args: String): ByteArray {
        val process = ProcessBuilder(Fixtures.ffmpeg, "-v", "error", *args).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        return process.inputStream.readBytes().also { assertEquals(0, process.waitFor()) }
    }

    private suspend fun read(file: Mp3Cache.File): ByteArray {
        val audio = java.io.ByteArrayOutputStream()
        while (audio.size() < file.layout.length) audio.write(file.block(audio.size().toLong(), audio.size() == 0))
        return audio.toByteArray()
    }

    @Test fun fixedFramesDecodeAcrossSourceRatesAndOddLengths() = runBlocking {
        val root = createTempDirectory("mp3-frames")
        Mp3Cache(Transcoder(Fixtures.ffmpeg)).use { cache ->
            for (hz in listOf(44100, 48000, 88200, 96000)) {
                for ((i, samples) in listOf(1, 47, 1151, 1152, 1153, hz + 37, hz * 12 + 791).withIndex()) {
                    val input = root.resolve("$hz-$samples." + if (samples < 16) "wav" else "flac")
                    run("-f", "lavfi", "-i", "sine=frequency=997:sample_rate=$hz",
                        "-af", "atrim=end_sample=$samples", "-ac", if (i % 2 == 0) "1" else "2", input.toString())
                    val rate = if (i % 2 == 0) 256 else 96
                    val layout = Mp3Layout(rate, samples.toDouble() / hz)
                    val file = cache.File(input, root.resolve("$hz-$samples.mp3"), layout)
                    val bytes = file.use { read(it) }
                    val frames = ((samples * 48000L + hz / 2) / hz + 1151) / 1152 + 1
                    assertEquals(frames * rate * 3, bytes.size.toLong())
                    for (at in bytes.indices step rate * 3) {
                        assertEquals(255, bytes[at].toInt() and 255)
                        assertEquals(251, bytes[at + 1].toInt() and 255)
                        assertEquals(if (rate == 256) 212 else 116, bytes[at + 2].toInt() and 255)
                        assertEquals(0, bytes[at + 4].toInt()) // main_data_begin, no reservoir
                        assertEquals(0, bytes[at + 5].toInt() and 128)
                    }
                    if (samples >= hz) {
                        val pcm = run("-i", Files.write(root.resolve("check.mp3"), bytes).toString(), "-f", "s16le", "-")
                        assertEquals(frames * 1152 * 4, pcm.size.toLong())
                        assertTrue(pcm.takeLast(16000).any { it != 0.toByte() })
                    }
                }
            }
        }
        root.toFile().deleteRecursively()
        Unit
    }

    /** ffmpeg finishes a source's piece before it stops: 0.4 s in this FLAC, up to seconds in WavPack. */
    @Test fun aSourceInLongPiecesPlaysToItsEnd() = runBlocking {
        val root = createTempDirectory("mp3-pieces")
        Mp3Cache(Transcoder(Fixtures.ffmpeg)).use { cache ->
            for (samples in listOf(16384, 65535)) {
                val input = root.resolve("$samples.flac")
                run("-f", "lavfi", "-i", "sine=frequency=997:sample_rate=44100:duration=10", "-ac", "2",
                    "-frame_size", "$samples", "-strict", "-2", input.toString())
                val bytes = cache.File(input, root.resolve("$samples.mp3"), Mp3Layout(128, 10.0)).use { read(it) }
                val pcm = java.nio.ByteBuffer.wrap(run("-i", Files.write(root.resolve("check.mp3"), bytes).toString(), "-f", "s16le", "-"))
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                // No gap and no jump where one block meets the next: the tone's loudest sample stays the same in every 5 ms.
                val loudest = (1000 until 9900 step 5).map { ms -> (0 until 240).maxOf { pcm.get((ms * 48 + it) * 2).toInt() } }
                assertTrue(loudest.min() > loudest.max() * 0.9, "$samples: ${loudest.min()} to ${loudest.max()}")
            }
        }
        root.toFile().deleteRecursively()
        Unit
    }

    @Test fun damagedSourceGetsWholeSilentFramesAndLongSourceIsCut() = runBlocking {
        val root = createTempDirectory("mp3-short")
        val input = root.resolve("source.flac")
        Fixtures.track(input, seconds = 5.0)
        Mp3Cache(Transcoder(Fixtures.ffmpeg)).use { cache ->
            val short = cache.File(input, root.resolve("cut.mp3"), Mp3Layout(256, 1.0))
            assertEquals(short.layout.length, short.use { read(it) }.size.toLong())
            RandomAccessFile(input.toFile(), "rw").use { it.setLength(it.length() * 4 / 5) }
            cache.File(input, root.resolve("damaged.mp3"), Mp3Layout(256, 5.0)).use { damaged ->
                assertEquals(damaged.layout.length, read(damaged).size.toLong())
            }
            // A cleanly decoded file shorter than its catalog duration may pad only at the end.
            Files.delete(input)
            Fixtures.track(input, seconds = 4.0)
            val file = cache.File(input, root.resolve("padded.mp3"), Mp3Layout(256, 5.0))
            val data = file.use { read(it) }
            assertEquals(file.layout.length, data.size.toLong())
            assertContentEquals(file.layout.silence, data.takeLast(768).toByteArray())
            val pcm = run("-i", Files.write(root.resolve("check.mp3"), data).toString(), "-f", "s16le", "-")
            assertTrue(pcm.take(48000).any { it != 0.toByte() })
            assertTrue(pcm.takeLast(48000).all { it == 0.toByte() })
        }
        root.toFile().deleteRecursively()
        Unit
    }

    @Test fun prefetchCannotOccupyTheLastSlot() = runBlocking {
        val root = createTempDirectory("mp3-capacity")
        val script = root.resolve("encoder")
        Files.writeString(script, """#!/bin/sh
for arg in "$@"; do
  case "${'$'}arg" in */hold) exec sleep 30;; esac
done
exec '${Fixtures.ffmpeg}' "$@"
""")
        script.toFile().setExecutable(true)
        val input = root.resolve("source.flac")
        Fixtures.track(input)
        val encoder = Transcoder(script.toString())
        val live = mutableListOf<Process>()
        try {
            repeat(3) { live += encoder.mp3Block(root.resolve("hold"), 256, 0, 1, foreground = false) }
            Mp3Cache(encoder).use { cache ->
                val file = cache.File(input, root.resolve("test.mp3"), Mp3Layout(256, 1.0))
                assertFailsWith<com.legitimateapps.dulcet.server.media.TranscodeBusyException> {
                    withTimeout(1000) { file.block(0, false) }
                }
                withTimeout(5000) {
                    assertTrue(file.block(0, true).isNotEmpty())
                    read(file)
                }
                file.close()
            }
        } finally {
            live.forEach { it.destroyForcibly(); it.waitFor() }
            root.toFile().deleteRecursively()
        }
        Unit
    }

    @Test fun aJumpTakesTheBlockBeingPreparedAtItsOwnRate() = runBlocking {
        val root = createTempDirectory("mp3-preparing")
        val input = Files.createFile(root.resolve("source"))
        val path = root.resolve("song.blocks")
        val layout = Mp3Layout(128, 7.0)
        val light = Mp3Cache.light(path)
        Mp3Cache(Transcoder("unused")).use { cache ->
            cache.File(input, path, layout).use { file ->
                lateinit var jump: Deferred<ByteArray>
                val bytes = ByteArray(layout.block) { 42 }
                cache.prepare(listOf(light), 1L) { parts ->
                    jump = async(start = CoroutineStart.UNDISPATCHED) { file.block(layout.block.toLong(), true) }
                    assertTrue(parts.getValue(light).wanted)
                    parts.getValue(light).bytes.complete(bytes)
                }
                assertContentEquals(bytes, jump.await())
            }
        }
        root.toFile().deleteRecursively()
        Unit
    }

    @Test fun readersShareOneJobAndSkipUntouchedBlocks() = runBlocking {
        val root = createTempDirectory("mp3-share")
        val input = root.resolve("source.flac")
        Fixtures.track(input, seconds = 7.0)
        val script = root.resolve("encoder")
        val calls = root.resolve("calls")
        Files.writeString(script, "#!/bin/sh\necho start >> '$calls'\nexec '${Fixtures.ffmpeg}' \"\$@\"\n")
        script.toFile().setExecutable(true)
        Mp3Cache(Transcoder(script.toString())).use { cache ->
            val file = cache.File(input, root.resolve("test.mp3"), Mp3Layout(256, 7.0))
            List(12) { async(Dispatchers.IO) { file.block(file.layout.length - 1, true) } }.awaitAll()
            assertEquals(1, Files.readAllLines(calls).size)
            assertTrue(Files.readAllBytes(file.path).take(768).all { it == 0.toByte() })
            val all = read(file)
            assertContentEquals(all, read(file))
            assertEquals(3, Files.readAllLines(calls).size)
            assertTrue(all[0] == 0xff.toByte())
            file.close()
            Files.delete(file.path)
            cache.File(input, file.path, file.layout).use { reopened ->
                reopened.block(file.layout.length - 1, true)
                assertContentEquals(all, read(reopened))
            }
            assertEquals(6, Files.readAllLines(calls).size)
        }
        root.toFile().deleteRecursively()
        Unit
    }

    /** What a FLAC's header says of its length, which a player needs to jump. */
    private fun samples(file: Path) = java.nio.ByteBuffer.wrap(Files.newInputStream(file).use { it.readNBytes(42) }).getLong(18) and 0xfffffffff

    @Test fun aStalledSongStopsAtItsDeadlineOrAfterItsLastListenerLeaves() = runBlocking {
        val root = createTempDirectory("stalled")
        val script = Files.writeString(root.resolve("encoder"), "#!/bin/sh\nexec sleep 30\n")
        script.toFile().setExecutable(true)
        val encoder = Transcoder(script.toString()).apply { graceMillis = 100 }
        val song = root.resolve("song.flac")
        suspend fun stopped() {
            while (encoder.active || Files.list(root).use { files -> files.anyMatch { it.toString().endsWith(".part") } }) delay(5)
            assertFalse(Files.exists(song))
        }
        withTimeout(5_000) {
            val first = launch { encoder.convert(script, song, OutputFormat.FLAC, 0, null) }
            while (!encoder.active) delay(5)
            val plain = async(start = CoroutineStart.UNDISPATCHED) { encoder.awaitMaking(song) }
            first.cancelAndJoin()
            delay(200)
            assertTrue(plain.isActive && encoder.active)
            plain.cancelAndJoin()
            stopped()
            assertFailsWith<java.util.concurrent.TimeoutException> {
                encoder.convert(script, song, OutputFormat.FLAC, 0, null, timeoutMillis = 100)
            }
            stopped()
        }
    }

    @Test fun manyAskForOneWholeSongAndTheFirstLeaves() = runBlocking {
        val root = createTempDirectory("whole song's file")
        val input = root.resolve("source.wv")
        Fixtures.track(input, seconds = 3.0)
        val script = root.resolve("encoder")
        val calls = root.resolve("calls")
        Files.writeString(script, "#!/bin/sh\necho start >> \"$calls\"\nsleep 1\nexec '${Fixtures.ffmpeg}' \"\$@\"\n")
        script.toFile().setExecutable(true)
        val encoder = Transcoder(script.toString())
        val song = root.resolve("song.flac")
        val first = launch(Dispatchers.IO) { encoder.convert(input, song, OutputFormat.FLAC, 0, null) }
        while (!Files.exists(calls)) delay(5)
        first.cancel()
        List(12) { async(Dispatchers.IO) {
            encoder.convert(input, song, OutputFormat.FLAC, 0, null)
            assertEquals(3 * 44_100L, samples(song))
        } }.awaitAll()
        assertEquals(1, Files.readAllLines(calls).size)

        val beside = root.resolve("beside.part")
        val sent = encoder.start(input, OutputFormat.FLAC, 0, null, 0, file = beside).let { live ->
            live.inputStream.use { it.readAllBytes() }.also { assertEquals(0, live.waitFor()) }
        }
        assertEquals(3 * 44_100L, samples(beside))
        assertEquals(sent.size.toLong(), Files.size(beside))
        root.toFile().deleteRecursively()
        Unit
    }
}
