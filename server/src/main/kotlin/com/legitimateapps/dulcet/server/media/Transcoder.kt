package com.legitimateapps.dulcet.server.media

import java.nio.file.Path
import java.nio.file.Files
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.concurrent.Semaphore

/** One output format the server can encode to: the container, the codec and its MIME type. */
data class OutputFormat(val name: String, val container: String, val codec: String, val contentType: String, val suffix: String) {
    fun ffmpegArgs(bitrateKbps: Int, channels: Int?): List<String> = buildList {
        add("-map"); add("0:a:0")
        add("-vn"); add("-sn"); add("-dn")
        if (channels != null && channels > 0) { add("-ac"); add(channels.toString()) }
        when (codec) {
            "mp3" -> { add("-c:a"); add("libmp3lame"); add("-b:a"); add("${bitrateKbps}k"); add("-f"); add("mp3") }
            "opus" -> { add("-c:a"); add("libopus"); add("-b:a"); add("${bitrateKbps}k"); add("-f"); add("ogg") }
            "aac" -> {
                add("-c:a"); add("aac"); add("-b:a"); add("${bitrateKbps}k")
                if (container == "mp4") { add("-movflags"); add("frag_keyframe+empty_moov+default_base_moof"); add("-f"); add("mp4") } else { add("-f"); add("adts") }
            }
            "flac" -> { add("-c:a"); add("flac"); add("-f"); add("flac") }
            else -> error("unsupported codec $codec")
        }
    }

    companion object {
        val MP3 = OutputFormat("mp3", "mp3", "mp3", "audio/mpeg", "mp3")
        val OPUS = OutputFormat("opus", "ogg", "opus", "audio/ogg", "opus")
        val AAC = OutputFormat("aac", "aac", "aac", "audio/aac", "aac")
        val M4A = OutputFormat("m4a", "mp4", "aac", "audio/mp4", "m4a")
        val FLAC = OutputFormat("flac", "flac", "flac", "audio/flac", "flac")
        val ALL = listOf(MP3, OPUS, AAC, M4A, FLAC)

        /** The legacy `stream?format=` names. */
        fun byLegacyName(name: String): OutputFormat? = when (name.lowercase()) {
            "mp3" -> MP3
            "opus", "ogg", "oga" -> OPUS
            "aac", "adts" -> AAC
            "m4a", "mp4" -> M4A
            "flac" -> FLAC
            else -> null
        }

        /** A transcoding profile's (container, codec) pair. */
        fun forProfile(container: String, codec: String?): OutputFormat? {
            val c = container.lowercase()
            val k = codec?.lowercase()?.takeIf(String::isNotEmpty)
            return ALL.firstOrNull { f ->
                (f.container == c || (c == "m4a" && f.container == "mp4") || (c == "adts" && f.container == "aac") || (c == "oga" && f.container == "ogg")) &&
                    (k == null || f.codec == k)
            }
        }
    }
}

/** Runs ffmpeg for one transcode, writing to its standard output. */
class TranscodeBusyException : Exception("Transcode capacity reached")

class Transcoder(private val ffmpeg: String) {
    private val slots = Semaphore(4, true)
    private val background = Semaphore(3)

    internal data class EncoderBuild(val executable: Path, val identity: SourceIdentity, val version: String)
    private var build: EncoderBuild? = null

    // A silent frame carries LAME's identifier. Include it with ffmpeg and
    // libavcodec versions. Re-probe only after the executable changes.
    @Synchronized
    internal fun mp3Version(prefetch: Boolean): EncoderBuild {
        val executable = if ('/' in ffmpeg) Path.of(ffmpeg) else System.getenv("PATH").split(java.io.File.pathSeparator)
            .map { Path.of(it, ffmpeg) }.first { Files.isExecutable(it) }
        val identity = SourceIdentity.read(executable)
        build?.let { if (it.executable == executable && it.identity == identity) return it }
        val probe = admitted(listOf(ffmpeg, "-nostdin", "-f", "lavfi", "-i", "anullsrc=r=48000",
            "-c:a", "libmp3lame", "-frames:a", "1", "-f", "mp3", "-"), opening = !prefetch, probe = true)
        val output = probe.inputStream.use { it.readBytes() }.decodeToString()
        check(probe.waitFor() == 0)
        val version = output.substringBefore("Input #") + Regex("LAME[0-9.]+").find(output)?.value.orEmpty()
        return EncoderBuild(executable, identity, version).also { build = it }
    }

