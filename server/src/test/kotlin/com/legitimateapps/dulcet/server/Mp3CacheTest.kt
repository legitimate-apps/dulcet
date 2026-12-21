package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.media.Mp3Cache
import com.legitimateapps.dulcet.server.media.Mp3Layout
import com.legitimateapps.dulcet.server.media.Transcoder
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlinx.coroutines.*

class Mp3CacheTest {
    private fun run(vararg args: String): ByteArray {
        val process = ProcessBuilder(Fixtures.ffmpeg, "-v", "error", *args).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        return process.inputStream.readBytes().also { assertEquals(0, process.waitFor()) }
    }

    private suspend fun read(file: Mp3Cache.File): ByteArray {
        var at = 0L
        while (at < file.layout.length) at += file.available(at, at == 0L)
        return Files.readAllBytes(file.path)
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
                    val bytes = read(file)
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
                        val pcm = run("-i", file.path.toString(), "-f", "s16le", "-")
                        assertEquals(frames * 1152 * 4, pcm.size.toLong())
                        assertTrue(pcm.takeLast(16000).any { it != 0.toByte() })
                    }
                }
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
            assertEquals(short.layout.length, read(short).size.toLong())
            RandomAccessFile(input.toFile(), "rw").use { it.setLength(it.length() / 2) }
            val file = cache.File(input, root.resolve("padded.mp3"), Mp3Layout(256, 5.0))
            val data = read(file)
            assertEquals(file.layout.length, data.size.toLong())
            assertContentEquals(file.layout.silence, data.takeLast(768).toByteArray())
            val pcm = run("-i", file.path.toString(), "-f", "s16le", "-")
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
            repeat(3) { live += encoder.mp3Block(root.resolve("hold"), 256, 0, 1, CompletableDeferred()) }
            Mp3Cache(encoder).use { cache ->
                val file = cache.File(input, root.resolve("test.mp3"), Mp3Layout(256, 1.0))
                val preload = async(start = CoroutineStart.UNDISPATCHED) { file.available(0, false) }
                assertFalse(preload.isCompleted)
                withTimeout(5000) {
                    assertTrue(file.available(0, true) > 0)
                    assertTrue(preload.await() > 0)
                    read(file)
                }
            }
        } finally {
            live.forEach { it.destroyForcibly(); it.waitFor() }
            root.toFile().deleteRecursively()
        }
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
            List(12) { async(Dispatchers.IO) { file.available(file.layout.length - 1, true) } }.awaitAll()
            assertEquals(1, Files.readAllLines(calls).size)
            assertTrue(Files.readAllBytes(file.path).take(768).all { it == 0.toByte() })
            val all = read(file)
            assertContentEquals(all, read(file))
            assertEquals(3, Files.readAllLines(calls).size)
            assertTrue(all[0] == 0xff.toByte())
            Files.delete(file.path)
            file.available(file.layout.length - 1, true)
            assertContentEquals(all, read(file))
            assertEquals(6, Files.readAllLines(calls).size)
        }
        root.toFile().deleteRecursively()
        Unit
    }
}
