package com.legitimateapps.dulcet.server

import com.legitimateapps.dulcet.server.media.LoudnessDecoder
import com.legitimateapps.dulcet.server.media.NotMeasured
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.*

class LoudnessDecoderTest {
    private fun fixture(test: (Config, Long, Long) -> Unit) {
        Fixtures.context(Files.createTempDirectory("decode")).use { ctx ->
            val file = ctx.config.musicFolder.resolve("track.flac")
            Fixtures.track(file)
            test(ctx.config, Files.size(file), Files.getLastModifiedTime(file).toMillis())
        }
    }

    @Test fun shortSuccessfulDecodeAndStaleFileAreRejected() = fixture { config, size, mtime ->
        LoudnessDecoder(config, { false }).use {
            assertFails { it.decode("track.flac", 30.0, size, mtime) }
            assertFails { it.decode("track.flac", 1.0, size, mtime - 1) }
            assertEquals(3.8, it.decode("track.flac", 1.0, size, mtime).gain, 0.1)
        }
    }

    @Test fun flacWithId3v1TrailerIsMeasuredWithoutChangingTheFile() = fixture { config, _, _ ->
        val file = config.musicFolder.resolve("track.flac")
        Files.write(file, "TAG".toByteArray() + ByteArray(125), java.nio.file.StandardOpenOption.APPEND)
        val original = Files.readAllBytes(file)
        LoudnessDecoder(config, { false }).use {
            val result = it.decode("track.flac", 1.0, Files.size(file), Files.getLastModifiedTime(file).toMillis())
            assertEquals(3.8, result.gain, 0.1)
        }
        assertContentEquals(original, Files.readAllBytes(file))
    }

    @Test fun undefinedMomentaryLevelInSilentTailDoesNotDiscardValidSummary() = fixture { config, size, mtime ->
        val wrapper = config.dataFolder.resolve("ffmpeg")
        Files.writeString(wrapper, """#!/bin/sh
            "${config.ffmpeg}" "${'$'}@" || exit 1
            echo '[Parsed_ametadata_1 @ 0x42] [info] lavfi.r128.M=nan' >&2
        """)
        check(wrapper.toFile().setExecutable(true))
        LoudnessDecoder(config.copy(ffmpeg = wrapper.toString()), { false }).use {
            assertEquals(3.8, it.decode("track.flac", 1.1, size, mtime).gain, 0.1)
        }
    }

    @Test fun reportedDecodeErrorOverridesSuccessfulExit() = fixture { config, size, mtime ->
        val wrapper = config.dataFolder.resolve("ffmpeg")
        Files.writeString(wrapper, """#!/bin/sh
            echo '[decoder @ 0x42] [error] Decoding error' >&2
            exec "${config.ffmpeg}" "${'$'}@"
        """)
        check(wrapper.toFile().setExecutable(true))
        LoudnessDecoder(config.copy(ffmpeg = wrapper.toString()), { false }).use {
            assertFails { it.decode("track.flac", 1.0, size, mtime) }
        }
    }

    @Test fun shareThatWentAwayIsNotTakenForDamage() = fixture { config, size, mtime ->
        val wrapper = config.dataFolder.resolve("ffmpeg")
        fun failing(message: String): NotMeasured? {
            Files.writeString(wrapper, """#!/bin/sh
                echo '[in#0/flac @ 0x42] [error] $message' >&2
                exec "${config.ffmpeg}" "${'$'}@"
            """)
            check(wrapper.toFile().setExecutable(true))
            return LoudnessDecoder(config.copy(ffmpeg = wrapper.toString()), { false }).use { decoder ->
                runCatching { decoder.decode("track.flac", 1.0, size, mtime, tolerant = true) }.exceptionOrNull()?.cause as NotMeasured?
            }
        }
        assertNull(failing("Error during demuxing: Invalid data found when processing input"))
        for (words in listOf("Input/output error", "I/O error")) {
            val refused = assertNotNull(failing("${config.musicFolder.toRealPath()}/track.flac: $words"))
            assertTrue(refused.unreadable)
            assertEquals("the file: $words", refused.message!!.substringBefore(';'))
        }
    }

    @Test fun blockedResolutionTimesOutAndDoesNotStrandWorker() = fixture { config, size, mtime ->
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        LoudnessDecoder(config, { false }, 1000) { root, path ->
            if (path.fileName.toString() == "blocked") {
                entered.countDown()
                while (release.count > 0) runCatching { release.await() }
            }
            musicFile(root, path)
        }.use {
            try {
                assertFailsWith<TimeoutException> { it.decode("blocked", 1.0, size, mtime) }
                assertTrue(entered.await(1, TimeUnit.SECONDS))
                assertEquals(3.8, it.decode("track.flac", 1.0, size, mtime).gain, 0.1)
            } finally { release.countDown() }
        }
    }

    @Test fun rechecksBusyAfterResolvingPath() = fixture { config, size, mtime ->
        var resolved = false
        var deferred = false
        LoudnessDecoder(config, { (resolved && !deferred).also { deferred = it || deferred } }, 5000) { root, path ->
            resolved = true
            musicFile(root, path)
        }.use {
            it.decode("track.flac", 1.0, size, mtime)
            assertTrue(deferred)
        }
    }
}