    internal fun mp3Block(source: Path, rate: Int, startMillis: Long, frames: Int, opening: Boolean): Process {
        // The resampler can consume a one-sample clip without emitting anything.
        // Complete an existing final input frame only. Empty input remains empty.
        val tiny = if (frames <= 4) listOf("-af", "asetnsamples=n=128:p=1") else emptyList()
        val seek = if (startMillis > 0) listOf("-ss", "${startMillis}ms") else emptyList()
        val command = listOf(ffmpeg, "-nostdin", "-xerror", "-loglevel", "error") + seek +
            AUDIO_INPUT_ARGS + listOf("-i", source.toString(), "-map", "0:a:0", "-vn", "-sn", "-dn") + tiny +
            listOf("-ar", "48000", "-ac", "2", "-c:a", "libmp3lame", "-b:a", "${rate}k", "-reservoir", "0",
                "-write_xing", "0", "-id3v2_version", "0", "-frames:a", frames.toString(), "-f", "mp3", "-")
        return admitted(command, opening)
    }

    val active: Boolean get() = slots.availablePermits() < 4
    fun start(source: Path, format: OutputFormat, bitrateKbps: Int, channels: Int?, offsetSeconds: Int, prefetch: Boolean = false): Process {
        val command = buildList {
            add(ffmpeg); add("-hide_banner"); add("-loglevel"); add("error"); add("-nostdin")
            if (offsetSeconds > 0) { add("-ss"); add(offsetSeconds.toString()) }
            addAll(AUDIO_INPUT_ARGS)
            add("-i"); add(source.toString())
            addAll(format.ffmpegArgs(bitrateKbps, channels))
            add("-")
        }
        return admitted(command, opening = !prefetch)
    }

    private fun admitted(command: List<String>, opening: Boolean, probe: Boolean = false): Process {
        if (!opening && !background.tryAcquire()) throw TranscodeBusyException()
        val admitted = slots.tryAcquire()
        try {
            if (!admitted) throw TranscodeBusyException()
            val builder = ProcessBuilder(command)
            if (probe) builder.redirectErrorStream(true) else builder.redirectError(ProcessBuilder.Redirect.DISCARD)
            return builder.start().also { process ->
                process.onExit().whenComplete { _, _ ->
                    slots.release()
                    if (!opening) background.release()
                }
            }
        } catch (error: Throwable) {
            if (admitted) slots.release()
            if (!opening) background.release()
            throw error
        }
    }
}

/**
 * The opaque `transcodeParams` a decision hands out: the track, the output format, bitrate and
 * channels, signed with the server key so a client cannot ask for an arbitrary ffmpeg command.
 */
class TranscodeParams(key: ByteArray) {
    private val keySpec = SecretKeySpec(key, "HmacSHA256")

    data class Decoded(val trackId: String, val format: OutputFormat, val bitrateKbps: Int, val channels: Int?)

    fun encode(trackId: String, format: OutputFormat, bitrateKbps: Int, channels: Int?): String {
        val payload = listOf("v1", trackId, format.name, bitrateKbps.toString(), (channels ?: 0).toString()).joinToString("|")
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return encoder.encodeToString(payload.toByteArray()) + "." + encoder.encodeToString(sign(payload)).take(22)
    }

    fun decode(token: String): Decoded? {
        val dot = token.indexOf('.')
        if (dot <= 0) return null
        val payload = runCatching { String(Base64.getUrlDecoder().decode(token.substring(0, dot))) }.getOrNull() ?: return null
        val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(sign(payload)).take(22)
        if (!java.security.MessageDigest.isEqual(expected.toByteArray(), token.substring(dot + 1).toByteArray())) return null
        val parts = payload.split('|')
        if (parts.size != 5 || parts[0] != "v1") return null
        val format = OutputFormat.ALL.firstOrNull { it.name == parts[2] } ?: return null
        return Decoded(parts[1], format, parts[3].toIntOrNull() ?: return null, parts[4].toIntOrNull()?.takeIf { it > 0 })
    }

    private fun sign(payload: String): ByteArray = Mac.getInstance("HmacSHA256").apply { init(keySpec) }.doFinal(payload.toByteArray())
}
